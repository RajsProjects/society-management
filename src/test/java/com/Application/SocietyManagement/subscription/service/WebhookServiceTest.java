package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.Application.SocietyManagement.subscription.repository.UnresolvedPaymentRepository;
import com.razorpay.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookService")
class WebhookServiceTest {

    @Mock
    private SubscriptionRepository subscriptionRepository;

    @Mock
    private SubscriptionService subscriptionService;

    @Mock
    private UnresolvedPaymentRepository unresolvedPaymentRepository;

    @InjectMocks
    private WebhookService webhookService;

    private SimpleMeterRegistry meterRegistry;

    private static final String WEBHOOK_SECRET = "whsec_supersecret123";

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(webhookService, "webhookSecret", WEBHOOK_SECRET);
        meterRegistry = new SimpleMeterRegistry();
        webhookService.setMeterRegistry(meterRegistry);
    }

    private String createPayload(String event, String orderId, String paymentId, String errorDesc) throws Exception {
        return createPayload(event, orderId, paymentId, 499900L, "INR",
                "payment.captured".equals(event) ? "captured" : "failed", errorDesc);
    }

    private String createPayload(String event, String orderId, String paymentId, Long amount, String currency,
            String status, String errorDesc) throws Exception {
        JSONObject paymentEntity = new JSONObject();
        if (paymentId != null) {
            paymentEntity.put("id", paymentId);
        }
        if (orderId != null) {
            paymentEntity.put("order_id", orderId);
        }
        if (amount != null) {
            paymentEntity.put("amount", amount);
        }
        if (currency != null) {
            paymentEntity.put("currency", currency);
        }
        if (status != null) {
            paymentEntity.put("status", status);
        }
        if (errorDesc != null) {
            paymentEntity.put("error_description", errorDesc);
        }

        JSONObject payment = new JSONObject();
        payment.put("entity", paymentEntity);

        JSONObject payload = new JSONObject();
        payload.put("payment", payment);

        JSONObject body = new JSONObject();
        body.put("event", event);
        body.put("payload", payload);

        return body.toString();
    }

    @Test
    @DisplayName("invalid webhook signature returns false")
    void handleWebhook_invalidSignature_returnsFalse() {
        String payload = "{\"event\":\"payment.captured\"}";
        boolean result = webhookService.handleWebhook(payload, "invalid_sig");

        assertThat(result).isFalse();
        verifyNoInteractions(subscriptionRepository);
        verifyNoInteractions(subscriptionService);
        verifyNoInteractions(unresolvedPaymentRepository);
    }

    @Test
    @DisplayName("payment.captured for known order activates subscription")
    void handleWebhook_paymentCaptured_success() throws Exception {
        String payload = createPayload("payment.captured", "order_cap_123", "pay_xyz", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        Subscription subscription = Subscription.builder()
                .societyId("soc-cap-1")
                .razorpayOrderId("order_cap_123")
                .amount(499900L)
                .currency("INR")
                .paymentStatus(PaymentStatus.PENDING)
                .build();

        when(subscriptionRepository.findByRazorpayOrderId("order_cap_123"))
                .thenReturn(Optional.of(subscription));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        verify(subscriptionService).activateSubscription(subscription, "pay_xyz", "verified-via-webhook");
        verifyNoInteractions(unresolvedPaymentRepository);
    }

    @Test
    @DisplayName("payment.captured for unknown order durably persists unresolved payment and returns true")
    void handleWebhook_paymentCaptured_unknownOrder() throws Exception {
        String payload = createPayload("payment.captured", "order_unknown", "pay_xyz", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        when(subscriptionRepository.findByRazorpayOrderId("order_unknown")).thenReturn(Optional.empty());
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        verify(subscriptionService, never()).activateSubscription(any(), any(), any());

        ArgumentCaptor<UnresolvedPayment> captor = ArgumentCaptor.forClass(UnresolvedPayment.class);
        verify(unresolvedPaymentRepository).save(captor.capture());
        UnresolvedPayment saved = captor.getValue();
        assertThat(saved.getRazorpayOrderId()).isEqualTo("order_unknown");
        assertThat(saved.getRazorpayPaymentId()).isEqualTo("pay_xyz");
        assertThat(saved.getEventType()).isEqualTo("payment.captured");
        assertThat(saved.getAmountPaise()).isEqualTo(499900L);
        assertThat(saved.getCurrency()).isEqualTo("INR");
        assertThat(saved.getPaymentStatus()).isEqualTo("captured");
        assertThat(saved.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(saved.getAttemptCount()).isZero();
        assertThat(saved.getNextAttemptAt()).isNotNull();
        assertThat(meterRegistry.counter("payment.unresolved.persisted").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("duplicate unknown-order webhook with identical details treats DuplicateKeyException as idempotent success")
    void handleWebhook_paymentCaptured_duplicateUnknownOrder_acknowledgedIdempotently() throws Exception {
        String payload = createPayload("payment.captured", "order_dup", "pay_dup", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        UnresolvedPayment existing = UnresolvedPayment.builder()
                .razorpayOrderId("order_dup")
                .razorpayPaymentId("pay_dup")
                .eventType("payment.captured")
                .amountPaise(499900L)
                .currency("INR")
                .paymentStatus("captured")
                .status(UnresolvedPaymentStatus.UNRESOLVED)
                .build();

        when(subscriptionRepository.findByRazorpayOrderId("order_dup")).thenReturn(Optional.empty());
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class)))
                .thenThrow(new DuplicateKeyException("duplicate key"));
        when(unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("order_dup", "pay_dup"))
                .thenReturn(Optional.of(existing));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        verify(subscriptionService, never()).activateSubscription(any(), any(), any());
        assertThat(meterRegistry.counter("payment.unresolved.duplicate").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("payment.unresolved.conflict").count()).isZero();
        assertThat(meterRegistry.counter("payment.unresolved.persisted").count()).isZero();
    }

    @Test
    @DisplayName("conflicting duplicate unknown-order webhook flags conflict and escalates to MANUAL_REVIEW")
    void handleWebhook_paymentCaptured_conflictingDuplicate_escalatesToManualReview() throws Exception {
        String payload = createPayload("payment.captured", "order_conf", "pay_conf", 499900L, "INR", "captured", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        UnresolvedPayment existing = UnresolvedPayment.builder()
                .razorpayOrderId("order_conf")
                .razorpayPaymentId("pay_conf")
                .eventType("payment.captured")
                .amountPaise(99900L)
                .currency("INR")
                .paymentStatus("captured")
                .status(UnresolvedPaymentStatus.UNRESOLVED)
                .build();
        existing.setId("u-conf");

        when(subscriptionRepository.findByRazorpayOrderId("order_conf")).thenReturn(Optional.empty());
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class)))
                .thenThrow(new DuplicateKeyException("duplicate key"))
                .thenAnswer(inv -> inv.getArgument(0));
        when(unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("order_conf", "pay_conf"))
                .thenReturn(Optional.of(existing));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        assertThat(existing.isConflictDetected()).isTrue();
        assertThat(existing.getConflictDetails()).contains("amountPaise(99900!=499900)");
        assertThat(existing.getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(existing.getResolutionNote()).isEqualTo("CONFLICTING_WEBHOOK_DUPLICATE");
        assertThat(meterRegistry.counter("payment.unresolved.conflict").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("payment.unresolved.duplicate").count()).isZero();
    }

    @Test
    @DisplayName("duplicate key followed by lookup failure throws 503 so Razorpay retries")
    void handleWebhook_paymentCaptured_duplicateLookupFailure_throws503() throws Exception {
        String payload = createPayload("payment.captured", "order_df", "pay_df", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        when(subscriptionRepository.findByRazorpayOrderId("order_df")).thenReturn(Optional.empty());
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class)))
                .thenThrow(new DuplicateKeyException("duplicate key"));
        when(unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("order_df", "pay_df"))
                .thenThrow(new DataAccessResourceFailureException("Mongo down"));

        assertThatThrownBy(() -> webhookService.handleWebhook(payload, signature))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(meterRegistry.counter("payment.unresolved.persist_failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("known-order ALREADY_ACTIVATED with different paymentId persists MANUAL_REVIEW anomaly")
    void handleWebhook_paymentCaptured_differentPaymentAlreadyActivated_recordsManualReview() throws Exception {
        String payload = createPayload("payment.captured", "order_double", "pay_second", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        Subscription subscription = Subscription.builder()
                .societyId("soc-dbl")
                .razorpayOrderId("order_double")
                .amount(499900L)
                .currency("INR")
                .paymentStatus(PaymentStatus.SUCCESS)
                .razorpayPaymentId("pay_first")
                .build();
        subscription.setId("sub-dbl");

        when(subscriptionRepository.findByRazorpayOrderId("order_double")).thenReturn(Optional.of(subscription));
        when(subscriptionService.activateSubscription(subscription, "pay_second", "verified-via-webhook"))
                .thenReturn(SubscriptionService.ActivationStatus.ALREADY_ACTIVATED);
        when(subscriptionRepository.findById("sub-dbl")).thenReturn(Optional.of(subscription));
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(webhookService.handleWebhook(payload, signature)).isTrue();

        ArgumentCaptor<UnresolvedPayment> captor = ArgumentCaptor.forClass(UnresolvedPayment.class);
        verify(unresolvedPaymentRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(captor.getValue().getResolutionNote()).isEqualTo("DIFFERENT_PAYMENT_ALREADY_ACTIVATED");
        assertThat(captor.getValue().getResolvedSubscriptionId()).isEqualTo("sub-dbl");
        assertThat(captor.getValue().getResolvedSocietyId()).isEqualTo("soc-dbl");
    }

    @Test
    @DisplayName("known-order INVALID_STATE persists MANUAL_REVIEW and NOT_FOUND persists UNRESOLVED")
    void handleWebhook_paymentCaptured_invalidStateAndNotFound_persistedDurably() throws Exception {
        String invalidPayload = createPayload("payment.captured", "order_inv", "pay_inv", null);
        Subscription invSub = Subscription.builder()
                .societyId("soc-inv").razorpayOrderId("order_inv").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.REFUNDED).build();
        invSub.setId("sub-inv");

        when(subscriptionRepository.findByRazorpayOrderId("order_inv")).thenReturn(Optional.of(invSub));
        when(subscriptionService.activateSubscription(invSub, "pay_inv", "verified-via-webhook"))
                .thenReturn(SubscriptionService.ActivationStatus.INVALID_STATE);
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(webhookService.handleWebhook(invalidPayload, Utils.getHash(invalidPayload, WEBHOOK_SECRET))).isTrue();

        String nfPayload = createPayload("payment.captured", "order_nf", "pay_nf", null);
        Subscription nfSub = Subscription.builder()
                .societyId("soc-nf").razorpayOrderId("order_nf").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        nfSub.setId("sub-nf");

        when(subscriptionRepository.findByRazorpayOrderId("order_nf")).thenReturn(Optional.of(nfSub));
        when(subscriptionService.activateSubscription(nfSub, "pay_nf", "verified-via-webhook"))
                .thenReturn(SubscriptionService.ActivationStatus.NOT_FOUND);

        assertThat(webhookService.handleWebhook(nfPayload, Utils.getHash(nfPayload, WEBHOOK_SECRET))).isTrue();

        ArgumentCaptor<UnresolvedPayment> captor = ArgumentCaptor.forClass(UnresolvedPayment.class);
        verify(unresolvedPaymentRepository, times(2)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(captor.getAllValues().get(0).getResolutionNote()).isEqualTo("SUBSCRIPTION_INVALID_STATE");
        assertThat(captor.getAllValues().get(1).getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
    }

    @Test
    @DisplayName("unknown-order MongoDB persistence failure throws 503 so Razorpay retries")
    void handleWebhook_paymentCaptured_unknownOrderPersistFailure_throws503() throws Exception {
        String payload = createPayload("payment.captured", "order_dbfail", "pay_dbfail", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        when(subscriptionRepository.findByRazorpayOrderId("order_dbfail")).thenReturn(Optional.empty());
        when(unresolvedPaymentRepository.save(any(UnresolvedPayment.class)))
                .thenThrow(new DataAccessResourceFailureException("Mongo unreachable"));

        assertThatThrownBy(() -> webhookService.handleWebhook(payload, signature))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verify(subscriptionService, never()).activateSubscription(any(), any(), any());
        assertThat(meterRegistry.counter("payment.unresolved.persist_failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("payment.failed marks subscription as FAILED")
    void handleWebhook_paymentFailed_marksFailed() throws Exception {
        String payload = createPayload("payment.failed", "order_fail_123", "pay_failed", "Insufficient balance");
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        Subscription subscription = Subscription.builder()
                .societyId("soc-fail-1")
                .razorpayOrderId("order_fail_123")
                .paymentStatus(PaymentStatus.PENDING)
                .build();

        when(subscriptionRepository.findByRazorpayOrderId("order_fail_123"))
                .thenReturn(Optional.of(subscription));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        verify(subscriptionService).markPaymentFailed(subscription, "Insufficient balance");
        verify(subscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("payment.failed does not overwrite already SUCCESS subscription")
    void handleWebhook_paymentFailed_alreadySuccess_doesNotOverwrite() throws Exception {
        String payload = createPayload("payment.failed", "order_already_success", "pay_failed", "Late failure");
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        Subscription subscription = Subscription.builder()
                .societyId("soc-ok-1")
                .razorpayOrderId("order_already_success")
                .paymentStatus(PaymentStatus.SUCCESS)
                .build();

        when(subscriptionRepository.findByRazorpayOrderId("order_already_success"))
                .thenReturn(Optional.of(subscription));

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
        assertThat(subscription.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(subscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("unhandled event returns true without error")
    void handleWebhook_unhandledEvent_returnsTrue() throws Exception {
        JSONObject body = new JSONObject();
        body.put("event", "refund.processed");
        String payload = body.toString();
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);

        boolean handled = webhookService.handleWebhook(payload, signature);

        assertThat(handled).isTrue();
    }

    @Test
    @DisplayName("payment.captured rejects amount mismatch (e.g., rupees vs paise)")
    void handleWebhook_paymentCaptured_amountMismatch_rejected() throws Exception {
        String payload = createPayload("payment.captured", "order_amt_1", "pay_amt_1", 4999L, "INR", "captured", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);
        Subscription sub = Subscription.builder()
                .societyId("soc-1").razorpayOrderId("order_amt_1").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_amt_1")).thenReturn(Optional.of(sub));

        assertThat(webhookService.handleWebhook(payload, signature)).isFalse();
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("payment.captured rejects negative, zero, fractional, string, boolean, non-finite, and out-of-range amounts")
    void handleWebhook_paymentCaptured_invalidNumericAmounts_rejected() throws Exception {
        String[] badAmounts = {
                "-499900",
                "0",
                "499900.5",
                "\"499900\"",
                "true",
                "null",
                "99999999999999999999999999999",
                "1e308",
                "NaN",
                "Infinity"
        };
        for (String bad : badAmounts) {
            String raw = "{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{"
                    + "\"id\":\"pay_bad\",\"order_id\":\"order_bad\",\"amount\":" + bad
                    + ",\"currency\":\"INR\",\"status\":\"captured\"}}}}";
            assertThat(webhookService.handleWebhook(raw, Utils.getHash(raw, WEBHOOK_SECRET)))
                    .as("Expected webhook amount %s to be rejected", bad)
                    .isFalse();
        }
        verifyNoInteractions(subscriptionRepository);
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("payment.captured rejects zero-amount persisted subscription even if webhook sends matching 499900")
    void handleWebhook_paymentCaptured_zeroPersistedAmount_rejected() throws Exception {
        String payload = createPayload("payment.captured", "order_zero_db", "pay_z", 499900L, "INR", "captured", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);
        Subscription sub = Subscription.builder()
                .societyId("soc-1").razorpayOrderId("order_zero_db").amount(0L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_zero_db")).thenReturn(Optional.of(sub));

        assertThat(webhookService.handleWebhook(payload, signature)).isFalse();
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("payment.captured keeps historical BASIC subscription amount validation working")
    void handleWebhook_paymentCaptured_historicalLegacySubscription_succeeds() throws Exception {
        String payload = createPayload("payment.captured", "order_legacy_wh", "pay_legacy_wh", 99900L, "INR",
                "captured", null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);
        Subscription legacy = Subscription.builder()
                .societyId("soc-legacy").razorpayOrderId("order_legacy_wh").amount(99900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_legacy_wh")).thenReturn(Optional.of(legacy));

        assertThat(webhookService.handleWebhook(payload, signature)).isTrue();
        verify(subscriptionService).activateSubscription(legacy, "pay_legacy_wh", "verified-via-webhook");
    }

    @Test
    @DisplayName("payment.captured rejects currency mismatch")
    void handleWebhook_paymentCaptured_currencyMismatch_rejected() throws Exception {
        String payload = createPayload("payment.captured", "order_cur_1", "pay_cur_1", 499900L, "USD", "captured",
                null);
        String signature = Utils.getHash(payload, WEBHOOK_SECRET);
        Subscription sub = Subscription.builder()
                .societyId("soc-1").razorpayOrderId("order_cur_1").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_cur_1")).thenReturn(Optional.of(sub));

        assertThat(webhookService.handleWebhook(payload, signature)).isFalse();
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("payment.captured rejects missing payment ID, non-captured status, order mismatch, and missing societyId")
    void handleWebhook_paymentCaptured_invalidPaymentOrTenant_rejected() throws Exception {
        // Missing payment ID
        String noPayId = createPayload("payment.captured", "order_np", "  ", 499900L, "INR", "captured", null);
        assertThat(webhookService.handleWebhook(noPayId, Utils.getHash(noPayId, WEBHOOK_SECRET))).isFalse();

        // Non-captured status
        String authOnly = createPayload("payment.captured", "order_st", "pay_1", 499900L, "INR", "authorized", null);
        assertThat(webhookService.handleWebhook(authOnly, Utils.getHash(authOnly, WEBHOOK_SECRET))).isFalse();

        // Order ID mismatch against persisted subscription
        String orderPayload = createPayload("payment.captured", "order_req", "pay_1", 499900L, "INR", "captured", null);
        Subscription mismatched = Subscription.builder()
                .societyId("soc-1").razorpayOrderId("order_other").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_req")).thenReturn(Optional.of(mismatched));
        assertThat(webhookService.handleWebhook(orderPayload, Utils.getHash(orderPayload, WEBHOOK_SECRET))).isFalse();

        // Missing societyId on persisted subscription
        String noSocPayload = createPayload("payment.captured", "order_nosoc", "pay_2", 499900L, "INR", "captured",
                null);
        Subscription noSocSub = Subscription.builder()
                .societyId(null).razorpayOrderId("order_nosoc").amount(499900L).currency("INR")
                .paymentStatus(PaymentStatus.PENDING).build();
        when(subscriptionRepository.findByRazorpayOrderId("order_nosoc")).thenReturn(Optional.of(noSocSub));
        assertThat(webhookService.handleWebhook(noSocPayload, Utils.getHash(noSocPayload, WEBHOOK_SECRET))).isFalse();

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("malformed JSON or missing required webhook fields returns false (HTTP 400) with no DB access")
    void handleWebhook_malformedOrMissingFields_rejectedSafely() throws Exception {
        String malformed = "{not-json";
        assertThat(webhookService.handleWebhook(malformed, Utils.getHash(malformed, WEBHOOK_SECRET))).isFalse();

        String missingEntity = "{\"event\":\"payment.captured\",\"payload\":{}}";
        assertThat(webhookService.handleWebhook(missingEntity, Utils.getHash(missingEntity, WEBHOOK_SECRET))).isFalse();

        String missingAmount = createPayload("payment.captured", "order_noamt", "pay_1", null, "INR", "captured", null);
        assertThat(webhookService.handleWebhook(missingAmount, Utils.getHash(missingAmount, WEBHOOK_SECRET))).isFalse();

        verifyNoInteractions(subscriptionRepository);
        verifyNoInteractions(subscriptionService);
    }
}
