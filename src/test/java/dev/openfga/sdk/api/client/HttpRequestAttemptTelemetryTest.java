package dev.openfga.sdk.api.client;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import dev.openfga.sdk.api.configuration.ClientConfiguration;
import dev.openfga.sdk.api.configuration.Configuration;
import dev.openfga.sdk.constants.FgaConstants;
import dev.openfga.sdk.errors.ApiException;
import dev.openfga.sdk.errors.FgaApiInternalError;
import dev.openfga.sdk.errors.FgaApiValidationError;
import dev.openfga.sdk.telemetry.Attribute;
import dev.openfga.sdk.telemetry.Attributes;
import dev.openfga.sdk.telemetry.Metrics;
import dev.openfga.sdk.telemetry.Telemetry;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpRequestAttemptTelemetryTest {

    private static final int MAX_RETRIES = 2;

    private WireMockServer wireMockServer;
    private ClientConfiguration configuration;
    private RecordingMetrics metrics;

    @BeforeEach
    void setUp() {
        wireMockServer =
                new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMockServer.start();

        configuration = new ClientConfiguration()
                .apiUrl("http://localhost:" + wireMockServer.port())
                .maxRetries(MAX_RETRIES)
                .minimumRetryDelay(Duration.ofMillis(10)); // Short delay for testing

        metrics = new RecordingMetrics(configuration);
    }

    @AfterEach
    void tearDown() {
        wireMockServer.stop();
    }

    @Test
    void shouldRecordMetricsForNonRetryableHttpError() {
        // Given
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader(FgaConstants.QUERY_DURATION_HEADER_NAME, "7")
                        .withBody("{\"code\":\"validation_error\",\"message\":\"bad request\"}")));

        // When
        ExecutionException exception = assertThrows(ExecutionException.class, this::sendRequest);

        // Then
        assertThat(exception.getCause()).isInstanceOf(FgaApiValidationError.class);
        wireMockServer.verify(1, getRequestedFor(urlEqualTo("/test")));

        assertThat(metrics.requestDurations).hasSize(1);
        assertThat(metrics.requestCounts).hasSize(1);
        assertThat(metrics.requestDurations.get(0).attributes)
                .containsEntry(Attributes.HTTP_RESPONSE_STATUS_CODE, "400")
                .doesNotContainKey(Attributes.HTTP_REQUEST_RESEND_COUNT);
        assertThat(metrics.queryDurations).hasSize(1);
        assertThat(metrics.queryDurations.get(0).value).isEqualTo(7.0);
    }

    @Test
    void shouldRecordMetricsOnceWhenHttpErrorRetriesAreExhausted() {
        // Given
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .willReturn(aResponse().withStatus(503).withBody("{\"message\":\"unavailable\"}")));

        // When
        ExecutionException exception = assertThrows(ExecutionException.class, this::sendRequest);

        // Then
        assertThat(exception.getCause()).isInstanceOf(FgaApiInternalError.class);
        wireMockServer.verify(1 + MAX_RETRIES, getRequestedFor(urlEqualTo("/test")));

        assertThat(metrics.requestDurations).hasSize(1);
        assertThat(metrics.requestCounts).hasSize(1);
        assertThat(metrics.requestDurations.get(0).attributes)
                .containsEntry(Attributes.HTTP_RESPONSE_STATUS_CODE, "503")
                .containsEntry(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(MAX_RETRIES));
        // Covers every attempt: the backoff alone is at least 10ms + 20ms, minus some clock tolerance
        assertThat(metrics.requestDurations.get(0).value).isGreaterThanOrEqualTo(20.0);
        assertThat(metrics.queryDurations).isEmpty();
    }

    @Test
    void shouldRecordMetricsOnceWithoutStatusCodeWhenNetworkErrorRetriesAreExhausted() {
        // Given
        wireMockServer.stop();

        // When
        ExecutionException exception = assertThrows(ExecutionException.class, this::sendRequest);

        // Then
        assertThat(exception.getCause()).isInstanceOf(ApiException.class);

        assertThat(metrics.requestDurations).hasSize(1);
        assertThat(metrics.requestCounts).hasSize(1);
        assertThat(metrics.requestDurations.get(0).attributes)
                .containsEntry(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(MAX_RETRIES))
                .doesNotContainKey(Attributes.HTTP_RESPONSE_STATUS_CODE);
        assertThat(metrics.queryDurations).isEmpty();
    }

    @Test
    void shouldNotReportStatusCodeOfEarlierAttemptWhenLastAttemptIsNetworkError() {
        // Given
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("error-then-reset")
                .whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503).withBody("{\"message\":\"unavailable\"}"))
                .willSetStateTo("Reset"));
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("error-then-reset")
                .whenScenarioStateIs("Reset")
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        // When
        assertThrows(ExecutionException.class, this::sendRequest);

        // Then
        assertThat(metrics.requestDurations).hasSize(1);
        assertThat(metrics.requestDurations.get(0).attributes)
                .containsEntry(Attributes.HTTP_REQUEST_RESEND_COUNT, String.valueOf(MAX_RETRIES))
                .doesNotContainKey(Attributes.HTTP_RESPONSE_STATUS_CODE);
    }

    @Test
    void shouldRecordMetricsOnceWhenRetrySucceeds() throws Exception {
        // Given
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("error-then-success")
                .whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503).withBody("{\"message\":\"unavailable\"}"))
                .willSetStateTo("Recovered"));
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .inScenario("error-then-success")
                .whenScenarioStateIs("Recovered")
                .willReturn(aResponse().withStatus(200)));

        // When
        sendRequest();

        // Then
        assertThat(metrics.requestDurations).hasSize(1);
        assertThat(metrics.requestCounts).hasSize(1);
        assertThat(metrics.requestDurations.get(0).attributes)
                .containsEntry(Attributes.HTTP_RESPONSE_STATUS_CODE, "200")
                .containsEntry(Attributes.HTTP_REQUEST_RESEND_COUNT, "1");
    }

    private ApiResponse<Void> sendRequest() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(configuration.getApiUrl() + "/test"))
                .GET()
                .build();
        Telemetry telemetry = new Telemetry(configuration) {
            @Override
            public Metrics metrics() {
                return metrics;
            }
        };

        return new HttpRequestAttempt<>(request, "test", Void.class, new ApiClient(), configuration, telemetry)
                .attemptHttpRequest()
                .get();
    }

    private static class Measurement {
        private final double value;
        private final Map<Attribute, String> attributes;

        private Measurement(double value, Map<Attribute, String> attributes) {
            this.value = value;
            // Copied because HttpRequestAttempt keeps updating the same map between attempts.
            this.attributes = new HashMap<>(attributes);
        }
    }

    private static class RecordingMetrics extends Metrics {
        private final List<Measurement> requestDurations = new ArrayList<>();
        private final List<Measurement> queryDurations = new ArrayList<>();
        private final List<Measurement> requestCounts = new ArrayList<>();

        private RecordingMetrics(Configuration configuration) {
            super(configuration);
        }

        @Override
        public DoubleHistogram requestDuration(Double value, Map<Attribute, String> attributes) {
            requestDurations.add(new Measurement(value, attributes));
            return null;
        }

        @Override
        public DoubleHistogram queryDuration(Double value, Map<Attribute, String> attributes) {
            queryDurations.add(new Measurement(value, attributes));
            return null;
        }

        @Override
        public LongCounter requestCount(Long value, Map<Attribute, String> attributes) {
            requestCounts.add(new Measurement(value, attributes));
            return null;
        }
    }
}
