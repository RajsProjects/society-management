package com.Application.SocietyManagement.subscription.controller;

import com.Application.SocietyManagement.subscription.dto.RequeueUnresolvedPaymentRequest;
import com.Application.SocietyManagement.subscription.dto.UnresolvedPaymentResponse;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import com.Application.SocietyManagement.subscription.service.UnresolvedPaymentReconciliationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/platform/unresolved-payments")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
@RequiredArgsConstructor
public class UnresolvedPaymentAdminController {

    private final UnresolvedPaymentReconciliationService reconciliationService;

    @GetMapping
    public ResponseEntity<List<UnresolvedPaymentResponse>> listUnresolvedPayments(
            @RequestParam(required = false) UnresolvedPaymentStatus status,
            @RequestParam(defaultValue = "50") int limit) {
        List<UnresolvedPaymentResponse> results = reconciliationService.listForAdmin(status, limit).stream()
                .map(UnresolvedPaymentResponse::from)
                .toList();
        return ResponseEntity.ok(results);
    }

    @PostMapping("/{id}/requeue")
    public ResponseEntity<UnresolvedPaymentResponse> requeueRetryExhausted(
            @PathVariable String id,
            @Valid @RequestBody(required = false) RequeueUnresolvedPaymentRequest request,
            Authentication authentication) {
        String operator = authentication != null ? authentication.getName() : "platform-admin";
        String reason = request != null ? request.getReason() : null;
        return ResponseEntity.ok(UnresolvedPaymentResponse.from(
                reconciliationService.requeueRetryExhausted(id, operator, reason)));
    }
}
