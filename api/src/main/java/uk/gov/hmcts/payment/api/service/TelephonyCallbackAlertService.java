package uk.gov.hmcts.payment.api.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uk.gov.hmcts.payment.api.email.Email;
import uk.gov.hmcts.payment.api.email.EmailService;
import uk.gov.hmcts.payment.api.model.*;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;

@Service
public class TelephonyCallbackAlertService {

    private static final Logger LOG = LoggerFactory.getLogger(TelephonyCallbackAlertService.class);

    private final Payment2Repository paymentRepository;
    private final TelephonyCallbackAlertRepository alertRepository;
    private final EmailService emailService;
    private final TelephonyCallbackAlertProperties properties;
    private final Clock clock;

    @Autowired
    public TelephonyCallbackAlertService(Payment2Repository paymentRepository,
                                         TelephonyCallbackAlertRepository alertRepository,
                                         EmailService emailService,
                                         TelephonyCallbackAlertProperties properties) {
        this(paymentRepository, alertRepository, emailService, properties, Clock.systemUTC());
    }

    TelephonyCallbackAlertService(Payment2Repository paymentRepository,
                                  TelephonyCallbackAlertRepository alertRepository,
                                  EmailService emailService,
                                  TelephonyCallbackAlertProperties properties,
                                  Clock clock) {
        this.paymentRepository = paymentRepository;
        this.alertRepository = alertRepository;
        this.emailService = emailService;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public void checkForMissingCallbacks() {
        if (!properties.isEnabled()) {
            LOG.info("Telephony callback alerting is disabled");
            return;
        }

        Instant now = clock.instant();
        Instant windowStart = now.minus(properties.getWindowHours(), ChronoUnit.HOURS);
        Instant expiry = now.minus(properties.getExpiryHours(), ChronoUnit.HOURS);
        Instant lastCallback = findLatestCallbackTime().orElse(windowStart);
        Instant searchFrom = lastCallback.isAfter(windowStart) ? lastCallback : windowStart;

        if (!searchFrom.isBefore(expiry)) {
            LOG.info("A recent telephony callback is within the expiry period");
            return;
        }

        paymentRepository
            .findFirstByPaymentChannelNameAndPaymentStatusNameAndDateCreatedAfterAndDateCreatedBeforeOrderByDateCreatedAsc(
                PaymentChannel.TELEPHONY.getName(), PaymentStatus.CREATED.getName(), Date.from(searchFrom), Date.from(expiry))
            .filter(payment -> !alertRepository.existsByPaymentReference(payment.getReference()))
            .ifPresent(this::sendAlert);
    }

    private Optional<Instant> findLatestCallbackTime() {
        return paymentRepository
            .findFirstByPaymentChannelNameAndPaymentStatusNameNotOrderByDateCreatedDesc(
                PaymentChannel.TELEPHONY.getName(), PaymentStatus.CREATED.getName())
            .map(Payment::getDateCreated)
            .map(Date::toInstant);
    }

    private void sendAlert(Payment payment) {
        Email email = Email.emailWith()
            .from(properties.getFrom())
            .to(properties.getTo())
            .subject(properties.getSubject())
            .message(buildMessage(payment))
            .build();

        emailService.sendEmail(email);
        alertRepository.save(TelephonyCallbackAlert.telephonyCallbackAlertWith()
            .paymentReference(payment.getReference())
            .dateCreated(Date.from(clock.instant()))
            .build());
        LOG.warn("Sent missing telephony callback alert for payment reference {}", payment.getReference());
    }

    private String buildMessage(Payment payment) {
        return "A telephony payment may be missing a callback.<br/><br/>"
            + "Payment Reference: " + payment.getReference() + "<br/>"
            + "Environment: " + properties.getEnvironment() + "<br/>"
            + "Initiated: " + payment.getDateCreated().toInstant() + "<br/>"
            + "Service: " + payment.getServiceType();
    }
}
