package com.Application.SocietyManagement.subscription.dto;

import com.Application.SocietyManagement.subscription.entity.UnresolvedPayment;
import com.Application.SocietyManagement.subscription.enums.UnresolvedPaymentStatus;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;

@Getter
@Builder
public class UnresolvedPaymentResponse {
    private String id;
    private String razorpayOrderId;
    private String razorpayPaymentId;
    private String eventType;
    private long amountPaise;
    private String currency;
    private String paymentStatus;
    private UnresolvedPaymentStatus status;
    private int attemptCount;
    private Instant lastAttemptAt;
    private Instant nextAttemptAt;
    private String resolvedSubscriptionId;
    private String resolvedSocietyId;
    private Instant resolvedAt;
    private String resolutionNote;
    private boolean conflictDetected;
    private String conflictDetails;
    private String requeuedBy;
    private Instant requeuedAt;
    private String requeueReason;
    private Instant createdAt;
    private Instant updatedAt;

    public static UnresolvedPaymentResponse from(UnresolvedPayment entity) {
        return UnresolvedPaymentResponse.builder()
                .id(entity.getId())
                .razorpayOrderId(entity.getRazorpayOrderId())
                .razorpayPaymentId(entity.getRazorpayPaymentId())
                .eventType(entity.getEventType())
                .amountPaise(entity.getAmountPaise())
                .currency(entity.getCurrency())
                .paymentStatus(entity.getPaymentStatus())
                .status(entity.getStatus())
                .attemptCount(entity.getAttemptCount())
                .lastAttemptAt(entity.getLastAttemptAt())
                .nextAttemptAt(entity.getNextAttemptAt())
                .resolvedSubscriptionId(entity.getResolvedSubscriptionId())
                .resolvedSocietyId(entity.getResolvedSocietyId())
                .resolvedAt(entity.getResolvedAt())
                .resolutionNote(entity.getResolutionNote())
                .conflictDetected(entity.isConflictDetected())
                .conflictDetails(entity.getConflictDetails())
                .requeuedBy(entity.getRequeuedBy())
                .requeuedAt(entity.getRequeuedAt())
                .requeueReason(entity.getRequeueReason())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
