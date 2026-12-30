package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.subscription.config.PlanPricingConfig;
import com.Application.SocietyManagement.subscription.dto.CreateOrderRequest;
import com.Application.SocietyManagement.subscription.dto.OrderResponse;
import com.Application.SocietyManagement.subscription.dto.VerifyPaymentRequest;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.Order;
import com.razorpay.OrderClient;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.razorpay.Utils;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SubscriptionService")
class SubscriptionServiceTest {

    @Mock
    private SubscriptionRepository subscriptionRepository;

    @Mock
    private SocietyRepository societyRepository;

    @Mock
    private RazorpayClient razorpayClient;

    @Mock
    private OrderClient orderClient;

    private PlanPricingConfig planPricingConfig;

    private SubscriptionService subscriptionService;

    private static final String SOCIETY_ID = "society-sub-123";
    private static final String KEY_ID = "rzp_test_key123";
    private static final String KEY_SECRET = "rzp_test_secret456";
    private static final long STANDARD_AMOUNT_PAISE = 499900L;
    private static final int STANDARD_DURATION_DAYS = 28;

    private Society society;
    private Subscription subscription;

    @BeforeEach
    void setUp() {
        planPricingConfig = new PlanPricingConfig();
        planPricingConfig.setAmount(STANDARD_AMOUNT_PAISE);
        planPricingConfig.setDurationDays(STANDARD_DURATION_DAYS);
        planPricingConfig.setCurrency("INR");
        planPricingConfig.validate();

        subscriptionService = new SubscriptionService(
                subscriptionRepository, societyRepository, razorpayClient, planPricingConfig);
        ReflectionTestUtils.setField(subscriptionService, "keyId", KEY_ID);
        ReflectionTestUtils.setField(subscriptionService, "keySecret", KEY_SECRET);
        ReflectionTestUtils.setField(subscriptionService, "webhookSecret", "whsec_test789");

        razorpayClient.orders = orderClient;

        TenantContext.setSocietyId(SOCIETY_ID);

        society = Society.builder()
                .name("Sunrise Apartments")
                .plan(SubscriptionPlan.TRIAL)
                .subscriptionStatus(SubscriptionStatus.TRIAL)
                .build();
        society.setId(SOCIETY_ID);

        subscription = Subscription.builder()
                .societyId(SOCIETY_ID)
                .plan(SubscriptionPlan.STANDARD)
                .amount(STANDARD_AMOUNT_PAISE)
                .currency("INR")
                .razorpayOrderId("order_test_999")
                .paymentStatus(PaymentStatus.PENDING)
                .build();
        subscription.setId("sub-record-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Nested
    @DisplayName("createOrder")
    class CreateOrderTests {

        @Test
        @DisplayName("throws NOT_FOUND when society does not exist")
        void createOrder_societyNotFound_throwsNotFound() {
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> subscriptionService.createOrder(SubscriptionPlan.STANDARD))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("throws IllegalStateException when society context is missing")
        void createOrder_noSocietyContext_throwsIllegalStateException() {
            TenantContext.clear();

            assertThatThrownBy(() -> subscriptionService.createOrder(SubscriptionPlan.STANDARD))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No society context");
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("rejects legacy tiered plans (BASIC, GROWTH, SCALE, ENTERPRISE) and TRIAL")
        void createOrder_legacyPlans_rejected() {
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            for (SubscriptionPlan disallowed : new SubscriptionPlan[] {
                    SubscriptionPlan.TRIAL,
                    SubscriptionPlan.BASIC,
                    SubscriptionPlan.GROWTH,
                    SubscriptionPlan.SCALE,
                    SubscriptionPlan.ENTERPRISE
            }) {
                assertThatThrownBy(() -> subscriptionService.createOrder(disallowed))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("STANDARD");
            }
            verifyNoInteractions(subscriptionRepository);
        }

        @Test
        @DisplayName("successful order sends 499900 INR paise to Razorpay and ignores client-supplied amount JSON")
        void createOrder_success_usesServerControlled499900Inr() throws Exception {
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            JSONObject orderJson = new JSONObject();
            orderJson.put("id", "order_test_999");
            when(orderClient.create(any(JSONObject.class))).thenReturn(new Order(orderJson));

            ArgumentCaptor<Subscription> subCaptor = ArgumentCaptor.forClass(Subscription.class);
            when(subscriptionRepository.save(subCaptor.capture())).thenAnswer(inv -> {
                Subscription s = inv.getArgument(0);
                s.setId("sub-record-1");
                return s;
            });

            // Simulate client attempting to inject a lower price and different currency in
            // JSON
            ObjectMapper mapper = new ObjectMapper()
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
            CreateOrderRequest tampered = mapper.readValue(
                    "{\"plan\":\"STANDARD\",\"amount\":100,\"currency\":\"USD\"}",
                    CreateOrderRequest.class);

            OrderResponse response = subscriptionService.createOrder(tampered.getPlan());

            ArgumentCaptor<JSONObject> rzpCaptor = ArgumentCaptor.forClass(JSONObject.class);
            verify(orderClient).create(rzpCaptor.capture());
            assertThat(rzpCaptor.getValue().getLong("amount")).isEqualTo(STANDARD_AMOUNT_PAISE);
            assertThat(rzpCaptor.getValue().getString("currency")).isEqualTo("INR");

            assertThat(response).isNotNull();
            assertThat(response.getRazorpayOrderId()).isEqualTo("order_test_999");
            assertThat(response.getAmount()).isEqualTo(STANDARD_AMOUNT_PAISE);
            assertThat(response.getCurrency()).isEqualTo("INR");
            assertThat(response.getKeyId()).isEqualTo(KEY_ID);

            Subscription saved = subCaptor.getValue();
            assertThat(saved.getPlan()).isEqualTo(SubscriptionPlan.STANDARD);
            assertThat(saved.getAmount()).isEqualTo(STANDARD_AMOUNT_PAISE);
            assertThat(saved.getCurrency()).isEqualTo("INR");
            assertThat(saved.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        }

        @Test
        @DisplayName("null plan defaults to single STANDARD plan at 499900 paise")
        void createOrder_nullPlan_defaultsToStandard() throws Exception {
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));
            when(orderClient.create(any(JSONObject.class)))
                    .thenReturn(new Order(new JSONObject().put("id", "order_def_1")));
            when(subscriptionRepository.save(any(Subscription.class))).thenAnswer(inv -> inv.getArgument(0));

            OrderResponse response = subscriptionService.createOrder(null);

            assertThat(response.getAmount()).isEqualTo(STANDARD_AMOUNT_PAISE);
            assertThat(response.getCurrency()).isEqualTo("INR");
        }

        @Test
        @DisplayName("razorpay error throws sanitized BAD_GATEWAY without leaking SDK details")
        void createOrder_razorpayFails_throwsBadGateway() throws Exception {
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));
            when(orderClient.create(any(JSONObject.class)))
                    .thenThrow(new RazorpayException("internal gateway secret detail"));

            assertThatThrownBy(() -> subscriptionService.createOrder(SubscriptionPlan.STANDARD))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> {
                        ResponseStatusException rse = (ResponseStatusException) e;
                        assertThat(rse.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(rse.getReason()).doesNotContain("internal gateway secret detail");
                    });
        }
    }

    @Nested
    @DisplayName("verifyPayment")
    class VerifyPaymentTests {

        @Test
        @DisplayName("throws IllegalStateException when society context is missing")
        void verifyPayment_noSocietyContext_throwsIllegalStateException() {
            TenantContext.clear();
            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId("order_test_999");

            assertThatThrownBy(() -> subscriptionService.verifyPayment(req))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No society context");
        }

        @Test
        @DisplayName("throws NOT_FOUND when subscription order is not found")
        void verifyPayment_orderNotFound_throwsNotFound() {
            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId("order_nonexistent");

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId("order_nonexistent", SOCIETY_ID))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> subscriptionService.verifyPayment(req))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("invalid signature marks payment as FAILED and throws BAD_REQUEST")
        void verifyPayment_invalidSignature_marksFailedAndThrows() {
            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId("order_test_999");
            req.setRazorpayPaymentId("pay_123");
            req.setRazorpaySignature("invalid_signature");

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId("order_test_999", SOCIETY_ID))
                    .thenReturn(Optional.of(subscription));

            assertThatThrownBy(() -> subscriptionService.verifyPayment(req))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST));

            assertThat(subscription.getPaymentStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(subscription.getFailureReason()).isEqualTo("Signature verification failed");
            verify(subscriptionRepository).save(subscription);
        }

        @Test
        @DisplayName("valid signature activates subscription and updates society")
        void verifyPayment_validSignature_activatesSubscription() throws Exception {
            String orderId = "order_test_999";
            String paymentId = "pay_valid_123";
            String validSignature = Utils.getHash(orderId + "|" + paymentId, KEY_SECRET);

            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId(orderId);
            req.setRazorpayPaymentId(paymentId);
            req.setRazorpaySignature(validSignature);

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId(orderId, SOCIETY_ID))
                    .thenReturn(Optional.of(subscription));
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            subscriptionService.verifyPayment(req);

            assertThat(subscription.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
            assertThat(subscription.getRazorpayPaymentId()).isEqualTo(paymentId);
            assertThat(subscription.getStartDate()).isNotNull();
            assertThat(subscription.getEndDate()).isNotNull();
            assertThat(Duration.between(subscription.getStartDate(), subscription.getEndDate()))
                    .isEqualTo(Duration.ofDays(28));

            assertThat(society.getPlan()).isEqualTo(SubscriptionPlan.STANDARD);
            assertThat(society.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(subscription.getEndDate());

            verify(subscriptionRepository).save(subscription);
            verify(societyRepository).save(society);
        }

        @Test
        @DisplayName("repeated verifyPayment for already SUCCESS subscription does not extend expiry twice")
        void verifyPayment_repeatedCall_doesNotExtendExpiryTwice() throws Exception {
            Instant activation = Instant.parse("2026-01-01T00:00:00Z");
            Instant existingExpiry = Instant.parse("2026-01-10T00:00:00Z");
            Instant expectedEnd = Instant.parse("2026-02-07T00:00:00Z");
            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            society.setSubscriptionEndsAt(existingExpiry);

            String orderId = "order_test_999";
            String paymentId = "pay_dup_verify";
            String validSignature = Utils.getHash(orderId + "|" + paymentId, KEY_SECRET);

            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId(orderId);
            req.setRazorpayPaymentId(paymentId);
            req.setRazorpaySignature(validSignature);

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId(orderId, SOCIETY_ID))
                    .thenReturn(Optional.of(subscription));
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            subscriptionService.verifyPayment(req);
            subscriptionService.verifyPayment(req);

            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            verify(subscriptionRepository, times(1)).save(subscription);
            verify(societyRepository, times(1)).save(society);
        }

        @Test
        @DisplayName("rejects corrupted non-positive persisted subscription amount even with valid signature")
        void verifyPayment_nonPositiveAmount_rejected() throws Exception {
            subscription.setAmount(0L);
            String orderId = "order_test_999";
            String paymentId = "pay_zero_amt";
            String validSignature = Utils.getHash(orderId + "|" + paymentId, KEY_SECRET);

            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId(orderId);
            req.setRazorpayPaymentId(paymentId);
            req.setRazorpaySignature(validSignature);

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId(orderId, SOCIETY_ID))
                    .thenReturn(Optional.of(subscription));

            assertThatThrownBy(() -> subscriptionService.verifyPayment(req))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("invalid amount");
            verify(societyRepository, never()).save(any());
        }

        @Test
        @DisplayName("rejects payment signature signed with a different Razorpay secret (e.g. live vs test mismatch)")
        void verifyPayment_signatureFromDifferentSecret_rejected() throws Exception {
            String orderId = "order_test_999";
            String paymentId = "pay_wrong_secret";
            String wrongSecretSignature = Utils.getHash(orderId + "|" + paymentId, "different_live_secret");

            VerifyPaymentRequest req = new VerifyPaymentRequest();
            req.setRazorpayOrderId(orderId);
            req.setRazorpayPaymentId(paymentId);
            req.setRazorpaySignature(wrongSecretSignature);

            when(subscriptionRepository.findByRazorpayOrderIdAndSocietyId(orderId, SOCIETY_ID))
                    .thenReturn(Optional.of(subscription));

            assertThatThrownBy(() -> subscriptionService.verifyPayment(req))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST));
            verify(societyRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("activateSubscription")
    class ActivateSubscriptionTests {

        @Test
        @DisplayName("is idempotent and does nothing if subscription already SUCCESS")
        void activateSubscription_alreadySuccess_doesNothing() {
            subscription.setPaymentStatus(PaymentStatus.SUCCESS);

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_123", "sig_123");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ALREADY_ACTIVATED);
            verify(subscriptionRepository, never()).save(any());
            verify(societyRepository, never()).save(any());
        }

        @Test
        @DisplayName("production profile refuses startup or activation without MongoTransactionManager")
        void activateSubscription_prodWithoutTransactionManager_failsFast() {
            org.springframework.mock.env.MockEnvironment prodEnv = new org.springframework.mock.env.MockEnvironment();
            prodEnv.setActiveProfiles("prod");
            subscriptionService.setEnvironment(prodEnv);

            assertThatThrownBy(() -> subscriptionService.validateTransactionConfiguration())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("MongoDB transactions");
            assertThatThrownBy(() -> subscriptionService.activateSubscription(subscription, "pay_123", "sig_123"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("MongoDB transaction manager is required");
        }

        @Test
        @DisplayName("REFUNDED subscription cannot be activated and markPaymentFailed never downgrades SUCCESS")
        void invalidTransitionsAndTenantMismatch_areBlocked() {
            subscription.setPaymentStatus(PaymentStatus.REFUNDED);
            assertThat(subscriptionService.activateSubscription(subscription, "pay_r", "sig_r"))
                    .isEqualTo(SubscriptionService.ActivationStatus.INVALID_STATE);

            subscription.setPaymentStatus(PaymentStatus.SUCCESS);
            assertThat(subscriptionService.markPaymentFailed(subscription, "late failure")).isFalse();
            assertThat(subscription.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);

            subscription.setSocietyId("other-society");
            assertThatThrownBy(() -> subscriptionService.activateSubscription(subscription, "pay_x", "sig_x"))
                    .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        }

        @Test
        @DisplayName("first purchase with null expiry sets Subscription.endDate and Society.subscriptionEndsAt to activation + 28 days")
        void activateSubscription_firstPurchaseNullExpiry_expiresAfter28Days() {
            Instant activation = Instant.parse("2026-01-01T00:00:00Z");
            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setSubscriptionEndsAt(null);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_first", "sig_first");

            Instant expectedEnd = Instant.parse("2026-01-29T00:00:00Z");
            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(subscription.getStartDate()).isEqualTo(activation);
            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            assertThat(Duration.between(subscription.getStartDate(), subscription.getEndDate()))
                    .isEqualTo(Duration.ofDays(28));
        }

        @Test
        @DisplayName("early renewal stacks 28 days onto existing future expiry (Jan 10 + 28 days = Feb 7 when renewed Jan 1)")
        void activateSubscription_earlyRenewal_stacksOntoExistingExpiry() {
            Instant activation = Instant.parse("2026-01-01T00:00:00Z");
            Instant existingExpiry = Instant.parse("2026-01-10T00:00:00Z");
            Instant expectedEnd = Instant.parse("2026-02-07T00:00:00Z");

            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            society.setSubscriptionEndsAt(existingExpiry);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_early_renew", "sig_early");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(subscription.getStartDate()).isEqualTo(activation);
            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            assertThat(Duration.between(existingExpiry, society.getSubscriptionEndsAt()))
                    .isEqualTo(Duration.ofDays(28));
        }

        @Test
        @DisplayName("renewal with 10 days remaining stacks 28 days onto existing expiry (total 38 days from activation)")
        void activateSubscription_renewalWith10DaysRemaining_adds28DaysToExistingExpiry() {
            Instant activation = Instant.parse("2026-03-01T12:00:00Z");
            Instant existingExpiry = activation.plus(10, ChronoUnit.DAYS);
            Instant expectedEnd = existingExpiry.plus(28, ChronoUnit.DAYS);

            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            society.setSubscriptionEndsAt(existingExpiry);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_renew_10d", "sig_renew_10d");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            assertThat(Duration.between(activation, society.getSubscriptionEndsAt()))
                    .isEqualTo(Duration.ofDays(38));
        }

        @Test
        @DisplayName("renewal after expiry restarts fresh 28-day period from activation time")
        void activateSubscription_afterExpiry_restartsFromActivationTime() {
            Instant activation = Instant.parse("2026-02-01T09:30:00Z");
            Instant expiredAt = Instant.parse("2026-01-20T09:30:00Z");
            Instant expectedEnd = Instant.parse("2026-03-01T09:30:00Z");

            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.EXPIRED);
            society.setSubscriptionEndsAt(expiredAt);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_after_exp", "sig_after_exp");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(Duration.between(activation, society.getSubscriptionEndsAt()))
                    .isEqualTo(Duration.ofDays(28));
        }

        @Test
        @DisplayName("activation never shortens existing longer paid validity (60 days remaining becomes 88 days)")
        void activateSubscription_doesNotShortenExistingPaidValidity() {
            Instant activation = Instant.parse("2026-01-01T00:00:00Z");
            Instant existingEnd = activation.plus(60, ChronoUnit.DAYS);
            Instant expectedEnd = existingEnd.plus(28, ChronoUnit.DAYS);

            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            society.setSubscriptionEndsAt(existingEnd);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_renew", "sig_renew");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(subscription.getEndDate()).isEqualTo(expectedEnd);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("historical legacy BASIC subscription activates cleanly for 28 days without failing deserialization")
        void activateSubscription_historicalLegacyRecord_activatesFor28Days() {
            Subscription legacy = Subscription.builder()
                    .societyId(SOCIETY_ID)
                    .plan(SubscriptionPlan.BASIC)
                    .amount(99900L)
                    .currency("INR")
                    .razorpayOrderId("order_legacy_1")
                    .paymentStatus(PaymentStatus.PENDING)
                    .build();
            legacy.setId("sub-legacy-1");
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(legacy,
                    "pay_legacy_1", "sig_legacy_1");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(legacy.getAmount()).isEqualTo(99900L);
            assertThat(Duration.between(legacy.getStartDate(), legacy.getEndDate()))
                    .isEqualTo(Duration.ofDays(28));
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("delayed historical BASIC webhook cannot downgrade an active STANDARD society")
        void activateSubscription_delayedLegacyWebhook_cannotDowngradeStandardSociety() {
            Instant activation = Instant.parse("2026-01-01T00:00:00Z");
            Instant existingExpiry = Instant.parse("2026-01-10T00:00:00Z");
            Instant expectedEnd = Instant.parse("2026-02-07T00:00:00Z");

            subscriptionService.setClock(Clock.fixed(activation, ZoneOffset.UTC));
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            society.setSubscriptionEndsAt(existingExpiry);

            Subscription legacy = Subscription.builder()
                    .societyId(SOCIETY_ID)
                    .plan(SubscriptionPlan.BASIC)
                    .amount(99900L)
                    .currency("INR")
                    .razorpayOrderId("order_delayed_legacy")
                    .paymentStatus(PaymentStatus.PENDING)
                    .build();
            legacy.setId("sub-delayed-legacy");
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(legacy,
                    "pay_delayed_legacy", "verified-via-webhook");

            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            assertThat(society.getPlan()).isEqualTo(SubscriptionPlan.STANDARD);
            assertThat(society.getSubscriptionEndsAt()).isEqualTo(expectedEnd);
            assertThat(legacy.getEndDate()).isEqualTo(expectedEnd);
        }

        @Test
        @DisplayName("retries TransientTransactionError only; never retries UnknownTransactionCommitResult or deterministic errors")
        void transientTransactionRetry_distinguishesErrorLabels() {
            com.mongodb.MongoException transientEx = new com.mongodb.MongoException(112, "WriteConflict");
            transientEx.addLabel(com.mongodb.MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
            assertThat(SubscriptionService.isRetryableTransientTransactionError(
                    new RuntimeException("wrapper", transientEx))).isTrue();

            com.mongodb.MongoException unknownCommit = new com.mongodb.MongoException("lost commit");
            unknownCommit.addLabel(com.mongodb.MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
            assertThat(SubscriptionService.isRetryableTransientTransactionError(unknownCommit)).isFalse();

            com.mongodb.MongoException bothLabels = new com.mongodb.MongoException("ambiguous");
            bothLabels.addLabel(com.mongodb.MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
            bothLabels.addLabel(com.mongodb.MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
            assertThat(SubscriptionService.isRetryableTransientTransactionError(bothLabels)).isFalse();

            assertThat(SubscriptionService.isRetryableTransientTransactionError(
                    new org.springframework.dao.DuplicateKeyException("dup"))).isFalse();

            // End-to-end retry through activateSubscription with TransactionTemplate
            org.springframework.data.mongodb.core.MongoTemplate mockTemplate = mock(
                    org.springframework.data.mongodb.core.MongoTemplate.class);
            org.springframework.transaction.PlatformTransactionManager mockTxMgr = mock(
                    org.springframework.transaction.PlatformTransactionManager.class);
            when(mockTxMgr.getTransaction(any())).thenReturn(
                    new org.springframework.transaction.support.SimpleTransactionStatus());
            when(mockTemplate.findAndModify(any(), any(), any(), eq(Subscription.class)))
                    .thenThrow(transientEx)
                    .thenReturn(subscription);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            subscriptionService.setMongoTemplate(mockTemplate);
            subscriptionService.setTransactionManager(mockTxMgr);

            SubscriptionService.ActivationStatus status = subscriptionService.activateSubscription(subscription,
                    "pay_tx_retry", "sig_tx_retry");
            assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
            verify(mockTemplate, times(2)).findAndModify(any(), any(), any(), eq(Subscription.class));
        }
    }

    @Nested
    @DisplayName("changePlan")
    class ChangePlanTests {

        @Test
        @DisplayName("changing to same active STANDARD plan throws IllegalArgumentException")
        void changePlan_samePlan_throwsException() {
            society.setPlan(SubscriptionPlan.STANDARD);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            assertThatThrownBy(() -> subscriptionService.changePlan(SubscriptionPlan.STANDARD))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("already on the STANDARD plan");
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("switching to TRIAL or legacy BASIC/GROWTH/SCALE/ENTERPRISE throws IllegalArgumentException")
        void changePlan_disallowedPlans_throwException() {
            for (SubscriptionPlan disallowed : new SubscriptionPlan[]{
                    SubscriptionPlan.TRIAL,
                    SubscriptionPlan.BASIC,
                    SubscriptionPlan.GROWTH,
                    SubscriptionPlan.SCALE,
                    SubscriptionPlan.ENTERPRISE
            }) {
                assertThatThrownBy(() -> subscriptionService.changePlan(disallowed))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("STANDARD");
            }
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("changing plan from TRIAL or CANCELLED status throws IllegalArgumentException")
        void changePlan_fromTrialStatus_throwsException() {
            society.setPlan(SubscriptionPlan.BASIC);
            society.setSubscriptionStatus(SubscriptionStatus.TRIAL);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            assertThatThrownBy(() -> subscriptionService.changePlan(SubscriptionPlan.STANDARD))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Cannot change plan from current subscription status");
        }

        @Test
        @SuppressWarnings("deprecation")
        @DisplayName("society on legacy plan can move to single STANDARD plan at 499900 paise")
        void changePlan_fromLegacyPlanToStandard_createsOrder() throws Exception {
            society.setPlan(SubscriptionPlan.BASIC);
            society.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            when(societyRepository.findById(SOCIETY_ID)).thenReturn(Optional.of(society));

            JSONObject orderJson = new JSONObject();
            orderJson.put("id", "order_standard_1");
            when(orderClient.create(any(JSONObject.class))).thenReturn(new Order(orderJson));
            when(subscriptionRepository.save(any(Subscription.class))).thenAnswer(inv -> inv.getArgument(0));

            OrderResponse response = subscriptionService.changePlan(SubscriptionPlan.STANDARD);

            assertThat(response).isNotNull();
            assertThat(response.getRazorpayOrderId()).isEqualTo("order_standard_1");
            assertThat(response.getAmount()).isEqualTo(STANDARD_AMOUNT_PAISE);
            assertThat(response.getCurrency()).isEqualTo("INR");
        }
    }
}
