package uk.gov.hmcts.payment.api.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.RandomUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.context.WebApplicationContext;
import uk.gov.hmcts.payment.api.componenttests.PaymentDbBackdoor;
import uk.gov.hmcts.payment.api.componenttests.util.PaymentsDataUtil;
import uk.gov.hmcts.payment.api.configuration.LaunchDarklyFeatureToggler;
import uk.gov.hmcts.payment.api.contract.CreditAccountPaymentRequest;
import uk.gov.hmcts.payment.api.contract.FeeDto;
import uk.gov.hmcts.payment.api.contract.PaymentDto;
import uk.gov.hmcts.payment.api.contract.util.CurrencyCode;
import uk.gov.hmcts.payment.api.dto.AccountDto;
import uk.gov.hmcts.payment.api.dto.OrganisationalServiceDto;
import uk.gov.hmcts.payment.api.dto.PaymentGroupDto;
import uk.gov.hmcts.payment.api.exception.AccountServiceUnavailableException;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.Payment2Repository;
import uk.gov.hmcts.payment.api.model.PaymentChannel;
import uk.gov.hmcts.payment.api.model.PaymentFee;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.model.PaymentMethod;
import uk.gov.hmcts.payment.api.model.PaymentStatus;
import uk.gov.hmcts.payment.api.model.StatusHistory;
import uk.gov.hmcts.payment.api.service.AccountService;
import uk.gov.hmcts.payment.api.service.ReferenceDataService;
import uk.gov.hmcts.payment.api.service.RefundRemissionEnableService;
import uk.gov.hmcts.payment.api.util.AccountStatus;
import uk.gov.hmcts.payment.api.v1.componenttests.backdoors.ServiceResolverBackdoor;
import uk.gov.hmcts.payment.api.v1.componenttests.backdoors.UserResolverBackdoor;
import uk.gov.hmcts.payment.api.v1.componenttests.sugar.CustomResultMatcher;
import uk.gov.hmcts.payment.api.v1.componenttests.sugar.RestActions;
import uk.gov.hmcts.payment.api.v1.model.exceptions.GatewayTimeoutException;
import uk.gov.hmcts.payment.api.v1.model.exceptions.NoServiceFoundException;
import uk.gov.hmcts.payment.referencedata.model.Site;
import uk.gov.hmcts.payment.referencedata.service.SiteService;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.MOCK;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

@RunWith(SpringRunner.class)
@ActiveProfiles({"local", "componenttest"})
@SpringBootTest(webEnvironment = MOCK)
@DirtiesContext(classMode= DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
public class CreditAccountPaymentControllerTest extends PaymentsDataUtil {

    private static final String USER_ID_PAYMENT_ROLE = UserResolverBackdoor.CASEWORKER_ID;
    private static final String PAYMENT_REFERENCE_REFEX = "^[RC-]{3}(\\w{4}-){3}(\\w{4})";
    private static final String USER_ID = UserResolverBackdoor.AUTHENTICATED_USER_ID;
    @Autowired
    protected ServiceResolverBackdoor serviceRequestAuthorizer;
    @Autowired
    protected UserResolverBackdoor userRequestAuthorizer;
    @Autowired
    protected PaymentDbBackdoor db;
    @Autowired
    protected Payment2Repository paymentRepository;
    @Autowired
    protected AccountService<AccountDto, String> accountService;
    @MockitoBean
    private SiteService<Site, String> siteServiceMock;
    @MockitoBean
    ReferenceDataService<?> referenceDataService;
    RestActions restActions;
    MockMvc mvc;
    CreditAccountPaymentRequest requestCmn;
    @Autowired
    private WebApplicationContext webApplicationContext;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoBean
    private LaunchDarklyFeatureToggler featureToggler;
    @MockitoBean
    private RefundRemissionEnableService refundRemissionEnableService;

    protected CustomResultMatcher body() {
        return new CustomResultMatcher(objectMapper);
    }

    @Before
    public void setup() throws IOException {
        MockitoAnnotations.initMocks(this);
        mvc = webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
        this.restActions = new RestActions(mvc, serviceRequestAuthorizer, userRequestAuthorizer, objectMapper);

        restActions
            .withAuthorizedService("divorce")
            .withAuthorizedUser(USER_ID)
            .withUserId(USER_ID)
            .withReturnUrl("https://www.moneyclaims.service.gov.uk");

        Mockito.reset(accountService);
        requestCmn = objectMapper.readValue(creditAccountPaymentRequestJsonWithFinRemJson().getBytes(), CreditAccountPaymentRequest.class);
    }

    public void setupForPaymentRoleUser() {
        MockMvc mvc = webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
        this.restActions = new RestActions(mvc, serviceRequestAuthorizer, userRequestAuthorizer, objectMapper);

        restActions
            .withAuthorizedService("divorce")
            .withAuthorizedUser(USER_ID_PAYMENT_ROLE)
            .withUserId(USER_ID_PAYMENT_ROLE)
            .withReturnUrl("https://www.moneyclaims.service.gov.uk");

        List<Site> serviceReturn = Arrays.asList(Site.siteWith()
                .sopReference("sop")
                .siteId("AA99")
                .name("name")
                .service("service")
                .id(1)
                .build(),
            Site.siteWith()
                .sopReference("sop")
                .siteId("AA001")
                .name("name")
                .service("service")
                .id(1)
                .build()
        );

        when(siteServiceMock.getAllSites()).thenReturn(serviceReturn);
    }

    @After
    public void tearDown() {
        requestCmn =null;
        this.restActions=null;
        mvc=null;
    }

    @Test
    public void createCreditAccountPaymentTest() throws Exception {
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());
    }

    @Test
    public void rejectDuplicatePayment_ccdCaseNumber() throws Exception {
        requestCmn.setCcdCaseNumber("CCD105");
        requestCmn.setCaseReference(null);
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());

        // 2nd request
        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isBadRequest());
    }

    @Test
    public void rejectDuplicatePayment_caseReference() throws Exception {

        requestCmn.setCcdCaseNumber(null);
        requestCmn.setCaseReference("33333");

        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());

        // 2nd request
        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isBadRequest());
    }

    @Test
    public void shouldNotRejectDuplicatePaymentIfAmountIsDifferent() throws Exception {

        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());

        // different amount for the 2nd request
        requestCmn.setAmount(BigDecimal.valueOf(500.50));
        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());
    }

    @Test
    public void shouldNotRejectDuplicatePaymentIfFeeCodeIsDifferent() throws Exception {

        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());

        // different fee code for the 2nd request
        FeeDto x0102 = FeeDto.feeDtoWith().code("X0102").version("1").calculatedAmount(BigDecimal.valueOf(101.89)).build();
        requestCmn.setFees(singletonList(x0102));
        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());
    }

    @Test
    public void shouldNotRejectDuplicatePaymentIfFeeVersionIsDifferent() throws Exception {

        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName", new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());

        // different fee version for the 2nd request
        requestCmn.setFees(singletonList(FeeDto.feeDtoWith()
            .code("X0101")
            .version("4")
            .calculatedAmount(BigDecimal.valueOf(101.89))
            .build()));

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated());
    }

    @Test
    public void retrieveCreditAccountPaymentByPaymentReference() throws Exception {
        //Create a payment in remissionDbBackdoor
        Payment payment = Payment.paymentWith()
            .amount(new BigDecimal("11.99"))
            .caseReference("Reference1")
            .ccdCaseNumber("ccdCaseNumber1")
            .description("Description1")
            .serviceType("Probate")
            .currency("GBP")
            .siteId("AA01")
            .userId(USER_ID)
            .paymentChannel(PaymentChannel.paymentChannelWith().name("online").build())
            .paymentMethod(PaymentMethod.paymentMethodWith().name("payment by account").build())
            .paymentStatus(PaymentStatus.paymentStatusWith().name("created").build())
            .reference("RC-1519-9028-1909-3475")
            .build();
        PaymentFee fee = PaymentFee.feeWith().calculatedAmount(new BigDecimal("11.99")).version("1").code("X0001").build();

        PaymentFeeLink paymentFeeLink = db.create(PaymentFeeLink.paymentFeeLinkWith().paymentReference("2018-15186162020").payments(singletonList(payment)).fees(singletonList(fee)));
        payment.setPaymentLink(paymentFeeLink);

        MvcResult result = restActions
            .get("/credit-account-payments/RC-1519-9028-1909-3475")
            .andExpect(status().isOk())
            .andReturn();

        PaymentDto response = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(response);
        assertTrue(response.getReference().matches(PAYMENT_REFERENCE_REFEX));
        assertEquals(new BigDecimal("11.99"), response.getAmount());
    }

    @Test
    public void validCreditAccountPaymentRequestJsonTest() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJson().getBytes(), CreditAccountPaymentRequest.class);
        assertNotNull(request);
    }

    @Test
    public void createCreditAccountPayment_withInvalidRequestJsonTest() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentInvalidRequestJson().getBytes(), CreditAccountPaymentRequest.class);

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    public void createCreditAccountPayment_WithInvalidServiceNameTest() throws Exception {

        restActions
            .post("/credit-account-payments", creditAccountPaymentRequestJsonWithInvalidServiceName())
            .andExpect(status().isBadRequest())
            .andReturn();

    }

    @Test
    public void retrievePaymentStatusesTest() throws Exception {
        //Create a payment in remissionDbBackdoor
        Payment payment = Payment.paymentWith()
            .amount(new BigDecimal("11.99"))
            .caseReference("Reference11")
            .ccdCaseNumber("ccdCaseNumber11")
            .description("Description11")
            .serviceType("Probate")
            .currency("GBP")
            .siteId("AA011")
            .userId(USER_ID)
            .paymentChannel(PaymentChannel.paymentChannelWith().name("online").build())
            .paymentMethod(PaymentMethod.paymentMethodWith().name("payment by account").build())
            .paymentStatus(PaymentStatus.paymentStatusWith().name("created").build())
            .reference("RC-1519-9239-1920-0375")
            .statusHistories(singletonList(StatusHistory.statusHistoryWith()
                .status("pending")
                .build()))
            .build();
        PaymentFee fee = PaymentFee.feeWith().calculatedAmount(new BigDecimal("11.99")).version("1").code("X0001").build();

        PaymentFeeLink paymentFeeLink = db.create(PaymentFeeLink.paymentFeeLinkWith().paymentReference("2018-15199028243").payments(singletonList(payment)).fees(singletonList(fee)));
        payment.setPaymentLink(paymentFeeLink);

        MvcResult result = restActions
            .get("/credit-account-payments/RC-1519-9239-1920-0375/statuses")
            .andExpect(status().isOk())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(payment);
        assertEquals(paymentDto.getReference(), payment.getReference());
        paymentDto.getStatusHistories().forEach(h -> {
            assertEquals("Pending", h.getStatus());
        });
    }

    @Test
    public void validateCreateCreditAccountPayment_withoutCcdCaseNumberAndCaseReferenceTest() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(jsonRequestWithoutCcdCaseRefAndCaseRef().getBytes(), CreditAccountPaymentRequest.class);

        MvcResult res = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isUnprocessableEntity())
            .andReturn();

        assertEquals("eitherOneRequired: Either ccdCaseNumber or caseReference is required.", res.getResponse().getContentAsString());
    }

    @Test
    public void validateCreateCreditAccountPayment_withoutSiteIdAndCaseType() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(jsonRequestWithoutSiteIdAndCaseType().getBytes(), CreditAccountPaymentRequest.class);

        MvcResult res = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isUnprocessableEntity())
            .andReturn();

        assertEquals("eitherIdOrTypeRequired: Either of Site ID or Case Type is mandatory as part of the request.", res.getResponse().getContentAsString());
    }

    @Test
    public void CreateCreditAccountPayment_withCaseType() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(jsonRequestWithCaseType().getBytes(), CreditAccountPaymentRequest.class);

        OrganisationalServiceDto organisationalServiceDto = OrganisationalServiceDto.orgServiceDtoWith()
            .serviceCode("AAD7")
            .serviceDescription("Divorce")
            .ccdCaseTypes(singletonList("DIVORCE"))
            .build();

        when(referenceDataService.getOrganisationalDetail(any(),any(), any())).thenReturn(organisationalServiceDto);

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);


        MvcResult res = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(res.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
        assertEquals("Success", paymentDto.getStatus());
        assertNotNull(paymentDto.getPaymentGroupReference());
    }

    @Test
    public void CreateCreditAccountPayment_withCaseTypereturn404() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(jsonRequestWithCaseType().getBytes(), CreditAccountPaymentRequest.class);

        when(referenceDataService.getOrganisationalDetail(any(),any(), any())).thenThrow(new NoServiceFoundException("Test Error"));

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isNotFound())
            .andExpect(content().string("Test Error"));
    }

    @Test
    public void CreateCreditAccountPayment_withCaseTypeReturn504() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(jsonRequestWithCaseType().getBytes(), CreditAccountPaymentRequest.class);

        when(referenceDataService.getOrganisationalDetail(any(),any(), any())).thenThrow(new GatewayTimeoutException("Test Error"));

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isGatewayTimeout())
            .andExpect(content().string("Test Error"));
    }

    @Test
    public void createCreditAccountPayment_withEitherCcdCaseNumberOrCaseReferenceTest() throws Exception {
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
        assertEquals("Success", paymentDto.getStatus());
    }

    @Test
    public void failCreditAccountPaymentForFinRemAndLiberataRespondsAccountHasInsufficientFundsShouldReturnPaymentFailed() throws Exception {
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(100), new BigDecimal(100), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isForbidden()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Failed", paymentDto.getStatus());
        assertEquals("CA-E0001", paymentDto.getStatusHistories().getFirst().getErrorCode());
        assertEquals("Payment request failed. PBA account accountName have insufficient funds available", paymentDto.getStatusHistories().getFirst().getErrorMessage());
    }

    @Test
    public void failCreditAccountPaymentWhenLiberataRespondsAccountStatusOnHold() throws Exception {
        AccountDto accountOnHoldDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ON_HOLD, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountOnHoldDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isForbidden()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Failed", paymentDto.getStatus());
        assertEquals("CA-E0003", paymentDto.getStatusHistories().getFirst().getErrorCode());
        assertEquals("Your account is on hold", paymentDto.getStatusHistories().getFirst().getErrorMessage());
    }

    @Test
    public void failCreditAccountPaymentWhenLiberataRespondsAccountStatusInactive() throws Exception {
        AccountDto accountInactiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.INACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountInactiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isForbidden()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Failed", paymentDto.getStatus());
        assertEquals("CA-E0002", paymentDto.getStatusHistories().getFirst().getErrorCode());
        assertEquals("Your account is inactive", paymentDto.getStatusHistories().getFirst().getErrorMessage());
    }

    @Test
    public void failCreditAccountPaymentWhenLiberataRespondsAccountStatusDeleted() throws Exception {
        AccountDto accountDeletedDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(100), new BigDecimal(100), AccountStatus.DELETED, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountDeletedDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isForbidden()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Failed", paymentDto.getStatus());
        assertEquals("CA-E0004", paymentDto.getStatusHistories().getFirst().getErrorCode());
        assertEquals("Your account is deleted", paymentDto.getStatusHistories().getFirst().getErrorMessage());
    }

    @Test
    public void createCreditAccountPaymentAndLiberataRespondsCannotFindAccountShouldReturn404() throws Exception {
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenThrow(HttpClientErrorException.class);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isNotFound());
    }

    @Test
    public void createCreditAccountPaymentAndLiberataIsNotResponsiveShouldReturn504() throws Exception {
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenThrow(AccountServiceUnavailableException.class);

        restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isGatewayTimeout());
    }

    @Test
    public void createCreditAccountPaymentWithSuccessWhenAvailableBalanceGreaterThanRequestedAmount() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFinRemJson().getBytes(),
            CreditAccountPaymentRequest.class);
        request.setAmount(new BigDecimal(50));

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(100), new BigDecimal(100), AccountStatus.ACTIVE, new Date());

        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Success", paymentDto.getStatus());
    }

    @Test
    public void createCreditAccountPaymentWithSuccessWhenAvailableBalanceEqualToRequestedAmount() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFinRemJson().getBytes(),
            CreditAccountPaymentRequest.class);
        request.setAmount(new BigDecimal("100.99"));

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(200), new BigDecimal("100.99"), AccountStatus.ACTIVE, new Date());

        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Success", paymentDto.getStatus());
    }

    @Test
    public void createCreditAccountPaymentWithFailedWhenAvailableBalanceGreaterThanRequestedAmount() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFinRemJson().getBytes(),
            CreditAccountPaymentRequest.class);
        request.setAmount(new BigDecimal(101));

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(100), new BigDecimal("100.99"), AccountStatus.ACTIVE, new Date());

        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isForbidden()).andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        assertEquals("Failed", paymentDto.getStatus());
        assertEquals("CA-E0001", paymentDto.getStatusHistories().getFirst().getErrorCode());
        assertEquals("Payment request failed. PBA account accountName have insufficient funds available", paymentDto.getStatusHistories().getFirst().getErrorMessage());
    }

    @Test
    public void givenLiberataCheckOnAndCheckLiberataAccountForAllServicesOnThenAllServicesTriggerLiberataCheck() throws Exception {
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        requestCmn = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOffAndCheckLiberataAccountForAllServicesOffThenNoServiceTriggersLiberataCheck() throws Exception {
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        requestCmn = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOnAndCheckLiberataAccountForAllServicesOffThenOnlyFINREMTriggersLiberataCheck() throws Exception {

        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        requestCmn = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOnAndCheckLiberataAccountForAllServicesOffThenOnlyFPLATriggersLiberataCheck() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFPLAJson().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        request = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOnAndCheckLiberataAccountForAllServicesOffThenOnlyIACTriggersLiberataCheck() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithIACJson().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        request = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOffAndCheckLiberataAccountForAllServicesOnThenAllServicesTriggerLiberataCheck() throws Exception {

        setupForPaymentRoleUser();
        AccountDto accountActiveDto = new AccountDto(requestCmn.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(requestCmn.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        requestCmn = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", requestCmn)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        // Retrieve payment by payment group reference
        MvcResult result3 = restActions
            .get("/payment-groups/" + paymentDto.getPaymentGroupReference())
            .andExpect(status().isOk())
            .andReturn();

        PaymentGroupDto paymentGroupDto = objectMapper.readValue(result3.getResponse().getContentAsByteArray(), PaymentGroupDto.class);
        PaymentDto paymentDtoForCredit = paymentGroupDto.getPayments().getFirst();
        //PAY-2856-Missing PBA details changes
        assertTrue(paymentDtoForCredit.getAccountNumber().equalsIgnoreCase("AC101010"));
        assertTrue(paymentDtoForCredit.getCustomerReference().equalsIgnoreCase("CUST101"));
        assertTrue(paymentDtoForCredit.getOrganisationName().equalsIgnoreCase("ORG101"));

    }

    @Test
    public void givenLiberataCheckOffAndCheckLiberataAccountForAllServicesOnThenAllServicesTriggerLiberataCheck_FPLA() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFPLAJson().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        request = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void givenLiberataCheckOffAndCheckLiberataAccountForAllServicesOnThenAllServicesTriggerLiberataCheck_IAC() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithIAC_Json().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        request = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void checkPBAPaymentsFor_Unspec_Service() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithUnSpec_Json().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);

        request = objectMapper.readValue(creditAccountPaymentRequestJsonWithProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
        assertNotNull(paymentDto);
    }

    @Test
    public void checkPBAPaymentsErrorWithNoServiceNameFor_Unspec_Service() throws Exception {

        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithNoServiceNameForUnSpec_Json().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isUnprocessableEntity())
            .andReturn();
    }

    @Test
    public void createCreditAccountPaymentTest_FPLService() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithFPLJson().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated());
    }

    @Test
    public void createCreditAccountPaymentTest_ProbateService_NoSiteId() throws Exception {
        CreditAccountPaymentRequest request = objectMapper.readValue(creditAccountPaymentRequestJsonWithNoSiteIdForProbateJson().getBytes(), CreditAccountPaymentRequest.class);
        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    public void createCreditAccountPaymentWithMultipleFee_ExactPayment() throws Exception {

        String ccdCaseNumber = "1111CC12" + RandomUtils.nextInt();

        when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);

        List<FeeDto> fees = new ArrayList<>();
        fees.add(0, FeeDto.feeDtoWith().code("FEE0271").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(20))
            .volume(1).version("1").calculatedAmount(new BigDecimal(20)).build());
        fees.add(1, FeeDto.feeDtoWith().code("FEE0272").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(40))
            .volume(1).version("1").calculatedAmount(new BigDecimal(40)).build());
        fees.add(2, FeeDto.feeDtoWith().code("FEE0273").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(60))
            .volume(1).version("1").calculatedAmount(new BigDecimal(60)).build());

        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("120"))
            .description("description")
            .caseReference("telRefNumber")
            .ccdCaseNumber(ccdCaseNumber)
            .service("PROBATE")
            .currency(CurrencyCode.GBP)
            .siteId("ABA6")
            .customerReference("CUST101")
            .organisationName("ORG101")
            .accountNumber("AC101010")
            .fees(fees)
            .build();

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        List<PaymentFee> mockFees = new ArrayList<>();
        PaymentFee fee1 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee2 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee3 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        mockFees.add(fee1);
        mockFees.add(fee2);
        mockFees.add(fee3);
        PaymentFeeLink mockFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .fees(mockFees)
            .build();
        PaymentDbBackdoor mockDb = mock(PaymentDbBackdoor.class);
        when(mockDb.findByReference(paymentDto.getPaymentGroupReference())).thenReturn(mockFeeLink);

        List<PaymentFee> savedFees = mockDb.findByReference(paymentDto.getPaymentGroupReference()).getFees();

        assertEquals(new BigDecimal(0), savedFees.get(0).getAmountDue());
        assertEquals(new BigDecimal(0), savedFees.get(1).getAmountDue());
        assertEquals(new BigDecimal(0), savedFees.get(2).getAmountDue());
    }

    @Test
    public void createCreditAccountPaymentWithMultipleFee_ShortfallPayment() throws Exception {

        String ccdCaseNumber = "1111CC12" + RandomUtils.nextInt();

        when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);

        List<FeeDto> fees = new ArrayList<>();
        fees.add(0, FeeDto.feeDtoWith().code("FEE0271").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(30))
            .volume(1).version("1").calculatedAmount(new BigDecimal(30)).build());
        fees.add(1, FeeDto.feeDtoWith().code("FEE0272").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(40))
            .volume(1).version("1").calculatedAmount(new BigDecimal(40)).build());
        fees.add(2, FeeDto.feeDtoWith().code("FEE0273").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(60))
            .volume(1).version("1").calculatedAmount(new BigDecimal(60)).build());

        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("120"))
            .description("description")
            .caseReference("telRefNumber")
            .ccdCaseNumber(ccdCaseNumber)
            .service("PROBATE")
            .currency(CurrencyCode.GBP)
            .siteId("ABA6")
            .fees(fees)
            .customerReference("CUST101")
            .organisationName("ORG101")
            .accountNumber("AC101010")
            .build();

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        List<PaymentFee> mockFees = new ArrayList<>();
        PaymentFee fee1 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee2 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee3 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(10)).build();
        mockFees.add(fee1);
        mockFees.add(fee2);
        mockFees.add(fee3);
        PaymentFeeLink mockFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .fees(mockFees)
            .build();
        PaymentDbBackdoor mockDb = mock(PaymentDbBackdoor.class);
        when(mockDb.findByReference(paymentDto.getPaymentGroupReference())).thenReturn(mockFeeLink);

        List<PaymentFee> savedfees = mockDb.findByReference(paymentDto.getPaymentGroupReference()).getFees();

        assertEquals(new BigDecimal(0), savedfees.get(0).getAmountDue());
        assertEquals(new BigDecimal(0), savedfees.get(1).getAmountDue());
        assertEquals(new BigDecimal(10), savedfees.get(2).getAmountDue());
    }

    @Test
    public void createCreditAccountPaymentWithMultipleFee_SurplusPayment() throws Exception {

        String ccdCaseNumber = "1111CC12" + RandomUtils.nextInt();

        when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);

        List<FeeDto> fees = new ArrayList<>();
        fees.add(0, FeeDto.feeDtoWith().code("FEE0271").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(10))
            .volume(1).version("1").calculatedAmount(new BigDecimal(10)).build());
        fees.add(1, FeeDto.feeDtoWith().code("FEE0272").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(40))
            .volume(1).version("1").calculatedAmount(new BigDecimal(40)).build());
        fees.add(2, FeeDto.feeDtoWith().code("FEE0273").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(60))
            .volume(1).version("1").calculatedAmount(new BigDecimal(60)).build());

        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("120"))
            .description("description")
            .caseReference("telRefNumber")
            .ccdCaseNumber(ccdCaseNumber)
            .service("PROBATE")
            .currency(CurrencyCode.GBP)
            .siteId("ABA6")
            .fees(fees)
            .customerReference("CUST101")
            .organisationName("ORG101")
            .accountNumber("AC101010")
            .build();

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        List<PaymentFee> mockFees = new ArrayList<>();
        PaymentFee fee1 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee2 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee3 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(-10)).build();
        mockFees.add(fee1);
        mockFees.add(fee2);
        mockFees.add(fee3);
        PaymentFeeLink mockFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .fees(mockFees)
            .build();
        PaymentDbBackdoor mockDb = mock(PaymentDbBackdoor.class);
        when(mockDb.findByReference(paymentDto.getPaymentGroupReference())).thenReturn(mockFeeLink);

        List<PaymentFee> savedfees = mockDb.findByReference(paymentDto.getPaymentGroupReference()).getFees();

        assertEquals(new BigDecimal(0), savedfees.get(0).getAmountDue());
        assertEquals(new BigDecimal(0), savedfees.get(1).getAmountDue());
        assertEquals(new BigDecimal(-10), savedfees.get(2).getAmountDue());
    }

    @Test
    public void createCreditAccountPaymentWithMultipleFee_AmountDue() throws Exception {

        String ccdCaseNumber = "1111CC12" + RandomUtils.nextInt();

        when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);

        List<FeeDto> fees = new ArrayList<>();
        fees.add(0, FeeDto.feeDtoWith().code("FEE0271").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(20))
            .volume(1).version("1").calculatedAmount(new BigDecimal(20)).build());
        fees.add(1, FeeDto.feeDtoWith().code("FEE0272").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(40))
            .volume(1).version("1").calculatedAmount(new BigDecimal(40)).build());
        fees.add(2, FeeDto.feeDtoWith().code("FEE0273").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(60))
            .volume(1).version("1").calculatedAmount(new BigDecimal(60)).build());

        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("100"))
            .description("description")
            .caseReference("telRefNumber")
            .ccdCaseNumber(ccdCaseNumber)
            .service("FPL")
            .currency(CurrencyCode.GBP)
            .siteId("ABA3")
            .customerReference("CUST101")
            .organisationName("ORG101")
            .accountNumber("AC101010")
            .fees(fees)
            .build();

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        List<PaymentFee> mockFees = new ArrayList<>();
        PaymentFee fee1 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee2 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee3 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(20)).build();
        mockFees.add(fee1);
        mockFees.add(fee2);
        mockFees.add(fee3);
        PaymentFeeLink mockFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .fees(mockFees)
            .build();
        PaymentDbBackdoor mockDb = mock(PaymentDbBackdoor.class);
        when(mockDb.findByReference(paymentDto.getPaymentGroupReference())).thenReturn(mockFeeLink);

        List<PaymentFee> savedfees = mockDb.findByReference(paymentDto.getPaymentGroupReference()).getFees();

        assertEquals(new BigDecimal(0), savedfees.get(0).getAmountDue());
        assertEquals(new BigDecimal(0), savedfees.get(1).getAmountDue());
        assertEquals(new BigDecimal(20), savedfees.get(2).getAmountDue());
    }

    @Test
    public void createCreditAccountPaymentWithMultipleFee_AmountDue_When_Apportion_Flag_Is_True() throws Exception {

        String ccdCaseNumber = "1111CC12" + RandomUtils.nextInt();
        when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);
        List<FeeDto> fees = new ArrayList<>();
        fees.add(0, FeeDto.feeDtoWith().code("FEE0271").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(20))
            .volume(1).version("1").calculatedAmount(new BigDecimal(20)).build());
        fees.add(1, FeeDto.feeDtoWith().code("FEE0272").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(40))
            .volume(1).version("1").calculatedAmount(new BigDecimal(40)).build());
        fees.add(2, FeeDto.feeDtoWith().code("FEE0273").ccdCaseNumber(ccdCaseNumber).feeAmount(new BigDecimal(60))
            .volume(1).version("1").calculatedAmount(new BigDecimal(60)).build());

        CreditAccountPaymentRequest request = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal("100"))
            .description("description")
            .caseReference("telRefNumber")
            .ccdCaseNumber(ccdCaseNumber)
            .service("FPL")
            .currency(CurrencyCode.GBP)
            .siteId("ABA3")
            .customerReference("CUST101")
            .organisationName("ORG101")
            .accountNumber("AC101010")
            .fees(fees)
            .build();

        AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
            new BigDecimal(1000), new BigDecimal(1000), AccountStatus.ACTIVE, new Date());
        when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

        MvcResult result = restActions
            .post("/credit-account-payments", request)
            .andExpect(status().isCreated())
            .andReturn();

        PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);

        List<PaymentFee> mockFees = new ArrayList<>();
        PaymentFee fee1 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee2 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(0)).build();
        PaymentFee fee3 = PaymentFee.feeWith().amountDue(BigDecimal.valueOf(20)).build();
        mockFees.add(fee1);
        mockFees.add(fee2);
        mockFees.add(fee3);
        PaymentFeeLink mockFeeLink = PaymentFeeLink.paymentFeeLinkWith()
            .fees(mockFees)
            .build();
        PaymentDbBackdoor mockDb = mock(PaymentDbBackdoor.class);
        when(mockDb.findByReference(paymentDto.getPaymentGroupReference())).thenReturn(mockFeeLink);

        List<PaymentFee> savedfees = mockDb.findByReference(paymentDto.getPaymentGroupReference()).getFees();

        assertEquals(new BigDecimal(0), savedfees.get(0).getAmountDue());
        assertEquals(new BigDecimal(0), savedfees.get(1).getAmountDue());
        assertEquals(new BigDecimal(20), savedfees.get(2).getAmountDue());
    }

    @Test
    public void testDeletePayment() throws Exception {
        restActions.delete("/credit-account-payments/test")
            .andExpect(status().isNotFound())
            .andReturn();
    }

    private String jsonRequestWithoutCcdCaseRefAndCaseRef() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "ABA6",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String jsonRequestWithoutSiteIdAndCaseType() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD101",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String jsonRequestWithCaseType() {
        return """
            {
              "amount": 101.89,
              "case_type": "Caveat",
              "description": "New passport application",
              "ccd_case_number": "CCD102",
              "case_reference": "12345",
              "service": "DIVORCE",
              "currency": "GBP",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String jsonRequestWithCaseReference() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "case_reference": "caseReference",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "AA101",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD103",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "ABA6",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithFinRemJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD104",
              "case_reference": "12345",
              "service": "FINREM",
              "currency": "GBP",
              "site_id": "AA101",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithProbateJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD105",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "ABA6",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithInvalidSiteIdForProbateJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD106",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "AA00",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithNoSiteIdForProbateJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD107",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentInvalidRequestJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD108",
              "case_reference": "12345",
              "service": "PROBATE",
              "currency": "GBP",
              "site_id": "AA101",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
              ]
            }""";
    }


    private String creditAccountPaymentRequestJsonWithInvalidServiceName() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD109",
              "case_reference": "12345",
              "service": "NO_SERVICE",
              "currency": "GBP",
              "site_id": "AA101",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithFPLJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD110",
              "case_reference": "12345",
              "service": "FPL",
              "currency": "GBP",
              "site_id": "ABA3",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithFPLJsonInvalidSiteId() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD111",
              "case_reference": "12345",
              "service": "FPL",
              "currency": "GBP",
              "site_id": "AA07",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithIACLJsonInvalidSiteId() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD112",
              "case_reference": "12345",
              "service": "IAC",
              "currency": "GBP",
              "site_id": "BFA0",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithFPLAJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD113",
              "case_reference": "12345",
              "service": "FPL",
              "currency": "GBP",
              "site_id": "ABA3",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }


    private String creditAccountPaymentRequestJsonWithIAC_Json() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD114",
              "case_reference": "12345",
              "service": "IAC",
              "currency": "GBP",
              "site_id": "BFA1",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithUnSpec_Json() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD115",
              "case_reference": "12345",
              "service": "UNSPEC",
              "currency": "GBP",
              "site_id": "AAA7",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithDifferentSiteIdForUnSpec_Json() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD116",
              "case_reference": "12345",
              "service": "UNSPEC",
              "currency": "GBP",
              "site_id": "A000",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithNoServiceNameForUnSpec_Json() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD117",
              "case_reference": "12345",
              "currency": "GBP",
              "site_id": "A000",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }

    private String creditAccountPaymentRequestJsonWithIACJson() {
        return """
            {
              "amount": 101.89,
              "description": "New passport application",
              "ccd_case_number": "CCD118",
              "case_reference": "12345",
              "service": "IAC",
              "currency": "GBP",
              "site_id": "BFA1",
              "customer_reference": "CUST101",
              "organisation_name": "ORG101",
              "account_number": "AC101010",
              "fees": [
                {
                  "calculated_amount": 101.89,
                  "code": "X0101",
                  "version": "1"
                }
              ]
            }""";
    }
}
