package com.Application.SocietyManagement.core.idempotency;

import com.Application.SocietyManagement.core.config.RedisConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Redis 7 integration tests executing RELEASE_IF_OWNED_SCRIPT and
 * COMPLETE_IF_OWNED_SCRIPT through the application's actual RedisConfig
 * StringRedisSerializer wiring (no mocked RedisTemplate.execute).
 *
 * Enabled via REDIS_IT_ENABLED=true (enforced in GitHub Actions CI).
 */
@EnabledIfEnvironmentVariable(named = "REDIS_IT_ENABLED", matches = "true")
@DisplayName("Integration: Real Redis 7 Idempotency Lua Scripts & Serialization")
class IdempotencyRedisLuaIntegrationTest {

    private static final int TEST_REDIS_DATABASE = 15;

    private static LettuceConnectionFactory connectionFactory;
    private static RedisTemplate<String, String> redisTemplate;
    private static ObjectMapper objectMapper;
    private static IdempotencyService service;

    private final List<String> createdKeys = new ArrayList<>();
    private final String prefix = "it:idem:" + UUID.randomUUID() + ":";

    @BeforeAll
    static void initRedis() {
        String host = System.getenv().getOrDefault("REDIS_IT_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_IT_PORT", "6379"));

        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        config.setDatabase(TEST_REDIS_DATABASE);

        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();

        redisTemplate = new RedisConfig().redisTemplate(connectionFactory);
        objectMapper = new ObjectMapper();
        service = new IdempotencyService(redisTemplate, objectMapper);
        service.configureCompletionRetry(3, Duration.ofMillis(25));
    }

    @AfterAll
    static void destroyRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @AfterEach
    void cleanupKeys() {
        service.clearInMemoryStore();
        if (!createdKeys.isEmpty()) {
            redisTemplate.delete(createdKeys);
            createdKeys.clear();
        }
    }

    private String key(String suffix) {
        String k = prefix + suffix;
        createdKeys.add(k);
        return k;
    }

    @Test
    @DisplayName("1. Correct owner releases IN_PROGRESS key (Lua returns 1 and deletes key)")
    void correctOwner_releasesInProgressKey() {
        String k = key("release-ok");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 60);
        assertThat(claim.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);

        Long deleted = redisTemplate.execute(
                IdempotencyService.RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                claim.getOwnerToken());
        assertThat(deleted).isEqualTo(1L);
        assertThat(redisTemplate.opsForValue().get(k)).isNull();
    }

    @Test
    @DisplayName("2. Wrong owner cannot release IN_PROGRESS claim (Lua returns 0 and preserves key)")
    void wrongOwner_cannotReleaseClaim() {
        String k = key("release-wrong");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 60);

        Long deleted = redisTemplate.execute(
                IdempotencyService.RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "wrong-owner-token");
        assertThat(deleted).isEqualTo(0L);
        assertThat(redisTemplate.opsForValue().get(k)).isNotNull();
        assertThat(service.releaseKey(k, claim.getOwnerToken())).isTrue();
    }

    @Test
    @DisplayName("3. Stale owner cannot delete newer replacement claim after expiry")
    void staleOwner_cannotDeleteNewerClaim() {
        String k = key("stale-del");
        IdempotencyClaimResult claimA = service.claimKey(k, "h1", 60);
        redisTemplate.delete(k); // simulate TTL expiry
        IdempotencyClaimResult claimB = service.claimKey(k, "h1", 60);

        assertThat(service.releaseKey(k, claimA.getOwnerToken())).isFalse();
        assertThat(service.claimKey(k, "h1", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        assertThat(service.releaseKey(k, claimB.getOwnerToken())).isTrue();
    }

    @Test
    @DisplayName("4. Correct owner completes claim (Lua returns 1, clears ownerToken, sets completedByToken)")
    void correctOwner_completesClaim() throws Exception {
        String k = key("complete-ok");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 60);

        String json = objectMapper.writeValueAsString(IdempotencyRecord.builder()
                .key(k)
                .requestHash("h1")
                .ownerToken(null)
                .completedByToken(claim.getOwnerToken())
                .status(IdempotencyStatus.COMPLETED)
                .statusCode(201)
                .contentType("application/json")
                .responseBody("{\"ok\":true}".getBytes(StandardCharsets.UTF_8))
                .createdAt(System.currentTimeMillis())
                .expiresAt(System.currentTimeMillis() + 60_000L)
                .build());

        Long result = redisTemplate.execute(
                IdempotencyService.COMPLETE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                claim.getOwnerToken(),
                json,
                "60");
        assertThat(result).isEqualTo(1L);

        IdempotencyRecord stored = objectMapper.readValue(
                redisTemplate.opsForValue().get(k), IdempotencyRecord.class);
        assertThat(stored.getStatus()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(stored.getOwnerToken()).isNull();
        assertThat(stored.getCompletedByToken()).isEqualTo(claim.getOwnerToken());
    }

    @Test
    @DisplayName("5. Stale owner cannot overwrite newer owner's claim (Lua returns 0)")
    void staleOwner_cannotOverwriteNewerClaim() {
        String k = key("stale-complete");
        IdempotencyClaimResult claimA = service.claimKey(k, "h1", 60);
        redisTemplate.delete(k); // simulate TTL expiry
        IdempotencyClaimResult claimB = service.claimKey(k, "h1", 60);

        assertThat(service.complete(k, "h1", claimA.getOwnerToken(), 201, "application/json",
                "{\"owner\":\"A\"}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(service.claimKey(k, "h1", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        assertThat(service.complete(k, "h1", claimB.getOwnerToken(), 201, "application/json",
                "{\"owner\":\"B\"}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
    }

    @Test
    @DisplayName("6. Completed record cannot be released by wrong owner or completedByToken (Lua returns 0)")
    void completedRecord_cannotBeReleased() {
        String k = key("no-release-completed");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 60);
        assertThat(service.complete(k, "h1", claim.getOwnerToken(), 200, "application/json",
                "{\"done\":true}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);

        Long byWrong = redisTemplate.execute(
                IdempotencyService.RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "other-token");
        Long byOwner = redisTemplate.execute(
                IdempotencyService.RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                claim.getOwnerToken());
        assertThat(byWrong).isEqualTo(0L);
        assertThat(byOwner).isEqualTo(0L);
        assertThat(redisTemplate.opsForValue().get(k)).isNotNull();
    }

    @Test
    @DisplayName("7. Same owner reconciles already COMPLETED record (Lua returns 2 without overwriting data)")
    void sameOwner_reconcilesCompletedRecord_withoutOverwrite() throws Exception {
        String k = key("reconcile-ok");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 60);
        byte[] original = "{\"first\":true}".getBytes(StandardCharsets.UTF_8);
        assertThat(service.complete(k, "h1", claim.getOwnerToken(), 201, "application/json", original, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);

        String attemptOverwrite = objectMapper.writeValueAsString(IdempotencyRecord.builder()
                .key(k)
                .requestHash("h1")
                .ownerToken(null)
                .completedByToken(claim.getOwnerToken())
                .status(IdempotencyStatus.COMPLETED)
                .statusCode(200)
                .contentType("application/json")
                .responseBody("{\"second\":true}".getBytes(StandardCharsets.UTF_8))
                .createdAt(System.currentTimeMillis())
                .expiresAt(System.currentTimeMillis() + 60_000L)
                .build());

        Long result = redisTemplate.execute(
                IdempotencyService.COMPLETE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                claim.getOwnerToken(),
                attemptOverwrite,
                "60");
        assertThat(result).isEqualTo(2L);

        IdempotencyRecord stored = objectMapper.readValue(
                redisTemplate.opsForValue().get(k), IdempotencyRecord.class);
        assertThat(stored.getResponseBody()).isEqualTo(original);
        assertThat(stored.getStatusCode()).isEqualTo(201);

        // Unrelated owner still gets 0L
        Long otherResult = redisTemplate.execute(
                IdempotencyService.COMPLETE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "unrelated-token",
                attemptOverwrite,
                "60");
        assertThat(otherResult).isEqualTo(0L);
    }

    @Test
    @DisplayName("8. Missing key returns -1 and is never recreated")
    void missingKey_isNotRecreated() {
        String k = key("missing");
        Long result = redisTemplate.execute(
                IdempotencyService.COMPLETE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "some-owner",
                "{\"status\":\"COMPLETED\"}",
                "60");
        assertThat(result).isEqualTo(-1L);
        assertThat(redisTemplate.opsForValue().get(k)).isNull();
    }

    @Test
    @DisplayName("9. Malformed JSON remains untouched without raising a Lua error (returns 0)")
    void malformedJson_remainsUntouched() {
        String k = key("malformed");
        String corrupt = "{not-valid-json";
        redisTemplate.opsForValue().set(k, corrupt, Duration.ofSeconds(60));

        Long delResult = redisTemplate.execute(
                IdempotencyService.RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "any-owner");
        Long compResult = redisTemplate.execute(
                IdempotencyService.COMPLETE_IF_OWNED_SCRIPT,
                Collections.singletonList(k),
                "any-owner",
                "{}",
                "60");
        assertThat(delResult).isEqualTo(0L);
        assertThat(compResult).isEqualTo(0L);
        assertThat(redisTemplate.opsForValue().get(k)).isEqualTo(corrupt);
    }

    @Test
    @DisplayName("10. Completion applies Redis EX TTL accurately")
    void completion_appliesRedisTtl() {
        String k = key("ttl-check");
        IdempotencyClaimResult claim = service.claimKey(k, "h1", 120);
        assertThat(service.complete(k, "h1", claim.getOwnerToken(), 200, "application/json",
                "{\"ttl\":true}".getBytes(StandardCharsets.UTF_8), 45))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);

        Long expireSeconds = redisTemplate.getExpire(k, TimeUnit.SECONDS);
        assertThat(expireSeconds).isNotNull().isPositive().isLessThanOrEqualTo(45L);
    }

    @Test
    @DisplayName("11. StringRedisSerializer key/value/ARGV serialization round-trips UTF-8 payloads through Lua")
    void serialization_roundTripsUtf8PayloadThroughLua() {
        String k = key("utf8-roundtrip");
        byte[] utf8Body = "{\"msg\":\"नमस्ते CivicLink — ₹999\"}".getBytes(StandardCharsets.UTF_8);
        IdempotencyClaimResult claim = service.claimKey(k, "h-utf8", 60);

        assertThat(service.complete(k, "h-utf8", claim.getOwnerToken(), 201, "application/json;charset=UTF-8",
                utf8Body, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);

        IdempotencyClaimResult replay = service.claimKey(k, "h-utf8", 60);
        assertThat(replay.getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
        assertThat(replay.getRecord().getResponseBody()).isEqualTo(utf8Body);
    }
}
