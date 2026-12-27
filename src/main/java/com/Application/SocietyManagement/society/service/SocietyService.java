package com.Application.SocietyManagement.society.service;

import com.Application.SocietyManagement.core.service.S3Service;
import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.core.util.JoinCodeGenerator;
import com.Application.SocietyManagement.society.dto.RegisterSocietyRequest;
import com.Application.SocietyManagement.society.dto.SocietyResponse;
import com.Application.SocietyManagement.society.dto.VerifySocietyRequest;
import com.Application.SocietyManagement.society.entity.Society;
import com.Application.SocietyManagement.society.enums.SocietyStatus;
import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import com.Application.SocietyManagement.society.enums.SubscriptionStatus;
import com.Application.SocietyManagement.society.repository.SocietyRepository;
import com.Application.SocietyManagement.users.dto.PagedResponse;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class SocietyService {

    private final SocietyRepository societyRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final S3Service s3Service;
    private final JoinCodeGenerator joinCodeGenerator;
    private final com.Application.SocietyManagement.communication.service.SocietyGroupService societyGroupService;

    @Value("${platform.trial-days:14}")
    private int trialDays;

    // ── Public: Society Registration ──

    public Map<String, String> register(
            RegisterSocietyRequest request,
            MultipartFile document) throws IOException {

        // validations
        if (societyRepository.existsByRegistrationNumber(
                request.getRegistrationNumber())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Society with this registration number already exists");
        }

        if (TenantContext.supplyAsSystem(() -> userRepository.findByEmail(request.getEmail())).isPresent()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Email already registered");
        }

        // upload document to S3
        String documentKey = null;
        if (document != null && !document.isEmpty()) {
            if (document.getSize() > 5 * 1024 * 1024) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Document size exceeds 5MB limit");
            }
            String contentType = document.getContentType();
            if (contentType == null || !(contentType.equalsIgnoreCase("application/pdf")
                    || contentType.equalsIgnoreCase("image/jpeg")
                    || contentType.equalsIgnoreCase("image/png")
                    || contentType.equalsIgnoreCase("image/jpg"))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF, JPEG, and PNG files are allowed");
            }

            documentKey = s3Service.uploadFile(
                    document.getBytes(),
                    contentType,
                    "society-documents"
            );
        }

        // generate unique join code
        String joinCode = generateUniqueJoinCode();

        // create society
        Society society = Society.builder()
                .name(request.getName())
                .registrationNumber(request.getRegistrationNumber())
                .address(request.getAddress())
                .city(request.getCity())
                .state(request.getState())
                .pincode(request.getPincode())
                .totalFlats(request.getTotalFlats())
                .adminEmail(request.getEmail())
                .status(SocietyStatus.PENDING_VERIFICATION)
                .documentUrl(documentKey)
                .joinCode(joinCode)
                .societyCode(joinCode)
                .plan(SubscriptionPlan.TRIAL)
                .subscriptionStatus(SubscriptionStatus.TRIAL)
                .build();

        Society saved = societyRepository.save(society);

        // create SUPER_ADMIN user
        User superAdmin = User.builder()
                .societyId(saved.getId())
                .email(request.getEmail())
                .phone(request.getPhone())
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .firstName(request.getFirstName())
                .lastName(request.getLastName())
                .role(Roles.SUPER_ADMIN)
                .platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.PENDING) // active after society verified
                .build();

        TenantContext.runAsTenant(saved.getId(), () -> {
            User savedAdmin = userRepository.save(superAdmin);

            // link superAdmin to society
            saved.setSuperAdminId(savedAdmin.getId());
            societyRepository.save(saved);

            // Automatically create the 1 official group for the society and auto-join the admin
            if (societyGroupService != null) {
                societyGroupService.createOrGetGroupForSociety(saved);
                societyGroupService.autoJoinResident(saved.getId(), savedAdmin.getId());
            }
        });

        log.info("Society registered: {} by {}",
                saved.getName(), request.getEmail());

        return Map.of(
                "message", "Society registered successfully. " +
                        "Verification takes 1-2 business days.",
                "societyId", saved.getId(),
                "status", "PENDING_VERIFICATION"
        );
    }

    // ── Platform Admin: Verify Society ──

    public SocietyResponse verify(String societyId,
                                  VerifySocietyRequest request,
                                  String platformAdminId) {

        Society society = findById(societyId);

        if (society.getStatus() != SocietyStatus.PENDING_VERIFICATION) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Society is not pending verification");
        }

        if (request.getStatus() == SocietyStatus.REJECTED) {
            if (request.getRejectionReason() == null ||
                    request.getRejectionReason().isBlank()) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Rejection reason is required");
            }
            society.setStatus(SocietyStatus.REJECTED);
            society.setRejectionReason(request.getRejectionReason());
            log.info("Society rejected: {}", societyId);

        } else if (request.getStatus() == SocietyStatus.ACTIVE) {
            society.setStatus(SocietyStatus.ACTIVE);
            society.setVerifiedAt(Instant.now());
            society.setVerifiedBy(platformAdminId);
            society.setTrialEndsAt(
                    Instant.now().plus(trialDays, ChronoUnit.DAYS));

            // activate the SUPER_ADMIN
            userRepository.findById(society.getSuperAdminId())
                    .ifPresent(admin -> {
                        admin.setStatus(Status.ACTIVE);
                        userRepository.save(admin);
                    });

            log.info("Society approved: {} trial ends: {}",
                    societyId, society.getTrialEndsAt());
        }

        return SocietyResponse.from(societyRepository.save(society));
    }

    // ── Public: Join via code ──

    public SocietyResponse getByJoinCode(String joinCode) {
        Society society = societyRepository.findByJoinCode(joinCode)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Invalid join code"));

        if (society.getStatus() != SocietyStatus.ACTIVE) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "This society is not active");
        }

        return SocietyResponse.forPublicJoin(society);
    }

    // ── Platform Admin: List all societies ──

    public PagedResponse<SocietyResponse> listAll(
            SocietyStatus status, int page, int size) {

        Pageable pageable = PageRequest.of(page, size,
                Sort.by(Sort.Direction.DESC, "createdAt"));

        Page<Society> result = status != null
                ? societyRepository.findByStatus(status, pageable)
                : societyRepository.findAll(pageable);

        return PagedResponse.<SocietyResponse>builder()
                .content(result.getContent().stream()
                        .map(SocietyResponse::from)
                        .toList())
                .page(result.getNumber())
                .size(result.getSize())
                .totalElements(result.getTotalElements())
                .totalPages(result.getTotalPages())
                .build();
    }

    // ── Authenticated: Get own society ──
    private static final long SOCIETY_CACHE_TTL_MS = 30_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, CachedSocietyResponse> societyCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private record CachedSocietyResponse(SocietyResponse response, long expiresAt) {}

    public SocietyResponse getMySociety() {
        User currentUser = null;
        org.springframework.security.core.Authentication auth =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof User u) {
            currentUser = u;
        }
        return getMySociety(currentUser);
    }

    public SocietyResponse getMySociety(User currentUser) {
        String societyId = requireSocietyId();
        boolean privileged = currentUser != null && (
                currentUser.getPlatformRole() == PlatformRole.PLATFORM_ADMIN ||
                currentUser.getRole() == Roles.ADMIN ||
                currentUser.getRole() == Roles.SUPER_ADMIN
        );

        long now = System.currentTimeMillis();
        String cacheKey = societyId + ":" + (privileged ? "priv" : "pub");
        CachedSocietyResponse cached = societyCache.get(cacheKey);
        if (cached != null && now < cached.expiresAt()) {
            return cached.response();
        }

        SocietyResponse response = SocietyResponse.from(findById(societyId), privileged);
        societyCache.put(cacheKey, new CachedSocietyResponse(response, now + SOCIETY_CACHE_TTL_MS));
        return response;
    }

    // ── Document URL (presigned) ──

    public String getDocumentUrl(String societyId) {
        Society society = findById(societyId);
        if (society.getDocumentUrl() == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "No document uploaded");
        }
        return s3Service.generatePresignedUrl(society.getDocumentUrl());
    }

    private Society findById(String societyId) {
        return societyRepository.findById(societyId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Society not found"));
    }

    private String requireSocietyId() {
        String societyId = TenantContext.getSocietyId();
        if (societyId == null || societyId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No society context");
        }
        return societyId;
    }

    private String generateUniqueJoinCode() {
        String code;
        do {
            code = joinCodeGenerator.generate();
        } while (societyRepository.findByJoinCode(code).isPresent());
        return code;
    }
}
