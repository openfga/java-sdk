package dev.openfga.sdk.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;

class RetryAfterHeaderParserFuzzTest {

    @FuzzTest
    void parseRetryAfter(FuzzedDataProvider data) {
        RetryAfterHeaderParser.parseRetryAfter(data.consumeRemainingAsString())
                .ifPresent(delay -> assertThat(delay.getSeconds()).isBetween(1L, 1800L));
    }
}
