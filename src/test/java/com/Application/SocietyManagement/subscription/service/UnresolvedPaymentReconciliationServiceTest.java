package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.core.exception.GlobalExceptionHandler;
import com.Application.SocietyManagement.core.tenant.MultiTenantMongoTemplate;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import com.Application.SocietyManagement.subscription.controller.UnresolvedPaymentAdminController;
import com.Application.SocietyManagement.subscription.controller.WebhookController;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.Application.SocietyManagement.subscription.repository.UnresolvedPaymentRepository;
import com.mongodb.client.result.UpdateResult;
import com.razorpay.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.DefaultDbRefResolver;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("UnresolvedPaymentReconciliation & Webhook Recovery (Unit)")
class UnresolvedPaymentReconciliationServiceTest {

    private static final String WEBHOOK_SECRET = "whsec_test_secret_123";
    private static final Instant T0 = Instant.parse("2026-12-30T10:00:00Z");

    private InMemoryLeaseMongoSupport leaseStore;
    private MongoTemplate mongoTemplate;
    private SubscriptionRepository subscriptionRepository;
    private SubscriptionService subscriptionService;
    private RazorpayPaymentFetcher razorpayPaymentFetcher;
    private SimpleMeterRegistry meterRegistry;
    private UnresolvedPaymentReconciliationService reconciliationService;

    @BeforeEach
    void setUp() {
        leaseStore = new InMemoryLeaseMongoSupport();
        mongoTemplate = leaseStore.createMockMongoTemplate();
        subscriptionRepository = mock(SubscriptionRepository.class);
        subscriptionService = mock(SubscriptionService.class);
        razorpayPaymentFetcher = mock(RazorpayPaymentFetcher.class);
        meterRegistry = new SimpleMeterRegistry();

        reconciliationService = new UnresolvedPaymentReconciliationService(
                mongoTemplate, subscriptionRepository, subscriptionService, razorpayPaymentFetcher);
        reconciliationService.setMeterRegistry(meterRegistry);
        reconciliationService.setClock(Clock.fixed(T0, ZoneOffset.UTC));
        reconciliationService.configure(3, 180, 20, 60, 3600);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private UnresolvedPayment seedUnresolved(
            String id, String orderId, String paymentId, long amount, String currency, Instant nextAttemptAt) {
        UnresolvedPayment record = UnresolvedPayment.builder()
                .razorpayOrderId(orderId)
                .razorpayPaymentId(paymentId)
                .eventType("payment.captured")
                .amountPaise(amount)
                .currency(currency)
                .paymentStatus("captured")
                .status(UnresolvedPaymentStatus.UNRESOLVED)
                .attemptCount(0)
                .nextAttemptAt(nextAttemptAt)
                .build();
        record.setId(id);
        record.setCreatedAt(nextAttemptAt);
        leaseStore.records.put(id, record);
        return record;
    }

    private Subscription pendingSubscription(String id, String societyId, String orderId, long amount) {
        Subscription sub = Subscription.builder()
                .societyId(societyId)
                .plan(SubscriptionPlan.STANDARD)
                .razorpayOrderId(orderId)
                .amount(amount)
                .currency("INR")
                .paymentStatus(PaymentStatus.PENDING)
                .build();
        sub.setId(id);
        return sub;
    }

    private RazorpayPaymentFetchResult razorpayPayment(
            String paymentId, String orderId, long amount, String currency, String status,
            Long amountRefunded, String refundStatus) throws Exception {
        JSONObject json = new JSONObject()
                .put("id", paymentId)
                .put("order_id", orderId)
                .put("amount", amount)
                .put("currency", currency)
                .put("status", status)
                .put("notes", new JSONObject().put("societyId", "untrusted-attacker-soc"));
        if (amountRefunded != null) {
            json.put("amount_refunded", amountRefunded);
        }
        if (refundStatus != null) {
            json.put("refund_status", refundStatus);
        }
        return RazorpayPaymentFetchResult.success(json);
    }

    private String webhookPayload(String orderId, String paymentId) throws Exception {
        return new JSONObject()
                .put("event", "payment.captured")
                .put("payload", new JSONObject().put("payment", new JSONObject().put("entity",
                        new JSONObject()
                                .put("id", paymentId)
                                .put("order_id", orderId)
                                .put("amount", 499900L)
                                .put("currency", "INR")
                                .put("status", "captured"))))
                .toString();
    }

    @Test
    @DisplayName("WebhookController returns 200 on persisted unknown order, 503 on DB failure, 400 on invalid signature")
    void webhookController_httpStatusContracts() throws Exception {
        SubscriptionRepository subRepo = mock(SubscriptionRepository.class);
        SubscriptionService subSvc = mock(SubscriptionService.class);
        UnresolvedPaymentRepository unresolvedRepo = mock(UnresolvedPaymentRepository.class);
        WebhookService webhookService = new WebhookService(subRepo, subSvc, unresolvedRepo);
        ReflectionTestUtils.setField(webhookService, "webhookSecret", WEBHOOK_SECRET);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WebhookController(webhookService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        String payload = webhookPayload("order_http_1", "pay_http_1");
        String sig = Utils.getHash(payload, WEBHOOK_SECRET);
        when(subRepo.findByRazorpayOrderId("order_http_1")).thenReturn(Optional.empty());
        when(unresolvedRepo.save(any(UnresolvedPayment.class))).thenAnswer(inv -> inv.getArgument(0));

        mockMvc.perform(post("/api/v1/webhooks/razorpay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", sig)
                        .content(payload))
                .andExpect(status().isOk());

        when(unresolvedRepo.save(any(UnresolvedPayment.class)))
                .thenThrow(new DataAccessResourceFailureException("Mongo down"));
        mockMvc.perform(post("/api/v1/webhooks/razorpay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", sig)
                        .content(payload))
                .andExpect(status().isServiceUnavailable());

        clearInvocations(unresolvedRepo);
        mockMvc.perform(post("/api/v1/webhooks/razorpay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", "bad_signature")
                        .content(payload))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(unresolvedRepo);
    }

    @Test
    @DisplayName("UnresolvedPayment declares unique compound index and scheduler indexes")
    void unresolvedPayment_declaresRequiredIndexes() {
        MongoCustomConversions conversions = new MongoCustomConversions(List.of());
        MongoMappingContext context = new MongoMappingContext();
        context.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        context.setInitialEntitySet(java.util.Set.of(UnresolvedPayment.class));
        context.afterPropertiesSet();

        List<IndexDefinition> indexes = new ArrayList<>();
        new MongoPersistentEntityIndexResolver(context).resolveIndexFor(UnresolvedPayment.class)
                .forEach(indexes::add);

        assertThat(indexes).anySatisfy(idx -> {
            assertThat(idx.getIndexKeys()).isEqualTo(
                    new Document("razorpayOrderId", 1).append("razorpayPaymentId", 1));
            assertThat(idx.getIndexOptions().getBoolean("unique")).isTrue();
            assertThat(idx.getIndexOptions().getString("name")).isEqualTo("unresolved_order_payment_unique_idx");
        });
        assertThat(indexes).anySatisfy(idx -> assertThat(idx.getIndexOptions().getString("name"))
                .isEqualTo("unresolved_status_next_attempt_idx"));
        assertThat(indexes).anySatisfy(idx -> assertThat(idx.getIndexOptions().getString("name"))
                .isEqualTo("unresolved_status_lock_idx"));
    }

    @Test
    @DisplayName("Tenant users are blocked from findAll, exactCount, and estimatedCount on unresolved_payments")
    void tenantUser_cannotAccessUnresolvedPaymentsOrCountBypasses() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        when(factory.getExceptionTranslator())
                .thenReturn(mock(org.springframework.dao.support.PersistenceExceptionTranslator.class));
        MongoCustomConversions conversions = new MongoCustomConversions(List.of());
        MongoMappingContext mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.setInitialEntitySet(java.util.Set.of(UnresolvedPayment.class));
        mappingContext.afterPropertiesSet();
        MappingMongoConverter converter = new MappingMongoConverter(
                new DefaultDbRefResolver(factory), mappingContext);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();
        MultiTenantMongoTemplate tenantTemplate = new MultiTenantMongoTemplate(factory, converter);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin@tenant.test", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        TenantContext.setSocietyId("soc-tenant-1");

        assertThatThrownBy(() -> tenantTemplate.findAll(UnresolvedPayment.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tenantTemplate.exactCount(new Query(), UnresolvedPayment.class, "unresolved_payments"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tenantTemplate.estimatedCount("unresolved_payments"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tenantTemplate.estimatedCount("complaints"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Valid subscription activates once, clears leaseToken, and skips on repeats")
    void reconciliation_validSubscription_activatesOnce() throws Exception {
        UnresolvedPayment record = seedUnresolved("u1", "order_rec_1", "pay_rec_1", 499900L, "INR", T0);
        Subscription sub = pendingSubscription("sub-1", "soc-1", "order_rec_1", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_rec_1")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_rec_1"))
                .thenReturn(razorpayPayment("pay_rec_1", "order_rec_1", 499900L, "INR", "captured", 0L, null));
        when(subscriptionService.activateSubscription(sub, "pay_rec_1", "reconciled-via-scheduler"))
                .thenReturn(SubscriptionService.ActivationStatus.ACTIVATED);

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(reconciliationService.reconcilePendingBatch()).isZero();
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
        assertThat(record.getLeaseToken()).isNull();
        assertThat(record.getLockedUntil()).isNull();
        assertThat(meterRegistry.counter("payment.unresolved.resolved", "reason", "ACTIVATED").count()).isEqualTo(1.0);
        verify(subscriptionService, times(1)).activateSubscription(sub, "pay_rec_1", "reconciled-via-scheduler");
    }

    @Test
    @DisplayName("Operational failures exhaust into RETRY_EXHAUSTED preserving known subscription/society IDs")
    void reconciliation_razorpayFetchExhaustion_preservesIdsAndMovesToRetryExhausted() throws Exception {
        UnresolvedPayment record = seedUnresolved("u-rzp", "order_rzp", "pay_rzp", 499900L, "INR", T0);
        Subscription sub = pendingSubscription("sub-rzp", "soc-rzp", "order_rzp", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_rzp")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_rzp"))
                .thenReturn(RazorpayPaymentFetchResult.transientFailure("RAZORPAY_TIMEOUT", "timeout"));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(record.getResolvedSubscriptionId()).isEqualTo("sub-rzp");
        assertThat(record.getResolvedSocietyId()).isEqualTo("soc-rzp");

        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(61), ZoneOffset.UTC));
        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);

        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(200), ZoneOffset.UTC));
        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.RETRY_EXHAUSTED);
        assertThat(record.getResolvedSubscriptionId()).isEqualTo("sub-rzp");
        assertThat(record.getResolvedSocietyId()).isEqualTo("soc-rzp");
        assertThat(record.getResolutionNote()).isEqualTo("RAZORPAY_TIMEOUT");
        assertThat(meterRegistry.counter("payment.unresolved.retry_exhausted", "reason", "RAZORPAY_TIMEOUT").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("401/403 auth failures retry to RETRY_EXHAUSTED while 404 moves straight to MANUAL_REVIEW")
    void reconciliation_authFailureRetries_and404MovesToManualReview() {
        UnresolvedPayment authRec = seedUnresolved("u-auth", "order_auth", "pay_auth", 499900L, "INR", T0);
        Subscription subAuth = pendingSubscription("sub-auth", "soc-auth", "order_auth", 499900L);
        UnresolvedPayment missingRec = seedUnresolved("u-404", "order_404", "pay_404", 499900L, "INR", T0);
        Subscription sub404 = pendingSubscription("sub-404", "soc-404", "order_404", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_auth")).thenReturn(Optional.of(subAuth));
        when(subscriptionRepository.findByRazorpayOrderId("order_404")).thenReturn(Optional.of(sub404));
        when(razorpayPaymentFetcher.fetchPayment("pay_auth"))
                .thenReturn(RazorpayPaymentFetchResult.transientFailure("RAZORPAY_AUTH_FAILURE", "HTTP 401"));
        when(razorpayPaymentFetcher.fetchPayment("pay_404"))
                .thenReturn(RazorpayPaymentFetchResult.permanentFailure("RAZORPAY_PAYMENT_NOT_FOUND", "HTTP 404"));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(2);
        assertThat(authRec.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(authRec.getResolutionNote()).isEqualTo("RAZORPAY_AUTH_FAILURE");
        assertThat(missingRec.getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(missingRec.getResolutionNote()).isEqualTo("RAZORPAY_PAYMENT_NOT_FOUND");
        assertThat(meterRegistry.counter("payment.unresolved.manual_review", "reason", "RAZORPAY_PAYMENT_NOT_FOUND").count())
                .isEqualTo(1.0);
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("HTTP 408 upstream timeout retries with backoff instead of entering MANUAL_REVIEW")
    void reconciliation_http408Timeout_retriesAndDoesNotEnterManualReview() {
        UnresolvedPayment record = seedUnresolved("u-408", "order_408", "pay_408", 499900L, "INR", T0);
        Subscription sub = pendingSubscription("sub-408", "soc-408", "order_408", 499900L);
        when(subscriptionRepository.findByRazorpayOrderId("order_408")).thenReturn(Optional.of(sub));

        java.net.http.HttpClient httpClient = mock(java.net.http.HttpClient.class);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<String> resp408 = mock(java.net.http.HttpResponse.class);
        when(resp408.statusCode()).thenReturn(408);
        when(resp408.body()).thenReturn("{}");
        when(httpClient.sendAsync(any(java.net.http.HttpRequest.class), any(java.net.http.HttpResponse.BodyHandler.class)))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(resp408));

        HttpRazorpayPaymentFetcher realFetcher = new HttpRazorpayPaymentFetcher(
                httpClient, "https://api.razorpay.com/v1", "rzp_test_id", "rzp_test_secret",
                java.time.Duration.ofSeconds(5), 1024);
        UnresolvedPaymentReconciliationService svc = new UnresolvedPaymentReconciliationService(
                mongoTemplate, subscriptionRepository, subscriptionService, realFetcher);
        svc.setMeterRegistry(meterRegistry);
        svc.setClock(Clock.fixed(T0, ZoneOffset.UTC));
        svc.configure(3, 180, 20, 60, 3600);

        assertThat(svc.reconcilePendingBatch()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(record.getResolutionNote()).isEqualTo("RAZORPAY_TIMEOUT");
        assertThat(record.getNextAttemptAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(meterRegistry.counter("payment.unresolved.retry_scheduled", "reason", "RAZORPAY_TIMEOUT").count())
                .isEqualTo(1.0);
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("requeueRetryExhausted strips CR/LF/control chars, caps length, and prevents forged log lines")
    void requeueRetryExhausted_sanitizesAuditFieldsAndLogs(CapturedOutput output) {
        UnresolvedPayment exhausted = seedUnresolved("u-san", "order_san", "pay_san", 499900L, "INR", null);
        exhausted.setStatus(UnresolvedPaymentStatus.RETRY_EXHAUSTED);
        exhausted.setAttemptCount(3);

        String injectedReason = "Recovered\r\nINFO forged=true\t\u0007" + "x".repeat(250);
        String injectedOperator = "admin@civiclink.in\r\nfake=1\u0000";

        UnresolvedPayment updated = reconciliationService.requeueRetryExhausted(
                "u-san", injectedOperator, injectedReason);

        assertThat(updated.getRequeueReason())
                .hasSize(200)
                .doesNotContain("\r", "\n", "\t", "\u0007")
                .startsWith("Recovered INFO forged=true ");
        assertThat(updated.getRequeuedBy())
                .doesNotContain("\r", "\n", "\u0000")
                .isEqualTo("admin@civiclink.in fake=1");
        assertThat(output.getOut())
                .contains("AUDIT unresolved_payment_requeued id=u-san")
                .doesNotContain("\nINFO forged=true")
                .doesNotContain("\nfake=1");

        // Blank inputs fall back safely
        exhausted.setStatus(UnresolvedPaymentStatus.RETRY_EXHAUSTED);
        UnresolvedPayment fallback = reconciliationService.requeueRetryExhausted("u-san", " \r\n\t ", "\u0007\n ");
        assertThat(fallback.getRequeuedBy()).isEqualTo("unknown-admin");
        assertThat(fallback.getRequeueReason()).isEqualTo("Manual operator requeue");
    }

    @Test
    @DisplayName("Lease stolen during slow fetch returns LEASE_LOST without overwriting new owner or emitting terminal metric")
    void reconciliation_leaseLostDuringSlowFetch_fencesStaleWorker() throws Exception {
        UnresolvedPayment record = seedUnresolved("u-slow", "order_slow", "pay_slow", 499900L, "INR", T0);
        UnresolvedPayment claimed = reconciliationService.claimNextEligible();
        Subscription sub = pendingSubscription("sub-slow", "soc-slow", "order_slow", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_slow")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_slow")).thenAnswer(inv -> {
            record.setLeaseToken("replacement-owner-token");
            record.setLockedUntil(T0.plusSeconds(500));
            return razorpayPayment("pay_slow", "order_slow", 499900L, "INR", "captured", 0L, null);
        });
        when(subscriptionService.activateSubscription(sub, "pay_slow", "reconciled-via-scheduler"))
                .thenReturn(SubscriptionService.ActivationStatus.ACTIVATED);

        UnresolvedPaymentReconciliationService.ReconciliationOutcome outcome =
                reconciliationService.processClaimedRecord(claimed);

        assertThat(outcome).isEqualTo(UnresolvedPaymentReconciliationService.ReconciliationOutcome.LEASE_LOST);
        assertThat(record.getLeaseToken()).isEqualTo("replacement-owner-token");
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.RECONCILING);
        assertThat(meterRegistry.counter("payment.unresolved.lease_lost", "transition", "RESOLVED").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("payment.unresolved.resolved", "reason", "ACTIVATED").count()).isZero();
    }

    @Test
    @DisplayName("Partial and full refunds move record to MANUAL_REVIEW without activating")
    void reconciliation_partialAndFullRefund_movedToManualReview() throws Exception {
        UnresolvedPayment partial = seedUnresolved("u-part", "order_part", "pay_part", 499900L, "INR", T0);
        Subscription subPart = pendingSubscription("sub-part", "soc-part", "order_part", 499900L);

        UnresolvedPayment full = seedUnresolved("u-full", "order_full", "pay_full", 499900L, "INR", T0);
        Subscription subFull = pendingSubscription("sub-full", "soc-full", "order_full", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_part")).thenReturn(Optional.of(subPart));
        when(subscriptionRepository.findByRazorpayOrderId("order_full")).thenReturn(Optional.of(subFull));
        when(razorpayPaymentFetcher.fetchPayment("pay_part"))
                .thenReturn(razorpayPayment("pay_part", "order_part", 499900L, "INR", "captured", 10000L, "partial"));
        when(razorpayPaymentFetcher.fetchPayment("pay_full"))
                .thenReturn(razorpayPayment("pay_full", "order_full", 499900L, "INR", "captured", 0L, "full"));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(2);
        assertThat(partial.getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(partial.getResolutionNote()).isEqualTo("RAZORPAY_PAYMENT_REFUNDED");
        assertThat(full.getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(full.getResolutionNote()).isEqualTo("RAZORPAY_PAYMENT_REFUNDED");
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("Transient DB read error after ALREADY_ACTIVATED retries instead of falsely marking MANUAL_REVIEW")
    void reconciliation_transientReadAfterAlreadyActivated_retriesSafely() throws Exception {
        UnresolvedPayment record = seedUnresolved("u-read", "order_read", "pay_read", 499900L, "INR", T0);
        Subscription sub = pendingSubscription("sub-read", "soc-read", "order_read", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_read")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_read"))
                .thenReturn(razorpayPayment("pay_read", "order_read", 499900L, "INR", "captured", 0L, null));
        when(subscriptionService.activateSubscription(sub, "pay_read", "reconciled-via-scheduler"))
                .thenReturn(SubscriptionService.ActivationStatus.ALREADY_ACTIVATED);
        when(subscriptionRepository.findById("sub-read"))
                .thenThrow(new DataAccessResourceFailureException("temporary read hiccup"));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(record.getResolutionNote()).isEqualTo("SUBSCRIPTION_READ_FAILED");
        assertThat(meterRegistry.counter("payment.unresolved.manual_review", "reason", "DIFFERENT_PAYMENT_ALREADY_ACTIVATED").count())
                .isZero();
    }

    @Test
    @DisplayName("Lease loss returns LEASE_LOST and suppresses terminal metrics")
    void reconciliation_leaseLost_suppressesMetricsAndReturnsLeaseLost() throws Exception {
        UnresolvedPayment record = seedUnresolved("u-lease", "order_lease", "pay_lease", 499900L, "INR", T0);
        UnresolvedPayment claimed = reconciliationService.claimNextEligible();
        assertThat(claimed).isNotNull();

        // Simulate Worker B reclaiming the lease before Worker A finishes.
        record.setLeaseToken("worker-b-token");
        record.setLockedUntil(T0.plusSeconds(400));

        Subscription sub = pendingSubscription("sub-lease", "soc-lease", "order_lease", 499900L);
        when(subscriptionRepository.findByRazorpayOrderId("order_lease")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_lease"))
                .thenReturn(razorpayPayment("pay_lease", "order_lease", 499900L, "INR", "captured", 0L, null));
        when(subscriptionService.activateSubscription(sub, "pay_lease", "reconciled-via-scheduler"))
                .thenReturn(SubscriptionService.ActivationStatus.ACTIVATED);

        UnresolvedPaymentReconciliationService.ReconciliationOutcome outcome =
                reconciliationService.processClaimedRecord(claimed);

        assertThat(outcome).isEqualTo(UnresolvedPaymentReconciliationService.ReconciliationOutcome.LEASE_LOST);
        assertThat(record.getLeaseToken()).isEqualTo("worker-b-token");
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.RECONCILING);
        assertThat(meterRegistry.counter("payment.unresolved.lease_lost", "transition", "RESOLVED").count()).isEqualTo(1.0);
        assertThat(meterRegistry.counter("payment.unresolved.resolved", "reason", "ACTIVATED").count()).isZero();
    }

    @Test
    @DisplayName("Deterministic sort claims oldest due record first; per-record error does not abort batch")
    void reconciliation_oldestClaimedFirst_andPerRecordErrorIsolated() throws Exception {
        UnresolvedPayment newer = seedUnresolved("u-new", "order_new", "pay_new", 499900L, "INR", T0.minusSeconds(10));
        UnresolvedPayment older = seedUnresolved("u-old", "order_old", "pay_old", 499900L, "INR", T0.minusSeconds(300));

        UnresolvedPayment firstClaimed = reconciliationService.claimNextEligible();
        assertThat(firstClaimed.getId()).isEqualTo("u-old");
        // Release older back to RESOLVED so batch test can check error isolation
        older.setStatus(UnresolvedPaymentStatus.UNRESOLVED);
        older.setNextAttemptAt(T0.minusSeconds(300));
        older.setLeaseToken(null);
        older.setLockedUntil(null);

        when(subscriptionRepository.findByRazorpayOrderId("order_old"))
                .thenThrow(new RuntimeException("boom-on-old"));
        Subscription subNew = pendingSubscription("sub-new", "soc-new", "order_new", 499900L);
        when(subscriptionRepository.findByRazorpayOrderId("order_new")).thenReturn(Optional.of(subNew));
        when(razorpayPaymentFetcher.fetchPayment("pay_new"))
                .thenReturn(razorpayPayment("pay_new", "order_new", 499900L, "INR", "captured", 0L, null));
        when(subscriptionService.activateSubscription(subNew, "pay_new", "reconciled-via-scheduler"))
                .thenReturn(SubscriptionService.ActivationStatus.ACTIVATED);

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(2);
        assertThat(older.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(newer.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
    }

    @Test
    @DisplayName("computeBackoffSeconds is overflow-safe under extreme configuration")
    void computeBackoffSeconds_overflowSafe() {
        reconciliationService.configure(10, 180, 20, Long.MAX_VALUE / 4, Long.MAX_VALUE / 2);
        assertThat(reconciliationService.computeBackoffSeconds(25)).isEqualTo(Long.MAX_VALUE / 2);

        reconciliationService.configure(10, 180, 20, 60, 3600);
        assertThat(reconciliationService.computeBackoffSeconds(1)).isEqualTo(60);
        assertThat(reconciliationService.computeBackoffSeconds(2)).isEqualTo(120);
        assertThat(reconciliationService.computeBackoffSeconds(50)).isEqualTo(3600);
    }

    @Test
    @DisplayName("UnresolvedPaymentAdminController requeues RETRY_EXHAUSTED and rejects MANUAL_REVIEW with 409")
    void adminController_requeuePolicies() throws Exception {
        UnresolvedPayment exhausted = seedUnresolved("u-ex", "order_ex", "pay_ex", 499900L, "INR", null);
        exhausted.setStatus(UnresolvedPaymentStatus.RETRY_EXHAUSTED);
        exhausted.setAttemptCount(10);

        UnresolvedPayment manual = seedUnresolved("u-man", "order_man", "pay_man", 499900L, "INR", null);
        manual.setStatus(UnresolvedPaymentStatus.MANUAL_REVIEW);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new UnresolvedPaymentAdminController(reconciliationService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get("/api/v1/platform/unresolved-payments").param("status", "RETRY_EXHAUSTED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("u-ex"));

        mockMvc.perform(post("/api/v1/platform/unresolved-payments/u-ex/requeue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .principal(new UsernamePasswordAuthenticationToken("ops@civiclink.in", "n/a"))
                        .content("{\"reason\":\"Razorpay outage resolved\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNRESOLVED"))
                .andExpect(jsonPath("$.attemptCount").value(0))
                .andExpect(jsonPath("$.requeuedBy").value("ops@civiclink.in"));

        mockMvc.perform(post("/api/v1/platform/unresolved-payments/u-man/requeue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"try anyway\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/v1/platform/unresolved-payments/missing-id/requeue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("Concurrent reconciliation claims strictly once across 4 threads")
    void reconciliation_concurrentClaims_activateOnce() throws Exception {
        UnresolvedPayment record = seedUnresolved("u-conc", "order_conc", "pay_conc", 499900L, "INR", T0);
        Subscription sub = pendingSubscription("sub-conc", "soc-conc", "order_conc", 499900L);

        when(subscriptionRepository.findByRazorpayOrderId("order_conc")).thenReturn(Optional.of(sub));
        when(razorpayPaymentFetcher.fetchPayment("pay_conc"))
                .thenReturn(razorpayPayment("pay_conc", "order_conc", 499900L, "INR", "captured", 0L, null));
        AtomicInteger activations = new AtomicInteger();
        when(subscriptionService.activateSubscription(sub, "pay_conc", "reconciled-via-scheduler"))
                .thenAnswer(inv -> {
                    activations.incrementAndGet();
                    Thread.sleep(40);
                    return SubscriptionService.ActivationStatus.ACTIVATED;
                });

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return reconciliationService.reconcilePendingBatch();
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> f : futures) {
                total += f.get(5, TimeUnit.SECONDS);
            }
            assertThat(total).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(activations.get()).isEqualTo(1);
        assertThat(record.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
    }

    private static class InMemoryLeaseMongoSupport {
        final Map<String, UnresolvedPayment> records = new ConcurrentHashMap<>();

        synchronized MongoTemplate createMockMongoTemplate() {
            MongoTemplate mock = mock(MongoTemplate.class);
            when(mock.findAndModify(
                    any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(UnresolvedPayment.class)))
                    .thenAnswer(inv -> atomicFindAndModify(inv.getArgument(0), inv.getArgument(1)));
            when(mock.updateFirst(any(Query.class), any(Update.class), eq(UnresolvedPayment.class)))
                    .thenAnswer(inv -> atomicUpdate(inv.getArgument(0), inv.getArgument(1)));
            when(mock.findById(any(), eq(UnresolvedPayment.class)))
                    .thenAnswer(inv -> records.get(inv.getArgument(0)));
            when(mock.find(any(Query.class), eq(UnresolvedPayment.class)))
                    .thenAnswer(inv -> list(inv.getArgument(0)));
            return mock;
        }

        private synchronized List<UnresolvedPayment> list(Query query) {
            Document q = query.getQueryObject();
            UnresolvedPaymentStatus status = (UnresolvedPaymentStatus) q.get("status");
            return records.values().stream()
                    .filter(r -> status == null || r.getStatus() == status)
                    .toList();
        }

        private synchronized UnresolvedPayment atomicFindAndModify(Query query, Update update) {
            Document q = query.getQueryObject();
            Document setDoc = update.getUpdateObject().get("$set", Document.class);
            Object targetStatus = q.get("status");
            if (targetStatus == UnresolvedPaymentStatus.RETRY_EXHAUSTED) {
                UnresolvedPayment rec = records.get(q.getString("_id"));
                if (rec == null || rec.getStatus() != UnresolvedPaymentStatus.RETRY_EXHAUSTED || rec.isConflictDetected()) {
                    return null;
                }
                applySetAndUnset(rec, update.getUpdateObject());
                rec.setAttemptCount(0);
                return copyOf(rec);
            }

            Instant now = (Instant) setDoc.get("lastAttemptAt");
            List<UnresolvedPayment> candidates;
            if (targetStatus == UnresolvedPaymentStatus.RECONCILING) {
                candidates = records.values().stream()
                        .filter(r -> r.getStatus() == UnresolvedPaymentStatus.RECONCILING
                                && r.getLockedUntil() != null && !r.getLockedUntil().isAfter(now))
                        .sorted(Comparator.comparing(UnresolvedPayment::getLockedUntil))
                        .toList();
            } else {
                candidates = records.values().stream()
                        .filter(r -> r.getStatus() == UnresolvedPaymentStatus.UNRESOLVED
                                && r.getNextAttemptAt() != null && !r.getNextAttemptAt().isAfter(now))
                        .sorted(Comparator.comparing(UnresolvedPayment::getNextAttemptAt))
                        .toList();
            }
            if (candidates.isEmpty()) {
                return null;
            }
            UnresolvedPayment chosen = candidates.get(0);
            applySetAndUnset(chosen, update.getUpdateObject());
            chosen.setAttemptCount(chosen.getAttemptCount() + 1);
            return copyOf(chosen);
        }

        private synchronized UpdateResult atomicUpdate(Query query, Update update) {
            Document q = query.getQueryObject();
            UnresolvedPayment rec = records.get(q.getString("_id"));
            if (rec == null
                    || (q.containsKey("status") && !q.get("status").equals(rec.getStatus()))
                    || (q.containsKey("leaseToken") && !q.get("leaseToken").equals(rec.getLeaseToken()))
                    || (q.containsKey("lockedUntil") && !q.get("lockedUntil").equals(rec.getLockedUntil()))) {
                return UpdateResult.acknowledged(0L, 0L, null);
            }
            applySetAndUnset(rec, update.getUpdateObject());
            return UpdateResult.acknowledged(1L, 1L, null);
        }

        private void applySetAndUnset(UnresolvedPayment rec, Document u) {
            Document setDoc = u.get("$set", Document.class);
            if (setDoc != null) {
                if (setDoc.containsKey("status")) rec.setStatus((UnresolvedPaymentStatus) setDoc.get("status"));
                if (setDoc.containsKey("lockedUntil")) rec.setLockedUntil((Instant) setDoc.get("lockedUntil"));
                if (setDoc.containsKey("leaseToken")) rec.setLeaseToken((String) setDoc.get("leaseToken"));
                if (setDoc.containsKey("lastAttemptAt")) rec.setLastAttemptAt((Instant) setDoc.get("lastAttemptAt"));
                if (setDoc.containsKey("nextAttemptAt")) rec.setNextAttemptAt((Instant) setDoc.get("nextAttemptAt"));
                if (setDoc.containsKey("resolvedSubscriptionId")) rec.setResolvedSubscriptionId((String) setDoc.get("resolvedSubscriptionId"));
                if (setDoc.containsKey("resolvedSocietyId")) rec.setResolvedSocietyId((String) setDoc.get("resolvedSocietyId"));
                if (setDoc.containsKey("resolvedAt")) rec.setResolvedAt((Instant) setDoc.get("resolvedAt"));
                if (setDoc.containsKey("resolutionNote")) rec.setResolutionNote((String) setDoc.get("resolutionNote"));
                if (setDoc.containsKey("requeuedBy")) rec.setRequeuedBy((String) setDoc.get("requeuedBy"));
                if (setDoc.containsKey("requeuedAt")) rec.setRequeuedAt((Instant) setDoc.get("requeuedAt"));
                if (setDoc.containsKey("requeueReason")) rec.setRequeueReason((String) setDoc.get("requeueReason"));
            }
            Document unsetDoc = u.get("$unset", Document.class);
            if (unsetDoc != null) {
                if (unsetDoc.containsKey("lockedUntil")) rec.setLockedUntil(null);
                if (unsetDoc.containsKey("leaseToken")) rec.setLeaseToken(null);
                if (unsetDoc.containsKey("nextAttemptAt")) rec.setNextAttemptAt(null);
            }
        }

        private UnresolvedPayment copyOf(UnresolvedPayment src) {
            UnresolvedPayment copy = UnresolvedPayment.builder()
                    .razorpayOrderId(src.getRazorpayOrderId())
                    .razorpayPaymentId(src.getRazorpayPaymentId())
                    .eventType(src.getEventType())
                    .amountPaise(src.getAmountPaise())
                    .currency(src.getCurrency())
                    .paymentStatus(src.getPaymentStatus())
                    .status(src.getStatus())
                    .attemptCount(src.getAttemptCount())
                    .lastAttemptAt(src.getLastAttemptAt())
                    .nextAttemptAt(src.getNextAttemptAt())
                    .lockedUntil(src.getLockedUntil())
                    .leaseToken(src.getLeaseToken())
                    .resolvedSubscriptionId(src.getResolvedSubscriptionId())
                    .resolvedSocietyId(src.getResolvedSocietyId())
                    .resolvedAt(src.getResolvedAt())
                    .resolutionNote(src.getResolutionNote())
                    .conflictDetected(src.isConflictDetected())
                    .conflictDetails(src.getConflictDetails())
                    .requeuedBy(src.getRequeuedBy())
                    .requeuedAt(src.getRequeuedAt())
                    .requeueReason(src.getRequeueReason())
                    .build();
            copy.setId(src.getId());
            return copy;
        }
    }
}
