package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.Application.SocietyManagement.subscription.repository.UnresolvedPaymentRepository;
import com.razorpay.Utils;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class WebhookService {

    private final SubscriptionRepository subscriptionRepository;
    private final SubscriptionService subscriptionService;
    private final UnresolvedPaymentRepository unresolvedPaymentRepository;

    private MongoTemplate mongoTemplate;
    private MeterRegistry meterRegistry;

    @Value("${razorpay.webhook-secret}")
    private String webhookSecret;

    @Autowired(required = false)
    public void setMongoTemplate(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public boolean handleWebhook(String payload, String signature) {
        if (payload == null || payload.isBlank() || signature == null || signature.isBlank()) {
            log.warn("Razorpay webhook rejected: missing payload or signature");
            return false;
        }

        boolean isValid;
        try {
            isValid = Utils.verifyWebhookSignature(payload, signature, webhookSecret);
        } catch (Exception e) {
            log.warn("Razorpay webhook signature verification error: {}", e.getClass().getSimpleName());
            return false;
        }

        if (!isValid) {
            log.warn("Razorpay webhook signature verification failed");
            return false;
        }

        JSONObject body;
        String event;
        try {
            body = new JSONObject(payload);
            event = body.getString("event");
            if (event == null || event.isBlank()) {
                log.warn("Razorpay webhook rejected: blank event type");
                return false;
            }
        } catch (JSONException e) {
            log.warn("Razorpay webhook rejected: malformed JSON payload or missing event field");
            return false;
        }

        log.info("Razorpay webhook received: {}", event);

        // System scope is entered only after Razorpay HMAC webhook signature verification succeeds.
        return switch (event) {
            case "payment.captured" -> handlePaymentCaptured(body);
            case "payment.failed" -> handlePaymentFailed(body);
            default -> {
                log.info("Unhandled Razorpay event type: {}", event);
                yield true;
            }
        };
    }

    private JSONObject extractPaymentEntity(JSONObject body, String eventName) {
        try {
            JSONObject payloadObj = body.getJSONObject("payload");
            JSONObject paymentObj = payloadObj.getJSONObject("payment");
            return paymentObj.getJSONObject("entity");
        } catch (JSONException e) {
            log.warn("Razorpay {} webhook rejected: missing payload.payment.entity", eventName);
            return null;
        }
    }

    private boolean handlePaymentCaptured(JSONObject body) {
        JSONObject payment = extractPaymentEntity(body, "payment.captured");
        if (payment == null) {
            return false;
        }

        String orderId = payment.optString("order_id", "").trim();
        String paymentId = payment.optString("id", "").trim();
        String currency = payment.optString("currency", "").trim();
        String status = payment.optString("status", "").trim();
        if (orderId.isEmpty() || paymentId.isEmpty() || currency.isEmpty() || status.isEmpty() || !payment.has("amount")) {
            log.warn("payment.captured webhook rejected: missing required payment fields");
            return false;
        }

        long amountPaise;
        Object rawAmount = payment.get("amount");
        if (!(rawAmount instanceof Number numAmount)) {
            log.warn("payment.captured webhook rejected: invalid amount format");
            return false;
        }
        double asDouble = numAmount.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.floor(asDouble)) {
            log.warn("payment.captured webhook rejected: invalid amount format");
            return false;
        }
        try {
            amountPaise = new BigDecimal(rawAmount.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            log.warn("payment.captured webhook rejected: out-of-range or fractional amount");
            return false;
        }
        if (amountPaise <= 0) {
            log.warn("payment.captured webhook rejected: non-positive amount");
            return false;
        }

        if (!"captured".equalsIgnoreCase(status)) {
            log.warn("payment.captured webhook rejected: unexpected payment status");
            return false;
        }

        Subscription subscription = com.Application.SocietyManagement.core.tenant.TenantContext.supplyAsSystem(
                () -> subscriptionRepository.findByRazorpayOrderId(orderId).orElse(null));
        if (subscription == null) {
            persistUnresolvedPayment(orderId, paymentId, "payment.captured", amountPaise, currency, status);
            return true;
        }

        String societyId = subscription.getSocietyId();
        if (societyId == null || societyId.isBlank()) {
            log.error("payment.captured webhook rejected: persisted subscription missing societyId for order_id={}", orderId);
            return false;
        }

        if (!orderId.equals(subscription.getRazorpayOrderId())) {
            log.warn("payment.captured webhook rejected: order_id mismatch for order_id={}", orderId);
            return false;
        }
        if (subscription.getAmount() <= 0 || amountPaise != subscription.getAmount()) {
            log.warn("payment.captured webhook rejected: amount mismatch for order_id={}", orderId);
            return false;
        }
        String expectedCurrency = subscription.getCurrency() != null ? subscription.getCurrency().trim() : "";
        if (expectedCurrency.isEmpty() || !expectedCurrency.equalsIgnoreCase(currency)) {
            log.warn("payment.captured webhook rejected: currency mismatch for order_id={}", orderId);
            return false;
        }

        // Switch to the authoritative societyId from the verified subscription record.
        // Idempotent: activateSubscription transitions atomically only from PENDING/FAILED.
        SubscriptionService.ActivationStatus activationStatus =
                com.Application.SocietyManagement.core.tenant.TenantContext.supplyAsSystem(() -> {
                    try {
                        return com.Application.SocietyManagement.core.tenant.TenantContext.callAsTenant(
                                societyId,
                                () -> subscriptionService.activateSubscription(
                                        subscription, paymentId, "verified-via-webhook"));
                    } catch (RuntimeException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        throw new IllegalStateException("Unexpected checked error during webhook activation", ex);
                    }
                });

        if (activationStatus == null || activationStatus == SubscriptionService.ActivationStatus.ACTIVATED) {
            return true;
        }
        if (activationStatus == SubscriptionService.ActivationStatus.ALREADY_ACTIVATED) {
            handleAlreadyActivatedWebhook(subscription, orderId, paymentId, amountPaise, currency, status, societyId);
            return true;
        }
        if (activationStatus == SubscriptionService.ActivationStatus.INVALID_STATE) {
            persistManualReviewPayment(orderId, paymentId, "payment.captured", amountPaise, currency, status,
                    subscription.getId(), societyId, "SUBSCRIPTION_INVALID_STATE");
            return true;
        }
        // NOT_FOUND race: subscription disappeared between lookup and activation — persist durably for reconciliation.
        persistUnresolvedPayment(orderId, paymentId, "payment.captured", amountPaise, currency, status);
        return true;
    }

    private void handleAlreadyActivatedWebhook(
            Subscription subscription, String orderId, String paymentId,
            long amountPaise, String currency, String status, String societyId) {
        if (subscription.getId() == null || subscription.getId().isBlank()) {
            log.warn("payment.captured ALREADY_ACTIVATED without subscription id for order_id={}", orderId);
            return;
        }
        Optional<Subscription> latestOpt;
        try {
            latestOpt = com.Application.SocietyManagement.core.tenant.TenantContext.callAsTenant(
                    societyId, () -> subscriptionRepository.findById(subscription.getId()));
        } catch (Exception ex) {
            log.error("Failed to verify activated paymentId for order_id={} payment_id={}: {}",
                    orderId, paymentId, ex.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Unable to verify activated subscription state");
        }
        if (latestOpt.isEmpty()) {
            persistUnresolvedPayment(orderId, paymentId, "payment.captured", amountPaise, currency, status);
            return;
        }
        String storedPaymentId = latestOpt.get().getRazorpayPaymentId();
        if (!paymentId.equals(storedPaymentId)) {
            log.error("Conflicting captured payment detected for already-activated subscription={} order_id={} incoming_payment_id={} stored_payment_id={}",
                    subscription.getId(), orderId, paymentId, storedPaymentId);
            persistManualReviewPayment(orderId, paymentId, "payment.captured", amountPaise, currency, status,
                    subscription.getId(), societyId, "DIFFERENT_PAYMENT_ALREADY_ACTIVATED");
        }
    }

    private void persistUnresolvedPayment(
            String orderId, String paymentId, String eventType, long amountPaise, String currency, String status) {
        persistPaymentAnomaly(orderId, paymentId, eventType, amountPaise, currency, status,
                UnresolvedPaymentStatus.UNRESOLVED, null, null, null);
    }

    private void persistManualReviewPayment(
            String orderId, String paymentId, String eventType, long amountPaise, String currency, String status,
            String subscriptionId, String societyId, String note) {
        persistPaymentAnomaly(orderId, paymentId, eventType, amountPaise, currency, status,
                UnresolvedPaymentStatus.MANUAL_REVIEW, subscriptionId, societyId, note);
    }

    private void persistPaymentAnomaly(
            String orderId, String paymentId, String eventType, long amountPaise, String currency, String status,
            UnresolvedPaymentStatus initialStatus, String subscriptionId, String societyId, String note) {
        Instant now = Instant.now();
        String normalizedCurrency = currency.toUpperCase(Locale.ROOT);
        String normalizedStatus = status.toLowerCase(Locale.ROOT);

        UnresolvedPayment record = UnresolvedPayment.builder()
                .razorpayOrderId(orderId)
                .razorpayPaymentId(paymentId)
                .eventType(eventType)
                .amountPaise(amountPaise)
                .currency(normalizedCurrency)
                .paymentStatus(normalizedStatus)
                .status(initialStatus)
                .attemptCount(0)
                .nextAttemptAt(initialStatus == UnresolvedPaymentStatus.UNRESOLVED ? now : null)
                .resolvedSubscriptionId(subscriptionId)
                .resolvedSocietyId(societyId)
                .resolutionNote(note)
                .build();
        try {
            com.Application.SocietyManagement.core.tenant.TenantContext.runAsSystem(
                    () -> unresolvedPaymentRepository.save(record));
            if (initialStatus == UnresolvedPaymentStatus.MANUAL_REVIEW) {
                incrementMetric("payment.unresolved.manual_review", "reason", note != null ? note : "UNKNOWN");
                log.error("Persisted MANUAL_REVIEW payment anomaly for order_id={} payment_id={} subscription={} reason={}",
                        orderId, paymentId, subscriptionId, note);
            } else {
                incrementMetric("payment.unresolved.persisted");
                log.warn("Persisted unresolved payment for unknown order_id={} payment_id={}", orderId, paymentId);
            }
        } catch (DuplicateKeyException dup) {
            handleDuplicateAnomalyWebhook(orderId, paymentId, eventType, amountPaise, normalizedCurrency, normalizedStatus, now);
        } catch (Exception ex) {
            incrementMetric("payment.unresolved.persist_failed");
            log.error("Failed to persist unresolved payment for order_id={} payment_id={}: {}",
                    orderId, paymentId, ex.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Unable to persist unresolved payment");
        }
    }

    private void handleDuplicateAnomalyWebhook(
            String orderId, String paymentId, String eventType, long amountPaise,
            String normalizedCurrency, String normalizedStatus, Instant now) {
        UnresolvedPayment existing;
        try {
            existing = com.Application.SocietyManagement.core.tenant.TenantContext.supplyAsSystem(
                    () -> unresolvedPaymentRepository
                            .findByRazorpayOrderIdAndRazorpayPaymentId(orderId, paymentId)
                            .orElse(null));
        } catch (Exception ex) {
            incrementMetric("payment.unresolved.persist_failed");
            log.error("Failed to inspect existing unresolved payment after duplicate key for order_id={} payment_id={}: {}",
                    orderId, paymentId, ex.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Unable to verify duplicate unresolved payment");
        }

        if (existing == null) {
            incrementMetric("payment.unresolved.persist_failed");
            log.error("Duplicate key hit but existing unresolved payment not found for order_id={} payment_id={}",
                    orderId, paymentId);
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Unable to load existing unresolved payment");
        }

        List<String> mismatches = new ArrayList<>();
        if (existing.getAmountPaise() != amountPaise) {
            mismatches.add("amountPaise(" + existing.getAmountPaise() + "!=" + amountPaise + ")");
        }
        String existingCurrency = existing.getCurrency() != null ? existing.getCurrency().trim().toUpperCase(Locale.ROOT) : "";
        if (!existingCurrency.equals(normalizedCurrency)) {
            mismatches.add("currency(" + existingCurrency + "!=" + normalizedCurrency + ")");
        }
        String existingStatus = existing.getPaymentStatus() != null ? existing.getPaymentStatus().trim().toLowerCase(Locale.ROOT) : "";
        if (!existingStatus.equals(normalizedStatus)) {
            mismatches.add("paymentStatus(" + existingStatus + "!=" + normalizedStatus + ")");
        }
        String existingEvent = existing.getEventType() != null ? existing.getEventType().trim() : "";
        if (!existingEvent.equals(eventType)) {
            mismatches.add("eventType(" + existingEvent + "!=" + eventType + ")");
        }

        if (mismatches.isEmpty()) {
            incrementMetric("payment.unresolved.duplicate");
            log.info("Duplicate unresolved payment webhook acknowledged for order_id={} payment_id={}", orderId, paymentId);
            return;
        }

        String details = String.join(", ", mismatches);
        incrementMetric("payment.unresolved.conflict");
        log.error("Conflicting duplicate unresolved payment webhook for order_id={} payment_id={} mismatches={}",
                orderId, paymentId, details);
        flagConflictOnExistingRecord(existing, details, now);
    }

    private void flagConflictOnExistingRecord(UnresolvedPayment existing, String details, Instant now) {
        if (mongoTemplate != null && existing.getId() != null) {
            com.Application.SocietyManagement.core.tenant.TenantContext.runAsSystem(() -> {
                // Always flag conflictDetected for investigation; move non-RESOLVED records to MANUAL_REVIEW.
                Query nonResolved = Query.query(
                        Criteria.where("_id").is(existing.getId())
                                .and("status").ne(UnresolvedPaymentStatus.RESOLVED));
                Update escalate = new Update()
                        .set("status", UnresolvedPaymentStatus.MANUAL_REVIEW)
                        .set("conflictDetected", true)
                        .set("conflictDetails", details)
                        .set("resolutionNote", "CONFLICTING_WEBHOOK_DUPLICATE")
                        .unset("nextAttemptAt")
                        .unset("lockedUntil")
                        .unset("leaseToken")
                        .set("updatedAt", now);
                var escalated = mongoTemplate.updateFirst(nonResolved, escalate, UnresolvedPayment.class);
                if (escalated == null || escalated.getMatchedCount() == 0) {
                    Query alreadyResolved = Query.query(Criteria.where("_id").is(existing.getId()));
                    Update annotate = new Update()
                            .set("conflictDetected", true)
                            .set("conflictDetails", details)
                            .set("updatedAt", now);
                    mongoTemplate.updateFirst(alreadyResolved, annotate, UnresolvedPayment.class);
                }
            });
            return;
        }
        // Fallback when MongoTemplate is not wired in pure unit tests.
        existing.setConflictDetected(true);
        existing.setConflictDetails(details);
        if (existing.getStatus() != UnresolvedPaymentStatus.RESOLVED) {
            existing.setStatus(UnresolvedPaymentStatus.MANUAL_REVIEW);
            existing.setResolutionNote("CONFLICTING_WEBHOOK_DUPLICATE");
            existing.setNextAttemptAt(null);
            existing.setLockedUntil(null);
            existing.setLeaseToken(null);
        }
        com.Application.SocietyManagement.core.tenant.TenantContext.runAsSystem(
                () -> unresolvedPaymentRepository.save(existing));
    }

    private void incrementMetric(String name) {
        if (meterRegistry != null) {
            meterRegistry.counter(name).increment();
        }
    }

    private void incrementMetric(String name, String tagKey, String tagValue) {
        if (meterRegistry != null) {
            meterRegistry.counter(name, tagKey, tagValue).increment();
        }
    }

    private boolean handlePaymentFailed(JSONObject body) {
        JSONObject payment = extractPaymentEntity(body, "payment.failed");
        if (payment == null) {
            return false;
        }

        String orderId = payment.optString("order_id", "").trim();
        if (orderId.isEmpty()) {
            log.warn("payment.failed webhook rejected: missing order_id");
            return false;
        }
        String reason = payment.optString("error_description", "Payment failed");

        Subscription subscription = com.Application.SocietyManagement.core.tenant.TenantContext.supplyAsSystem(
                () -> subscriptionRepository.findByRazorpayOrderId(orderId).orElse(null));
        if (subscription == null) {
            log.warn("payment.failed webhook for unknown order_id={}", orderId);
            return true;
        }
        String societyId = subscription.getSocietyId();
        if (societyId == null || societyId.isBlank()) {
            log.error("payment.failed webhook rejected: persisted subscription missing societyId for order_id={}", orderId);
            return false;
        }
        if (subscription.getPaymentStatus() == PaymentStatus.SUCCESS) {
            return true; // already succeeded via another path — don't overwrite
        }

        // Route failure transition through SubscriptionService's atomic PENDING -> FAILED guard
        // so a delayed payment.failed webhook can never downgrade an already SUCCESS subscription.
        com.Application.SocietyManagement.core.tenant.TenantContext.runAsTenant(
                societyId,
                () -> subscriptionService.markPaymentFailed(subscription, reason));
        return true;
    }
}