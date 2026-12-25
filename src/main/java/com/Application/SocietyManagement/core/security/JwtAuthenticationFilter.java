package com.Application.SocietyManagement.core.security;

import com.Application.SocietyManagement.core.tenant.TenantContext;
import com.Application.SocietyManagement.users.entity.User;
import com.Application.SocietyManagement.users.service.CustomUserDetailsService;
import com.Application.SocietyManagement.users.service.JwtService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.lang.NonNull;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;


public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;

    public JwtAuthenticationFilter(JwtService jwtService, CustomUserDetailsService userDetailsService) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        try {
            String header = request.getHeader("Authorization");

            if (header == null || !header.startsWith("Bearer ")) {
                filterChain.doFilter(request, response);
                return;
            }

            String token = header.substring(7);

            if (token.isBlank() || token.length() > JwtService.MAX_TOKEN_LENGTH) {
                writeErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            Claims claims = jwtService.parseAndValidateClaims(token);
            if (claims == null) {
                writeErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED,
                        "Unauthorized", "Invalid or expired token", request.getRequestURI());
                return;
            }

            String email = claims.getSubject();
            UserDetails userDetails = userDetailsService.loadUserByUsername(email);

            if (userDetails != null) {
                if (!userDetails.isEnabled() || !userDetails.isAccountNonLocked()) {
                    writeErrorResponse(response, HttpServletResponse.SC_FORBIDDEN,
                            "Forbidden", "Account is inactive, pending approval, or blocked", request.getRequestURI());
                    return;
                }

                UsernamePasswordAuthenticationToken auth =
                        new UsernamePasswordAuthenticationToken(
                                userDetails, null, userDetails.getAuthorities());
                SecurityContextHolder.getContext().setAuthentication(auth);
            }

            String societyId = claims.get("societyId", String.class);
            if (societyId == null && userDetails instanceof User user) {
                societyId = user.getSocietyId();
            }
            TenantContext.setSocietyId(societyId);

            filterChain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    private void writeErrorResponse(HttpServletResponse response, int status, String error, String message, String path)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("error", error);
        body.put("message", message);
        body.put("path", path);
        OBJECT_MAPPER.writeValue(response.getWriter(), body);
    }
}
