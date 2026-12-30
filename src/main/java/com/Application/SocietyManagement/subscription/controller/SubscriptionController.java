package com.Application.SocietyManagement.subscription.controller;

import com.Application.SocietyManagement.subscription.dto.CreateOrderRequest;
import com.Application.SocietyManagement.subscription.dto.OrderResponse;
import com.Application.SocietyManagement.subscription.dto.VerifyPaymentRequest;
import com.Application.SocietyManagement.core.idempotency.Idempotent;

import com.Application.SocietyManagement.subscription.service.SubscriptionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/subscriptions")
@RequiredArgsConstructor
public class SubscriptionController {

    private final SubscriptionService subscriptionService;

    @PostMapping("/create-order")

    @Idempotent
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody(required = false) CreateOrderRequest request) {
        return ResponseEntity.ok(subscriptionService.createOrder(request != null ? request.getPlan() : null));
    }

    @PostMapping("/verify-payment")

    @Idempotent
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Void> verifyPayment(@Valid @RequestBody VerifyPaymentRequest request) {
        subscriptionService.verifyPayment(request);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/change-plan")

    @Idempotent
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<OrderResponse> changePlan(@Valid @RequestBody(required = false) CreateOrderRequest request) {
        return ResponseEntity.ok(subscriptionService.changePlan(request != null ? request.getPlan() : null));
    }
}