package com.Application.SocietyManagement.users.service;

import com.Application.SocietyManagement.users.entity.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.io.CompressionAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import javax.crypto.SecretKey;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Service
public class JwtService {

    public static final int MAX_TOKEN_LENGTH = 4096;

    // JJWT 0.12.6 IdLocator requires a non-empty zip registry; this sentinel
    // disables DEF/GZIP
    // and any other zip header even on validly signed JWS tokens without custom
    // parsing code.
    private static final CompressionAlgorithm COMPRESSION_DISABLED_SENTINEL = new CompressionAlgorithm() {
        @Override
        public String getId() {
            return "__compression_disabled__";
        }

        @Override
        public OutputStream compress(OutputStream out) {
            throw new UnsupportedJwtException("JWT compression is disabled");
        }

        @Override
        public InputStream decompress(InputStream in) {
            throw new UnsupportedJwtException("JWT compression is disabled");
        }
    };

    @Value("${jwt.secret}")
    private String SECRET;

    @Value("${jwt.expiration}")
    private long EXPIRATION;

    private SecretKey signingKey;
    private JwtParser jwtParser;

    @PostConstruct
    public void validateConfiguration() {
        if (SECRET == null || SECRET.isBlank() || SECRET.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "JWT secret must be at least 32 bytes (256 bits) long for HMAC-SHA algorithms.");
        }
        this.signingKey = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        this.jwtParser = buildParser(this.signingKey);
    }

    private SecretKey getSigningKey() {
        return this.signingKey != null ? this.signingKey : Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private JwtParser getParser() {
        return this.jwtParser != null ? this.jwtParser : buildParser(getSigningKey());
    }

    private JwtParser buildParser(SecretKey key) {
        return Jwts.parser()
                .verifyWith(key)
                .zip()
                .add(COMPRESSION_DISABLED_SENTINEL)
                .remove(Jwts.ZIP.DEF)
                .remove(Jwts.ZIP.GZIP)
                .and()
                .build();
    }

    public String generateToken(User user) {
        return Jwts.builder()
                .subject(user.getEmail())
                .claim("userId", user.getId())
                .claim("role", user.getRole() != null ? user.getRole().name() : null)
                .claim("platformRole", user.getPlatformRole() != null ? user.getPlatformRole().name() : null)
                .claim("status", user.getStatus() != null ? user.getStatus().name() : null)
                .claim("societyId", user.getSocietyId())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + EXPIRATION))
                .signWith(getSigningKey())
                .compact();
    }

    public String extractSocietyId(String token) {
        return getClaims(token).get("societyId", String.class);
    }

    public String extractEmail(String token) {
        return getClaims(token).getSubject();
    }

    public String extractRole(String token) {
        return getClaims(token).get("role", String.class);
    }

    public String extractPlatformRole(String token) {
        return getClaims(token).get("platformRole", String.class);
    }

    public boolean isTokenExpired(String token) {
        try {
            return getClaims(token).getExpiration().before(new Date());
        } catch (Exception e) {
            return true; // expired or invalid token
        }
    }

    public Claims parseAndValidateClaims(String token) {
        if (!hasValidCompactJwsShape(token)) {
            return null;
        }
        try {
            Claims claims = getParser().parseSignedClaims(token).getPayload();
            if (claims.getExpiration() == null) {
                return null;
            }
            return claims;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isValid(String token) {
        return parseAndValidateClaims(token) != null;
    }

    private Claims getClaims(String token) {
        if (!hasValidCompactJwsShape(token)) {
            throw new IllegalArgumentException("Invalid or oversized JWT token");
        }
        return getParser().parseSignedClaims(token).getPayload();
    }

    private boolean hasValidCompactJwsShape(String token) {
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            return false;
        }
        int dots = 0;
        int segmentStart = 0;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isWhitespace(c)) {
                return false;
            }
            if (c == '.') {
                if (i == segmentStart) {
                    return false;
                }
                dots++;
                if (dots > 2) {
                    return false;
                }
                segmentStart = i + 1;
            }
        }
        return dots == 2 && segmentStart < token.length();
    }
}