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
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.repository.SubscriptionRepository;
import com.Application.SocietyManagement.subscription.repository.UnresolvedPaymentRepository;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.razorpay.RazorpayClient;
import com.razorpay.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.convert.DefaultDbRefResolver;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real MongoDB replica-set integration tests for durable unresolved Razorpay payments,
 * unique indexes, conflicting duplicates, atomic lease claiming, stale-lease fencing,
 * concurrent verification/reconciliation, crash recovery, refund blocking, operator
 * requeue, and MultiTenantMongoTemplate isolation.
 *
 * Enabled via MONGO_TX_IT_ENABLED=true (enforced with MongoDB 7 rs0 in GitHub Actions CI).
 */
@EnabledIfEnvironmentVariable(named = "MONGO_TX_IT_ENABLED", matches = "true")
@DisplayName("Integration: MongoDB Replica-Set Unresolved Payment Recovery & Leases")
class UnresolvedPaymentMongoIntegrationTest {

    private static final String KEY_SECRET = "rzp_it_secret_key";
    private static final String WEBHOOK_SECRET = "whsec_it_secret_key";
    private static final Instant T0 = Instant.parse("2026-12-30T10:00:00Z");

    private static MongoClient mongoClient;
    private static MultiTenantMongoTemplate mongoTemplate;
    private static MongoTransactionManager transactionManager;
    private static SubscriptionRepository subscriptionRepository;
    private static UnresolvedPaymentRepository unresolvedPaymentRepository;
    private static SocietyRepository societyRepository;
    private static String dbName;

    private RazorpayClient razorpayClient;
    private RazorpayPaymentFetcher razorpayPaymentFetcher;
    private SubscriptionService subscriptionService;
    private WebhookService webhookService;
    private UnresolvedPaymentReconciliationService reconciliationService;
    private SimpleMeterRegistry meterRegistry;

    @BeforeAll
    static void initReplicaSet() {
        String uri = System.getenv().getOrDefault("MONGO_TX_IT_URI", "mongodb://127.0.0.1:27017/?replicaSet=rs0");
        dbName = "unresolved_pay_it_" + UUID.randomUUID().toString().replace("-", "");
        mongoClient = MongoClients.create(uri);

        Document hello = mongoClient.getDatabase("admin").runCommand(new Document("hello", 1));
        assertThat(hello.get("setName"))
                .as("MONGO_TX_IT_URI must point to a MongoDB replica set")
                .isNotNull();

        MongoDatabaseFactory dbFactory = new SimpleMongoClientDatabaseFactory(mongoClient, dbName);
        MongoCustomConversions conversions = new MongoCustomConversions(List.of());
        MongoMappingContext mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.setInitialEntitySet(Set.of(Subscription.class, UnresolvedPayment.class, Society.class));
        mappingContext.afterPropertiesSet();

        MappingMongoConverter converter = new MappingMongoConverter(new DefaultDbRefResolver(dbFactory), mappingContext);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();

        mongoTemplate = new MultiTenantMongoTemplate(dbFactory, converter);
        transactionManager = new MongoTransactionManager(dbFactory);

        MongoTemplate indexTemplate = new MongoTemplate(dbFactory, converter);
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
    static void dropDatabase() {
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

        razorpayClient = mock(RazorpayClient.class);
        razorpayPaymentFetcher = mock(RazorpayPaymentFetcher.class);
        meterRegistry = new SimpleMeterRegistry();

        subscriptionService = new SubscriptionService(
                subscriptionRepository, societyRepository, razorpayClient, singlePlanConfig());
        subscriptionService.setMongoTemplate(mongoTemplate);
        subscriptionService.setTransactionManager(transactionManager);
        subscriptionService.setClock(Clock.fixed(T0, ZoneOffset.UTC));
        ReflectionTestUtils.setField(subscriptionService, "keyId", "rzp_test_it");
        ReflectionTestUtils.setField(subscriptionService, "keySecret", KEY_SECRET);
        ReflectionTestUtils.setField(subscriptionService, "webhookSecret", WEBHOOK_SECRET);

        webhookService = new WebhookService(subscriptionRepository, subscriptionService, unresolvedPaymentRepository);
        webhookService.setMongoTemplate(mongoTemplate);
        webhookService.setMeterRegistry(meterRegistry);
        ReflectionTestUtils.setField(webhookService, "webhookSecret", WEBHOOK_SECRET);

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

    private Society seedSociety(String id) {
        return TenantContext.supplyAsSystem(() -> {
            Society soc = Society.builder()
                    .name("Society " + id)
                    .status(SocietyStatus.ACTIVE)
                    .plan(SubscriptionPlan.TRIAL)
                    .subscriptionStatus(SubscriptionStatus.TRIAL)
                    .build();
            soc.setId(id);
            return societyRepository.save(soc);
        });
    }

    private Subscription seedPendingSub(String societyId, String orderId) {
        return TenantContext.supplyAsSystem(() -> subscriptionRepository.save(Subscription.builder()
                .societyId(societyId)
                .plan(SubscriptionPlan.STANDARD)
                .status(SubscriptionStatus.ACTIVE)
                .amount(499900L)
                .currency("INR")
                .razorpayOrderId(orderId)
                .paymentStatus(PaymentStatus.PENDING)
                .build()));
    }

    private String signedWebhook(String orderId, String paymentId, long amount, String currency) throws Exception {
        return new JSONObject()
                .put("event", "payment.captured")
                .put("payload", new JSONObject().put("payment", new JSONObject().put("entity",
                        new JSONObject()
                                .put("id", paymentId)
                                .put("order_id", orderId)
                                .put("amount", amount)
                                .put("currency", currency)
                                .put("status", "captured"))))
                .toString();
    }

    private RazorpayPaymentFetchResult razorpayPayment(
            String paymentId, String orderId, long amount, String currency, Long amountRefunded, String refundStatus)
            throws Exception {
        JSONObject json = new JSONObject()
                .put("id", paymentId)
                .put("order_id", orderId)
                .put("amount", amount)
                .put("currency", currency)
                .put("status", "captured");
        if (amountRefunded != null) json.put("amount_refunded", amountRefunded);
        if (refundStatus != null) json.put("refund_status", refundStatus);
        return RazorpayPaymentFetchResult.success(json);
    }

    private UnresolvedPayment seedUnresolved(String orderId, String paymentId, Instant nextAttemptAt) {
        return TenantContext.supplyAsSystem(() -> unresolvedPaymentRepository.save(UnresolvedPayment.builder()
                .razorpayOrderId(orderId)
                .razorpayPaymentId(paymentId)
                .eventType("payment.captured")
                .amountPaise(499900L)
                .currency("INR")
                .paymentStatus("captured")
                .status(UnresolvedPaymentStatus.UNRESOLVED)
                .attemptCount(0)
                .nextAttemptAt(nextAttemptAt)
                .build()));
    }

    @Test
    @DisplayName("1. Unique index rejects duplicate (razorpayOrderId, razorpayPaymentId) documents")
    void uniqueIndex_enforcedByMongo() {
        seedUnresolved("ord_uniq_1", "pay_uniq_1", T0);
        assertThatThrownBy(() -> seedUnresolved("ord_uniq_1", "pay_uniq_1", T0))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("2. Duplicate identical unknown-order webhooks stay idempotent with 1 Mongo document")
    void duplicateIdenticalWebhook_idempotentSingleDocument() throws Exception {
        String payload = signedWebhook("ord_dup_it", "pay_dup_it", 499900L, "INR");
        String sig = Utils.getHash(payload, WEBHOOK_SECRET);

        assertThat(webhookService.handleWebhook(payload, sig)).isTrue();
        assertThat(webhookService.handleWebhook(payload, sig)).isTrue();

        List<UnresolvedPayment> all = TenantContext.supplyAsSystem(unresolvedPaymentRepository::findAll);
        assertThat(all).hasSize(1);
        assertThat(all.get(0).getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(all.get(0).isConflictDetected()).isFalse();
        assertThat(meterRegistry.counter("payment.unresolved.duplicate").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("3. Conflicting duplicate payload preserves original amount and escalates to MANUAL_REVIEW")
    void conflictingDuplicateWebhook_escalatesToManualReview() throws Exception {
        String first = signedWebhook("ord_conf_it", "pay_conf_it", 499900L, "INR");
        String second = signedWebhook("ord_conf_it", "pay_conf_it", 199900L, "INR");

        assertThat(webhookService.handleWebhook(first, Utils.getHash(first, WEBHOOK_SECRET))).isTrue();
        assertThat(webhookService.handleWebhook(second, Utils.getHash(second, WEBHOOK_SECRET))).isTrue();

        UnresolvedPayment rec = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("ord_conf_it", "pay_conf_it")
                        .orElseThrow());
        assertThat(rec.getAmountPaise()).isEqualTo(499900L);
        assertThat(rec.getStatus()).isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(rec.isConflictDetected()).isTrue();
        assertThat(rec.getConflictDetails()).contains("amountPaise(499900!=199900)");
        assertThat(meterRegistry.counter("payment.unresolved.conflict").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("4. Concurrent findAndModify claims across 4 threads let strictly 1 worker win")
    void concurrentClaims_onlyOneWinnerInMongo() throws Exception {
        seedUnresolved("ord_claim_it", "pay_claim_it", T0.minusSeconds(1));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        try {
            List<Future<UnresolvedPayment>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return TenantContext.supplyAsSystem(reconciliationService::claimNextEligible);
                }));
            }
            start.countDown();
            for (Future<UnresolvedPayment> f : futures) {
                if (f.get(5, TimeUnit.SECONDS) != null) {
                    winners.incrementAndGet();
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(winners.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("5-7. Stale lease reclaimed with new leaseToken; slow old worker fenced with LEASE_LOST")
    void staleLeaseReclaim_andOldWorkerFencedByMongo() throws Exception {
        Society soc = seedSociety("soc-fence");
        seedPendingSub(soc.getId(), "ord_fence_it");
        seedUnresolved("ord_fence_it", "pay_fence_it", T0.minusSeconds(10));

        // Worker A claims at T0 (lockedUntil = T0 + 180s)
        UnresolvedPayment workerAClaim = TenantContext.supplyAsSystem(reconciliationService::claimNextEligible);
        assertThat(workerAClaim).isNotNull();

        // Advance clock past lease expiry -> Worker B reclaims
        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(181), ZoneOffset.UTC));
        UnresolvedPayment workerBClaim = TenantContext.supplyAsSystem(reconciliationService::claimNextEligible);
        assertThat(workerBClaim).isNotNull();
        assertThat(workerBClaim.getLeaseToken()).isNotEqualTo(workerAClaim.getLeaseToken());
        assertThat(workerBClaim.getAttemptCount()).isEqualTo(2);

        when(razorpayPaymentFetcher.fetchPayment("pay_fence_it"))
                .thenReturn(razorpayPayment("pay_fence_it", "ord_fence_it", 499900L, "INR", 0L, null));

        // Worker B resolves cleanly
        assertThat(TenantContext.supplyAsSystem(() -> reconciliationService.processClaimedRecord(workerBClaim)))
                .isEqualTo(UnresolvedPaymentReconciliationService.ReconciliationOutcome.RESOLVED);

        // Slow Worker A finishes later and attempts to write with stale leaseToken
        assertThat(TenantContext.supplyAsSystem(() -> reconciliationService.processClaimedRecord(workerAClaim)))
                .isEqualTo(UnresolvedPaymentReconciliationService.ReconciliationOutcome.LEASE_LOST);

        UnresolvedPayment stored = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("ord_fence_it", "pay_fence_it")
                        .orElseThrow());
        assertThat(stored.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
        assertThat(meterRegistry.counter("payment.unresolved.lease_lost", "transition", "RESOLVED").count()).isEqualTo(1.0);
        // Expiry extended exactly once (+28 days)
        Society reloaded = societyRepository.findById(soc.getId()).orElseThrow();
        assertThat(reloaded.getSubscriptionEndsAt()).isEqualTo(T0.plus(Duration.ofDays(28)));
    }

    @Test
    @DisplayName("8-10. Concurrent frontend verifyPayment and reconciliation activate and extend strictly once")
    void concurrentVerifyAndReconciliation_exactlyOnceActivation() throws Exception {
        Society soc = seedSociety("soc-race");
        Subscription sub = seedPendingSub(soc.getId(), "ord_race_it");
        seedUnresolved("ord_race_it", "pay_race_it", T0.minusSeconds(1));

        String validSig = Utils.getHash("ord_race_it|pay_race_it", KEY_SECRET);
        when(razorpayPaymentFetcher.fetchPayment("pay_race_it"))
                .thenReturn(razorpayPayment("pay_race_it", "ord_race_it", 499900L, "INR", 0L, null));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> verifyFuture = pool.submit(() -> {
                start.await();
                VerifyPaymentRequest req = new VerifyPaymentRequest();
                req.setRazorpayOrderId("ord_race_it");
                req.setRazorpayPaymentId("pay_race_it");
                req.setRazorpaySignature(validSig);
                TenantContext.runAsTenant(soc.getId(), () -> subscriptionService.verifyPayment(req));
                return null;
            });
            Future<Integer> reconFuture = pool.submit(() -> {
                start.await();
                return reconciliationService.reconcilePendingBatch();
            });
            start.countDown();
            verifyFuture.get(10, TimeUnit.SECONDS);
            reconFuture.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        Subscription reloadedSub = TenantContext.supplyAsSystem(() ->
                subscriptionRepository.findById(sub.getId()).orElseThrow());
        Society reloadedSoc = societyRepository.findById(soc.getId()).orElseThrow();
        assertThat(reloadedSub.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(reloadedSoc.getSubscriptionEndsAt()).isEqualTo(T0.plus(Duration.ofDays(28)));

        UnresolvedPayment rec = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("ord_race_it", "pay_race_it")
                        .orElseThrow());
        assertThat(rec.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
    }

    @Test
    @DisplayName("11. Delayed subscription availability reconciles on subsequent attempt")
    void delayedSubscription_recoversOnNextRun() throws Exception {
        Society soc = seedSociety("soc-delay-it");
        seedUnresolved("ord_delay_it", "pay_delay_it", T0);

        assertThat(TenantContext.supplyAsSystem(reconciliationService::reconcilePendingBatch)).isEqualTo(1);
        UnresolvedPayment afterFirst = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("ord_delay_it", "pay_delay_it")
                        .orElseThrow());
        assertThat(afterFirst.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);

        seedPendingSub(soc.getId(), "ord_delay_it");
        when(razorpayPaymentFetcher.fetchPayment("pay_delay_it"))
                .thenReturn(razorpayPayment("pay_delay_it", "ord_delay_it", 499900L, "INR", 0L, null));

        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(61), ZoneOffset.UTC));
        assertThat(TenantContext.supplyAsSystem(reconciliationService::reconcilePendingBatch)).isEqualTo(1);

        UnresolvedPayment afterSecond = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findByRazorpayOrderIdAndRazorpayPaymentId("ord_delay_it", "pay_delay_it")
                        .orElseThrow());
        assertThat(afterSecond.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
        assertThat(afterSecond.getResolvedSocietyId()).isEqualTo(soc.getId());
    }

    @Test
    @DisplayName("12 & 15. Razorpay fetch failures exhaust to RETRY_EXHAUSTED and requeue recovers safely")
    void retryExhaustionAndControlledRequeue() throws Exception {
        Society soc = seedSociety("soc-req-it");
        Subscription sub = seedPendingSub(soc.getId(), "ord_req_it");
        UnresolvedPayment seeded = seedUnresolved("ord_req_it", "pay_req_it", T0);

        when(razorpayPaymentFetcher.fetchPayment("pay_req_it"))
                .thenReturn(RazorpayPaymentFetchResult.transientFailure("RAZORPAY_TIMEOUT", "gateway timeout"));
        reconciliationService.reconcilePendingBatch();
        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(61), ZoneOffset.UTC));
        reconciliationService.reconcilePendingBatch();
        reconciliationService.setClock(Clock.fixed(T0.plusSeconds(200), ZoneOffset.UTC));
        reconciliationService.reconcilePendingBatch();

        UnresolvedPayment exhausted = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findById(seeded.getId()).orElseThrow());
        assertThat(exhausted.getStatus()).isEqualTo(UnresolvedPaymentStatus.RETRY_EXHAUSTED);
        assertThat(exhausted.getResolutionNote()).isEqualTo("RAZORPAY_TIMEOUT");
        assertThat(exhausted.getResolvedSubscriptionId()).isEqualTo(sub.getId());
        assertThat(exhausted.getResolvedSocietyId()).isEqualTo(soc.getId());

        // Controlled PLATFORM_ADMIN requeue
        UnresolvedPayment requeued = TenantContext.supplyAsSystem(() ->
                reconciliationService.requeueRetryExhausted(exhausted.getId(), "admin@civiclink.in", "Razorpay recovered"));
        assertThat(requeued.getStatus()).isEqualTo(UnresolvedPaymentStatus.UNRESOLVED);
        assertThat(requeued.getAttemptCount()).isZero();
        assertThat(requeued.getRequeuedBy()).isEqualTo("admin@civiclink.in");

        // Now Razorpay succeeds -> RESOLVED
        doReturn(razorpayPayment("pay_req_it", "ord_req_it", 499900L, "INR", 0L, null))
                .when(razorpayPaymentFetcher).fetchPayment("pay_req_it");
        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        assertThat(TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findById(seeded.getId()).orElseThrow().getStatus()))
                .isEqualTo(UnresolvedPaymentStatus.RESOLVED);
    }

    @Test
    @DisplayName("12b. MANUAL_REVIEW cannot be requeued by operator")
    void manualReview_cannotBeRequeued() {
        UnresolvedPayment manual = TenantContext.supplyAsSystem(() -> unresolvedPaymentRepository.save(
                UnresolvedPayment.builder()
                        .razorpayOrderId("ord_man_it").razorpayPaymentId("pay_man_it")
                        .eventType("payment.captured").amountPaise(499900L).currency("INR")
                        .paymentStatus("captured").status(UnresolvedPaymentStatus.MANUAL_REVIEW)
                        .resolutionNote("RAZORPAY_AMOUNT_MISMATCH").build()));

        assertThatThrownBy(() -> TenantContext.supplyAsSystem(() ->
                reconciliationService.requeueRetryExhausted(manual.getId(), "admin@civiclink.in", "force")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    @DisplayName("13. Tenant isolation blocks find, findAll, count, exactCount, estimatedCount, and save")
    void tenantIsolation_enforcedOnRealMongo() {
        seedUnresolved("ord_iso_it", "pay_iso_it", T0);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin@tenant.test", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        TenantContext.setSocietyId("soc-tenant");

        assertThatThrownBy(() -> mongoTemplate.findAll(UnresolvedPayment.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mongoTemplate.find(new Query(), UnresolvedPayment.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mongoTemplate.count(new Query(), UnresolvedPayment.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mongoTemplate.exactCount(new Query(), UnresolvedPayment.class, "unresolved_payments"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mongoTemplate.estimatedCount("unresolved_payments"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> mongoTemplate.save(new UnresolvedPayment()))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("14. Transient DB persistence failure returns HTTP 503 so Razorpay retries")
    void transientDbFailure_throws503() throws Exception {
        UnresolvedPaymentRepository failingRepo = mock(UnresolvedPaymentRepository.class);
        doThrow(new DataAccessResourceFailureException("Mongo transient outage"))
                .when(failingRepo).save(any(UnresolvedPayment.class));
        WebhookService failingWebhook = new WebhookService(subscriptionRepository, subscriptionService, failingRepo);
        failingWebhook.setMongoTemplate(mongoTemplate);
        ReflectionTestUtils.setField(failingWebhook, "webhookSecret", WEBHOOK_SECRET);

        String payload = signedWebhook("ord_503_it", "pay_503_it", 499900L, "INR");
        assertThatThrownBy(() -> failingWebhook.handleWebhook(payload, Utils.getHash(payload, WEBHOOK_SECRET)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    @DisplayName("16. Partial and full refunds move unresolved record to MANUAL_REVIEW without activation")
    void partialAndFullRefunds_blockedInMongo() throws Exception {
        Society soc = seedSociety("soc-ref-it");
        seedPendingSub(soc.getId(), "ord_ref_p");
        seedPendingSub(soc.getId(), "ord_ref_f");
        UnresolvedPayment p = seedUnresolved("ord_ref_p", "pay_ref_p", T0);
        UnresolvedPayment f = seedUnresolved("ord_ref_f", "pay_ref_f", T0);

        when(razorpayPaymentFetcher.fetchPayment("pay_ref_p"))
                .thenReturn(razorpayPayment("pay_ref_p", "ord_ref_p", 499900L, "INR", 5000L, "partial"));
        when(razorpayPaymentFetcher.fetchPayment("pay_ref_f"))
                .thenReturn(razorpayPayment("pay_ref_f", "ord_ref_f", 499900L, "INR", 0L, "full"));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(2);
        assertThat(TenantContext.supplyAsSystem(() -> unresolvedPaymentRepository.findById(p.getId()).orElseThrow().getStatus()))
                .isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(TenantContext.supplyAsSystem(() -> unresolvedPaymentRepository.findById(f.getId()).orElseThrow().getStatus()))
                .isEqualTo(UnresolvedPaymentStatus.MANUAL_REVIEW);
        assertThat(societyRepository.findById(soc.getId()).orElseThrow().getSubscriptionEndsAt()).isNull();
    }

    @Test
    @DisplayName("17. Crash recovery after activation before markResolved resolves cleanly without double extension")
    void crashRecoveryAfterActivation_resolvesWithoutDoubleExtension() {
        Society soc = seedSociety("soc-crash-it");
        Subscription sub = seedPendingSub(soc.getId(), "ord_crash_it");
        TenantContext.runAsTenant(soc.getId(), () ->
                subscriptionService.activateSubscription(sub, "pay_crash_it", "reconciled-via-scheduler"));
        Instant expiryAfterActivation = societyRepository.findById(soc.getId()).orElseThrow().getSubscriptionEndsAt();

        // Simulate worker crash after activation committed, leaving stale RECONCILING lease
        UnresolvedPayment crashed = TenantContext.supplyAsSystem(() -> unresolvedPaymentRepository.save(
                UnresolvedPayment.builder()
                        .razorpayOrderId("ord_crash_it").razorpayPaymentId("pay_crash_it")
                        .eventType("payment.captured").amountPaise(499900L).currency("INR")
                        .paymentStatus("captured").status(UnresolvedPaymentStatus.RECONCILING)
                        .attemptCount(1).leaseToken("crashed-token").lockedUntil(T0.minusSeconds(5))
                        .build()));

        assertThat(reconciliationService.reconcilePendingBatch()).isEqualTo(1);
        UnresolvedPayment recovered = TenantContext.supplyAsSystem(() ->
                unresolvedPaymentRepository.findById(crashed.getId()).orElseThrow());
        assertThat(recovered.getStatus()).isEqualTo(UnresolvedPaymentStatus.RESOLVED);
        assertThat(recovered.getResolutionNote()).isEqualTo("ALREADY_ACTIVATED");
        assertThat(societyRepository.findById(soc.getId()).orElseThrow().getSubscriptionEndsAt())
                .isEqualTo(expiryAfterActivation);
    }
}
