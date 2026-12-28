package com.Application.SocietyManagement.subscription.config;

import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Integration: PlanPricingConfig Single-Plan YAML Binding & Startup Validation")
class PlanPricingConfigTest {

    @Configuration
    @EnableConfigurationProperties
    @Import(PlanPricingConfig.class)
    static class PricingOnlyConfig {
    }

    private static List<PropertySource<?>> loadYamlSources(String resourceName) throws Exception {
        return new YamlPropertySourceLoader().load(resourceName, new ClassPathResource(resourceName));
    }

    private static Map<String, Object> baseProps() {
        Map<String, Object> props = new HashMap<>();
        props.put("spring.main.banner-mode", "off");
        props.put("spring.main.lazy-initialization", "true");
        props.put("spring.config.location", "optional:classpath:/nonexistent-config/");
        return props;
    }

    @Test
    @DisplayName("application.yaml binds single STANDARD plan to 499900 paise, 28 days, INR eagerly under lazy-init")
    void applicationYaml_bindsSinglePlanValues() throws Exception {
        List<PropertySource<?>> yamlSources = loadYamlSources("application.yaml");

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(PricingOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .properties(baseProps())
                .initializers(c -> yamlSources.forEach(s -> c.getEnvironment().getPropertySources().addLast(s)))
                .run()) {
            String[] names = ctx.getBeanNamesForType(PlanPricingConfig.class);
            assertThat(names).hasSize(1);
            assertThat(ctx.getBeanFactory().containsSingleton(names[0])).isTrue();

            PlanPricingConfig cfg = ctx.getBean(PlanPricingConfig.class);
            assertThat(cfg.getPurchasablePlan()).isEqualTo(SubscriptionPlan.STANDARD);
            assertThat(cfg.getAmount()).isEqualTo(499900L);
            assertThat(cfg.getDurationDays()).isEqualTo(28);
            assertThat(cfg.getCurrency()).isEqualTo("INR");
            assertThat(cfg.getAmountFor(null)).isEqualTo(499900L);
            assertThat(cfg.getAmountFor(SubscriptionPlan.STANDARD)).isEqualTo(499900L);
        }
    }

    @Test
    @DisplayName("application-prod.yml binds single STANDARD plan to 499900 paise, 28 days, INR eagerly under lazy-init")
    void applicationProdYaml_bindsSinglePlanValues() throws Exception {
        List<PropertySource<?>> yamlSources = loadYamlSources("application-prod.yml");

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(PricingOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .properties(baseProps())
                .initializers(c -> yamlSources.forEach(s -> c.getEnvironment().getPropertySources().addLast(s)))
                .run()) {
            PlanPricingConfig cfg = ctx.getBean(PlanPricingConfig.class);
            assertThat(cfg.getPurchasablePlan()).isEqualTo(SubscriptionPlan.STANDARD);
            assertThat(cfg.getAmount()).isEqualTo(499900L);
            assertThat(cfg.getDurationDays()).isEqualTo(28);
            assertThat(cfg.getCurrency()).isEqualTo("INR");
        }
    }

    @Test
    @DisplayName("Startup fails when amount, duration-days, or currency is missing or non-positive")
    void invalidOrMissingConfig_failsStartup() {
        Map<String, Object> missingAmount = baseProps();
        missingAmount.put("razorpay.plan.duration-days", "28");
        missingAmount.put("razorpay.currency", "INR");
        assertStartupFails(missingAmount, "razorpay.plan.amount");

        Map<String, Object> zeroAmount = baseProps();
        zeroAmount.put("razorpay.plan.amount", "0");
        zeroAmount.put("razorpay.plan.duration-days", "28");
        zeroAmount.put("razorpay.currency", "INR");
        assertStartupFails(zeroAmount, "razorpay.plan.amount");

        Map<String, Object> negativeDuration = baseProps();
        negativeDuration.put("razorpay.plan.amount", "499900");
        negativeDuration.put("razorpay.plan.duration-days", "-28");
        negativeDuration.put("razorpay.currency", "INR");
        assertStartupFails(negativeDuration, "razorpay.plan.duration-days");

        Map<String, Object> blankCurrency = baseProps();
        blankCurrency.put("razorpay.plan.amount", "499900");
        blankCurrency.put("razorpay.plan.duration-days", "28");
        blankCurrency.put("razorpay.currency", " ");
        assertStartupFails(blankCurrency, "razorpay.currency");
    }

    @Test
    @SuppressWarnings("deprecation")
    @DisplayName("Legacy and TRIAL/ENTERPRISE plans are rejected for purchase while enum values remain for history")
    void legacyPlans_rejectedForPurchase_butEnumValuesPreserved() {
        PlanPricingConfig cfg = new PlanPricingConfig();
        cfg.setAmount(499900L);
        cfg.setDurationDays(28);
        cfg.setCurrency("INR");
        cfg.validate();

        for (SubscriptionPlan disallowed : List.of(
                SubscriptionPlan.TRIAL,
                SubscriptionPlan.BASIC,
                SubscriptionPlan.GROWTH,
                SubscriptionPlan.SCALE,
                SubscriptionPlan.ENTERPRISE)) {
            assertThatThrownBy(() -> cfg.getAmountFor(disallowed))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("STANDARD");
        }
        assertThat(SubscriptionPlan.valueOf("BASIC")).isNotNull();
        assertThat(SubscriptionPlan.valueOf("GROWTH")).isNotNull();
        assertThat(SubscriptionPlan.valueOf("SCALE")).isNotNull();
        assertThat(SubscriptionPlan.valueOf("ENTERPRISE")).isNotNull();
    }

    private static void assertStartupFails(Map<String, Object> props, String expectedMessagePart) {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PricingOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .properties(props)
                .run())
                .isInstanceOf(BeanCreationException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining(expectedMessagePart);
    }
}
