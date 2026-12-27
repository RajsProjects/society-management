package com.Application.SocietyManagement.core.tenant;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Architecture boundary test ensuring application components cannot bypass
 * MultiTenantMongoTemplate by directly injecting MongoClient,
 * MongoDatabaseFactory, or MongoDatabase.
 */
@DisplayName("Architecture: Prevent direct raw MongoDB bean injection")
class MongoBeanArchitectureTest {

    private static final String BASE_PACKAGE = "com.Application.SocietyManagement";
    private static final Path CLASSES_ROOT = Path.of("target", "classes", "com", "Application", "SocietyManagement");

    private static final Set<Class<?>> FORBIDDEN_TYPES = Set.of(
            MongoClient.class,
            MongoDatabaseFactory.class,
            MongoDatabase.class
    );

    /**
     * Explicitly documented infrastructure exceptions permitted to reference
     * MongoDatabaseFactory / MongoClient / MongoDatabase.
     *
     * - MongoConfig: configures MongoTransactionManager and the @Primary MultiTenantMongoTemplate bean.
     * - MongoIndexInitializer: startup ApplicationRunner creating indexes via a local, non-bean MongoTemplate.
     * - MultiTenantMongoTemplate: the tenant-enforcing MongoTemplate itself (constructor delegates to super).
     */
    private static final Set<String> ALLOWED_INFRASTRUCTURE_CLASSES = Set.of(
            "com.Application.SocietyManagement.core.config.MongoConfig",
            "com.Application.SocietyManagement.core.config.MongoIndexInitializer",
            "com.Application.SocietyManagement.core.tenant.MultiTenantMongoTemplate"
    );

    @Test
    @DisplayName("No non-infrastructure class injects MongoClient, MongoDatabaseFactory, or MongoDatabase")
    void applicationClasses_mustNotInjectRawMongoBeans() throws IOException, ClassNotFoundException {
        assertThat(CLASSES_ROOT)
                .as("Compiled main classes directory must exist for architecture scan")
                .isDirectory();

        List<Class<?>> scanned = new ArrayList<>();
        List<String> violations = new ArrayList<>();
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();

        try (Stream<Path> paths = Files.walk(CLASSES_ROOT)) {
            List<Path> classFiles = paths
                    .filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class"))
                    .toList();
            for (Path classFile : classFiles) {
                String relative = Path.of("target", "classes").relativize(classFile).toString();
                String className = relative
                        .replace('/', '.')
                        .replace('\\', '.')
                        .replaceAll("\\.class$", "");
                if (!className.startsWith(BASE_PACKAGE)) {
                    continue;
                }
                Class<?> clazz = Class.forName(className, false, classLoader);
                scanned.add(clazz);
                if (!ALLOWED_INFRASTRUCTURE_CLASSES.contains(clazz.getName())) {
                    violations.addAll(findRawMongoDependencies(clazz));
                }
            }
        }

        assertThat(scanned)
                .as("Architecture scan must inspect compiled application classes")
                .isNotEmpty();
        assertThat(violations)
                .as("Only explicitly documented infrastructure classes (%s) may depend directly on MongoClient, MongoDatabaseFactory, or MongoDatabase",
                        ALLOWED_INFRASTRUCTURE_CLASSES)
                .isEmpty();
    }

    @Test
    @DisplayName("Scanner catches field, wrapped constructor, and @Autowired/@Bean method raw MongoDB dependencies")
    void scanner_detectsForbiddenDependencies() {
        assertThat(findRawMongoDependencies(BadServiceWithField.class))
                .anyMatch(msg -> msg.contains("MongoClient"));
        assertThat(findRawMongoDependencies(BadControllerWithWrappedCtor.class))
                .anyMatch(msg -> msg.contains("MongoDatabaseFactory"));
        assertThat(findRawMongoDependencies(BadComponentWithSetter.class))
                .anyMatch(msg -> msg.contains("MongoDatabase"));
        assertThat(findRawMongoDependencies(BadConfigWithBeanReturn.class))
                .anyMatch(msg -> msg.contains("MongoDatabase"));
    }

    private static List<String> findRawMongoDependencies(Class<?> clazz) {
        List<String> violations = new ArrayList<>();

        for (Field field : clazz.getDeclaredFields()) {
            checkType(clazz, "field " + field.getName(), field.getGenericType(), violations);
        }
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            Type[] params = ctor.getGenericParameterTypes();
            for (int i = 0; i < params.length; i++) {
                checkType(clazz, "constructor param[" + i + "]", params[i], violations);
            }
        }
        for (Method method : clazz.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Bean.class)) {
                checkType(clazz, "@Bean return " + method.getName(), method.getGenericReturnType(), violations);
            }
            if (method.isAnnotationPresent(Autowired.class) || method.isAnnotationPresent(Bean.class)) {
                Type[] params = method.getGenericParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    checkType(clazz, "method " + method.getName() + " param[" + i + "]", params[i], violations);
                }
            }
        }
        return violations;
    }

    private static void checkType(Class<?> owner, String site, Type type, List<String> violations) {
        if (type instanceof Class<?> raw) {
            for (Class<?> forbidden : FORBIDDEN_TYPES) {
                if (forbidden.isAssignableFrom(raw)) {
                    violations.add(owner.getName() + " -> " + site + " references " + forbidden.getSimpleName()
                            + " (actual: " + raw.getName() + ")");
                }
            }
            if (raw.isArray()) {
                checkType(owner, site, raw.getComponentType(), violations);
            }
        } else if (type instanceof ParameterizedType parameterized) {
            checkType(owner, site, parameterized.getRawType(), violations);
            for (Type arg : parameterized.getActualTypeArguments()) {
                checkType(owner, site, arg, violations);
            }
        } else if (type instanceof GenericArrayType arrayType) {
            checkType(owner, site, arrayType.getGenericComponentType(), violations);
        } else if (type instanceof WildcardType wildcard) {
            for (Type upper : wildcard.getUpperBounds()) {
                checkType(owner, site, upper, violations);
            }
            for (Type lower : wildcard.getLowerBounds()) {
                checkType(owner, site, lower, violations);
            }
        }
    }

    @Service
    private static final class BadServiceWithField {
        @Autowired
        private MongoClient mongoClient;
    }

    @RestController
    private static final class BadControllerWithWrappedCtor {
        BadControllerWithWrappedCtor(ObjectProvider<MongoDatabaseFactory> factoryProvider) {
        }
    }

    @Component
    private static final class BadComponentWithSetter {
        @Autowired
        void setDatabase(MongoDatabase database) {
        }
    }

    private static final class BadConfigWithBeanReturn {
        @Bean
        MongoDatabase rawDatabase() {
            return null;
        }
    }
}
