package uk.gov.hmcts.payment.functional;

import io.restassured.response.Response;
import jakarta.inject.Inject;
import net.serenitybdd.junit.spring.integration.SpringIntegrationSerenityRunner;
import org.apache.commons.lang3.RandomUtils;
import org.joda.time.DateTime;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ContextConfiguration;
import uk.gov.hmcts.payment.api.contract.FeeDto;
import uk.gov.hmcts.payment.api.contract.PaymentAllocationDto;
import uk.gov.hmcts.payment.api.contract.TelephonyCardPaymentsRequest;
import uk.gov.hmcts.payment.api.contract.util.CurrencyCode;
import uk.gov.hmcts.payment.api.dto.BulkScanPayment;
import uk.gov.hmcts.payment.api.dto.BulkScanPaymentRequestStrategic;
import uk.gov.hmcts.payment.api.dto.BulkScanPayments;
import uk.gov.hmcts.payment.api.dto.CasePaymentRequest;
import uk.gov.hmcts.payment.api.dto.OnlineCardPaymentRequest;
import uk.gov.hmcts.payment.api.dto.PaymentGroupDto;
import uk.gov.hmcts.payment.api.dto.RemissionRequest;
import uk.gov.hmcts.payment.api.dto.RetroRemissionRequest;
import uk.gov.hmcts.payment.api.dto.ServiceRequestResponseDto;
import uk.gov.hmcts.payment.api.dto.TelephonyCallbackDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestCancelDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestFeeDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestPaymentDto;
import uk.gov.hmcts.payment.api.model.PaymentAllocationStatus;
import uk.gov.hmcts.payment.api.model.PaymentChannel;
import uk.gov.hmcts.payment.api.model.PaymentStatus;
import uk.gov.hmcts.payment.api.util.PaymentMethodType;
import uk.gov.hmcts.payment.functional.config.TestConfigProperties;
import uk.gov.hmcts.payment.functional.dsl.PaymentsTestDsl;
import uk.gov.hmcts.payment.functional.idam.IdamService;
import uk.gov.hmcts.payment.functional.idam.models.User;
import uk.gov.hmcts.payment.functional.s2s.S2sTokenService;
import uk.gov.hmcts.payment.functional.service.PaymentTestService;
import uk.gov.hmcts.payment.functional.service.ServiceRequestTestService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.comparesEqualTo;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.text.MatchesPattern.matchesPattern;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.PRECONDITION_FAILED;

@RunWith(SpringIntegrationSerenityRunner.class)
@ContextConfiguration(classes = TestContextConfiguration.class)
public class ServiceRequestCancellationFunctionalTest {

    @Autowired
    private TestConfigProperties testProps;
    @Autowired
    private PaymentsTestDsl dsl;
    @Autowired
    private IdamService idamService;
    @Autowired
    private S2sTokenService s2sTokenService;
    @Inject
    private ServiceRequestTestService serviceRequestTestService;
    @Autowired
    private PaymentTestService paymentTestService;
    private static List<String> userEmails = new ArrayList<>();
    private String paymentReference;
    private static String USER_TOKEN_PAYMENT;
    private static String INVALID_USER_TOKEN_PAYMENT;
    private static String SERVICE_TOKEN;
    private static boolean TOKENS_INITIALIZED = false;
    private static final Pattern SERVICE_REQUEST_REGEX_PATTERN =
        Pattern.compile("^(" + LocalDate.now().getYear() + ")-([0-9]{13})$");
    private static final Pattern PAYMENTS_REGEX_PATTERN =
        Pattern.compile("^(RC)-([0-9]{4})-([0-9-]{4})-([0-9-]{4})-([0-9-]{4})$");

    private static final int CCD_EIGHT_DIGIT_UPPER = 99999999;
    private static final int CCD_EIGHT_DIGIT_LOWER = 10000000;

    final String TIMESTAMP_PLUS00_00 = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00";
    final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @Before
    public void setUp() throws Exception {
        if (!TOKENS_INITIALIZED) {
            User user1 = idamService.createUserWith("payments");
            USER_TOKEN_PAYMENT = user1.getAuthorisationToken();
            userEmails.add(user1.getEmail());

            User user2 = idamService.createUserWith("caseworker");
            INVALID_USER_TOKEN_PAYMENT = user2.getAuthorisationToken();
            userEmails.add(user2.getEmail());
            SERVICE_TOKEN = s2sTokenService.getS2sToken(testProps.s2sServiceName, testProps.s2sServiceSecret);
            TOKENS_INITIALIZED = true;
        }
    }

    @Test
    public void manual_cancel_service_request() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();

        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        Response getPaymentGroupResponse =
            serviceRequestTestService.getPaymentGroups(USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestDto.getCcdCaseNumber());
        assertThat(getPaymentGroupResponse.getStatusCode()).isEqualTo(HttpStatus.OK.value());

        getPaymentGroupResponse.then()
            .body("payment_groups", hasSize(1))
            .body("payment_groups[0].payment_group_reference", equalTo(serviceRequestResponseDto.getServiceRequestReference()))
            .body("payment_groups[0].date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].remissions", empty())
            .body("payment_groups[0].any_payment_disputed", equalTo(false))

            // --- Cancellation ---
            .body("payment_groups[0].service_request_status", equalTo("Cancelled"))
            .body("payment_groups[0].cancelled", equalTo(true))
            .body("payment_groups[0].cancellation_reason", equalTo("Test cancellation"))
            .body("payment_groups[0].cancelled_by", matchesPattern(UUID_PATTERN))
            .body("payment_groups[0].date_cancelled", matchesPattern(TIMESTAMP_PLUS00_00))

            // --- Fees ---
            .body("payment_groups[0].fees", hasSize(1))
            .body("payment_groups[0].fees[0].id", notNullValue())
            .body("payment_groups[0].fees[0].code", equalTo(serviceRequestDto.getFees().get(0).getCode()))
            .body("payment_groups[0].fees[0].version", equalTo(serviceRequestDto.getFees().get(0).getVersion()))
            .body("payment_groups[0].fees[0].volume", equalTo(1))
            .body("payment_groups[0].fees[0].calculated_amount", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].net_amount", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].amount_due", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].memo_line", equalTo("RECEIPT OF FEES - Family misc private"))
            .body("payment_groups[0].fees[0].natural_account_code", equalTo("4481102174"))
            .body("payment_groups[0].fees[0].ccd_case_number", equalTo(ccdCaseNumber))
            .body("payment_groups[0].fees[0].description", equalTo("Section 8 orders (section 10(1) or (2))"))
            .body("payment_groups[0].fees[0].date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].fees[0].date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].fees[0].remission_enable", equalTo(false))
            .body("payment_groups[0].fees[0].issue_refund_add_refund_add_remission", equalTo(false))
            .body("payment_groups[0].fees[0].over_payment", equalTo(0))
            .body("payment_groups[0].fees[0].add_remission", equalTo(false));
    }

    @Test
    public void manual_cancel_service_request_with_no_reason_should_return_400() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("")
            .build();

        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo("Cancellation reason needs to be supplied for manual service request cancellation");
    }

    @Test
    public void manual_cancel_service_request_with_invalid_auth_header_should_return_403() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Manual cancellation with invalid auth header")
            .build();

        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(INVALID_USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN.value());
    }

    @Test
    public void cancel_service_request_with_nonexistent_reference_should_return_404() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Manual cancellation with non-existent reference")
            .build();

        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            "1985-1234567890", serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo("Service request not found");
    }

    @Test
    public void cancel_service_request_having_a_failed_payment() {
        // Remove this PR envt assertion after real time pba payments goes live
        Assume.assumeTrue(!testProps.baseTestUrl.contains("payment-api-pr-"));

        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        // create a service request
        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // Create a PBA payment
        UUID randomUUID = UUID.randomUUID();
        ServiceRequestPaymentDto serviceRequestPaymentDto = ServiceRequestPaymentDto.paymentDtoWith()
            .accountNumber(testProps.onHoldAccountNumber)
            .amount(BigDecimal.valueOf(263.00))
            .organisationName("TestOrg")
            .currency("GBP")
            .customerReference("123456")
            .idempotencyKey(randomUUID.toString())
            .build();

        Response serviceRequestPbaPaymentResponse = serviceRequestTestService.createPBAPaymentForAServiceRequest(
            USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestResponseDto.getServiceRequestReference(),
            serviceRequestPaymentDto);
        assertThat(serviceRequestPbaPaymentResponse.getStatusCode()).isEqualTo(PRECONDITION_FAILED.value());
        assertThat(serviceRequestPbaPaymentResponse.getBody().jsonPath().getString("status")).isEqualTo("failed");

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // Deleting the failed payment of a Cancelled SR return 409
        Response deletePaymentResponse = paymentTestService.deletePayment(USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestPbaPaymentResponse.getBody().jsonPath().getString("payment_reference"));
        assertThat(deletePaymentResponse.getStatusCode()).isEqualTo(CONFLICT.value());
    }

    @Test
    public void cancel_service_request_having_a_declined_payment() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("628.00"))
                .code("FEE0002")
                .version("9")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // Make a Telephony payment
        TelephonyCardPaymentsRequest telephonyPaymentRequest = TelephonyCardPaymentsRequest.telephonyCardPaymentsRequestWith()
            .amount(new BigDecimal("628"))
            .ccdCaseNumber(ccdCaseNumber)
            .currency(CurrencyCode.GBP)
            .caseType("DIVORCE")
            .returnURL("https://www.moneyclaims.service.gov.uk")
            .build();
        Response telephonyPaymentResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .returnUrl("https://www.moneyclaims.service.gov.uk")
            .when().createTelephonyPayment(telephonyPaymentRequest, paymentGroupReference.get())
            .then()
            .getResponse();
        assertThat(telephonyPaymentResponse.getStatusCode()).isEqualTo(CREATED.value());
        String paymentReference = telephonyPaymentResponse.getBody().jsonPath().getString("payment_reference");
        // pci-pal callback
        TelephonyCallbackDto callbackDto = TelephonyCallbackDto.telephonyCallbackWith()
            .orderReference(paymentReference)
            .orderAmount("628")
            .transactionResult("DECLINE")
            .build();
        dsl.given().s2sToken(SERVICE_TOKEN)
            .when().telephonyCallback(callbackDto)
            .then().noContent();

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // Deleting the failed payment of a Cancelled SR return 409
        Response deletePaymentResponse = paymentTestService.deletePayment(USER_TOKEN_PAYMENT, SERVICE_TOKEN, paymentReference);
        assertThat(deletePaymentResponse.getStatusCode()).isEqualTo(CONFLICT.value());
    }

    @Test
    public void auto_cancel_service_request() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // Auto cancel the service request
        Response cancelServiceRequestResponse
            = serviceRequestTestService.autoCancelServiceRequest(SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference());
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        Response getPaymentGroupResponse =
            serviceRequestTestService.getPaymentGroups(USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestDto.getCcdCaseNumber());
        assertThat(getPaymentGroupResponse.getStatusCode()).isEqualTo(HttpStatus.OK.value());

        getPaymentGroupResponse.then()
            .body("payment_groups", hasSize(1))
            .body("payment_groups[0].payment_group_reference", equalTo(serviceRequestResponseDto.getServiceRequestReference()))
            .body("payment_groups[0].date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].remissions", empty())
            .body("payment_groups[0].any_payment_disputed", equalTo(false))

            // --- Cancellation ---
            .body("payment_groups[0].service_request_status", equalTo("Cancelled"))
            .body("payment_groups[0].cancelled", equalTo(true))
            .body("payment_groups[0].cancellation_reason", equalTo("Auto-Cancelled by Service"))
            .body("payment_groups[0].cancelled_by", matchesPattern(testProps.s2sServiceName))
            .body("payment_groups[0].date_cancelled", matchesPattern(TIMESTAMP_PLUS00_00))

            // --- Fees ---
            .body("payment_groups[0].fees", hasSize(1))
            .body("payment_groups[0].fees[0].id", notNullValue())
            .body("payment_groups[0].fees[0].code", equalTo(serviceRequestDto.getFees().get(0).getCode()))
            .body("payment_groups[0].fees[0].version", equalTo(serviceRequestDto.getFees().get(0).getVersion()))
            .body("payment_groups[0].fees[0].volume", equalTo(1))
            .body("payment_groups[0].fees[0].calculated_amount", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].net_amount", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].amount_due", comparesEqualTo(serviceRequestDto.getFees().get(0).getCalculatedAmount()))
            .body("payment_groups[0].fees[0].memo_line", equalTo("RECEIPT OF FEES - Family misc private"))
            .body("payment_groups[0].fees[0].natural_account_code", equalTo("4481102174"))
            .body("payment_groups[0].fees[0].ccd_case_number", equalTo(ccdCaseNumber))
            .body("payment_groups[0].fees[0].description", equalTo("Section 8 orders (section 10(1) or (2))"))
            .body("payment_groups[0].fees[0].date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].fees[0].date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("payment_groups[0].fees[0].remission_enable", equalTo(false))
            .body("payment_groups[0].fees[0].issue_refund_add_refund_add_remission", equalTo(false))
            .body("payment_groups[0].fees[0].over_payment", equalTo(0))
            .body("payment_groups[0].fees[0].add_remission", equalTo(false));
    }

    @Test
    public void auto_cancel_service_request_with_invalid_service_token_should_return_403() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // Auto cancel the service request
        Response cancelServiceRequestResponse
            = serviceRequestTestService.autoCancelServiceRequest(SERVICE_TOKEN+"invalid",
            serviceRequestResponseDto.getServiceRequestReference());
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(FORBIDDEN.value());
    }

    @Test
    public void service_request_cancellation_for_payment_group_reference() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();;

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("628.00"))
                .code("FEE0002")
                .version("9")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupDto);
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();

        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        Response getPaymentGroupResponse =
            paymentTestService.getPaymentGroupDetails(USER_TOKEN_PAYMENT, SERVICE_TOKEN, paymentGroupReference.get());
        assertThat(getPaymentGroupResponse.getStatusCode()).isEqualTo(HttpStatus.OK.value());

        getPaymentGroupResponse.then()
            .body("payment_group_reference", equalTo(paymentGroupReference.get()))
            .body("date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("remissions", empty())
            .body("any_payment_disputed", equalTo(false))

            // --- Cancellation ---
            .body("service_request_status", equalTo("Cancelled"))
            .body("cancelled", equalTo(true))
            .body("cancellation_reason", equalTo("Test cancellation"))
            .body("cancelled_by", matchesPattern(UUID_PATTERN))
            .body("date_cancelled", matchesPattern(TIMESTAMP_PLUS00_00))

            // --- Fees ---
            .body("fees", hasSize(1))
            .body("fees[0].id", notNullValue())
            .body("fees[0].code", equalTo(paymentGroupDto.getFees().get(0).getCode()))
            .body("fees[0].version", equalTo(paymentGroupDto.getFees().get(0).getVersion()))
            .body("fees[0].volume", equalTo(1))
            .body("fees[0].calculated_amount", comparesEqualTo(paymentGroupDto.getFees().get(0).getCalculatedAmount()))
            .body("fees[0].ccd_case_number", comparesEqualTo(paymentGroupDto.getFees().get(0).getCcdCaseNumber()))
            .body("fees[0].reference", comparesEqualTo(paymentGroupDto.getFees().get(0).getReference()))
            .body("fees[0].net_amount", comparesEqualTo(paymentGroupDto.getFees().get(0).getCalculatedAmount()))
            .body("fees[0].date_created", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("fees[0].date_updated", matchesPattern(TIMESTAMP_PLUS00_00))
            .body("fees[0].remission_enable", equalTo(false))
            .body("fees[0].issue_refund_add_refund_add_remission", equalTo(false))
            .body("fees[0].over_payment", equalTo(0))
            .body("fees[0].add_remission", equalTo(false));
    }

    @Test
    public void pba_payment_for_cancelled_service_request_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        // create a service request
        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);


        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // Attempt to create a PBA payment for the cancelled service request, expecting a 409 Conflict response
        UUID randomUUID = UUID.randomUUID();
        ServiceRequestPaymentDto serviceRequestPaymentDto = ServiceRequestPaymentDto.paymentDtoWith()
            .accountNumber("PBAFUNC12345")
            .amount(BigDecimal.valueOf(263.00))
            .organisationName("TestOrg")
            .currency("GBP")
            .customerReference("123456")
            .idempotencyKey(randomUUID.toString())
            .build();

        Response serviceRequestPbaPaymentResponse = serviceRequestTestService.createPBAPaymentForAServiceRequest(
            USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestResponseDto.getServiceRequestReference(),
            serviceRequestPaymentDto);
        assertThat(serviceRequestPbaPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(serviceRequestPbaPaymentResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void cancel_service_request_having_a_pba_payment_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        // create a service request
        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // Create a PBA payment
        UUID randomUUID = UUID.randomUUID();
        ServiceRequestPaymentDto serviceRequestPaymentDto = ServiceRequestPaymentDto.paymentDtoWith()
            .accountNumber("PBAFUNC12345")
            .amount(BigDecimal.valueOf(263.00))
            .organisationName("TestOrg")
            .currency("GBP")
            .customerReference("123456")
            .idempotencyKey(randomUUID.toString())
            .build();

        Response serviceRequestPbaPaymentResponse = serviceRequestTestService.createPBAPaymentForAServiceRequest(
            USER_TOKEN_PAYMENT, SERVICE_TOKEN, serviceRequestResponseDto.getServiceRequestReference(),
            serviceRequestPaymentDto);
        assertThat(serviceRequestPbaPaymentResponse.getStatusCode()).isEqualTo(CREATED.value());
        paymentReference = serviceRequestPbaPaymentResponse.getBody().jsonPath().getString("payment_reference");

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo(String.format("Service request has a successful payment %s", paymentReference));
    }

    @Test
    public void card_payment_for_cancelled_service_request_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        // create a service request
        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // try to make a Card payment for the cancelled service request, should return 409
        OnlineCardPaymentRequest onlineCardPaymentRequest = OnlineCardPaymentRequest.onlineCardPaymentRequestWith()
            .amount(new BigDecimal("263.00"))
            .currency(CurrencyCode.GBP)
            .language("en")
            .returnUrl("http://localhost.hmcts.net")
            .build();
        Response serviceRequestCardPaymentResponse =
            serviceRequestTestService.createAnOnlineCardPaymentForAServiceRequest(USER_TOKEN_PAYMENT,
                SERVICE_TOKEN, serviceRequestResponseDto.getServiceRequestReference(), onlineCardPaymentRequest);
        assertThat(serviceRequestCardPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(serviceRequestCardPaymentResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void cancel_service_request_having_a_card_payment_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        // create a service request
        ServiceRequestDto serviceRequestDto = ServiceRequestDto.serviceRequestDtoWith()
            .hmctsOrgId("ABA5")
            .ccdCaseNumber(ccdCaseNumber)
            .caseReference("EUROPA-1234")
            .casePaymentRequest(getCasePaymentRequest())
            .callBackUrl("http://callback.hmcts.net")
            .fees(Arrays.asList(ServiceRequestFeeDto.feeDtoWith()
                .calculatedAmount(BigDecimal.valueOf(263.00))
                .code("FEE0336")
                .version("1")
                .build()))
            .build();

        Response createServiceRequestResponse
            = serviceRequestTestService.createServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestDto);
        assertThat(createServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        ServiceRequestResponseDto serviceRequestResponseDto = createServiceRequestResponse.getBody().as(ServiceRequestResponseDto.class);
        assertThat(serviceRequestResponseDto.getServiceRequestReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);

        // Make a Card payment
        OnlineCardPaymentRequest onlineCardPaymentRequest = OnlineCardPaymentRequest.onlineCardPaymentRequestWith()
            .amount(new BigDecimal("263.00"))
            .currency(CurrencyCode.GBP)
            .language("en")
            .returnUrl("http://localhost.hmcts.net")
            .build();
        Response serviceRequestCardPaymentResponse =
            serviceRequestTestService.createAnOnlineCardPaymentForAServiceRequest(USER_TOKEN_PAYMENT,
                SERVICE_TOKEN, serviceRequestResponseDto.getServiceRequestReference(), onlineCardPaymentRequest);
        assertThat(serviceRequestCardPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        paymentReference = serviceRequestCardPaymentResponse.getBody().jsonPath().getString("payment_reference");

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            serviceRequestResponseDto.getServiceRequestReference(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo(String.format("Service request has a created payment %s", paymentReference));
    }

    @Test
    public void telephony_payment_for_cancelled_service_request_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("628.00"))
                .code("FEE0002")
                .version("9")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // try to make a Telephony payment for the cancelled service request, should return 409
        TelephonyCardPaymentsRequest telephonyPaymentRequest = TelephonyCardPaymentsRequest.telephonyCardPaymentsRequestWith()
            .amount(new BigDecimal("628"))
            .ccdCaseNumber(ccdCaseNumber)
            .currency(CurrencyCode.GBP)
            .caseType("DIVORCE")
            .returnURL("https://www.moneyclaims.service.gov.uk")
            .build();
        Response telephonyPaymentResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .returnUrl("https://www.moneyclaims.service.gov.uk")
            .when().createTelephonyPayment(telephonyPaymentRequest, paymentGroupReference.get())
            .then()
                .getResponse();
        assertThat(telephonyPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(telephonyPaymentResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void cancel_service_request_having_a_telephony_payment_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("628.00"))
                .code("FEE0002")
                .version("9")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // Make a Telephony payment
        TelephonyCardPaymentsRequest telephonyPaymentRequest = TelephonyCardPaymentsRequest.telephonyCardPaymentsRequestWith()
            .amount(new BigDecimal("628"))
            .ccdCaseNumber(ccdCaseNumber)
            .currency(CurrencyCode.GBP)
            .caseType("DIVORCE")
            .returnURL("https://www.moneyclaims.service.gov.uk")
            .build();
        Response telephonyPaymentResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .returnUrl("https://www.moneyclaims.service.gov.uk")
            .when().createTelephonyPayment(telephonyPaymentRequest, paymentGroupReference.get())
            .then()
            .getResponse();
        assertThat(telephonyPaymentResponse.getStatusCode()).isEqualTo(CREATED.value());
        paymentReference = telephonyPaymentResponse.getBody().jsonPath().getString("payment_reference");

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo(String.format("Service request has a created payment %s", paymentReference));
    }

    @Test
    public void bulkscan_payment_for_cancelled_service_request_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // try to make a BulkScan payment for the cancelled service request, should return 409
        String paymentMethod = "CHEQUE";
        String dcn = "6600000000001" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        // create bulkscan payment record 250.00
        String bankgiroCreditSlipNumber = "256674";
        BulkScanPayment bulkScanPayment = BulkScanPayment.createPaymentRequestWith()
            .amount(new BigDecimal("250"))
            .bankGiroCreditSlipNumber(Integer.valueOf(bankgiroCreditSlipNumber))
            .bankedDate("2026-10-28")
            .currency("GBP")
            .dcnReference(dcn)
            .method("Cheque")
            .build();
        paymentTestService.createBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayment, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        // Complete a Bulk scan payment
        BulkScanPayments bulkScanPayments = BulkScanPayments.createBSPaymentRequestWith()
            .ccdCaseNumber(ccdCaseNumber)
            .documentControlNumbers(new String[]{dcn})
            .isExceptionRecord(false)
            .responsibleServiceId("AA08")
            .build();
        paymentTestService.completeBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayments, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        BulkScanPaymentRequestStrategic bulkScanPaymentRequestStrategic = BulkScanPaymentRequestStrategic.createBulkScanPaymentStrategicWith()
            .amount(new BigDecimal("250"))
            .caseType("GrantOfRepresentation")
            .externalProvider("exela")
            .currency(CurrencyCode.GBP)
            .documentControlNumber(dcn)
            .ccdCaseNumber(ccdCaseNumber)
            .paymentChannel(PaymentChannel.paymentChannelWith().name("bulk scan").description("Bulk Scan Payment").build())
            .payerName("CCD User1")
            .bankedDate(DateTime.now().toString())
            .paymentMethod(PaymentMethodType.valueOf(paymentMethod))
            .paymentStatus(PaymentStatus.SUCCESS)
            .giroSlipNo(bankgiroCreditSlipNumber)
            .paymentAllocationDTO(PaymentAllocationDto.paymentAllocationDtoWith()
                .allocationStatus("Allocated")
                .paymentAllocationStatus(PaymentAllocationStatus.paymentAllocationStatusWith()
                    .name("Allocated")
                    .description("")
                    .build())
                .paymentGroupReference(paymentGroupReference.get())
                .build())
            .build();

        Response bulkScanPaymentResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().createBulkScanPaymentStrategic(bulkScanPaymentRequestStrategic, paymentGroupReference.get())
            .then()
                .getResponse();

        assertThat(bulkScanPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(bulkScanPaymentResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void cancel_service_request_having_a_allocated_bulkscan_payment_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // Make a BulkScan payment
        String paymentMethod = "CHEQUE";
        String dcn = "6600000000001" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        // create bulkscan payment record 250.00
        String bankgiroCreditSlipNumber = "256674";
        BulkScanPayment bulkScanPayment = BulkScanPayment.createPaymentRequestWith()
            .amount(new BigDecimal("250"))
            .bankGiroCreditSlipNumber(Integer.valueOf(bankgiroCreditSlipNumber))
            .bankedDate("2026-10-28")
            .currency("GBP")
            .dcnReference(dcn)
            .method("Cheque")
            .build();
        paymentTestService.createBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayment, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        // Complete a Bulk scan payment
        BulkScanPayments bulkScanPayments = BulkScanPayments.createBSPaymentRequestWith()
            .ccdCaseNumber(ccdCaseNumber)
            .documentControlNumbers(new String[]{dcn})
            .isExceptionRecord(false)
            .responsibleServiceId("AA08")
            .build();
        paymentTestService.completeBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayments, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        BulkScanPaymentRequestStrategic bulkScanPaymentRequestStrategic = BulkScanPaymentRequestStrategic.createBulkScanPaymentStrategicWith()
            .amount(new BigDecimal("250"))
            .caseType("GrantOfRepresentation")
            .externalProvider("exela")
            .currency(CurrencyCode.GBP)
            .documentControlNumber(dcn)
            .ccdCaseNumber(ccdCaseNumber)
            .paymentChannel(PaymentChannel.paymentChannelWith().name("bulk scan").description("Bulk Scan Payment").build())
            .payerName("CCD User1")
            .bankedDate(DateTime.now().toString())
            .paymentMethod(PaymentMethodType.valueOf(paymentMethod))
            .paymentStatus(PaymentStatus.SUCCESS)
            .giroSlipNo(bankgiroCreditSlipNumber)
            .paymentAllocationDTO(PaymentAllocationDto.paymentAllocationDtoWith()
                .allocationStatus("Allocated")
                .paymentAllocationStatus(PaymentAllocationStatus.paymentAllocationStatusWith()
                    .name("Allocated")
                    .description("")
                    .build())
                .paymentGroupReference(paymentGroupReference.get())
                .build())
            .build();

        Response bulkScanPaymentResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().createBulkScanPaymentStrategic(bulkScanPaymentRequestStrategic, paymentGroupReference.get())
            .then()
            .getResponse();
        assertThat(bulkScanPaymentResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED.value());
        paymentReference = bulkScanPaymentResponse.getBody().jsonPath().getString("reference");

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo(String.format("Service request has a successful payment %s", paymentReference));
    }

    @Test
    public void cancel_service_request_of_a_case_with_unallocated_bulkscan_payment_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // Create Unallocated BulkScan payment
        String paymentMethod = "CHEQUE";
        String dcn = "6600000000001" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);

        // create bulkscan payment record 250.00
        String bankgiroCreditSlipNumber = "256674";
        BulkScanPayment bulkScanPayment = BulkScanPayment.createPaymentRequestWith()
            .amount(new BigDecimal("250"))
            .bankGiroCreditSlipNumber(Integer.valueOf(bankgiroCreditSlipNumber))
            .bankedDate("2026-10-28")
            .currency("GBP")
            .dcnReference(dcn)
            .method("Cheque")
            .build();
        paymentTestService.createBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayment, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        // Complete a Bulk scan payment
        BulkScanPayments bulkScanPayments = BulkScanPayments.createBSPaymentRequestWith()
            .ccdCaseNumber(ccdCaseNumber)
            .documentControlNumbers(new String[]{dcn})
            .isExceptionRecord(false)
            .responsibleServiceId("AA08")
            .build();
        paymentTestService.completeBulkScanPayment(
            SERVICE_TOKEN,
            bulkScanPayments, testProps.bulkScanUrl).then().statusCode(CREATED.value());

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo("Case has an unallocated bulk scan payment");
    }

    @Test
    public void upfront_remission_for_cancelled_service_request_should_return_409() throws Exception {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();

        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        AtomicReference<Integer> feeId = new AtomicReference<>();
        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
                FeeDto feeDto = paymentGroupFeeDto.getFees().get(0);
                feeId.set(feeDto.getId());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        // create retrospective remission for the cancelled service request, should return 409
        RemissionRequest remissionRequest = RemissionRequest.createRemissionRequestWith()
            .beneficiaryName("A partial remission")
            .ccdCaseNumber(ccdCaseNumber)
            .hwfAmount(new BigDecimal("50"))
            .hwfReference("HR1111")
            .caseType("GrantOfRepresentation")
            .fee(paymentGroupDto.getFees().getFirst())
            .build();

        // though it says retro remission, but the paybubble is using this endpoint to create upfront remission,
        // so we are using the same endpoint to create upfront remission for the cancelled service request
        Response retroRemissionCreateResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().createRetrospectiveRemission(remissionRequest, paymentGroupReference.get(), feeId.get())
            .then()
            .getResponse();

        assertThat(retroRemissionCreateResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(retroRemissionCreateResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void retro_remission_for_cancelled_service_request_should_return_409() throws Exception {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();
        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        AtomicReference<Integer> feeId = new AtomicReference<>();
        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
                FeeDto feeDto = paymentGroupFeeDto.getFees().get(0);
                feeId.set(feeDto.getId());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        RetroRemissionRequest retroRemissionRequest = RetroRemissionRequest.createRetroRemissionRequestWith()
            .hwfAmount(new BigDecimal("100"))
            .hwfReference("HWF-A1B-23C")
            .build();

        Response retroRemissionCreateResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().createRetrospectiveRemissionForRefund(retroRemissionRequest, paymentGroupReference.get(), feeId.get())
            .then()
            .getResponse();

        assertThat(retroRemissionCreateResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(retroRemissionCreateResponse.getBody().asString()).isEqualTo("Service request cancelled");
    }

    @Test
    public void cancel_service_request_having_a_remission_should_return_409() {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();
        PaymentGroupDto paymentGroupFeeDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create upfront remission
        RemissionRequest remissionRequest = RemissionRequest.createRemissionRequestWith()
            .beneficiaryName("A partial remission")
            .caseType("GrantOfRepresentation")
            .ccdCaseNumber(ccdCaseNumber)
            .fee(paymentGroupFeeDto.getFees().getFirst())
            .hwfAmount(new BigDecimal("50"))
            .hwfReference("HR1111")
            .build();

        Response upfrontRemissionCreateResponse = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().createUpfrontRemission(remissionRequest)
            .then()
            .getResponse();

        assertThat(upfrontRemissionCreateResponse.getStatusCode()).isEqualTo(CREATED.value());
        paymentGroupReference.set(upfrontRemissionCreateResponse.getBody().jsonPath().getString("payment_group_reference"));

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(cancelServiceRequestResponse.getBody().asString()).isEqualTo("Service request has a remission");
    }

    @Test
    public void add_new_fee_to_cancelled_service_request_should_return_409() throws Exception {
        String ccdCaseNumber = "11116464" + RandomUtils.nextInt(CCD_EIGHT_DIGIT_LOWER, CCD_EIGHT_DIGIT_UPPER);
        AtomicReference<String> paymentGroupReference =  new AtomicReference<>();
        PaymentGroupDto paymentGroupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("526.00"))
                .code("FEE0219")
                .version("8")
                .reference("testRef")
                .volume(1)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        // create a payment group
        dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeeAndPaymentGroup(paymentGroupDto)
            .then().gotCreated(PaymentGroupDto.class, paymentGroupFeeDto -> {
                assertThat(paymentGroupFeeDto).isNotNull();
                assertThat(paymentGroupFeeDto.getPaymentGroupReference()).matches(SERVICE_REQUEST_REGEX_PATTERN);
                assertThat(paymentGroupFeeDto.getFees().getFirst()).isEqualToComparingOnlyGivenFields(paymentGroupFeeDto.getFees().get(0));
                paymentGroupReference.set(paymentGroupFeeDto.getPaymentGroupReference());
            });

        // cancel the service request
        ServiceRequestCancelDto serviceRequestCancelDto = ServiceRequestCancelDto.cancelDtoWith()
            .reason("Test cancellation")
            .build();
        Response cancelServiceRequestResponse
            = serviceRequestTestService.manualCancelServiceRequest(USER_TOKEN_PAYMENT, SERVICE_TOKEN,
            paymentGroupReference.get(), serviceRequestCancelDto);
        assertThat(cancelServiceRequestResponse.getStatusCode()).isEqualTo(NO_CONTENT.value());

        //Test add new Fee to payment group
        PaymentGroupDto groupDto = PaymentGroupDto.paymentGroupDtoWith()
            .fees(Arrays.asList(FeeDto.feeDtoWith()
                .calculatedAmount(new BigDecimal("250.00"))
                .code("FEE3232")
                .version("1")
                .reference("testRef")
                .volume(2)
                .ccdCaseNumber(ccdCaseNumber)
                .build())).build();

        Response response = dsl.given().userToken(USER_TOKEN_PAYMENT)
            .s2sToken(SERVICE_TOKEN)
            .when().addNewFeetoExistingPaymentGroup(groupDto, paymentGroupReference.get())
            .then()
                .getResponse();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(response.getBody().asString()).isEqualTo("Service request cancelled");
    }

    private CasePaymentRequest getCasePaymentRequest() {
        CasePaymentRequest casePaymentRequest = CasePaymentRequest.casePaymentRequestWith()
            .action("action")
            .responsibleParty("party")
            .build();

        return casePaymentRequest;
    }

    @After
    public void deletePayment() {
        if (paymentReference != null) {
            // delete payment record
            paymentTestService.deletePayment(USER_TOKEN_PAYMENT, SERVICE_TOKEN, paymentReference).then().statusCode(NO_CONTENT.value());
        }
    }

    @AfterClass
    public static void tearDown() {
        if (!userEmails.isEmpty()) {
            // delete idam test user
            userEmails.forEach(IdamService::deleteUser);
        }
    }

}
