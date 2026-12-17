package uk.gov.hmcts.payment.api.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.payment.api.email.Email;
import uk.gov.hmcts.payment.api.email.EmailService;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.Payment2Repository;
import uk.gov.hmcts.payment.api.model.TelephonyCallbackAlert;
import uk.gov.hmcts.payment.api.model.TelephonyCallbackAlertRepository;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TelephonyCallbackAlertServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");

    @Mock
    private Payment2Repository paymentRepository;
    @Mock
    private TelephonyCallbackAlertRepository alertRepository;
    @Mock
    private EmailService emailService;

    private TelephonyCallbackAlertService service;

    @BeforeEach
    void setUp() {
        TelephonyCallbackAlertProperties properties = new TelephonyCallbackAlertProperties(
            true, 2, 8, "prod", "payment@example.com", new String[]{"slack@example.com"}, "Missing callback");
        service = new TelephonyCallbackAlertService(paymentRepository, alertRepository, emailService, properties,
            Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void shouldNotCheckPaymentsWhenAlertingIsDisabled() {
        TelephonyCallbackAlertProperties disabled = new TelephonyCallbackAlertProperties(
            false, 2, 8, "prod", "payment@example.com", new String[]{"slack@example.com"}, "Missing callback");
        service = new TelephonyCallbackAlertService(paymentRepository, alertRepository, emailService, disabled,
            Clock.fixed(NOW, ZoneOffset.UTC));

        service.checkForMissingCallbacks();

        verifyNoInteractions(paymentRepository, alertRepository, emailService);
    }

    @Test
    void shouldAlertForOldestExpiredInitiatedPaymentAfterLatestCallback() {
        Payment callback = payment("RC-CALLBACK", "2026-12-14T08:00:00Z");
        Payment initiated = payment("RC-INITIATED", "2026-12-14T09:00:00Z");
        when(paymentRepository.findFirstByPaymentChannelNameAndPaymentStatusNameNotOrderByDateCreatedDesc(
            "telephony", "created")).thenReturn(Optional.of(callback));
        when(paymentRepository
            .findFirstByPaymentChannelNameAndPaymentStatusNameAndDateCreatedAfterAndDateCreatedBeforeOrderByDateCreatedAsc(
                eq("telephony"), eq("created"), any(Date.class), any(Date.class)))
            .thenReturn(Optional.of(initiated));

        service.checkForMissingCallbacks();

        ArgumentCaptor<Email> emailCaptor = ArgumentCaptor.forClass(Email.class);
        verify(emailService).sendEmail(emailCaptor.capture());
        assertThat(emailCaptor.getValue().getMessage())
            .contains("RC-INITIATED", "prod", "Divorce", initiated.getDateCreated().toInstant().toString());
        ArgumentCaptor<TelephonyCallbackAlert> alertCaptor = ArgumentCaptor.forClass(TelephonyCallbackAlert.class);
        verify(alertRepository).save(alertCaptor.capture());
        assertThat(alertCaptor.getValue().getPaymentReference()).isEqualTo("RC-INITIATED");
    }

    @Test
    void shouldUseEightHourWindowWhenThereIsNoPreviousCallback() {
        when(paymentRepository.findFirstByPaymentChannelNameAndPaymentStatusNameNotOrderByDateCreatedDesc(
            "telephony", "created")).thenReturn(Optional.empty());

        service.checkForMissingCallbacks();

        verify(paymentRepository)
            .findFirstByPaymentChannelNameAndPaymentStatusNameAndDateCreatedAfterAndDateCreatedBeforeOrderByDateCreatedAsc(
                "telephony", "created", Date.from(NOW.minusSeconds(8 * 3600)), Date.from(NOW.minusSeconds(2 * 3600)));
        verifyNoInteractions(emailService);
    }

    @Test
    void shouldResetClockWhenARecentCallbackExists() {
        Payment callback = payment("RC-CALLBACK", "2026-12-14T11:00:00Z");
        when(paymentRepository.findFirstByPaymentChannelNameAndPaymentStatusNameNotOrderByDateCreatedDesc(
            "telephony", "created")).thenReturn(Optional.of(callback));

        service.checkForMissingCallbacks();

        verify(paymentRepository, never())
            .findFirstByPaymentChannelNameAndPaymentStatusNameAndDateCreatedAfterAndDateCreatedBeforeOrderByDateCreatedAsc(
                any(), any(), any(), any());
        verifyNoInteractions(emailService);
    }

    @Test
    void shouldNotRepeatAlertForTheSamePayment() {
        Payment initiated = payment("RC-ALREADY-ALERTED", "2026-12-14T09:00:00Z");
        when(paymentRepository.findFirstByPaymentChannelNameAndPaymentStatusNameNotOrderByDateCreatedDesc(
            "telephony", "created")).thenReturn(Optional.empty());
        when(paymentRepository
            .findFirstByPaymentChannelNameAndPaymentStatusNameAndDateCreatedAfterAndDateCreatedBeforeOrderByDateCreatedAsc(
                any(), any(), any(), any())).thenReturn(Optional.of(initiated));
        when(alertRepository.existsByPaymentReference("RC-ALREADY-ALERTED")).thenReturn(true);

        service.checkForMissingCallbacks();

        verifyNoInteractions(emailService);
        verify(alertRepository, never()).save(any());
    }

    private Payment payment(String reference, String created) {
        return Payment.paymentWith()
            .reference(reference)
            .dateCreated(Date.from(Instant.parse(created)))
            .serviceType("Divorce")
            .build();
    }
}
