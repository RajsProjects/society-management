package com.Application.SocietyManagement.core.security;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.enums.Roles;
import com.Application.SocietyManagement.users.enums.Status;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.Application.SocietyManagement.core.config.AsyncConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwe;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.CompressionAlgorithm;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("Security: JWT Integrity, Signature & Claim Verification Test Suite")
class JwtSecurityTest {

    private static final String STRONG_SECRET = "super-secure-jwt-signing-key-for-unit-tests-256-bits!";
    private static final long EXPIRATION_MS = 3600000L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private JwtService jwtService;
    private CustomUserDetailsService userDetailsService;
    private FilterChain filterChain;
    private JwtAuthenticationFilter jwtAuthenticationFilter;
    private User testUser;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService();
        ReflectionTestUtils.setField(jwtService, "SECRET", STRONG_SECRET);
        ReflectionTestUtils.setField(jwtService, "EXPIRATION", EXPIRATION_MS);
        jwtService.validateConfiguration();

        userDetailsService = mock(CustomUserDetailsService.class);
        filterChain = mock(FilterChain.class);
        jwtAuthenticationFilter = new JwtAuthenticationFilter(jwtService, userDetailsService);

        testUser = User.builder()
                .email("resident@civiclink.in")
                .role(Roles.RESIDENT)
                .platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.ACTIVE)
                .societyId("soc-green-valley")
                .build();
        testUser.setId("user-uuid-100");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @Test
    @DisplayName("JWT Config: Rejects weak signing keys shorter than 32 bytes (256 bits)")
    void validateConfiguration_rejectsShortKey() {
        JwtService weakJwtService = new JwtService();
        ReflectionTestUtils.setField(weakJwtService, "SECRET", "short-secret-123");
        ReflectionTestUtils.setField(weakJwtService, "EXPIRATION", EXPIRATION_MS);

        assertThatThrownBy(weakJwtService::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes (256 bits)");
    }

    @Test
    @DisplayName("JWT Generation: Successfully generates token with expected claims and valid signature")
    void generateToken_hasExpectedClaims() {
        String token = jwtService.generateToken(testUser);

        assertThat(token).isNotBlank();
        assertThat(jwtService.isValid(token)).isTrue();
        assertThat(jwtService.extractEmail(token)).isEqualTo("resident@civiclink.in");
        assertThat(jwtService.extractRole(token)).isEqualTo(Roles.RESIDENT.name());
        assertThat(jwtService.extractPlatformRole(token)).isEqualTo(PlatformRole.SOCIETY_USER.name());
        assertThat(jwtService.extractSocietyId(token)).isEqualTo("soc-green-valley");
    }

    @Test
    @DisplayName("JWT Integrity: Tampering with claims payload invalidates HMAC-SHA signature")
    void claimTampering_invalidatesSignature() {
        String token = jwtService.generateToken(testUser);
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);

        // Decode payload, modify role from RESIDENT to ADMIN, re-encode without valid signature
        String header = parts[0];
        String signature = parts[2];

        // Craft rogue payload with forged ADMIN role
        SecretKey rogueKey = Keys.hmacShaKeyFor("different-unauthorized-secret-key-32-bytes!".getBytes(StandardCharsets.UTF_8));
        String forgedToken = Jwts.builder()
                .subject("resident@civiclink.in")
                .claim("role", Roles.ADMIN.name())
                .claim("societyId", "soc-green-valley")
                .signWith(rogueKey)
                .compact();

        // Validate that our actual application parser rejects the forged token
        assertThat(jwtService.isValid(forgedToken)).isFalse();
        assertThat(jwtService.parseAndValidateClaims(forgedToken)).isNull();
    }

    @Test
    @DisplayName("JWT Expiration: Token with past expiration date is detected as expired")
    void expiredToken_isDetectedAndRejected() {
        SecretKey key = Keys.hmacShaKeyFor(STRONG_SECRET.getBytes(StandardCharsets.UTF_8));
        String expiredToken = Jwts.builder()
                .subject("resident@civiclink.in")
                .expiration(new Date(System.currentTimeMillis() - 60000))
                .signWith(key)
                .compact();

        assertThat(jwtService.isTokenExpired(expiredToken)).isTrue();
        assertThat(jwtService.isValid(expiredToken)).isFalse();
    }

    @Test
    @DisplayName("JWT Confidentiality: Token contains no sensitive credentials or password hashes")
    void tokenContainsNoPasswordsOrHashes() {
        String token = jwtService.generateToken(testUser);
        Claims claims = jwtService.parseAndValidateClaims(token);

        assertThat(claims).isNotNull();
        assertThat(claims.get("password")).isNull();
        assertThat(claims.get("passwordHash")).isNull();
        assertThat(claims.get("secret")).isNull();
    }

    @Test
    @DisplayName("JWT Robustness: Null, empty, or whitespace tokens safely return null without throwing")
    void blankTokensSafelyRejected() {
        assertThat(jwtService.isValid(null)).isFalse();
        assertThat(jwtService.isValid("")).isFalse();
        assertThat(jwtService.isValid("   ")).isFalse();
        assertThat(jwtService.parseAndValidateClaims(null)).isNull();
        assertThat(jwtService.parseAndValidateClaims("")).isNull();
    }

    @Test
    @DisplayName("JWT Config: Rejects null and blank signing keys explicitly")
    void validateConfiguration_rejectsNullAndBlankKeys() {
        JwtService nullKeyService = new JwtService();
        ReflectionTestUtils.setField(nullKeyService, "SECRET", null);
        ReflectionTestUtils.setField(nullKeyService, "EXPIRATION", EXPIRATION_MS);
        assertThatThrownBy(nullKeyService::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes (256 bits)");

        JwtService blankKeyService = new JwtService();
        ReflectionTestUtils.setField(blankKeyService, "SECRET", "   ");
        ReflectionTestUtils.setField(blankKeyService, "EXPIRATION", EXPIRATION_MS);
        assertThatThrownBy(blankKeyService::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes (256 bits)");
    }

    @Test
    @DisplayName("CVE-2026-142242: Rejects authentic DEF- and GZIP-compressed RSA-OAEP JWE bombs without decompression")
    void compressedJweBomb_isRejectedByServiceAndFilter() throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair rsaPair = keyGen.generateKeyPair();

        // 1 MB highly compressible payload inflates massively yet yields a compact JWE under MAX_TOKEN_LENGTH.
        byte[] compressiblePayload = "A".repeat(1024 * 1024).getBytes(StandardCharsets.UTF_8);

        for (CompressionAlgorithm alg : new CompressionAlgorithm[]{Jwts.ZIP.DEF, Jwts.ZIP.GZIP}) {
            String jweBomb = Jwts.builder()
                    .content(compressiblePayload, "text/plain")
                    .encryptWith(rsaPair.getPublic(), Jwts.KEY.RSA_OAEP_256, Jwts.ENC.A256GCM)
                    .compressWith(alg)
                    .compact();

            // Sanity-check: compact JWE has 5 dot-separated parts, fits under MAX_TOKEN_LENGTH,
            // and is genuinely decryptable/decompressible by a JWE parser holding the private key.
            assertThat(jweBomb.split("\\.", -1)).hasSize(5);
            assertThat(jweBomb.length()).isLessThan(JwtService.MAX_TOKEN_LENGTH);
            Jwe<byte[]> control = Jwts.parser()
                    .decryptWith(rsaPair.getPrivate())
                    .build()
                    .parseEncryptedContent(jweBomb);
            assertThat(control.getPayload()).hasSize(compressiblePayload.length);

            assertThat(jwtService.isValid(jweBomb)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(jweBomb)).isNull();
            assertThat(jwtService.isTokenExpired(jweBomb)).isTrue();

            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
            request.addHeader("Authorization", "Bearer " + jweBomb);
            MockHttpServletResponse response = new MockHttpServletResponse();

            jwtAuthenticationFilter.doFilter(request, response, filterChain);

            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            assertThat(TenantContext.getSocietyId()).isNull();
        }

        verifyNoInteractions(userDetailsService, filterChain);
    }

    @Test
    @DisplayName("CVE-2026-142242: Rejects DEF- and GZIP-compressed JWS signed with rogue key before decompression")
    void compressedRogueJws_isRejectedByServiceAndFilter() throws Exception {
        SecretKey rogueKey = Keys.hmacShaKeyFor("different-unauthorized-secret-key-32-bytes!".getBytes(StandardCharsets.UTF_8));
        String hugeClaimPadding = "B".repeat(1024 * 1024);

        for (CompressionAlgorithm alg : new CompressionAlgorithm[]{Jwts.ZIP.DEF, Jwts.ZIP.GZIP}) {
            String compressedRogueJws = Jwts.builder()
                    .subject("resident@civiclink.in")
                    .claim("role", Roles.SUPER_ADMIN.name())
                    .claim("pad", hugeClaimPadding)
                    .compressWith(alg)
                    .signWith(rogueKey)
                    .compact();

            assertThat(compressedRogueJws.split("\\.", -1)).hasSize(3);
            assertThat(compressedRogueJws.length()).isLessThan(JwtService.MAX_TOKEN_LENGTH);

            assertThat(jwtService.isValid(compressedRogueJws)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(compressedRogueJws)).isNull();

            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
            request.addHeader("Authorization", "Bearer " + compressedRogueJws);
            MockHttpServletResponse response = new MockHttpServletResponse();

            jwtAuthenticationFilter.doFilter(request, response, filterChain);

            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }

        verifyNoInteractions(userDetailsService, filterChain);
    }

    @Test
    @DisplayName("JWT Security: Rejects alg=none unsecured tokens including compressed DEF variant")
    void unsecuredAlgNoneTokens_areRejected() throws Exception {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String plainNone = b64.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + b64.encodeToString("{\"sub\":\"admin@civiclink.in\",\"role\":\"SUPER_ADMIN\"}".getBytes(StandardCharsets.UTF_8))
                + ".";

        ByteArrayOutputStream deflated = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(deflated)) {
            dos.write(("{\"sub\":\"admin@civiclink.in\",\"pad\":\"" + "C".repeat(256 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8));
        }
        String compressedNone = b64.encodeToString("{\"alg\":\"none\",\"zip\":\"DEF\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + b64.encodeToString(deflated.toByteArray())
                + ".";

        for (String forged : new String[]{plainNone, compressedNone}) {
            assertThat(jwtService.isValid(forged)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(forged)).isNull();

            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
            request.addHeader("Authorization", "Bearer " + forged);
            MockHttpServletResponse response = new MockHttpServletResponse();
            jwtAuthenticationFilter.doFilter(request, response, filterChain);
            assertThat(response.getStatus()).isEqualTo(401);
        }

        verifyNoInteractions(userDetailsService, filterChain);
    }

    @Test
    @DisplayName("JWT DoS Guard: Rejects oversized Bearer tokens exceeding MAX_TOKEN_LENGTH before parsing")
    void oversizedTokens_areRejectedBeforeParsing() throws Exception {
        String justOverLimit = "a".repeat(JwtService.MAX_TOKEN_LENGTH + 1);
        String hugeToken = "a." + "b".repeat(100_000) + ".c";

        for (String token : new String[]{justOverLimit, hugeToken}) {
            assertThat(jwtService.isValid(token)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(token)).isNull();
            assertThat(jwtService.isTokenExpired(token)).isTrue();
            assertThatThrownBy(() -> jwtService.extractEmail(token))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid or oversized JWT token");
        }

        JwtService spiedService = spy(jwtService);
        JwtAuthenticationFilter filterWithSpy = new JwtAuthenticationFilter(spiedService, userDetailsService);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
        request.addHeader("Authorization", "Bearer " + justOverLimit);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterWithSpy.doFilter(request, response, filterChain);

        assertThat(response.getStatus()).isEqualTo(401);
        verify(spiedService, never()).parseAndValidateClaims(any());
        verifyNoInteractions(userDetailsService, filterChain);
    }

    @Test
    @DisplayName("JwtAuthenticationFilter: Properly escapes crafted request URI in 401 and 403 JSON responses")
    void jwtFilter_escapesCraftedRequestUriInJsonErrors() throws Exception {
        String maliciousUri = "/api/v1/users\",\"admin\":true,\"x\":\"\\";

        // 401 invalid token scenario
        MockHttpServletRequest req401 = new MockHttpServletRequest("GET", maliciousUri);
        req401.addHeader("Authorization", "Bearer invalid.token.value");
        MockHttpServletResponse res401 = new MockHttpServletResponse();
        jwtAuthenticationFilter.doFilter(req401, res401, filterChain);

        assertThat(res401.getStatus()).isEqualTo(401);
        Map<String, Object> body401 = OBJECT_MAPPER.readValue(res401.getContentAsString(), new TypeReference<>() {});
        assertThat(body401).containsOnlyKeys("status", "error", "message", "path");
        assertThat(body401.get("status")).isEqualTo(401);
        assertThat(body401.get("error")).isEqualTo("Unauthorized");
        assertThat(body401.get("path")).isEqualTo(maliciousUri);

        // 403 inactive account scenario
        User blockedUser = User.builder()
                .email("blocked@civiclink.in")
                .role(Roles.RESIDENT)
                .platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.BLOCKED)
                .societyId("soc-green-valley")
                .build();
        when(userDetailsService.loadUserByUsername("blocked@civiclink.in")).thenReturn(blockedUser);

        MockHttpServletRequest req403 = new MockHttpServletRequest("GET", maliciousUri);
        req403.addHeader("Authorization", "Bearer " + jwtService.generateToken(blockedUser));
        MockHttpServletResponse res403 = new MockHttpServletResponse();
        jwtAuthenticationFilter.doFilter(req403, res403, filterChain);

        assertThat(res403.getStatus()).isEqualTo(403);
        Map<String, Object> body403 = OBJECT_MAPPER.readValue(res403.getContentAsString(), new TypeReference<>() {});
        assertThat(body403).containsOnlyKeys("status", "error", "message", "path");
        assertThat(body403.get("status")).isEqualTo(403);
        assertThat(body403.get("error")).isEqualTo("Forbidden");
        assertThat(body403.get("path")).isEqualTo(maliciousUri);
        verify(filterChain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("JwtAuthenticationFilter: Accepts valid HMAC JWS, populates auth and tenant context, and clears tenant afterward")
    void jwtFilter_validToken_authenticatesAndClearsTenantContext() throws Exception {
        String token = jwtService.generateToken(testUser);
        when(userDetailsService.loadUserByUsername("resident@civiclink.in")).thenReturn(testUser);

        final String[] capturedSociety = new String[1];
        final String[] capturedPrincipal = new String[1];
        FilterChain assertingChain = (req, res) -> {
            capturedSociety[0] = TenantContext.getSocietyId();
            capturedPrincipal[0] = SecurityContextHolder.getContext().getAuthentication().getName();
        };

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();

        jwtAuthenticationFilter.doFilter(request, response, assertingChain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(capturedSociety[0]).isEqualTo("soc-green-valley");
        assertThat(capturedPrincipal[0]).isEqualTo("resident@civiclink.in");
        assertThat(TenantContext.getSocietyId()).isNull();
    }

    @Test
    @DisplayName("JWT Compression Policy: Rejects validly signed DEF, GZIP, unsupported, sentinel, and malformed zip JWS tokens")
    void compressedAndUnsupportedZipJws_areRejectedEvenWhenValidlySigned() {
        SecretKey key = Keys.hmacShaKeyFor(STRONG_SECRET.getBytes(StandardCharsets.UTF_8));
        Date exp = new Date(System.currentTimeMillis() + 60_000);

        String validUncompressed = Jwts.builder()
                .subject("resident@civiclink.in")
                .claim("societyId", "soc-green-valley")
                .expiration(exp)
                .signWith(key)
                .compact();
        assertThat(jwtService.isValid(validUncompressed)).isTrue();

        // Validly signed DEF and GZIP compressed tokens must be rejected by the disabled-compression sentinel.
        for (CompressionAlgorithm alg : new CompressionAlgorithm[]{Jwts.ZIP.DEF, Jwts.ZIP.GZIP}) {
            String validCompressed = Jwts.builder()
                    .subject("resident@civiclink.in")
                    .claim("societyId", "soc-green-valley")
                    .expiration(exp)
                    .compressWith(alg)
                    .signWith(key)
                    .compact();
            assertThat(jwtService.isValid(validCompressed)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(validCompressed)).isNull();
        }

        // Validly signed tokens carrying unexpected/unsupported zip headers or malformed compressed payloads.
        String unsupportedZip = Jwts.builder()
                .header().add("zip", "LZMA").and()
                .subject("resident@civiclink.in")
                .expiration(exp)
                .signWith(key)
                .compact();
        String sentinelZip = Jwts.builder()
                .header().add("zip", "__compression_disabled__").and()
                .subject("resident@civiclink.in")
                .expiration(exp)
                .signWith(key)
                .compact();
        String malformedCompressed = Jwts.builder()
                .header().add("zip", "DEF").and()
                .content(new byte[]{0x01, 0x02, 0x03, 0x04})
                .signWith(key)
                .compact();

        for (String token : List.of(unsupportedZip, sentinelZip, malformedCompressed)) {
            assertThat(jwtService.isValid(token)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(token)).isNull();
        }

        // Oversized compressed JWS exceeding MAX_TOKEN_LENGTH (random incompressible payload)
        byte[] pseudoRandom = new byte[5000];
        new java.util.Random(42L).nextBytes(pseudoRandom);
        String oversizedCompressed = Jwts.builder()
                .header().add("zip", "DEF").and()
                .content(pseudoRandom)
                .signWith(key)
                .compact();
        assertThat(oversizedCompressed.length()).isGreaterThan(JwtService.MAX_TOKEN_LENGTH);
        assertThat(jwtService.isValid(oversizedCompressed)).isFalse();
    }

    @Test
    @DisplayName("JWT Validation: Rejects malformed Base64URL, invalid JSON header, unsupported alg, and missing exp claim")
    void malformedStructureHeaderAlgAndMissingExp_areRejected() throws Exception {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        SecretKey key = Keys.hmacShaKeyFor(STRONG_SECRET.getBytes(StandardCharsets.UTF_8));

        String badBase64 = "!!!.@@@.###";
        String badJsonHeader = b64.encodeToString("{not-json".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString("{\"sub\":\"a\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString("sig".getBytes(StandardCharsets.UTF_8));
        String missingExp = Jwts.builder()
                .subject("resident@civiclink.in")
                .claim("societyId", "soc-green-valley")
                .signWith(key)
                .compact();

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        String rsaSigned = Jwts.builder()
                .subject("resident@civiclink.in")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(kpg.generateKeyPair().getPrivate(), Jwts.SIG.RS256)
                .compact();

        for (String token : List.of(badBase64, badJsonHeader, missingExp, rsaSigned,
                "a.b", "a.b.c.d", "a..c", ".b.c", "a.b.", "   ")) {
            assertThat(jwtService.isValid(token)).isFalse();
            assertThat(jwtService.parseAndValidateClaims(token)).isNull();
        }

        // Spec-accurate raw DEFLATE (nowrap=true) compressed alg=none token is rejected
        ByteArrayOutputStream rawDeflated = new ByteArrayOutputStream();
        try (DeflaterOutputStream dos = new DeflaterOutputStream(rawDeflated, new Deflater(Deflater.DEFAULT_COMPRESSION, true))) {
            dos.write("{\"sub\":\"admin@civiclink.in\"}".getBytes(StandardCharsets.UTF_8));
        }
        String rawDefNone = b64.encodeToString("{\"alg\":\"none\",\"zip\":\"DEF\"}".getBytes(StandardCharsets.UTF_8))
                + "." + b64.encodeToString(rawDeflated.toByteArray()) + ".";
        assertThat(jwtService.isValid(rawDefNone)).isFalse();
    }

    @Test
    @DisplayName("JwtAuthenticationFilter: Rejects missing subject, deleted user, and null userDetails with UTF-8 401 and clears contexts")
    void jwtFilter_missingSubDeletedUserNullUserDetails_return401Utf8AndClearContexts() throws Exception {
        SecretKey key = Keys.hmacShaKeyFor(STRONG_SECRET.getBytes(StandardCharsets.UTF_8));
        Date exp = new Date(System.currentTimeMillis() + 60_000);

        String missingSubToken = Jwts.builder()
                .claim("societyId", "soc-attacker")
                .expiration(exp)
                .signWith(key)
                .compact();
        String validToken = jwtService.generateToken(testUser);

        // 1. Missing subject claim
        seedStaleContexts();
        MockHttpServletResponse resMissingSub = invokeFilter("Bearer " + missingSubToken);
        assertUnauthorizedUtf8AndClean(resMissingSub, missingSubToken);
        verifyNoInteractions(userDetailsService);

        // 2. Deleted / unknown user (UsernameNotFoundException)
        when(userDetailsService.loadUserByUsername("resident@civiclink.in"))
                .thenThrow(new UsernameNotFoundException("User not found"));
        seedStaleContexts();
        MockHttpServletResponse resDeleted = invokeFilter("Bearer " + validToken);
        assertUnauthorizedUtf8AndClean(resDeleted, validToken);

        // 3. UserDetailsService returns null
        org.mockito.Mockito.reset(userDetailsService);
        when(userDetailsService.loadUserByUsername("resident@civiclink.in")).thenReturn(null);
        seedStaleContexts();
        MockHttpServletResponse resNullUser = invokeFilter("Bearer " + validToken);
        assertUnauthorizedUtf8AndClean(resNullUser, validToken);
        verifyNoInteractions(filterChain);
    }

    @Test
    @DisplayName("JwtAuthenticationFilter: Clears stale TenantContext on anonymous request, downstream exceptions, and tenant switching")
    void jwtFilter_tenantAndSecurityContextLifecycle_isolatedAcrossRequests() throws Exception {
        // 1. Stale TenantContext cleared on request without Authorization header
        TenantContext.setSocietyId("stale-tenant");
        AtomicReference<String> anonTenant = new AtomicReference<>("unset");
        MockHttpServletRequest anonReq = new MockHttpServletRequest("GET", "/api/v1/health");
        jwtAuthenticationFilter.doFilter(anonReq, new MockHttpServletResponse(), (req, res) -> anonTenant.set(TenantContext.getSocietyId()));
        assertThat(anonTenant.get()).isNull();
        assertThat(TenantContext.getSocietyId()).isNull();

        // 2. Sequential requests from Tenant A -> Tenant B -> Platform Admin (claiming soc-other) -> stale-claim User
        User tenantA = User.builder().email("a@soc.in").role(Roles.RESIDENT).platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.ACTIVE).societyId("soc-A").build();
        User tenantB = User.builder().email("b@soc.in").role(Roles.RESIDENT).platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.ACTIVE).societyId("soc-B").build();
        User platformAdmin = User.builder().email("ops@platform.in").platformRole(PlatformRole.PLATFORM_ADMIN)
                .status(Status.ACTIVE).societyId(null).build();
        SecretKey key = Keys.hmacShaKeyFor(STRONG_SECRET.getBytes(StandardCharsets.UTF_8));
        String platformTokenWithClaim = Jwts.builder()
                .subject("ops@platform.in")
                .claim("societyId", "soc-injected")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key)
                .compact();
        String staleClaimTokenForA = Jwts.builder()
                .subject("a@soc.in")
                .claim("societyId", "soc-OLD")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key)
                .compact();

        when(userDetailsService.loadUserByUsername("a@soc.in")).thenReturn(tenantA);
        when(userDetailsService.loadUserByUsername("b@soc.in")).thenReturn(tenantB);
        when(userDetailsService.loadUserByUsername("ops@platform.in")).thenReturn(platformAdmin);

        assertThat(captureTenantForToken(jwtService.generateToken(tenantA))).isEqualTo("soc-A");
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(captureTenantForToken(jwtService.generateToken(tenantB))).isEqualTo("soc-B");
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(captureTenantForToken(platformTokenWithClaim)).isNull();
        assertThat(TenantContext.getSocietyId()).isNull();
        assertThat(captureTenantForToken(staleClaimTokenForA)).isEqualTo("soc-A");
        assertThat(TenantContext.getSocietyId()).isNull();

        // 3. Downstream ServletException & RuntimeException still clear TenantContext
        for (Exception thrown : List.of(new ServletException("boom"), new RuntimeException("boom"))) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/users/me");
            req.addHeader("Authorization", "Bearer " + jwtService.generateToken(tenantA));
            assertThatThrownBy(() -> jwtAuthenticationFilter.doFilter(req, new MockHttpServletResponse(), (r, s) -> {
                assertThat(TenantContext.getSocietyId()).isEqualTo("soc-A");
                if (thrown instanceof ServletException se) {
                    throw se;
                }
                throw (RuntimeException) thrown;
            })).isSameAs(thrown);
            assertThat(TenantContext.getSocietyId()).isNull();
        }
    }

    @Test
    @DisplayName("AsyncConfig: TaskExecutor isolates SecurityContext, Authentication, and mutable User principal without credentials")
    void asyncTaskExecutor_isolatesSecurityContextAndClearsWorkerThreadLocals() throws Exception {
        TaskExecutor executor = new AsyncConfig().taskExecutor();
        TenantContext.setSocietyId("soc-async");

        User mutableParentPrincipal = User.builder()
                .email("resident@civiclink.in")
                .passwordHash("$2a$10$secretHashMustNotPropagate")
                .fcmToken("fcm-secret-token")
                .role(Roles.RESIDENT)
                .platformRole(PlatformRole.SOCIETY_USER)
                .status(Status.ACTIVE)
                .societyId("soc-async")
                .build();
        mutableParentPrincipal.setId("user-1");

        SecurityContext parentCtx = SecurityContextHolder.createEmptyContext();
        UsernamePasswordAuthenticationToken parentAuth = new UsernamePasswordAuthenticationToken(
                mutableParentPrincipal, "sensitive-credential", mutableParentPrincipal.getAuthorities());
        parentCtx.setAuthentication(parentAuth);
        SecurityContextHolder.setContext(parentCtx);

        AtomicReference<String> seenTenant = new AtomicReference<>();
        AtomicReference<String> seenUser = new AtomicReference<>();
        AtomicReference<Boolean> sameContextInstance = new AtomicReference<>();
        AtomicReference<Boolean> sameAuthInstance = new AtomicReference<>();
        AtomicReference<Boolean> samePrincipalInstance = new AtomicReference<>();
        AtomicReference<Boolean> principalIsUserEntity = new AtomicReference<>();
        AtomicReference<Object> workerCredentials = new AtomicReference<>("unset");
        AtomicReference<String> workerPrincipalPassword = new AtomicReference<>("unset");
        AtomicReference<Boolean> authoritiesImmutable = new AtomicReference<>(false);
        CountDownLatch latch = new CountDownLatch(1);

        executor.execute(() -> {
            try {
                SecurityContext workerCtx = SecurityContextHolder.getContext();
                org.springframework.security.core.Authentication workerAuth = workerCtx.getAuthentication();
                Object workerPrincipal = workerAuth.getPrincipal();
                seenTenant.set(TenantContext.getSocietyId());
                seenUser.set(workerAuth.getName());
                sameContextInstance.set(workerCtx == parentCtx);
                sameAuthInstance.set(workerAuth == parentAuth);
                samePrincipalInstance.set(workerPrincipal == mutableParentPrincipal);
                principalIsUserEntity.set(workerPrincipal instanceof User);
                workerCredentials.set(workerAuth.getCredentials());
                if (workerPrincipal instanceof org.springframework.security.core.userdetails.UserDetails ud) {
                    workerPrincipalPassword.set(ud.getPassword());
                }
                try {
                    ((java.util.Collection) workerAuth.getAuthorities())
                            .add(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"));
                } catch (UnsupportedOperationException expected) {
                    authoritiesImmutable.set(true);
                }
                // Mutating worker Authentication and SecurityContext must not affect parent request thread or User principal.
                workerAuth.setAuthenticated(false);
                workerCtx.setAuthentication(null);
            } finally {
                latch.countDown();
            }
        });

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(seenTenant.get()).isEqualTo("soc-async");
        assertThat(seenUser.get()).isEqualTo("resident@civiclink.in");
        assertThat(sameContextInstance.get()).isFalse();
        assertThat(sameAuthInstance.get()).isFalse();
        assertThat(samePrincipalInstance.get()).isFalse();
        assertThat(principalIsUserEntity.get()).isFalse();
        assertThat(workerCredentials.get()).isNull();
        assertThat(workerPrincipalPassword.get()).isNull();
        assertThat(authoritiesImmutable.get()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(parentAuth);
        assertThat(parentAuth.isAuthenticated()).isTrue();
        assertThat(parentAuth.getAuthorities()).hasSize(1);
        assertThat(mutableParentPrincipal.getEmail()).isEqualTo("resident@civiclink.in");
        assertThat(mutableParentPrincipal.getSocietyId()).isEqualTo("soc-async");
        assertThat(mutableParentPrincipal.getRole()).isEqualTo(Roles.RESIDENT);
        assertThat(mutableParentPrincipal.getPasswordHash()).isEqualTo("$2a$10$secretHashMustNotPropagate");

        // AnonymousAuthenticationToken must not be promoted into an authenticated tenant principal.
        SecurityContext anonCtx = SecurityContextHolder.createEmptyContext();
        anonCtx.setAuthentication(new org.springframework.security.authentication.AnonymousAuthenticationToken(
                "anonKey", "anonymousUser",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        SecurityContextHolder.setContext(anonCtx);
        AtomicReference<org.springframework.security.core.Authentication> seenAnon = new AtomicReference<>();
        CountDownLatch anonLatch = new CountDownLatch(1);
        executor.execute(() -> {
            try {
                seenAnon.set(SecurityContextHolder.getContext().getAuthentication());
            } finally {
                anonLatch.countDown();
            }
        });
        assertThat(anonLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(seenAnon.get()).isNull();
    }

    @Test
    @DisplayName("JwtAuthenticationFilter: Accepts injected ObjectMapper bean and rejects malformed Bearer headers")
    void jwtFilter_usesInjectedObjectMapperAndRejectsMalformedBearerTokens() throws Exception {
        ObjectMapper injectedMapper = spy(new ObjectMapper());
        JwtAuthenticationFilter customFilter = new JwtAuthenticationFilter(jwtService, userDetailsService, injectedMapper);

        for (String header : List.of("Bearer ", "Bearer   ", "Bearer not.a.jwt", "Bearer a.b", "Bearer a.b.c.d", "Bearer a.b.c.d.e")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/users/me");
            req.addHeader("Authorization", header);
            MockHttpServletResponse res = new MockHttpServletResponse();
            customFilter.doFilter(req, res, filterChain);
            assertThat(res.getStatus()).isEqualTo(401);
            assertThat(res.getContentType()).isEqualTo("application/json;charset=UTF-8");
            assertThat(res.getCharacterEncoding()).isEqualTo("UTF-8");
        }

        verify(injectedMapper, org.mockito.Mockito.times(6)).writeValue(any(java.io.Writer.class), any());
        verifyNoInteractions(userDetailsService, filterChain);
    }

    private void seedStaleContexts() {
        TenantContext.setSocietyId("stale-society");
        SecurityContext stale = SecurityContextHolder.createEmptyContext();
        stale.setAuthentication(new UsernamePasswordAuthenticationToken("stale@user.in", null, List.of()));
        SecurityContextHolder.setContext(stale);
    }

    private MockHttpServletResponse invokeFilter(String authHeader) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/me");
        request.addHeader("Authorization", authHeader);
        MockHttpServletResponse response = new MockHttpServletResponse();
        jwtAuthenticationFilter.doFilter(request, response, filterChain);
        return response;
    }

    private void assertUnauthorizedUtf8AndClean(MockHttpServletResponse response, String token) throws Exception {
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
        assertThat(response.getCharacterEncoding()).isEqualTo("UTF-8");
        String bodyStr = response.getContentAsString();
        assertThat(bodyStr).doesNotContain(token).doesNotContain(STRONG_SECRET).doesNotContain("Exception");
        Map<String, Object> body = OBJECT_MAPPER.readValue(bodyStr, new TypeReference<>() {});
        assertThat(body).containsOnlyKeys("status", "error", "message", "path");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(TenantContext.getSocietyId()).isNull();
    }

    private String captureTenantForToken(String token) throws Exception {
        AtomicReference<String> seen = new AtomicReference<>("unset");
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/users/me");
        req.addHeader("Authorization", "Bearer " + token);
        jwtAuthenticationFilter.doFilter(req, new MockHttpServletResponse(), (r, s) -> seen.set(TenantContext.getSocietyId()));
        return seen.get();
    }
}

