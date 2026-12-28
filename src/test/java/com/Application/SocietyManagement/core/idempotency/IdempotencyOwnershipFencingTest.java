package com.Application.SocietyManagement.core.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Deterministic regression tests for F-06 (idempotency claim ownership fencing).
 *
 * Note: Redis-backed tests below use a simulated atomic RedisTemplate.execute
 * stub (not a real Redis server), because Redis/Docker is unavailable locally.
 */
@DisplayName("F-06: Idempotency Claim Ownership Token & Fencing Tests")
class IdempotencyOwnershipFencingTest {

    private ObjectMapper objectMapper;
    private Map<String, String> simulatedRedis;
    private RedisTemplate<String, String> redisTemplate;
    private IdempotencyService redisService;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        simulatedRedis = new HashMap<>();
        redisTemplate = mock(RedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            String value = inv.getArgument(1);
            synchronized (simulatedRedis) {
                if (simulatedRedis.containsKey(key)) {
                    return false;
                }
                simulatedRedis.put(key, value);
                return true;
            }
        });
        when(valueOps.get(anyString())).thenAnswer(inv -> {
            synchronized (simulatedRedis) {
                return simulatedRedis.get(inv.getArgument(0));
            }
        });
        when(redisTemplate.execute(any(RedisScript.class), any(List.class), any(Object[].class))).thenAnswer(inv -> {
            RedisScript<?> script = inv.getArgument(0);
            List<String> keys = inv.getArgument(1);
            String key = keys.get(0);
            String ownerToken = (String) inv.getArguments()[2];
            synchronized (simulatedRedis) {
                String raw = simulatedRedis.get(key);
                if (raw == null) {
                    return script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT ? -1L : 0L;
                }
                IdempotencyRecord rec;
                try {
                    rec = objectMapper.readValue(raw, IdempotencyRecord.class);
                } catch (Exception e) {
                    return 0L;
                }
                if (rec == null) {
                    return 0L;
                }
                if (script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT
                        && rec.getStatus() == IdempotencyStatus.COMPLETED
                        && ownerToken.equals(rec.getCompletedByToken())) {
                    return 2L;
                }
                if (rec.getStatus() != IdempotencyStatus.IN_PROGRESS
                        || !ownerToken.equals(rec.getOwnerToken())) {
                    return 0L;
                }
                if (script == IdempotencyService.RELEASE_IF_OWNED_SCRIPT) {
                    simulatedRedis.remove(key);
                    return 1L;
                }
                if (script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT) {
                    simulatedRedis.put(key, (String) inv.getArguments()[3]);
                    return 1L;
                }
                return 0L;
            }
        });

        redisService = new IdempotencyService(redisTemplate, objectMapper);
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Test 1 (Redis stub): Stale owner A cannot release B's replacement IN_PROGRESS claim after expiry")
    void staleRelease_afterExpiration_cannotDeleteNewerClaim() {
        IdempotencyClaimResult claimA = redisService.claimKey("k", "hash", 60);
        assertThat(claimA.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(claimA.getOwnerToken()).isNotBlank();

        // Deterministically simulate TTL expiry in Redis
        synchronized (simulatedRedis) {
            simulatedRedis.remove("k");
        }

        IdempotencyClaimResult claimB = redisService.claimKey("k", "hash", 60);
        assertThat(claimB.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(claimB.getOwnerToken()).isNotEqualTo(claimA.getOwnerToken());

        // Stale A calls release with token A -> MUST NOT delete B's claim
        assertThat(redisService.releaseKey("k", claimA.getOwnerToken())).isFalse();
        assertThat(redisService.claimKey("k", "hash", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    @DisplayName("Test 2 (Redis stub): Stale owner A cannot complete or overwrite B's claim after expiry")
    void staleCompletion_afterExpiration_cannotOverwriteNewerClaim() {
        IdempotencyClaimResult claimA = redisService.claimKey("k", "hash", 60);
        synchronized (simulatedRedis) {
            simulatedRedis.remove("k");
        }
        IdempotencyClaimResult claimB = redisService.claimKey("k", "hash", 60);

        IdempotencyService.CompletionStatus staleStatus = redisService.complete(
                "k", "hash", claimA.getOwnerToken(), 201, "application/json",
                "{\"owner\":\"A\"}".getBytes(StandardCharsets.UTF_8), 60);
        assertThat(staleStatus).isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(redisService.claimKey("k", "hash", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);

        // B still owns the claim and can complete normally
        assertThat(redisService.complete(
                "k", "hash", claimB.getOwnerToken(), 201, "application/json",
                "{\"owner\":\"B\"}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        IdempotencyClaimResult replay = redisService.claimKey("k", "hash", 60);
        assertThat(replay.getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
        assertThat(new String(replay.getRecord().getResponseBody(), StandardCharsets.UTF_8))
                .isEqualTo("{\"owner\":\"B\"}");
    }

    @Test
    @DisplayName("Test 3 (Redis stub): Correct owner can release its IN_PROGRESS claim so key can be reclaimed")
    void correctOwner_canReleaseClaim_andKeyCanBeReclaimed() {
        IdempotencyClaimResult claimA = redisService.claimKey("k", "hash", 60);
        assertThat(redisService.releaseKey("k", claimA.getOwnerToken())).isTrue();

        IdempotencyClaimResult claimB = redisService.claimKey("k", "hash", 60);
        assertThat(claimB.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(claimB.getOwnerToken()).isNotEqualTo(claimA.getOwnerToken());
    }

    @Test
    @DisplayName("Test 4 (Redis stub): Correct owner completes; replay works and never exposes ownerToken in headers/body")
    void correctOwner_canComplete_andFilterNeverExposesOwnerToken() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("u1", "n/a", List.of()));
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        IdempotencyFilter filter = new IdempotencyFilter(redisService, mapping, objectMapper);

        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req1.setContentType("application/json");
        req1.addHeader("Idempotency-Key", "k-no-leak");
        req1.setContent("{\"title\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(req1, res1, (rq, rs) -> {
            jakarta.servlet.http.HttpServletResponse httpRes = (jakarta.servlet.http.HttpServletResponse) rs;
            httpRes.setStatus(201);
            httpRes.setContentType("application/json");
            httpRes.getOutputStream().write("{\"id\":\"c-1\"}".getBytes(StandardCharsets.UTF_8));
        });

        assertThat(res1.getStatus()).isEqualTo(201);
        assertThat(res1.getHeaderNames()).doesNotContain("ownerToken", "Owner-Token");
        assertThat(res1.getContentAsString()).isEqualTo("{\"id\":\"c-1\"}");

        // Verify stored COMPLETED record cleared ownerToken
        String storedJson = simulatedRedis.values().iterator().next();
        IdempotencyRecord stored = objectMapper.readValue(storedJson, IdempotencyRecord.class);
        assertThat(stored.getStatus()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(stored.getOwnerToken()).isNull();

        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req2.setContentType("application/json");
        req2.addHeader("Idempotency-Key", "k-no-leak");
        req2.setContent("{\"title\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, (rq, rs) -> {
            throw new AssertionError("Should have replayed cached response");
        });

        assertThat(res2.getStatus()).isEqualTo(201);
        assertThat(res2.getHeader("Idempotent-Replayed")).isEqualTo("true");
        assertThat(res2.getHeaderNames()).doesNotContain("ownerToken", "Owner-Token");
        assertThat(res2.getContentAsString()).isEqualTo("{\"id\":\"c-1\"}");
    }

    @Test
    @DisplayName("Test 5 (Redis stub): Wrong owner (and even former owner) cannot release or overwrite a COMPLETED record")
    void wrongOwner_cannotReleaseOrOverwriteCompletedRecord() {
        IdempotencyClaimResult claimA = redisService.claimKey("k", "hash", 60);
        assertThat(redisService.complete(
                "k", "hash", claimA.getOwnerToken(), 201, "application/json",
                "{\"done\":true}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);

        assertThat(redisService.releaseKey("k", "other-owner-token")).isFalse();
        assertThat(redisService.releaseKey("k", claimA.getOwnerToken())).isFalse();
        assertThat(redisService.complete(
                "k", "hash", "other-owner-token", 200, "application/json",
                "{\"evil\":true}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);

        IdempotencyClaimResult replay = redisService.claimKey("k", "hash", 60);
        assertThat(replay.getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
        assertThat(replay.getOwnerToken()).isNull();
        assertThat(new String(replay.getRecord().getResponseBody(), StandardCharsets.UTF_8))
                .isEqualTo("{\"done\":true}");
    }

    @Test
    @DisplayName("Test 6 (Redis stub): Concurrent stale-release race after expiry preserves B's active claim")
    void concurrentStaleReleaseRace_preservesNewerClaim() throws Exception {
        IdempotencyClaimResult claimA = redisService.claimKey("race", "hash", 60);
        synchronized (simulatedRedis) {
            simulatedRedis.remove("race");
        }

        CountDownLatch bClaimed = new CountDownLatch(1);
        CountDownLatch startStaleRelease = new CountDownLatch(1);
        AtomicBoolean staleDeleted = new AtomicBoolean(true);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<IdempotencyClaimResult> bFuture = pool.submit(() -> {
                IdempotencyClaimResult b = redisService.claimKey("race", "hash", 60);
                bClaimed.countDown();
                return b;
            });
            Future<?> aFuture = pool.submit(() -> {
                try {
                    startStaleRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                staleDeleted.set(redisService.releaseKey("race", claimA.getOwnerToken()));
            });

            assertThat(bClaimed.await(5, TimeUnit.SECONDS)).isTrue();
            startStaleRelease.countDown();
            aFuture.get(5, TimeUnit.SECONDS);
            IdempotencyClaimResult claimB = bFuture.get(5, TimeUnit.SECONDS);

            assertThat(claimB.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
            assertThat(staleDeleted.get()).isFalse();
            // Request C must see B's IN_PROGRESS claim (no duplicate execution window opened)
            assertThat(redisService.claimKey("race", "hash", 60).getType())
                    .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        }
    }

    @Test
    @DisplayName("Test 7 (Fallback): Ownership fencing preserves newer claim, completed body, and exact byte accounting")
    void fallbackOwnershipFencing_preservesNewerClaimAndByteAccounting() {
        IdempotencyService fallback = new IdempotencyService(null, objectMapper);
        fallback.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5), 256, 1024);

        IdempotencyClaimResult claimA = fallback.claimKey("fb-k", "hash", 60);
        assertThat(claimA.getOwnerToken()).isNotBlank();

        // Deterministically expire A without Thread.sleep
        forceExpireFallbackEntry(fallback, "fb-k");

        IdempotencyClaimResult claimB = fallback.claimKey("fb-k", "hash", 60);
        assertThat(claimB.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(claimB.getOwnerToken()).isNotEqualTo(claimA.getOwnerToken());

        // Stale A cannot release or complete B
        assertThat(fallback.releaseKey("fb-k", claimA.getOwnerToken())).isFalse();
        assertThat(fallback.complete("fb-k", "hash", claimA.getOwnerToken(), 201, "application/json",
                "{\"owner\":\"A\"}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(fallback.getInMemoryResponseBytes()).isZero();
        assertThat(fallback.claimKey("fb-k", "hash", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);

        // B completes with 13-byte payload; neither A nor B can release or overwrite it afterwards
        byte[] bodyB = "{\"owner\":\"B\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(fallback.complete("fb-k", "hash", claimB.getOwnerToken(), 201, "application/json", bodyB, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        assertThat(fallback.getInMemoryResponseBytes()).isEqualTo(bodyB.length);
        assertThat(fallback.releaseKey("fb-k", claimA.getOwnerToken())).isFalse();
        assertThat(fallback.releaseKey("fb-k", claimB.getOwnerToken())).isFalse();
        assertThat(fallback.complete("fb-k", "hash", claimA.getOwnerToken(), 200, "application/json",
                "{\"owner\":\"X\"}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(fallback.getInMemoryResponseBytes()).isEqualTo(bodyB.length);

        IdempotencyClaimResult replay = fallback.claimKey("fb-k", "hash", 60);
        assertThat(replay.getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
        assertThat(replay.getRecord().getResponseBody()).isEqualTo(bodyB);
        assertThat(replay.getRecord().getOwnerToken()).isNull();
    }

    @Test
    @DisplayName("Expired Redis claim (-1L) is NOT resurrected by stale complete; missing token fails closed")
    void expiredRedisClaim_notResurrected_andMissingTokenFailsClosed() {
        IdempotencyClaimResult claimA = redisService.claimKey("exp", "hash", 60);
        synchronized (simulatedRedis) {
            simulatedRedis.remove("exp");
        }

        assertThat(redisService.complete(
                "exp", "hash", claimA.getOwnerToken(), 201, "application/json",
                "{}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(simulatedRedis).isEmpty();

        assertThat(redisService.releaseKey("exp", null)).isFalse();
        assertThat(redisService.releaseKey("exp", "   ")).isFalse();
        assertThat(redisService.complete("exp", "hash", null, 200, "application/json", new byte[0], 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);

        // Malformed Redis JSON leaves record untouched (script returns 0L)
        synchronized (simulatedRedis) {
            simulatedRedis.put("corrupt", "not-json{{{");
        }
        assertThat(redisService.releaseKey("corrupt", claimA.getOwnerToken())).isFalse();
        assertThat(redisService.complete("corrupt", "hash", claimA.getOwnerToken(), 200, "application/json",
                new byte[0], 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(simulatedRedis).containsKey("corrupt");
    }

    @SuppressWarnings("unchecked")
    private static void forceExpireFallbackEntry(IdempotencyService service, String key) {
        Map<String, IdempotencyRecord> store =
                (Map<String, IdempotencyRecord>) ReflectionTestUtils.getField(service, "inMemoryStore");
        assertThat(store).isNotNull();
        IdempotencyRecord record = store.get(key);
        assertThat(record).isNotNull();
        record.setExpiresAt(System.currentTimeMillis() - 10L);
    }
}
