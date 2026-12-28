package com.Application.SocietyManagement.core.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service managing idempotency records with primary Redis backing and a
 * bounded, TTL-expiring, thread-safe in-memory fallback when Redis is absent
 * or unreachable (fail-open availability trade-off with explicit observability).
 */
@Slf4j
@Service
public class IdempotencyService {

    public enum CompletionStatus {
        COMPLETED,
        ALREADY_COMPLETED_BY_OWNER,
        OWNERSHIP_MISMATCH,
        COMPLETION_UNCONFIRMED
    }

    // Atomic compare-and-delete: deletes only when status is IN_PROGRESS and ownerToken matches.
    // Returns 1 if deleted, 0 otherwise.
    static final DefaultRedisScript<Long> RELEASE_IF_OWNED_SCRIPT = createLongScript(
            "local raw = redis.call('GET', KEYS[1]) "
                    + "if not raw then return 0 end "
                    + "local ok, rec = pcall(cjson.decode, raw) "
                    + "if not ok or type(rec) ~= 'table' then return 0 end "
                    + "if rec['status'] ~= 'IN_PROGRESS' or rec['ownerToken'] ~= ARGV[1] then return 0 end "
                    + "return redis.call('DEL', KEYS[1])");

    // Atomic compare-and-complete with same-owner reconciliation:
    //   1 = transitioned IN_PROGRESS -> COMPLETED
    //   2 = already COMPLETED by the exact same owner token (no overwrite)
    //   0 = different owner, unrelated COMPLETED record, or malformed JSON
    //  -1 = key absent in Redis (expired or claimed in fallback)
    static final DefaultRedisScript<Long> COMPLETE_IF_OWNED_SCRIPT = createLongScript(
            "local raw = redis.call('GET', KEYS[1]) "
                    + "if not raw then return -1 end "
                    + "local ok, rec = pcall(cjson.decode, raw) "
                    + "if not ok or type(rec) ~= 'table' then return 0 end "
                    + "if rec['status'] == 'COMPLETED' and rec['completedByToken'] == ARGV[1] then return 2 end "
                    + "if rec['status'] ~= 'IN_PROGRESS' or rec['ownerToken'] ~= ARGV[1] then return 0 end "
                    + "redis.call('SET', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3])) "
                    + "return 1");

    static final int DEFAULT_COMPLETE_MAX_ATTEMPTS = 3;
    static final Duration DEFAULT_COMPLETE_RETRY_BACKOFF = Duration.ofMillis(75);
    static final int DEFAULT_FALLBACK_MAX_ENTRIES = 10_000;
    static final int DEFAULT_FALLBACK_MAX_RESPONSE_BODY_SIZE = 262_144; // 256 KiB
    static final long DEFAULT_FALLBACK_MAX_TOTAL_RESPONSE_BYTES = 16L * 1024L * 1024L; // 16 MiB
    static final Duration DEFAULT_FALLBACK_TTL = Duration.ofHours(24);
    static final Duration DEFAULT_FALLBACK_CLEANUP_INTERVAL = Duration.ofMinutes(5);

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final Map<String, IdempotencyRecord> inMemoryStore = new ConcurrentHashMap<>();
    private final Object fallbackLock = new Object();

    private MeterRegistry meterRegistry;

    @Value("${app.idempotency.fallback.max-entries:10000}")
    private int fallbackMaxEntries = DEFAULT_FALLBACK_MAX_ENTRIES;

    @Value("${app.idempotency.fallback.max-response-body-size:262144}")
    private int fallbackMaxResponseBodySize = DEFAULT_FALLBACK_MAX_RESPONSE_BODY_SIZE;

    @Value("${app.idempotency.fallback.max-total-response-bytes:16777216}")
    private long fallbackMaxTotalResponseBytes = DEFAULT_FALLBACK_MAX_TOTAL_RESPONSE_BYTES;

    @Value("${app.idempotency.fallback.ttl:24h}")
    private Duration fallbackTtl = DEFAULT_FALLBACK_TTL;

    @Value("${app.idempotency.fallback.cleanup-interval:5m}")
    private Duration fallbackCleanupInterval = DEFAULT_FALLBACK_CLEANUP_INTERVAL;

    @Value("${app.idempotency.redis.complete-max-attempts:3}")
    private int completeMaxAttempts = DEFAULT_COMPLETE_MAX_ATTEMPTS;

    @Value("${app.idempotency.redis.complete-retry-backoff:75ms}")
    private Duration completeRetryBackoff = DEFAULT_COMPLETE_RETRY_BACKOFF;

    private long inMemoryResponseBytes = 0L;
    private volatile long lastCleanupMs = 0L;

    public IdempotencyService(
            @Autowired(required = false) RedisTemplate<String, String> redisTemplate,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    void validateFallbackConfiguration() {
        configureFallback(
                fallbackMaxEntries,
                fallbackTtl,
                fallbackCleanupInterval,
                fallbackMaxResponseBodySize,
                fallbackMaxTotalResponseBytes);
        configureCompletionRetry(completeMaxAttempts, completeRetryBackoff);
    }

    void configureCompletionRetry(int maxAttempts, Duration backoff) {
        if (maxAttempts <= 0) {
            log.warn("Invalid app.idempotency.redis.complete-max-attempts={} (must be > 0); defaulting to {}",
                    maxAttempts, DEFAULT_COMPLETE_MAX_ATTEMPTS);
            this.completeMaxAttempts = DEFAULT_COMPLETE_MAX_ATTEMPTS;
        } else {
            this.completeMaxAttempts = maxAttempts;
        }

        if (backoff == null || backoff.isNegative()) {
            log.warn("Invalid app.idempotency.redis.complete-retry-backoff={} (must be >= 0); defaulting to {}",
                    backoff, DEFAULT_COMPLETE_RETRY_BACKOFF);
            this.completeRetryBackoff = DEFAULT_COMPLETE_RETRY_BACKOFF;
        } else {
            this.completeRetryBackoff = backoff;
        }
    }

    void configureFallback(int maxEntries, Duration ttl, Duration cleanupInterval) {
        configureFallback(
                maxEntries,
                ttl,
                cleanupInterval,
                fallbackMaxResponseBodySize,
                fallbackMaxTotalResponseBytes);
    }

    void configureFallback(
            int maxEntries,
            Duration ttl,
            Duration cleanupInterval,
            int maxResponseBodySize,
            long maxTotalResponseBytes) {
        if (maxEntries <= 0) {
            log.warn("Invalid app.idempotency.fallback.max-entries={} (must be > 0); defaulting to {}",
                    maxEntries, DEFAULT_FALLBACK_MAX_ENTRIES);
            this.fallbackMaxEntries = DEFAULT_FALLBACK_MAX_ENTRIES;
        } else {
            this.fallbackMaxEntries = maxEntries;
        }

        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            log.warn("Invalid app.idempotency.fallback.ttl={} (must be > 0); defaulting to {}",
                    ttl, DEFAULT_FALLBACK_TTL);
            this.fallbackTtl = DEFAULT_FALLBACK_TTL;
        } else {
            this.fallbackTtl = ttl;
        }

        if (cleanupInterval == null || cleanupInterval.isZero() || cleanupInterval.isNegative()) {
            log.warn("Invalid app.idempotency.fallback.cleanup-interval={} (must be > 0); defaulting to {}",
                    cleanupInterval, DEFAULT_FALLBACK_CLEANUP_INTERVAL);
            this.fallbackCleanupInterval = DEFAULT_FALLBACK_CLEANUP_INTERVAL;
        } else {
            this.fallbackCleanupInterval = cleanupInterval;
        }

        if (maxResponseBodySize <= 0) {
            log.warn("Invalid app.idempotency.fallback.max-response-body-size={} (must be > 0); defaulting to {}",
                    maxResponseBodySize, DEFAULT_FALLBACK_MAX_RESPONSE_BODY_SIZE);
            this.fallbackMaxResponseBodySize = DEFAULT_FALLBACK_MAX_RESPONSE_BODY_SIZE;
        } else {
            this.fallbackMaxResponseBodySize = maxResponseBodySize;
        }

        if (maxTotalResponseBytes <= 0) {
            log.warn("Invalid app.idempotency.fallback.max-total-response-bytes={} (must be > 0); defaulting to {}",
                    maxTotalResponseBytes, DEFAULT_FALLBACK_MAX_TOTAL_RESPONSE_BYTES);
            this.fallbackMaxTotalResponseBytes = DEFAULT_FALLBACK_MAX_TOTAL_RESPONSE_BYTES;
        } else {
            this.fallbackMaxTotalResponseBytes = maxTotalResponseBytes;
        }
    }

    private void recordRedisFallback(String operation, Exception e) {
        if (meterRegistry != null) {
            meterRegistry.counter("idempotency.redis.fallback", "operation", operation).increment();
        }
        log.warn("component=idempotency operation={} mode=in_memory_fallback fail_open=true error_type={} message={}",
                operation, e.getClass().getSimpleName(), e.getMessage());
    }

    private void recordCapacityExhausted(int unexpiredEntries) {
        if (meterRegistry != null) {
            meterRegistry.counter("idempotency.fallback.capacity_exhausted").increment();
        }
        log.warn("component=idempotency operation=claimKey mode=fallback_capacity_exhausted max_entries={} unexpired_entries={} used_bytes={} max_total_bytes={}",
                fallbackMaxEntries, unexpiredEntries, inMemoryResponseBytes, fallbackMaxTotalResponseBytes);
    }

    private void recordResponseBudgetExhausted(String reason, long responseBytes) {
        if (meterRegistry != null) {
            meterRegistry.counter("idempotency.fallback.response_budget_exhausted", "reason", reason).increment();
        }
        log.warn("component=idempotency operation=complete mode=fallback_response_not_cached reason={} response_bytes={} max_entry_bytes={} used_bytes={} max_total_bytes={}",
                reason, responseBytes, fallbackMaxResponseBodySize, inMemoryResponseBytes, fallbackMaxTotalResponseBytes);
    }

    private void recordCompletionUnconfirmed(String reason, int attempts, Exception e) {
        if (meterRegistry != null) {
            meterRegistry.counter("idempotency.completion.unconfirmed", "reason", reason).increment();
        }
        log.error("component=idempotency operation=complete result=completion_unconfirmed reason={} attempts={} error_type={} message={}",
                reason,
                attempts,
                e != null ? e.getClass().getSimpleName() : "none",
                e != null ? e.getMessage() : "none");
    }

    private static DefaultRedisScript<Long> createLongScript(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(lua);
        script.setResultType(Long.class);
        return script;
    }

    /**
     * Atomically claims an idempotency key or returns the status of an existing request.
     * Every successful {@code NEW_OPERATION} receives a unique per-claim ownership token
     * that must be supplied to {@link #complete} and {@link #releaseKey}.
     */
    public IdempotencyClaimResult claimKey(String scopedKey, String requestHash, long ttlSeconds) {
        long now = System.currentTimeMillis();
        long redisTtlSeconds = ttlSeconds > 0 ? ttlSeconds : DEFAULT_FALLBACK_TTL.toSeconds();
        long expiresAt = now + (redisTtlSeconds * 1000L);
        String ownerToken = UUID.randomUUID().toString();

        if (redisTemplate != null) {
            try {
                IdempotencyRecord inProgressRecord = IdempotencyRecord.builder()
                        .key(scopedKey)
                        .requestHash(requestHash)
                        .ownerToken(ownerToken)
                        .status(IdempotencyStatus.IN_PROGRESS)
                        .createdAt(now)
                        .expiresAt(expiresAt)
                        .build();

                String inProgressJson = objectMapper.writeValueAsString(inProgressRecord);
                // Retry once if the key expired between setIfAbsent(false) and get(null)
                for (int attempt = 0; attempt < 2; attempt++) {
                    Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                            scopedKey,
                            inProgressJson,
                            Duration.ofSeconds(redisTtlSeconds)
                    );

                    if (Boolean.TRUE.equals(acquired)) {
                        return IdempotencyClaimResult.newOperation(ownerToken);
                    }

                    String existingJson = redisTemplate.opsForValue().get(scopedKey);
                    if (existingJson != null) {
                        IdempotencyRecord existing = objectMapper.readValue(existingJson, IdempotencyRecord.class);
                        if (!requestHash.equals(existing.getRequestHash())) {
                            return IdempotencyClaimResult.payloadMismatch();
                        }
                        if (existing.getStatus() == IdempotencyStatus.IN_PROGRESS) {
                            return IdempotencyClaimResult.inProgress();
                        }
                        return IdempotencyClaimResult.completed(existing);
                    }
                }
                return IdempotencyClaimResult.inProgress();
            } catch (Exception e) {
                recordRedisFallback("claimKey", e);
            }
        }

        // Bounded, thread-safe in-memory fallback
        long fallbackExpiresAt = now + computeEffectiveFallbackTtlMs(ttlSeconds);
        synchronized (fallbackLock) {
            maybeCleanupExpired(now);

            IdempotencyRecord existing = inMemoryStore.get(scopedKey);
            if (existing != null && existing.getExpiresAt() > now) {
                if (!requestHash.equals(existing.getRequestHash())) {
                    return IdempotencyClaimResult.payloadMismatch();
                }
                if (existing.getStatus() == IdempotencyStatus.IN_PROGRESS) {
                    return IdempotencyClaimResult.inProgress();
                }
                return IdempotencyClaimResult.completed(existing);
            }

            IdempotencyRecord inProgressRecord = IdempotencyRecord.builder()
                    .key(scopedKey)
                    .requestHash(requestHash)
                    .ownerToken(ownerToken)
                    .status(IdempotencyStatus.IN_PROGRESS)
                    .createdAt(now)
                    .expiresAt(fallbackExpiresAt)
                    .build();

            // Replacing an expired entry with the same key does not increase map size; release its bytes first.
            if (existing != null) {
                inMemoryResponseBytes -= bodySize(existing);
                inMemoryStore.put(scopedKey, inProgressRecord);
                return IdempotencyClaimResult.newOperation(ownerToken);
            }

            if (!ensureFallbackCapacityLocked(now)) {
                recordCapacityExhausted(inMemoryStore.size());
                return IdempotencyClaimResult.capacityExhausted();
            }

            inMemoryStore.put(scopedKey, inProgressRecord);
            return IdempotencyClaimResult.newOperation(ownerToken);
        }
    }

    /**
     * Marks an owned {@code IN_PROGRESS} idempotent operation as completed, caching the final response.
     * Ownership verification is atomic on Redis (Lua script) and synchronized under {@code fallbackLock}
     * in memory; stale or mismatched tokens cannot overwrite newer claims or completed records.
     */
    public CompletionStatus complete(
            String scopedKey,
            String requestHash,
            String ownerToken,
            int statusCode,
            String contentType,
            byte[] responseBody,
            long ttlSeconds) {
        if (ownerToken == null || ownerToken.isBlank()) {
            log.warn("component=idempotency operation=complete result=ownership_mismatch reason=missing_owner_token");
            return CompletionStatus.OWNERSHIP_MISMATCH;
        }

        long now = System.currentTimeMillis();
        long redisTtlSeconds = ttlSeconds > 0 ? ttlSeconds : DEFAULT_FALLBACK_TTL.toSeconds();

        IdempotencyRecord redisRecord = IdempotencyRecord.builder()
                .key(scopedKey)
                .requestHash(requestHash)
                .ownerToken(null)
                .completedByToken(ownerToken)
                .status(IdempotencyStatus.COMPLETED)
                .statusCode(statusCode)
                .contentType(contentType)
                .responseBody(responseBody)
                .createdAt(now)
                .expiresAt(now + (redisTtlSeconds * 1000L))
                .build();

        boolean redisUnavailable = false;
        int attemptsUsed = 0;
        Exception lastRedisError = null;

        if (redisTemplate != null) {
            String json;
            try {
                json = objectMapper.writeValueAsString(redisRecord);
            } catch (Exception e) {
                recordRedisFallback("complete", e);
                return completeFallbackIfOwned(
                        scopedKey, requestHash, ownerToken, statusCode, contentType, responseBody, ttlSeconds, now,
                        true, 1, e);
            }

            int maxAttempts = Math.max(1, completeMaxAttempts);
            long baseBackoffMs = completeRetryBackoff != null && !completeRetryBackoff.isNegative()
                    ? completeRetryBackoff.toMillis()
                    : DEFAULT_COMPLETE_RETRY_BACKOFF.toMillis();

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                attemptsUsed = attempt;
                try {
                    Long result = redisTemplate.execute(
                            COMPLETE_IF_OWNED_SCRIPT,
                            Collections.singletonList(scopedKey),
                            ownerToken,
                            json,
                            String.valueOf(redisTtlSeconds));
                    if (Long.valueOf(1L).equals(result)) {
                        if (attempt > 1) {
                            log.info("component=idempotency operation=complete result=retry_succeeded store=redis attempts={}",
                                    attempt);
                        }
                        // Clean up any matching stale fallback IN_PROGRESS entry owned by this same claim
                        removeFallbackEntryIfOwned(scopedKey, ownerToken);
                        return CompletionStatus.COMPLETED;
                    }
                    if (Long.valueOf(2L).equals(result)) {
                        log.info("component=idempotency operation=complete result=already_completed_by_owner store=redis attempts={}",
                                attempt);
                        removeFallbackEntryIfOwned(scopedKey, ownerToken);
                        return CompletionStatus.ALREADY_COMPLETED_BY_OWNER;
                    }
                    if (Long.valueOf(-1L).equals(result)) {
                        // Key is absent in Redis: complete in fallback ONLY if this exact owner holds an
                        // unexpired IN_PROGRESS (or already COMPLETED by same owner) record in fallback RAM.
                        // Never recreate an absent/expired Redis claim.
                        return completeFallbackIfOwned(
                                scopedKey, requestHash, ownerToken, statusCode, contentType, responseBody, ttlSeconds,
                                now, false, attempt, null);
                    }
                    // Explicit ownership mismatch (0L) or unexpected null: never retry.
                    log.warn("component=idempotency operation=complete result=ownership_mismatch store=redis");
                    return CompletionStatus.OWNERSHIP_MISMATCH;
                } catch (Exception e) {
                    lastRedisError = e;
                    if (attempt < maxAttempts) {
                        log.warn("component=idempotency operation=complete result=retrying attempt={} max_attempts={} error_type={}",
                                attempt, maxAttempts, e.getClass().getSimpleName());
                        if (baseBackoffMs > 0 && !sleepBackoff(baseBackoffMs * attempt)) {
                            redisUnavailable = true;
                            break;
                        }
                    } else {
                        redisUnavailable = true;
                    }
                }
            }

            if (redisUnavailable && lastRedisError != null) {
                recordRedisFallback("complete", lastRedisError);
            }
        }

        return completeFallbackIfOwned(
                scopedKey, requestHash, ownerToken, statusCode, contentType, responseBody, ttlSeconds, now,
                redisUnavailable, attemptsUsed, lastRedisError);
    }

    private static boolean sleepBackoff(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private CompletionStatus completeFallbackIfOwned(
            String scopedKey,
            String requestHash,
            String ownerToken,
            int statusCode,
            String contentType,
            byte[] responseBody,
            long ttlSeconds,
            long now,
            boolean redisUnavailable,
            int attempts,
            Exception lastRedisError) {
        byte[] bodyCopy = (responseBody != null && responseBody.length > 0) ? responseBody.clone() : null;
        long newBodyBytes = bodyCopy != null ? bodyCopy.length : 0L;
        long fallbackExpiresAt = now + computeEffectiveFallbackTtlMs(ttlSeconds);

        synchronized (fallbackLock) {
            evictExpiredLocked(now);
            lastCleanupMs = now;

            IdempotencyRecord existing = inMemoryStore.get(scopedKey);
            if (existing != null
                    && existing.getStatus() == IdempotencyStatus.COMPLETED
                    && ownerToken.equals(existing.getCompletedByToken())) {
                log.info("component=idempotency operation=complete result=already_completed_by_owner store=fallback");
                return CompletionStatus.ALREADY_COMPLETED_BY_OWNER;
            }
            if (existing == null
                    || existing.getStatus() != IdempotencyStatus.IN_PROGRESS
                    || !ownerToken.equals(existing.getOwnerToken())) {
                if (redisUnavailable) {
                    recordCompletionUnconfirmed("redis_unavailable", attempts, lastRedisError);
                    return CompletionStatus.COMPLETION_UNCONFIRMED;
                }
                log.warn("component=idempotency operation=complete result=ownership_mismatch store=fallback");
                return CompletionStatus.OWNERSHIP_MISMATCH;
            }

            long existingBytes = bodySize(existing);
            boolean retainBody = true;
            String omitReason = null;

            if (newBodyBytes > fallbackMaxResponseBodySize) {
                retainBody = false;
                omitReason = "entry_too_large";
            } else if ((inMemoryResponseBytes - existingBytes) + newBodyBytes > fallbackMaxTotalResponseBytes) {
                retainBody = false;
                omitReason = "total_budget_exceeded";
            }

            if (!retainBody) {
                recordResponseBudgetExhausted(omitReason, newBodyBytes);
                IdempotencyRecord metadataOnly = IdempotencyRecord.builder()
                        .key(scopedKey)
                        .requestHash(requestHash)
                        .ownerToken(null)
                        .completedByToken(ownerToken)
                        .status(IdempotencyStatus.COMPLETED)
                        .statusCode(statusCode)
                        .contentType(contentType)
                        .responseBody(null)
                        .responseBodyOmitted(true)
                        .createdAt(now)
                        .expiresAt(fallbackExpiresAt)
                        .build();
                inMemoryResponseBytes -= existingBytes;
                inMemoryStore.put(scopedKey, metadataOnly);
                return CompletionStatus.COMPLETED;
            }

            IdempotencyRecord fallbackRecord = IdempotencyRecord.builder()
                    .key(scopedKey)
                    .requestHash(requestHash)
                    .ownerToken(null)
                    .completedByToken(ownerToken)
                    .status(IdempotencyStatus.COMPLETED)
                    .statusCode(statusCode)
                    .contentType(contentType)
                    .responseBody(bodyCopy)
                    .responseBodyOmitted(false)
                    .createdAt(now)
                    .expiresAt(fallbackExpiresAt)
                    .build();

            inMemoryResponseBytes = (inMemoryResponseBytes - existingBytes) + newBodyBytes;
            inMemoryStore.put(scopedKey, fallbackRecord);
            return CompletionStatus.COMPLETED;
        }
    }

    /**
     * Releases an owned {@code IN_PROGRESS} idempotency claim so future requests can retry.
     * Deletion is atomic on Redis (Lua compare-and-delete) and synchronized under {@code fallbackLock}
     * in memory; newer claims and completed records are never deleted by a stale owner.
     */
    public boolean releaseKey(String scopedKey, String ownerToken) {
        if (ownerToken == null || ownerToken.isBlank()) {
            log.warn("component=idempotency operation=releaseKey result=ownership_mismatch reason=missing_owner_token");
            return false;
        }

        boolean releasedInRedis = false;
        if (redisTemplate != null) {
            try {
                Long deleted = redisTemplate.execute(
                        RELEASE_IF_OWNED_SCRIPT,
                        Collections.singletonList(scopedKey),
                        ownerToken);
                releasedInRedis = Long.valueOf(1L).equals(deleted);
            } catch (Exception e) {
                recordRedisFallback("releaseKey", e);
            }
        }
        boolean releasedInFallback = removeFallbackEntryIfOwned(scopedKey, ownerToken);
        return releasedInRedis || releasedInFallback;
    }

    /**
     * Clear all in-memory entries (useful for test isolation).
     */
    public void clearInMemoryStore() {
        synchronized (fallbackLock) {
            inMemoryStore.clear();
            inMemoryResponseBytes = 0L;
            lastCleanupMs = 0L;
        }
    }

    int getInMemoryStoreSize() {
        synchronized (fallbackLock) {
            return inMemoryStore.size();
        }
    }

    long getInMemoryResponseBytes() {
        synchronized (fallbackLock) {
            return inMemoryResponseBytes;
        }
    }

    int evictExpiredInMemory(long now) {
        synchronized (fallbackLock) {
            return evictExpiredLocked(now);
        }
    }

    private boolean removeFallbackEntryIfOwned(String scopedKey, String ownerToken) {
        synchronized (fallbackLock) {
            IdempotencyRecord existing = inMemoryStore.get(scopedKey);
            if (existing == null
                    || existing.getStatus() != IdempotencyStatus.IN_PROGRESS
                    || !ownerToken.equals(existing.getOwnerToken())) {
                return false;
            }
            inMemoryResponseBytes -= bodySize(existing);
            inMemoryStore.remove(scopedKey);
            return true;
        }
    }

    private static long bodySize(IdempotencyRecord record) {
        if (record == null || record.getResponseBody() == null) {
            return 0L;
        }
        return record.getResponseBody().length;
    }

    private long computeEffectiveFallbackTtlMs(long requestedTtlSeconds) {
        long maxMs = fallbackTtl.toMillis();
        if (requestedTtlSeconds <= 0) {
            return maxMs;
        }
        long requestedMs = requestedTtlSeconds > (Long.MAX_VALUE / 1000L)
                ? Long.MAX_VALUE
                : requestedTtlSeconds * 1000L;
        return Math.min(requestedMs, maxMs);
    }

    private void maybeCleanupExpired(long now) {
        long intervalMs = fallbackCleanupInterval.toMillis();
        if (now - lastCleanupMs >= intervalMs) {
            evictExpiredLocked(now);
            lastCleanupMs = now;
        }
    }

    private boolean ensureFallbackCapacityLocked(long now) {
        if (inMemoryStore.size() < fallbackMaxEntries && inMemoryResponseBytes < fallbackMaxTotalResponseBytes) {
            return true;
        }
        evictExpiredLocked(now);
        lastCleanupMs = now;
        // Never evict unexpired IN_PROGRESS or COMPLETED entries; fail closed with CAPACITY_EXHAUSTED (HTTP 503).
        return inMemoryStore.size() < fallbackMaxEntries && inMemoryResponseBytes < fallbackMaxTotalResponseBytes;
    }

    private int evictExpiredLocked(long now) {
        int removedCount = 0;
        java.util.Iterator<Map.Entry<String, IdempotencyRecord>> it = inMemoryStore.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, IdempotencyRecord> entry = it.next();
            IdempotencyRecord record = entry.getValue();
            if (record.getExpiresAt() <= now) {
                inMemoryResponseBytes -= bodySize(record);
                it.remove();
                removedCount++;
            }
        }
        return removedCount;
    }
}
