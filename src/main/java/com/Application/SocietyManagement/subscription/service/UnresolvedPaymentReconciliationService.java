package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.mongodb.client.result.UpdateResult;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reconciles unresolved Razorpay payment.captured records stored in MongoDB.
 *
 * Correctness guarantees:
 * - Two-phase deterministic atomic claiming (stale RECONCILING by lockedUntil ASC,
 *   then due UNRESOLVED by nextAttemptAt ASC) prevents starvation.
 * - Every claim carries a unique UUID leaseToken + lockedUntil instant; every
 *   worker-owned update verifies both and inspects UpdateResult.getModifiedCount(),
 *   returning LEASE_LOST without emitting false terminal metrics if ownership changed.
 * - Per-record exceptions are isolated so one bad record cannot stop the batch.
 * - Separates operational failures (RETRY_EXHAUSTED, eligible for PLATFORM_ADMIN requeue)
 *   from payment validation / mismatch / refund / conflict failures (MANUAL_REVIEW).
 * - Never trusts webhook payload notes or client tenant headers for ownership; verifies
 *   against a persisted Subscription and server-side Razorpay payments.fetch().
 * - Default leaseSeconds (180s) provides 6x headroom over HttpRazorpayPaymentFetcher's
 *   hard 30s total request timeout (plus 5s connectTimeout).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UnresolvedPaymentReconciliationService {

    public enum ReconciliationOutcome {
        RESOLVED,
        RETRY_SCHEDULED,
        RETRY_EXHAUSTED,
        MANUAL_REVIEW,
        LEASE_LOST
    }

    private enum PaymentMatchResult {
        MATCH,
        MISMATCH,
        UNKNOWN
    }

    private final MongoTemplate mongoTemplate;
    private final SubscriptionRepository subscriptionRepository;
    private final SubscriptionService subscriptionService;
    private final RazorpayPaymentFetcher razorpayPaymentFetcher;

    private MeterRegistry meterRegistry;
    private Clock clock = Clock.systemUTC();

    @Value("${subscription.reconciliation.max-attempts:10}")
    private int maxAttempts = 10;

    @Value("${subscription.reconciliation.lease-seconds:180}")
    private long leaseSeconds = 180;

    @Value("${subscription.reconciliation.batch-size:20}")
    private int batchSize = 20;

    @Value("${subscription.reconciliation.base-backoff-seconds:60}")
    private long baseBackoffSeconds = 60;

    @Value("${subscription.reconciliation.max-backoff-seconds:3600}")
    private long maxBackoffSeconds = 3600;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    void configure(int maxAttempts, long leaseSeconds, int batchSize, long baseBackoffSeconds, long maxBackoffSeconds) {
        this.maxAttempts = maxAttempts;
        this.leaseSeconds = leaseSeconds;
        this.batchSize = batchSize;
        this.baseBackoffSeconds = baseBackoffSeconds;
        this.maxBackoffSeconds = maxBackoffSeconds;
    }

    /**
     * Claims and processes up to {@code batchSize} eligible unresolved records.
     * Safe across concurrent threads and multiple application instances.
     */
    public int reconcilePendingBatch() {
        return TenantContext.supplyAsSystem(() -> {
            int processed = 0;
            int limit = Math.max(1, batchSize);
            for (int i = 0; i < limit; i++) {
                UnresolvedPayment claimed = claimNextEligible();
                if (claimed == null) {
                    break;
                }
                try {
                    processClaimedRecord(claimed);
                } catch (Exception ex) {
                    log.error("Unexpected error processing unresolved payment order_id={} payment_id={}: {}",
                            claimed.getRazorpayOrderId(), claimed.getRazorpayPaymentId(),
                            ex.getClass().getSimpleName());
                    try {
                        scheduleRetryOrExhaust(
                                claimed,
                                "INTERNAL_ERROR",
                                claimed.getResolvedSubscriptionId(),
                                claimed.getResolvedSocietyId(),
                                Instant.now(clock));
                    } catch (Exception nested) {
                        log.error("Failed to release lease after unexpected error for order_id={} payment_id={}: {}",
                                claimed.getRazorpayOrderId(), claimed.getRazorpayPaymentId(),
                                nested.getClass().getSimpleName());
                    }
                }
                processed++;
            }
            return processed;
        });
    }

    /**
     * Deterministic two-phase atomic claim:
     * 1) Stale RECONCILING leases oldest lockedUntil first (crash recovery).
     * 2) Due UNRESOLVED records oldest nextAttemptAt first (no starvation).
     */
    UnresolvedPayment claimNextEligible() {
        Instant now = Instant.now(clock);
        Instant leaseUntil = now.plusSeconds(Math.max(1, leaseSeconds));
        String leaseToken = UUID.randomUUID().toString();

        Query staleQuery = Query.query(
                Criteria.where("status").is(UnresolvedPaymentStatus.RECONCILING)
                        .and("lockedUntil").lte(now))
                .with(Sort.by(Sort.Direction.ASC, "lockedUntil"));
        UnresolvedPayment stale = mongoTemplate.findAndModify(
                staleQuery, buildClaimUpdate(now, leaseUntil, leaseToken),
                FindAndModifyOptions.options().returnNew(true), UnresolvedPayment.class);
        if (stale != null) {
            return stale;
        }

        Query dueQuery = Query.query(
                Criteria.where("status").is(UnresolvedPaymentStatus.UNRESOLVED)
                        .and("nextAttemptAt").lte(now))
                .with(Sort.by(Sort.Direction.ASC, "nextAttemptAt"));
        return mongoTemplate.findAndModify(
                dueQuery, buildClaimUpdate(now, leaseUntil, leaseToken),
                FindAndModifyOptions.options().returnNew(true), UnresolvedPayment.class);
    }

    private Update buildClaimUpdate(Instant now, Instant leaseUntil, String leaseToken) {
        return new Update()
                .set("status", UnresolvedPaymentStatus.RECONCILING)
                .set("lockedUntil", leaseUntil)
                .set("leaseToken", leaseToken)
                .set("lastAttemptAt", now)
                .inc("attemptCount", 1)
                .set("updatedAt", now);
    }

    ReconciliationOutcome processClaimedRecord(UnresolvedPayment record) {
        Instant now = Instant.now(clock);
        String orderId = record.getRazorpayOrderId();
        String paymentId = record.getRazorpayPaymentId();

        if (isBlank(orderId) || isBlank(paymentId)) {
            return markManualReview(record, "MISSING_ORDER_OR_PAYMENT_ID", null, null, now);
        }
        if (record.isConflictDetected()) {
            return markManualReview(record, "CONFLICTING_WEBHOOK_DUPLICATE",
                    record.getResolvedSubscriptionId(), record.getResolvedSocietyId(), now);
        }

        Subscription subscription;
        try {
            subscription = TenantContext.supplyAsSystem(
                    () -> subscriptionRepository.findByRazorpayOrderId(orderId).orElse(null));
        } catch (Exception ex) {
            log.warn("Unresolved payment lookup failed for order_id={} payment_id={}: {}",
                    orderId, paymentId, ex.getClass().getSimpleName());
            return scheduleRetryOrExhaust(record, "SUBSCRIPTION_LOOKUP_FAILED", null, null, now);
        }

        if (subscription == null) {
            // Never guess tenant/society from webhook data or Razorpay order notes alone.
            return scheduleRetryOrExhaust(record, "NO_MATCHING_SUBSCRIPTION", null, null, now);
        }

        String societyId = subscription.getSocietyId();
        String subscriptionId = subscription.getId();
        if (isBlank(societyId)) {
            return markManualReview(record, "MISSING_SUBSCRIPTION_SOCIETY_ID", subscriptionId, null, now);
        }
        if (!orderId.equals(subscription.getRazorpayOrderId())) {
            return markManualReview(record, "ORDER_ID_MISMATCH", subscriptionId, societyId, now);
        }

        if (subscription.getPaymentStatus() == PaymentStatus.SUCCESS) {
            if (paymentId.equals(subscription.getRazorpayPaymentId())) {
                return markResolved(record, "ALREADY_ACTIVATED", subscriptionId, societyId, now);
            }
            return markManualReview(record, "DIFFERENT_PAYMENT_ALREADY_ACTIVATED", subscriptionId, societyId, now);
        }

        RazorpayPaymentFetchResult fetchResult = razorpayPaymentFetcher.fetchPayment(paymentId);
        if (fetchResult == null) {
            return scheduleRetryOrExhaust(record, "RAZORPAY_FETCH_FAILED", subscriptionId, societyId, now);
        }
        if (fetchResult.kind() == RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE) {
            String reason = isBlank(fetchResult.reason()) ? "RAZORPAY_FETCH_FAILED" : fetchResult.reason();
            return scheduleRetryOrExhaust(record, reason, subscriptionId, societyId, now);
        }
        if (fetchResult.kind() == RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE) {
            String reason = isBlank(fetchResult.reason()) ? "RAZORPAY_RESPONSE_INVALID" : fetchResult.reason();
            return markManualReview(record, reason, subscriptionId, societyId, now);
        }

        String validationError = validateFetchedPaymentJson(fetchResult.paymentJson(), record, subscription);
        if (validationError != null) {
            return markManualReview(record, validationError, subscriptionId, societyId, now);
        }

        SubscriptionService.ActivationStatus activationStatus;
        try {
            activationStatus = TenantContext.callAsTenant(
                    societyId,
                    () -> subscriptionService.activateSubscription(subscription, paymentId, "reconciled-via-scheduler"));
        } catch (Exception ex) {
            log.warn("Activation error during unresolved payment reconciliation for order_id={} payment_id={}: {}",
                    orderId, paymentId, ex.getClass().getSimpleName());
            return scheduleRetryOrExhaust(record, "ACTIVATION_TRANSIENT_ERROR", subscriptionId, societyId, now);
        }

        if (activationStatus == SubscriptionService.ActivationStatus.ACTIVATED) {
            return markResolved(record, "ACTIVATED", subscriptionId, societyId, now);
        }
        if (activationStatus == SubscriptionService.ActivationStatus.ALREADY_ACTIVATED) {
            PaymentMatchResult match = checkActivatedPaymentMatch(subscriptionId, societyId, paymentId);
            if (match == PaymentMatchResult.MATCH) {
                return markResolved(record, "ALREADY_ACTIVATED", subscriptionId, societyId, now);
            }
            if (match == PaymentMatchResult.UNKNOWN) {
                return scheduleRetryOrExhaust(record, "SUBSCRIPTION_READ_FAILED", subscriptionId, societyId, now);
            }
            return markManualReview(record, "DIFFERENT_PAYMENT_ALREADY_ACTIVATED", subscriptionId, societyId, now);
        }
        if (activationStatus == SubscriptionService.ActivationStatus.NOT_FOUND) {
            return scheduleRetryOrExhaust(record, "SUBSCRIPTION_NOT_FOUND_ON_ACTIVATION", subscriptionId, societyId, now);
        }

        return markManualReview(record, "SUBSCRIPTION_INVALID_STATE", subscriptionId, societyId, now);
    }

    private PaymentMatchResult checkActivatedPaymentMatch(String subscriptionId, String societyId, String paymentId) {
        if (isBlank(subscriptionId)) {
            return PaymentMatchResult.UNKNOWN;
        }
        try {
            Optional<Subscription> latest = TenantContext.callAsTenant(
                    societyId,
                    () -> subscriptionRepository.findById(subscriptionId));
            if (latest.isEmpty()) {
                return PaymentMatchResult.UNKNOWN;
            }
            return paymentId.equals(latest.get().getRazorpayPaymentId())
                    ? PaymentMatchResult.MATCH
                    : PaymentMatchResult.MISMATCH;
        } catch (Exception ex) {
            log.warn("Transient read failure verifying subscription {} after ALREADY_ACTIVATED: {}",
                    subscriptionId, ex.getClass().getSimpleName());
            return PaymentMatchResult.UNKNOWN;
        }
    }

    String validateFetchedPaymentJson(JSONObject json, UnresolvedPayment record, Subscription subscription) {
        if (json == null) {
            return "RAZORPAY_PAYMENT_EMPTY";
        }

        String fetchedId = json.optString("id", "").trim();
        String fetchedOrderId = json.optString("order_id", "").trim();
        String fetchedCurrency = json.optString("currency", "").trim();
        String fetchedStatus = json.optString("status", "").trim();

        if (!record.getRazorpayPaymentId().equals(fetchedId)) {
            return "RAZORPAY_PAYMENT_ID_MISMATCH";
        }
        if (!subscription.getRazorpayOrderId().equals(fetchedOrderId)
                || !record.getRazorpayOrderId().equals(fetchedOrderId)) {
            return "RAZORPAY_ORDER_ID_MISMATCH";
        }
        if (!"captured".equalsIgnoreCase(fetchedStatus)) {
            return "RAZORPAY_PAYMENT_NOT_CAPTURED";
        }

        String refundError = validateRefundState(json);
        if (refundError != null) {
            return refundError;
        }

        String expectedCurrency = subscription.getCurrency() != null ? subscription.getCurrency().trim() : "";
        if (expectedCurrency.isEmpty()
                || !expectedCurrency.equalsIgnoreCase(fetchedCurrency)
                || !expectedCurrency.equalsIgnoreCase(record.getCurrency() != null ? record.getCurrency().trim() : "")) {
            return "RAZORPAY_CURRENCY_MISMATCH";
        }

        Long fetchedAmountPaise = parseExactIntegerAmount(json, "amount");
        if (fetchedAmountPaise == null) {
            return json.has("amount") ? "RAZORPAY_AMOUNT_INVALID" : "RAZORPAY_AMOUNT_MISSING";
        }
        if (fetchedAmountPaise <= 0
                || subscription.getAmount() <= 0
                || fetchedAmountPaise != subscription.getAmount()
                || fetchedAmountPaise != record.getAmountPaise()) {
            return "RAZORPAY_AMOUNT_MISMATCH";
        }

        return null;
    }

    private String validateRefundState(JSONObject json) {
        if (json.has("refund_status") && !json.isNull("refund_status")) {
            Object rawRefundStatus = json.opt("refund_status");
            if (!(rawRefundStatus instanceof String refundStatus)) {
                return "RAZORPAY_PAYMENT_REFUNDED";
            }
            if (!refundStatus.trim().isEmpty()) {
                return "RAZORPAY_PAYMENT_REFUNDED";
            }
        }
        if (json.has("amount_refunded") && !json.isNull("amount_refunded")) {
            Long amountRefunded = parseExactIntegerAmount(json, "amount_refunded");
            if (amountRefunded == null || amountRefunded < 0) {
                return "RAZORPAY_REFUND_AMOUNT_INVALID";
            }
            if (amountRefunded > 0) {
                return "RAZORPAY_PAYMENT_REFUNDED";
            }
        }
        return null;
    }

    private static Long parseExactIntegerAmount(JSONObject json, String field) {
        if (!json.has(field)) {
            return null;
        }
        Object raw = json.opt(field);
        if (!(raw instanceof Number num)) {
            return null;
        }
        double asDouble = num.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.floor(asDouble)) {
            return null;
        }
        try {
            return new BigDecimal(raw.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    private ReconciliationOutcome scheduleRetryOrExhaust(
            UnresolvedPayment record, String reason, String subscriptionId, String societyId, Instant now) {
        if (record.getAttemptCount() >= Math.max(1, maxAttempts)) {
            Update exhaustUpdate = new Update()
                    .set("status", UnresolvedPaymentStatus.RETRY_EXHAUSTED)
                    .set("resolutionNote", reason)
                    .unset("lockedUntil")
                    .unset("leaseToken")
                    .unset("nextAttemptAt")
                    .set("updatedAt", now);
            attachKnownRefs(exhaustUpdate, subscriptionId, societyId);
            if (!updateIfLeaseHeld(record, exhaustUpdate)) {
                return handleLeaseLost(record, "RETRY_EXHAUSTED", reason);
            }
            incrementMetric("payment.unresolved.retry_exhausted", "reason", reason);
            log.error("Unresolved payment retry exhausted (operator requeue eligible) for order_id={} payment_id={} subscription={} society={} attempts={} reason={}",
                    record.getRazorpayOrderId(), record.getRazorpayPaymentId(),
                    subscriptionId, societyId, record.getAttemptCount(), reason);
            return ReconciliationOutcome.RETRY_EXHAUSTED;
        }

        long backoffSeconds = computeBackoffSeconds(record.getAttemptCount());
        Instant nextAttemptAt = now.plusSeconds(backoffSeconds);

        Update retryUpdate = new Update()
                .set("status", UnresolvedPaymentStatus.UNRESOLVED)
                .set("nextAttemptAt", nextAttemptAt)
                .set("resolutionNote", reason)
                .unset("lockedUntil")
                .unset("leaseToken")
                .set("updatedAt", now);
        attachKnownRefs(retryUpdate, subscriptionId, societyId);

        if (!updateIfLeaseHeld(record, retryUpdate)) {
            return handleLeaseLost(record, "RETRY_SCHEDULED", reason);
        }
        incrementMetric("payment.unresolved.retry_scheduled", "reason", reason);
        log.info("Unresolved payment retry scheduled for order_id={} payment_id={} attempt={} nextAttemptAt={} reason={}",
                record.getRazorpayOrderId(), record.getRazorpayPaymentId(),
                record.getAttemptCount(), nextAttemptAt, reason);
        return ReconciliationOutcome.RETRY_SCHEDULED;
    }

    private ReconciliationOutcome markResolved(
            UnresolvedPayment record, String reason, String subscriptionId, String societyId, Instant now) {
        Update update = new Update()
                .set("status", UnresolvedPaymentStatus.RESOLVED)
                .set("resolvedSubscriptionId", subscriptionId)
                .set("resolvedSocietyId", societyId)
                .set("resolvedAt", now)
                .set("resolutionNote", reason)
                .unset("lockedUntil")
                .unset("leaseToken")
                .unset("nextAttemptAt")
                .set("updatedAt", now);

        if (!updateIfLeaseHeld(record, update)) {
            return handleLeaseLost(record, "RESOLVED", reason);
        }
        incrementMetric("payment.unresolved.resolved", "reason", reason);
        log.info("Unresolved payment reconciled for order_id={} payment_id={} society={} subscription={} reason={}",
                record.getRazorpayOrderId(), record.getRazorpayPaymentId(), societyId, subscriptionId, reason);
        return ReconciliationOutcome.RESOLVED;
    }

    private ReconciliationOutcome markManualReview(
            UnresolvedPayment record, String reason, String subscriptionId, String societyId, Instant now) {
        Update update = new Update()
                .set("status", UnresolvedPaymentStatus.MANUAL_REVIEW)
                .set("resolutionNote", reason)
                .unset("lockedUntil")
                .unset("leaseToken")
                .unset("nextAttemptAt")
                .set("updatedAt", now);
        attachKnownRefs(update, subscriptionId, societyId);

        if (!updateIfLeaseHeld(record, update)) {
            return handleLeaseLost(record, "MANUAL_REVIEW", reason);
        }
        incrementMetric("payment.unresolved.manual_review", "reason", reason);
        log.error("Unresolved payment moved to MANUAL_REVIEW for order_id={} payment_id={} subscription={} society={} attempts={} reason={}",
                record.getRazorpayOrderId(), record.getRazorpayPaymentId(),
                subscriptionId, societyId, record.getAttemptCount(), reason);
        return ReconciliationOutcome.MANUAL_REVIEW;
    }

    private ReconciliationOutcome handleLeaseLost(UnresolvedPayment record, String attemptedTransition, String reason) {
        incrementMetric("payment.unresolved.lease_lost", "transition", attemptedTransition);
        log.warn("Lease lost before writing {} (reason={}) for order_id={} payment_id={}; skipping state update",
                attemptedTransition, reason, record.getRazorpayOrderId(), record.getRazorpayPaymentId());
        return ReconciliationOutcome.LEASE_LOST;
    }

    private boolean updateIfLeaseHeld(UnresolvedPayment record, Update update) {
        Query owned = Query.query(
                Criteria.where("_id").is(record.getId())
                        .and("status").is(UnresolvedPaymentStatus.RECONCILING)
                        .and("leaseToken").is(record.getLeaseToken())
                        .and("lockedUntil").is(record.getLockedUntil())
        );
        UpdateResult result = mongoTemplate.updateFirst(owned, update, UnresolvedPayment.class);
        return result != null && result.getModifiedCount() == 1;
    }

    private void attachKnownRefs(Update update, String subscriptionId, String societyId) {
        if (!isBlank(subscriptionId)) {
            update.set("resolvedSubscriptionId", subscriptionId);
        }
        if (!isBlank(societyId)) {
            update.set("resolvedSocietyId", societyId);
        }
    }

    long computeBackoffSeconds(int attemptCount) {
        long base = Math.max(1L, baseBackoffSeconds);
        long cap = Math.max(base, maxBackoffSeconds);
        if (base >= cap) {
            return cap;
        }
        int shift = Math.min(Math.max(0, attemptCount - 1), 62);
        long multiplier = 1L << shift;
        try {
            return Math.min(Math.multiplyExact(base, multiplier), cap);
        } catch (ArithmeticException overflow) {
            return cap;
        }
    }

    /**
     * Lists unresolved payments for authorized PLATFORM_ADMIN inspection.
     * Caller must hold ROLE_PLATFORM_ADMIN.
     */
    public List<UnresolvedPayment> listForAdmin(UnresolvedPaymentStatus status, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        Query query = status != null
                ? Query.query(Criteria.where("status").is(status))
                : new Query();
        query.with(Sort.by(Sort.Direction.ASC, "createdAt")).limit(boundedLimit);
        return mongoTemplate.find(query, UnresolvedPayment.class);
    }

    /**
     * Controlled operator recovery: transitions ONLY RETRY_EXHAUSTED (non-conflict)
     * records back to UNRESOLVED atomically. Rejects MANUAL_REVIEW, RESOLVED,
     * RECONCILING, and UNRESOLVED with HTTP 409 Conflict.
     */
    public UnresolvedPayment requeueRetryExhausted(String id, String operator, String reason) {
        Instant now = Instant.now(clock);
        String sanitizedOperator = sanitizeAuditText(operator, 128, "unknown-admin");
        String sanitizedReason = sanitizeAuditText(reason, 200, "Manual operator requeue");

        Query eligible = Query.query(
                Criteria.where("_id").is(id)
                        .and("status").is(UnresolvedPaymentStatus.RETRY_EXHAUSTED)
                        .and("conflictDetected").ne(true));
        Update requeue = new Update()
                .set("status", UnresolvedPaymentStatus.UNRESOLVED)
                .set("attemptCount", 0)
                .set("nextAttemptAt", now)
                .set("requeuedBy", sanitizedOperator)
                .set("requeuedAt", now)
                .set("requeueReason", sanitizedReason)
                .set("resolutionNote", "REQUEUED_BY_OPERATOR")
                .unset("lockedUntil")
                .unset("leaseToken")
                .set("updatedAt", now);

        UnresolvedPayment updated = mongoTemplate.findAndModify(
                eligible, requeue, FindAndModifyOptions.options().returnNew(true), UnresolvedPayment.class);
        if (updated != null) {
            incrementMetric("payment.unresolved.requeued", "operator_action", "requeue");
            log.info("AUDIT unresolved_payment_requeued id={} order_id={} payment_id={} operator={} reason={}",
                    updated.getId(), updated.getRazorpayOrderId(), updated.getRazorpayPaymentId(),
                    sanitizedOperator, sanitizedReason);
            return updated;
        }

        UnresolvedPayment existing = mongoTemplate.findById(id, UnresolvedPayment.class);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unresolved payment record not found");
        }
        throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "Only non-conflicting RETRY_EXHAUSTED records can be requeued; current status is "
                        + existing.getStatus());
    }

    private void incrementMetric(String name, String tagKey, String tagValue) {
        if (meterRegistry != null) {
            meterRegistry.counter(name, tagKey, tagValue).increment();
        }
    }

    static String sanitizeAuditText(String value, int maxLength, String fallback) {
        if (isBlank(value)) {
            return fallback;
        }
        // Replace CR, LF, tabs, and ISO control chars with spaces and collapse whitespace
        // to block log-injection/forged log lines while preserving meaningful operator text.
        String cleaned = value.replaceAll("[\\p{Cntrl}\\r\\n\\t]+", " ")
                .replaceAll(" {2,}", " ")
                .trim();
        if (cleaned.isEmpty()) {
            return fallback;
        }
        return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
