package com.Application.SocietyManagement.core.tenant;

import com.Application.SocietyManagement.complaint.entity.Complaint;
import com.Application.SocietyManagement.core.config.AsyncConfig;
import com.Application.SocietyManagement.society.entity.Society;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.TaskExecutor;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
@DisplayName("Multi-Tenant Isolation & Adversarial Test Suite")
class MultiTenantMongoTemplateTest {

        @Mock
        private MongoDatabaseFactory mongoDatabaseFactory;

        private MultiTenantMongoTemplate template;

        @BeforeEach
        void setUp() {
                lenient().when(mongoDatabaseFactory.getExceptionTranslator())
                                .thenReturn(new org.springframework.data.mongodb.core.MongoExceptionTranslator());
                org.springframework.data.mongodb.core.convert.DbRefResolver dbRefResolver = new org.springframework.data.mongodb.core.convert.DefaultDbRefResolver(
                                mongoDatabaseFactory);
                org.springframework.data.mongodb.core.convert.MongoCustomConversions conversions = new org.springframework.data.mongodb.core.convert.MongoCustomConversions(
                                List.of());
                org.springframework.data.mongodb.core.mapping.MongoMappingContext mappingContext = new org.springframework.data.mongodb.core.mapping.MongoMappingContext();
                mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
                mappingContext.afterPropertiesSet();
                org.springframework.data.mongodb.core.convert.MappingMongoConverter converter = new org.springframework.data.mongodb.core.convert.MappingMongoConverter(
                                dbRefResolver, mappingContext);
                converter.setCustomConversions(conversions);
                converter.afterPropertiesSet();
                template = new MultiTenantMongoTemplate(mongoDatabaseFactory, converter);
        }

        @AfterEach
        void tearDown() {
                TenantContext.clear();
                SecurityContextHolder.clearContext();
        }

        // ── 1. READ / QUERY SCENARIOS ──

        @Test
        @DisplayName("findById() across tenants: Injects societyId to prevent cross-tenant lookup by ID")
        void findById_acrossTenants_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("_id").is("complaint-999"));
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("_id")).isEqualTo("complaint-999");
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("findAll() across tenants: Unscoped query receives active societyId filter")
        void findAll_acrossTenants_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query();
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("Query with foreign societyId: Throws AccessDeniedException")
        void query_withForeignSocietyId_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("societyId").is("soc-hacker"));

                assertThatThrownBy(() -> template.applyTenantFilter(query, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");
        }

        // ── 2. MUTATION & DELETE SCENARIOS ──

        @Test
        @DisplayName("deleteById() / remove() across tenants: Injects societyId into deletion query")
        void remove_unscoped_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("_id").is("item-123"));
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("_id")).isEqualTo("item-123");
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("deleteById() / remove() targeting foreign tenant: Throws AccessDeniedException")
        void remove_crossTenantTarget_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("societyId").is("soc-victim"));

                assertThatThrownBy(() -> template.applyTenantFilter(query, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");
        }

        @Test
        @DisplayName("updateFirst() across tenants: Injects societyId into update query")
        void updateFirst_unscoped_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("status").is("OPEN"));
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("updateFirst() targeting foreign tenant: Throws AccessDeniedException")
        void updateFirst_crossTenantTarget_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("societyId").is("soc-other"));

                assertThatThrownBy(() -> template.applyTenantFilter(query, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");
        }

        @Test
        @DisplayName("updateMulti() across tenants: Injects societyId into batch update query")
        void updateMulti_unscoped_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("status").is("PENDING"));
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("updateMulti() targeting foreign tenant: Throws AccessDeniedException")
        void updateMulti_crossTenantTarget_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("societyId").is("soc-hacker"));

                assertThatThrownBy(() -> template.applyTenantFilter(query, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");
        }

        @Test
        @DisplayName("findAndModify() across tenants: Injects societyId into atomic query")
        void findAndModify_unscoped_injectsTenantCriteria() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("_id").is("atomic-1"));
                template.applyTenantFilter(query, Complaint.class, "complaints");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.get("societyId")).isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("findAndModify() targeting foreign tenant: Throws AccessDeniedException")
        void findAndModify_crossTenantTarget_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("societyId").is("soc-victim"));

                assertThatThrownBy(() -> template.applyTenantFilter(query, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");
        }

        // ── 3. AGGREGATION & PIPELINE ATTACKS ──

        @Test
        @DisplayName("Aggregation with malicious $match: Throws AccessDeniedException")
        void aggregation_withMaliciousMatch_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Aggregation maliciousAggregation = Aggregation.newAggregation(
                                Aggregation.match(Criteria.where("societyId").is("soc-hacker")),
                                Aggregation.group("category").count().as("total"));

                assertThatThrownBy(() -> template.validateAggregationPipeline(maliciousAggregation, "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant aggregation violation");
        }

        @Test
        @DisplayName("Aggregation with malicious $lookup sub-pipeline: Throws AccessDeniedException")
        void aggregation_withMaliciousLookup_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Document subMatch = new Document("$match", new Document("societyId", "soc-hacker"));
                Document lookupDoc = new Document("$lookup", new Document("from", "complaints")
                                .append("pipeline", List.of(subMatch))
                                .append("as", "crossTenantComplaints"));

                Aggregation maliciousLookup = Aggregation.newAggregation(context -> lookupDoc);

                assertThatThrownBy(() -> template.validateAggregationPipeline(maliciousLookup, "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant lookup violation");
        }

        @Test
        @DisplayName("Aggregation pipeline: Prepends $match stage with authenticated societyId")
        void aggregation_prependsMatchStage() {
                TenantContext.setSocietyId("soc-alpha");

                Aggregation agg = Aggregation.newAggregation(
                                Aggregation.group("category").count().as("count"));

                Aggregation safeAgg = template.injectTenantToAggregation(agg, "soc-alpha");

                Document firstStage = safeAgg.getPipeline().getOperations().get(0)
                                .toPipelineStages(Aggregation.DEFAULT_CONTEXT).get(0);
                assertThat(firstStage.containsKey("$match")).isTrue();
                Document matchDoc = firstStage.get("$match", Document.class);
                assertThat(matchDoc.get("societyId")).isEqualTo("soc-alpha");
        }

        // ── 4. ENTITY PERSISTENCE MUTATIONS ──

        @Test
        @DisplayName("Entity with forged societyId: Throws AccessDeniedException on save")
        void entity_withForgedSocietyId_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Complaint forgedComplaint = Complaint.builder()
                                .societyId("soc-hacker")
                                .title("Exploit attempt")
                                .build();

                assertThatThrownBy(() -> template.enforceTenantOnEntity(forgedComplaint, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant mutation violation");
        }

        @Test
        @DisplayName("Entity with missing societyId: Automatically stamps active tenant")
        void entity_withMissingSocietyId_autoPopulatesTenant() {
                TenantContext.setSocietyId("soc-alpha");

                Complaint newComplaint = Complaint.builder()
                                .title("New Water Leakage")
                                .build();

                template.enforceTenantOnEntity(newComplaint, "complaints");

                assertThat(newComplaint.getSocietyId()).isEqualTo("soc-alpha");
        }

        // ── 5. ASYNC TASK PROPAGATION & CLEANUP ──

        @Test
        @DisplayName("Async task with tenant propagation: Copies context to worker thread")
        void asyncTask_propagatesTenantContext() throws ExecutionException, InterruptedException, TimeoutException {
                TenantContext.setSocietyId("soc-alpha");
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("user@alpha.com", "pass", List.of()));

                AsyncConfig asyncConfig = new AsyncConfig();
                TaskExecutor executor = asyncConfig.taskExecutor();

                AtomicReference<String> workerTenant = new AtomicReference<>();
                AtomicReference<String> workerAuth = new AtomicReference<>();
                CompletableFuture<Void> future = new CompletableFuture<>();

                executor.execute(() -> {
                        workerTenant.set(TenantContext.getSocietyId());
                        if (SecurityContextHolder.getContext().getAuthentication() != null) {
                                workerAuth.set(SecurityContextHolder.getContext().getAuthentication().getName());
                        }
                        future.complete(null);
                });

                future.get(5, TimeUnit.SECONDS);

                assertThat(workerTenant.get()).isEqualTo("soc-alpha");
                assertThat(workerAuth.get()).isEqualTo("user@alpha.com");
        }

        @Test
        @DisplayName("Async task after context cleanup: Clears thread-local to prevent worker pollution")
        void asyncTask_cleansUpContextAfterExecution()
                        throws ExecutionException, InterruptedException, TimeoutException {
                TenantContext.setSocietyId("soc-beta");

                AsyncConfig asyncConfig = new AsyncConfig();
                TaskExecutor executor = asyncConfig.taskExecutor();

                AtomicReference<Boolean> workerCleanAfterRun = new AtomicReference<>();
                CompletableFuture<Void> future = new CompletableFuture<>();

                executor.execute(() -> {
                        // Task executes under soc-beta
                        assertThat(TenantContext.getSocietyId()).isEqualTo("soc-beta");
                });

                // Next task on the same pool executor should not retain previous context if
                // submitted without context
                TenantContext.clear();
                executor.execute(() -> {
                        workerCleanAfterRun.set(TenantContext.getSocietyId() == null);
                        future.complete(null);
                });

                future.get(5, TimeUnit.SECONDS);
                assertThat(workerCleanAfterRun.get()).isTrue();
        }

        // ── 6. SCHEDULED & SCOPED EXECUTION ──

        @Test
        @DisplayName("Scheduled runAsTenant(): Sets and reliably restores tenant context")
        void scheduled_runAsTenant_setsAndRestoresContext() {
                TenantContext.clear();

                TenantContext.runAsTenant("soc-gamma", () -> {
                        assertThat(TenantContext.getSocietyId()).isEqualTo("soc-gamma");
                });

                assertThat(TenantContext.getSocietyId()).isNull();
        }

        @Test
        @DisplayName("Scheduled callAsTenant(): Returns computed result and cleans context")
        void scheduled_callAsTenant_returnsResultAndRestoresContext() throws Exception {
                TenantContext.clear();

                String result = TenantContext.callAsTenant("soc-delta", () -> {
                        assertThat(TenantContext.getSocietyId()).isEqualTo("soc-delta");
                        return "SUCCESS";
                });

                assertThat(result).isEqualTo("SUCCESS");
                assertThat(TenantContext.getSocietyId()).isNull();
        }

        // ── 7. FAIL-CLOSED, SYSTEM & PLATFORM-ADMIN MODES ──

        @Test
        @DisplayName("Fail-closed: Missing TenantContext throws AccessDeniedException for authenticated tenant users and unscoped callers")
        void missingTenantContext_failsClosedForAuthenticatedAndUnscopedCallers() {
                // Case 1: Authenticated tenant user (ROLE_RESIDENT) with null, empty, and blank
                // TenantContext
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("resident@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_RESIDENT"))));

                for (String missing : new String[] { null, "", "   " }) {
                        if (missing == null) {
                                TenantContext.clear();
                        } else {
                                TenantContext.setSocietyId(missing);
                        }

                        Query query = new Query(Criteria.where("status").is("OPEN"));
                        org.springframework.data.mongodb.core.query.Update update = new org.springframework.data.mongodb.core.query.Update()
                                        .set("status", "CLOSED");
                        Complaint complaint = Complaint.builder().title("Test").societyId("soc-alpha").build();
                        Aggregation agg = Aggregation
                                        .newAggregation(Aggregation.match(Criteria.where("status").is("OPEN")));

                        assertThatThrownBy(() -> template.find(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findById("c1", Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findOne(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findDistinct(query, "title", "complaints", Complaint.class,
                                        String.class)).isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.count(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.exists(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.updateFirst(query, update, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.updateMulti(query, update, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.upsert(query, update, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findAndModify(query, update, null, Complaint.class,
                                        "complaints")).isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findAndRemove(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findAllAndRemove(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findAndReplace(query, complaint, null, Complaint.class,
                                        "complaints", Complaint.class)).isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.remove(query, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.remove(complaint, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.save(complaint, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.insert(complaint, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.insertAll(List.of(complaint)))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.aggregate(agg, "complaints", Document.class))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.aggregate(
                                        Aggregation.newAggregation(Complaint.class,
                                                        Aggregation.match(Criteria.where("status").is("OPEN"))),
                                        "complaints", Document.class)).isInstanceOf(AccessDeniedException.class);
                }

                // Case 2: Unauthenticated caller WITHOUT runAsSystem() also fails closed
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                Query q = new Query(Criteria.where("status").is("OPEN"));
                assertThatThrownBy(() -> template.applyTenantFilter(q, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Missing TenantContext");

                // Case 3: Controlled runAsSystem() permits unauthenticated system query and
                // restores scope cleanly
                TenantContext.runAsSystem(() -> {
                        Query sysQuery = new Query(Criteria.where("status").is("OPEN"));
                        template.applyTenantFilter(sysQuery, Complaint.class, "complaints");
                        assertThat(sysQuery.getQueryObject().containsKey("societyId")).isFalse();
                });
                assertThat(TenantContext.isSystemScope()).isFalse();

                // Case 4: runAsSystem() must NOT bypass isolation when an authenticated tenant
                // user is active
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("resident@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_RESIDENT"))));
                assertThatThrownBy(() -> TenantContext.runAsSystem(
                                () -> template.applyTenantFilter(new Query(), Complaint.class, "complaints")))
                                .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("Collection name confusion: Complaint targeting 'societies' collection remains tenant-scoped")
        void collectionConfusion_complaintInSocieties_remainsTenantScoped() {
                TenantContext.clear();
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("resident@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_RESIDENT"))));

                assertThatThrownBy(() -> template.applyTenantFilter(new Query(), Complaint.class, "societies"))
                                .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("Update mutation guard: Blocks $set, $setOnInsert, $unset, and $rename on societyId")
        void updateMutation_changingSocietyId_throwsAccessDenied() {
                var setOther = new org.springframework.data.mongodb.core.query.Update().set("societyId", "soc-victim");
                var setOnInsertOther = new org.springframework.data.mongodb.core.query.Update().setOnInsert("societyId",
                                "soc-victim");
                var unsetTenant = new org.springframework.data.mongodb.core.query.Update().unset("societyId");
                var renameTenant = new org.springframework.data.mongodb.core.query.Update().rename("societyId",
                                "oldSociety");

                for (var u : List.of(setOther, setOnInsertOther, unsetTenant, renameTenant)) {
                        assertThatThrownBy(() -> template.validateTenantUpdate(u, "soc-alpha"))
                                        .isInstanceOf(AccessDeniedException.class)
                                        .hasMessageContaining("Cross-tenant mutation violation");
                }
        }

        @Test
        @DisplayName("Logical query & nested aggregation injection: Blocks $or/$and/$unionWith/$facet/$graphLookup cross-tenant targeting")
        void logicalAndNestedAggregation_crossTenant_blockedAndScoped() {
                TenantContext.setSocietyId("soc-alpha");

                Query orAttack = new org.springframework.data.mongodb.core.query.BasicQuery(
                                "{ $or: [ { status: 'OPEN' }, { societyId: 'soc-victim' } ] }");
                assertThatThrownBy(() -> template.applyTenantFilter(orAttack, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                Document unionAttack = new Document("$unionWith", new Document("coll", "complaints")
                                .append("pipeline", List
                                                .of(new Document("$match", new Document("societyId", "soc-victim")))));
                assertThatThrownBy(() -> template
                                .validateAggregationPipeline(Aggregation.newAggregation(c -> unionAttack), "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class);

                Document facetAttack = new Document("$facet", new Document("branch",
                                List.of(new Document("$match",
                                                new Document("societyId", new Document("$ne", "soc-alpha"))))));
                assertThatThrownBy(() -> template
                                .validateAggregationPipeline(Aggregation.newAggregation(c -> facetAttack), "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class);

                // Unscoped $lookup, $unionWith, and $graphLookup get automatic tenant filters
                // injected
                Document unscopedLookup = new Document("$lookup", new Document("from", "complaints")
                                .append("pipeline", List.of(new Document("$match", new Document("status", "OPEN"))))
                                .append("as", "related"));
                Document unscopedUnion = new Document("$unionWith", "complaints");
                Document unscopedGraph = new Document("$graphLookup", new Document("from", "users")
                                .append("startWith", "$createdBy").append("connectFromField", "id")
                                .append("connectToField", "id").append("as", "g"));

                Aggregation scoped = template.injectTenantToAggregation(
                                Aggregation.newAggregation(c -> unscopedLookup, c -> unscopedUnion, c -> unscopedGraph),
                                "soc-alpha");
                List<Document> stages = scoped.toPipeline(Aggregation.DEFAULT_CONTEXT);
                assertThat(stages.get(0).get("$match", Document.class).getString("societyId")).isEqualTo("soc-alpha");
                assertThat(((List<Document>) stages.get(1).get("$lookup", Document.class).get("pipeline"))
                                .get(0).get("$match", Document.class).getString("societyId")).isEqualTo("soc-alpha");
                assertThat(((List<Document>) stages.get(2).get("$unionWith", Document.class).get("pipeline"))
                                .get(0).get("$match", Document.class).getString("societyId")).isEqualTo("soc-alpha");
                assertThat(stages.get(3).get("$graphLookup", Document.class)
                                .get("restrictSearchWithMatch", Document.class).getString("societyId"))
                                .isEqualTo("soc-alpha");
        }

        @Test
        @DisplayName("Raw Document persistence and entity removal enforce tenant isolation")
        void rawDocumentAndRemoval_enforceTenant() {
                TenantContext.setSocietyId("soc-alpha");

                Document foreignDoc = new Document("title", "Forged").append("societyId", "soc-victim");
                assertThatThrownBy(() -> template.enforceTenantOnEntity(foreignDoc, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                Document blankDoc = new Document("title", "Own");
                template.enforceTenantOnEntity(blankDoc, "complaints");
                assertThat(blankDoc.getString("societyId")).isEqualTo("soc-alpha");

                Complaint noTenantComplaint = Complaint.builder().title("Missing tenant").build();
                assertThatThrownBy(() -> template.verifyEntityTenantForRemoval(noTenantComplaint, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.verifyEntityTenantForRemoval(foreignDoc, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("Non-tenant collection (societies): Exempt from query filtering")
        void nonTenantCollection_societies_isExemptFromFilter() {
                TenantContext.setSocietyId("soc-alpha");

                Query query = new Query(Criteria.where("name").is("Green Valley"));
                template.applyTenantFilter(query, Society.class, "societies");

                Document queryObject = query.getQueryObject();
                assertThat(queryObject.containsKey("societyId")).isFalse();
        }

        // ── 8. PENETRATION & INJECTION RESISTANCE ──

        @Test
        @DisplayName("Penetration Test: NoSQL operator injection ($ne, $exists, $regex, $in) in query triggers AccessDeniedException")
        void penetrationTest_noSqlOperatorInjection_inQuery_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                // Attack 1: $ne operator injection attempt to bypass tenant filter
                Query queryNe = new org.springframework.data.mongodb.core.query.BasicQuery(
                                "{ societyId: { $ne: 'soc-random' } }");
                assertThatThrownBy(() -> template.applyTenantFilter(queryNe, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Prohibited operator in tenant criteria: [$ne]");

                // Attack 2: $exists operator injection
                Query queryExists = new org.springframework.data.mongodb.core.query.BasicQuery(
                                "{ societyId: { $exists: true } }");
                assertThatThrownBy(() -> template.applyTenantFilter(queryExists, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Prohibited operator in tenant criteria: [$exists]");

                // Attack 3: $in array injection attempt
                Query queryIn = new org.springframework.data.mongodb.core.query.BasicQuery(
                                "{ societyId: { $in: ['soc-alpha', 'soc-victim'] } }");
                assertThatThrownBy(() -> template.applyTenantFilter(queryIn, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Prohibited operator in tenant criteria: [$in]");
        }

        @Test
        @DisplayName("Penetration Test: NoSQL operator injection in aggregation $match triggers AccessDeniedException")
        void penetrationTest_noSqlOperatorInjection_inAggregationMatch_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Document injectedMatch = new Document("$match",
                                new Document("societyId", new Document("$ne", "soc-alpha")));
                Aggregation maliciousAgg = Aggregation.newAggregation(context -> injectedMatch);

                assertThatThrownBy(() -> template.validateAggregationPipeline(maliciousAgg, "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Pipeline $match on societyId must be an exact string match");
        }

        @Test
        @DisplayName("Penetration Test: NoSQL operator injection in aggregation $lookup subpipeline triggers AccessDeniedException")
        void penetrationTest_noSqlOperatorInjection_inLookupSubpipeline_throwsAccessDenied() {
                TenantContext.setSocietyId("soc-alpha");

                Document injectedSubMatch = new Document("$match",
                                new Document("societyId", new Document("$ne", "soc-alpha")));
                Document maliciousLookup = new Document("$lookup", new Document("from", "complaints")
                                .append("pipeline", List.of(injectedSubMatch))
                                .append("as", "crossTenantComplaints"));

                Aggregation maliciousAgg = Aggregation.newAggregation(context -> maliciousLookup);

                assertThatThrownBy(() -> template.validateAggregationPipeline(maliciousAgg, "soc-alpha"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Sub-pipeline $match on societyId must be an exact string match");
        }

        @Test
        @DisplayName("Penetration Test: Cross-tenant query blocked for standard ADMIN but permitted for PLATFORM_ADMIN")
        void penetrationTest_platformAdmin_allowedCrossTenant_regularAdminBlocked() {
                TenantContext.setSocietyId("soc-alpha");

                // Case 1: Standard ROLE_ADMIN attempts cross-tenant query -> BLOCKED
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("admin@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

                Query crossTenantQuery = new Query(Criteria.where("societyId").is("soc-victim"));
                assertThatThrownBy(() -> template.applyTenantFilter(crossTenantQuery, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class)
                                .hasMessageContaining("Cross-tenant query violation");

                // Case 2: Platform Admin (ROLE_PLATFORM_ADMIN) performs cross-tenant query ->
                // PERMITTED
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("platformadmin@system.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));

                // Must execute cleanly without throwing
                template.applyTenantFilter(crossTenantQuery, Complaint.class, "complaints");
                assertThat(crossTenantQuery.getQueryObject().get("societyId")).isEqualTo("soc-victim");
        }

        @Test
        @DisplayName("Execution surface audit: Raw/privileged MongoOperations APIs and $merge/$out are rejected under tenant scope")
        void rawAndPrivilegedOperations_andMergeOut_areRejectedUnderTenantScope() {
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("admin@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                TenantContext.setSocietyId("soc-alpha");

                assertThatThrownBy(() -> template.execute(db -> null)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.execute(Complaint.class, col -> null))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.execute("complaints", col -> null))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.executeCommand("{ ping: 1 }"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.executeCommand(new Document("ping", 1)))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.executeCommand(new Document("ping", 1),
                                com.mongodb.ReadPreference.primary())).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.bulkOps(
                                org.springframework.data.mongodb.core.BulkOperations.BulkMode.UNORDERED,
                                Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.mapReduce(new Query(), "complaints", "map", "reduce", null,
                                Document.class)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.mapReduce(new Query(), Complaint.class, "complaints", "map", "reduce",
                                null, Document.class)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(
                                () -> template.geoNear(org.springframework.data.mongodb.core.query.NearQuery.near(0, 0),
                                                Complaint.class, "complaints", Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.scriptOps()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template
                                .withSession(org.mockito.Mockito.mock(com.mongodb.client.ClientSession.class)))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.withSession(com.mongodb.ClientSessionOptions.builder().build()))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.createCollection(Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.createCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.dropCollection(Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.dropCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                Document outStage = new Document("$out", "other_collection");
                Document mergeStage = new Document("$merge", new Document("into", "complaints"));
                Document nestedMerge = new Document("$facet", new Document("b", List.of(mergeStage)));
                for (Document stage : List.of(outStage, mergeStage, nestedMerge)) {
                        assertThatThrownBy(() -> template.aggregate(Aggregation.newAggregation(c -> stage),
                                        "complaints", Document.class))
                                        .isInstanceOf(AccessDeniedException.class)
                                        .hasMessageContaining("prohibited under tenant scope");
                        assertThatThrownBy(() -> template.aggregateStream(Aggregation.newAggregation(c -> stage),
                                        "complaints", Document.class))
                                        .isInstanceOf(AccessDeniedException.class)
                                        .hasMessageContaining("prohibited under tenant scope");
                }

                // Cross-tenant query attacks on stream, scroll, executeQuery, replace, and
                // aggregateStream
                Query evilQuery = new Query(Criteria.where("societyId").is("soc-victim"));
                assertThatThrownBy(() -> template.stream(evilQuery, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.scroll(evilQuery, Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.executeQuery(evilQuery, "complaints", doc -> {
                })).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.replace(evilQuery, Complaint.builder().societyId("soc-alpha").build(),
                                org.springframework.data.mongodb.core.ReplaceOptions.none(), "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.replace(new Query(),
                                Complaint.builder().societyId("soc-victim").build(),
                                org.springframework.data.mongodb.core.ReplaceOptions.none(), "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.aggregateStream(
                                Aggregation.newAggregation(Complaint.class,
                                                Aggregation.match(Criteria.where("societyId").is("soc-victim"))),
                                "complaints", Document.class)).isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("Nested TenantContext scopes: System and tenant scopes restore cleanly including on exception")
        void nestedSystemAndTenantScopes_restoreAccurately() {
                TenantContext.clear();

                TenantContext.runAsSystem(() -> {
                        assertThat(TenantContext.isSystemScope()).isTrue();
                        assertThat(TenantContext.getSocietyId()).isNull();

                        TenantContext.runAsTenant("soc-A", () -> {
                                assertThat(TenantContext.isSystemScope()).isFalse();
                                assertThat(TenantContext.getSocietyId()).isEqualTo("soc-A");

                                assertThatThrownBy(() -> TenantContext.runAsTenant("soc-B", () -> {
                                        assertThat(TenantContext.getSocietyId()).isEqualTo("soc-B");
                                        throw new IllegalStateException("inner boom");
                                })).isInstanceOf(IllegalStateException.class);

                                assertThat(TenantContext.getSocietyId()).isEqualTo("soc-A");
                                assertThat(TenantContext.isSystemScope()).isFalse();
                        });

                        assertThat(TenantContext.isSystemScope()).isTrue();
                        assertThat(TenantContext.getSocietyId()).isNull();
                });

                assertThat(TenantContext.isSystemScope()).isFalse();
                assertThat(TenantContext.getSocietyId()).isNull();

                TenantContext.runAsTenant("soc-outer", () -> {
                        assertThatThrownBy(() -> TenantContext.runAsSystem(() -> {
                                assertThat(TenantContext.isSystemScope()).isTrue();
                                assertThat(TenantContext.getSocietyId()).isNull();
                                throw new RuntimeException("sys boom");
                        })).isInstanceOf(RuntimeException.class);
                        assertThat(TenantContext.isSystemScope()).isFalse();
                        assertThat(TenantContext.getSocietyId()).isEqualTo("soc-outer");
                });

                assertThat(TenantContext.isSystemScope()).isFalse();
                assertThat(TenantContext.getSocietyId()).isNull();
        }

        @Test
        @DisplayName("AggregationUpdate guard: Rejects pipeline updates ($set, $unset, nested expressions) and custom UpdateDefinition under tenant scope")
        void aggregationUpdateAndNonStandardUpdates_areRejectedUnderTenantScope() {
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("admin@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                TenantContext.setSocietyId("soc-alpha");

                var setSociety = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                                .set("societyId").toValue("soc-victim");
                var unsetSociety = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                                .unset("societyId");
                var nestedExpr = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                                .set("societyId")
                                .toValue(org.springframework.data.mongodb.core.aggregation.ConditionalOperators
                                                .when(Criteria.where("status").is("OPEN"))
                                                .then("soc-victim")
                                                .otherwise("soc-alpha"));
                var customUpdate = new org.springframework.data.mongodb.core.query.UpdateDefinition() {
                        @Override
                        public Boolean isIsolated() {
                                return false;
                        }

                        @Override
                        public Document getUpdateObject() {
                                return new Document();
                        }

                        @Override
                        public boolean modifies(String key) {
                                return "societyId".equals(key);
                        }

                        @Override
                        public void inc(String key) {
                        }

                        @Override
                        public List<ArrayFilter> getArrayFilters() {
                                return List.of();
                        }
                };

                Query q = new Query(Criteria.where("status").is("OPEN"));
                for (var u : List.of(setSociety, unsetSociety, nestedExpr, customUpdate)) {
                        assertThatThrownBy(() -> template.validateTenantUpdate(u, "soc-alpha"))
                                        .isInstanceOf(AccessDeniedException.class)
                                        .hasMessageContaining("Cross-tenant mutation violation");
                        assertThatThrownBy(() -> template.updateFirst(q, u, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.updateMulti(q, u, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.upsert(q, u, Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.findAndModify(q, u,
                                        org.springframework.data.mongodb.core.FindAndModifyOptions.options(),
                                        Complaint.class, "complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                }

                // Normal tenant-scoped Update still passes validation cleanly
                var normalUpdate = new org.springframework.data.mongodb.core.query.Update().set("status", "RESOLVED");
                template.validateTenantUpdate(normalUpdate, "soc-alpha");
        }

        @Test
        @DisplayName("Raw handle accessors are disabled across all scopes; metadata ops require privileged scope")
        void rawDatabaseAccessorsAndAdminOps_requirePrivilegedScope() {
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("admin@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                TenantContext.setSocietyId("soc-alpha");

                assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getMongoDatabaseFactory()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps(Complaint.class)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps("complaints")).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps("complaints", Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps(Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps(Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollectionNames()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.collectionExists(Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.collectionExists("complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                // Missing context (unauthenticated outside runAsSystem) also denied
                SecurityContextHolder.clearContext();
                TenantContext.clear();
                assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getMongoDatabaseFactory()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps(Complaint.class)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollectionNames()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.collectionExists("complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                // Raw handles remain disabled even for PLATFORM_ADMIN to prevent handle escape
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("ops@platform.in", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
                assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getMongoDatabaseFactory()).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.getCollection("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps(Complaint.class)).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps("complaints")).isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.indexOps("complaints", Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps(Complaint.class))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps("complaints"))
                                .isInstanceOf(AccessDeniedException.class);
                assertThatThrownBy(() -> template.searchIndexOps(Complaint.class, "complaints"))
                                .isInstanceOf(AccessDeniedException.class);

                // Raw handles remain disabled even under unauthenticated runAsSystem to prevent
                // handle escape
                SecurityContextHolder.clearContext();
                TenantContext.runAsSystem(() -> {
                        assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.getMongoDatabaseFactory())
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.getCollection("complaints"))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.indexOps(Complaint.class))
                                        .isInstanceOf(AccessDeniedException.class);
                        assertThatThrownBy(() -> template.searchIndexOps(Complaint.class))
                                        .isInstanceOf(AccessDeniedException.class);
                });
        }

        @Test
        @DisplayName("executeQuery suspends INTERNAL_DEPTH for custom CursorPreparer and keeps internal helpers private")
        void executeQuery_suspendsInternalDepthForCursorPreparer_andHelpersStayPrivate() throws Exception {
                // Confirm privilege/isolation helpers are not package-accessible
                for (var method : MultiTenantMongoTemplate.class.getDeclaredMethods()) {
                        if (java.util.Set.of(
                                        "withInternalExecution",
                                        "withInternalExecutionVoid",
                                        "withSuspendedInternalExecution",
                                        "withSuspendedInternalExecutionVoid",
                                        "wrapCallbackHandler",
                                        "wrapCursorPreparer").contains(method.getName())) {
                                assertThat(java.lang.reflect.Modifier.isPrivate(method.getModifiers()))
                                                .as("Helper %s must remain private", method.getName())
                                                .isTrue();
                        }
                }

                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken("admin@alpha.com", "pass",
                                                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                TenantContext.setSocietyId("soc-alpha");

                com.mongodb.client.MongoDatabase db = org.mockito.Mockito.mock(com.mongodb.client.MongoDatabase.class);
                @SuppressWarnings("unchecked")
                com.mongodb.client.MongoCollection<Document> col = org.mockito.Mockito
                                .mock(com.mongodb.client.MongoCollection.class);
                @SuppressWarnings("unchecked")
                com.mongodb.client.FindIterable<Document> iterable = org.mockito.Mockito
                                .mock(com.mongodb.client.FindIterable.class);
                @SuppressWarnings("unchecked")
                com.mongodb.client.MongoCursor<Document> cursor = org.mockito.Mockito
                                .mock(com.mongodb.client.MongoCursor.class);

                org.mockito.Mockito.when(mongoDatabaseFactory.getMongoDatabase()).thenReturn(db);
                org.mockito.Mockito.when(db.getCollection("complaints", Document.class)).thenReturn(col);
                org.mockito.Mockito.when(col.withReadPreference(com.mongodb.ReadPreference.primary())).thenReturn(col);
                org.mockito.Mockito.when(col.find(
                                org.mockito.ArgumentMatchers.any(org.bson.conversions.Bson.class),
                                org.mockito.ArgumentMatchers.eq(Document.class))).thenReturn(iterable);
                org.mockito.Mockito.when(iterable.projection(org.mockito.ArgumentMatchers.any())).thenReturn(iterable);
                org.mockito.Mockito.when(iterable.iterator()).thenReturn(cursor);
                org.mockito.Mockito.when(cursor.hasNext()).thenReturn(false);

                java.util.concurrent.atomic.AtomicBoolean hasReadPrefRan = new java.util.concurrent.atomic.AtomicBoolean(
                                false);
                java.util.concurrent.atomic.AtomicBoolean getReadPrefRan = new java.util.concurrent.atomic.AtomicBoolean(
                                false);
                java.util.concurrent.atomic.AtomicBoolean prepareRan = new java.util.concurrent.atomic.AtomicBoolean(
                                false);

                org.springframework.data.mongodb.core.CursorPreparer custom = new org.springframework.data.mongodb.core.CursorPreparer() {
                        private void assertNoInternalPrivilege() {
                                assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
                                assertThatThrownBy(() -> template.getMongoDatabaseFactory())
                                                .isInstanceOf(AccessDeniedException.class);
                                assertThatThrownBy(() -> template.getCollection("complaints"))
                                                .isInstanceOf(AccessDeniedException.class);
                                assertThatThrownBy(() -> template.executeCommand("{ ping: 1 }"))
                                                .isInstanceOf(AccessDeniedException.class);
                                assertThatThrownBy(() -> template.execute("complaints", c -> null))
                                                .isInstanceOf(AccessDeniedException.class);
                        }

                        @Override
                        public boolean hasReadPreference() {
                                hasReadPrefRan.set(true);
                                assertNoInternalPrivilege();
                                return true;
                        }

                        @Override
                        public com.mongodb.ReadPreference getReadPreference() {
                                getReadPrefRan.set(true);
                                assertNoInternalPrivilege();
                                return com.mongodb.ReadPreference.primary();
                        }

                        @Override
                        public com.mongodb.client.FindIterable<Document> prepare(
                                        com.mongodb.client.FindIterable<Document> findIterable) {
                                prepareRan.set(true);
                                assertNoInternalPrivilege();
                                return findIterable;
                        }
                };

                template.executeQuery(new Query(), "complaints", doc -> {
                }, custom);

                assertThat(hasReadPrefRan.get()).isTrue();
                assertThat(getReadPrefRan.get()).isTrue();
                assertThat(prepareRan.get()).isTrue();
        }
}
