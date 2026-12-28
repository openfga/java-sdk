package dev.openfga.sdk.api.client;

import static dev.openfga.sdk.util.StringUtil.isNullOrWhitespace;
import static dev.openfga.sdk.util.Validation.assertParamExists;

import dev.openfga.sdk.api.configuration.Configuration;
import dev.openfga.sdk.constants.FgaConstants;
import dev.openfga.sdk.errors.*;
import dev.openfga.sdk.telemetry.Attribute;
import dev.openfga.sdk.telemetry.Attributes;
import dev.openfga.sdk.telemetry.Telemetry;
import dev.openfga.sdk.util.RetryAfterHeaderParser;
import dev.openfga.sdk.util.RetryStrategy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

public class HttpRequestAttempt<T> {
    private final ApiClient apiClient;
    private final Configuration configuration;
    private final Class<T> clazz;
    private final String name;
    private final HttpRequest request;
    private final Telemetry telemetry;
    private Long requestStarted;
    private Map<Attribute, String> telemetryAttributes;

    // Intended for only testing the OpenFGA SDK itself.
    private final boolean enableDebugLogging = "enable".equals(System.getProperty("HttpRequestAttempt.debug-logging"));

    public HttpRequestAttempt(
            HttpRequest request, String name, Class<T> clazz, ApiClient apiClient, Configuration configuration)
            throws FgaInvalidParameterException {
        this(request, name, clazz, apiClient, configuration, new Telemetry(configuration));
    }

    public HttpRequestAttempt(
            HttpRequest request,
            String name,
            Class<T> clazz,
            ApiClient apiClient,
            Configuration configuration,
            Telemetry telemetry)
            throws FgaInvalidParameterException {
        assertParamExists(configuration.getMaxRetries(), "maxRetries", "Configuration");
        if (telemetry == null) {
            throw new IllegalArgumentException("Telemetry cannot be null");
        }
        this.apiClient = apiClient;
        this.configuration = configuration;
        this.name = name;
        this.request = request;
        this.clazz = clazz;
        this.telemetry = telemetry;
        this.telemetryAttributes = new HashMap<>();
    }

    public Map<Attribute, String> getTelemetryAttributes() {
        return telemetryAttributes;
    }

    public HttpRequestAttempt<T> setTelemetryAttributes(Map<Attribute, String> attributes) {
        this.telemetryAttributes = attributes;
        return this;
    }

    public HttpRequestAttempt<T> addTelemetryAttribute(Attribute attribute, String value) {
        this.telemetryAttributes.put(attribute, value);
        return this;
    }

    public HttpRequestAttempt<T> addTelemetryAttributes(Map<Attribute, String> attributes) {
        this.telemetryAttributes.putAll(attributes);
        return this;
    }

    public CompletableFuture<ApiResponse<T>> attemptHttpRequest() throws ApiException {
        this.requestStarted = System.currentTimeMillis();

        if (enableDebugLogging) {
            boolean formEncoded = request.headers()
                    .firstValue("content-type")
                    .map(contentType -> contentType.startsWith("application/x-www-form-urlencoded"))
                    .orElse(false);
            request.bodyPublisher()
                    .ifPresent(requestBodyPublisher ->
                            requestBodyPublisher.subscribe(new BodyLogger(System.err, "request", formEncoded)));
        }

        addTelemetryAttribute(Attributes.HTTP_HOST, request.uri().getHost());
        addTelemetryAttribute(Attributes.URL_SCHEME, request.uri().getScheme());
        addTelemetryAttribute(Attributes.URL_FULL, request.uri().toString());
        addTelemetryAttribute(Attributes.HTTP_REQUEST_METHOD, request.method());
        addTelemetryAttribute(Attributes.USER_AGENT, configuration.getUserAgent());

        return attemptHttpRequest(getHttpClient(), 0, null);
    }

    private HttpClient getHttpClient() {
        return apiClient.getHttpClient();
    }

    private CompletableFuture<ApiResponse<T>> attemptHttpRequest(
            HttpClient httpClient, int retryNumber, Throwable previousError) {
        return httpClient
                .sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .handle((response, throwable) -> {
                    if (throwable != null) {
                        // Handle network errors (no HTTP response received)
                        return handleNetworkError(throwable, retryNumber);
                    }

                    // Handle HTTP response (including error status codes)
                    return processHttpResponse(response, retryNumber, previousError);
                })
                .thenCompose(Function.identity());
    }

    private CompletableFuture<ApiResponse<T>> handleNetworkError(Throwable throwable, int retryNumber) {
        if (retryNumber < configuration.getMaxRetries()) {
            // Network errors should be retried with exponential backoff (no Retry-After header available)
            Duration retryDelay = RetryStrategy.calculateRetryDelay(
                    Optional.empty(), retryNumber, configuration.getMinimumRetryDelay());

            // Add telemetry for network error retry
            addTelemetryAttribute(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(retryNumber + 1));

            return delayedRetry(retryDelay, retryNumber + 1, throwable);
        } else {
            // Max retries exceeded, fail with the network error
            recordMetrics(null, retryNumber);
            return CompletableFuture.failedFuture(new ApiException(throwable));
        }
    }

    private CompletableFuture<ApiResponse<T>> handleHttpErrorRetry(
            Optional<Duration> retryAfterDelay, int retryNumber, FgaError error) {
        // Calculate appropriate delay
        Duration retryDelay =
                RetryStrategy.calculateRetryDelay(retryAfterDelay, retryNumber, configuration.getMinimumRetryDelay());

        // Add telemetry for HTTP error retry
        addTelemetryAttribute(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(retryNumber + 1));

        return delayedRetry(retryDelay, retryNumber + 1, error);
    }

    /**
     * Performs a delayed retry using CompletableFuture.delayedExecutor().
     * This method centralizes the common delay logic used by both network error and HTTP error retries.
     *
     * @param retryDelay The duration to wait before retrying
     * @param nextRetryNumber The next retry attempt number (1-based)
     * @param previousError The previous error that caused the retry
     * @return CompletableFuture that completes after the delay with the retry attempt
     */
    private CompletableFuture<ApiResponse<T>> delayedRetry(
            Duration retryDelay, int nextRetryNumber, Throwable previousError) {
        // Use CompletableFuture.delayedExecutor() to delay the retry attempt itself
        return CompletableFuture.runAsync(
                        () -> {
                            // No-op task, we only care about the delay timing
                        },
                        CompletableFuture.delayedExecutor(retryDelay.toNanos(), TimeUnit.NANOSECONDS))
                .thenCompose(ignored -> {
                    // Get HttpClient when needed (just returns cached instance)
                    return attemptHttpRequest(getHttpClient(), nextRetryNumber, previousError);
                });
    }

    private CompletableFuture<ApiResponse<T>> processHttpResponse(
            HttpResponse<String> response, int retryNumber, Throwable previousError) {
        Optional<FgaError> fgaError =
                FgaError.getError(name, request, configuration, response, previousError, apiClient.getJsonSerializer());

        if (fgaError.isPresent()) {
            FgaError error = fgaError.get();
            int statusCode = error.getStatusCode();

            if (retryNumber < configuration.getMaxRetries()) {
                // Parse Retry-After header if present
                Optional<Duration> retryAfterDelay = response.headers()
                        .firstValue(FgaConstants.RETRY_AFTER_HEADER_NAME)
                        .flatMap(RetryAfterHeaderParser::parseRetryAfter);

                // Check if we should retry based on the new strategy
                if (RetryStrategy.shouldRetry(statusCode)) {
                    return handleHttpErrorRetry(retryAfterDelay, retryNumber, error);
                }
            }

            recordMetrics(response, retryNumber);
            return CompletableFuture.failedFuture(error);
        }

        recordMetrics(response, retryNumber);

        return deserializeResponse(response)
                .thenApply(modeledResponse -> new ApiResponse<>(
                        response.statusCode(), response.headers().map(), response.body(), modeledResponse));
    }

    /**
     * Records the metrics of a request that will not be retried, whether it succeeded or failed.
     *
     * @param response The last HTTP response, or null if the last attempt failed without one
     * @param retryNumber The number of retries made
     */
    private void recordMetrics(HttpResponse<String> response, int retryNumber) {
        addTelemetryAttributes(Attributes.fromHttpResponse(response, this.configuration.getCredentials()));

        if (retryNumber > 0) {
            addTelemetryAttribute(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(retryNumber));
        }

        if (response != null
                && response.headers()
                        .firstValue(FgaConstants.QUERY_DURATION_HEADER_NAME)
                        .isPresent()) {
            String queryDuration = response.headers()
                    .firstValue(FgaConstants.QUERY_DURATION_HEADER_NAME)
                    .orElse(null);

            if (!isNullOrWhitespace(queryDuration)) {
                try {
                    double queryDurationDouble = Double.parseDouble(queryDuration);
                    telemetry.metrics().queryDuration(queryDurationDouble, this.getTelemetryAttributes());
                } catch (NumberFormatException e) {
                    // Ignore malformed fga-query-duration-ms header values to prevent exceptions
                    // on otherwise valid responses. The telemetry metric will simply not be recorded.
                }
            }
        }

        Double requestDuration = (double) (System.currentTimeMillis() - requestStarted);

        telemetry.metrics().requestDuration(requestDuration, this.getTelemetryAttributes());
        telemetry.metrics().requestCount(1L, this.getTelemetryAttributes());
    }

    private CompletableFuture<T> deserializeResponse(HttpResponse<String> response) {
        if (clazz == Void.class && isNullOrWhitespace(response.body())) {
            return CompletableFuture.completedFuture(null);
        }

        // Return raw response body as-is for String.class
        if (clazz == String.class) {
            @SuppressWarnings("unchecked")
            T raw = (T) response.body();
            return CompletableFuture.completedFuture(raw);
        }

        try {
            T deserialized = apiClient.getJsonSerializer().readValue(response.body(), clazz);
            return CompletableFuture.completedFuture(deserialized);
        } catch (IOException e) {
            // Malformed response.
            return CompletableFuture.failedFuture(new ApiException(e));
        }
    }

    static class BodyLogger implements Flow.Subscriber<ByteBuffer> {
        // Form fields that are logged as-is. All other form values, such as client_secret, are redacted.
        private static final Set<String> LOGGED_FORM_FIELDS = Set.of("grant_type", "client_id", "audience", "scope");

        private final PrintStream out;
        private final String target;
        private final boolean formEncoded;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        BodyLogger(PrintStream out, String target, boolean formEncoded) {
            this.out = out;
            this.target = target;
            this.formEncoded = formEncoded;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            out.printf("[%s] subscribed: %s\n", this.getClass().getName(), subscription);
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ByteBuffer item) {
            ByteBuffer copy = item.duplicate();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            body.write(bytes, 0, bytes.length);
        }

        @Override
        public void onError(Throwable throwable) {
            out.printf("[%s] error: %s\n", this.getClass().getName(), throwable);
        }

        @Override
        public void onComplete() {
            if (body.size() > 0) {
                String content = body.toString(StandardCharsets.UTF_8);
                String logged = formEncoded ? redactFormBody(content) : content;
                out.printf("[%s] %s: %s\n", this.getClass().getName(), target, logged);
            }
            out.flush();
        }

        static String redactFormBody(String formBody) {
            return Arrays.stream(formBody.split("&"))
                    .map(field -> {
                        int separator = field.indexOf('=');
                        String name = separator < 0 ? field : field.substring(0, separator);
                        return LOGGED_FORM_FIELDS.contains(name) ? field : name + "=[REDACTED]";
                    })
                    .collect(Collectors.joining("&"));
        }
    }
}
