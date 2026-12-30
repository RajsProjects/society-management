package com.Application.SocietyManagement.core.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Hardening: Bounded Fallback, Request Body Limits & Redis Observability")
class IdempotencyHardeningTest {

    private ObjectMapper objectMapper;
    private SimpleMeterRegistry meterRegistry;
    private RequestMappingHandlerMapping handlerMapping;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        meterRegistry = new SimpleMeterRegistry();
        handlerMapping = mock(RequestMappingHandlerMapping.class);
        SecurityContextHolder.clearContext();
    }

    // ── TASK 1: BOUNDED IN-MEMORY FALLBACK ──

    @Test
    @DisplayName("Fallback capacity: never evicts unexpired COMPLETED entries; replays original result and returns CAPACITY_EXHAUSTED for new keys")
    void maxCapacity_neverEvictsUnexpiredCompletedEntries_returnsCapacityExhausted() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(3, Duration.ofMinutes(5), Duration.ofMinutes(1));

        for (int i = 1; i <= 3; i++) {
            String key = "k-" + i;
            IdempotencyClaimResult claim = service.claimKey(key, "h-" + i, 60);
            assertThat(claim.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
            assertThat(service.complete(key, "h-" + i, claim.getOwnerToken(), 201, "application/json",
                    ("{\"entry\":" + i + "}").getBytes(StandardCharsets.UTF_8), 60))
                    .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        }
        assertThat(service.getInMemoryStoreSize()).isEqualTo(3);

        // New key must fail with CAPACITY_EXHAUSTED rather than evicting any unexpired COMPLETED entry
        assertThat(service.claimKey("k-4", "h-4", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(3);
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isEqualTo(1.0);

        // Every original COMPLETED entry must still replay its exact cached result
        for (int i = 1; i <= 3; i++) {
            IdempotencyClaimResult replay = service.claimKey("k-" + i, "h-" + i, 60);
            assertThat(replay.getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
            assertThat(new String(replay.getRecord().getResponseBody(), StandardCharsets.UTF_8))
                    .isEqualTo("{\"entry\":" + i + "}");
        }

        // Via IdempotencyFilter, a new authenticated key receives HTTP 503 while existing completed keys still replay
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user", "n/a", List.of()));
        IdempotencyFilter filter = new IdempotencyFilter(service, handlerMapping, objectMapper);
        MockHttpServletRequest newReq = new MockHttpServletRequest("POST", "/api/v1/complaints");
        newReq.addHeader("Idempotency-Key", "k-overflow");
        newReq.setContentType("application/json");
        newReq.setContent("{\"title\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse newRes = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(newReq, newRes, chain);

        assertThat(newRes.getStatus()).isEqualTo(503);
        verify(chain, never()).doFilter(any(), any());
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("Fallback TTL recovery: once COMPLETED entries expire, cleanup frees capacity for new keys")
    void completedEntries_afterTtlExpiration_allowNewEntries() throws InterruptedException {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(2, Duration.ofMillis(120), Duration.ofMillis(50));

        IdempotencyClaimResult c1 = service.claimKey("c-1", "h-1", 60);
        assertThat(c1.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete("c-1", "h-1", c1.getOwnerToken(), 201, "application/json", "{\"id\":1}".getBytes(StandardCharsets.UTF_8), 60);
        IdempotencyClaimResult c2 = service.claimKey("c-2", "h-2", 60);
        assertThat(c2.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete("c-2", "h-2", c2.getOwnerToken(), 201, "application/json", "{\"id\":2}".getBytes(StandardCharsets.UTF_8), 60);

        // Before TTL expires, new key is rejected
        assertThat(service.claimKey("c-3", "h-3", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);

        Thread.sleep(160);

        // After TTL expires, cleanup reclaims expired COMPLETED entries and new key succeeds
        assertThat(service.claimKey("c-3", "h-3", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrent pressure at capacity: unexpired COMPLETED and IN_PROGRESS entries stay intact while new keys get CAPACITY_EXHAUSTED")
    void concurrentPressureAtCapacity_neverEvictsUnexpiredEntries() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(2, Duration.ofMinutes(5), Duration.ofMinutes(5));

        IdempotencyClaimResult doneClaim = service.claimKey("done-key", "h-done", 60);
        assertThat(doneClaim.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete("done-key", "h-done", doneClaim.getOwnerToken(), 201, "application/json", "{\"done\":true}".getBytes(StandardCharsets.UTF_8), 60);
        assertThat(service.claimKey("active-key", "h-active", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger replays = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);
        AtomicInteger exhausted = new AtomicInteger(0);

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (idx < 2) {
                        if (service.claimKey("done-key", "h-done", 60).getType()
                                == IdempotencyClaimResult.Type.COMPLETED_REPLAY) {
                            replays.incrementAndGet();
                        }
                    } else if (idx < 4) {
                        if (service.claimKey("active-key", "h-active", 60).getType()
                                == IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT) {
                            conflicts.incrementAndGet();
                        }
                    } else {
                        if (service.claimKey("new-" + idx, "h-new", 60).getType()
                                == IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED) {
                            exhausted.incrementAndGet();
                        }
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(replays.get()).isEqualTo(2);
        assertThat(conflicts.get()).isEqualTo(2);
        assertThat(exhausted.get()).isEqualTo(4);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(2);
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isEqualTo(4.0);
    }

    @Test
    @DisplayName("Fallback TTL & cleanup: expired entries are evicted on cleanup interval and can be reused at capacity")
    void ttlExpiration_cleanup_andReuseExpiredKeyAtCapacity() throws InterruptedException {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.configureFallback(2, Duration.ofMillis(120), Duration.ofMillis(50));

        assertThat(service.claimKey("k-1", "h-1", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.claimKey("k-2", "h-2", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(2);

        Thread.sleep(160);

        // Reusing an expired key when map is full succeeds in-place
        assertThat(service.claimKey("k-1", "h-1-new", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        // k-2 expired and was swept during cleanup
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("Capacity exhausted with all IN_PROGRESS entries: never evicts active ops, returns 503, records metric")
    void capacityExhausted_whenAllInProgress_returns503AndRecordsMetric() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(2, Duration.ofMinutes(5), Duration.ofMinutes(5));

        assertThat(service.claimKey("active-1", "h-1", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.claimKey("active-2", "h-2", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);

        assertThat(service.claimKey("active-3", "h-3", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(2);
        // Active entries must remain intact
        assertThat(service.claimKey("active-1", "h-1", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isEqualTo(1.0);

        // Verify IdempotencyFilter maps CAPACITY_EXHAUSTED to safe HTTP 503 without invoking downstream
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user", "n/a", List.of()));
        IdempotencyFilter filter = new IdempotencyFilter(service, handlerMapping, objectMapper);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req.addHeader("Idempotency-Key", "overflow-key");
        req.setContentType("application/json");
        req.setContent("{\"title\":\"x\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getContentAsString()).contains("Service Unavailable").doesNotContain("inMemoryStore");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("Fallback concurrency: 8 concurrent threads with same key produce strictly 1 NEW_OPERATION")
    void concurrentSameKey_inFallback_allowsOnlyOneNewOperation() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5));

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger newOps = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    IdempotencyClaimResult.Type type = service.claimKey("same-key", "same-hash", 60).getType();
                    if (type == IdempotencyClaimResult.Type.NEW_OPERATION) {
                        newOps.incrementAndGet();
                    } else if (type == IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT) {
                        conflicts.incrementAndGet();
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(newOps.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);
    }

    @Test
    @DisplayName("Sustained Redis outage never grows fallback beyond maxEntries; Redis recovery resumes Redis")
    void sustainedRedisOutage_bounded_andRecoveryResumesRedis() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis unavailable"));
        when(redis.execute(org.mockito.ArgumentMatchers.eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT),
                any(List.class), any(Object[].class)))
                .thenThrow(new RuntimeException("redis unavailable"));

        IdempotencyService service = new IdempotencyService(redis, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(25, Duration.ofMinutes(5), Duration.ofMinutes(5));
        service.configureCompletionRetry(3, Duration.ZERO);

        for (int i = 0; i < 25; i++) {
            String key = "idempotency:soc-" + (i % 2) + ":u1:POST:/x:k-" + i;
            IdempotencyClaimResult claim = service.claimKey(key, "h-" + i, 60);
            assertThat(claim.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
            service.complete(key, "h-" + i, claim.getOwnerToken(), 201, "application/json", "{}".getBytes(StandardCharsets.UTF_8), 60);
        }
        assertThat(service.getInMemoryStoreSize()).isEqualTo(25);

        // Additional keys while unexpired entries fill the fallback MUST return CAPACITY_EXHAUSTED (no eviction)
        for (int i = 25; i < 100; i++) {
            String key = "idempotency:soc-" + (i % 2) + ":u1:POST:/x:k-" + i;
            assertThat(service.claimKey(key, "h-" + i, 60).getType())
                    .isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);
            assertThat(service.getInMemoryStoreSize()).isEqualTo(25);
        }
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "claimKey").count()).isEqualTo(100.0);
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isEqualTo(25.0);
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isEqualTo(75.0);

        // A completed entry cannot be deleted by releaseKey; clear one slot to test partial recovery
        assertThat(service.releaseKey("idempotency:soc-0:u1:POST:/x:k-0", "wrong-token")).isFalse();
        assertThat(service.getInMemoryStoreSize()).isEqualTo(25);
        service.clearInMemoryStore();
        assertThat(service.getInMemoryStoreSize()).isZero();

        // Simulate partial recovery: claimKey falls back on k-blip, Redis recovers before complete (key absent -> -1L)
        org.mockito.Mockito.doReturn(-1L).when(redis).execute(
                org.mockito.ArgumentMatchers.eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT),
                any(List.class), any(Object[].class));
        IdempotencyClaimResult blipClaim = service.claimKey("k-blip", "h-blip", 60);
        assertThat(blipClaim.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
        assertThat(service.complete("k-blip", "h-blip", blipClaim.getOwnerToken(), 201, "application/json",
                "{}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
        assertThat(service.claimKey("k-blip", "h-blip", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);

        // Full Redis recovery
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        assertThat(service.claimKey("recovered-key", "h-rec", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "claimKey").count()).isEqualTo(102.0);
    }

    @Test
    @DisplayName("Redis race: setIfAbsent=false followed by get=null retries Redis instead of polluting fallback")
    void redisExpiryRace_retriesRedisWithoutFallback() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(false)
                .thenReturn(true);
        when(ops.get(anyString())).thenReturn(null);

        IdempotencyService service = new IdempotencyService(redis, objectMapper);
        service.setMeterRegistry(meterRegistry);

        assertThat(service.claimKey("race-key", "h1", 60).getType())
                .isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isZero();
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "claimKey").count()).isZero();
    }

    @Test
    @DisplayName("Invalid fallback configuration values fall back safely to defaults")
    void invalidFallbackConfig_defaultsSafely() {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.configureFallback(-10, Duration.ZERO, Duration.ofSeconds(-1));
        assertThat(service.claimKey("ok", "h", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
    }

    @Test
    @DisplayName("Cross-tenant isolation preserved when fallback is at capacity")
    void crossTenantSameKey_isolatedUnderCapacityPressure() {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.configureFallback(2, Duration.ofMinutes(5), Duration.ofMinutes(5));

        String keyA = "idempotency:soc-A:u1:POST:/api/v1/complaints:shared";
        String keyB = "idempotency:soc-B:u2:POST:/api/v1/complaints:shared";
        IdempotencyClaimResult claimA = service.claimKey(keyA, "hash", 60);
        assertThat(claimA.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete(keyA, "hash", claimA.getOwnerToken(), 201, "application/json", "{\"tenant\":\"A\"}".getBytes(StandardCharsets.UTF_8), 60);
        IdempotencyClaimResult claimB = service.claimKey(keyB, "hash", 60);
        assertThat(claimB.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete(keyB, "hash", claimB.getOwnerToken(), 201, "application/json", "{\"tenant\":\"B\"}".getBytes(StandardCharsets.UTF_8), 60);

        IdempotencyClaimResult replayA = service.claimKey(keyA, "hash", 60);
        IdempotencyClaimResult replayB = service.claimKey(keyB, "hash", 60);
        assertThat(new String(replayA.getRecord().getResponseBody(), StandardCharsets.UTF_8)).contains("\"A\"");
        assertThat(new String(replayB.getRecord().getResponseBody(), StandardCharsets.UTF_8)).contains("\"B\"");
    }

    // ── TASK 2: REQUEST BODY SIZE LIMIT ──

    @Test
    @DisplayName("CachedBodyHttpServletRequest: allows below, exact, and empty bodies; rejects +1 byte, missing Content-Length, and lying Content-Length")
    void cachedBodyRequest_enforcesActualByteLimit() throws IOException {
        // Empty body
        MockHttpServletRequest emptyReq = new MockHttpServletRequest("POST", "/test");
        emptyReq.setContent(new byte[0]);
        assertThat(new CachedBodyHttpServletRequest(emptyReq, 10).getCachedBody()).isEmpty();

        // Below limit
        MockHttpServletRequest belowReq = new MockHttpServletRequest("POST", "/test");
        belowReq.setContent("12345".getBytes(StandardCharsets.UTF_8));
        CachedBodyHttpServletRequest belowWrapped = new CachedBodyHttpServletRequest(belowReq, 10);
        assertThat(new String(belowWrapped.getCachedBody(), StandardCharsets.UTF_8)).isEqualTo("12345");
        assertThat(new String(belowWrapped.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("12345");

        // Exact limit
        MockHttpServletRequest exactReq = new MockHttpServletRequest("POST", "/test");
        exactReq.setContent("1234567890".getBytes(StandardCharsets.UTF_8));
        assertThat(new CachedBodyHttpServletRequest(exactReq, 10).getCachedBody()).hasSize(10);

        // One byte over limit
        MockHttpServletRequest overReq = new MockHttpServletRequest("POST", "/test");
        overReq.setContent("12345678901".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new CachedBodyHttpServletRequest(overReq, 10))
                .isInstanceOf(CachedBodyHttpServletRequest.PayloadTooLargeException.class);

        // No Content-Length (chunked simulation: getContentLengthLong() == -1)
        AtomicLong bytesPulledChunked = new AtomicLong(0);
        MockHttpServletRequest chunkedReq = streamRequest(20_000, -1L, bytesPulledChunked);
        assertThatThrownBy(() -> new CachedBodyHttpServletRequest(chunkedReq, 100))
                .isInstanceOf(CachedBodyHttpServletRequest.PayloadTooLargeException.class);
        // Stopped reading as soon as first chunk exceeded 100 bytes (never drained 20,000 bytes)
        assertThat(bytesPulledChunked.get()).isLessThan(1000L);

        // Misleading smaller Content-Length header (claims 10 bytes, actually sends 5000)
        AtomicLong bytesPulledLying = new AtomicLong(0);
        MockHttpServletRequest lyingReq = streamRequest(5000, 10L, bytesPulledLying);
        assertThatThrownBy(() -> new CachedBodyHttpServletRequest(lyingReq, 100))
                .isInstanceOf(CachedBodyHttpServletRequest.PayloadTooLargeException.class);
        assertThat(bytesPulledLying.get()).isLessThan(1000L);
    }

    @Test
    @DisplayName("IdempotencyFilter: oversized body returns safe 413 without creating idempotency record; multipart bypasses limit")
    void idempotencyFilter_rejectsOversizedWith413_andBypassesMultipart() throws Exception {
        IdempotencyService service = mock(IdempotencyService.class);
        IdempotencyFilter filter = new IdempotencyFilter(service, handlerMapping, objectMapper);
        filter.setMaxRequestBodySize(32);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user", "n/a", List.of()));

        // Oversized JSON with Idempotency-Key -> 413, claimKey never called
        MockHttpServletRequest bigReq = new MockHttpServletRequest("POST", "/api/v1/complaints");
        bigReq.setContentType("application/json");
        bigReq.addHeader("Idempotency-Key", "big-key");
        bigReq.setContent("x".repeat(33).getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse bigRes = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(bigReq, bigRes, chain);

        assertThat(bigRes.getStatus()).isEqualTo(413);
        assertThat(bigRes.getContentAsString()).contains("Payload Too Large").doesNotContain("CachedBody");
        verify(service, never()).claimKey(anyString(), anyString(), any(Long.class));
        verify(chain, never()).doFilter(any(), any());

        // Multipart upload larger than 32 bytes passes straight through untouched
        MockHttpServletRequest uploadReq = new MockHttpServletRequest("POST", "/api/v1/societies/register");
        uploadReq.setContentType("multipart/form-data; boundary=----TestBoundary");
        uploadReq.addHeader("Idempotency-Key", "upload-key");
        uploadReq.setContent("f".repeat(2048).getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse uploadRes = new MockHttpServletResponse();

        filter.doFilter(uploadReq, uploadRes, chain);

        verify(chain).doFilter(uploadReq, uploadRes);
        verify(service, never()).claimKey(anyString(), anyString(), any(Long.class));
    }

    // ── TASK 3: EXACT RESPONSE-BODY MEMORY BUDGET ──

    @Test
    @DisplayName("Per-entry response limit: oversized response retains metadata only (0 bytes) and replay returns safe 409 without re-executing")
    void maxResponseBodySize_omitsBody_andReturns409OnReplay() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5), 64, 512);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user", "n/a", List.of()));
        IdempotencyFilter filter = new IdempotencyFilter(service, handlerMapping, objectMapper);
        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req1.setContentType("application/json");
        req1.addHeader("Idempotency-Key", "big-resp-key");
        req1.setContent("{\"title\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        byte[] largeResp = "z".repeat(128).getBytes(StandardCharsets.UTF_8);

        FilterChain chain = (rq, rs) -> {
            rs.setContentType("application/json");
            rs.getOutputStream().write(largeResp);
        };
        filter.doFilter(req1, res1, chain);

        assertThat(res1.getStatus()).isEqualTo(200);
        assertThat(res1.getContentAsByteArray()).hasSize(128);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
        assertThat(service.getInMemoryResponseBytes()).isZero();
        assertThat(meterRegistry.counter("idempotency.fallback.response_budget_exhausted", "reason", "entry_too_large").count())
                .isEqualTo(1.0);

        // Retry with same key must NOT re-execute mutation or silently return empty 200
        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req2.setContentType("application/json");
        req2.addHeader("Idempotency-Key", "big-resp-key");
        req2.setContent("{\"title\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        FilterChain neverChain = mock(FilterChain.class);
        filter.doFilter(req2, res2, neverChain);

        assertThat(res2.getStatus()).isEqualTo(409);
        assertThat(res2.getContentAsString()).contains("cannot be replayed");
        verify(neverChain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("Aggregate memory budget: blocks new claims once full, omits overflow body without evicting unexpired entries, and releases on TTL/releaseKey")
    void aggregateMemoryBudget_enforced_andReleasedOnExpiryAndExplicitRelease() throws InterruptedException {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(100, Duration.ofMillis(150), Duration.ofMillis(40), 100, 150);

        byte[] body100 = "a".repeat(100).getBytes(StandardCharsets.UTF_8);
        byte[] body80 = "b".repeat(80).getBytes(StandardCharsets.UTF_8);

        IdempotencyClaimResult ck1 = service.claimKey("k1", "h1", 60);
        IdempotencyClaimResult ck2 = service.claimKey("k2", "h2", 60);
        IdempotencyClaimResult ckActive = service.claimKey("active-ip", "h-ip", 60);
        assertThat(ck1.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(ck2.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(ckActive.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);

        service.complete("k1", "h1", ck1.getOwnerToken(), 201, "application/json", body100, 60);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(100L);

        // Completing k2 with 80 bytes exceeds 150-byte budget -> k1 and active-ip are NOT evicted; k2 stores metadata only
        service.complete("k2", "h2", ck2.getOwnerToken(), 201, "application/json", body80, 60);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(100L);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(3);
        assertThat(service.claimKey("k1", "h1", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.COMPLETED_REPLAY);
        assertThat(service.claimKey("active-ip", "h-ip", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.IN_PROGRESS_CONFLICT);
        assertThat(service.claimKey("k2", "h2", 60).getRecord().isResponseBodyOmitted()).isTrue();
        assertThat(meterRegistry.counter("idempotency.fallback.response_budget_exhausted", "reason", "total_budget_exceeded").count())
                .isEqualTo(1.0);

        // Completed k1 cannot be released (fencing); active IN_PROGRESS claim can be released by its owner
        assertThat(service.releaseKey("k1", ck1.getOwnerToken())).isFalse();
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(100L);
        assertThat(service.releaseKey("active-ip", ckActive.getOwnerToken())).isTrue();
        assertThat(service.getInMemoryStoreSize()).isEqualTo(2);

        // Fill remaining 50 bytes -> total 150 bytes -> new claimKey returns CAPACITY_EXHAUSTED
        byte[] body50 = "d".repeat(50).getBytes(StandardCharsets.UTF_8);
        IdempotencyClaimResult cf2 = service.claimKey("f2", "hf2", 60);
        assertThat(cf2.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete("f2", "hf2", cf2.getOwnerToken(), 200, "application/json", body50, 60);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(150L);
        assertThat(service.claimKey("blocked", "hb", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);

        // Wait for TTL expiry -> cleanup releases all bytes and permits new claims
        Thread.sleep(200);
        assertThat(service.claimKey("after-ttl", "ha", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryResponseBytes()).isZero();
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("Repeated completion updates byte accounting without double-counting and preserves valid body on oversized retry")
    void repeatedCompletion_noDoubleCounting_andPreservesExistingValidBody() {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5), 60, 100);

        byte[] fifty = "1".repeat(50).getBytes(StandardCharsets.UTF_8);
        byte[] forty = "2".repeat(40).getBytes(StandardCharsets.UTF_8);
        byte[] eighty = "3".repeat(80).getBytes(StandardCharsets.UTF_8);

        IdempotencyClaimResult dupClaim = service.claimKey("dup", "h", 60);
        assertThat(service.getInMemoryResponseBytes()).isZero();

        assertThat(service.complete("dup", "h", dupClaim.getOwnerToken(), 200, "application/json", fifty, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(50L);

        // Repeating completion by the same owner reconciles cleanly (ALREADY_COMPLETED_BY_OWNER)
        // without overwriting or double-counting; a different owner gets OWNERSHIP_MISMATCH.
        assertThat(service.complete("dup", "h", dupClaim.getOwnerToken(), 200, "application/json", fifty, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.ALREADY_COMPLETED_BY_OWNER);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(50L);

        assertThat(service.complete("dup", "h", dupClaim.getOwnerToken(), 200, "application/json", forty, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.ALREADY_COMPLETED_BY_OWNER);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(50L);

        assertThat(service.complete("dup", "h", dupClaim.getOwnerToken(), 200, "application/json", eighty, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.ALREADY_COMPLETED_BY_OWNER);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(50L);

        assertThat(service.complete("dup", "h", "other-owner", 200, "application/json", forty, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(50L);
        IdempotencyClaimResult replay = service.claimKey("dup", "h", 60);
        assertThat(replay.getRecord().isResponseBodyOmitted()).isFalse();
        assertThat(replay.getRecord().getResponseBody()).isEqualTo(fifty);
    }

    @Test
    @DisplayName("Concurrent completion under tight memory budget never exceeds maxTotalResponseBytes or evicts unexpired entries")
    void concurrentCompletion_underMemoryPressure_preservesHardByteBound() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(20, Duration.ofMinutes(5), Duration.ofMinutes(5), 100, 300);

        int threads = 8;
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            IdempotencyClaimResult c = service.claimKey("ck-" + i, "h-" + i, 60);
            assertThat(c.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
            tokens.add(c.getOwnerToken());
        }

        byte[] hundred = "m".repeat(100).getBytes(StandardCharsets.UTF_8);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    service.complete("ck-" + idx, "h-" + idx, tokens.get(idx), 200, "application/json", hundred, 60);
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(service.getInMemoryStoreSize()).isEqualTo(threads);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(300L);
        assertThat(meterRegistry.counter("idempotency.fallback.response_budget_exhausted", "reason", "total_budget_exceeded").count())
                .isEqualTo(5.0);
    }

    @Test
    @DisplayName("Redis recovery after memory-budget saturation releases stale fallback bytes and resumes Redis")
    void redisRecovery_afterMemoryBudgetSaturation_releasesFallbackBytes() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(redis.execute(org.mockito.ArgumentMatchers.eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT),
                any(List.class), any(Object[].class)))
                .thenThrow(new RuntimeException("redis down"));

        IdempotencyService service = new IdempotencyService(redis, objectMapper);
        service.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5), 100, 100);

        byte[] hundred = "r".repeat(100).getBytes(StandardCharsets.UTF_8);
        IdempotencyClaimResult sat1 = service.claimKey("sat-1", "h1", 60);
        assertThat(sat1.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        service.complete("sat-1", "h1", sat1.getOwnerToken(), 200, "application/json", hundred, 60);
        assertThat(service.getInMemoryResponseBytes()).isEqualTo(100L);
        assertThat(service.claimKey("sat-2", "h2", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.CAPACITY_EXHAUSTED);

        // Redis recovers -> a fresh in-progress claim owned in fallback is cleaned up if Redis owns/completes it (1L)
        service.clearInMemoryStore();
        IdempotencyClaimResult satPartial = service.claimKey("sat-p", "hp", 60);
        assertThat(satPartial.getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
        org.mockito.Mockito.doReturn(1L).when(redis).execute(
                org.mockito.ArgumentMatchers.eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT),
                any(List.class), any(Object[].class));
        assertThat(service.complete("sat-p", "hp", satPartial.getOwnerToken(), 200, "application/json", hundred, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        assertThat(service.getInMemoryResponseBytes()).isZero();
        assertThat(service.getInMemoryStoreSize()).isZero();

        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        assertThat(service.claimKey("sat-2", "h2", 60).getType()).isEqualTo(IdempotencyClaimResult.Type.NEW_OPERATION);
        assertThat(service.getInMemoryStoreSize()).isZero();
    }

    @Test
    @DisplayName("Anonymous flood (10,500 unique keys) bypasses IdempotencyFilter and never consumes authenticated fallback capacity")
    void anonymousFlood_neverConsumesAuthenticatedFallbackCapacity() throws Exception {
        IdempotencyService service = new IdempotencyService(null, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureFallback(10_000, Duration.ofMinutes(5), Duration.ofMinutes(5));
        IdempotencyFilter filter = new IdempotencyFilter(service, handlerMapping, objectMapper);

        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.AnonymousAuthenticationToken(
                        "key", "anonymousUser",
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

        FilterChain passThrough = (rq, rs) -> ((MockHttpServletResponse) rs).setStatus(400);
        String[] publicPaths = {"/api/v1/auth/login", "/api/v1/auth/signup", "/api/v1/auth/accept-invite"};
        for (int i = 0; i < 10_500; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", publicPaths[i % publicPaths.length]);
            req.setContentType("application/json");
            req.addHeader("Idempotency-Key", "anon-flood-" + i);
            req.setContent("{}".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, passThrough);
            assertThat(res.getStatus()).isEqualTo(400);
            assertThat(res.getHeader("Idempotent-Replayed")).isNull();
        }
        assertThat(service.getInMemoryStoreSize()).isZero();
        assertThat(meterRegistry.counter("idempotency.fallback.capacity_exhausted").count()).isZero();

        // Authenticated request still succeeds and is cached normally
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("auth-user", "n/a", List.of()));
        MockHttpServletRequest authReq = new MockHttpServletRequest("POST", "/api/v1/complaints");
        authReq.setContentType("application/json");
        authReq.addHeader("Idempotency-Key", "auth-ok");
        authReq.setContent("{\"title\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse authRes = new MockHttpServletResponse();
        filter.doFilter(authReq, authRes, (rq, rs) -> ((jakarta.servlet.http.HttpServletResponse) rs).setStatus(201));

        assertThat(authRes.getStatus()).isEqualTo(201);
        assertThat(authRes.getHeader("Idempotent-Replayed")).isEqualTo("false");
        assertThat(service.getInMemoryStoreSize()).isEqualTo(1);
    }

    private static MockHttpServletRequest streamRequest(int totalBytes, long declaredLength, AtomicLong bytesPulled) {
        return new MockHttpServletRequest("POST", "/chunked") {
            private int remaining = totalBytes;

            @Override
            public long getContentLengthLong() {
                return declaredLength;
            }

            @Override
            public int getContentLength() {
                return (int) declaredLength;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override
                    public boolean isFinished() {
                        return remaining <= 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener readListener) {
                    }

                    @Override
                    public int read() {
                        if (remaining <= 0) {
                            return -1;
                        }
                        remaining--;
                        bytesPulled.incrementAndGet();
                        return 'a';
                    }

                    @Override
                    public int read(byte[] b, int off, int len) {
                        if (remaining <= 0) {
                            return -1;
                        }
                        int count = Math.min(len, remaining);
                        for (int i = 0; i < count; i++) {
                            b[off + i] = 'a';
                        }
                        remaining -= count;
                        bytesPulled.addAndGet(count);
                        return count;
                    }
                };
            }
        };
    }
}
