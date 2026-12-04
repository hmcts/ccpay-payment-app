package uk.gov.hmcts.payment.api.util;

import java.util.Arrays;

public final class LogSanitizer {

    private LogSanitizer() {
    }

    public static String sanitize(String value) {
        return value == null ? null : value.replaceAll("[\\p{Cntrl}]", "_");
    }

    public static String sanitize(String[] values) {
        return values == null ? null : Arrays.toString(Arrays.stream(values).map(LogSanitizer::sanitize).toArray(String[]::new));
    }
}
