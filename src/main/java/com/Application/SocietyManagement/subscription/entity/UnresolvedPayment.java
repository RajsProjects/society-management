package com.Application.SocietyManagement.subscription.entity;

import com.Application.SocietyManagement.core.common.BaseEntity;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * Durable record of a verified Razorpay payment.captured webhook that could not
 * immediately be reconciled to an active Subscription.
 *
 * Security & retention:
 * - Stores only the minimal metadata required for reconciliation and investigation
 *   (no raw webhook payload, secrets, signatures, or customer PII).
 * - Remains restricted in MultiTenantMongoTemplate as a system-only collection so
 *   ordinary tenant users cannot read or mutate it; only unauthenticated system
 *   scopes (signed webhook / reconciliation scheduler) or PLATFORM_ADMIN can access it.
 * - Retention policy: NO automatic TTL deletion is configured because financial
 *   audit records must never silently expire. Retain RESOLVED records hot for 90+ days
 *   before cold archival export (7-year financial audit retention recommended). Retain
 *   RETRY_EXHAUSTED and MANUAL_REVIEW records indefinitely until explicitly resolved.
 */
@Document(collection = "unresolved_payments")
@CompoundIndexes({
        @CompoundIndex(
                def = "{'razorpayOrderId': 1, 'razorpayPaymentId': 1}",
                unique = true,
                name = "unresolved_order_payment_unique_idx"
        ),
        @CompoundIndex(
                def = "{'status': 1, 'nextAttemptAt': 1}",
                name = "unresolved_status_next_attempt_idx"
        ),
        @CompoundIndex(
                def = "{'status': 1, 'lockedUntil': 1}",
                name = "unresolved_status_lock_idx"
        )
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UnresolvedPayment extends BaseEntity {

    private String razorpayOrderId;
    private String razorpayPaymentId;
    private String eventType;
    private long amountPaise;
    private String currency;
    private String paymentStatus;

    @Builder.Default
    private UnresolvedPaymentStatus status = UnresolvedPaymentStatus.UNRESOLVED;

    @Builder.Default
    private int attemptCount = 0;

    private Instant lastAttemptAt;
    private Instant nextAttemptAt;
    private Instant lockedUntil;
    private String leaseToken;

    private String resolvedSubscriptionId;
    private String resolvedSocietyId;
    private Instant resolvedAt;
    private String resolutionNote;

    @Builder.Default
    private boolean conflictDetected = false;
    private String conflictDetails;

    private String requeuedBy;
    private Instant requeuedAt;
    private String requeueReason;
}
