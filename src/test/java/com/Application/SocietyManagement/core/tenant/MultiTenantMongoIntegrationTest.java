package com.Application.SocietyManagement.core.tenant;

import com.Application.SocietyManagement.complaint.entity.Complaint;
import com.Application.SocietyManagement.complaint.enums.ComplaintCategory;
import com.Application.SocietyManagement.complaint.enums.ComplaintStatus;
import com.Application.SocietyManagement.society.entity.Society;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.convert.DefaultDbRefResolver;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.mongodb.core.query.BasicQuery;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Integration: Real MongoDB Fail-Closed Multi-Tenant Isolation Suite")
class MultiTenantMongoIntegrationTest {

    private static MongoClient mongoClient;
    private static MongoDatabaseFactory dbFactory;
    private static MappingMongoConverter mongoConverter;
    private static MongoMappingContext mongoMappingContext;
    private static MultiTenantMongoTemplate template;
    private static String dbName;

    private Complaint complaintA;
    private Complaint complaintB;

    @BeforeAll
    static void initMongo() {
        dbName = "society_mt_itest_" + UUID.randomUUID().toString().replace("-", "");
        MongoClient client = null;
        try {
            client = MongoClients.create("mongodb://localhost:27017/?connectTimeoutMS=2000&serverSelectionTimeoutMS=2000");
            client.getDatabase(dbName).runCommand(new Document("ping", 1));
            mongoClient = client;
        } catch (Exception e) {
            if (client != null) {
                try {
                    client.close();
                } catch (Exception ignored) {
                }
            }
            Assumptions.abort("Local MongoDB not reachable for integration test: " + e.getMessage());
            return;
        }

        dbFactory = new SimpleMongoClientDatabaseFactory(mongoClient, dbName);
        org.springframework.data.mongodb.core.convert.MongoCustomConversions conversions =
                new org.springframework.data.mongodb.core.convert.MongoCustomConversions(List.of());
        mongoMappingContext = new MongoMappingContext();
        mongoMappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mongoMappingContext.afterPropertiesSet();
        mongoConverter = new MappingMongoConverter(
                new DefaultDbRefResolver(dbFactory), mongoMappingContext);
        mongoConverter.setCustomConversions(conversions);
        mongoConverter.afterPropertiesSet();
        template = new MultiTenantMongoTemplate(dbFactory, mongoConverter);
    }

    @AfterAll
    static void cleanupMongo() {
        if (mongoClient != null) {
            try {
                mongoClient.getDatabase(dbName).drop();
            } finally {
                mongoClient.close();
            }
        }
    }

    @BeforeEach
    void seedTenants() {
        TenantContext.runAsSystem(() -> {
            template.remove(new Query(), Complaint.class, "complaints");
            template.remove(new Query(), Society.class, "societies");
            complaintA = template.save(Complaint.builder()
                    .societyId("soc-A")
                    .title("Tenant A Leak")
                    .category(ComplaintCategory.PLUMBING)
                    .status(ComplaintStatus.OPEN)
                    .build(), "complaints");
            complaintB = template.save(Complaint.builder()
                    .societyId("soc-B")
                    .title("Tenant B Outage")
                    .category(ComplaintCategory.ELECTRICAL)
                    .status(ComplaintStatus.OPEN)
                    .build(), "complaints");
            template.save(Society.builder().name("Society A").registrationNumber("REG-A").build(), "societies");
            template.save(Society.builder().name("Society B").registrationNumber("REG-B").build(), "societies");
        });
    }

    @AfterEach
    void clearContexts() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private void authenticateAsTenant(String email, String societyId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(email, "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        TenantContext.setSocietyId(societyId);
    }

    @Test
    @DisplayName("Reads: Tenant A cannot read, count, exists, or distinct Tenant B documents")
    void reads_strictlyIsolatedBetweenTenants() {
        authenticateAsTenant("admin@a.in", "soc-A");

        assertThat(template.find(new Query(), Complaint.class, "complaints"))
                .extracting(Complaint::getSocietyId).containsExactly("soc-A");
        assertThat(template.findById(complaintB.getId(), Complaint.class, "complaints")).isNull();
        assertThat(template.findOne(new Query(Criteria.where("_id").is(complaintB.getId())), Complaint.class, "complaints")).isNull();
        assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(1);
        assertThat(template.exists(new Query(Criteria.where("_id").is(complaintB.getId())), Complaint.class, "complaints")).isFalse();
        assertThat(template.findDistinct(new Query(), "title", "complaints", Complaint.class, String.class))
                .containsExactly("Tenant A Leak");
        assertThatThrownBy(() -> template.find(new Query(Criteria.where("societyId").is("soc-B")), Complaint.class, "complaints"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.find(new BasicQuery("{ $or: [ { status: 'OPEN' }, { societyId: 'soc-B' } ] }"), Complaint.class, "complaints"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Writes & Deletes: Tenant A cannot update, upsert, replace, save, insert, or remove Tenant B data")
    void writesAndDeletes_strictlyIsolatedBetweenTenants() {
        authenticateAsTenant("admin@a.in", "soc-A");

        // Unscoped updates touch only Tenant A
        template.updateMulti(new Query(), Update.update("status", ComplaintStatus.RESOLVED), Complaint.class, "complaints");
        template.updateFirst(new Query(Criteria.where("_id").is(complaintB.getId())),
                Update.update("title", "Hacked"), Complaint.class, "complaints");
        template.upsert(new Query(Criteria.where("title").is("Tenant A New")),
                Update.update("status", ComplaintStatus.OPEN), Complaint.class, "complaints");
        template.findAndModify(new Query(Criteria.where("_id").is(complaintB.getId())),
                Update.update("title", "Hacked"), FindAndModifyOptions.options(), Complaint.class, "complaints");
        template.findAndReplace(new Query(Criteria.where("_id").is(complaintB.getId())),
                Complaint.builder().title("Replaced").build(), FindAndReplaceOptions.options(),
                Complaint.class, "complaints", Complaint.class);

        // Attempt to move Tenant A document into Tenant B
        assertThatThrownBy(() -> template.updateFirst(
                new Query(Criteria.where("_id").is(complaintA.getId())),
                new Update().set("societyId", "soc-B"), Complaint.class, "complaints"))
                .isInstanceOf(AccessDeniedException.class);

        // Attempt to save/insert/insertAll/remove Tenant B entity
        Complaint forged = Complaint.builder().societyId("soc-B").title("Forged").build();
        assertThatThrownBy(() -> template.save(forged, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.insert(forged, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.insertAll(List.of(forged))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.remove(complaintB, "complaints")).isInstanceOf(AccessDeniedException.class);

        // Unscoped remove touches only Tenant A
        template.remove(new Query(), Complaint.class, "complaints");

        SecurityContextHolder.clearContext();
        TenantContext.runAsSystem(() -> {
            List<Complaint> remaining = template.find(new Query(), Complaint.class, "complaints");
            assertThat(remaining).hasSize(1);
            assertThat(remaining.get(0).getId()).isEqualTo(complaintB.getId());
            assertThat(remaining.get(0).getTitle()).isEqualTo("Tenant B Outage");
            assertThat(remaining.get(0).getStatus()).isEqualTo(ComplaintStatus.OPEN);
        });
    }

    @Test
    @DisplayName("Aggregation & nested $lookup/$unionWith: Tenant A never sees Tenant B documents")
    void aggregationAndNestedPipelines_strictlyIsolatedOnRealMongo() {
        authenticateAsTenant("admin@a.in", "soc-A");

        // Unscoped aggregation
        AggregationResults<Document> basic = template.aggregate(
                Aggregation.newAggregation(Aggregation.project("title", "societyId")),
                "complaints", Document.class);
        assertThat(basic.getMappedResults()).extracting(d -> d.getString("societyId")).containsExactly("soc-A");

        // Unscoped $lookup into complaints must be auto-scoped to soc-A
        Document unscopedLookup = new Document("$lookup", new Document("from", "complaints")
                .append("pipeline", List.of(new Document("$match", new Document("status", "OPEN"))))
                .append("as", "joined"));
        AggregationResults<Document> lookupRes = template.aggregate(
                Aggregation.newAggregation(c -> unscopedLookup), "complaints", Document.class);
        assertThat(lookupRes.getMappedResults()).hasSize(1);
        List<Document> joined = lookupRes.getMappedResults().get(0).getList("joined", Document.class);
        assertThat(joined).extracting(d -> d.getString("societyId")).containsExactly("soc-A");

        // Unscoped $unionWith into complaints must be auto-scoped to soc-A
        Document unscopedUnion = new Document("$unionWith", "complaints");
        AggregationResults<Document> unionRes = template.aggregate(
                Aggregation.newAggregation(c -> unscopedUnion), "complaints", Document.class);
        assertThat(unionRes.getMappedResults()).extracting(d -> d.getString("societyId")).containsOnly("soc-A");

        // Malicious $match / $lookup targeting soc-B must throw AccessDeniedException
        assertThatThrownBy(() -> template.aggregate(
                Aggregation.newAggregation(Aggregation.match(Criteria.where("societyId").is("soc-B"))),
                "complaints", Document.class)).isInstanceOf(AccessDeniedException.class);
        Document evilLookup = new Document("$lookup", new Document("from", "complaints")
                .append("pipeline", List.of(new Document("$match", new Document("societyId", "soc-B"))))
                .append("as", "leak"));
        assertThatThrownBy(() -> template.aggregate(
                Aggregation.newAggregation(c -> evilLookup), "complaints", Document.class))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Missing TenantContext fails closed on real MongoDB for authenticated tenant user and unscoped caller")
    void missingTenantContext_failsClosedAgainstRealMongo() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin@a.in", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        TenantContext.clear();

        assertThatThrownBy(() -> template.find(new Query(), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.findOne(new Query(), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.count(new Query(), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.exists(new Query(), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.updateFirst(new Query(), Update.update("title", "X"), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.remove(new Query(), Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.save(Complaint.builder().societyId("soc-A").title("X").build(), "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.insert(Complaint.builder().societyId("soc-A").title("X").build(), "complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.aggregate(Aggregation.newAggregation(Aggregation.project("title")), "complaints", Document.class)).isInstanceOf(AccessDeniedException.class);

        // Even runAsSystem cannot bypass an authenticated tenant user
        assertThatThrownBy(() -> TenantContext.runAsSystem(() ->
                template.find(new Query(), Complaint.class, "complaints")))
                .isInstanceOf(AccessDeniedException.class);

        // Unauthenticated caller outside runAsSystem also fails closed
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> template.find(new Query(), Complaint.class, "complaints"))
                .isInstanceOf(AccessDeniedException.class);

        // Explicit PLATFORM_ADMIN and unauthenticated runAsSystem see both tenants
        TenantContext.runAsSystem(() ->
                assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(2));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("ops@platform.in", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
        assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(2);

        // Global societies collection remains readable without TenantContext
        SecurityContextHolder.clearContext();
        TenantContext.clear();
        assertThat(template.count(new Query(), Society.class, "societies")).isEqualTo(2);
    }

    @Test
    @DisplayName("Additional execution surfaces: stream, scroll, executeQuery, aggregateStream, replace, and $out/$merge on real MongoDB")
    void additionalMongoSurfaces_strictlyIsolatedOnRealMongo() {
        authenticateAsTenant("admin@a.in", "soc-A");

        try (var s = template.stream(new Query(), Complaint.class, "complaints")) {
            assertThat(s.map(Complaint::getSocietyId).toList()).containsExactly("soc-A");
        }
        assertThat(template.scroll(new Query().limit(10), Complaint.class, "complaints").getContent())
                .extracting(Complaint::getSocietyId).containsExactly("soc-A");

        java.util.List<String> executedIds = new java.util.ArrayList<>();
        template.executeQuery(new Query(), "complaints", doc -> executedIds.add(doc.getString("societyId")));
        assertThat(executedIds).containsExactly("soc-A");

        try (var aggStream = template.aggregateStream(
                Aggregation.newAggregation(Aggregation.project("societyId")), "complaints", Document.class)) {
            assertThat(aggStream.map(d -> d.getString("societyId")).toList()).containsExactly("soc-A");
        }

        // Replace targeting Tenant B does nothing and forged replacement entity throws
        template.replace(new Query(Criteria.where("_id").is(complaintB.getId())),
                Complaint.builder().societyId("soc-A").title("NoOp").build(),
                org.springframework.data.mongodb.core.ReplaceOptions.none(), "complaints");
        assertThatThrownBy(() -> template.aggregate(
                Aggregation.newAggregation(c -> new Document("$out", "leaked_out")), "complaints", Document.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.aggregate(
                Aggregation.newAggregation(c -> new Document("$merge", new Document("into", "complaints"))),
                "complaints", Document.class))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.bulkOps(
                org.springframework.data.mongodb.core.BulkOperations.BulkMode.UNORDERED, Complaint.class, "complaints"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.getCollection("complaints"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.executeCommand("{ ping: 1 }"))
                .isInstanceOf(AccessDeniedException.class);

        SecurityContextHolder.clearContext();
        TenantContext.runAsSystem(() -> {
            Complaint b = template.findById(complaintB.getId(), Complaint.class, "complaints");
            assertThat(b).isNotNull();
            assertThat(b.getTitle()).isEqualTo("Tenant B Outage");
        });
    }

    @Test
    @DisplayName("INTERNAL_DEPTH isolation & AggregationUpdate on real MongoDB: callbacks cannot invoke raw DB APIs and pipeline updates are blocked")
    void callbackPrivilegeIsolation_andAggregationUpdate_onRealMongo() {
        authenticateAsTenant("admin@a.in", "soc-A");

        // 1. DocumentCallbackHandler inside executeQuery must NOT inherit INTERNAL_DEPTH privilege
        java.util.concurrent.atomic.AtomicBoolean callbackInvoked = new java.util.concurrent.atomic.AtomicBoolean(false);
        template.executeQuery(new Query(), "complaints", doc -> {
            callbackInvoked.set(true);
            assertThat(doc.getString("societyId")).isEqualTo("soc-A");
            assertThatThrownBy(() -> template.getCollection("complaints"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> template.executeCommand("{ ping: 1 }"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> template.execute("complaints", col -> null))
                    .isInstanceOf(AccessDeniedException.class);
        });
        assertThat(callbackInvoked.get()).isTrue();

        // 2. CursorPreparer in 4-arg executeQuery must NOT inherit INTERNAL_DEPTH privilege either
        java.util.concurrent.atomic.AtomicBoolean preparerInvoked = new java.util.concurrent.atomic.AtomicBoolean(false);
        template.executeQuery(new Query(), "complaints", doc -> {}, iterable -> {
            preparerInvoked.set(true);
            assertThatThrownBy(() -> template.getCollection("complaints"))
                    .isInstanceOf(AccessDeniedException.class);
            return iterable;
        });
        assertThat(preparerInvoked.get()).isTrue();

        // 3. AggregationUpdate rejected on real MongoDB while normal tenant-scoped Update succeeds
        var setOther = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                .set("societyId").toValue("soc-B");
        var unsetTenant = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                .unset("societyId");
        var nestedExpr = org.springframework.data.mongodb.core.aggregation.AggregationUpdate.update()
                .set("societyId").toValue(org.springframework.data.mongodb.core.aggregation.ConditionalOperators
                        .when(Criteria.where("status").is("OPEN")).then("soc-B").otherwise("soc-A"));

        for (var u : List.of(setOther, unsetTenant, nestedExpr)) {
            assertThatThrownBy(() -> template.updateFirst(new Query(), u, Complaint.class, "complaints"))
                    .isInstanceOf(AccessDeniedException.class);
        }

        // Normal Update modifies only Tenant A
        template.updateFirst(new Query(Criteria.where("status").is("OPEN")),
                Update.update("status", ComplaintStatus.RESOLVED), Complaint.class, "complaints");

        SecurityContextHolder.clearContext();
        TenantContext.runAsSystem(() -> {
            Complaint a = template.findById(complaintA.getId(), Complaint.class, "complaints");
            Complaint b = template.findById(complaintB.getId(), Complaint.class, "complaints");
            assertThat(a.getStatus()).isEqualTo(ComplaintStatus.RESOLVED);
            assertThat(a.getSocietyId()).isEqualTo("soc-A");
            assertThat(b.getStatus()).isEqualTo(ComplaintStatus.OPEN);
            assertThat(b.getSocietyId()).isEqualTo("soc-B");
        });
    }

    private void assertRawOperationsRejected() {
        assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.getMongoDatabaseFactory()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.getCollection("complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.executeCommand("{ ping: 1 }")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.execute("complaints", col -> null)).isInstanceOf(AccessDeniedException.class);
    }

    private void assertRawHandlesDisabled() {
        assertThatThrownBy(() -> template.getDb()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.getMongoDatabaseFactory()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.getCollection("complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.indexOps(Complaint.class)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.indexOps("complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.indexOps("complaints", Complaint.class)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.searchIndexOps(Complaint.class)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.searchIndexOps("complaints")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.searchIndexOps(Complaint.class, "complaints")).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Raw handle disabling, isolated MongoIndexInitializer, metadata ops, and all 5 lifecycle callbacks on real MongoDB")
    void rawDbAccessorsAdminOpsAndCallbacks_enforcedOnRealMongo() {
        // 1. Tenant A cannot obtain raw handles or schema metadata
        authenticateAsTenant("admin@a.in", "soc-A");
        assertRawHandlesDisabled();
        assertThatThrownBy(() -> template.getCollectionNames()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> template.collectionExists("complaints")).isInstanceOf(AccessDeniedException.class);

        // 2. Normal tenant-aware CRUD and count (which internally calls getMongoDatabaseFactory) still work
        assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(1);
        assertThat(template.findById(complaintB.getId(), Complaint.class, "complaints")).isNull();

        // 3. All 5 lifecycle callbacks must NOT inherit INTERNAL_DEPTH privilege
        java.util.concurrent.atomic.AtomicBoolean resolverRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean beforeConvertRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean beforeSaveRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean afterSaveRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean afterConvertRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        try {
            template.setWriteConcernResolver(action -> {
                resolverRan.set(true);
                assertRawOperationsRejected();
                return action.getDefaultWriteConcern();
            });
            org.springframework.data.mapping.callback.EntityCallbacks callbacks =
                    org.springframework.data.mapping.callback.EntityCallbacks.create(
                            (org.springframework.data.mongodb.core.mapping.event.BeforeConvertCallback<Complaint>) (entity, col) -> {
                                beforeConvertRan.set(true);
                                assertRawOperationsRejected();
                                return entity;
                            },
                            (org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback<Complaint>) (entity, doc, col) -> {
                                beforeSaveRan.set(true);
                                assertRawOperationsRejected();
                                return entity;
                            },
                            (org.springframework.data.mongodb.core.mapping.event.AfterSaveCallback<Complaint>) (entity, doc, col) -> {
                                afterSaveRan.set(true);
                                assertRawOperationsRejected();
                                return entity;
                            },
                            (org.springframework.data.mongodb.core.mapping.event.AfterConvertCallback<Complaint>) (entity, doc, col) -> {
                                afterConvertRan.set(true);
                                assertRawOperationsRejected();
                                return entity;
                            });
            template.setEntityCallbacks(callbacks);

            Complaint created = template.save(Complaint.builder().title("Callback Test").build(), "complaints");
            assertThat(created.getSocietyId()).isEqualTo("soc-A");
            assertThat(template.findById(created.getId(), Complaint.class, "complaints")).isNotNull();
            assertThat(resolverRan.get()).isTrue();
            assertThat(beforeConvertRan.get()).isTrue();
            assertThat(beforeSaveRan.get()).isTrue();
            assertThat(afterSaveRan.get()).isTrue();
            assertThat(afterConvertRan.get()).isTrue();
        } finally {
            template.setWriteConcernResolver(null);
            template.setEntityCallbacks(org.springframework.data.mapping.callback.EntityCallbacks.create());
        }

        // 4. Raw handles stay disabled even under PLATFORM_ADMIN and unauthenticated SYSTEM_SCOPE,
        // while non-escaping metadata/admin commands and global count continue working
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("ops@platform.in", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
        assertRawHandlesDisabled();
        assertThat(template.getCollectionNames()).contains("complaints", "societies");
        assertThat(template.collectionExists("complaints")).isTrue();
        assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(3);
        assertThat(template.executeCommand("{ ping: 1 }").getDouble("ok")).isEqualTo(1.0);

        SecurityContextHolder.clearContext();
        TenantContext.clear();
        TenantContext.runAsSystem(() -> {
            assertRawHandlesDisabled();
            assertThat(template.collectionExists("complaints")).isTrue();
            assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(3);
            assertThat(template.executeCommand("{ ping: 1 }").getDouble("ok")).isEqualTo(1.0);
        });

        // 5. Isolated MongoIndexInitializer creates indexes via MongoDatabaseFactory without MultiTenantMongoTemplate
        mongoMappingContext.getPersistentEntity(Complaint.class);
        new com.Application.SocietyManagement.core.config.MongoIndexInitializer(
                dbFactory, mongoConverter, mongoMappingContext)
                .run(new org.springframework.boot.DefaultApplicationArguments());
        java.util.List<Document> indexes = new java.util.ArrayList<>();
        dbFactory.getMongoDatabase().getCollection("complaints").listIndexes().into(indexes);
        assertThat(indexes).isNotEmpty();
    }

    @Test
    @DisplayName("Custom CursorPreparer cannot inherit INTERNAL_DEPTH privilege and preserves normal cursor preparation")
    void cursorPreparer_cannotInheritInternalDepth_andPreservesNormalBehavior() {
        authenticateAsTenant("admin@a.in", "soc-A");
        template.save(Complaint.builder().title("Tenant A Second").category(ComplaintCategory.OTHER)
                .status(ComplaintStatus.OPEN).build(), "complaints");
        assertThat(template.count(new Query(), Complaint.class, "complaints")).isEqualTo(2);

        java.util.concurrent.atomic.AtomicBoolean hasReadPrefRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean getReadPrefRan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean prepareRan = new java.util.concurrent.atomic.AtomicBoolean(false);

        org.springframework.data.mongodb.core.CursorPreparer customPreparer =
                new org.springframework.data.mongodb.core.CursorPreparer() {
                    @Override
                    public boolean hasReadPreference() {
                        hasReadPrefRan.set(true);
                        assertRawOperationsRejected();
                        return true;
                    }

                    @Override
                    public com.mongodb.ReadPreference getReadPreference() {
                        getReadPrefRan.set(true);
                        assertRawOperationsRejected();
                        return com.mongodb.ReadPreference.primary();
                    }

                    @Override
                    public com.mongodb.client.FindIterable<Document> prepare(
                            com.mongodb.client.FindIterable<Document> iterable) {
                        prepareRan.set(true);
                        assertRawOperationsRejected();
                        return iterable.limit(1);
                    }
                };

        java.util.List<String> societies = new java.util.ArrayList<>();
        template.executeQuery(new Query(), "complaints", doc -> societies.add(doc.getString("societyId")), customPreparer);

        assertThat(hasReadPrefRan.get()).isTrue();
        assertThat(getReadPrefRan.get()).isTrue();
        assertThat(prepareRan.get()).isTrue();
        assertThat(societies).containsExactly("soc-A");
    }
}
