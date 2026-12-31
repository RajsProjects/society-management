package com.Application.SocietyManagement.subscription.service;

import com.Application.SocietyManagement.core.tenant.MultiTenantMongoTemplate;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.PaymentStatus;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.subscription.config.PlanPricingConfig;
import com.Application.SocietyManagement.subscription.dto.VerifyPaymentRequest;
import com.Application.SocietyManagement.subscription.entity.Subscription;
import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.Application.SocietyManagement.subscription.repository.UnresolvedPaymentRepository;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.razorpay.RazorpayClient;
import com.razorpay.Utils;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.convert.DefaultDbRefResolver;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Real MongoDB replica-set transaction, concurrency, and index integration tests
 * for Phase 2A atomic subscription activation.
 *
 * Enabled via MONGO_TX_IT_ENABLED=true (enforced with MongoDB 7 rs0 in GitHub Actions CI).
 */
@EnabledIfEnvironmentVariable(named = "MONGO_TX_IT_ENABLED", matches = "true")
@DisplayName("Integration: MongoDB Replica-Set Atomic Subscription Activation & Webhook Concurrency")
class SubscriptionTransactionIntegrationTest {

    private static final String KEY_SECRET = "rzp_it_secret_key";
    private static final String WEBHOOK_SECRET = "whsec_it_secret_key";

    private static MongoClient mongoClient;
    private static MongoDatabaseFactory dbFactory;
    private static MultiTenantMongoTemplate mongoTemplate;
    private static MongoTransactionManager transactionManager;
    private static SubscriptionRepository subscriptionRepository;
    private static UnresolvedPaymentRepository unresolvedPaymentRepository;
    private static SocietyRepository societyRepository;
    private static String dbName;

    private SubscriptionService subscriptionService;
    private WebhookService webhookService;

    @BeforeAll
    static void initMongoReplicaSet() {
        String uri = System.getenv().getOrDefault("MONGO_TX_IT_URI", "mongodb://127.0.0.1:27017/?replicaSet=rs0");
        dbName = "sub_tx_it_" + UUID.randomUUID().toString().replace("-", "");
        mongoClient = MongoClients.create(uri);

        org.bson.Document hello = mongoClient.getDatabase("admin").runCommand(new org.bson.Document("hello", 1));
        assertThat(hello.get("setName"))
                .as("MONGO_TX_IT_URI must point to a MongoDB replica set for transaction tests")
                .isNotNull();

        dbFactory = new SimpleMongoClientDatabaseFactory(mongoClient, dbName);
        org.springframework.data.mongodb.core.convert.MongoCustomConversions conversions =
                new org.springframework.data.mongodb.core.convert.MongoCustomConversions(List.of());
        MongoMappingContext mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.setInitialEntitySet(java.util.Set.of(Subscription.class, UnresolvedPayment.class, Society.class));
        mappingContext.afterPropertiesSet();

        MappingMongoConverter converter = new MappingMongoConverter(new DefaultDbRefResolver(dbFactory), mappingContext);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();

        mongoTemplate = new MultiTenantMongoTemplate(dbFactory, converter);
        transactionManager = new MongoTransactionManager(dbFactory);

        // Build Subscription partial unique indexes through the same resolver as MongoIndexInitializer
        org.springframework.data.mongodb.core.MongoTemplate indexTemplate =
                new org.springframework.data.mongodb.core.MongoTemplate(dbFactory, converter);
        MongoPersistentEntityIndexResolver resolver = new MongoPersistentEntityIndexResolver(mappingContext);
        resolver.resolveIndexFor(Subscription.class)
                .forEach(idx -> indexTemplate.indexOps(Subscription.class).createIndex(idx));
        resolver.resolveIndexFor(UnresolvedPayment.class)
                .forEach(idx -> indexTemplate.indexOps(UnresolvedPayment.class).createIndex(idx));

        MongoRepositoryFactory repoFactory = new MongoRepositoryFactory(mongoTemplate);
        subscriptionRepository = repoFactory.getRepository(SubscriptionRepository.class);
        unresolvedPaymentRepository = repoFactory.getRepository(UnresolvedPaymentRepository.class);
        societyRepository = repoFactory.getRepository(SocietyRepository.class);
    }

    @AfterAll
    static void destroyMongo() {
        if (mongoClient != null) {
            mongoClient.getDatabase(dbName).drop();
            mongoClient.close();
        }
    }

    private static PlanPricingConfig singlePlanConfig() {
        PlanPricingConfig cfg = new PlanPricingConfig();
        cfg.setAmount(499900L);
        cfg.setDurationDays(28);
        cfg.setCurrency("INR");
        cfg.validate();
        return cfg;
    }

    @BeforeEach
    void setUp() {
        TenantContext.runAsSystem(() -> {
            subscriptionRepository.deleteAll();
            unresolvedPaymentRepository.deleteAll();
            societyRepository.deleteAll();
        });

        subscriptionService = new SubscriptionService(
                subscriptionRepository, societyRepository, mock(RazorpayClient.class), singlePlanConfig());
        subscriptionService.setMongoTemplate(mongoTemplate);
        subscriptionService.setTransactionManager(transactionManager);
        ReflectionTestUtils.setField(subscriptionService, "keyId", "rzp_live_it");
        ReflectionTestUtils.setField(subscriptionService, "keySecret", KEY_SECRET);
        ReflectionTestUtils.setField(subscriptionService, "webhookSecret", WEBHOOK_SECRET);

        webhookService = new WebhookService(subscriptionRepository, subscriptionService, unresolvedPaymentRepository);
        ReflectionTestUtils.setField(webhookService, "webhookSecret", WEBHOOK_SECRET);
    }

    @AfterEach
    void cleanupContext() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("1. Successful activation updates Subscription and Society atomically in the same transaction")
    void successfulActivation_updatesSubscriptionAndSocietyTogether() {
        Society soc = seedSociety("soc-1", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription sub = seedSubscription(soc.getId(), "order_ok_1", SubscriptionPlan.GROWTH, PaymentStatus.PENDING);

        SubscriptionService.ActivationStatus status = invokeActivate(soc.getId(), sub, "pay_ok_1", "sig_ok_1");

        assertThat(status).isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
        Subscription reloadedSub = loadSub(soc.getId(), sub.getId());
        Society reloadedSoc = societyRepository.findById(soc.getId()).orElseThrow();

        assertThat(reloadedSub.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(reloadedSub.getRazorpayPaymentId()).isEqualTo("pay_ok_1");
        assertThat(reloadedSub.getEndDate()).isNotNull();
        assertThat(java.time.Duration.between(reloadedSub.getStartDate(), reloadedSub.getEndDate()))
                .isEqualTo(java.time.Duration.ofDays(28));
        assertThat(reloadedSoc.getPlan()).isEqualTo(SubscriptionPlan.GROWTH);
        assertThat(reloadedSoc.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(reloadedSoc.getSubscriptionEndsAt()).isEqualTo(reloadedSub.getEndDate());
    }

    @Test
    @DisplayName("2. Exception during Society update rolls back Subscription back to PENDING (zero partial commit)")
    void exceptionDuringSocietyUpdate_rollsBackBothWrites() {
        Society soc = seedSociety("soc-rb", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription sub = seedSubscription(soc.getId(), "order_rb_1", SubscriptionPlan.SCALE, PaymentStatus.PENDING);

        SocietyRepository failingSocietyRepo = (SocietyRepository) java.lang.reflect.Proxy.newProxyInstance(
                SocietyRepository.class.getClassLoader(),
                new Class<?>[]{SocietyRepository.class},
                (proxy, method, args) -> {
                    if ("save".equals(method.getName())) {
                        throw new RuntimeException("simulated crash saving society");
                    }
                    try {
                        return method.invoke(societyRepository, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getCause();
                    }
                });

        SubscriptionService failingService = new SubscriptionService(
                subscriptionRepository, failingSocietyRepo, mock(RazorpayClient.class), singlePlanConfig());
        failingService.setMongoTemplate(mongoTemplate);
        failingService.setTransactionManager(transactionManager);

        assertThatThrownBy(() -> TenantContext.runAsTenant(soc.getId(),
                () -> failingService.activateSubscription(sub, "pay_rb_1", "sig_rb_1")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("simulated crash");

        Subscription reloadedSub = loadSub(soc.getId(), sub.getId());
        Society reloadedSoc = societyRepository.findById(soc.getId()).orElseThrow();

        assertThat(reloadedSub.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(reloadedSub.getRazorpayPaymentId()).isNull();
        assertThat(sub.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(reloadedSoc.getPlan()).isEqualTo(SubscriptionPlan.TRIAL);
        assertThat(reloadedSoc.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.TRIAL);
    }

    @Test
    @DisplayName("3 & 4. Repeated verification and repeated webhook do not extend subscription dates twice")
    void repeatedVerificationAndWebhook_doNotExtendSubscriptionTwice() throws Exception {
        Society soc = seedSociety("soc-rep", SubscriptionPlan.BASIC, SubscriptionStatus.ACTIVE);
        Subscription sub = seedSubscription(soc.getId(), "order_rep_1", SubscriptionPlan.SCALE, PaymentStatus.PENDING);
        String validSig = Utils.getHash("order_rep_1|pay_rep_1", KEY_SECRET);

        VerifyPaymentRequest req = new VerifyPaymentRequest();
        req.setRazorpayOrderId("order_rep_1");
        req.setRazorpayPaymentId("pay_rep_1");
        req.setRazorpaySignature(validSig);

        TenantContext.runAsTenant(soc.getId(), () -> subscriptionService.verifyPayment(req));
        Subscription afterFirst = loadSub(soc.getId(), sub.getId());
        Instant originalEnd = afterFirst.getEndDate();

        TenantContext.runAsTenant(soc.getId(), () -> subscriptionService.verifyPayment(req));
        String webhookPayload = webhookPayload("payment.captured", "order_rep_1", "pay_rep_1", null);
        String webhookSig = Utils.getHash(webhookPayload, WEBHOOK_SECRET);
        assertThat(webhookService.handleWebhook(webhookPayload, webhookSig)).isTrue();
        assertThat(webhookService.handleWebhook(webhookPayload, webhookSig)).isTrue();

        Subscription afterRepeats = loadSub(soc.getId(), sub.getId());
        Society reloadedSoc = societyRepository.findById(soc.getId()).orElseThrow();
        assertThat(afterRepeats.getEndDate()).isEqualTo(originalEnd);
        assertThat(reloadedSoc.getSubscriptionEndsAt()).isEqualTo(originalEnd);
    }

    @Test
    @DisplayName("5. Concurrent client verification and webhook activation produce strictly 1 ACTIVATED winner")
    void concurrentVerifyAndWebhook_produceSingleActivation() throws Exception {
        Society soc = seedSociety("soc-conc", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription sub = seedSubscription(soc.getId(), "order_conc_1", SubscriptionPlan.GROWTH, PaymentStatus.PENDING);

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger activatedCount = new AtomicInteger(0);
        AtomicInteger alreadyCount = new AtomicInteger(0);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> verifyFuture = pool.submit(() -> {
                await(start);
                SubscriptionService.ActivationStatus st = invokeActivate(soc.getId(), sub, "pay_conc_1", "sig_client");
                if (st == SubscriptionService.ActivationStatus.ACTIVATED) activatedCount.incrementAndGet();
                if (st == SubscriptionService.ActivationStatus.ALREADY_ACTIVATED) alreadyCount.incrementAndGet();
            });
            Future<?> webhookFuture = pool.submit(() -> {
                await(start);
                SubscriptionService.ActivationStatus st = invokeActivate(soc.getId(), sub, "pay_conc_1", "verified-via-webhook");
                if (st == SubscriptionService.ActivationStatus.ACTIVATED) activatedCount.incrementAndGet();
                if (st == SubscriptionService.ActivationStatus.ALREADY_ACTIVATED) alreadyCount.incrementAndGet();
            });
            start.countDown();
            verifyFuture.get(10, TimeUnit.SECONDS);
            webhookFuture.get(10, TimeUnit.SECONDS);
        }

        assertThat(activatedCount.get()).isEqualTo(1);
        assertThat(alreadyCount.get()).isEqualTo(1);
        Subscription reloaded = loadSub(soc.getId(), sub.getId());
        Society reloadedSoc = societyRepository.findById(soc.getId()).orElseThrow();
        assertThat(reloaded.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(reloadedSoc.getPlan()).isEqualTo(SubscriptionPlan.GROWTH);
        assertThat(reloadedSoc.getSubscriptionEndsAt()).isEqualTo(reloaded.getEndDate());
    }

    @Test
    @DisplayName("6. Delayed payment.failed webhook and failed verifyPayment cannot downgrade SUCCESS")
    void delayedPaymentFailed_cannotDowngradeSuccess() throws Exception {
        Society soc = seedSociety("soc-fail", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription sub = seedSubscription(soc.getId(), "order_fail_guard", SubscriptionPlan.GROWTH, PaymentStatus.PENDING);

        invokeActivate(soc.getId(), sub, "pay_good_1", "sig_good_1");

        String failPayload = webhookPayload("payment.failed", "order_fail_guard", "pay_bad_1", "Delayed failure");
        String failSig = Utils.getHash(failPayload, WEBHOOK_SECRET);
        assertThat(webhookService.handleWebhook(failPayload, failSig)).isTrue();

        final boolean[] failedAfterSuccess = new boolean[1];
        TenantContext.runAsTenant(soc.getId(),
                () -> failedAfterSuccess[0] = subscriptionService.markPaymentFailed(sub, "late"));
        assertThat(failedAfterSuccess[0]).isFalse();

        assertThat(loadSub(soc.getId(), sub.getId()).getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
    }

    @Test
    @DisplayName("7. Invalid webhook signature causes zero database mutation")
    void invalidWebhookSignature_causesNoMutation() throws Exception {
        Society soc = seedSociety("soc-sig", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription sub = seedSubscription(soc.getId(), "order_sig_1", SubscriptionPlan.BASIC, PaymentStatus.PENDING);

        String payload = webhookPayload("payment.captured", "order_sig_1", "pay_spoof", null);
        assertThat(webhookService.handleWebhook(payload, "bad-signature")).isFalse();

        assertThat(loadSub(soc.getId(), sub.getId()).getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(societyRepository.findById(soc.getId()).orElseThrow().getPlan()).isEqualTo(SubscriptionPlan.TRIAL);
    }

    @Test
    @DisplayName("8. Missing subscription returns NOT_FOUND safely without touching Society")
    void missingSubscription_returnsNotFoundSafely() {
        Society soc = seedSociety("soc-miss", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription ghost = Subscription.builder()
                .societyId(soc.getId())
                .plan(SubscriptionPlan.SCALE)
                .paymentStatus(PaymentStatus.PENDING)
                .build();
        ghost.setId("non-existent-sub-id");

        assertThat(invokeActivate(soc.getId(), ghost, "pay_ghost", "sig_ghost"))
                .isEqualTo(SubscriptionService.ActivationStatus.NOT_FOUND);
        assertThat(societyRepository.findById(soc.getId()).orElseThrow().getPlan()).isEqualTo(SubscriptionPlan.TRIAL);
    }

    @Test
    @DisplayName("9. Tenant isolation blocks Society B from activating or failing Society A's subscription")
    void tenantIsolation_blocksCrossTenantActivationAndFailure() {
        Society socA = seedSociety("soc-A", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        seedSociety("soc-B", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription subA = seedSubscription(socA.getId(), "order_iso_A", SubscriptionPlan.GROWTH, PaymentStatus.PENDING);

        assertThatThrownBy(() -> invokeActivate("soc-B", subA, "pay_evil", "sig_evil"))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(loadSub(socA.getId(), subA.getId()).getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(societyRepository.findById(socA.getId()).orElseThrow().getPlan()).isEqualTo(SubscriptionPlan.TRIAL);
    }

    @Test
    @DisplayName("10. FAILED -> SUCCESS retry succeeds; REFUNDED cannot be re-activated")
    void failedCanRetryToSuccess_andRefundedCannotActivate() {
        Society soc = seedSociety("soc-retry", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        Subscription failedSub = seedSubscription(soc.getId(), "order_retry_1", SubscriptionPlan.BASIC, PaymentStatus.FAILED);
        assertThat(invokeActivate(soc.getId(), failedSub, "pay_retry_ok", "sig_retry"))
                .isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
        assertThat(loadSub(soc.getId(), failedSub.getId()).getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);

        Subscription refundedSub = seedSubscription(soc.getId(), "order_refund_1", SubscriptionPlan.SCALE, PaymentStatus.REFUNDED);
        assertThat(invokeActivate(soc.getId(), refundedSub, "pay_after_refund", "sig_ref"))
                .isEqualTo(SubscriptionService.ActivationStatus.INVALID_STATE);
        assertThat(loadSub(soc.getId(), refundedSub.getId()).getPaymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    @DisplayName("11. Partial unique indexes reject duplicate non-null razorpayOrderId/razorpayPaymentId and allow multiple null payment IDs")
    void partialUniqueIndexes_enforceUniquenessAndAllowNullPaymentIds() {
        Society soc = seedSociety("soc-idx", SubscriptionPlan.TRIAL, SubscriptionStatus.TRIAL);
        seedSubscription(soc.getId(), "order_unique_1", SubscriptionPlan.BASIC, PaymentStatus.PENDING);
        seedSubscription(soc.getId(), "order_unique_2", SubscriptionPlan.GROWTH, PaymentStatus.PENDING);

        // Duplicate orderId must fail with DuplicateKeyException
        assertThatThrownBy(() -> seedSubscription(soc.getId(), "order_unique_1", SubscriptionPlan.SCALE, PaymentStatus.PENDING))
                .isInstanceOf(DuplicateKeyException.class);

        // Duplicate non-null paymentId must fail with DuplicateKeyException
        Subscription p1 = seedSubscription(soc.getId(), "order_pay_1", SubscriptionPlan.STANDARD, PaymentStatus.PENDING);
        Subscription p2 = seedSubscription(soc.getId(), "order_pay_2", SubscriptionPlan.STANDARD, PaymentStatus.PENDING);
        assertThat(invokeActivate(soc.getId(), p1, "pay_shared_dup", "sig1"))
                .isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
        assertThatThrownBy(() -> invokeActivate(soc.getId(), p2, "pay_shared_dup", "sig2"))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("12. Early renewal stacks 28 days onto existing expiry (Jan 10 + 28d = Feb 7); expired restarts from activation")
    void earlyRenewalStacks_andExpiredRestartsFromActivation() {
        java.time.Instant jan1 = java.time.Instant.parse("2026-01-01T00:00:00Z");
        java.time.Instant jan10 = java.time.Instant.parse("2026-01-10T00:00:00Z");
        java.time.Instant feb7 = java.time.Instant.parse("2026-02-07T00:00:00Z");
        subscriptionService.setClock(java.time.Clock.fixed(jan1, java.time.ZoneOffset.UTC));

        // Early renewal with 9 days remaining
        Society activeSoc = seedSociety("soc-stack", SubscriptionPlan.STANDARD, SubscriptionStatus.ACTIVE);
        activeSoc.setSubscriptionEndsAt(jan10);
        TenantContext.runAsSystem(() -> societyRepository.save(activeSoc));
        Subscription renewalSub = seedSubscription(activeSoc.getId(), "order_stack_1", SubscriptionPlan.STANDARD, PaymentStatus.PENDING);

        assertThat(invokeActivate(activeSoc.getId(), renewalSub, "pay_stack_1", "sig_stack_1"))
                .isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
        Subscription reloadedRenewal = loadSub(activeSoc.getId(), renewalSub.getId());
        Society reloadedActiveSoc = societyRepository.findById(activeSoc.getId()).orElseThrow();
        assertThat(reloadedRenewal.getEndDate()).isEqualTo(feb7);
        assertThat(reloadedActiveSoc.getSubscriptionEndsAt()).isEqualTo(feb7);

        // Expired subscription restarts from activation time (Jan 1 + 28d = Jan 29)
        Society expiredSoc = seedSociety("soc-exp", SubscriptionPlan.STANDARD, SubscriptionStatus.EXPIRED);
        expiredSoc.setSubscriptionEndsAt(java.time.Instant.parse("2025-12-20T00:00:00Z"));
        TenantContext.runAsSystem(() -> societyRepository.save(expiredSoc));
        Subscription restartSub = seedSubscription(expiredSoc.getId(), "order_exp_1", SubscriptionPlan.STANDARD, PaymentStatus.PENDING);

        assertThat(invokeActivate(expiredSoc.getId(), restartSub, "pay_exp_1", "sig_exp_1"))
                .isEqualTo(SubscriptionService.ActivationStatus.ACTIVATED);
        java.time.Instant jan29 = java.time.Instant.parse("2026-01-29T00:00:00Z");
        assertThat(loadSub(expiredSoc.getId(), restartSub.getId()).getEndDate()).isEqualTo(jan29);
        assertThat(societyRepository.findById(expiredSoc.getId()).orElseThrow().getSubscriptionEndsAt()).isEqualTo(jan29);
    }

    @Test
    @DisplayName("13. Concurrent duplicate payment.captured webhooks extend expiry strictly once")
    void concurrentDuplicateWebhooks_extendExpiryStrictlyOnce() throws Exception {
        java.time.Instant jan1 = java.time.Instant.parse("2026-01-01T00:00:00Z");
        java.time.Instant jan10 = java.time.Instant.parse("2026-01-10T00:00:00Z");
        java.time.Instant feb7 = java.time.Instant.parse("2026-02-07T00:00:00Z");
        subscriptionService.setClock(java.time.Clock.fixed(jan1, java.time.ZoneOffset.UTC));

        Society soc = seedSociety("soc-wh-dup", SubscriptionPlan.STANDARD, SubscriptionStatus.ACTIVE);
        soc.setSubscriptionEndsAt(jan10);
        TenantContext.runAsSystem(() -> societyRepository.save(soc));
        Subscription sub = seedSubscription(soc.getId(), "order_wh_dup_1", SubscriptionPlan.STANDARD, PaymentStatus.PENDING);

        String payload = webhookPayload("payment.captured", "order_wh_dup_1", "pay_wh_dup_1", null);
        String sig = Utils.getHash(payload, WEBHOOK_SECRET);

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger handledCount = new AtomicInteger(0);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                await(start);
                if (webhookService.handleWebhook(payload, sig)) handledCount.incrementAndGet();
            });
            Future<?> f2 = pool.submit(() -> {
                await(start);
                if (webhookService.handleWebhook(payload, sig)) handledCount.incrementAndGet();
            });
            start.countDown();
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        }

        assertThat(handledCount.get()).isEqualTo(2);
        assertThat(loadSub(soc.getId(), sub.getId()).getEndDate()).isEqualTo(feb7);
        assertThat(societyRepository.findById(soc.getId()).orElseThrow().getSubscriptionEndsAt()).isEqualTo(feb7);
    }

    private SubscriptionService.ActivationStatus invokeActivate(
            String societyId, Subscription sub, String paymentId, String signature) {
        final SubscriptionService.ActivationStatus[] holder = new SubscriptionService.ActivationStatus[1];
        TenantContext.runAsTenant(societyId, () ->
                holder[0] = subscriptionService.activateSubscription(sub, paymentId, signature));
        return holder[0];
    }

    private Society seedSociety(String id, SubscriptionPlan plan, SubscriptionStatus status) {
        Society s = Society.builder().name(id).plan(plan).subscriptionStatus(status).build();
        s.setId(id);
        return TenantContext.supplyAsSystem(() -> societyRepository.save(s));
    }

    private Subscription seedSubscription(String societyId, String orderId, SubscriptionPlan plan, PaymentStatus status) {
        Subscription sub = Subscription.builder()
                .societyId(societyId)
                .razorpayOrderId(orderId)
                .plan(plan)
                .amount(499900L)
                .currency("INR")
                .paymentStatus(status)
                .build();
        final Subscription[] ref = new Subscription[1];
        TenantContext.runAsTenant(societyId, () -> ref[0] = subscriptionRepository.save(sub));
        return ref[0];
    }

    private Subscription loadSub(String societyId, String id) {
        final Subscription[] ref = new Subscription[1];
        TenantContext.runAsTenant(societyId, () -> ref[0] = subscriptionRepository.findById(id).orElseThrow());
        return ref[0];
    }

    private static String webhookPayload(String event, String orderId, String paymentId, String errorDesc) throws Exception {
        JSONObject entity = new JSONObject();
        entity.put("id", paymentId);
        entity.put("order_id", orderId);
        entity.put("amount", 499900L);
        entity.put("currency", "INR");
        entity.put("status", "payment.captured".equals(event) ? "captured" : "failed");
        if (errorDesc != null) entity.put("error_description", errorDesc);
        return new JSONObject()
                .put("event", event)
                .put("payload", new JSONObject().put("payment", new JSONObject().put("entity", entity)))
                .toString();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
