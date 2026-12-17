package uk.gov.hmcts.payment.api.componenttests.jobs;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uk.gov.hmcts.payment.api.controllers.MaintenanceJobsController;
import uk.gov.hmcts.payment.api.dto.Reference;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.service.DelegatingPaymentService;
import uk.gov.hmcts.payment.api.service.PaymentService;
import uk.gov.hmcts.payment.api.service.TelephonyCallbackAlertService;

import java.util.Arrays;

import static java.util.Collections.singletonList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@RunWith(MockitoJUnitRunner.class)
public class MaintenanceJobsControllerMockTest {

    private MockMvc mockMvc;

    @Mock
    private PaymentService<PaymentFeeLink, String> paymentService;

    @Mock
    private DelegatingPaymentService<PaymentFeeLink, String> delegatingPaymentService;

    @Mock
    private TelephonyCallbackAlertService telephonyCallbackAlertService;

    @InjectMocks
    private MaintenanceJobsController controller;

    private Reference reference = new Reference("xxx");

    @Before
    public void setUp() {
        this.mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @After
    public void tearDown() {
        this.mockMvc = null;
    }


    @Test
    public void testThatNoPaymentsReturn200() throws Exception {

        // when & then
        this.mockMvc.perform(patch("/jobs/card-payments-status-update"))
            .andExpect(status().isOk());

        verify(paymentService).listInitiatedStatusPaymentsReferences();

        verify(delegatingPaymentService, times(0)).retrieveWithCallBack(any());

    }

    @Test
    public void testThatReturns200WhenPaymentsExist() throws Exception {

        doReturn(Arrays.asList(reference, reference)).when(paymentService).listInitiatedStatusPaymentsReferences();

        // when & then
        this.mockMvc.perform(patch("/jobs/card-payments-status-update"))
            .andExpect(status().isOk());

        verify(paymentService).listInitiatedStatusPaymentsReferences();

        verify(delegatingPaymentService, times(2)).retrieveWithCallBack("xxx");

    }

    @Test
    public void testExceptionWhileUpdatingPaymentStatus() throws Exception {
        Reference reference = new Reference("invalid-reference");
        doReturn(singletonList(reference)).when(paymentService).listInitiatedStatusPaymentsReferences();
        doThrow(new RuntimeException("Test Exception")).when(delegatingPaymentService).retrieveWithCallBack(reference.getReference());

        this.mockMvc.perform(patch("/jobs/card-payments-status-update"))
            .andExpect(status().isOk());

        verify(paymentService).listInitiatedStatusPaymentsReferences();
        verify(delegatingPaymentService).retrieveWithCallBack(reference.getReference());
    }

    @Test
    public void testTelephonyCallbackCheckReturns200() throws Exception {
        this.mockMvc.perform(patch("/jobs/telephony-callback-check"))
            .andExpect(status().isOk());

        verify(telephonyCallbackAlertService).checkForMissingCallbacks();
    }

}
