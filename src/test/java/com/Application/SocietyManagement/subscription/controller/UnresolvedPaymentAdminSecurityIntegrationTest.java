package com.Application.SocietyManagement.subscription.controller;

import com.Application.SocietyManagement.core.config.MongoIndexInitializer;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.metrics.UnresolvedPaymentMetrics;
import com.Application.SocietyManagement.subscription.service.HttpRazorpayPaymentFetcher;
import com.Application.SocietyManagement.subscription.service.UnresolvedPaymentReconciliationService;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Full Spring Boot SecurityFilterChain + @PreAuthorize + Actuator Prometheus integration tests
 * for UnresolvedPaymentAdminController and eager UnresolvedPaymentMetrics registration.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.main.lazy-initialization=true",
        "jwt.secret=test-jwt-secret-key-with-at-least-32-bytes-entropy-012345",
        "security.pepper=test-security-pepper-16b",
        "spring.data.mongodb.uri=mongodb://localhost:27017/unresolved_admin_sec_test",
        "spring.data.mongodb.auto-index-creation=false",
        "spring.mail.username=test@example.com",
        "spring.mail.password=test-mail-pass",
        "aws.access-key=test-aws-key",
        "aws.secret-key=test-aws-secret",
        "razorpay.key-id=rzp_test_ctx",
        "razorpay.key-secret=test-rzp-secret",
        "razorpay.webhook-secret=test-webhook-secret",
        "razorpay.api-base-url=https://api.razorpay.com/v1",
        "platform.admin.email=admin@test.example",
        "platform.admin.password=TestAdminPass123!",
        "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
        "management.health.redis.enabled=false",
        "management.health.mail.enabled=false",
        "management.health.mongo.enabled=false",
        "subscription.enforcement.enabled=false",
        "subscription.scheduler.enabled=false",
        "subscription.reconciliation.enabled=false",
        "security.rate-limit.max-requests=100"
})
@DisplayName("Integration: UnresolvedPaymentAdminController Security & Pre-Registered Prometheus Metrics")
class UnresolvedPaymentAdminSecurityIntegrationTest {

    @MockitoBean(name = "seedAdmin")
    private ApplicationRunner seedAdmin;

    @MockitoBean
    private MongoIndexInitializer mongoIndexInitializer;

    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;

    @MockitoBean
    private SocietyRepository societyRepository;

    @MockitoBean
    private UnresolvedPaymentReconciliationService reconciliationService;

    @MockitoBean(name = "redisTemplate")
    private RedisTemplate<String, String> redisTemplate;

    @MockitoBean
    private ValueOperations<String, String> valueOperations;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private HttpRazorpayPaymentFetcher razorpayPaymentFetcher;

    private String tokenResident;
    private String tokenAdmin;
    private String tokenPlatformAdmin;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.increment(anyString())).thenReturn(1L);

        User resident = User.builder()
                .email("resident@soc-a.example")
                .societyId("soc-A")
                .role(Roles.RESIDENT)
                .status(Status.ACTIVE)
                .build();
        resident.setId("u-res");

        User admin = User.builder()
                .email("admin@soc-a.example")
                .societyId("soc-A")
                .role(Roles.ADMIN)
                .status(Status.ACTIVE)
                .build();
        admin.setId("u-adm");

        User platformAdmin = User.builder()
                .email("platform@test.example")
                .platformRole(PlatformRole.PLATFORM_ADMIN)
                .role(null)
                .societyId(null)
                .status(Status.ACTIVE)
                .build();
        platformAdmin.setId("u-plat");

        Society societyA = Society.builder()
                .name("Society A")
                .status(SocietyStatus.ACTIVE)
                .subscriptionStatus(SubscriptionStatus.ACTIVE)
                .build();
        societyA.setId("soc-A");

        lenient().when(customUserDetailsService.loadUserByUsername("resident@soc-a.example")).thenReturn(resident);
        lenient().when(customUserDetailsService.loadUserByUsername("admin@soc-a.example")).thenReturn(admin);
        lenient().when(customUserDetailsService.loadUserByUsername("platform@test.example")).thenReturn(platformAdmin);
        lenient().when(societyRepository.findById("soc-A")).thenReturn(Optional.of(societyA));

        tokenResident = jwtService.generateToken(resident);
        tokenAdmin = jwtService.generateToken(admin);
        tokenPlatformAdmin = jwtService.generateToken(platformAdmin);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        reset(customUserDetailsService, societyRepository, reconciliationService, redisTemplate, valueOperations);
    }

    private HttpHeaders bearerHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    @Test
    @DisplayName("GET /api/v1/platform/unresolved-payments enforces 401/403/403/200 via real filter chain and @PreAuthorize")
    void listEndpoint_enforcesPlatformAdminAuthorization() {
        assertThat(razorpayPaymentFetcher).isNotNull();

        ResponseEntity<String> unauth = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments", HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(null)), String.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<String> resident = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments", HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(tokenResident)), String.class);
        assertThat(resident.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> admin = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments", HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(tokenAdmin)), String.class);
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        verifyNoInteractions(reconciliationService);

        UnresolvedPayment item = UnresolvedPayment.builder()
                .razorpayOrderId("order_sec_1")
                .razorpayPaymentId("pay_sec_1")
                .amountPaise(499900L)
                .currency("INR")
                .status(UnresolvedPaymentStatus.RETRY_EXHAUSTED)
                .attemptCount(10)
                .build();
        item.setId("u-1");
        item.setCreatedAt(Instant.parse("2026-12-30T10:00:00Z"));
        when(reconciliationService.listForAdmin(UnresolvedPaymentStatus.RETRY_EXHAUSTED, 25))
                .thenReturn(List.of(item));

        ResponseEntity<String> platform = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments?status=RETRY_EXHAUSTED&limit=25",
                HttpMethod.GET, new HttpEntity<>(bearerHeaders(tokenPlatformAdmin)), String.class);
        assertThat(platform.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(platform.getBody()).contains("u-1").contains("order_sec_1");
        verify(reconciliationService, times(1)).listForAdmin(UnresolvedPaymentStatus.RETRY_EXHAUSTED, 25);
    }

    @Test
    @DisplayName("POST /api/v1/platform/unresolved-payments/{id}/requeue enforces 401/403/403/200 and blocks unauthorized calls")
    void requeueEndpoint_enforcesPlatformAdminAuthorization() {
        String body = "{\"reason\":\"Gateway recovered\"}";

        ResponseEntity<String> unauth = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments/u-1/requeue", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(null)), String.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<String> resident = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments/u-1/requeue", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(tokenResident)), String.class);
        assertThat(resident.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> admin = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments/u-1/requeue", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(tokenAdmin)), String.class);
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        verifyNoInteractions(reconciliationService);

        UnresolvedPayment requeued = UnresolvedPayment.builder()
                .razorpayOrderId("order_sec_1")
                .razorpayPaymentId("pay_sec_1")
                .status(UnresolvedPaymentStatus.UNRESOLVED)
                .attemptCount(0)
                .requeuedBy("platform@test.example")
                .requeueReason("Gateway recovered")
                .build();
        requeued.setId("u-1");
        when(reconciliationService.requeueRetryExhausted("u-1", "platform@test.example", "Gateway recovered"))
                .thenReturn(requeued);

        ResponseEntity<String> platform = restTemplate.exchange(
                "/api/v1/platform/unresolved-payments/u-1/requeue", HttpMethod.POST,
                new HttpEntity<>(body, bearerHeaders(tokenPlatformAdmin)), String.class);
        assertThat(platform.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(platform.getBody()).contains("UNRESOLVED").contains("platform@test.example");
        verify(reconciliationService, times(1))
                .requeueRetryExhausted("u-1", "platform@test.example", "Gateway recovered");
    }

    @Test
    @DisplayName("/actuator/prometheus enforces PLATFORM_ADMIN auth and exposes pre-registered zero-value counters even under lazy-init")
    void prometheusEndpoint_authAndPreRegisteredZeroCounters() {
        assertThat(restTemplate.getForEntity("/actuator/prometheus", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange(
                "/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(bearerHeaders(tokenResident)), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(restTemplate.exchange(
                "/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(bearerHeaders(tokenAdmin)), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> scrape = restTemplate.exchange(
                "/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(tokenPlatformAdmin)), String.class);
        assertThat(scrape.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = scrape.getBody();
        assertThat(body)
                .contains("payment_unresolved_persist_failed_total 0.0")
                .contains("payment_unresolved_conflict_total 0.0")
                .contains("payment_unresolved_persisted_total 0.0")
                .contains("payment_unresolved_duplicate_total 0.0")
                .contains("payment_unresolved_requeued_total{operator_action=\"requeue\"} 0.0");

        for (String reason : UnresolvedPaymentMetrics.MANUAL_REVIEW_REASONS) {
            assertThat(body).contains("payment_unresolved_manual_review_total{reason=\"" + reason + "\"} 0.0");
        }
        for (String reason : UnresolvedPaymentMetrics.RETRY_EXHAUSTED_REASONS) {
            assertThat(body).contains("payment_unresolved_retry_exhausted_total{reason=\"" + reason + "\"} 0.0");
        }
        for (String transition : UnresolvedPaymentMetrics.LEASE_LOST_TRANSITIONS) {
            assertThat(body).contains("payment_unresolved_lease_lost_total{transition=\"" + transition + "\"} 0.0");
        }
    }
}
