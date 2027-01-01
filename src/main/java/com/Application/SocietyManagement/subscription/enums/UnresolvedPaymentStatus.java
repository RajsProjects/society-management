package com.Application.SocietyManagement.subscription.enums;

/**
 * State machine for durable unresolved Razorpay payment.captured records.
 *
 * Valid transitions:
 * - (none) -> UNRESOLVED        (signed unknown-order webhook; unique orderId+paymentId)
 * - (none) -> MANUAL_REVIEW     (known-order webhook anomaly: different payment or invalid state)
 * - UNRESOLVED -> RECONCILING   (atomic sorted claim with leaseToken + lockedUntil)
 * - RECONCILING -> RECONCILING  (stale lease reclaim once lockedUntil <= now; new leaseToken)
 * - RECONCILING -> UNRESOLVED   (retryable operational failure, attemptCount < maxAttempts)
 * - RECONCILING -> RETRY_EXHAUSTED (operational failure reached maxAttempts; operator-requeueable)
 * - RECONCILING -> RESOLVED     (terminal: activated or already activated by same paymentId)
 * - RECONCILING -> MANUAL_REVIEW (terminal for automation: mismatch, refund, or conflict)
 * - RETRY_EXHAUSTED -> UNRESOLVED (atomic PLATFORM_ADMIN requeue only)
 * - UNRESOLVED|RECONCILING|RETRY_EXHAUSTED -> MANUAL_REVIEW (conflicting duplicate webhook)
 */
public enum UnresolvedPaymentStatus {
    UNRESOLVED,
    RECONCILING,
    RETRY_EXHAUSTED,
    RESOLVED,
    MANUAL_REVIEW
}
