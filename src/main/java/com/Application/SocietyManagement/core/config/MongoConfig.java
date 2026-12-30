package com.Application.SocietyManagement.core.config;

import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.mongo.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.config.EnableMongoAuditing;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@EnableMongoAuditing
public class MongoConfig {

    @Bean
    public MongoCustomConversions mongoCustomConversions() {
        return new MongoCustomConversions(List.of());
    }

    @org.springframework.beans.factory.annotation.Value("${spring.data.mongodb.pool.max-size:200}")
    private int maxPoolSize;

    @org.springframework.beans.factory.annotation.Value("${spring.data.mongodb.pool.min-size:20}")
    private int minPoolSize;

    @org.springframework.beans.factory.annotation.Value("${spring.data.mongodb.pool.max-wait-time-ms:5000}")
    private long maxWaitTimeMs;

    @org.springframework.beans.factory.annotation.Value("${spring.data.mongodb.pool.max-idle-time-ms:30000}")
    private long maxIdleTimeMs;

    @Bean
    public MongoClientSettingsBuilderCustomizer mongoConnectionPoolCustomizer() {
        return builder -> {
            builder.applyToConnectionPoolSettings(pool ->
                    pool.maxSize(maxPoolSize)
                        .minSize(minPoolSize)
                        .maxWaitTime(maxWaitTimeMs, TimeUnit.MILLISECONDS)
                        .maxConnectionIdleTime(maxIdleTimeMs, TimeUnit.MILLISECONDS)
            );
            builder.applyToClusterSettings(cluster ->
                    cluster.serverSelectionTimeout(5000, TimeUnit.MILLISECONDS)
            );
            builder.applyToSocketSettings(socket ->
                    socket.connectTimeout(5000, TimeUnit.MILLISECONDS)
                          .readTimeout(10000, TimeUnit.MILLISECONDS)
            );
        };
    }

    @Bean
    @ConditionalOnProperty(name = "spring.data.mongodb.transactions.enabled", havingValue = "true", matchIfMissing = false)
    public MongoTransactionManager transactionManager(MongoDatabaseFactory dbFactory) {
        return new MongoTransactionManager(dbFactory);
    }

    /**
     * Dedicated MongoDB health indicator that checks real connectivity via { hello: 1 }
     * without routing through the tenant-restricted MultiTenantMongoTemplate bean.
     * Bean name "mongoHealthIndicator" causes Spring Boot's
     * MongoHealthContributorAutoConfiguration to back off cleanly while keeping
     * MultiTenantMongoTemplate.executeCommand restrictions intact.
     */
    @Bean("mongoHealthIndicator")
    @ConditionalOnProperty(name = "management.health.mongo.enabled", havingValue = "true", matchIfMissing = true)
    public HealthIndicator mongoHealthIndicator(MongoDatabaseFactory dbFactory) {
        return () -> checkMongoHealth(dbFactory);
    }

    private Health checkMongoHealth(MongoDatabaseFactory dbFactory) {
        try {
            Document result = dbFactory.getMongoDatabase().runCommand(new Document("hello", 1));
            if (result == null) {
                return Health.down()
                        .withDetail("error", "MongoDB hello command returned null")
                        .build();
            }
            Object ok = result.get("ok");
            if (!(ok instanceof Number okNum) || !Double.isFinite(okNum.doubleValue()) || okNum.doubleValue() != 1.0) {
                return Health.down()
                        .withDetail("error", "MongoDB hello command returned ok=" + ok)
                        .build();
            }
            return Health.up()
                    .withDetail("maxWireVersion", result.getInteger("maxWireVersion"))
                    .build();
        } catch (Exception ex) {
            log.warn("MongoDB health check failed: {}", ex.getClass().getSimpleName());
            return Health.down(ex).build();
        }
    }

    @Bean
    @org.springframework.context.annotation.Primary
    public org.springframework.data.mongodb.core.MongoTemplate mongoTemplate(
            MongoDatabaseFactory mongoDbFactory,
            org.springframework.data.mongodb.core.convert.MongoConverter converter) {
        return new com.Application.SocietyManagement.core.tenant.MultiTenantMongoTemplate(mongoDbFactory, converter);
    }
}
