package com.Application.SocietyManagement.core.config;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Validates critical security secrets at startup.
 * In production profiles ("prod" or "production"), it strictly enforces rotated,
 * cryptographically strong secrets and explicit Razorpay payment mode alignment
 * ({@code RAZORPAY_MODE=test|live}) decoupled from the Spring profile.
 * Marked {@code @Lazy(false)} so validation runs eagerly even when
 * {@code spring.main.lazy-initialization=true}.
 */
@Slf4j
@Component
@Lazy(false)
@RequiredArgsConstructor
public class ProductionSecurityValidator {

    private final Environment environment;

    @Value("${jwt.secret:}")
    private String jwtSecret;

    @Value("${security.pepper:}")
    private String securityPepper;

    @Value("${platform.admin.password:}")
    private String adminPassword;

    @Value("${platform.admin.email:}")
    private String adminEmail;

    @Value("${razorpay.mode:}")
    private String razorpayMode;

    @Value("${razorpay.key-id:}")
    private String razorpayKeyId;

    @Value("${razorpay.key-secret:}")
    private String razorpayKeySecret;

    @Value("${razorpay.webhook-secret:}")
    private String razorpayWebhookSecret;

    @PostConstruct
    public void validateSecrets() {
        boolean isProduction = environment.acceptsProfiles(Profiles.of("prod", "production"));

        if (!isProduction) {
            // Development sanity warnings
            if ("ChangeMe123!".equals(adminPassword)) {
                log.warn("SECURITY WARNING: Using default PLATFORM_ADMIN_PASSWORD ('ChangeMe123!'). Rotate immediately before staging/production!");
            }
            if (razorpayKeyId != null && razorpayKeyId.contains("dummy")) {
                log.info("Running with Razorpay sandbox/dummy test credentials in non-production profile.");
            }
            return;
        }

        log.info("Enforcing production security validations and secret integrity checks...");
        List<String> violations = new ArrayList<>();

        // 1. JWT Secret Verification
        if (jwtSecret == null || jwtSecret.isBlank() || jwtSecret.contains("replace-with") || jwtSecret.length() < 32) {
            violations.add("JWT_SECRET must be set in production, at least 32 characters (256-bit entropy), and not contain default placeholders.");
        }

        // 2. Security Pepper Verification
        if (securityPepper == null || securityPepper.isBlank() || securityPepper.contains("replace-with") || securityPepper.length() < 16) {
            violations.add("SECURITY_PEPPER must be set in production, at least 16 characters, and not contain default placeholders.");
        }

        // 3. Platform Admin Password Verification
        if (adminPassword == null || adminPassword.isBlank() || "ChangeMe123!".equals(adminPassword) || adminPassword.length() < 12) {
            violations.add("PLATFORM_ADMIN_PASSWORD must be explicitly rotated in production (min 12 chars, not 'ChangeMe123!').");
        }

        // 4. Platform Admin Email Verification
        if (adminEmail == null || adminEmail.isBlank() || adminEmail.contains("local") || adminEmail.contains("example")) {
            violations.add("PLATFORM_ADMIN_EMAIL must be a valid production operational address.");
        }

        // 5. Razorpay Mode & Credentials Verification (explicitly decoupled from Spring profile)
        String normalizedMode = razorpayMode != null ? razorpayMode.trim().toLowerCase(Locale.ROOT) : "";
        boolean isTestMode = "test".equals(normalizedMode);
        boolean isLiveMode = "live".equals(normalizedMode);
        if (!isTestMode && !isLiveMode) {
            violations.add("RAZORPAY_MODE must be explicitly set to 'test' or 'live' in production profile.");
        }

        String trimmedKeyId = razorpayKeyId != null ? razorpayKeyId.trim() : "";
        if (trimmedKeyId.isBlank() || trimmedKeyId.toLowerCase(Locale.ROOT).contains("dummy")) {
            violations.add("RAZORPAY_KEY_ID must be configured to a valid non-dummy key matching RAZORPAY_MODE.");
        } else if (isTestMode && (!trimmedKeyId.startsWith("rzp_test_") || trimmedKeyId.length() <= "rzp_test_".length())) {
            violations.add("RAZORPAY_KEY_ID must start with 'rzp_test_' when RAZORPAY_MODE=test (live keys are rejected).");
        } else if (isLiveMode && (!trimmedKeyId.startsWith("rzp_live_") || trimmedKeyId.length() <= "rzp_live_".length())) {
            violations.add("RAZORPAY_KEY_ID must start with 'rzp_live_' when RAZORPAY_MODE=live (test keys are rejected).");
        }

        if (razorpayKeySecret == null || razorpayKeySecret.isBlank() || "dummy".equalsIgnoreCase(razorpayKeySecret.trim())) {
            violations.add("RAZORPAY_KEY_SECRET must be set to a valid non-dummy secret matching RAZORPAY_MODE.");
        }
        if (razorpayWebhookSecret == null || razorpayWebhookSecret.isBlank() || "dummy".equalsIgnoreCase(razorpayWebhookSecret.trim())) {
            violations.add("RAZORPAY_WEBHOOK_SECRET must be set to a valid non-dummy secret for webhook signature validation.");
        }

        if (!violations.isEmpty()) {
            log.error("==========================================================================");
            log.error(" CRITICAL PRODUCTION SECURITY AUDIT FAILURE - REFUSING TO START TOMCAT");
            log.error("==========================================================================");
            violations.forEach(v -> log.error(" -> [SECURITY VIOLATION] {}", v));
            log.error("==========================================================================");
            throw new IllegalStateException("Production startup aborted due to " + violations.size()
                    + " unrotated or insecure secrets. Please provide real production secrets via environment variables.");
        }

        log.info("Production security secrets verified (RAZORPAY_MODE={}): All required secrets are configured.", normalizedMode);
    }
}
