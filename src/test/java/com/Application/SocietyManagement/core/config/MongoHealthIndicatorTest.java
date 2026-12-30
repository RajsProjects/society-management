package com.Application.SocietyManagement.core.config;

import com.Application.SocietyManagement.core.tenant.MultiTenantMongoTemplate;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.data.mongo.MongoHealthContributorAutoConfiguration;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.support.PersistenceExceptionTranslator;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.DefaultDbRefResolver;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.MongoConverter;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MongoConfig isolated mongoHealthIndicator & tenant command restrictions")
class MongoHealthIndicatorTest {

    private final MongoConfig mongoConfig = new MongoConfig();

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Health check returns UP with maxWireVersion when MongoDB responds to hello (no tenant context)")
    void healthIndicator_mongoAvailable_returnsUp() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1)))
                .thenReturn(new Document("ok", 1.0).append("maxWireVersion", 21));

        HealthIndicator indicator = mongoConfig.mongoHealthIndicator(factory);
        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("maxWireVersion", 21);

        doReturn(new Document("ok", 1).append("maxWireVersion", 21))
                .when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        verify(db, org.mockito.Mockito.times(2)).runCommand(new Document("hello", 1));
    }

    @Test
    @DisplayName("Health check still succeeds even when an authenticated tenant user is on the thread")
    void healthIndicator_withAuthenticatedTenantUser_stillReturnsUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "resident@a.example", null, List.of(new SimpleGrantedAuthority("ROLE_RESIDENT"))));
        TenantContext.setSocietyId("soc-A");

        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1)))
                .thenReturn(new Document("ok", 1.0).append("maxWireVersion", 21));

        HealthIndicator indicator = mongoConfig.mongoHealthIndicator(factory);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    @DisplayName("Health check reports DOWN when MongoDB is unavailable, returns null, or returns ok != 1")
    void healthIndicator_mongoUnavailableOrInvalidResponse_returnsDown() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        HealthIndicator indicator = mongoConfig.mongoHealthIndicator(factory);

        doThrow(new MongoTimeoutException("Server selection timed out: " + new ServerAddress()))
                .when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(null).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(new Document("ok", 0)).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(new Document("ok", 0.0)).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(new Document("maxWireVersion", 21)).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(new Document("ok", "1").append("maxWireVersion", 21)).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        doReturn(new Document("ok", true).append("maxWireVersion", 21)).when(db).runCommand(new Document("hello", 1));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    private static MongoConverter createConverter(MongoDatabaseFactory factory) {
        MongoCustomConversions conversions = new MongoCustomConversions(List.of());
        MongoMappingContext mappingContext = new MongoMappingContext();
        mappingContext.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        mappingContext.afterPropertiesSet();
        MappingMongoConverter converter = new MappingMongoConverter(new DefaultDbRefResolver(factory), mappingContext);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();
        return converter;
    }

    private static MongoDatabaseFactory createFactoryMock() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        when(factory.getExceptionTranslator()).thenReturn(mock(PersistenceExceptionTranslator.class));
        return factory;
    }

    @Test
    @DisplayName("Ordinary tenant requests remain blocked from executeCommand on MultiTenantMongoTemplate")
    void tenantRequest_executeCommand_stillDenied() {
        MongoDatabaseFactory factory = createFactoryMock();
        MultiTenantMongoTemplate template = new MultiTenantMongoTemplate(factory, createConverter(factory));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "resident@a.example", null, List.of(new SimpleGrantedAuthority("ROLE_RESIDENT"))));
        TenantContext.setSocietyId("soc-A");

        assertThatThrownBy(() -> template.executeCommand("{ hello: 1 }"))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("executeCommand");
        assertThatThrownBy(() -> template.executeCommand(new Document("ping", 1)))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("executeCommand");
        verify(factory, never()).getMongoDatabase();
    }

    @Test
    @DisplayName("Auto-configured mongoHealthContributor backs off when MongoConfig provides mongoHealthIndicator")
    void autoConfig_usesIsolatedIndicatorInsteadOfMultiTenantMongoTemplate() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        MultiTenantMongoTemplate tenantTemplate = mock(MultiTenantMongoTemplate.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1)))
                .thenReturn(new Document("ok", 1.0).append("maxWireVersion", 21));

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MongoHealthContributorAutoConfiguration.class))
                .withBean(MongoDatabaseFactory.class, () -> factory)
                .withBean(MongoTemplate.class, () -> tenantTemplate)
                .withBean("mongoHealthIndicator", HealthIndicator.class, () -> mongoConfig.mongoHealthIndicator(factory));

        runner.run(ctx -> {
            assertThat(ctx).hasBean("mongoHealthIndicator");
            assertThat(ctx).doesNotHaveBean("mongoHealthContributor");
            assertThat(ctx.getBean("mongoHealthIndicator", HealthIndicator.class).health().getStatus())
                    .isEqualTo(Status.UP);
            verify(tenantTemplate, never()).executeCommand(anyString());
            verify(tenantTemplate, never()).executeCommand(any(Document.class));
        });
    }

    @Test
    @DisplayName("Setting management.health.mongo.enabled=false disables mongoHealthIndicator bean")
    void propertyFalse_disablesMongoHealthIndicator() {
        MongoDatabaseFactory factory = createFactoryMock();
        MongoConverter converter = createConverter(factory);

        new ApplicationContextRunner()
                .withPropertyValues("management.health.mongo.enabled=false")
                .withBean("mongoMappingContext", MongoMappingContext.class, MongoMappingContext::new)
                .withBean(MongoDatabaseFactory.class, () -> factory)
                .withBean(MongoConverter.class, () -> converter)
                .withUserConfiguration(MongoConfig.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean("mongoHealthIndicator"));
    }
}
