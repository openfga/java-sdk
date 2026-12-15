package dev.openfga.sdk.telemetry;

import dev.openfga.sdk.api.configuration.Configuration;
import dev.openfga.sdk.api.configuration.TelemetryConfiguration;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Metrics class provides methods for creating and publishing metrics using OpenTelemetry.
 */
public class Metrics {
    private final Meter meter;
    private final Map<String, LongCounter> counters;
    private final Map<String, DoubleHistogram> histograms;
    private final Configuration configuration;
    private final TelemetryConfiguration defaultTelemetryConfiguration;

    public Metrics() {
        this(new Configuration());
    }

    public Metrics(Configuration configuration) {
        this.meter = GlobalOpenTelemetry.get().getMeterProvider().get("openfga-sdk");
        this.counters = new ConcurrentHashMap<>();
        this.histograms = new ConcurrentHashMap<>();
        this.configuration = configuration;
        this.defaultTelemetryConfiguration = new TelemetryConfiguration();
    }

    /**
     * Returns the telemetry configuration of the configuration, or the default one if it has none. The caller's
     * configuration is never modified, since it may be shared.
     */
    private TelemetryConfiguration telemetryConfiguration() {
        TelemetryConfiguration telemetryConfiguration = configuration.getTelemetryConfiguration();
        return telemetryConfiguration != null ? telemetryConfiguration : defaultTelemetryConfiguration;
    }

    /**
     * Returns the Meter associated with this Metrics session.
     *
     * @return The Meter object.
     */
    public Meter getMeter() {
        return meter;
    }

    /**
     * Returns a LongCounter metric instance.
     *
     * @param counter    The Counter enum representing the metric.
     * @param value      The value to be added to the counter.
     * @param attributes A map of attributes associated with the metric.
     *
     * @return The LongCounter metric instance, if the counter was configured. Otherwise, null.
     */
    public LongCounter getCounter(Counter counter, Long value, Map<Attribute, String> attributes) {
        TelemetryConfiguration telemetryConfiguration = telemetryConfiguration();
        if (telemetryConfiguration.metrics() == null
                || !telemetryConfiguration.metrics().containsKey(counter)) {
            return null;
        }
        LongCounter counterInstance = counters.computeIfAbsent(counter.getName(), name -> meter.counterBuilder(name)
                .setDescription(counter.getDescription())
                .build());

        if (value != null) {
            counterInstance.add(
                    value, Attributes.prepareWithTelemetryConfiguration(attributes, counter, telemetryConfiguration));
        }

        return counterInstance;
    }

    /**
     * Returns a DoubleHistogram metric instance.
     *
     * @param histogram  The Histogram enum representing the metric.
     * @param value      The value to be recorded in the histogram.
     * @param attributes A map of attributes associated with the metric.
     *
     * @return the DoubleHistogram instance, if the histogram was configured. Otherwise, null.
     */
    public DoubleHistogram getHistogram(Histogram histogram, Double value, Map<Attribute, String> attributes) {
        TelemetryConfiguration telemetryConfiguration = telemetryConfiguration();
        if (telemetryConfiguration.metrics() == null
                || !telemetryConfiguration.metrics().containsKey(histogram)) {
            return null;
        }

        DoubleHistogram histogramInstance =
                histograms.computeIfAbsent(histogram.getName(), name -> meter.histogramBuilder(name)
                        .setDescription(histogram.getDescription())
                        .setUnit(histogram.getUnit())
                        .build());

        if (value != null) {
            histogramInstance.record(
                    value, Attributes.prepareWithTelemetryConfiguration(attributes, histogram, telemetryConfiguration));
        }

        return histogramInstance;
    }

    /**
     * Returns a LongCounter counter for tracking the number of times an access token is requested through ClientCredentials.
     *
     * @param value      The value to be added to the counter.
     * @param attributes A map of attributes associated with the metric.
     *
     * @return The LongCounter metric instance for credentials request.
     */
    public LongCounter credentialsRequest(Long value, Map<Attribute, String> attributes) {
        return getCounter(Counters.CREDENTIALS_REQUEST, value, attributes);
    }

    /**
     * Returns a LongCounter counter for tracking the total number of HTTP requests made to the FGA server.
     * This counter is emitted once per underlying HTTP request.
     * Note: This counter is disabled by default and must be explicitly enabled in TelemetryConfiguration.
     *
     * @param value      The value to be added to the counter.
     * @param attributes A map of attributes associated with the metric.
     *
     * @return The LongCounter metric instance for request count, or null if not configured.
     */
    public LongCounter requestCount(Long value, Map<Attribute, String> attributes) {
        return getCounter(Counters.REQUEST_COUNT, value, attributes);
    }

    /**
     * Returns a DoubleHistogram histogram for measuring the total roundtrip time it took to process a request, including the time it took to send the request and receive the response.
     *
     * @param value      The value to be recorded in the histogram.
     * @param attributes A map of attributes associated with the metric.
     */
    public DoubleHistogram requestDuration(Double value, Map<Attribute, String> attributes) {
        return getHistogram(Histograms.REQUEST_DURATION, value, attributes);
    }

    /**
     * Returns a DoubleHistogram for measuring how long the FGA server took to process and evaluate a request.
     *
     * @param value      The value to be recorded in the histogram.
     * @param attributes A map of attributes associated with the metric.
     */
    public DoubleHistogram queryDuration(Double value, Map<Attribute, String> attributes) {
        return getHistogram(Histograms.QUERY_DURATION, value, attributes);
    }
}
