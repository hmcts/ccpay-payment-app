package uk.gov.hmcts.payment.api.mapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.BeforeClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import uk.gov.hmcts.payment.api.contract.CreditAccountPaymentRequest;
import uk.gov.hmcts.payment.api.model.Payment;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedList;
import java.util.Map;

import uk.gov.hmcts.payment.api.dto.liberata.PaymentAccountResponse;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentAccountResponseStatus;
import uk.gov.hmcts.payment.api.model.StatusHistory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import uk.gov.hmcts.payment.api.dto.liberata.PaymentAccountRequest;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentByAccountRequest;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentRequest;
import uk.gov.hmcts.payment.api.dto.liberata.identity.TokenResponse;
import uk.gov.hmcts.payment.api.service.LiberataRealTimeAPI;
import uk.gov.hmcts.payment.api.service.LiberataTokenHandler;

@RunWith(MockitoJUnitRunner.class)
public class PBAStatusErrorMapperTest {

    private static CreditAccountPaymentRequest creditAccountPaymentRequest;

    @Mock
    private RestTemplate liberataRestTemplate;

    @Mock
    private uk.gov.hmcts.payment.api.mapper.liberata.identity.AccessTokenDtoToTokenResponseMapper accessTokenDtoToTokenResponseMapper;

    @Mock
    private LiberataTokenHandler liberataTokenHandler;

    @Mock
    private uk.gov.hmcts.payment.api.mapper.liberata.account.LiberataAccountMapper liberataAccountMapper;

    @InjectMocks
    private LiberataRealTimeAPI liberataRealTimeAPI;

    @BeforeClass
    public static void initiate(){

        creditAccountPaymentRequest = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
                                        .amount(new BigDecimal("10.00"))
                                        .accountNumber("PBA1234567")
                                        .build();
    }

    @Before
    public void setUp() {
        // Ensure mocks are properly set up (Mockito should handle this with @InjectMocks, but explicit setup ensures it)
        org.mockito.MockitoAnnotations.openMocks(this);
    }


    @Test
    public void testSetPaymentStatusAndHistoriesSuccess() {
        PBAStatusErrorMapper mapper = new PBAStatusErrorMapper();
        PaymentAccountResponse resp = PaymentAccountResponse.paymentDtoWith()
            .status("success")
            .message(null)
            .build();

        Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();

        // create an initial StatusHistory entry and spy the payment so mapper can call getStatusHistories().getFirst()
        LinkedList<StatusHistory> histories = new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build()));
        Payment spyPayment = spy(localPayment);
        when(spyPayment.getStatusHistories()).thenReturn(histories);

        mapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), spyPayment, resp);

        assertThat(spyPayment.getPaymentStatus()).isNotNull();
        assertThat(spyPayment.getPaymentStatus().getName()).isEqualTo("success");
        // ensure the existing status history was updated to success
        assertThat(spyPayment.getStatusHistories()).isNotNull();
        assertThat(spyPayment.getStatusHistories()).hasSize(1);
        assertThat(spyPayment.getStatusHistories().get(0).getStatus()).isEqualTo(PaymentAccountResponseStatus.SUCCESS.getValue());
    }

    // --- setPaymentStatusAndHistories: ERROR cases without reason ---

    @ParameterizedTest
    @CsvSource({
        "'Exceeded credit limit.', CA-E0001, 'Payment request failed. PBA account trading-name-test have insufficient funds available'",
        "'Account not found.', CA-E0004, 'Account not found.'",
        "'Validation failed.', CA-E0005, 'Validation failed.'",
        "'Duplicate payment detected.', CA-E0006, 'Duplicate payment detected.'",
        "'Unauthenticated.', CA-E0007, 'Unauthenticated.'"
    })
    void testSetPaymentStatusAndHistoriesErrorsWithoutReason(String errorMessage, String expectedErrorCode,
                                                                    String expectedHistoryMessage) {
        Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();
        localPayment.setStatusHistories(new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build())));
        PaymentAccountResponse response = PaymentAccountResponse.paymentDtoWith()
            .status("error")
            .message(errorMessage)
            .trading_name("trading-name-test")
            .build();
        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("10.00"))
            .accountNumber("PBA1234567")
            .build();

        new PBAStatusErrorMapper().setPaymentStatusAndHistories(request.getAccountNumber(), localPayment, response);

        assertThat(localPayment.getPaymentStatus().getName()).isEqualTo("failed");
        StatusHistory history = localPayment.getStatusHistories().get(0);
        assertThat(history.getStatus()).isEqualTo("failed");
        assertThat(history.getErrorCode()).isEqualTo(expectedErrorCode);
        assertThat(history.getMessage()).isEqualTo(expectedHistoryMessage);
    }

    // --- setPaymentStatusAndHistories: ERROR with reason = DELETED ---

    @Test
    public void testSetPaymentStatusAndHistoriesErrorReasonDeleted() {
        PBAStatusErrorMapper mapper = new PBAStatusErrorMapper();
        Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();
        localPayment.setStatusHistories(new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build())));

        PaymentAccountResponse resp = PaymentAccountResponse.paymentDtoWith()
            .status("error")
            .message("Account not found.")
            .reason("DELETED")
            .build();

        mapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), localPayment, resp);

        assertThat(localPayment.getPaymentStatus().getName()).isEqualTo("failed");
        StatusHistory history = localPayment.getStatusHistories().get(0);
        assertThat(history.getStatus()).isEqualTo("failed");
        assertThat(history.getErrorCode()).isEqualTo("CA-E0004");
        assertThat(history.getMessage()).isEqualTo("Your account is deleted");
    }

    // --- setPaymentStatusAndHistories: ERROR with reason = ON_HOLD ---

    @Test
    public void testSetPaymentStatusAndHistoriesErrorReasonOnHoldDueToExceededLimit() {
        PBAStatusErrorMapper mapper = new PBAStatusErrorMapper();
        Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();
        localPayment.setStatusHistories(new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build())));

        PaymentAccountResponse resp = PaymentAccountResponse.paymentDtoWith()
            .status("error")
            .message("Account not active.")
            .reason("CUSTOMER ON HOLD - EXCEEDED CREDIT LIMIT")
            .build();

        mapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), localPayment, resp);

        assertThat(localPayment.getPaymentStatus().getName()).isEqualTo("failed");
        StatusHistory history = localPayment.getStatusHistories().get(0);
        assertThat(history.getStatus()).isEqualTo("failed");
        assertThat(history.getErrorCode()).isEqualTo("CA-E0003");
        assertThat(history.getMessage()).isEqualTo("Your account is on hold");
    }

    @Test
    public void testSetPaymentStatusAndHistoriesErrorReasonOnHoldDueToCancelledAccount() {
        PBAStatusErrorMapper mapper = new PBAStatusErrorMapper();
        Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();
        localPayment.setStatusHistories(new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build())));

        PaymentAccountResponse resp = PaymentAccountResponse.paymentDtoWith()
            .status("error")
            .message("Account not active.")
            .reason("CUSTOMER ON HOLD - MANDATE CANCELLED")
            .build();

        mapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), localPayment, resp);

        assertThat(localPayment.getPaymentStatus().getName()).isEqualTo("failed");
        StatusHistory history = localPayment.getStatusHistories().get(0);
        assertThat(history.getStatus()).isEqualTo("failed");
        assertThat(history.getErrorCode()).isEqualTo("CA-E0003");
        assertThat(history.getMessage()).isEqualTo("Your account is on hold");
    }

    // kept for backward compatibility — now replaced by the granular tests above
    @Test
    public void testSetPaymentStatusAndHistoriesErrors() {
        // this test is superseded by the individual tests above; kept as a smoke test
        PBAStatusErrorMapper mapper = new PBAStatusErrorMapper();

        for (Map.Entry<String, String> entry : PBAStatusErrorMapper.PBA_ERROR_CODE_MAP.entrySet()) {
            String message = entry.getKey();
            String expectedErrorCode = entry.getValue();

            Payment localPayment = Payment.paymentWith().ccdCaseNumber("ccd-number").build();
            localPayment.setStatusHistories(new LinkedList<>(Collections.singletonList(StatusHistory.statusHistoryWith().build())));

            PaymentAccountResponse resp = PaymentAccountResponse.paymentDtoWith()
                .status("error")
                .message(message)
                .trading_name("testing-trading-name")
                .build();

            mapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), localPayment, resp);

            assertThat(localPayment.getPaymentStatus()).isNotNull();
            assertThat(localPayment.getPaymentStatus().getName()).isEqualTo("failed");

            assertThat(localPayment.getStatusHistories()).isNotNull();
            assertThat(localPayment.getStatusHistories()).hasSize(1);

            StatusHistory history = localPayment.getStatusHistories().get(0);
            assertThat(history.getStatus()).isEqualTo("failed");
            assertThat(history.getErrorCode()).isEqualTo(expectedErrorCode);

            // for "Exceeded credit limit." the message contains the account number
            if (message.equals("Exceeded credit limit.")) {
                assertThat(history.getMessage()).contains("testing-trading-name");
            } else {
                assertThat(history.getMessage()).isEqualTo(message);
            }
        }
    }



    // -------------------- New tests for LiberataRealTimeAPI.payByAccount --------------------

    @Test
    public void testPayByAccountReturnsSuccessResponse() {
        // prepare request
        PaymentByAccountRequest pbaReq = PaymentByAccountRequest.paymentByAccountRequestWith()
            .pbaNumber("PBA123")
            .payment(PaymentRequest.paymentDtoWith().amount("10.00").serviceName("TEST").build())
            .build();

        PaymentAccountRequest request = PaymentAccountRequest.paymentAccountRequestWith()
            .paymentByAccountRequest(pbaReq)
            .build();

        // prepare token and stub getValidToken
        TokenResponse token = new TokenResponse("plain-text-token", 1000000L, System.currentTimeMillis());
        when(liberataTokenHandler.getValidToken()).thenReturn(token);

        // prepare expected PaymentAccountResponse
        PaymentAccountResponse expected = PaymentAccountResponse.paymentDtoWith()
            .status("success")
            .message(null)
            .build();

        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class)))
            .thenReturn(ResponseEntity.ok(expected));

        PaymentAccountResponse resp = liberataRealTimeAPI.payByAccount(request);

        assertThat(resp).isNotNull();
        assertThat(resp.getStatus()).isEqualTo("success");

        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class));
    }

    @Test
    public void testPayByAccountHandlesHttpClientErrorExceptionWithBody() {
        PaymentByAccountRequest pbaReq = PaymentByAccountRequest.paymentByAccountRequestWith()
            .pbaNumber("PBA123")
            .payment(PaymentRequest.paymentDtoWith().amount("10.00").serviceName("TEST").build())
            .build();

        PaymentAccountRequest request = PaymentAccountRequest.paymentAccountRequestWith()
            .paymentByAccountRequest(pbaReq)
            .build();

        TokenResponse token = new TokenResponse("plain-text-token", 1000000L, System.currentTimeMillis());
        when(liberataTokenHandler.getValidToken()).thenReturn(token);

        PaymentAccountResponse errorResp = PaymentAccountResponse.paymentDtoWith()
            .status("error")
            .message("insufficient funds")
            .build();

        HttpClientErrorException httpEx = mock(HttpClientErrorException.class);
        when(httpEx.getResponseBodyAs(PaymentAccountResponse.class)).thenReturn(errorResp);
        when(httpEx.getStatusCode()).thenReturn(HttpStatus.BAD_REQUEST);

        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class)))
            .thenThrow(httpEx);

        PaymentAccountResponse resp = liberataRealTimeAPI.payByAccount(request);

        assertThat(resp).isNotNull();
        assertThat(resp.getStatus()).isEqualTo("error");
        assertThat(resp.getMessage()).isEqualTo("insufficient funds");

        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class));
    }

    @Test
    public void testPayByAccountThrowsWhenErrorBodyParsingFails() {
        PaymentByAccountRequest pbaReq = PaymentByAccountRequest.paymentByAccountRequestWith()
            .pbaNumber("PBA123")
            .payment(PaymentRequest.paymentDtoWith().amount("10.00").serviceName("TEST").build())
            .build();

        PaymentAccountRequest request = PaymentAccountRequest.paymentAccountRequestWith()
            .paymentByAccountRequest(pbaReq)
            .build();

        TokenResponse token = new TokenResponse("plain-text-token", 1000000L, System.currentTimeMillis());
        when(liberataTokenHandler.getValidToken()).thenReturn(token);

        HttpClientErrorException httpEx = mock(HttpClientErrorException.class);
        when(httpEx.getResponseBodyAs(PaymentAccountResponse.class)).thenThrow(new RuntimeException("parse fail"));
        when(httpEx.getStatusCode()).thenReturn(HttpStatus.BAD_REQUEST);

        when(liberataRestTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class)))
            .thenThrow(httpEx);

        try {
            liberataRealTimeAPI.payByAccount(request);
            org.junit.Assert.fail("Expected RuntimeException");
        } catch (RuntimeException ex) {
            assertThat(ex.getMessage()).contains("Error posting payment to Liberata");
            assertThat(ex.getCause()).isNotNull();
            assertThat(ex.getCause().getMessage()).isEqualTo("parse fail");
        }

        verify(liberataRestTemplate).postForEntity(anyString(), any(HttpEntity.class), eq(PaymentAccountResponse.class));
    }

}
