package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.subscription.config.PlanPricingConfig;
import com.Application.SocietyManagement.subscription.dto.OrderResponse;
import com.Application.SocietyManagement.subscription.dto.VerifyPaymentRequest;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.mongodb.MongoException;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;
import com.razorpay.Utils;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class SubscriptionService {

    public enum ActivationStatus {
        ACTIVATED,
        ALREADY_ACTIVATED,
        INVALID_STATE,
        NOT_FOUND
    }

    private final SubscriptionRepository subscriptionRepository;
    private final SocietyRepository societyRepository;
    private final RazorpayClient razorpayClient;
    private final PlanPricingConfig planPricingConfig;

    private MongoTemplate mongoTemplate;
    private TransactionTemplate transactionTemplate;
    private Environment environment;
    private Clock clock = Clock.systemUTC();

    @Value("${razorpay.key-id}")
    private String keyId;

    @Value("${razorpay.key-secret}")
    private String keySecret;

    @Value("${razorpay.webhook-secret}")
    private String webhookSecret;

    @Autowired(required = false)
    public void setMongoTemplate(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setTimeout(10); // seconds — bound lock/network waits
            this.transactionTemplate = template;
        } else {
            this.transactionTemplate = null;
        }
    }

    @Autowired(required = false)
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @PostConstruct
    void validateTransactionConfiguration() {
        if (isProductionProfile() && (mongoTemplate == null || transactionTemplate == null)) {
            throw new IllegalStateException(
                    "MongoDB transactions (MongoTemplate + MongoTransactionManager) are required in production "
                            + "for atomic subscription activation. Ensure spring.data.mongodb.transactions.enabled=true.");
        }
    }

    private boolean isProductionProfile() {
        return environment != null && environment.acceptsProfiles(Profiles.of("prod", "production"));
    }

    public OrderResponse createOrder(SubscriptionPlan requestedPlan) {
        String societyId = requireSocietyId();
        societyRepository.findById(societyId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society not found"));

        SubscriptionPlan plan = resolvePurchasablePlan(requestedPlan);
        long amount = planPricingConfig.getAmountFor(plan);
        String currency = planPricingConfig.getCurrency();

        try {
            JSONObject orderRequest = new JSONObject();
            orderRequest.put("amount", amount);
            orderRequest.put("currency", currency);
            orderRequest.put("receipt", "sub_" + UUID.randomUUID());

            String orderId;
            if (keyId != null && keyId.contains("dummy")) {
                orderId = "order_mock_" + UUID.randomUUID().toString().substring(0, 14);
            } else {
                Order order = razorpayClient.orders.create(orderRequest);
                orderId = order.get("id");
            }

            Subscription subscription = Subscription.builder()
                    .societyId(societyId)
                    .plan(plan)
                    .status(SubscriptionStatus.ACTIVE) // becomes effective on payment success
                    .amount(amount)
                    .currency(currency)
                    .razorpayOrderId(orderId)
                    .paymentStatus(PaymentStatus.PENDING)
                    .build();

            subscriptionRepository.save(subscription);

            return OrderResponse.builder()
                    .subscriptionId(subscription.getId())
                    .razorpayOrderId(orderId)
                    .amount(amount)
                    .currency(currency)
                    .keyId(keyId)
                    .build();

        } catch (Exception e) {
            log.error("Failed to create Razorpay order for society={}: {}", societyId, e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to create Razorpay order", e);
        }
    }

    public void verifyPayment(VerifyPaymentRequest request) {
        String societyId = requireSocietyId();
        Subscription subscription = subscriptionRepository.findByRazorpayOrderIdAndSocietyId(
                        request.getRazorpayOrderId(), societyId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Subscription order not found"));

        JSONObject options = new JSONObject();
        options.put("razorpay_order_id", request.getRazorpayOrderId());
        options.put("razorpay_payment_id", request.getRazorpayPaymentId());
        options.put("razorpay_signature", request.getRazorpaySignature());

        boolean isValid;
        try {
            isValid = Utils.verifyPaymentSignature(options, keySecret);
        } catch (Exception e) {
            isValid = false;
        }

        if (!isValid) {
            markPaymentFailed(subscription, "Signature verification failed");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payment verification failed");
        }

        if (subscription.getAmount() <= 0) {
            throw new IllegalStateException("Subscription has invalid amount");
        }

        ActivationStatus status = activateSubscription(
                subscription, request.getRazorpayPaymentId(), request.getRazorpaySignature());
        if (status == ActivationStatus.NOT_FOUND) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Subscription order not found");
        }
        if (status == ActivationStatus.INVALID_STATE) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Subscription cannot be activated from its current payment status");
        }
    }

    /**
     * Atomically transitions a subscription from PENDING/FAILED to SUCCESS and updates
     * the owning Society plan/expiry in the same MongoDB transaction.
     * Shared by both client-side verify-payment and Razorpay webhook handlers.
     */
    public ActivationStatus activateSubscription(Subscription subscription, String paymentId, String signature) {
        if (subscription == null || subscription.getId() == null) {
            return ActivationStatus.NOT_FOUND;
        }
        if (subscription.getSocietyId() == null || subscription.getSocietyId().isBlank()) {
            throw new IllegalStateException("Subscription is missing societyId");
        }
        String societyId = requireSocietyId();
        if (!societyId.equals(subscription.getSocietyId())) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: subscription does not belong to current society");
        }

        if (isProductionProfile() && (mongoTemplate == null || transactionTemplate == null)) {
            throw new IllegalStateException(
                    "MongoDB transaction manager is required in production for atomic subscription activation.");
        }

        int durationDays = planPricingConfig.getDurationDays();
        Instant now = Instant.now(clock);

        if (mongoTemplate == null) {
            // Pure unit-test path only (never reachable in prod due to guard above)
            if (subscription.getPaymentStatus() == PaymentStatus.SUCCESS) {
                return ActivationStatus.ALREADY_ACTIVATED;
            }
            if (subscription.getPaymentStatus() != PaymentStatus.PENDING
                    && subscription.getPaymentStatus() != PaymentStatus.FAILED) {
                return ActivationStatus.INVALID_STATE;
            }
            Instant effectiveEndDate = updateSocietyPlan(societyId, subscription.getPlan(), now, durationDays);
            applyActivationFields(subscription, paymentId, signature, now, effectiveEndDate);
            subscriptionRepository.save(subscription);
            return ActivationStatus.ACTIVATED;
        }

        final Subscription[] committedRef = new Subscription[1];
        final Instant[] committedEndRef = new Instant[1];
        Supplier<ActivationStatus> activationWork = () -> {
            Query query = Query.query(
                    Criteria.where("_id").is(subscription.getId())
                            .and("societyId").is(societyId)
                            .and("paymentStatus").in(PaymentStatus.PENDING, PaymentStatus.FAILED));
            Update update = new Update()
                    .set("paymentStatus", PaymentStatus.SUCCESS)
                    .set("razorpayPaymentId", paymentId)
                    .set("razorpaySignature", signature)
                    .set("paidAt", now)
                    .set("startDate", now)
                    .unset("failureReason")
                    .set("updatedAt", now);

            Subscription updated = mongoTemplate.findAndModify(
                    query, update, FindAndModifyOptions.options().returnNew(true), Subscription.class);
            if (updated == null) {
                Subscription current = mongoTemplate.findOne(
                        Query.query(Criteria.where("_id").is(subscription.getId()).and("societyId").is(societyId)),
                        Subscription.class);
                if (current == null) {
                    return ActivationStatus.NOT_FOUND;
                }
                if (current.getPaymentStatus() == PaymentStatus.SUCCESS) {
                    return ActivationStatus.ALREADY_ACTIVATED;
                }
                return ActivationStatus.INVALID_STATE;
            }

            Instant effectiveEndDate = updateSocietyPlan(societyId, updated.getPlan(), now, durationDays);
            mongoTemplate.updateFirst(
                    Query.query(Criteria.where("_id").is(subscription.getId()).and("societyId").is(societyId)),
                    new Update().set("endDate", effectiveEndDate).set("updatedAt", now),
                    Subscription.class);
            committedRef[0] = updated;
            committedEndRef[0] = effectiveEndDate;
            return ActivationStatus.ACTIVATED;
        };

        ActivationStatus result = transactionTemplate != null
                ? executeWithTransientRetry(() -> transactionTemplate.execute(txStatus -> activationWork.get()))
                : activationWork.get();

        // Mutate caller instance only after transaction commit succeeds
        if (result == ActivationStatus.ACTIVATED && committedRef[0] != null) {
            applyActivationFields(subscription, paymentId, signature, now, committedEndRef[0]);
            log.info("Subscription activated atomically for society={} order={}", societyId, subscription.getRazorpayOrderId());
        } else if (result == ActivationStatus.ALREADY_ACTIVATED) {
            log.info("Subscription already activated (no-op) for society={} order={}", societyId, subscription.getRazorpayOrderId());
        }
        return result != null ? result : ActivationStatus.INVALID_STATE;
    }

    /**
     * Atomically transitions a subscription from PENDING to FAILED.
     * Never downgrades SUCCESS or REFUNDED records (protects against delayed failure webhooks
     * or concurrent invalid-signature requests).
     */
    public boolean markPaymentFailed(Subscription subscription, String reason) {
        if (subscription == null || subscription.getId() == null) {
            return false;
        }
        if (subscription.getSocietyId() == null || subscription.getSocietyId().isBlank()) {
            throw new IllegalStateException("Subscription is missing societyId");
        }
        String societyId = requireSocietyId();
        if (!societyId.equals(subscription.getSocietyId())) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: subscription does not belong to current society");
        }

        if (mongoTemplate == null) {
            if (subscription.getPaymentStatus() != PaymentStatus.PENDING) {
                return false;
            }
            subscription.setPaymentStatus(PaymentStatus.FAILED);
            subscription.setFailureReason(reason);
            subscriptionRepository.save(subscription);
            return true;
        }

        Query query = Query.query(
                Criteria.where("_id").is(subscription.getId())
                        .and("societyId").is(societyId)
                        .and("paymentStatus").is(PaymentStatus.PENDING));
        Update update = new Update()
                .set("paymentStatus", PaymentStatus.FAILED)
                .set("failureReason", reason)
                .set("updatedAt", Instant.now());

        Subscription updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), Subscription.class);
        if (updated == null) {
            return false;
        }
        subscription.setPaymentStatus(PaymentStatus.FAILED);
        subscription.setFailureReason(reason);
        return true;
    }

    private void applyActivationFields(
            Subscription subscription, String paymentId, String signature, Instant now, Instant endDate) {
        subscription.setPaymentStatus(PaymentStatus.SUCCESS);
        subscription.setRazorpayPaymentId(paymentId);
        subscription.setRazorpaySignature(signature);
        subscription.setPaidAt(now);
        subscription.setStartDate(now);
        subscription.setEndDate(endDate);
        subscription.setFailureReason(null);
    }

    private static final int MAX_TX_RETRIES = 3;

    private ActivationStatus executeWithTransientRetry(Supplier<ActivationStatus> action) {
        for (int attempt = 1; attempt <= MAX_TX_RETRIES; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                if (attempt < MAX_TX_RETRIES && isRetryableTransientTransactionError(ex)) {
                    log.warn("Transient MongoDB transaction error during subscription activation (attempt {}/{}); retrying",
                            attempt, MAX_TX_RETRIES);
                    try {
                        Thread.sleep(50L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ex;
                    }
                    continue;
                }
                throw ex;
            }
        }
        throw new IllegalStateException("Exhausted transient transaction retries");
    }

    static boolean isRetryableTransientTransactionError(Throwable error) {
        Throwable cursor = error;
        boolean hasTransient = false;
        while (cursor != null) {
            if (cursor instanceof MongoException mongoEx) {
                // Never blindly re-execute the whole transaction when commit outcome is uncertain.
                if (mongoEx.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                    return false;
                }
                if (mongoEx.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                    hasTransient = true;
                }
            }
            cursor = cursor.getCause();
        }
        return hasTransient;
    }

    static Instant calculateEffectiveEndDate(Instant currentEndsAt, Instant activationTime, int durationDays) {
        Instant baseDate = (currentEndsAt != null && currentEndsAt.isAfter(activationTime))
                ? currentEndsAt
                : activationTime;
        return baseDate.plus(durationDays, ChronoUnit.DAYS);
    }

    private Instant updateSocietyPlan(String societyId, SubscriptionPlan plan, Instant activationTime, int durationDays) {
        Society society = societyRepository.findById(societyId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society not found"));
        Instant newEndDate = calculateEffectiveEndDate(society.getSubscriptionEndsAt(), activationTime, durationDays);
        // Never allow a delayed historical/legacy-tier webhook to downgrade a STANDARD society.
        if (society.getPlan() != PlanPricingConfig.SINGLE_PLAN || plan == PlanPricingConfig.SINGLE_PLAN) {
            society.setPlan(plan);
        }
        society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        society.setSubscriptionEndsAt(newEndDate);
        societyRepository.save(society);
        return newEndDate;
    }

    public OrderResponse changePlan(SubscriptionPlan newPlan) {
        String societyId = requireSocietyId();
        SubscriptionPlan targetPlan = resolvePurchasablePlan(newPlan);
        Society society = societyRepository.findById(societyId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Society not found"));

        if (society.getPlan() == targetPlan && society.getSubscriptionStatus() == SubscriptionStatus.ACTIVE) {
            throw new IllegalArgumentException("Society is already on the " + targetPlan + " plan");
        }
        if (society.getSubscriptionStatus() == SubscriptionStatus.CANCELLED
                || society.getSubscriptionStatus() == SubscriptionStatus.TRIAL) {
            throw new IllegalArgumentException("Cannot change plan from current subscription status: "
                    + society.getSubscriptionStatus());
        }

        // Reuse existing order creation — webhook/verify will call activateSubscription()
        // which already updates Society.plan, so no extra logic needed here
        return createOrder(targetPlan);
    }

    private SubscriptionPlan resolvePurchasablePlan(SubscriptionPlan requestedPlan) {
        SubscriptionPlan singlePlan = PlanPricingConfig.SINGLE_PLAN;
        if (requestedPlan == null || requestedPlan == singlePlan) {
            return singlePlan;
        }
        throw new IllegalArgumentException(
                "Only the single " + singlePlan + " plan is available for purchase.");
    }

    private String requireSocietyId() {
        String societyId = TenantContext.getSocietyId();
        if (societyId == null || societyId.isBlank()) {
            throw new IllegalStateException("No society context");
        }
        return societyId;
    }
}