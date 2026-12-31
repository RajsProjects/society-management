package com.Application.SocietyManagement.core.tenant;

import com.Application.SocietyManagement.society.entity.Society;
import com.mongodb.ReadPreference;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.WriteConcern;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import com.mongodb.ClientSessionOptions;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.domain.Window;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.CollectionCallback;
import org.springframework.data.mongodb.core.CollectionOptions;
import org.springframework.data.mongodb.core.CursorPreparer;
import org.springframework.data.mongodb.core.DbCallback;
import org.springframework.data.mongodb.core.DocumentCallbackHandler;
import org.springframework.data.mongodb.core.MongoAction;
import org.springframework.data.mongodb.core.WriteConcernResolver;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.index.SearchIndexOperations;
import org.springframework.data.mongodb.core.mapping.event.MongoMappingEvent;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReplaceOptions;
import org.springframework.data.mongodb.core.ScriptOperations;
import org.springframework.data.mongodb.core.SessionScoped;
import org.springframework.data.mongodb.core.ViewOptions;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.springframework.data.mongodb.core.aggregation.AggregationPipeline;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.aggregation.AggregationUpdate;
import org.springframework.data.mongodb.core.aggregation.TypedAggregation;
import org.springframework.data.mongodb.core.convert.MongoConverter;
import org.springframework.data.mongodb.core.mapreduce.MapReduceOptions;
import org.springframework.data.mongodb.core.mapreduce.MapReduceResults;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.NearQuery;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.core.query.UpdateDefinition;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Enterprise Level 2 Fail-Closed Multi-Tenant MongoTemplate.
 * Intercepts all tenant-scoped MongoOperations APIs (reads, streams, scroll,
 * count, exists, distinct, updates, upserts, replace, removes, aggregations,
 * aggregateStream, and persistence), rejects unsupported raw/privileged APIs
 * (bulkOps, mapReduce, geoNear, execute, executeCommand, getCollection,
 * scriptOps, withSession, DDL, $merge, $out) outside explicit PLATFORM_ADMIN
 * or unauthenticated system scopes, and fails closed on missing TenantContext.
 */
@Slf4j
public class MultiTenantMongoTemplate extends MongoTemplate {

    private static final String TENANT_KEY = "societyId";
    private static final Set<String> LOGICAL_QUERY_OPS = Set.of("$and", "$or", "$nor");
    private static final Set<String> ALLOWED_UPDATE_TENANT_OPS = Set.of("$set", "$setOnInsert");
    private static final ThreadLocal<Integer> INTERNAL_DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final Map<Class<?>, Field> TENANT_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Field NO_TENANT_FIELD;

    static {
        try {
            NO_TENANT_FIELD = MultiTenantMongoTemplate.class.getDeclaredField("NO_TENANT_FIELD");
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public MultiTenantMongoTemplate(MongoDatabaseFactory mongoDbFactory, MongoConverter mongoConverter) {
        super(mongoDbFactory, mongoConverter);
    }

    private <T> T withInternalExecution(Supplier<T> action) {
        int depth = INTERNAL_DEPTH.get();
        INTERNAL_DEPTH.set(depth + 1);
        try {
            return action.get();
        } finally {
            if (depth == 0) {
                INTERNAL_DEPTH.remove();
            } else {
                INTERNAL_DEPTH.set(depth);
            }
        }
    }

    private void withInternalExecutionVoid(Runnable action) {
        withInternalExecution(() -> {
            action.run();
            return null;
        });
    }

    private <T> T withSuspendedInternalExecution(Supplier<T> action) {
        int previous = INTERNAL_DEPTH.get();
        INTERNAL_DEPTH.remove();
        try {
            return action.get();
        } finally {
            if (previous > 0) {
                INTERNAL_DEPTH.set(previous);
            }
        }
    }

    private void withSuspendedInternalExecutionVoid(Runnable action) {
        withSuspendedInternalExecution(() -> {
            action.run();
            return null;
        });
    }

    private DocumentCallbackHandler wrapCallbackHandler(DocumentCallbackHandler delegate) {
        if (delegate == null) {
            return null;
        }
        return document -> withSuspendedInternalExecutionVoid(() -> delegate.processDocument(document));
    }

    private CursorPreparer wrapCursorPreparer(CursorPreparer delegate) {
        if (delegate == null) {
            return null;
        }
        return new CursorPreparer() {
            @Override
            public com.mongodb.client.FindIterable<Document> prepare(
                    com.mongodb.client.FindIterable<Document> iterable) {
                return withSuspendedInternalExecution(() -> delegate.prepare(iterable));
            }

            @Override
            public com.mongodb.client.FindIterable<Document> initiateFind(
                    MongoCollection<Document> collection,
                    java.util.function.Function<MongoCollection<Document>, com.mongodb.client.FindIterable<Document>> fallback) {
                return withSuspendedInternalExecution(() -> delegate.initiateFind(collection, fallback));
            }

            @Override
            public boolean hasReadPreference() {
                return withSuspendedInternalExecution(delegate::hasReadPreference);
            }

            @Override
            public ReadPreference getReadPreference() {
                return withSuspendedInternalExecution(delegate::getReadPreference);
            }
        };
    }

    @Override
    protected <E extends MongoMappingEvent<T>, T> E maybeEmitEvent(E event) {
        return withSuspendedInternalExecution(() -> super.maybeEmitEvent(event));
    }

    @Override
    protected <T> T maybeCallBeforeConvert(T object, String collection) {
        return withSuspendedInternalExecution(() -> super.maybeCallBeforeConvert(object, collection));
    }

    @Override
    protected <T> T maybeCallBeforeSave(T object, Document document, String collection) {
        return withSuspendedInternalExecution(() -> super.maybeCallBeforeSave(object, document, collection));
    }

    @Override
    protected <T> T maybeCallAfterSave(T object, Document document, String collection) {
        return withSuspendedInternalExecution(() -> super.maybeCallAfterSave(object, document, collection));
    }

    @Override
    protected <T> T maybeCallAfterConvert(T object, Document document, String collection) {
        return withSuspendedInternalExecution(() -> super.maybeCallAfterConvert(object, document, collection));
    }

    @Override
    public void setWriteConcernResolver(WriteConcernResolver writeConcernResolver) {
        if (writeConcernResolver == null) {
            super.setWriteConcernResolver(null);
            return;
        }
        super.setWriteConcernResolver(
                action -> withSuspendedInternalExecution(() -> writeConcernResolver.resolve(action)));
    }

    @Override
    protected WriteConcern prepareWriteConcern(MongoAction mongoAction) {
        return withSuspendedInternalExecution(() -> super.prepareWriteConcern(mongoAction));
    }

    private boolean isPrivilegedScope() {
        return isPlatformAdmin() || (TenantContext.isSystemScope() && !isAuthenticatedTenantUser());
    }

    private void requirePrivilegedScope(String operation) {
        if (!isPrivilegedScope()) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: Operation '" + operation
                            + "' is restricted to PLATFORM_ADMIN or controlled system scope");
        }
    }

    // ── RAW / PRIVILEGED / UNSUPPORTED TENANT SURFACES ──

    @Override
    public <T> T execute(DbCallback<T> action) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("execute(DbCallback)");
        }
        return super.execute(action);
    }

    @Override
    public <T> T execute(Class<?> entityClass, CollectionCallback<T> action) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("execute(Class, CollectionCallback)");
        }
        return super.execute(entityClass, action);
    }

    @Override
    public <T> T execute(String collectionName, CollectionCallback<T> action) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("execute(String, CollectionCallback)");
        }
        return super.execute(collectionName, action);
    }

    @Override
    public Document executeCommand(String jsonCommand) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("executeCommand");
        }
        return withInternalExecution(() -> super.executeCommand(jsonCommand));
    }

    @Override
    public Document executeCommand(Document command) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("executeCommand");
        }
        return withInternalExecution(() -> super.executeCommand(command));
    }

    @Override
    public Document executeCommand(Document command, ReadPreference readPreference) {
        if (INTERNAL_DEPTH.get() == 0) {
            requirePrivilegedScope("executeCommand");
        }
        return withInternalExecution(() -> super.executeCommand(command, readPreference));
    }

    private void denyRawHandleAccess(String operation) {
        throw new AccessDeniedException(
                "Tenant isolation violation: Raw handle accessor '" + operation
                        + "' is disabled on MultiTenantMongoTemplate; isolate infrastructure access in a dedicated component");
    }

    @Override
    public MongoCollection<Document> getCollection(String collectionName) {
        if (INTERNAL_DEPTH.get() == 0) {
            denyRawHandleAccess("getCollection");
        }
        return withInternalExecution(() -> super.getCollection(collectionName));
    }

    @Override
    public MongoDatabase getDb() {
        denyRawHandleAccess("getDb");
        return null;
    }

    @Override
    public MongoDatabaseFactory getMongoDatabaseFactory() {
        if (INTERNAL_DEPTH.get() == 0) {
            denyRawHandleAccess("getMongoDatabaseFactory");
        }
        return super.getMongoDatabaseFactory();
    }

    @Override
    public IndexOperations indexOps(String collectionName, Class<?> type) {
        denyRawHandleAccess("indexOps");
        return null;
    }

    @Override
    public SearchIndexOperations searchIndexOps(Class<?> entityType) {
        denyRawHandleAccess("searchIndexOps");
        return null;
    }

    @Override
    public SearchIndexOperations searchIndexOps(Class<?> entityType, String collectionName) {
        denyRawHandleAccess("searchIndexOps");
        return null;
    }

    @Override
    public Set<String> getCollectionNames() {
        requirePrivilegedScope("getCollectionNames");
        return withInternalExecution(super::getCollectionNames);
    }

    @Override
    public boolean collectionExists(String collectionName) {
        requirePrivilegedScope("collectionExists");
        return withInternalExecution(() -> super.collectionExists(collectionName));
    }

    @Override
    public BulkOperations bulkOps(BulkOperations.BulkMode mode, Class<?> entityType, String collectionName) {
        if (resolveRequiredTenantId(entityType, collectionName, "bulkOps") != null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: bulkOps is not permitted under tenant scope on '" + collectionName
                            + "'");
        }
        return withInternalExecution(() -> super.bulkOps(mode, entityType, collectionName));
    }

    @Override
    public <T> MapReduceResults<T> mapReduce(Query query, String inputCollectionName, String mapFunction,
            String reduceFunction, MapReduceOptions mapReduceOptions, Class<T> entityClass) {
        if (resolveRequiredTenantId(entityClass, inputCollectionName, "mapReduce") != null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: mapReduce is not permitted under tenant scope on '"
                            + inputCollectionName + "'");
        }
        return withInternalExecution(() -> super.mapReduce(query, inputCollectionName, mapFunction, reduceFunction,
                mapReduceOptions, entityClass));
    }

    @Override
    public <T> List<T> mapReduce(Query query, Class<?> domainType, String inputCollectionName, String mapFunction,
            String reduceFunction, MapReduceOptions mapReduceOptions, Class<T> resultType) {
        if (resolveRequiredTenantId(domainType, inputCollectionName, "mapReduce") != null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: mapReduce is not permitted under tenant scope on '"
                            + inputCollectionName + "'");
        }
        return withInternalExecution(() -> super.mapReduce(query, domainType, inputCollectionName, mapFunction,
                reduceFunction, mapReduceOptions, resultType));
    }

    @Override
    public <T> GeoResults<T> geoNear(NearQuery near, Class<?> domainType, String collectionName, Class<T> returnType) {
        if (resolveRequiredTenantId(domainType, collectionName, "geoNear") != null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: geoNear is not permitted under tenant scope on '" + collectionName
                            + "'");
        }
        return withInternalExecution(() -> super.geoNear(near, domainType, collectionName, returnType));
    }

    @Override
    public ScriptOperations scriptOps() {
        requirePrivilegedScope("scriptOps");
        return super.scriptOps();
    }

    @Override
    public MongoTemplate withSession(ClientSession session) {
        requirePrivilegedScope("withSession");
        return super.withSession(session);
    }

    @Override
    public SessionScoped withSession(ClientSessionOptions sessionOptions) {
        requirePrivilegedScope("withSession");
        return super.withSession(sessionOptions);
    }

    @Override
    public <T> MongoCollection<Document> createCollection(Class<T> entityClass) {
        requirePrivilegedScope("createCollection");
        return withInternalExecution(() -> super.createCollection(entityClass));
    }

    @Override
    public <T> MongoCollection<Document> createCollection(Class<T> entityClass, CollectionOptions collectionOptions) {
        requirePrivilegedScope("createCollection");
        return withInternalExecution(() -> super.createCollection(entityClass, collectionOptions));
    }

    @Override
    public MongoCollection<Document> createCollection(String collectionName) {
        requirePrivilegedScope("createCollection");
        return withInternalExecution(() -> super.createCollection(collectionName));
    }

    @Override
    public MongoCollection<Document> createCollection(String collectionName, CollectionOptions collectionOptions) {
        requirePrivilegedScope("createCollection");
        return withInternalExecution(() -> super.createCollection(collectionName, collectionOptions));
    }

    @Override
    public MongoCollection<Document> createView(String name, Class<?> source, AggregationPipeline pipeline,
            ViewOptions options) {
        requirePrivilegedScope("createView");
        return withInternalExecution(() -> super.createView(name, source, pipeline, options));
    }

    @Override
    public MongoCollection<Document> createView(String name, String source, AggregationPipeline pipeline,
            ViewOptions options) {
        requirePrivilegedScope("createView");
        return withInternalExecution(() -> super.createView(name, source, pipeline, options));
    }

    @Override
    public <T> void dropCollection(Class<T> entityClass) {
        requirePrivilegedScope("dropCollection");
        withInternalExecutionVoid(() -> super.dropCollection(entityClass));
    }

    @Override
    public void dropCollection(String collectionName) {
        requirePrivilegedScope("dropCollection");
        withInternalExecutionVoid(() -> super.dropCollection(collectionName));
    }

    // ── READ INTERCEPTION ──

    @Override
    public <T> List<T> findAll(Class<T> entityClass, String collectionName) {
        return find(new Query(), entityClass, collectionName);
    }

    @Override
    public <T> List<T> find(Query query, Class<T> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.find(query, entityClass, collectionName));
    }

    @Override
    public <T> Stream<T> stream(Query query, Class<T> entityClass, String collectionName) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, entityClass, collectionName);
        return withInternalExecution(() -> super.stream(effectiveQuery, entityClass, collectionName));
    }

    @Override
    public <T> Window<T> scroll(Query query, Class<T> entityClass, String collectionName) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, entityClass, collectionName);
        return withInternalExecution(() -> super.scroll(effectiveQuery, entityClass, collectionName));
    }

    @Override
    public void executeQuery(Query query, String collectionName, DocumentCallbackHandler dch) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, null, collectionName);
        DocumentCallbackHandler isolatedHandler = wrapCallbackHandler(dch);
        withInternalExecutionVoid(() -> super.executeQuery(effectiveQuery, collectionName, isolatedHandler));
    }

    @Override
    protected void executeQuery(Query query, String collectionName, DocumentCallbackHandler dch,
            CursorPreparer preparer) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, null, collectionName);
        DocumentCallbackHandler isolatedHandler = wrapCallbackHandler(dch);
        CursorPreparer isolatedPreparer = wrapCursorPreparer(preparer);
        withInternalExecutionVoid(
                () -> super.executeQuery(effectiveQuery, collectionName, isolatedHandler, isolatedPreparer));
    }

    @Override
    public <T> T findById(Object id, Class<T> entityClass, String collectionName) {
        Query query = new Query(Criteria.where("_id").is(id));
        applyTenantFilter(query, entityClass, collectionName);
        return findOne(query, entityClass, collectionName);
    }

    @Override
    public <T> T findOne(Query query, Class<T> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.findOne(query, entityClass, collectionName));
    }

    @Override
    public <T> List<T> findDistinct(Query query, String field, String collectionName, Class<?> entityClass,
            Class<T> resultClass) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, entityClass, collectionName);
        return withInternalExecution(
                () -> super.findDistinct(effectiveQuery, field, collectionName, entityClass, resultClass));
    }

    @Override
    public <T> T findAndModify(Query query, UpdateDefinition update, FindAndModifyOptions options, Class<T> entityClass,
            String collectionName) {
        String tenantId = resolveRequiredTenantId(entityClass, collectionName, "findAndModify");
        if (tenantId != null) {
            applyTenantFilter(query, entityClass, collectionName, tenantId);
            validateTenantUpdate(update, tenantId);
        }
        return withInternalExecution(() -> super.findAndModify(query, update, options, entityClass, collectionName));
    }

    @Override
    public <T> T findAndRemove(Query query, Class<T> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.findAndRemove(query, entityClass, collectionName));
    }

    @Override
    public <T> List<T> findAllAndRemove(Query query, Class<T> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.findAllAndRemove(query, entityClass, collectionName));
    }

    @Override
    public <S, T> T findAndReplace(Query query, S replacement, FindAndReplaceOptions options, Class<S> entityType,
            String collectionName, Class<T> resultType) {
        applyTenantFilter(query, entityType, collectionName);
        enforceTenantOnEntity(replacement, collectionName);
        return withInternalExecution(
                () -> super.findAndReplace(query, replacement, options, entityType, collectionName, resultType));
    }

    @Override
    public long count(Query query, Class<?> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.count(query, entityClass, collectionName));
    }

    @Override
    public long exactCount(Query query, Class<?> entityClass, String collectionName) {
        Query effectiveQuery = query != null ? query : new Query();
        applyTenantFilter(effectiveQuery, entityClass, collectionName);
        return withInternalExecution(() -> super.exactCount(effectiveQuery, entityClass, collectionName));
    }

    @Override
    public long estimatedCount(String collectionName) {
        if (isSystemOnlyCollection(null, collectionName) || isTenantScoped(null, collectionName)) {
            requirePrivilegedScope("estimatedCount('" + collectionName + "')");
        }
        return withInternalExecution(() -> super.estimatedCount(collectionName));
    }

    @Override
    public boolean exists(Query query, Class<?> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.exists(query, entityClass, collectionName));
    }

    // ── WRITE & MUTATION INTERCEPTION ──

    @Override
    public DeleteResult remove(Query query, Class<?> entityClass, String collectionName) {
        applyTenantFilter(query, entityClass, collectionName);
        return withInternalExecution(() -> super.remove(query, entityClass, collectionName));
    }

    @Override
    public DeleteResult remove(Object object, String collectionName) {
        verifyEntityTenantForRemoval(object, collectionName);
        return withInternalExecution(() -> super.remove(object, collectionName));
    }

    @Override
    protected UpdateResult doUpdate(String collectionName, Query query, UpdateDefinition update, Class<?> entityClass,
            boolean upsert, boolean multi) {
        // Spring Data MongoDB 4.5.x routes all 9 updateFirst/updateMulti/upsert overloads
        // directly to doUpdate(); intercepting here closes the 3-arg overload bypass and
        // ensures INTERNAL_DEPTH is active for super.execute(...).
        String operation = upsert ? "upsert" : (multi ? "updateMulti" : "updateFirst");
        String tenantId = resolveRequiredTenantId(entityClass, collectionName, operation);
        if (tenantId != null) {
            applyTenantFilter(query, entityClass, collectionName, tenantId);
            validateTenantUpdate(update, tenantId);
        }
        return withInternalExecution(() -> super.doUpdate(collectionName, query, update, entityClass, upsert, multi));
    }

    @Override
    public <T> UpdateResult replace(Query query, T replacement, ReplaceOptions options, String collectionName) {
        Class<?> entityType = replacement != null ? replacement.getClass() : null;
        applyTenantFilter(query, entityType, collectionName);
        enforceTenantOnEntity(replacement, collectionName);
        return withInternalExecution(() -> super.replace(query, replacement, options, collectionName));
    }

    @Override
    public <T> T save(T objectToSave, String collectionName) {
        enforceTenantOnEntity(objectToSave, collectionName);
        return withInternalExecution(() -> super.save(objectToSave, collectionName));
    }

    @Override
    public <T> T insert(T objectToSave, String collectionName) {
        enforceTenantOnEntity(objectToSave, collectionName);
        return withInternalExecution(() -> super.insert(objectToSave, collectionName));
    }

    @Override
    public <T> Collection<T> insert(Collection<? extends T> batchToSave, String collectionName) {
        if (batchToSave != null) {
            for (T item : batchToSave) {
                enforceTenantOnEntity(item, collectionName);
            }
        }
        return withInternalExecution(() -> super.insert(batchToSave, collectionName));
    }

    @Override
    public <T> Collection<T> insertAll(Collection<? extends T> objectsToSave) {
        if (objectsToSave != null) {
            for (T item : objectsToSave) {
                if (item != null) {
                    enforceTenantOnEntity(item, getCollectionName(item.getClass()));
                }
            }
        }
        return withInternalExecution(() -> super.insertAll(objectsToSave));
    }

    // ── AGGREGATION INTERCEPTION ──

    @Override
    public <O> AggregationResults<O> aggregate(Aggregation aggregation, String collectionName, Class<O> outputType) {
        String tenantId = resolveRequiredTenantId(null, collectionName, "aggregate");
        Aggregation effectiveAgg = tenantId != null ? injectTenantToAggregation(aggregation, tenantId) : aggregation;
        return withInternalExecution(() -> super.aggregate(effectiveAgg, collectionName, outputType));
    }

    @Override
    public <O> AggregationResults<O> aggregate(TypedAggregation<?> aggregation, String collectionName,
            Class<O> outputType) {
        String tenantId = resolveRequiredTenantId(aggregation.getInputType(), collectionName, "aggregate");
        TypedAggregation<?> effectiveAgg = tenantId != null ? injectTenantToTypedAggregation(aggregation, tenantId)
                : aggregation;
        return withInternalExecution(() -> super.aggregate(effectiveAgg, collectionName, outputType));
    }

    @Override
    public <O> Stream<O> aggregateStream(Aggregation aggregation, String collectionName, Class<O> outputType) {
        String tenantId = resolveRequiredTenantId(null, collectionName, "aggregateStream");
        Aggregation effectiveAgg = tenantId != null ? injectTenantToAggregation(aggregation, tenantId) : aggregation;
        return withInternalExecution(() -> super.aggregateStream(effectiveAgg, collectionName, outputType));
    }

    @Override
    public <O> Stream<O> aggregateStream(TypedAggregation<?> aggregation, String collectionName, Class<O> outputType) {
        String tenantId = resolveRequiredTenantId(aggregation.getInputType(), collectionName, "aggregateStream");
        TypedAggregation<?> effectiveAgg = tenantId != null ? injectTenantToTypedAggregation(aggregation, tenantId)
                : aggregation;
        return withInternalExecution(() -> super.aggregateStream(effectiveAgg, collectionName, outputType));
    }

    // ── TENANT ENGINE INTERNALS ──

    void applyTenantFilter(Query query, Class<?> entityClass, String collectionName) {
        String tenantId = resolveRequiredTenantId(entityClass, collectionName, "query");
        if (tenantId == null || query == null) {
            return;
        }
        applyTenantFilter(query, entityClass, collectionName, tenantId);
    }

    private void applyTenantFilter(Query query, Class<?> entityClass, String collectionName, String tenantId) {
        if (query == null) {
            return;
        }
        Document queryObject = query.getQueryObject();
        boolean hasExactTopLevelMatch = validateTenantCriteria(queryObject, tenantId, "Cross-tenant query violation");
        if (!hasExactTopLevelMatch) {
            query.addCriteria(Criteria.where(TENANT_KEY).is(tenantId));
        }
    }

    private boolean validateTenantCriteria(Document queryObject, String tenantId, String violationPrefix) {
        if (queryObject == null) {
            return false;
        }
        boolean hasExactTopLevelMatch = false;
        if (queryObject.containsKey(TENANT_KEY)) {
            Object existingValue = queryObject.get(TENANT_KEY);
            if (existingValue instanceof String existingStr) {
                if (!existingStr.equals(tenantId)) {
                    throw new AccessDeniedException(
                            violationPrefix + ": Query target " + existingStr
                                    + " does not match authenticated tenant " + tenantId);
                }
                hasExactTopLevelMatch = true;
            } else if (existingValue instanceof Document doc) {
                if (doc.size() == 1 && doc.containsKey("$eq")) {
                    Object eqVal = doc.get("$eq");
                    if (!Objects.equals(eqVal, tenantId)) {
                        throw new AccessDeniedException(
                                violationPrefix + ": Target $eq " + eqVal
                                        + " does not match authenticated tenant " + tenantId);
                    }
                    hasExactTopLevelMatch = true;
                } else {
                    throw new AccessDeniedException(
                            violationPrefix + ": Prohibited operator in tenant criteria: " + doc.keySet());
                }
            } else {
                throw new AccessDeniedException(
                        violationPrefix + ": Prohibited filter type: "
                                + (existingValue != null ? existingValue.getClass().getSimpleName() : "null"));
            }
        }

        for (String op : LOGICAL_QUERY_OPS) {
            Object nested = queryObject.get(op);
            if (nested instanceof List<?> subList) {
                for (Object item : subList) {
                    if (item instanceof Document subDoc) {
                        validateTenantCriteria(subDoc, tenantId, violationPrefix);
                    }
                }
            }
        }

        return hasExactTopLevelMatch;
    }

    void validateTenantUpdate(UpdateDefinition update, String tenantId) {
        if (update == null) {
            return;
        }
        if (update instanceof AggregationUpdate || update instanceof Aggregation) {
            throw new AccessDeniedException(
                    "Cross-tenant mutation violation: AggregationUpdate pipeline updates are prohibited under tenant scope");
        }
        if (!(update instanceof Update)) {
            throw new AccessDeniedException(
                    "Cross-tenant mutation violation: Unsupported UpdateDefinition type "
                            + update.getClass().getSimpleName() + " under tenant scope");
        }
        Document updateObject = update.getUpdateObject();
        if (updateObject == null) {
            return;
        }
        boolean hasAllowedTenantAssignment = false;
        for (Map.Entry<String, Object> entry : updateObject.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (key.startsWith("$")) {
                if (value instanceof Document opDoc && opDoc.containsKey(TENANT_KEY)) {
                    Object tenantValue = opDoc.get(TENANT_KEY);
                    if (!ALLOWED_UPDATE_TENANT_OPS.contains(key)) {
                        throw new AccessDeniedException(
                                "Cross-tenant mutation violation: Operator " + key + " may not modify " + TENANT_KEY);
                    }
                    if (!(tenantValue instanceof String strVal) || !strVal.equals(tenantId)) {
                        throw new AccessDeniedException(
                                "Cross-tenant mutation violation: Update attempts to set " + TENANT_KEY
                                        + " to " + tenantValue + " under tenant context " + tenantId);
                    }
                    hasAllowedTenantAssignment = true;
                }
            } else if (TENANT_KEY.equals(key)) {
                if (!(value instanceof String strVal) || !strVal.equals(tenantId)) {
                    throw new AccessDeniedException(
                            "Cross-tenant mutation violation: Update attempts to set " + TENANT_KEY
                                    + " to " + value + " under tenant context " + tenantId);
                }
                hasAllowedTenantAssignment = true;
            }
        }
        if (update.modifies(TENANT_KEY) && !hasAllowedTenantAssignment) {
            throw new AccessDeniedException(
                    "Cross-tenant mutation violation: Update may not modify " + TENANT_KEY
                            + " outside an exact tenant match");
        }
    }

    /**
     * Resolves the mandatory tenantId for a tenant-scoped operation.
     * Returns null ONLY when the collection is globally exempt (societies),
     * the caller holds ROLE_PLATFORM_ADMIN, or an explicit system scope is active
     * with no authenticated tenant user. Fails closed with AccessDeniedException
     * otherwise.
     */
    private String resolveRequiredTenantId(Class<?> entityClass, String collectionName, String operation) {
        if (isSystemOnlyCollection(entityClass, collectionName)) {
            requirePrivilegedScope(operation + " on '" + collectionName + "'");
            return null;
        }
        if (!isTenantScoped(entityClass, collectionName)) {
            return null;
        }
        if (isPlatformAdmin()) {
            return null;
        }
        String tenantId = TenantContext.getSocietyId();
        if (tenantId != null && !tenantId.isBlank()) {
            return tenantId;
        }
        if (TenantContext.isSystemScope() && !isAuthenticatedTenantUser()) {
            return null;
        }
        throw new AccessDeniedException(
                "Tenant isolation violation: Missing TenantContext for " + operation
                        + " on collection '" + collectionName + "'");
    }

    private boolean isPlatformAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && auth.isAuthenticated()
                && !(auth instanceof AnonymousAuthenticationToken)
                && auth.getAuthorities().stream()
                        .anyMatch(a -> "ROLE_PLATFORM_ADMIN".equals(a.getAuthority()));
    }

    private boolean isAuthenticatedTenantUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && auth.isAuthenticated()
                && !(auth instanceof AnonymousAuthenticationToken)
                && !isPlatformAdmin();
    }

    void enforceTenantOnEntity(Object entity, String collectionName) {
        if (entity == null) {
            return;
        }
        String tenantId = resolveRequiredTenantId(entity.getClass(), collectionName, "save/insert");
        if (tenantId == null) {
            return;
        }

        if (entity instanceof Document rawDoc) {
            Object currentValue = rawDoc.get(TENANT_KEY);
            if (currentValue == null) {
                rawDoc.put(TENANT_KEY, tenantId);
            } else if (!Objects.equals(currentValue.toString(), tenantId)) {
                throw new AccessDeniedException(
                        "Cross-tenant mutation violation: Document belongs to society " + currentValue
                                + " but attempted save under tenant context " + tenantId);
            }
            return;
        }

        Field field = findTenantField(entity.getClass());
        if (field == null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: Entity " + entity.getClass().getSimpleName()
                            + " lacks required " + TENANT_KEY + " field for collection '" + collectionName + "'");
        }

        try {
            field.setAccessible(true);
            Object currentValue = field.get(entity);
            if (currentValue == null) {
                field.set(entity, tenantId);
            } else if (!Objects.equals(currentValue.toString(), tenantId)) {
                throw new AccessDeniedException(
                        "Cross-tenant mutation violation: Entity belongs to society " + currentValue
                                + " but attempted save under tenant context " + tenantId);
            }
        } catch (AccessDeniedException ade) {
            throw ade;
        } catch (Exception e) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: Unable to verify " + TENANT_KEY + " on "
                            + entity.getClass().getSimpleName(),
                    e);
        }
    }

    void verifyEntityTenantForRemoval(Object entity, String collectionName) {
        if (entity == null) {
            return;
        }
        String tenantId = resolveRequiredTenantId(entity.getClass(), collectionName, "remove");
        if (tenantId == null) {
            return;
        }

        if (entity instanceof Document rawDoc) {
            Object currentValue = rawDoc.get(TENANT_KEY);
            if (currentValue == null || !Objects.equals(currentValue.toString(), tenantId)) {
                throw new AccessDeniedException(
                        "Cross-tenant deletion violation: Document societyId " + currentValue
                                + " does not match tenant context " + tenantId);
            }
            return;
        }

        Field field = findTenantField(entity.getClass());
        if (field == null) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: Entity " + entity.getClass().getSimpleName()
                            + " lacks required " + TENANT_KEY + " field for removal");
        }

        try {
            field.setAccessible(true);
            Object currentValue = field.get(entity);
            if (currentValue == null || !Objects.equals(currentValue.toString(), tenantId)) {
                throw new AccessDeniedException(
                        "Cross-tenant deletion violation: Entity belongs to society " + currentValue
                                + " but attempted removal under tenant context " + tenantId);
            }
        } catch (AccessDeniedException ade) {
            throw ade;
        } catch (Exception e) {
            throw new AccessDeniedException(
                    "Tenant isolation violation: Unable to verify " + TENANT_KEY + " on "
                            + entity.getClass().getSimpleName(),
                    e);
        }
    }

    Aggregation injectTenantToAggregation(Aggregation aggregation, String tenantId) {
        List<AggregationOperation> operations = buildScopedOperations(aggregation, tenantId);
        return Aggregation.newAggregation(operations);
    }

    <T> TypedAggregation<T> injectTenantToTypedAggregation(TypedAggregation<T> aggregation, String tenantId) {
        List<AggregationOperation> operations = buildScopedOperations(aggregation, tenantId);
        return Aggregation.newAggregation(aggregation.getInputType(), operations);
    }

    private List<AggregationOperation> buildScopedOperations(Aggregation aggregation, String tenantId) {
        validateAggregationPipeline(aggregation, tenantId);
        List<AggregationOperation> operations = new ArrayList<>();
        operations.add(Aggregation.match(Criteria.where(TENANT_KEY).is(tenantId)));
        for (AggregationOperation op : aggregation.getPipeline().getOperations()) {
            operations.add(scopeNestedPipelineStages(op, tenantId));
        }
        return operations;
    }

    private AggregationOperation scopeNestedPipelineStages(AggregationOperation op, String tenantId) {
        List<Document> stages = op.toPipelineStages(Aggregation.DEFAULT_CONTEXT);
        boolean modified = false;
        List<Document> scopedStages = new ArrayList<>(stages.size());
        for (Document stage : stages) {
            Document scoped = scopeStageDocument(stage, tenantId);
            if (scoped != stage) {
                modified = true;
            }
            scopedStages.add(scoped);
        }
        if (!modified) {
            return op;
        }
        return new AggregationOperation() {
            @Override
            public Document toDocument(
                    org.springframework.data.mongodb.core.aggregation.AggregationOperationContext context) {
                return scopedStages.get(0);
            }

            @Override
            public List<Document> toPipelineStages(
                    org.springframework.data.mongodb.core.aggregation.AggregationOperationContext context) {
                return scopedStages;
            }
        };
    }

    private Document scopeStageDocument(Document stage, String tenantId) {
        if (stage.containsKey("$lookup")) {
            Document lookup = stage.get("$lookup", Document.class);
            if (lookup != null && !"societies".equalsIgnoreCase(lookup.getString("from"))) {
                Document copy = new Document(lookup);
                copy.put("pipeline", prependTenantMatch(copy.get("pipeline"), tenantId));
                return new Document("$lookup", copy);
            }
        }
        if (stage.containsKey("$unionWith")) {
            Object unionVal = stage.get("$unionWith");
            if (unionVal instanceof String coll && !"societies".equalsIgnoreCase(coll)) {
                Document copy = new Document("coll", coll)
                        .append("pipeline", List.of(new Document("$match", new Document(TENANT_KEY, tenantId))));
                return new Document("$unionWith", copy);
            } else if (unionVal instanceof Document unionDoc
                    && !"societies".equalsIgnoreCase(unionDoc.getString("coll"))) {
                Document copy = new Document(unionDoc);
                copy.put("pipeline", prependTenantMatch(copy.get("pipeline"), tenantId));
                return new Document("$unionWith", copy);
            }
        }
        if (stage.containsKey("$graphLookup")) {
            Document graph = stage.get("$graphLookup", Document.class);
            if (graph != null && !"societies".equalsIgnoreCase(graph.getString("from"))) {
                Document copy = new Document(graph);
                Document restrict = copy.get("restrictSearchWithMatch") instanceof Document existing
                        ? new Document(existing)
                        : new Document();
                restrict.put(TENANT_KEY, tenantId);
                copy.put("restrictSearchWithMatch", restrict);
                return new Document("$graphLookup", copy);
            }
        }
        if (stage.containsKey("$facet")) {
            Document facet = stage.get("$facet", Document.class);
            if (facet != null) {
                Document copy = new Document();
                for (Map.Entry<String, Object> entry : facet.entrySet()) {
                    if (entry.getValue() instanceof List<?> subPipeline) {
                        copy.put(entry.getKey(), scopeNestedPipelineList(subPipeline, tenantId));
                    } else {
                        copy.put(entry.getKey(), entry.getValue());
                    }
                }
                return new Document("$facet", copy);
            }
        }
        return stage;
    }

    private List<Document> prependTenantMatch(Object existingPipeline, String tenantId) {
        List<Document> result = new ArrayList<>();
        result.add(new Document("$match", new Document(TENANT_KEY, tenantId)));
        if (existingPipeline instanceof List<?> subList) {
            result.addAll(scopeNestedPipelineList(subList, tenantId));
        }
        return result;
    }

    private List<Document> scopeNestedPipelineList(List<?> subPipeline, String tenantId) {
        List<Document> result = new ArrayList<>(subPipeline.size());
        for (Object item : subPipeline) {
            if (item instanceof Document nestedStage) {
                result.add(scopeStageDocument(nestedStage, tenantId));
            }
        }
        return result;
    }

    void validateAggregationPipeline(Aggregation aggregation, String tenantId) {
        for (AggregationOperation op : aggregation.getPipeline().getOperations()) {
            for (Document doc : op.toPipelineStages(Aggregation.DEFAULT_CONTEXT)) {
                validatePipelineStage(doc, tenantId, false);
            }
        }
    }

    private void validatePipelineStage(Document stageDoc, String tenantId, boolean nested) {
        if (stageDoc == null) {
            return;
        }
        if (stageDoc.containsKey("$out") || stageDoc.containsKey("$merge")) {
            String stageName = stageDoc.containsKey("$out") ? "$out" : "$merge";
            throw new AccessDeniedException(
                    "Cross-tenant aggregation violation: Stage " + stageName + " is prohibited under tenant scope");
        }
        if (stageDoc.containsKey("$match")) {
            Document matchDoc = stageDoc.get("$match", Document.class);
            String prefix = nested ? "Cross-tenant lookup violation: Sub-pipeline"
                    : "Cross-tenant aggregation violation: Pipeline";
            validateAggregationMatch(matchDoc, tenantId, prefix);
        }
        if (stageDoc.containsKey("$lookup")) {
            Document lookupDoc = stageDoc.get("$lookup", Document.class);
            if (lookupDoc != null && lookupDoc.get("pipeline") instanceof List<?> subPipeline) {
                validateSubPipeline(subPipeline, tenantId);
            }
        }
        if (stageDoc.containsKey("$unionWith")) {
            Object unionVal = stageDoc.get("$unionWith");
            if (unionVal instanceof Document unionDoc && unionDoc.get("pipeline") instanceof List<?> subPipeline) {
                validateSubPipeline(subPipeline, tenantId);
            }
        }
        if (stageDoc.containsKey("$facet")) {
            Document facetDoc = stageDoc.get("$facet", Document.class);
            if (facetDoc != null) {
                for (Object facetPipeline : facetDoc.values()) {
                    if (facetPipeline instanceof List<?> subPipeline) {
                        validateSubPipeline(subPipeline, tenantId);
                    }
                }
            }
        }
        if (stageDoc.containsKey("$graphLookup")) {
            Document graphDoc = stageDoc.get("$graphLookup", Document.class);
            if (graphDoc != null && graphDoc.containsKey("restrictSearchWithMatch")) {
                Document restrictMatch = graphDoc.get("restrictSearchWithMatch", Document.class);
                validateAggregationMatch(restrictMatch, tenantId, "Cross-tenant graphLookup violation");
            }
        }
    }

    private void validateSubPipeline(List<?> subPipeline, String tenantId) {
        for (Object stage : subPipeline) {
            if (stage instanceof Document nestedStage) {
                validatePipelineStage(nestedStage, tenantId, true);
            }
        }
    }

    private void validateAggregationMatch(Document matchDoc, String tenantId, String prefix) {
        if (matchDoc == null) {
            return;
        }
        if (matchDoc.containsKey(TENANT_KEY)) {
            Object val = matchDoc.get(TENANT_KEY);
            if (val instanceof String strVal) {
                if (!strVal.equals(tenantId)) {
                    throw new AccessDeniedException(
                            prefix + " $match targets society " + strVal
                                    + " but authenticated tenant is " + tenantId);
                }
            } else {
                throw new AccessDeniedException(
                        prefix + " $match on societyId must be an exact string match");
            }
        }
        for (String op : LOGICAL_QUERY_OPS) {
            Object nested = matchDoc.get(op);
            if (nested instanceof List<?> subList) {
                for (Object item : subList) {
                    if (item instanceof Document subDoc) {
                        validateAggregationMatch(subDoc, tenantId, prefix);
                    }
                }
            }
        }
    }

    private boolean isSystemOnlyCollection(Class<?> entityClass, String collectionName) {
        if (entityClass != null
                && com.Application.SocietyManagement.subscription.entity.UnresolvedPayment.class.isAssignableFrom(entityClass)) {
            return true;
        }
        return "unresolved_payments".equalsIgnoreCase(collectionName);
    }

    private boolean isTenantScoped(Class<?> entityClass, String collectionName) {
        if (entityClass != null && Society.class.isAssignableFrom(entityClass)
                && (collectionName == null || "societies".equalsIgnoreCase(collectionName))) {
            return false;
        }
        if (entityClass == null && "societies".equalsIgnoreCase(collectionName)) {
            return false;
        }
        return true;
    }

    private Field findTenantField(Class<?> clazz) {
        Field cached = TENANT_FIELD_CACHE.get(clazz);
        if (cached != null) {
            return cached == NO_TENANT_FIELD ? null : cached;
        }

        Class<?> current = clazz;
        Field found = null;
        while (current != null && current != Object.class) {
            try {
                found = current.getDeclaredField(TENANT_KEY);
                break;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        TENANT_FIELD_CACHE.put(clazz, found != null ? found : NO_TENANT_FIELD);
        return found;
    }
}
