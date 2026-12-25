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
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwe;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.CompressionAlgorithm;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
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
}

