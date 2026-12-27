package com.Application.SocietyManagement.core.config;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

/**
 * Ensures TenantContext and an isolated, credential-stripped SecurityContext
 * (including an immutable principal snapshot) propagate across asynchronous
 * @Async threads and task executors without sharing mutable references.
 */
@Configuration
public class AsyncConfig {

    @Bean(name = "taskExecutor")
    public TaskExecutor taskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(10);
        executor.setMaxPoolSize(50);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("society-async-");
        executor.setTaskDecorator(runnable -> {
            String tenantId = TenantContext.getSocietyId();
            SecurityContext originalContext = SecurityContextHolder.getContext();
            Authentication copiedAuth = copyAuthentication(
                    originalContext != null ? originalContext.getAuthentication() : null);
            return () -> {
                try {
                    if (tenantId != null && !tenantId.isBlank()) {
                        TenantContext.setSocietyId(tenantId);
                    } else {
                        TenantContext.clear();
                    }
                    SecurityContext workerContext = SecurityContextHolder.createEmptyContext();
                    workerContext.setAuthentication(copiedAuth);
                    SecurityContextHolder.setContext(workerContext);
                    runnable.run();
                } finally {
                    TenantContext.clear();
                    SecurityContextHolder.clearContext();
                }
            };
        });
        executor.initialize();
        return executor;
    }

    private static Authentication copyAuthentication(Authentication original) {
        if (original == null || original instanceof AnonymousAuthenticationToken) {
            return null;
        }
        List<GrantedAuthority> authorities = copyAuthorities(original.getAuthorities());
        Object principalSnapshot = copyPrincipal(original.getPrincipal(), original.getName(), authorities);
        UsernamePasswordAuthenticationToken copy = new UsernamePasswordAuthenticationToken(
                principalSnapshot, null, authorities);
        if (!original.isAuthenticated()) {
            copy.setAuthenticated(false);
        }
        return copy;
    }

    private static Object copyPrincipal(Object principal, String fallbackName, List<GrantedAuthority> fallbackAuthorities) {
        if (principal == null) {
            return null;
        }
        if (principal instanceof String text) {
            return text;
        }
        if (principal instanceof UserDetails ud) {
            List<GrantedAuthority> principalAuthorities = ud.getAuthorities() != null
                    ? copyAuthorities(ud.getAuthorities())
                    : fallbackAuthorities;
            return new AsyncPrincipal(
                    ud.getUsername(),
                    ud.isEnabled(),
                    ud.isAccountNonExpired(),
                    ud.isAccountNonLocked(),
                    ud.isCredentialsNonExpired(),
                    principalAuthorities);
        }
        return fallbackName;
    }

    private static List<GrantedAuthority> copyAuthorities(Collection<? extends GrantedAuthority> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        return source.stream()
                .map(a -> (GrantedAuthority) new SimpleGrantedAuthority(a.getAuthority()))
                .toList();
    }

    private record AsyncPrincipal(
            String username,
            boolean enabled,
            boolean accountNonExpired,
            boolean accountNonLocked,
            boolean credentialsNonExpired,
            List<GrantedAuthority> authorities) implements UserDetails {

        private AsyncPrincipal {
            authorities = authorities != null ? List.copyOf(authorities) : List.of();
        }

        @Override
        public Collection<? extends GrantedAuthority> getAuthorities() {
            return authorities;
        }

        @Override
        public String getPassword() {
            return null;
        }

        @Override
        public String getUsername() {
            return username;
        }

        @Override
        public boolean isAccountNonExpired() {
            return accountNonExpired;
        }

        @Override
        public boolean isAccountNonLocked() {
            return accountNonLocked;
        }

        @Override
        public boolean isCredentialsNonExpired() {
            return credentialsNonExpired;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }
    }
}
