package com.Application.SocietyManagement.subscription.service;

import org.json.JSONObject;

/**
 * Structured outcome of a server-side Razorpay payment fetch.
 * Separates transient operational/infrastructure errors (retryable -> RETRY_EXHAUSTED)
 * from permanent response/lookup failures (MANUAL_REVIEW).
 */
public record RazorpayPaymentFetchResult(
        Kind kind,
        JSONObject paymentJson,
        String reason,
        String detail
) {
    public enum Kind {
        SUCCESS,
        TRANSIENT_FAILURE,
        PERMANENT_FAILURE
    }

    public static RazorpayPaymentFetchResult success(JSONObject paymentJson) {
        return new RazorpayPaymentFetchResult(Kind.SUCCESS, paymentJson, null, null);
    }

    public static RazorpayPaymentFetchResult transientFailure(String reason, String detail) {
        return new RazorpayPaymentFetchResult(Kind.TRANSIENT_FAILURE, null, reason, detail);
    }

    public static RazorpayPaymentFetchResult permanentFailure(String reason, String detail) {
        return new RazorpayPaymentFetchResult(Kind.PERMANENT_FAILURE, null, reason, detail);
    }

    public boolean isSuccess() {
        return kind == Kind.SUCCESS && paymentJson != null;
    }
}
