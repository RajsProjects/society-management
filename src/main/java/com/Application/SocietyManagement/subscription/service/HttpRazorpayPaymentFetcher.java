package com.Application.SocietyManagement.subscription.service;

import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Dedicated HTTPS-only Razorpay payment fetcher using Java 21 HttpClient.
 *
 * Does NOT use or mutate razorpay-java's shared static ApiUtils.client singleton.
 * Enforces:
 * - Strict HTTPS scheme (Redirect.NEVER so credentials never follow redirects).
 * - Explicit connectTimeout (default 5s).
 * - Hard wall-clock total request+body timeout (default 30s, well below 180s lease)
 *   enforced via sendAsync() + CompletableFuture.get(timeout) + cancel(true).
 * - Bounded response body size (default 1 MiB) via a custom BodySubscriber that
 *   cancels the upstream subscription immediately on overflow.
 * - Zero logging of keyId, keySecret, or Authorization header values.
 */
@Component
@Lazy(false)
@Slf4j
public class HttpRazorpayPaymentFetcher implements RazorpayPaymentFetcher {

    private static final Pattern SAFE_PAYMENT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String basicAuthHeader;
    private final Duration requestTimeout;
    private final int maxResponseBytes;

    @Autowired
    public HttpRazorpayPaymentFetcher(
            @Value("${razorpay.api-base-url:https://api.razorpay.com/v1}") String baseUrl,
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret,
            @Value("${razorpay.fetch.connect-timeout-ms:5000}") long connectTimeoutMs,
            @Value("${razorpay.fetch.request-timeout-ms:30000}") long requestTimeoutMs,
            @Value("${razorpay.fetch.max-response-bytes:1048576}") int maxResponseBytes,
            @Value("${subscription.reconciliation.lease-seconds:180}") long leaseSeconds) {
        this(
                createClient(validatePositive(connectTimeoutMs, 5000L)),
                baseUrl,
                keyId,
                keySecret,
                Duration.ofMillis(validateTimeoutAgainstLease(requestTimeoutMs, leaseSeconds)),
                (int) Math.min(Integer.MAX_VALUE, validatePositive(maxResponseBytes, 1_048_576L))
        );
    }

    HttpRazorpayPaymentFetcher(
            HttpClient httpClient,
            String baseUrl,
            String keyId,
            String keySecret,
            Duration requestTimeout,
            int maxResponseBytes) {
        if (httpClient == null) {
            throw new IllegalArgumentException("httpClient must not be null");
        }
        String normalizedBase = normalizeAndValidateHttpsBaseUrl(baseUrl);
        this.httpClient = httpClient;
        this.baseUrl = normalizedBase;
        this.basicAuthHeader = buildBasicAuthHeader(keyId, keySecret);
        this.requestTimeout = (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative())
                ? Duration.ofSeconds(30)
                : requestTimeout;
        this.maxResponseBytes = maxResponseBytes > 0 ? maxResponseBytes : 1_048_576;
    }

    private static HttpClient createClient(long connectTimeoutMs) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static long validatePositive(long value, long fallback) {
        return value > 0 ? value : fallback;
    }

    static long validateTimeoutAgainstLease(long requestTimeoutMs, long leaseSeconds) {
        if (requestTimeoutMs <= 0) {
            throw new IllegalStateException(
                    "razorpay.fetch.request-timeout-ms must be greater than 0 (got " + requestTimeoutMs + ").");
        }
        if (leaseSeconds <= 0) {
            throw new IllegalStateException(
                    "subscription.reconciliation.lease-seconds must be greater than 0 (got " + leaseSeconds + ").");
        }
        long leaseMs;
        try {
            leaseMs = Math.multiplyExact(leaseSeconds, 1000L);
        } catch (ArithmeticException overflow) {
            // Positive leaseSeconds * 1000 exceeds Long.MAX_VALUE, so any positive long requestTimeoutMs is strictly smaller.
            return requestTimeoutMs;
        }
        if (requestTimeoutMs >= leaseMs) {
            throw new IllegalStateException(
                    "razorpay.fetch.request-timeout-ms (" + requestTimeoutMs
                            + "ms) must be strictly less than subscription.reconciliation.lease-seconds * 1000 ("
                            + leaseMs + "ms).");
        }
        return requestTimeoutMs;
    }

    private static String normalizeAndValidateHttpsBaseUrl(String raw) {
        String candidate = (raw == null || raw.isBlank()) ? "https://api.razorpay.com/v1" : raw.trim();
        while (candidate.endsWith("/")) {
            candidate = candidate.substring(0, candidate.length() - 1);
        }
        URI uri = URI.create(candidate);
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("razorpay.api-base-url must use the https:// scheme");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("razorpay.api-base-url must specify a valid host");
        }
        if (uri.getPort() != -1 && (uri.getPort() <= 0 || uri.getPort() > 65535)) {
            throw new IllegalArgumentException("razorpay.api-base-url port must be between 1 and 65535");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("razorpay.api-base-url must not contain userinfo");
        }
        if (uri.getRawQuery() != null) {
            throw new IllegalArgumentException("razorpay.api-base-url must not contain query parameters");
        }
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException("razorpay.api-base-url must not contain a fragment");
        }
        return candidate;
    }

    private static String buildBasicAuthHeader(String keyId, String keySecret) {
        if (keyId == null || keyId.isBlank() || keySecret == null || keySecret.isBlank()) {
            return null;
        }
        String raw = keyId + ":" + keySecret;
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public RazorpayPaymentFetchResult fetchPayment(String paymentId) {
        if (paymentId == null || !SAFE_PAYMENT_ID.matcher(paymentId).matches()) {
            return RazorpayPaymentFetchResult.permanentFailure(
                    "RAZORPAY_PAYMENT_ID_INVALID", "Invalid Razorpay payment identifier format");
        }
        if (basicAuthHeader == null || basicAuthHeader.isBlank()) {
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_AUTH_FAILURE", "Razorpay API credentials are not configured");
        }

        URI target = URI.create(baseUrl + "/payments/" + paymentId);
        if (!"https".equalsIgnoreCase(target.getScheme())) {
            return RazorpayPaymentFetchResult.permanentFailure(
                    "RAZORPAY_INSECURE_SCHEME", "Refusing non-HTTPS Razorpay payment fetch");
        }

        HttpRequest request = HttpRequest.newBuilder(target)
                .GET()
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("Authorization", basicAuthHeader)
                .build();

        CompletableFuture<HttpResponse<String>> future = null;
        try {
            future = httpClient.sendAsync(request, boundedUtf8BodyHandler(maxResponseBytes));
            HttpResponse<String> response = future.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return interpretResponse(paymentId, response.statusCode(), response.body());
        } catch (TimeoutException te) {
            if (future != null) {
                future.cancel(true);
            }
            log.warn("Razorpay payment fetch hit total timeout ({}ms) for payment_id={}",
                    requestTimeout.toMillis(), paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_TIMEOUT", "Total request timeout exceeded");
        } catch (InterruptedException ie) {
            if (future != null) {
                future.cancel(true);
            }
            Thread.currentThread().interrupt();
            log.warn("Razorpay payment fetch interrupted for payment_id={}", paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_FETCH_FAILED", "Interrupted during fetch");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            if (cause instanceof ResponseTooLargeException) {
                log.warn("Razorpay payment fetch exceeded max response size ({} bytes) for payment_id={}",
                        maxResponseBytes, paymentId);
                return RazorpayPaymentFetchResult.permanentFailure(
                        "RAZORPAY_RESPONSE_TOO_LARGE", "Response exceeded maximum allowed size");
            }
            if (cause instanceof HttpConnectTimeoutException) {
                log.warn("Razorpay payment fetch connect timeout for payment_id={}", paymentId);
                return RazorpayPaymentFetchResult.transientFailure(
                        "RAZORPAY_TIMEOUT", "Connection timeout");
            }
            if (cause instanceof HttpTimeoutException) {
                log.warn("Razorpay payment fetch HTTP timeout for payment_id={}", paymentId);
                return RazorpayPaymentFetchResult.transientFailure(
                        "RAZORPAY_TIMEOUT", "Request timeout");
            }
            if (cause instanceof IOException) {
                log.warn("Razorpay payment fetch I/O failure for payment_id={}: {}",
                        paymentId, cause.getClass().getSimpleName());
                return RazorpayPaymentFetchResult.transientFailure(
                        "RAZORPAY_CONNECTION_ERROR", cause.getClass().getSimpleName());
            }
            log.warn("Razorpay payment fetch failed for payment_id={}: {}",
                    paymentId, cause.getClass().getSimpleName());
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_FETCH_FAILED", cause.getClass().getSimpleName());
        }
    }

    private RazorpayPaymentFetchResult interpretResponse(String paymentId, int statusCode, String body) {
        if (statusCode == 200) {
            if (body == null || body.isBlank()) {
                return RazorpayPaymentFetchResult.permanentFailure(
                        "RAZORPAY_RESPONSE_INVALID", "Empty HTTP 200 body");
            }
            try {
                return RazorpayPaymentFetchResult.success(new JSONObject(body));
            } catch (JSONException ex) {
                log.warn("Razorpay payment fetch returned malformed JSON for payment_id={}", paymentId);
                return RazorpayPaymentFetchResult.permanentFailure(
                        "RAZORPAY_RESPONSE_INVALID", "Malformed JSON response");
            }
        }
        if (statusCode == 401 || statusCode == 403) {
            log.error("Razorpay payment fetch authentication/authorization failed (status={}) for payment_id={}",
                    statusCode, paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_AUTH_FAILURE", "HTTP " + statusCode);
        }
        if (statusCode == 404) {
            log.warn("Razorpay payment not found (HTTP 404) for payment_id={}", paymentId);
            return RazorpayPaymentFetchResult.permanentFailure(
                    "RAZORPAY_PAYMENT_NOT_FOUND", "HTTP 404");
        }
        if (statusCode == 408) {
            log.warn("Razorpay payment fetch timed out upstream (HTTP 408) for payment_id={}", paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_TIMEOUT", "HTTP 408");
        }
        if (statusCode == 429) {
            log.warn("Razorpay payment fetch rate-limited (HTTP 429) for payment_id={}", paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_RATE_LIMITED", "HTTP 429");
        }
        if (statusCode >= 500) {
            log.warn("Razorpay payment fetch server error (HTTP {}) for payment_id={}", statusCode, paymentId);
            return RazorpayPaymentFetchResult.transientFailure(
                    "RAZORPAY_SERVER_ERROR", "HTTP " + statusCode);
        }
        if (statusCode >= 300 && statusCode < 400) {
            log.warn("Razorpay payment fetch unexpected redirect (HTTP {}) for payment_id={}", statusCode, paymentId);
            return RazorpayPaymentFetchResult.permanentFailure(
                    "RAZORPAY_RESPONSE_INVALID", "Unexpected redirect HTTP " + statusCode);
        }
        log.warn("Razorpay payment fetch rejected with HTTP {} for payment_id={}", statusCode, paymentId);
        return RazorpayPaymentFetchResult.permanentFailure(
                "RAZORPAY_RESPONSE_INVALID", "HTTP " + statusCode);
    }

    static HttpResponse.BodyHandler<String> boundedUtf8BodyHandler(int maxBytes) {
        return responseInfo -> new BoundedStringSubscriber(maxBytes);
    }

    static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException(String message) {
            super(message);
        }
    }

    private static final class BoundedStringSubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private long totalBytes = 0L;
        private boolean failed = false;

        BoundedStringSubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (failed) {
                return;
            }
            for (ByteBuffer item : items) {
                int remaining = item.remaining();
                if (totalBytes + remaining > maxBytes) {
                    failed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    result.completeExceptionally(
                            new ResponseTooLargeException("Response exceeds " + maxBytes + " bytes"));
                    return;
                }
                byte[] chunk = new byte[remaining];
                item.get(chunk);
                buffer.write(chunk, 0, chunk.length);
                totalBytes += remaining;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!failed) {
                failed = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!failed) {
                result.complete(buffer.toString(StandardCharsets.UTF_8));
            }
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }
    }
}
