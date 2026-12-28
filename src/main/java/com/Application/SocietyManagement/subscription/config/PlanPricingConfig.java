package com.Application.SocietyManagement.subscription.config;

import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Single-plan subscription pricing and billing duration configuration.
 * Marked {@code @Lazy(false)} so missing or invalid pricing/duration fails startup
 * even when {@code spring.main.lazy-initialization=true}.
 */
@Component
@Lazy(false)
@ConfigurationProperties(prefix = "razorpay.plan")
public class PlanPricingConfig {

    public static final SubscriptionPlan SINGLE_PLAN = SubscriptionPlan.STANDARD;

    private Long amount;
    private Integer durationDays;

    @Value("${razorpay.currency:}")
    private String currency;

    @PostConstruct
    public void validate() {
        requireValidAmount();
        requireValidDurationDays();
        requireValidCurrency();
    }

    public SubscriptionPlan getPurchasablePlan() {
        return SINGLE_PLAN;
    }

    public long getAmount() {
        return requireValidAmount();
    }

    public void setAmount(Long amount) {
        this.amount = amount;
    }

    public int getDurationDays() {
        return requireValidDurationDays();
    }

    public void setDurationDays(Integer durationDays) {
        this.durationDays = durationDays;
    }

    public String getCurrency() {
        return requireValidCurrency();
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public long getAmountFor(SubscriptionPlan plan) {
        if (plan != null && plan != SINGLE_PLAN) {
            throw new IllegalArgumentException(
                    "Only the single " + SINGLE_PLAN + " plan is available for purchase.");
        }
        return requireValidAmount();
    }

    private long requireValidAmount() {
        if (amount == null || amount <= 0) {
            throw new IllegalStateException(
                    "razorpay.plan.amount must be configured and greater than 0 paise.");
        }
        return amount;
    }

    private int requireValidDurationDays() {
        if (durationDays == null || durationDays <= 0) {
            throw new IllegalStateException(
                    "razorpay.plan.duration-days must be configured and greater than 0.");
        }
        return durationDays;
    }

    private String requireValidCurrency() {
        if (currency == null || currency.isBlank()) {
            throw new IllegalStateException(
                    "razorpay.currency must be configured and non-blank.");
        }
        return currency.trim().toUpperCase(Locale.ROOT);
    }
}