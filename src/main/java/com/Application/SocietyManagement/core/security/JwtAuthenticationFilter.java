package com.Application.SocietyManagement.core.security;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.enums.PlatformRole;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;


public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtService jwtService, CustomUserDetailsService userDetailsService) {
        this(jwtService, userDetailsService, new ObjectMapper());
    }

    public JwtAuthenticationFilter(JwtService jwtService,
                                   CustomUserDetailsService userDetailsService,
                                   ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        TenantContext.clear();
        try {
            String header = request.getHeader("Authorization");

            if (header == null || !header.startsWith("Bearer ")) {
                filterChain.doFilter(request, response);
                return;
            }

            String token = header.substring(7);
            if (token.length() > JwtService.MAX_TOKEN_LENGTH) {
                rejectRequest(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            Claims claims = jwtService.parseAndValidateClaims(token);
            if (claims == null) {
                rejectRequest(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            String email = claims.getSubject();
            if (email == null || email.isBlank()) {
                rejectRequest(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            UserDetails userDetails;
            try {
                userDetails = userDetailsService.loadUserByUsername(email);
            } catch (UsernameNotFoundException e) {
                rejectRequest(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            if (userDetails == null) {
                rejectRequest(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            if (!userDetails.isEnabled() || !userDetails.isAccountNonLocked()) {
                rejectRequest(response, HttpServletResponse.SC_FORBIDDEN,
                        "Forbidden", "Account is inactive, pending approval, or blocked", request.getRequestURI());
                return;
            }

            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(
                    userDetails, null, userDetails.getAuthorities()));
            SecurityContextHolder.setContext(context);

            String societyId;
            if (userDetails instanceof User user) {
                societyId = user.getPlatformRole() == PlatformRole.PLATFORM_ADMIN
                        ? null
                        : user.getSocietyId();
            } else {
                societyId = claims.get("societyId", String.class);
            }

            if (societyId != null && !societyId.isBlank()) {
                TenantContext.setSocietyId(societyId);
            } else {
                TenantContext.clear();
            }

            filterChain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    private void rejectRequest(HttpServletResponse response, int status, String error, String message, String path)
            throws IOException {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("error", error);
        body.put("message", message);
        body.put("path", path);
        objectMapper.writeValue(response.getWriter(), body);
    }
}
