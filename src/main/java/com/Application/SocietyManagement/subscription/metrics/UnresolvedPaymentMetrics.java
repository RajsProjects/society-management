package com.Application.SocietyManagement.subscription.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Pre-registers all unresolved-payment Micrometer counters at zero on startup so
 * Prometheus increase() alert rules detect the very first single failure event
 * (avoiding the lazy-counter 1-sample blind spot).
 */
@Component
@Lazy(false)
public class UnresolvedPaymentMetrics implements MeterBinder {

    public static final String PERSISTED = "payment.unresolved.persisted";
    public static final String DUPLICATE = "payment.unresolved.duplicate";
    public static final String CONFLICT = "payment.unresolved.conflict";
    public static final String PERSIST_FAILED = "payment.unresolved.persist_failed";
    public static final String MANUAL_REVIEW = "payment.unresolved.manual_review";
    public static final String RETRY_EXHAUSTED = "payment.unresolved.retry_exhausted";
    public static final String LEASE_LOST = "payment.unresolved.lease_lost";
    public static final String REQUEUED = "payment.unresolved.requeued";

    public static final List<String> MANUAL_REVIEW_REASONS = List.of(
            "MISSING_ORDER_OR_PAYMENT_ID",
            "CONFLICTING_WEBHOOK_DUPLICATE",
            "MISSING_SUBSCRIPTION_SOCIETY_ID",
            "ORDER_ID_MISMATCH",
            "DIFFERENT_PAYMENT_ALREADY_ACTIVATED",
            "SUBSCRIPTION_INVALID_STATE",
            "RAZORPAY_PAYMENT_ID_INVALID",
            "RAZORPAY_INSECURE_SCHEME",
            "RAZORPAY_PAYMENT_NOT_FOUND",
            "RAZORPAY_RESPONSE_INVALID",
            "RAZORPAY_RESPONSE_TOO_LARGE",
            "RAZORPAY_PAYMENT_EMPTY",
            "RAZORPAY_PAYMENT_ID_MISMATCH",
            "RAZORPAY_ORDER_ID_MISMATCH",
            "RAZORPAY_PAYMENT_NOT_CAPTURED",
            "RAZORPAY_PAYMENT_REFUNDED",
            "RAZORPAY_REFUND_AMOUNT_INVALID",
            "RAZORPAY_CURRENCY_MISMATCH",
            "RAZORPAY_AMOUNT_MISSING",
            "RAZORPAY_AMOUNT_INVALID",
            "RAZORPAY_AMOUNT_MISMATCH"
    );

    public static final List<String> RETRY_EXHAUSTED_REASONS = List.of(
            "NO_MATCHING_SUBSCRIPTION",
            "SUBSCRIPTION_LOOKUP_FAILED",
            "RAZORPAY_FETCH_FAILED",
            "RAZORPAY_AUTH_FAILURE",
            "RAZORPAY_RATE_LIMITED",
            "RAZORPAY_SERVER_ERROR",
            "RAZORPAY_TIMEOUT",
            "RAZORPAY_CONNECTION_ERROR",
            "ACTIVATION_TRANSIENT_ERROR",
            "SUBSCRIPTION_NOT_FOUND_ON_ACTIVATION",
            "SUBSCRIPTION_READ_FAILED",
            "INTERNAL_ERROR"
    );

    public static final List<String> LEASE_LOST_TRANSITIONS = List.of(
            "RESOLVED",
            "RETRY_SCHEDULED",
            "RETRY_EXHAUSTED",
            "MANUAL_REVIEW"
    );

    @Override
    public void bindTo(MeterRegistry registry) {
        Counter.builder(PERSISTED).register(registry);
        Counter.builder(DUPLICATE).register(registry);
        Counter.builder(CONFLICT).register(registry);
        Counter.builder(PERSIST_FAILED).register(registry);
        Counter.builder(REQUEUED).tag("operator_action", "requeue").register(registry);

        for (String reason : MANUAL_REVIEW_REASONS) {
            Counter.builder(MANUAL_REVIEW).tag("reason", reason).register(registry);
        }
        for (String reason : RETRY_EXHAUSTED_REASONS) {
            Counter.builder(RETRY_EXHAUSTED).tag("reason", reason).register(registry);
        }
        for (String transition : LEASE_LOST_TRANSITIONS) {
            Counter.builder(LEASE_LOST).tag("transition", transition).register(registry);
        }
    }
}
