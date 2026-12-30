package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.razorpay.Utils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

@Service
@RequiredArgsConstructor
@Slf4j
public class WebhookService {

    private final SubscriptionRepository subscriptionRepository;
    private final SubscriptionService subscriptionService;

    @Value("${razorpay.webhook-secret}")
    private String webhookSecret;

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
            log.warn("payment.captured webhook for unknown order_id={}", orderId);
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
        com.Application.SocietyManagement.core.tenant.TenantContext.runAsTenant(
                societyId,
                () -> subscriptionService.activateSubscription(subscription, paymentId, "verified-via-webhook"));
        return true;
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