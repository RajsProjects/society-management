package com.Application.SocietyManagement.core.tenant;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

public class TenantContext {

    private static final ThreadLocal<String> CURRENT_SOCIETY =
            new ThreadLocal<>();

    private static final ThreadLocal<Boolean> SYSTEM_SCOPE =
            new ThreadLocal<>();

    public static void setSocietyId(String societyId) {
        CURRENT_SOCIETY.set(societyId);
    }

    public static String getSocietyId() {
        return CURRENT_SOCIETY.get();
    }

    public static boolean isSystemScope() {
        return Boolean.TRUE.equals(SYSTEM_SCOPE.get());
    }

    public static void clear() {
        CURRENT_SOCIETY.remove();
        SYSTEM_SCOPE.remove();
    }

    public static void runAsTenant(String societyId, Runnable action) {
        String previousSociety = getSocietyId();
        Boolean previousSystem = SYSTEM_SCOPE.get();
        try {
            SYSTEM_SCOPE.remove();
            setSocietyId(societyId);
            action.run();
        } finally {
            restore(previousSociety, previousSystem);
        }
    }

    public static <T> T callAsTenant(String societyId, Callable<T> action) throws Exception {
        String previousSociety = getSocietyId();
        Boolean previousSystem = SYSTEM_SCOPE.get();
        try {
            SYSTEM_SCOPE.remove();
            setSocietyId(societyId);
            return action.call();
        } finally {
            restore(previousSociety, previousSystem);
        }
    }

    /**
     * Executes an explicitly authorized system-level operation (startup seeders,
     * schedulers, auth lookups, signed webhooks) with no tenant binding.
     * MultiTenantMongoTemplate still blocks this scope if an authenticated
     * non-platform-admin user is present on the thread.
     */
    public static void runAsSystem(Runnable action) {
        String previousSociety = getSocietyId();
        Boolean previousSystem = SYSTEM_SCOPE.get();
        try {
            CURRENT_SOCIETY.remove();
            SYSTEM_SCOPE.set(Boolean.TRUE);
            action.run();
        } finally {
            restore(previousSociety, previousSystem);
        }
    }

    public static <T> T supplyAsSystem(Supplier<T> action) {
        String previousSociety = getSocietyId();
        Boolean previousSystem = SYSTEM_SCOPE.get();
        try {
            CURRENT_SOCIETY.remove();
            SYSTEM_SCOPE.set(Boolean.TRUE);
            return action.get();
        } finally {
            restore(previousSociety, previousSystem);
        }
    }

    public static <T> T callAsSystem(Callable<T> action) throws Exception {
        String previousSociety = getSocietyId();
        Boolean previousSystem = SYSTEM_SCOPE.get();
        try {
            CURRENT_SOCIETY.remove();
            SYSTEM_SCOPE.set(Boolean.TRUE);
            return action.call();
        } finally {
            restore(previousSociety, previousSystem);
        }
    }

    private static void restore(String previousSociety, Boolean previousSystem) {
        if (previousSociety != null) {
            CURRENT_SOCIETY.set(previousSociety);
        } else {
            CURRENT_SOCIETY.remove();
        }
        if (Boolean.TRUE.equals(previousSystem)) {
            SYSTEM_SCOPE.set(Boolean.TRUE);
        } else {
            SYSTEM_SCOPE.remove();
        }
    }
}
