package com.Application.SocietyManagement.core.config;

import com.Application.SocietyManagement.core.security.JwtAuthenticationFilter;
import com.Application.SocietyManagement.core.security.PepperedPasswordEncoder;
import com.Application.SocietyManagement.core.security.RateLimitingFilter;
import com.Application.SocietyManagement.core.security.SubscriptionEnforcementFilter;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler;
import org.springframework.security.access.expression.method.MethodSecurityExpressionHandler;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableMethodSecurity
@EnableWebSecurity
public class SecurityConfig {

    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    // NO JwtAuthenticationFilter field here
    private final CustomUserDetailsService customUserDetailsService;
    private final JwtService jwtService;
    private final RateLimitingFilter rateLimitingFilter;
    private final SubscriptionEnforcementFilter subscriptionEnforcementFilter;
    private final com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter tenantContextCleanupFilter;
    private final com.Application.SocietyManagement.core.idempotency.IdempotencyFilter idempotencyFilter;

    public SecurityConfig(CustomUserDetailsService customUserDetailsService,
                          JwtService jwtService,
                          RateLimitingFilter rateLimitingFilter,
                          SubscriptionEnforcementFilter subscriptionEnforcementFilter) {
        this(customUserDetailsService, jwtService, rateLimitingFilter, subscriptionEnforcementFilter, new com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter(), null);
    }

    public SecurityConfig(CustomUserDetailsService customUserDetailsService,
                          JwtService jwtService,
                          RateLimitingFilter rateLimitingFilter,
                          SubscriptionEnforcementFilter subscriptionEnforcementFilter,
                          com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter tenantContextCleanupFilter) {
        this(customUserDetailsService, jwtService, rateLimitingFilter, subscriptionEnforcementFilter, tenantContextCleanupFilter, null);
    }

    public SecurityConfig(CustomUserDetailsService customUserDetailsService,
                          JwtService jwtService,
                          RateLimitingFilter rateLimitingFilter,
                          SubscriptionEnforcementFilter subscriptionEnforcementFilter,
                          com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter tenantContextCleanupFilter,
                          @org.springframework.beans.factory.annotation.Autowired(required = false) com.Application.SocietyManagement.core.idempotency.IdempotencyFilter idempotencyFilter) {
        this.customUserDetailsService = customUserDetailsService;
        this.jwtService = jwtService;
        this.rateLimitingFilter = rateLimitingFilter;
        this.subscriptionEnforcementFilter = subscriptionEnforcementFilter;
        this.tenantContextCleanupFilter = tenantContextCleanupFilter != null ? tenantContextCleanupFilter : new com.Application.SocietyManagement.core.tenant.TenantContextCleanupFilter();
        this.idempotencyFilter = idempotencyFilter;
    }

    @Value("${security.pepper}")
    private String pepper;

    @Value("${app.cors.allowed-origins:http://localhost:3000}")
    private String allowedOrigins;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new PepperedPasswordEncoder(pepper);
    }

    @Bean
    public JwtAuthenticationFilter jwtAuthenticationFilter(
            @org.springframework.beans.factory.annotation.Autowired(required = false) com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new JwtAuthenticationFilter(jwtService, customUserDetailsService, objectMapper);
    }

    @Bean
    public AuthenticationManager authenticationManager(
            AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        List<String> origins = (allowedOrigins != null && !allowedOrigins.isBlank())
                ? Arrays.stream(allowedOrigins.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList()
                : List.of("http://localhost:3000", "http://localhost:5173");
        config.setAllowedOriginPatterns(origins);
        config.setAllowedMethods(List.of("GET","POST","PUT","PATCH","DELETE","OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("Authorization", "X-Trace-Id", "Content-Disposition"));
        UrlBasedCorsConfigurationSource source =
                new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    public RoleHierarchy roleHierarchy() {
        return RoleHierarchyImpl.withDefaultRolePrefix()
                .role("SUPER_ADMIN").implies("ADMIN")
                .role("ADMIN").implies("RESIDENT")
                .build();
    }

    @Bean
    public MethodSecurityExpressionHandler methodSecurityExpressionHandler(RoleHierarchy roleHierarchy) {
        DefaultMethodSecurityExpressionHandler expressionHandler = new DefaultMethodSecurityExpressionHandler();
        expressionHandler.setRoleHierarchy(roleHierarchy);
        return expressionHandler;
    }

    @Bean
    public org.springframework.security.web.AuthenticationEntryPoint authenticationEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
            java.util.Map<String, Object> body = java.util.Map.of(
                    "timestamp", java.time.Instant.now().toString(),
                    "status", 401,
                    "error", "Unauthorized",
                    "message", authException.getMessage() != null ? authException.getMessage() : "Full authentication is required to access this resource",
                    "path", request.getRequestURI()
            );
            OBJECT_MAPPER.writeValue(response.getOutputStream(), body);
        };
    }

    @Bean
    public org.springframework.security.web.access.AccessDeniedHandler accessDeniedHandler() {
        return (request, response, accessDeniedException) -> {
            response.setStatus(jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
            java.util.Map<String, Object> body = java.util.Map.of(
                    "timestamp", java.time.Instant.now().toString(),
                    "status", 403,
                    "error", "Forbidden",
                    "message", accessDeniedException.getMessage() != null ? accessDeniedException.getMessage() : "Access is denied",
                    "path", request.getRequestURI()
            );
            OBJECT_MAPPER.writeValue(response.getOutputStream(), body);
        };
    }

    @Bean
    @SuppressWarnings({"java:S4502", "squid:S4502"})
    public SecurityFilterChain filterChain(HttpSecurity http, JwtAuthenticationFilter jwtAuthenticationFilter) throws Exception {
        http
                // Disabling CSRF is safe: this is a stateless REST API using Bearer JWT authentication.
                // Browsers do not attach Authorization headers automatically on cross-site requests,
                // and no session cookies or HTTP credentials are used.
                .csrf(AbstractHttpConfigurer::disable)
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(org.springframework.security.config.Customizer.withDefaults())
                        .httpStrictTransportSecurity(hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(31536000))
                )
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint())
                        .accessDeniedHandler(accessDeniedHandler())
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/api/v1/auth/login",
                                "/api/v1/auth/signup",
                                "/api/v1/auth/accept-invite",
                                "/api/v1/health",
                                "/api/v1/societies/join/**",
                                "/api/v1/societies/register",
                                "/api/v1/webhooks/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v3/api-docs/**",
                                "/api-docs/**",
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/prometheus"
                        ).permitAll()
                        .anyRequest().authenticated()
                )
                .userDetailsService(customUserDetailsService)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .addFilterBefore(tenantContextCleanupFilter, RateLimitingFilter.class)
                .addFilterBefore(rateLimitingFilter,
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(
                        jwtAuthenticationFilter,
                        UsernamePasswordAuthenticationFilter.class
                )
                .addFilterAfter(subscriptionEnforcementFilter, JwtAuthenticationFilter.class);

        if (idempotencyFilter != null) {
            http.addFilterAfter(idempotencyFilter, SubscriptionEnforcementFilter.class);
        }

        return http.build();
    }
}
