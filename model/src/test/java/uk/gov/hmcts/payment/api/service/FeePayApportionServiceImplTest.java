package uk.gov.hmcts.payment.api.service;

import org.junit.jupiter.api.Test;
import uk.gov.hmcts.payment.api.dto.FeePayApportionCCDCase;
import uk.gov.hmcts.payment.api.model.FeePayApportion;
import uk.gov.hmcts.payment.api.model.FeePayApportionRepository;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.PaymentFee;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.model.PaymentFeeLinkRepository;
import uk.gov.hmcts.payment.api.model.PaymentFeeRepository;
import uk.gov.hmcts.payment.api.model.PaymentStatus;
import uk.gov.hmcts.payment.api.model.PaymentStatusRepository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FeePayApportionServiceImplTest {

    private final PaymentFeeLinkRepository paymentFeeLinkRepository = mock(PaymentFeeLinkRepository.class);
    private final PaymentStatusRepository paymentStatusRepository = mock(PaymentStatusRepository.class);
    private final FeePayApportionRepository feePayApportionRepository = mock(FeePayApportionRepository.class);
    private final PaymentFeeRepository paymentFeeRepository = mock(PaymentFeeRepository.class);
    private final FeePayApportionServiceImpl feePayApportionService = new FeePayApportionServiceImpl(
        paymentFeeLinkRepository, paymentStatusRepository, feePayApportionRepository, paymentFeeRepository);

    @Test
    void shouldCreateSurplusApportionmentWhenFeeIsAlreadyFullyPaid() {
        PaymentFeeLink paymentFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .ccdCaseNumber("1758587832746554")
            .build();
        PaymentFee fee = PaymentFee.feeWith()
            .id(6724359)
            .netAmount(new BigDecimal("62"))
            .amountDue(BigDecimal.ZERO)
            .dateCreated(new Timestamp(System.currentTimeMillis()))
            .build();
        Payment payment = Payment.paymentWith()
            .id(2)
            .amount(new BigDecimal("62"))
            .dateCreated(new Timestamp(System.currentTimeMillis()))
            .paymentLink(paymentFeeLink)
            .build();

        FeePayApportionCCDCase feePayApportionCCDCase = FeePayApportionCCDCase.feePayApportionCCDCaseWith()
            .ccdCaseNo("1758587832746554")
            .feePayGroups(List.of(paymentFeeLink))
            .fees(List.of(fee))
            .payments(List.of(payment))
            .build();

        feePayApportionService.processFeePayApportion(feePayApportionCCDCase);

        List<FeePayApportion> apportions = paymentFeeLink.getApportions();
        assertNotNull(apportions);
        assertEquals(1, apportions.size());
        assertEquals(payment.getId(), apportions.get(0).getPaymentId());
        assertEquals(fee.getId(), apportions.get(0).getFeeId());
        assertEquals(0, apportions.get(0).getApportionAmount().compareTo(BigDecimal.ZERO));
        assertEquals(0, apportions.get(0).getCallSurplusAmount().compareTo(new BigDecimal("62")));
    }

    @Test
    void shouldNotDeductCallSurplusFromFeeAmountDue() {
        PaymentFee fee = PaymentFee.feeWith()
            .id(6724359)
            .amountDue(BigDecimal.ZERO)
            .build();
        FeePayApportion apportion = FeePayApportion.feePayApportionWith()
            .paymentId(2)
            .feeId(6724359)
            .apportionAmount(BigDecimal.ZERO)
            .callSurplusAmount(new BigDecimal("62"))
            .build();
        Payment payment = Payment.paymentWith()
            .id(2)
            .amount(new BigDecimal("62"))
            .paymentStatus(PaymentStatus.paymentStatusWith().name("success").build())
            .build();

        when(feePayApportionRepository.findByPaymentId(2)).thenReturn(Optional.of(List.of(apportion)));
        when(paymentFeeRepository.findById(6724359)).thenReturn(Optional.of(fee));

        feePayApportionService.updateFeeAmountDue(payment);

        assertEquals(0, fee.getAmountDue().compareTo(BigDecimal.ZERO));
        assertEquals(0, apportion.getCallSurplusAmount().compareTo(new BigDecimal("62")));
    }
}
