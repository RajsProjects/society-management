package com.Application.SocietyManagement.subscription.service;

/**
 * Small, testable abstraction for bounded server-side Razorpay payment fetches.
 * Implementations must enforce explicit connect and total request timeouts,
 * HTTPS-only transport, bounded response sizes, and must never log credentials.
 */
public interface RazorpayPaymentFetcher {
    RazorpayPaymentFetchResult fetchPayment(String paymentId);
}
