package com.Application.SocietyManagement.core.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("F-05 Phase 1: Bounded Redis Completion Retries, Reconciliation & Unconfirmed Tracking")
class IdempotencyCompletionRecoveryTest {

    private ObjectMapper objectMapper;
    private SimpleMeterRegistry meterRegistry;
    private RedisTemplate<String, String> redisTemplate;
    private ValueOperations<String, String> valueOps;
    private IdempotencyService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        meterRegistry = new SimpleMeterRegistry();
        redisTemplate = mock(RedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        service = new IdempotencyService(redisTemplate, objectMapper);
        service.setMeterRegistry(meterRegistry);
        service.configureCompletionRetry(3, Duration.ZERO);
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("1. Completion succeeds on first attempt (COMPLETED, 1 call, no fallback/unconfirmed metric)")
    void completionSucceedsOnFirstAttempt() {
        IdempotencyClaimResult claim = service.claimKey("k1", "h1", 60);
        doReturn(1L).when(redisTemplate).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));

        IdempotencyService.CompletionStatus status = service.complete(
                "k1", "h1", claim.getOwnerToken(), 201, "application/json",
                "{}".getBytes(StandardCharsets.UTF_8), 60);

        assertThat(status).isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        verify(redisTemplate, times(1)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isZero();
        assertThat(meterRegistry.counter("idempotency.completion.unconfirmed", "reason", "redis_unavailable").count()).isZero();
    }

    @Test
    @DisplayName("2. Completion succeeds on second attempt after transient failure")
    void completionSucceedsOnSecondAttempt(CapturedOutput output) {
        IdempotencyClaimResult claim = service.claimKey("k2", "h2", 60);
        when(redisTemplate.execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class)))
                .thenThrow(new RuntimeException("transient blip"))
                .thenReturn(1L);

        IdempotencyService.CompletionStatus status = service.complete(
                "k2", "h2", claim.getOwnerToken(), 201, "application/json",
                "{}".getBytes(StandardCharsets.UTF_8), 60);

        assertThat(status).isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        verify(redisTemplate, times(2)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isZero();
        assertThat(output.getOut())
                .contains("result=retry_succeeded")
                .doesNotContain(claim.getOwnerToken());
    }

    @Test
    @DisplayName("3. Completion succeeds on third attempt after two transient failures")
    void completionSucceedsOnThirdAttempt() {
        IdempotencyClaimResult claim = service.claimKey("k3", "h3", 60);
        when(redisTemplate.execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class)))
                .thenThrow(new RuntimeException("blip-1"))
                .thenThrow(new RuntimeException("blip-2"))
                .thenReturn(1L);

        IdempotencyService.CompletionStatus status = service.complete(
                "k3", "h3", claim.getOwnerToken(), 201, "application/json",
                "{}".getBytes(StandardCharsets.UTF_8), 60);

        assertThat(status).isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        verify(redisTemplate, times(3)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isZero();
    }

    @Test
    @DisplayName("4 & 9 & 10. Redis-acquired claim unavailable after all retries returns COMPLETION_UNCONFIRMED, does not pollute fallback, preserves HTTP 201, and never leaks token")
    void redisUnavailableAfterAllRetries_returnsUnconfirmed_preservesResponse_noTokenLeak(CapturedOutput output) throws Exception {
        doThrow(new RuntimeException("redis outage")).when(redisTemplate).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("u1", "n/a", List.of()));
        IdempotencyFilter filter = new IdempotencyFilter(
                service, mock(RequestMappingHandlerMapping.class), objectMapper);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/finance/bills");
        req.setContentType("application/json");
        req.addHeader("Idempotency-Key", "pay-unconfirmed-secret-key");
        req.setContent("{\"amount\":100}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, (rq, rs) -> {
            jakarta.servlet.http.HttpServletResponse httpRes = (jakarta.servlet.http.HttpServletResponse) rs;
            httpRes.setStatus(201);
            httpRes.setContentType("application/json");
            httpRes.getOutputStream().write("{\"billId\":\"b-1\"}".getBytes(StandardCharsets.UTF_8));
        });

        // Original business response is preserved; claim is NOT released; fallback is NOT falsely populated
        assertThat(res.getStatus()).isEqualTo(201);
        assertThat(res.getContentAsString()).isEqualTo("{\"billId\":\"b-1\"}");
        assertThat(res.getHeader("Idempotent-Replayed")).isEqualTo("false");
        assertThat(res.getHeaderNames()).doesNotContain("ownerToken", "completedByToken");
        assertThat(service.getInMemoryStoreSize()).isZero();
        assertThat(service.getInMemoryResponseBytes()).isZero();

        verify(redisTemplate, times(3)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        verify(redisTemplate, times(0)).execute(
                eq(IdempotencyService.RELEASE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));

        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("idempotency.completion.unconfirmed", "reason", "redis_unavailable").count()).isEqualTo(1.0);
        assertThat(output.getOut())
                .contains("result=completion_unconfirmed")
                .doesNotContain("pay-unconfirmed-secret-key")
                .doesNotContain("ownerToken")
                .doesNotContain("completedByToken");
    }

    @Test
    @DisplayName("5. Ambiguous timeout reconciles via return code 2L (ALREADY_COMPLETED_BY_OWNER) with zero fallback")
    void ambiguousTimeout_reconcilesViaReturnCode2(CapturedOutput output) {
        IdempotencyClaimResult claim = service.claimKey("k5", "h5", 60);
        when(redisTemplate.execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class)))
                .thenThrow(new RuntimeException("read timeout after server commit"))
                .thenReturn(2L);

        IdempotencyService.CompletionStatus status = service.complete(
                "k5", "h5", claim.getOwnerToken(), 201, "application/json",
                "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), 60);

        assertThat(status).isEqualTo(IdempotencyService.CompletionStatus.ALREADY_COMPLETED_BY_OWNER);
        verify(redisTemplate, times(2)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "complete").count()).isZero();
        assertThat(meterRegistry.counter("idempotency.completion.unconfirmed", "reason", "redis_unavailable").count()).isZero();
        assertThat(output.getOut())
                .contains("result=already_completed_by_owner")
                .doesNotContain(claim.getOwnerToken());
    }

    @Test
    @DisplayName("6 & 7. Explicit ownership mismatch (0L) and missing key (-1L) are NOT retried")
    void ownershipMismatchAndMissingKey_areNotRetried() {
        IdempotencyClaimResult claim = service.claimKey("k6", "h6", 60);

        doReturn(0L).when(redisTemplate).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(service.complete("k6", "h6", claim.getOwnerToken(), 200, "application/json",
                new byte[0], 60)).isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        verify(redisTemplate, times(1)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));

        IdempotencyClaimResult claimMissing = service.claimKey("k7", "h7", 60);
        doReturn(-1L).when(redisTemplate).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(service.complete("k7", "h7", claimMissing.getOwnerToken(), 200, "application/json",
                new byte[0], 60)).isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
        verify(redisTemplate, times(2)).execute(
                eq(IdempotencyService.COMPLETE_IF_OWNED_SCRIPT), any(List.class), any(Object[].class));
        assertThat(meterRegistry.counter("idempotency.completion.unconfirmed", "reason", "redis_unavailable").count()).isZero();
    }

    @Test
    @DisplayName("8 & 11. Local fallback supports same-owner ALREADY_COMPLETED_BY_OWNER reconciliation with exact byte accounting")
    void fallback_supportsSameOwnerReconciliation_andExactBytes() {
        IdempotencyService fallback = new IdempotencyService(null, objectMapper);
        fallback.setMeterRegistry(meterRegistry);
        fallback.configureFallback(10, Duration.ofMinutes(5), Duration.ofMinutes(5), 256, 1024);

        IdempotencyClaimResult claim = fallback.claimKey("fb-rec", "h", 60);
        byte[] body = "{\"saved\":true}".getBytes(StandardCharsets.UTF_8);

        assertThat(fallback.complete("fb-rec", "h", claim.getOwnerToken(), 201, "application/json", body, 60))
                .isEqualTo(IdempotencyService.CompletionStatus.COMPLETED);
        assertThat(fallback.getInMemoryResponseBytes()).isEqualTo(body.length);

        // Same owner reconciles cleanly without overwriting or double-counting
        assertThat(fallback.complete("fb-rec", "h", claim.getOwnerToken(), 200, "application/json",
                "{\"different\":true}".getBytes(StandardCharsets.UTF_8), 60))
                .isEqualTo(IdempotencyService.CompletionStatus.ALREADY_COMPLETED_BY_OWNER);
        assertThat(fallback.getInMemoryResponseBytes()).isEqualTo(body.length);
        assertThat(fallback.claimKey("fb-rec", "h", 60).getRecord().getResponseBody()).isEqualTo(body);

        // Wrong owner still gets OWNERSHIP_MISMATCH
        assertThat(fallback.complete("fb-rec", "h", "other-owner", 200, "application/json",
                new byte[0], 60)).isEqualTo(IdempotencyService.CompletionStatus.OWNERSHIP_MISMATCH);
    }
}
