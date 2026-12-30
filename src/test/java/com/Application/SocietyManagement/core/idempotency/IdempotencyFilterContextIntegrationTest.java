package com.Application.SocietyManagement.core.idempotency;

import com.Application.SocietyManagement.core.config.MongoIndexInitializer;
import com.Application.SocietyManagement.core.logging.RequestLoggingFilter;
import com.Application.SocietyManagement.core.security.JwtAuthenticationFilter;
import com.Application.SocietyManagement.core.security.RateLimitingFilter;
import com.Application.SocietyManagement.core.security.SubscriptionEnforcementFilter;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.main.lazy-initialization=false",
        "jwt.secret=test-jwt-secret-key-with-at-least-32-bytes-entropy-012345",
        "security.pepper=test-security-pepper-16b",
        "spring.data.mongodb.uri=mongodb://localhost:27017/society_ctx_test",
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
        "subscription.scheduler.enabled=false"
})
@DisplayName("Integration: Spring Context, Actuator Wiring & Filter Execution Semantics")
class IdempotencyFilterContextIntegrationTest {

    @MockitoBean(name = "seedAdmin")
    private ApplicationRunner seedAdmin;

    @MockitoBean
    private MongoIndexInitializer mongoIndexInitializer;

    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;

    @MockitoBean
    private SocietyRepository societyRepository;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private IdempotencyFilter idempotencyFilter;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private TenantContextCleanupFilter tenantContextCleanupFilter;

    @Autowired
    private RateLimitingFilter rateLimitingFilter;

    @Autowired
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @Autowired
    private SubscriptionEnforcementFilter subscriptionEnforcementFilter;

    @Autowired
    private RequestLoggingFilter requestLoggingFilter;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mvcHandlerMapping;

    @Autowired
    private SecurityFilterChain securityFilterChain;

    @Autowired
    @Qualifier("springSecurityFilterChain")
    private FilterChainProxy springSecurityFilterChain;

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
        idempotencyService.clearInMemoryStore();
        reset(customUserDetailsService, societyRepository);
    }

    @Test
    @DisplayName("Both MVC and Actuator handler mappings exist and IdempotencyFilter binds to requestMappingHandlerMapping")
    void idempotencyFilter_bindsToMvcHandlerMapping_withActuatorPresent() {
        Map<String, RequestMappingHandlerMapping> mappings =
                context.getBeansOfType(RequestMappingHandlerMapping.class);

        assertThat(mappings).containsKeys("requestMappingHandlerMapping", "controllerEndpointHandlerMapping");
        assertThat(ReflectionTestUtils.getField(idempotencyFilter, "handlerMapping"))
                .isSameAs(mvcHandlerMapping)
                .isNotSameAs(mappings.get("controllerEndpointHandlerMapping"));
    }

    @Test
    @DisplayName("No security-chain filter is auto-registered with the servlet container, and SecurityFilterChain order is exact")
    void allCustomFilters_haveNoDuplicateRegistration_andPreserveSecurityOrder() {
        assertDisabledRegistration("rateLimitingFilterRegistration", rateLimitingFilter);
        assertDisabledRegistration("jwtAuthenticationFilterRegistration", jwtAuthenticationFilter);
        assertDisabledRegistration("subscriptionEnforcementFilterRegistration", subscriptionEnforcementFilter);
        assertDisabledRegistration("idempotencyFilterRegistration", idempotencyFilter);

        List<Filter> filters = securityFilterChain.getFilters();
        // Outer servlet-only filters must not also live inside SecurityFilterChain
        assertThat(filters).doesNotContain(tenantContextCleanupFilter, requestLoggingFilter);

        assertThat(filters.stream().filter(f -> f == rateLimitingFilter).count()).isEqualTo(1);
        assertThat(filters.stream().filter(f -> f == jwtAuthenticationFilter).count()).isEqualTo(1);
        assertThat(filters.stream().filter(f -> f == subscriptionEnforcementFilter).count()).isEqualTo(1);
        assertThat(filters.stream().filter(f -> f == idempotencyFilter).count()).isEqualTo(1);

        int rateIdx = filters.indexOf(rateLimitingFilter);
        int jwtIdx = filters.indexOf(jwtAuthenticationFilter);
        int subIdx = filters.indexOf(subscriptionEnforcementFilter);
        int idemIdx = filters.indexOf(idempotencyFilter);
        int authzIdx = indexOfType(filters, AuthorizationFilter.class);

        assertThat(rateIdx).isGreaterThanOrEqualTo(0);
        assertThat(jwtIdx).isGreaterThan(rateIdx);
        assertThat(subIdx).isGreaterThan(jwtIdx);
        assertThat(authzIdx).isGreaterThan(subIdx);
        assertThat(idemIdx).isGreaterThan(authzIdx);
    }

    @Test
    @DisplayName("Execution semantics: auth, tenant context, subscription check, idempotency replay, and cleanup run once in order")
    void fullFilterChain_executesAuthTenantSubscriptionIdempotencyAndCleanupCorrectly() throws Exception {
        User user = User.builder()
                .email("admin@a.example")
                .societyId("soc-A")
                .role(Roles.ADMIN)
                .status(Status.ACTIVE)
                .build();
        user.setId("user-1");
        Society activeSociety = Society.builder()
                .status(SocietyStatus.ACTIVE)
                .subscriptionStatus(SubscriptionStatus.ACTIVE)
                .build();
        activeSociety.setId("soc-A");

        when(customUserDetailsService.loadUserByUsername("admin@a.example")).thenReturn(user);
        when(societyRepository.findById("soc-A")).thenReturn(Optional.of(activeSociety));
        String token = jwtService.generateToken(user);

        AtomicInteger downstreamCalls = new AtomicInteger(0);
        AtomicReference<String> observedTenant = new AtomicReference<>();
        AtomicReference<Authentication> observedAuth = new AtomicReference<>();

        FilterChain terminalChain = (req, res) -> {
            downstreamCalls.incrementAndGet();
            observedTenant.set(TenantContext.getSocietyId());
            observedAuth.set(SecurityContextHolder.getContext().getAuthentication());
            res.setContentType("application/json");
            res.getWriter().write("{\"ok\":true}");
        };

        // 1. Seed a stale TenantContext to confirm entry cleanup before request executes
        TenantContext.setSocietyId("stale-society");

        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req1.addHeader("Authorization", "Bearer " + token);
        req1.addHeader("Idempotency-Key", "exec-key-1");
        req1.setContentType("application/json");
        req1.setContent("{\"title\":\"Leak\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res1 = new MockHttpServletResponse();

        tenantContextCleanupFilter.doFilter(req1, res1,
                (r, s) -> springSecurityFilterChain.doFilter(r, s, terminalChain));

        assertThat(res1.getStatus()).isEqualTo(200);
        assertThat(res1.getHeader("Idempotent-Replayed")).isEqualTo("false");
        assertThat(observedTenant.get()).isEqualTo("soc-A");
        assertThat(observedAuth.get()).isNotNull();
        assertThat(observedAuth.get().getName()).isEqualTo("admin@a.example");
        assertThat(downstreamCalls.get()).isEqualTo(1);
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(TenantContext.isSystemScope()).isFalse();
        verify(customUserDetailsService, times(1)).loadUserByUsername("admin@a.example");
        verify(societyRepository, times(1)).findById("soc-A");

        // 2. Replayed request with same Idempotency-Key must return cached response without hitting downstream
        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/v1/complaints");
        req2.addHeader("Authorization", "Bearer " + token);
        req2.addHeader("Idempotency-Key", "exec-key-1");
        req2.setContentType("application/json");
        req2.setContent("{\"title\":\"Leak\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res2 = new MockHttpServletResponse();

        tenantContextCleanupFilter.doFilter(req2, res2,
                (r, s) -> springSecurityFilterChain.doFilter(r, s, terminalChain));

        assertThat(res2.getStatus()).isEqualTo(200);
        assertThat(res2.getHeader("Idempotent-Replayed")).isEqualTo("true");
        assertThat(res2.getContentAsString()).isEqualTo("{\"ok\":true}");
        assertThat(downstreamCalls.get()).isEqualTo(1);
        assertThat(TenantContext.getSocietyId()).isNull();

        // 3. Downstream exception must still clear TenantContext and release the idempotency key
        MockHttpServletRequest reqErr = new MockHttpServletRequest("POST", "/api/v1/complaints");
        reqErr.addHeader("Authorization", "Bearer " + token);
        reqErr.addHeader("Idempotency-Key", "exec-key-err");
        reqErr.setContentType("application/json");
        reqErr.setContent("{\"title\":\"Boom\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resErr = new MockHttpServletResponse();

        assertThatThrownBy(() -> tenantContextCleanupFilter.doFilter(reqErr, resErr,
                (r, s) -> springSecurityFilterChain.doFilter(r, s, (rq, rs) -> {
                    throw new IllegalStateException("downstream failure");
                })))
                .isInstanceOf(IllegalStateException.class);
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(TenantContext.isSystemScope()).isFalse();

        // 4. Expired subscription must short-circuit with 402 before downstream execution
        activeSociety.setSubscriptionStatus(SubscriptionStatus.EXPIRED);
        MockHttpServletRequest reqSub = new MockHttpServletRequest("POST", "/api/v1/complaints");
        reqSub.addHeader("Authorization", "Bearer " + token);
        reqSub.addHeader("Idempotency-Key", "exec-key-sub");
        reqSub.setContentType("application/json");
        reqSub.setContent("{\"title\":\"Blocked\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resSub = new MockHttpServletResponse();

        tenantContextCleanupFilter.doFilter(reqSub, resSub,
                (r, s) -> springSecurityFilterChain.doFilter(r, s, terminalChain));

        assertThat(resSub.getStatus()).isEqualTo(402);
        assertThat(downstreamCalls.get()).isEqualTo(1);
        assertThat(TenantContext.getSocietyId()).isNull();

        // 5. Unauthenticated request to protected endpoint returns 401 and leaves TenantContext cleared
        SecurityContextHolder.clearContext();
        MockHttpServletRequest reqUnauth = new MockHttpServletRequest("GET", "/api/v1/complaints");
        MockHttpServletResponse resUnauth = new MockHttpServletResponse();

        tenantContextCleanupFilter.doFilter(reqUnauth, resUnauth,
                (r, s) -> springSecurityFilterChain.doFilter(r, s, terminalChain));

        assertThat(resUnauth.getStatus()).isEqualTo(401);
        assertThat(resUnauth.getContentAsString()).contains("Unauthorized");
        assertThat(TenantContext.getSocietyId()).isNull();
    }

    private void assertDisabledRegistration(String beanName, Filter expectedFilter) {
        @SuppressWarnings("unchecked")
        FilterRegistrationBean<Filter> registration =
                context.getBean(beanName, FilterRegistrationBean.class);
        assertThat(registration.getFilter()).isSameAs(expectedFilter);
        assertThat(registration.isEnabled()).isFalse();
    }

    private static int indexOfType(List<Filter> filters, Class<? extends Filter> type) {
        for (int i = 0; i < filters.size(); i++) {
            if (type.isInstance(filters.get(i))) {
                return i;
            }
        }
        return -1;
    }
}
