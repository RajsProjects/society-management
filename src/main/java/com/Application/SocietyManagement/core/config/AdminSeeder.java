package com.Application.SocietyManagement.core.config;

import com.Application.SocietyManagement.communication.service.SocietyGroupService;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class AdminSeeder {

    private final UserRepository userRepository;
    private final SocietyRepository societyRepository;
    private final PasswordEncoder passwordEncoder;
    private final SocietyGroupService societyGroupService;

    @Value("${platform.admin.email}")
    private String adminEmail;

    @Value("${platform.admin.password}")
    private String adminPassword;

    @Bean
    public ApplicationRunner seedAdmin() {
        return args -> com.Application.SocietyManagement.core.tenant.TenantContext.runAsSystem(() -> {
            String cleanEmail = adminEmail != null ? adminEmail.replaceAll("^\"|\"$", "").trim() : "";
            String cleanPassword = adminPassword != null ? adminPassword.replaceAll("^\"|\"$", "").trim() : "";

            societyRepository.findByRegistrationNumber("PLATFORM-001")
                    .orElseGet(() -> {
                        Society society = Society.builder()
                                .name("CivicLink Platform")
                                .registrationNumber("PLATFORM-001")
                                .address("123 Main Street")
                                .city("Jaipur")
                                .state("Rajasthan")
                                .pincode("302001")
                                .totalFlats(0)
                                .status(SocietyStatus.ACTIVE)
                                .subscriptionStatus(SubscriptionStatus.ACTIVE)
                                .subscriptionEndsAt(Instant.now().plus(3650, ChronoUnit.DAYS))
                                .societyCode("PLATFORM")
                                .adminEmail(cleanEmail)
                                .build();
                        Society s = societyRepository.save(society);
                        log.info("Platform society created: {}", s.getId());
                        return s;
                    });

            userRepository.findByEmail(cleanEmail).ifPresentOrElse(existingAdmin -> {
                boolean modified = false;
                if (existingAdmin.getPlatformRole() != PlatformRole.PLATFORM_ADMIN) {
                    existingAdmin.setPlatformRole(PlatformRole.PLATFORM_ADMIN);
                    modified = true;
                }
                // Strict scope isolation: Platform administrator must not have tenant-level roles or society bindings
                if (existingAdmin.getRole() != null) {
                    existingAdmin.setRole(null);
                    modified = true;
                }
                if (existingAdmin.getSocietyId() != null) {
                    existingAdmin.setSocietyId(null);
                    modified = true;
                }
                if (existingAdmin.getStatus() != Status.ACTIVE) {
                    existingAdmin.setStatus(Status.ACTIVE);
                    modified = true;
                }
                if (!passwordEncoder.matches(cleanPassword, existingAdmin.getPasswordHash())) {
                    existingAdmin.setPasswordHash(passwordEncoder.encode(cleanPassword));
                    modified = true;
                }
                if (modified) {
                    userRepository.save(existingAdmin);
                    log.info("Platform admin roles/credentials synced for: {}", cleanEmail);
                } else {
                    log.info("Platform admin verified: {}", cleanEmail);
                }
            }, () -> {
                User admin = User.builder()
                        .email(cleanEmail)
                        .passwordHash(passwordEncoder.encode(cleanPassword))
                        .firstName("Platform")
                        .lastName("Admin")
                        .role(null)
                        .platformRole(PlatformRole.PLATFORM_ADMIN)
                        .status(Status.ACTIVE)
                        .societyId(null)
                        .build();
                userRepository.save(admin);
                log.info("Platform admin seeded: {}", cleanEmail);
            });

            // Ensure all registered non-platform societies have their official 1 community group created
            // and their residents auto-joined.
            if (societyGroupService != null) {
                societyRepository.findAll().stream()
                        .filter(s -> !"PLATFORM-001".equals(s.getRegistrationNumber()))
                        .forEach(s -> {
                            try {
                                societyGroupService.createOrGetGroupForSociety(s);
                                userRepository.findBySocietyId(s.getId(), org.springframework.data.domain.Pageable.unpaged())
                                        .forEach(u -> {
                                            try {
                                                societyGroupService.autoJoinResident(s.getId(), u.getId());
                                            } catch (Exception ex) {
                                                log.debug("Auto-join resident during seeder for {}: {}", u.getEmail(), ex.getMessage());
                                            }
                                        });
                            } catch (Exception ex) {
                                log.warn("Failed to verify society group during seeding for society {}: {}", s.getId(), ex.getMessage());
                            }
                        });
            }
        });
    }
}