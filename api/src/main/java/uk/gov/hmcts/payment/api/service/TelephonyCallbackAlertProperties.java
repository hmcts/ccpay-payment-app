package uk.gov.hmcts.payment.api.service;

import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
@Getter
public class TelephonyCallbackAlertProperties {

    private final boolean enabled;
    private final int expiryHours;
    private final int windowHours;
    private final String environment;
    private final String from;
    private final String[] to;
    private final String subject;

    public TelephonyCallbackAlertProperties(
        @Value("${telephony-callback-alert.enabled:false}") boolean enabled,
        @Value("${telephony-callback-alert.expiry-hours:2}") int expiryHours,
        @Value("${telephony-callback-alert.window-hours:8}") int windowHours,
        @Value("${telephony-callback-alert.environment:local}") String environment,
        @Value("${telephony-callback-alert.email.from:dummy}") String from,
        @Value("${telephony-callback-alert.email.to:dummy}") String[] to,
        @Value("${telephony-callback-alert.email.subject:Telephony callback alert}") String subject) {
        if (expiryHours < 1) {
            throw new IllegalArgumentException("telephony callback expiry hours must be at least 1");
        }
        if (windowHours <= expiryHours) {
            throw new IllegalArgumentException("telephony callback window hours must be greater than expiry hours");
        }
        this.enabled = enabled;
        this.expiryHours = expiryHours;
        this.windowHours = windowHours;
        this.environment = environment;
        this.from = from;
        this.to = to;
        this.subject = subject;
    }
}
