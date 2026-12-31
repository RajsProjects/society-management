package com.Application.SocietyManagement.subscription.dto;

import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class RequeueUnresolvedPaymentRequest {
    @Size(max = 500, message = "Requeue reason must not exceed 500 characters")
    private String reason;
}
