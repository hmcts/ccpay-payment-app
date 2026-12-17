package uk.gov.hmcts.payment.api.componenttests;


import lombok.extern.slf4j.Slf4j;
import org.junit.Test;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.test.annotation.DirtiesContext;
import uk.gov.hmcts.payment.api.componenttests.util.PaymentsDataUtil;
import uk.gov.hmcts.payment.api.model.*;
import uk.gov.hmcts.payment.api.v1.componenttests.TestUtil;
import uk.gov.hmcts.payment.api.v1.model.exceptions.InvalidPaymentGroupReferenceException;
import uk.gov.hmcts.payment.api.v1.model.exceptions.PaymentNotFoundException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static uk.gov.hmcts.payment.api.model.Payment.paymentWith;
import static uk.gov.hmcts.payment.api.model.PaymentFeeLink.paymentFeeLinkWith;

@DirtiesContext(classMode= DirtiesContext.ClassMode.BEFORE_CLASS)
@Slf4j
public class CardPaymentComponentTest extends TestUtil {

    @Test
    public void testSaveOfSinglePaymentWithSingleFee() {
        PaymentFeeLink paymentFeeLink = paymentFeeLinkRepository.save(paymentFeeLinkWith().paymentReference("00000001")
            .payments(singletonList(getPaymentsData().getFirst()))
            .fees(singletonList(PaymentsDataUtil.getFeesData().get(2)))
            .build());

        assertNotNull(paymentFeeLink);
        assertEquals(1, paymentFeeLink.getPayments().size());
        assertEquals(1, paymentFeeLink.getFees().size());
        assertEquals(new BigDecimal(1000000), paymentFeeLink.getPayments().getFirst().getAmount());
        assertEquals("X0033", paymentFeeLink.getFees().getFirst().getCode());
        paymentFeeLink.getPayments().getFirst().getStatusHistories().forEach(h -> {
            assertEquals("created", h.getExternalStatus());
            assertEquals("Initiated", h.getStatus());
        });
    }


    @Test
    public void testSaveOfSinglePaymentWithMultipleFees() {
        PaymentFeeLink paymentFeeLink1 = PaymentFeeLink.paymentFeeLinkWith()
                .payments(singletonList(getPaymentsData().getFirst()))
                .fees(PaymentsDataUtil.getFeesData())
                .paymentReference("00000002")
                .build();
        PaymentFeeLink paymentFeeLink = paymentFeeLinkRepository.save(paymentFeeLink1);

        assertNotNull(paymentFeeLink.getId());
        assertNotNull(paymentFeeLink.getPayments());
        assertNotNull(paymentFeeLink.getFees());
        assertEquals(1, paymentFeeLink.getPayments().size());
        assertEquals("00000002", paymentFeeLink.getPaymentReference());
        assertEquals("reference1", paymentFeeLink.getPayments().get(0).getReference());
        assertEquals(4, paymentFeeLink.getFees().size());
    }

    @Test
    public void testSaveOfMutliplePaymentsWithMutlipleFees() {

        PaymentFeeLink paymentFeeLink = paymentFeeLinkRepository.save(paymentFeeLinkWith().paymentReference("00000003")
            .payments(getPaymentsData())
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        assertNotNull(paymentFeeLink.getId());
        assertNotNull(paymentFeeLink.getPayments().getFirst().getId());
        assertNotNull(paymentFeeLink.getFees().get(2).getId());
        assertNotNull(paymentFeeLink.getPayments().getFirst().getId());
        assertEquals("00000003", paymentFeeLink.getPaymentReference());
        assertEquals(3, paymentFeeLink.getPayments().size());
        assertEquals(4, paymentFeeLink.getFees().size());
    }


    @Test
    public void testRetrieveCardPaymentWithPaymentReference() throws Exception {

        paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000004")
            .payments(singletonList(getPaymentsData().get(2)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        PaymentFeeLink foundPayment = paymentFeeLinkRepository.findByPaymentReference("00000004").orElseThrow(PaymentNotFoundException::new);

        Payment payment = foundPayment.getPayments().getFirst();
        assertNotNull(payment.getId());
        assertEquals(new BigDecimal(3000000), payment.getAmount());
    }

    @Test
    public void testRetrieveCardPaymentWithDuplicatePaymentReferenceUsingCcdCaseNumber() {

        paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000004")
            .ccdCaseNumber("1282584933728638")
            .payments(singletonList(getPaymentsData().get(1)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000005")
            .ccdCaseNumber("1282584933728640")
            .payments(singletonList(getPaymentsData().get(1)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000005")
            .ccdCaseNumber("1282584933728642")
            .payments(singletonList(getPaymentsData().get(2)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        PaymentFeeLink foundPayment1 = findByPaymentReferenceAndOrCcdCaseNumber("00000004", null);
        PaymentFeeLink foundPayment2 = findByPaymentReferenceAndOrCcdCaseNumber("00000005", "1282584933728640");
        PaymentFeeLink foundPayment3 = findByPaymentReferenceAndOrCcdCaseNumber("00000005", "1282584933728642");

        Payment payment1 = foundPayment1.getPayments().getFirst();
        assertNotNull(payment1.getId());
        assertEquals(new BigDecimal(2000000), payment1.getAmount());

        Payment payment2 = foundPayment2.getPayments().getFirst();
        assertNotNull(payment2.getId());
        assertEquals(new BigDecimal(2000000), payment2.getAmount());

        Payment payment3 = foundPayment3.getPayments().getFirst();
        assertNotNull(payment3.getId());
        assertEquals(new BigDecimal(3000000), payment3.getAmount());
    }

    /**
     * Test that a fee ID selects the correct service request when references are duplicated.
     * Use each saved request's own fee ID so the test does not depend on database row order.
     */
    @Test
    public void testRetrieveCardPaymentWithDuplicatePaymentReferenceUsingFeeId() {

        PaymentFeeLink paymentFeeLink = paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000006")
            .ccdCaseNumber("ccdCaseNo2")
            .payments(singletonList(getPaymentsData().get(1)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        PaymentFeeLink paymentFeeLink2 = paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000006")
            .ccdCaseNumber("ccdCaseNo3")
            .payments(singletonList(getPaymentsData().get(2)))
            .fees(PaymentsDataUtil.getFeesData2())
            .build());

        PaymentFeeLink foundPayment1 = findByPaymentReferenceAndOrFeeId("00000006", paymentFeeLink.getFees().getFirst().getId());
        PaymentFeeLink foundPayment2 = findByPaymentReferenceAndOrFeeId("00000006", paymentFeeLink2.getFees().getFirst().getId());

        Payment payment1 = foundPayment1.getPayments().getFirst();
        assertNotNull(payment1.getId());
        assertEquals("ccdCaseNo2", payment1.getCcdCaseNumber());
        assertEquals(new BigDecimal(2000000), payment1.getAmount());

        Payment payment2 = foundPayment2.getPayments().getFirst();
        assertNotNull(payment2.getId());
        assertEquals("ccdCaseNo3", payment2.getCcdCaseNumber());
        assertEquals(new BigDecimal(3000000), payment2.getAmount());
    }

    @Test(expected = PaymentNotFoundException.class)
    public void testRetrieveCardPaymentWithNonExistingPaymentReferenceShouldThrowException() throws Exception {
        paymentFeeLinkRepository.save(PaymentFeeLink.paymentFeeLinkWith().paymentReference("00000007")
            .payments(singletonList(getPaymentsData().get(2)))
            .fees(PaymentsDataUtil.getFeesData())
            .build());

        paymentFeeLinkRepository.findByPaymentReference("00000008").orElseThrow(PaymentNotFoundException::new);
    }

    private PaymentFeeLink findByPaymentReferenceAndOrCcdCaseNumber(String paymentGroupReference, String ccdCaseNumber) {
        Optional<PaymentFeeLink> paymentFeeLink;
        try {
            paymentFeeLink = paymentFeeLinkRepository.findByPaymentReference(paymentGroupReference);
        } catch (IncorrectResultSizeDataAccessException error) {
            paymentFeeLink = paymentFeeLinkRepository.findByPaymentReferenceAndCcdCaseNumber(paymentGroupReference, ccdCaseNumber);
        }
        return paymentFeeLink.orElseThrow(() -> new InvalidPaymentGroupReferenceException("Payment group " + paymentGroupReference + " ERROR"));
    }

    private PaymentFeeLink findByPaymentReferenceAndOrFeeId(String paymentGroupReference, Integer feeId) {
        Optional<PaymentFeeLink> paymentFeeLink;
        try {
            paymentFeeLink = paymentFeeLinkRepository.findByPaymentReference(paymentGroupReference);
        } catch (IncorrectResultSizeDataAccessException error) {
            paymentFeeLink = paymentFeeLinkRepository.findByPaymentReferenceAndFeeId(paymentGroupReference, feeId);
        }
        return paymentFeeLink.orElseThrow(() -> new InvalidPaymentGroupReferenceException("Payment group " + paymentGroupReference + " ERROR"));
    }

    public static List<Payment> getPaymentsData() {
        List<Payment> payments = new ArrayList<>();
        payments.add(paymentWith().amount(BigDecimal.valueOf(10000).movePointRight(2)).reference("reference1").description("desc1").returnUrl("https://www.moneyclaims.service.gov.uk")
            .paymentStatus(PaymentStatus.CREATED)
            .ccdCaseNumber("ccdCaseNo1").caseReference("caseRef1").serviceType("cmc").currency("GBP")
            .serviceCallbackUrl("http://google.com")
            .paymentChannel(PaymentChannel.paymentChannelWith().name("online").build())
            .statusHistories(singletonList(StatusHistory.statusHistoryWith()
                .externalStatus("created")
                .status("Initiated")
                .build()))
            .build());
        payments.add(paymentWith().amount(BigDecimal.valueOf(20000).movePointRight(2)).reference("reference2").description("desc2").returnUrl("https://www.moneyclaims.service.gov.uk")
            .paymentStatus(PaymentStatus.CREATED)
            .serviceCallbackUrl("http://google.com")
            .paymentChannel(PaymentChannel.paymentChannelWith().name("online").build())
            .statusHistories(singletonList(StatusHistory.statusHistoryWith()
                .externalStatus("created")
                .status("Initiated")
                .build()))
            .ccdCaseNumber("ccdCaseNo2").caseReference("caseRef2").serviceType("divorce").currency("GBP").build());
        payments.add(paymentWith().amount(BigDecimal.valueOf(30000).movePointRight(2)).reference("reference3").description("desc3").returnUrl("https://www.moneyclaims.service.gov.uk")
            .paymentStatus(PaymentStatus.CREATED)
            .serviceCallbackUrl("http://google.com")
            .paymentChannel(PaymentChannel.paymentChannelWith().name("online").build())
            .statusHistories(singletonList(StatusHistory.statusHistoryWith()
                .externalStatus("created")
                .status("Initiated")
                .build()))
            .ccdCaseNumber("ccdCaseNo3").caseReference("caseRef3").serviceType("probate").currency("GBP").build());
        return payments;
    }
}
