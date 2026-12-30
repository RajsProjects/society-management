package com.Application.SocietyManagement.core.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Integration: ProductionSecurityValidator Eager Initialization Under Lazy Init")
class ProductionSecurityValidatorContextTest {

    @Configuration
    @Import(ProductionSecurityValidator.class)
    static class ValidatorOnlyConfig {
    }

    private static Map<String, Object> validProdProperties() {
        Map<String, Object> props = new HashMap<>();
        props.put("spring.main.banner-mode", "off");
        props.put("spring.main.lazy-initialization", "true");
        props.put("spring.config.location", "optional:classpath:/nonexistent-config/");
        props.put("jwt.secret", "c8f2a937e1b40285d9472304918e65f3a0981726453891024756182930491827");
        props.put("security.pepper", "9f8e7d6c5b4a3210123456789abcdef0");
        props.put("platform.admin.password", "SuperSecureP@ssw0rd2026!");
        props.put("platform.admin.email", "ops@civiclink.in");
        props.put("razorpay.mode", "live");
        props.put("razorpay.key-id", "rzp_live_abc123xyz456");
        props.put("razorpay.key-secret", "secret_live_key_98765");
        props.put("razorpay.webhook-secret", "whsec_live_token_4321");
        return props;
    }

    @Test
    @DisplayName("Prod profile with lazy-initialization=true eagerly instantiates validator and succeeds with valid live secrets")
    void prodProfile_withLazyInitTrue_executesValidatorAndStartsWithValidSecrets() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .properties(validProdProperties())
                .run()) {
            String[] names = ctx.getBeanNamesForType(ProductionSecurityValidator.class);
            assertThat(names).hasSize(1);
            assertThat(ctx.getBeanFactory().containsSingleton(names[0])).isTrue();
            assertThat(ctx.getBean(ProductionSecurityValidator.class)).isNotNull();
        }
    }

    @Test
    @DisplayName("Prod profile with RAZORPAY_MODE=test and valid rzp_test_ credentials starts cleanly")
    void prodProfile_withExplicitTestMode_startsWithTestCredentials() {
        Map<String, Object> props = validProdProperties();
        props.put("razorpay.mode", "test");
        props.put("razorpay.key-id", "rzp_test_beta123xyz456");
        props.put("razorpay.key-secret", "secret_test_key_98765");
        props.put("razorpay.webhook-secret", "whsec_test_token_4321");

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .properties(props)
                .run()) {
            assertThat(ctx.getBean(ProductionSecurityValidator.class)).isNotNull();
        }
    }

    @Test
    @DisplayName("Prod profile rejects mismatched mode/key and missing/invalid RAZORPAY_MODE without leaking secrets")
    void prodProfile_withInvalidModeOrMismatch_failsStartupWithoutLeakingSecrets() {
        String testKey = "rzp_test_sentinel999";
        String liveKey = "rzp_live_sentinel999";

        Map<String, Object> testModeLiveKey = validProdProperties();
        testModeLiveKey.put("razorpay.mode", "test");
        testModeLiveKey.put("razorpay.key-id", liveKey);
        assertThatThrownBy(() -> new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE).profiles("prod").properties(testModeLiveKey).run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Production startup aborted due to 1")
                .hasMessageNotContaining(liveKey);

        Map<String, Object> liveModeTestKey = validProdProperties();
        liveModeTestKey.put("razorpay.mode", "live");
        liveModeTestKey.put("razorpay.key-id", testKey);
        assertThatThrownBy(() -> new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE).profiles("prod").properties(liveModeTestKey).run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Production startup aborted due to 1")
                .hasMessageNotContaining(testKey);

        Map<String, Object> missingMode = validProdProperties();
        missingMode.remove("razorpay.mode");
        assertThatThrownBy(() -> new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE).profiles("prod").properties(missingMode).run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Production startup aborted due to 1");
    }

    @Test
    @DisplayName("Prod profile with lazy-initialization=true fails startup when required secrets are missing")
    void prodProfile_withLazyInitTrue_missingSecretsFailStartup() {
        Map<String, Object> props = validProdProperties();
        props.put("jwt.secret", "");
        props.put("security.pepper", "");
        props.put("platform.admin.password", "");
        props.put("platform.admin.email", "");
        props.put("razorpay.mode", "");
        props.put("razorpay.key-id", "");
        props.put("razorpay.key-secret", "");
        props.put("razorpay.webhook-secret", "");

        assertThatThrownBy(() -> new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .properties(props)
                .run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Production startup aborted due to 8");
    }

    @Test
    @DisplayName("Prod profile with lazy-initialization=true rejects placeholder/weak secrets without leaking secret values")
    void prodProfile_withLazyInitTrue_weakSecretsFailWithoutLeakingValues() {
        String sentinelJwt = "replace-with-short-sentinel-jwt";
        String sentinelPepper = "replace-with-x";
        String sentinelAdminPw = "ChangeMe123!";
        String sentinelRzpKey = "rzp_test_sentinel123";
        String sentinelRzpSecret = "dummy";
        String sentinelWebhook = "dummy";

        Map<String, Object> props = validProdProperties();
        props.put("jwt.secret", sentinelJwt);
        props.put("security.pepper", sentinelPepper);
        props.put("platform.admin.password", sentinelAdminPw);
        props.put("platform.admin.email", "admin@civiclink.local");
        props.put("razorpay.mode", "live");
        props.put("razorpay.key-id", sentinelRzpKey);
        props.put("razorpay.key-secret", sentinelRzpSecret);
        props.put("razorpay.webhook-secret", sentinelWebhook);

        assertThatThrownBy(() -> new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .properties(props)
                .run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Production startup aborted due to 7")
                .hasMessageNotContaining(sentinelJwt)
                .hasMessageNotContaining(sentinelPepper)
                .hasMessageNotContaining(sentinelRzpKey)
                .hasMessageNotContaining(sentinelRzpSecret)
                .hasMessageNotContaining(sentinelWebhook);
    }

    @Test
    @DisplayName("Non-production profile with lazy-initialization=true still starts with default placeholders")
    void nonProdProfile_withLazyInitTrue_permitsDefaults() {
        Map<String, Object> props = validProdProperties();
        props.put("platform.admin.password", "ChangeMe123!");
        props.put("razorpay.key-id", "rzp_test_dummy");

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ValidatorOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("dev")
                .properties(props)
                .run()) {
            String[] names = ctx.getBeanNamesForType(ProductionSecurityValidator.class);
            assertThat(names).hasSize(1);
            assertThat(ctx.getBeanFactory().containsSingleton(names[0])).isTrue();
        }
    }
}
