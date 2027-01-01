package com.Application.SocietyManagement.core.idempotency;

import com.Application.SocietyManagement.complaint.dto.ComplaintResponse;
import com.Application.SocietyManagement.complaint.dto.CreateComplaintRequest;
import com.Application.SocietyManagement.complaint.enums.ComplaintCategory;
import com.Application.SocietyManagement.complaint.service.ComplaintService;
import com.Application.SocietyManagement.core.config.MongoIndexInitializer;
import com.Application.SocietyManagement.core.logging.RequestLoggingFilter;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.main.lazy-initialization=false",
        "jwt.secret=test-jwt-secret-key-with-at-least-32-bytes-entropy-012345",
        "security.pepper=test-security-pepper-16b",
        "spring.data.mongodb.uri=mongodb://localhost:27017/society_http_test",
        "spring.data.mongodb.auto-index-creation=false",
        "spring.mail.username=test@example.com",
        "spring.mail.password=test-mail-pass",
        "aws.access-key=test-aws-key",
        "aws.secret-key=test-aws-secret",
        "razorpay.key-id=rzp_test_ctx",
        "razorpay.key-secret=test-rzp-secret",
        "razorpay.webhook-secret=test-webhook-secret",
        "platform.admin.email=admin@test.example",
        "platform.admin.password=TestAdminPass123!",
        "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
        "management.health.redis.enabled=false",
        "management.health.mail.enabled=false",
        "management.health.mongo.enabled=false",
        "subscription.enforcement.enabled=true",
        "subscription.scheduler.enabled=false",
        "security.rate-limit.max-requests=5"
})
@DisplayName("Integration: Embedded HTTP Server Filter Execution, Auth, Logging & Redis Resilience")
class HttpFilterChainIntegrationTest {

    @MockitoBean(name = "seedAdmin")
    private ApplicationRunner seedAdmin;

    @MockitoBean
    private MongoIndexInitializer mongoIndexInitializer;

    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;

    @MockitoBean
    private SocietyRepository societyRepository;

    @MockitoBean
    private ComplaintService complaintService;

    @MockitoBean(name = "redisTemplate")
    private RedisTemplate<String, String> redisTemplate;

    @MockitoBean
    private ValueOperations<String, String> valueOperations;

    @MockitoSpyBean
    private IdempotencyService idempotencyService;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ServletContext servletContext;

    @Autowired
    private MeterRegistry meterRegistry;

    private final Map<String, String> fakeRedis = new ConcurrentHashMap<>();

    private User adminA;
    private User residentA;
    private User adminB;
    private User platformAdmin;
    private Society societyA;
    private Society societyB;
    private String tokenAdminA;
    private String tokenResidentA;
    private String tokenAdminB;
    private String tokenPlatformAdmin;

    @BeforeEach
    void setUp() {
        fakeRedis.clear();
        idempotencyService.clearInMemoryStore();

        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.increment(anyString())).thenReturn(1L);
        lenient().when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(inv -> fakeRedis.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        lenient().when(valueOperations.get(anyString()))
                .thenAnswer(inv -> fakeRedis.get(inv.getArgument(0)));
        lenient().doAnswer(inv -> {
            fakeRedis.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOperations).set(anyString(), anyString(), any(Duration.class));
        lenient().when(redisTemplate.execute(any(RedisScript.class), any(List.class), any(Object[].class)))
                .thenAnswer(inv -> {
                    RedisScript<?> script = inv.getArgument(0);
                    List<String> keys = inv.getArgument(1);
                    String key = keys.get(0);
                    String expectedToken = (String) inv.getArguments()[2];
                    synchronized (fakeRedis) {
                        String raw = fakeRedis.get(key);
                        if (raw == null) {
                            return script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT ? -1L : 0L;
                        }
                        if (script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT
                                && raw.contains("\"status\":\"COMPLETED\"")
                                && raw.contains("\"completedByToken\":\"" + expectedToken + "\"")) {
                            return 2L;
                        }
                        if (!raw.contains("\"status\":\"IN_PROGRESS\"")
                                || !raw.contains("\"ownerToken\":\"" + expectedToken + "\"")) {
                            return 0L;
                        }
                        if (script == IdempotencyService.COMPLETE_IF_OWNED_SCRIPT) {
                            fakeRedis.put(key, (String) inv.getArguments()[3]);
                            return 1L;
                        }
                        if (script == IdempotencyService.RELEASE_IF_OWNED_SCRIPT) {
                            fakeRedis.remove(key);
                            return 1L;
                        }
                        return 0L;
                    }
                });
        lenient().when(redisTemplate.delete(anyString()))
                .thenAnswer(inv -> fakeRedis.remove(inv.getArgument(0)) != null);

        adminA = buildUser("user-a-admin", "admin@a.example", "soc-A", Roles.ADMIN);
        residentA = buildUser("user-a-res", "res@a.example", "soc-A", Roles.RESIDENT);
        adminB = buildUser("user-b-admin", "admin@b.example", "soc-B", Roles.ADMIN);
        platformAdmin = User.builder()
                .email("platform@civiclink.in")
                .platformRole(PlatformRole.PLATFORM_ADMIN)
                .role(null)
                .societyId(null)
                .status(Status.ACTIVE)
                .build();
        platformAdmin.setId("platform-1");
        societyA = buildSociety("soc-A", SocietyStatus.ACTIVE, SubscriptionStatus.ACTIVE);
        societyB = buildSociety("soc-B", SocietyStatus.ACTIVE, SubscriptionStatus.ACTIVE);

        lenient().when(customUserDetailsService.loadUserByUsername("admin@a.example")).thenReturn(adminA);
        lenient().when(customUserDetailsService.loadUserByUsername("res@a.example")).thenReturn(residentA);
        lenient().when(customUserDetailsService.loadUserByUsername("admin@b.example")).thenReturn(adminB);
        lenient().when(customUserDetailsService.loadUserByUsername("platform@civiclink.in")).thenReturn(platformAdmin);
        lenient().when(societyRepository.findById("soc-A")).thenReturn(Optional.of(societyA));
        lenient().when(societyRepository.findById("soc-B")).thenReturn(Optional.of(societyB));

        tokenAdminA = jwtService.generateToken(adminA);
        tokenResidentA = jwtService.generateToken(residentA);
        tokenAdminB = jwtService.generateToken(adminB);
        tokenPlatformAdmin = jwtService.generateToken(platformAdmin);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        fakeRedis.clear();
        idempotencyService.clearInMemoryStore();
        reset(customUserDetailsService, societyRepository, complaintService, redisTemplate, valueOperations, idempotencyService);
    }

    @Test
    @DisplayName("Live Tomcat ServletContext registers only outer cleanup, logging, and Spring Security chain (no duplicate security filters)")
    void tomcatServletContext_hasNoDuplicateSecurityFilterRegistrations() {
        Map<String, ? extends FilterRegistration> registrations = servletContext.getFilterRegistrations();

        assertThat(registrations.values())
                .extracting(FilterRegistration::getClassName)
                .contains(
                        TenantContextCleanupFilter.class.getName(),
                        RequestLoggingFilter.class.getName()
                )
                .doesNotContain(
                        "com.Application.SocietyManagement.core.security.RateLimitingFilter",
                        "com.Application.SocietyManagement.core.security.JwtAuthenticationFilter",
                        "com.Application.SocietyManagement.core.security.SubscriptionEnforcementFilter",
                        "com.Application.SocietyManagement.core.idempotency.IdempotencyFilter"
                );

        Order cleanupOrder = TenantContextCleanupFilter.class.getAnnotation(Order.class);
        Order loggingOrder = RequestLoggingFilter.class.getAnnotation(Order.class);
        assertThat(cleanupOrder.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
        assertThat(loggingOrder.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 1);
    }

    @Test
    @DisplayName("Unauthenticated POST (with and without Idempotency-Key) returns 401, carries X-Trace-Id, logs, and never calls IdempotencyService")
    void unauthenticatedPost_neverEntersIdempotencyFilter_andIsLogged(CapturedOutput output) {
        String body = "{\"title\":\"Unauth\",\"description\":\"Should fail\",\"category\":\"PLUMBING\"}";

        HttpHeaders noKeyHeaders = jsonHeaders(null, null);
        ResponseEntity<String> r1 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, noKeyHeaders), String.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r1.getHeaders().getFirst("X-Trace-Id")).isNotBlank();

        HttpHeaders withKeyHeaders = jsonHeaders(null, "unauth-evil-key");
        ResponseEntity<String> r2 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, withKeyHeaders), String.class);
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r2.getHeaders().getFirst("X-Trace-Id")).isNotBlank();

        verify(idempotencyService, never()).claimKey(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        assertThat(fakeRedis).isEmpty();
        awaitLogContains(output, r1.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/complaints", "401");
        awaitLogContains(output, r2.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/complaints", "401");
    }

    @Test
    @DisplayName("Authenticated unauthorized POST returns 403, logs with X-Trace-Id, executes auth/subscription once, and does not cache 403")
    void unauthorizedPost_returns403_loggedWithTraceId_andNotCached(CapturedOutput output) {
        String inviteBody = "{\"email\":\"new@a.example\",\"role\":\"RESIDENT\"}";
        HttpHeaders headers = jsonHeaders(tokenResidentA, "res-invite-key");

        ResponseEntity<String> r1 = restTemplate.exchange(
                "/api/v1/auth/invite", HttpMethod.POST, new HttpEntity<>(inviteBody, headers), String.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String traceId = r1.getHeaders().getFirst("X-Trace-Id");
        assertThat(traceId).isNotBlank();
        verify(customUserDetailsService, times(1)).loadUserByUsername("res@a.example");
        // /api/v1/auth is intentionally allow-listed in SubscriptionEnforcementFilter
        verify(societyRepository, never()).findById("soc-A");
        // 403 must be released, never cached in Redis
        assertThat(fakeRedis).isEmpty();
        awaitLogContains(output, traceId, "POST /api/v1/auth/invite", "403");
    }

    @Test
    @DisplayName("Authorized POST handles creation (201), replay (201), body mismatch (422), cross-tenant same key isolation, and concurrent conflict")
    void authorizedPost_idempotencyReplayMismatchTenantIsolationAndConcurrency() throws Exception {
        AtomicInteger createdCounter = new AtomicInteger(0);
        when(complaintService.create(any(CreateComplaintRequest.class), any(User.class))).thenAnswer(inv -> {
            int n = createdCounter.incrementAndGet();
            User caller = inv.getArgument(1);
            return ComplaintResponse.builder()
                    .id("c-" + caller.getSocietyId() + "-" + n)
                    .societyId(caller.getSocietyId())
                    .title(TenantContext.getSocietyId())
                    .build();
        });

        String bodyA = "{\"title\":\"Pipe Leak\",\"description\":\"Floor 2\",\"category\":\"PLUMBING\"}";
        String bodyDiff = "{\"title\":\"Different\",\"description\":\"Floor 3\",\"category\":\"ELECTRICAL\"}";

        // 1. Fresh request -> 201, replay=false, single auth + subscription + create
        ResponseEntity<String> r1 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(bodyA, jsonHeaders(tokenAdminA, "http-k1")), String.class);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r1.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(r1.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
        assertThat(r1.getHeaders().toString()).doesNotContain("ownerToken");
        assertThat(r1.getBody()).contains("soc-A").doesNotContain("ownerToken");
        verify(customUserDetailsService, times(1)).loadUserByUsername("admin@a.example");
        verify(societyRepository, times(1)).findById("soc-A");
        verify(complaintService, times(1)).create(any(CreateComplaintRequest.class), any(User.class));

        // 2. Replay -> 201, replay=true, complaintService NOT called again
        ResponseEntity<String> r2 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(bodyA, jsonHeaders(tokenAdminA, "http-k1")), String.class);
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r2.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(r2.getBody()).isEqualTo(r1.getBody());
        verify(complaintService, times(1)).create(any(CreateComplaintRequest.class), any(User.class));

        // 3. Same key with different payload -> 422
        ResponseEntity<String> r3 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(bodyDiff, jsonHeaders(tokenAdminA, "http-k1")), String.class);
        assertThat(r3.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        verify(complaintService, times(1)).create(any(CreateComplaintRequest.class), any(User.class));

        // 4. Tenant B using the EXACT same Idempotency-Key -> independent 201 (no cross-tenant replay/leak)
        ResponseEntity<String> rB = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(bodyA, jsonHeaders(tokenAdminB, "http-k1")), String.class);
        assertThat(rB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rB.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(rB.getBody()).contains("soc-B").doesNotContain("soc-A");
        verify(complaintService, times(2)).create(any(CreateComplaintRequest.class), any(User.class));

        // 5. Concurrent requests with the same key -> strictly 1 creates, other gets 409 (or replay)
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        reset(complaintService);
        when(complaintService.create(any(CreateComplaintRequest.class), any(User.class))).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return ComplaintResponse.builder().id("c-conc").societyId("soc-A").title("Conc").build();
        });

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> f1 = pool.submit(() -> restTemplate.exchange(
                    "/api/v1/complaints", HttpMethod.POST,
                    new HttpEntity<>(bodyA, jsonHeaders(tokenAdminA, "http-concurrent")), String.class));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ResponseEntity<String>> f2 = pool.submit(() -> restTemplate.exchange(
                    "/api/v1/complaints", HttpMethod.POST,
                    new HttpEntity<>(bodyA, jsonHeaders(tokenAdminA, "http-concurrent")), String.class));
            ResponseEntity<String> secondRes = f2.get(5, TimeUnit.SECONDS);
            release.countDown();
            ResponseEntity<String> firstRes = f1.get(5, TimeUnit.SECONDS);

            assertThat(firstRes.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(secondRes.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            verify(complaintService, times(1)).create(any(CreateComplaintRequest.class), any(User.class));
        }
    }

    @Test
    @DisplayName("Expired subscription returns 402 with X-Trace-Id, logs, and skips IdempotencyService; rate limit returns 429 once with X-Trace-Id")
    void expiredSubscription402_andRateLimit429_areLoggedAndExecuteOnce(CapturedOutput output) {
        // 1. Expired subscription -> 402
        societyA.setSubscriptionStatus(SubscriptionStatus.EXPIRED);
        String body = "{\"title\":\"Blocked\",\"description\":\"Sub expired\",\"category\":\"PLUMBING\"}";
        ResponseEntity<String> r402 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, jsonHeaders(tokenAdminA, "sub-exp-key")), String.class);
        assertThat(r402.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(r402.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
        verify(customUserDetailsService, times(1)).loadUserByUsername("admin@a.example");
        verify(societyRepository, times(1)).findById("soc-A");
        verify(idempotencyService, never()).claimKey(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        awaitLogContains(output, r402.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/complaints", "402");

        // 2. Rate limit -> 429, increment called EXACTLY once (no double RateLimitingFilter execution)
        when(valueOperations.increment(anyString())).thenReturn(6L);
        ResponseEntity<String> r429 = restTemplate.exchange(
                "/api/v1/auth/login", HttpMethod.POST,
                new HttpEntity<>("{\"email\":\"x@y.com\",\"password\":\"pw\"}", jsonHeaders(null, null)), String.class);
        assertThat(r429.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(r429.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
        verify(valueOperations, times(1)).increment(anyString());
        awaitLogContains(output, r429.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/auth/login", "429");
    }

    @Test
    @DisplayName("Unhandled controller exception returns 500 with X-Trace-Id, releases idempotency key for retry, and leaves TenantContext cleared")
    void controllerException_releasesKey_logsWithTraceId_andRetrySucceeds(CapturedOutput output) {
        String body = "{\"title\":\"Boom\",\"description\":\"Retry test\",\"category\":\"PLUMBING\"}";
        when(complaintService.create(any(CreateComplaintRequest.class), any(User.class)))
                .thenThrow(new RuntimeException("boom"))
                .thenReturn(ComplaintResponse.builder().id("c-retry").societyId("soc-A").title("Boom").build());

        ResponseEntity<String> r500 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, jsonHeaders(tokenAdminA, "retry-key")), String.class);
        assertThat(r500.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(r500.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
        assertThat(fakeRedis).isEmpty();
        awaitLogContains(output, r500.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/complaints", "500");

        ResponseEntity<String> r201 = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, jsonHeaders(tokenAdminA, "retry-key")), String.class);
        assertThat(r201.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r201.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(TenantContext.isSystemScope()).isFalse();
    }

    @Test
    @DisplayName("Redis failures fail open with structured WARN logs (no sensitive data), Micrometer counters, and Prometheus export")
    void redisFailure_remainsFailOpen_andRecordsMicrometerMetrics(CapturedOutput output) {
        double rateBefore = meterRegistry.counter("rate_limit.redis.errors").count();
        double idemBefore = meterRegistry.counter("idempotency.redis.fallback", "operation", "claimKey").count();

        when(valueOperations.increment(anyString())).thenThrow(new RuntimeException("redis down"));
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(complaintService.create(any(CreateComplaintRequest.class), any(User.class)))
                .thenReturn(ComplaintResponse.builder().id("c-fb").societyId("soc-A").title("FB").build());

        // RateLimitingFilter fails open on Redis error
        ResponseEntity<String> loginRes = restTemplate.exchange(
                "/api/v1/auth/login", HttpMethod.POST,
                new HttpEntity<>("{}", jsonHeaders(null, null)), String.class);
        assertThat(loginRes.getStatusCode()).isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(meterRegistry.counter("rate_limit.redis.errors").count()).isEqualTo(rateBefore + 1.0);

        // IdempotencyService falls back to in-memory store on Redis error
        String body = "{\"title\":\"FB\",\"description\":\"Redis down\",\"category\":\"PLUMBING\"}";
        ResponseEntity<String> postRes = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST, new HttpEntity<>(body, jsonHeaders(tokenAdminA, "fb-secret-key")), String.class);
        assertThat(postRes.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(meterRegistry.counter("idempotency.redis.fallback", "operation", "claimKey").count())
                .isEqualTo(idemBefore + 1.0);

        // Verify structured WARN logs without leaking idempotency key, tenant ID, or user email
        assertThat(output.getOut())
                .contains("component=rate_limiter")
                .contains("component=idempotency")
                .contains("fail_open=true")
                .doesNotContain("fb-secret-key");

        // Unauthenticated and non-platform-admin Prometheus scrapes must be denied; PLATFORM_ADMIN succeeds
        ResponseEntity<String> unauthProm = restTemplate.getForEntity("/actuator/prometheus", String.class);
        assertThat(unauthProm.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        HttpHeaders residentHeaders = new HttpHeaders();
        residentHeaders.setBearerAuth(tokenResidentA);
        ResponseEntity<String> residentProm = restTemplate.exchange(
                "/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(residentHeaders), String.class);
        assertThat(residentProm.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        HttpHeaders platformHeaders = new HttpHeaders();
        platformHeaders.setBearerAuth(tokenPlatformAdmin);
        ResponseEntity<String> promRes = restTemplate.exchange(
                "/actuator/prometheus", HttpMethod.GET, new HttpEntity<>(platformHeaders), String.class);
        assertThat(promRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(promRes.getBody())
                .contains("rate_limit_redis_errors_total")
                .contains("idempotency_redis_fallback_total")
                .contains("operation=\"claimKey\"")
                .doesNotContain("fb-secret-key")
                .doesNotContain("soc-A");

        // Health probes stay publicly accessible; other actuator endpoints are not publicly exposed
        assertThat(restTemplate.getForEntity("/actuator/health", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.getForEntity("/actuator/health/liveness", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.getForEntity("/actuator/metrics", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.getForEntity("/actuator/env", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Oversized HTTP POST (>1 MiB): unauthenticated returns 401; authenticated returns 413 without creating idempotency record")
    void oversizedHttpPost_enforcesAuthAnd413LimitWithoutIdempotencyRecord(CapturedOutput output) {
        String hugeBody = "{\"title\":\"Big\",\"description\":\"" + "a".repeat(1_050_000) + "\",\"category\":\"PLUMBING\"}";

        // Unauthenticated oversized -> 401 (never enters IdempotencyFilter)
        ResponseEntity<String> unauthRes = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST,
                new HttpEntity<>(hugeBody, jsonHeaders(null, "huge-unauth")), String.class);
        assertThat(unauthRes.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unauthRes.getHeaders().getFirst("X-Trace-Id")).isNotBlank();

        // Authenticated oversized with Idempotency-Key -> 413, no idempotency record
        ResponseEntity<String> authRes = restTemplate.exchange(
                "/api/v1/complaints", HttpMethod.POST,
                new HttpEntity<>(hugeBody, jsonHeaders(tokenAdminA, "huge-auth")), String.class);
        assertThat(authRes.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(authRes.getHeaders().getFirst("X-Trace-Id")).isNotBlank();
        assertThat(authRes.getBody()).contains("Payload Too Large");
        verify(idempotencyService, never()).claimKey(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        assertThat(fakeRedis).isEmpty();
        awaitLogContains(output, authRes.getHeaders().getFirst("X-Trace-Id"), "POST /api/v1/complaints", "413");
    }

    private static void awaitLogContains(CapturedOutput output, String traceId, String... expectedTokens) {
        await()
                .atMost(Duration.ofSeconds(3))
                .pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> {
                    String out = output.getOut();
                    assertThat(out).contains("[" + traceId + "]");
                    for (String token : expectedTokens) {
                        assertThat(out).contains(token);
                    }
                });
    }

    @Test
    @DisplayName("Anonymous public auth endpoints with Idempotency-Key never enter IdempotencyService or consume fallback during Redis outage")
    void anonymousPublicAuthEndpoints_withRedisDown_neverConsumeFallbackStore() {
        when(valueOperations.increment(anyString())).thenThrow(new RuntimeException("redis down"));
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));

        // Login with empty JSON -> 400 (must NOT be cached!)
        ResponseEntity<String> loginRes = restTemplate.exchange(
                "/api/v1/auth/login", HttpMethod.POST,
                new HttpEntity<>("{}", jsonHeaders(null, "anon-login-key-1")), String.class);
        assertThat(loginRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(loginRes.getHeaders().getFirst("Idempotent-Replayed")).isNull();

        // Signup with unique keys -> must bypass IdempotencyService
        for (int i = 0; i < 10; i++) {
            ResponseEntity<String> signupRes = restTemplate.exchange(
                    "/api/v1/auth/signup", HttpMethod.POST,
                    new HttpEntity<>("{}", jsonHeaders(null, "anon-signup-key-" + i)), String.class);
            assertThat(signupRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(signupRes.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        }

        // Accept-invite -> must bypass IdempotencyService
        ResponseEntity<String> inviteRes = restTemplate.exchange(
                "/api/v1/auth/accept-invite", HttpMethod.POST,
                new HttpEntity<>("{}", jsonHeaders(null, "anon-invite-key-1")), String.class);
        assertThat(inviteRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(inviteRes.getHeaders().getFirst("Idempotent-Replayed")).isNull();

        verify(idempotencyService, never()).claimKey(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        assertThat(idempotencyService.getInMemoryStoreSize()).isZero();
        assertThat(fakeRedis).isEmpty();
    }

    private static HttpHeaders jsonHeaders(String bearerToken, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private static User buildUser(String id, String email, String societyId, Roles role) {
        User u = User.builder()
                .email(email)
                .societyId(societyId)
                .role(role)
                .status(Status.ACTIVE)
                .build();
        u.setId(id);
        return u;
    }

    private static Society buildSociety(String id, SocietyStatus status, SubscriptionStatus subStatus) {
        Society s = Society.builder()
                .status(status)
                .subscriptionStatus(subStatus)
                .build();
        s.setId(id);
        return s;
    }
}
