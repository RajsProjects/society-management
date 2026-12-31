package com.Application.SocietyManagement.subscription.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("HttpRazorpayPaymentFetcher (Unit)")
class HttpRazorpayPaymentFetcherTest {

    private static final String KEY_ID = "rzp_test_secret_id_999";
    private static final String KEY_SECRET = "super_secret_rzp_key_888";
    private static final String EXPECTED_AUTH = "Basic "
            + Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET).getBytes(StandardCharsets.UTF_8));

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResponse(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        return response;
    }

    @Test
    @DisplayName("200 OK parses JSON and sends HTTPS GET with Basic auth and Accept headers")
    void success_parsesJsonAndSetsHeaders() {
        HttpClient client = mock(HttpClient.class);
        HttpResponse<String> resp = mockResponse(200,
                "{\"id\":\"pay_1\",\"order_id\":\"order_1\",\"amount\":499900,\"currency\":\"INR\",\"status\":\"captured\"}");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(resp));

        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1/", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024 * 1024);

        RazorpayPaymentFetchResult result = fetcher.fetchPayment("pay_1");
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.paymentJson().optString("id")).isEqualTo("pay_1");
        assertThat(result.paymentJson().optLong("amount")).isEqualTo(499900L);

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        org.mockito.Mockito.verify(client).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        HttpRequest sent = captor.getValue();
        assertThat(sent.uri().toString()).isEqualTo("https://api.razorpay.com/v1/payments/pay_1");
        assertThat(sent.headers().firstValue("Authorization")).contains(EXPECTED_AUTH);
        assertThat(sent.headers().firstValue("Accept")).contains("application/json");
    }

    @Test
    @DisplayName("401/403 classify as transient RAZORPAY_AUTH_FAILURE without logging credentials")
    void authFailures_transientAndNeverLogCredentials(CapturedOutput output) {
        HttpClient client = mock(HttpClient.class);
        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024);

        for (int status : List.of(401, 403)) {
            HttpResponse<String> resp = mockResponse(status, "{\"error\":\"bad creds\"}");
            when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(resp));
            RazorpayPaymentFetchResult res = fetcher.fetchPayment("pay_auth");
            assertThat(res.kind()).isEqualTo(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE);
            assertThat(res.reason()).isEqualTo("RAZORPAY_AUTH_FAILURE");
        }
        assertThat(output.getOut())
                .doesNotContain(KEY_ID)
                .doesNotContain(KEY_SECRET)
                .doesNotContain(EXPECTED_AUTH);
    }

    @Test
    @DisplayName("404 is permanent; 408, 429, 500, 502, 503 are transient; 302 redirect is permanent")
    void statusCodeClassifications() {
        HttpClient client = mock(HttpClient.class);
        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024);

        HttpResponse<String> resp404 = mockResponse(404, "{}");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(resp404));
        assertThat(fetcher.fetchPayment("pay_404"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_PAYMENT_NOT_FOUND");

        HttpResponse<String> resp408 = mockResponse(408, "{}");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(resp408));
        RazorpayPaymentFetchResult res408 = fetcher.fetchPayment("pay_408");
        assertThat(res408.kind()).isEqualTo(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE);
        assertThat(res408.kind()).isNotEqualTo(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE);
        assertThat(res408.reason()).isEqualTo("RAZORPAY_TIMEOUT");

        HttpResponse<String> resp429 = mockResponse(429, "{}");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(resp429));
        assertThat(fetcher.fetchPayment("pay_429"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_RATE_LIMITED");

        for (int status : List.of(500, 502, 503)) {
            HttpResponse<String> resp5xx = mockResponse(status, "{}");
            when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(resp5xx));
            assertThat(fetcher.fetchPayment("pay_5xx"))
                    .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                    .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_SERVER_ERROR");
        }

        HttpResponse<String> resp302 = mockResponse(302, "");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(resp302));
        assertThat(fetcher.fetchPayment("pay_302"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_RESPONSE_INVALID");
    }

    @Test
    @DisplayName("Connect timeout, HTTP timeout, hard wall-clock future timeout, and IOException classify as transient")
    void timeoutsAndIoErrors_transientAndCancelHungFuture() {
        HttpClient client = mock(HttpClient.class);
        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofMillis(100), 1024);

        CompletableFuture<HttpResponse<String>> connectFailed = new CompletableFuture<>();
        connectFailed.completeExceptionally(new HttpConnectTimeoutException("connect timed out"));
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(connectFailed);
        assertThat(fetcher.fetchPayment("pay_ct"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_TIMEOUT");

        CompletableFuture<HttpResponse<String>> httpTimeout = new CompletableFuture<>();
        httpTimeout.completeExceptionally(new HttpTimeoutException("read timed out"));
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(httpTimeout);
        assertThat(fetcher.fetchPayment("pay_ht"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_TIMEOUT");

        CompletableFuture<HttpResponse<String>> hung = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(hung);
        long startNanos = System.nanoTime();
        RazorpayPaymentFetchResult timedOut = fetcher.fetchPayment("pay_hung");
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertThat(timedOut.kind()).isEqualTo(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE);
        assertThat(timedOut.reason()).isEqualTo("RAZORPAY_TIMEOUT");
        assertThat(hung.isCancelled()).isTrue();
        assertThat(elapsedMs).isLessThan(2000L);

        CompletableFuture<HttpResponse<String>> ioFailed = new CompletableFuture<>();
        ioFailed.completeExceptionally(new IOException("connection reset"));
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ioFailed);
        assertThat(fetcher.fetchPayment("pay_io"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_CONNECTION_ERROR");
    }

    @Test
    @DisplayName("Malformed JSON and empty 200 body classify as permanent RAZORPAY_RESPONSE_INVALID")
    void malformedJsonAndEmptyBody_permanentFailure() {
        HttpClient client = mock(HttpClient.class);
        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024);

        HttpResponse<String> badJsonResp = mockResponse(200, "{not-json");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(badJsonResp));
        assertThat(fetcher.fetchPayment("pay_bad"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_RESPONSE_INVALID");

        HttpResponse<String> emptyResp = mockResponse(200, "   ");
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(emptyResp));
        assertThat(fetcher.fetchPayment("pay_empty"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_RESPONSE_INVALID");
    }

    @Test
    @DisplayName("Bounded BodySubscriber cancels upstream subscription on overflow and maps to RAZORPAY_RESPONSE_TOO_LARGE")
    void oversizedBody_cancelsSubscriptionAndReturnsPermanentFailure() {
        HttpResponse.BodySubscriber<String> subscriber =
                HttpRazorpayPaymentFetcher.boundedUtf8BodyHandler(16).apply(null);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        subscriber.onSubscribe(new Flow.Subscription() {
            @Override public void request(long n) { }
            @Override public void cancel() { cancelled.set(true); }
        });
        subscriber.onNext(List.of(ByteBuffer.wrap("0123456789abcdefX".getBytes(StandardCharsets.UTF_8))));

        assertThat(cancelled.get()).isTrue();
        assertThatThrownBy(() -> subscriber.getBody().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(HttpRazorpayPaymentFetcher.ResponseTooLargeException.class);

        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<String>> tooLarge = new CompletableFuture<>();
        tooLarge.completeExceptionally(new HttpRazorpayPaymentFetcher.ResponseTooLargeException("exceeded"));
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(tooLarge);

        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 16);
        assertThat(fetcher.fetchPayment("pay_big"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_RESPONSE_TOO_LARGE");
    }

    @Test
    @DisplayName("Invalid paymentId, blank credentials, non-HTTPS baseUrl, and URL userinfo are rejected safely")
    void invalidInputsAndUrls_rejected() {
        HttpClient client = mock(HttpClient.class);
        HttpRazorpayPaymentFetcher fetcher = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024);

        for (String badId : List.of("", " ", "../admin", "pay_1?x=1", "pay 1", "a".repeat(129))) {
            assertThat(fetcher.fetchPayment(badId))
                    .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                    .containsExactly(RazorpayPaymentFetchResult.Kind.PERMANENT_FAILURE, "RAZORPAY_PAYMENT_ID_INVALID");
        }
        verifyNoInteractions(client);

        HttpRazorpayPaymentFetcher blankCreds = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1", "", " ", Duration.ofSeconds(5), 1024);
        assertThat(blankCreds.fetchPayment("pay_ok"))
                .extracting(RazorpayPaymentFetchResult::kind, RazorpayPaymentFetchResult::reason)
                .containsExactly(RazorpayPaymentFetchResult.Kind.TRANSIENT_FAILURE, "RAZORPAY_AUTH_FAILURE");
        verifyNoInteractions(client);

        assertThatThrownBy(() -> new HttpRazorpayPaymentFetcher(
                client, "http://api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HttpRazorpayPaymentFetcher(
                client, "https://user:pass@api.razorpay.com/v1", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("API base URL rejects non-HTTPS, userinfo, query params, fragments, and invalid hosts/ports")
    void baseUrlValidation_rejectsUnsafeAndMalformedUrls() {
        HttpClient client = mock(HttpClient.class);
        List<String> invalidUrls = List.of(
                "http://api.razorpay.com/v1",
                "ftp://api.razorpay.com/v1",
                "https://user:pass@api.razorpay.com/v1",
                "https://@api.razorpay.com/v1",
                "https://api.razorpay.com/v1?foo=bar",
                "https://api.razorpay.com/v1?",
                "https://api.razorpay.com/v1#section",
                "https://api.razorpay.com/v1#",
                "https:///v1",
                "https://bad_host.example/v1",
                "https://:8443/v1",
                "https://api.razorpay.com:99999/v1",
                "https:///"
        );
        for (String invalid : invalidUrls) {
            assertThatThrownBy(() -> new HttpRazorpayPaymentFetcher(
                    client, invalid, KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024))
                    .as("Expected rejection for base URL: %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Valid trailing slashes are normalized cleanly
        HttpRazorpayPaymentFetcher valid = new HttpRazorpayPaymentFetcher(
                client, "https://api.razorpay.com/v1///", KEY_ID, KEY_SECRET, Duration.ofSeconds(5), 1024);
        assertThat(valid).isNotNull();
    }

    @Test
    @DisplayName("Timeout vs lease validation fails startup when request-timeout-ms >= lease-seconds * 1000 or non-positive")
    void timeoutAndLeaseValidation_failsFastOnInvalidStartupConfig() {
        assertThat(HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(30_000L, 180L)).isEqualTo(30_000L);
        assertThat(HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(179_999L, 180L)).isEqualTo(179_999L);
        assertThat(HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(30_000L, Long.MAX_VALUE)).isEqualTo(30_000L);

        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(180_000L, 180L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("razorpay.fetch.request-timeout-ms")
                .hasMessageContaining("subscription.reconciliation.lease-seconds");
        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(180_001L, 180L))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(0L, 180L))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(-1L, 180L))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(30_000L, 0L))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> HttpRazorpayPaymentFetcher.validateTimeoutAgainstLease(30_000L, -5L))
                .isInstanceOf(IllegalStateException.class);

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(HttpRazorpayPaymentFetcher.class)
                .withPropertyValues(
                        "razorpay.api-base-url=https://api.razorpay.com/v1",
                        "razorpay.key-id=rzp_test_ctx",
                        "razorpay.key-secret=secret",
                        "razorpay.fetch.connect-timeout-ms=5000",
                        "razorpay.fetch.max-response-bytes=1048576"
                );

        runner.withPropertyValues(
                "razorpay.fetch.request-timeout-ms=180000",
                "subscription.reconciliation.lease-seconds=180"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure())
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("strictly less than subscription.reconciliation.lease-seconds * 1000");
        });

        runner.withPropertyValues(
                "razorpay.fetch.request-timeout-ms=30000",
                "subscription.reconciliation.lease-seconds=180"
        ).run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(HttpRazorpayPaymentFetcher.class));
    }
}
