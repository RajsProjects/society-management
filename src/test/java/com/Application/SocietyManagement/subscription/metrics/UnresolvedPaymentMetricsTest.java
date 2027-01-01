package com.Application.SocietyManagement.subscription.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UnresolvedPaymentMetrics (Unit)")
class UnresolvedPaymentMetricsTest {

    @Test
    @DisplayName("bindTo pre-registers all alert counters at 0.0 and reuses the exact counter instance on first increment")
    void bindTo_preRegistersAtZeroWithoutDuplicates() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        UnresolvedPaymentMetrics binder = new UnresolvedPaymentMetrics();
        binder.bindTo(registry);

        int initialMeterCount = registry.getMeters().size();

        assertThat(registry.counter(UnresolvedPaymentMetrics.PERSISTED).count()).isZero();
        assertThat(registry.counter(UnresolvedPaymentMetrics.DUPLICATE).count()).isZero();
        assertThat(registry.counter(UnresolvedPaymentMetrics.CONFLICT).count()).isZero();
        assertThat(registry.counter(UnresolvedPaymentMetrics.PERSIST_FAILED).count()).isZero();
        assertThat(registry.counter(UnresolvedPaymentMetrics.REQUEUED, "operator_action", "requeue").count()).isZero();

        for (String reason : UnresolvedPaymentMetrics.MANUAL_REVIEW_REASONS) {
            assertThat(registry.counter(UnresolvedPaymentMetrics.MANUAL_REVIEW, "reason", reason).count()).isZero();
        }
        for (String reason : UnresolvedPaymentMetrics.RETRY_EXHAUSTED_REASONS) {
            assertThat(registry.counter(UnresolvedPaymentMetrics.RETRY_EXHAUSTED, "reason", reason).count()).isZero();
        }
        for (String transition : UnresolvedPaymentMetrics.LEASE_LOST_TRANSITIONS) {
            assertThat(registry.counter(UnresolvedPaymentMetrics.LEASE_LOST, "transition", transition).count()).isZero();
        }

        // First event increments 0.0 -> 1.0 on the pre-registered meter with zero duplicates
        Counter persistFailed = registry.counter(UnresolvedPaymentMetrics.PERSIST_FAILED);
        persistFailed.increment();
        assertThat(persistFailed.count()).isEqualTo(1.0);

        Counter authExhausted = registry.counter(UnresolvedPaymentMetrics.RETRY_EXHAUSTED, "reason", "RAZORPAY_AUTH_FAILURE");
        authExhausted.increment();
        assertThat(authExhausted.count()).isEqualTo(1.0);

        Counter refundManual = registry.counter(UnresolvedPaymentMetrics.MANUAL_REVIEW, "reason", "RAZORPAY_PAYMENT_REFUNDED");
        refundManual.increment();
        assertThat(refundManual.count()).isEqualTo(1.0);

        List<Meter> metersAfter = registry.getMeters();
        assertThat(metersAfter).hasSize(initialMeterCount);
    }
}
