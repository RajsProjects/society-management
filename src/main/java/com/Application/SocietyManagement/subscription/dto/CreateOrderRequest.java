package com.Application.SocietyManagement.subscription.dto;

import com.Application.SocietyManagement.society.enums.SubscriptionPlan;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateOrderRequest {
    /** Optional; defaults to the single STANDARD plan. Legacy/non-STANDARD values are rejected. */
    private SubscriptionPlan plan;
}