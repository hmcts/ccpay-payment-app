package uk.gov.hmcts.payment.api.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.util.Files;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import uk.gov.hmcts.payment.api.componenttests.PaymentDbBackdoor;
import uk.gov.hmcts.payment.api.componenttests.util.CSVUtil;
import uk.gov.hmcts.payment.api.componenttests.util.PaymentsDataUtil;
import uk.gov.hmcts.payment.api.configuration.LaunchDarklyFeatureToggler;
import uk.gov.hmcts.payment.api.contract.CreditAccountPaymentRequest;
import uk.gov.hmcts.payment.api.contract.FeeDto;
import uk.gov.hmcts.payment.api.contract.PaymentDto;
import uk.gov.hmcts.payment.api.contract.util.CurrencyCode;
import uk.gov.hmcts.payment.api.dto.AccountDto;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.Payment2Repository;
import uk.gov.hmcts.payment.api.service.AccountService;
import uk.gov.hmcts.payment.api.util.AccountStatus;
import uk.gov.hmcts.payment.api.v1.componenttests.backdoors.ServiceResolverBackdoor;
import uk.gov.hmcts.payment.api.v1.componenttests.backdoors.UserResolverBackdoor;
import uk.gov.hmcts.payment.api.v1.componenttests.sugar.CustomResultMatcher;
import uk.gov.hmcts.payment.api.v1.componenttests.sugar.RestActions;

import jakarta.validation.constraints.NotNull;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.util.Files.newFile;
import static org.mockito.Mockito.when;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.MOCK;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

@RunWith(SpringRunner.class)
@ActiveProfiles({"local", "componenttest"})
@SpringBootTest(webEnvironment = MOCK)
@DirtiesContext(classMode= DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {"duplicate.payment.check.interval.in.minutes=0", "pba.config1.service.names=PROBATE,CMC"})
@Transactional
public class ReplayCreditAccountPaymentControllerTest extends PaymentsDataUtil {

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
    RestActions restActions;
    MockMvc mvc;
    @Autowired
    private ConfigurableListableBeanFactory configurableListableBeanFactory;
    @Autowired
    private WebApplicationContext webApplicationContext;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoBean
    private LaunchDarklyFeatureToggler featureToggler;

    protected CustomResultMatcher body() {
        return new CustomResultMatcher(objectMapper);
    }

    @Before
    public void setup() {
        mvc = webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
        this.restActions = new RestActions(mvc, serviceRequestAuthorizer, userRequestAuthorizer, objectMapper);

        restActions
            .withAuthorizedService("divorce")
            .withAuthorizedUser(USER_ID)
            .withUserId(USER_ID)
            .withReturnUrl("https://www.moneyclaims.service.gov.uk");

        Mockito.reset(accountService);
    }

    @After
    public void tearDown() {
        this.restActions = null;
        mvc = null;
    }

    @Test
    public void replayCreditAccountPayment_AutomatedTest() throws Exception {

        File paymentsToReplayCSV = null;

        try {
            //create test csv file
            paymentsToReplayCSV = newFile("src/test/resources/paymentsToReplay.csv");
//
            Map<String, CreditAccountPaymentRequest> csvParseMap = new HashMap<>();

            //Create 10 PBA payments
            createCreditAccountPayments(csvParseMap, 10);

            //Create CSV
            createCSV(csvParseMap, "paymentsToReplay.csv");

            //Invoke replay-credit-account-payment
            MockMultipartFile csvFile = new MockMultipartFile("csvFile", "paymentsToReplay.csv", "text/csv",
                new FileInputStream(new File("src/test/resources/paymentsToReplay.csv")));

            restActions
                .postWithMultiPartFileData("/replay-credit-account-payments",
                    csvFile, "isReplayPBAPayments", "true")
                .andExpect(status().isOk())
                .andReturn();

            csvParseMap.forEach((key, value) -> {
                List<Payment> paymentList = db.findByCcdCaseNumber(value.getCcdCaseNumber());

                Assert.assertEquals(2, paymentList.size());

                Payment existingPayment = paymentList.stream()
                    .filter(payment -> payment.getReference().equalsIgnoreCase(key))
                    .findFirst()
                    .orElseThrow();

                Payment newPayment = paymentList.stream()
                    .filter(payment -> !payment.getReference().equalsIgnoreCase(key))
                    .findFirst()
                    .orElseThrow();

                //existing payment should be failed
                Assert.assertEquals("failed", existingPayment.getPaymentStatus().getName());

                //Status history should contain message as System Failure. Not charged
                Assert.assertEquals("System Failure. Not charged", existingPayment.getStatusHistories().get(0).getMessage());

                //new payment should be pending
                Assert.assertEquals("pending", newPayment.getPaymentStatus().getName());

                //Check for each Request Fields & New Payment Fields

                Assert.assertEquals(value.getAmount(), newPayment.getAmount());
                Assert.assertEquals(value.getCcdCaseNumber(), newPayment.getCcdCaseNumber());
                Assert.assertEquals(value.getAccountNumber().replace("\"", ""), newPayment.getPbaNumber());
                Assert.assertEquals(value.getDescription(), newPayment.getDescription());
                Assert.assertEquals(value.getCaseReference().replace("\"", ""), newPayment.getCaseReference());
                Assert.assertEquals(value.getService(), newPayment.getServiceType());
                Assert.assertEquals(value.getCurrency().getCode(), newPayment.getCurrency());
                Assert.assertEquals(value.getCustomerReference(), newPayment.getCustomerReference());
                Assert.assertEquals(value.getOrganisationName().replace("\"", ""), newPayment.getOrganisationName());
                Assert.assertEquals(value.getSiteId(), newPayment.getSiteId());
                Assert.assertEquals(value.getFees().getFirst().getCode(), newPayment.getPaymentLink().getFees().getFirst().getCode());
                Assert.assertEquals(value.getFees().getFirst().getCalculatedAmount(), newPayment.getPaymentLink().getFees().getFirst().getCalculatedAmount());
                Assert.assertEquals(value.getFees().getFirst().getVersion(), newPayment.getPaymentLink().getFees().getFirst().getVersion());

            });
        } finally {
            //Delete test csvfile
            Files.delete(paymentsToReplayCSV);
        }
    }

    @Test
    public void markPBAPaymentFailed_AutomatedTest() throws Exception {

        File paymentsToFailCSV = null;

        try {
            //create test csv file
            paymentsToFailCSV = newFile("src/test/resources/paymentsToFailed.csv");

            Map<String, CreditAccountPaymentRequest> csvParseMap = new HashMap<>();

            //Create 10 PBA payments
            createCreditAccountPayments(csvParseMap, 5);

            //Create CSV
            createCSV(csvParseMap, "paymentsToFailed.csv");

            //Invoke replay-credit-account-payment
            MockMultipartFile csvFile = new MockMultipartFile("csvFile", "paymentsToFailed.csv", "text/csv",
                new FileInputStream(new File("src/test/resources/paymentsToFailed.csv")));

            restActions
                .postWithMultiPartFileData("/replay-credit-account-payments",
                    csvFile, "isReplayPBAPayments", "false")
                .andExpect(status().isOk())
                .andReturn();

            csvParseMap.forEach((key, value) -> {
                List<Payment> paymentList = db.findByCcdCaseNumber(value.getCcdCaseNumber());

                Assert.assertEquals(1, paymentList.size());

                Payment existingPayment = paymentList
                    .stream()
                    .filter(payment -> payment.getReference().equalsIgnoreCase(key))
                    .findFirst()
                    .orElseThrow();

                //existing payment should be failed
                Assert.assertEquals("failed", existingPayment.getPaymentStatus().getName());

                //Status history should contain message as System Failure. Not charged
                Assert.assertEquals("System Failure. Not charged", existingPayment.getStatusHistories().getFirst().getMessage());

                //Status History table status should be also failed
                Assert.assertEquals("failed", existingPayment.getStatusHistories().getFirst().getStatus());
            });
        } finally {
            //Delete test csvfile
            Files.delete(paymentsToFailCSV);
        }
    }

    @Test
    public void replayCreditAccountPayment_AutomatedTest_BadRequest() throws Exception {
        //create test csv file
        final File testCSV = newFile("src/test/resources/emptyFile.csv");

        //Invoke replay-credit-account-payment
        MockMultipartFile csvFile = new MockMultipartFile("csvFile", "emptyFile.csv", "text/csv",
            new FileInputStream(new File("src/test/resources/emptyFile.csv")));

        restActions
            .postWithMultiPartFileData("/replay-credit-account-payments",
                csvFile, "isReplayPBAPayments", "false")
            .andExpect(status().isBadRequest())
            .andReturn();

        //Delete test csvfile
        Files.delete(testCSV);
    }

    @Test
    public void replayCreditAccountPayment_ReplayNewOnlyIfOldPaymentExists() throws Exception {

        File paymentsToReplayCSV = null;

        try {
            //create test csv file
            paymentsToReplayCSV = newFile("src/test/resources/paymentsToReplay.csv");

            Map<String, CreditAccountPaymentRequest> csvParseMap = new HashMap<>();

            //Create 2 PBA payments
            createCreditAccountPayments(csvParseMap, 2);

            Map<String, CreditAccountPaymentRequest> csvParseMapWithIncorrectPayRef = new HashMap<>();

            csvParseMap.values().forEach(value ->
                csvParseMapWithIncorrectPayRef.put("RC-1607-0707-3939-" + ThreadLocalRandom.current().nextInt(9999), value));

            //Create CSV
            createCSV(csvParseMapWithIncorrectPayRef, "paymentsToReplay.csv");

            //Invoke replay-credit-account-payment
            MockMultipartFile csvFile = new MockMultipartFile("csvFile", "paymentsToReplay.csv", "text/csv",
                new FileInputStream(new File("src/test/resources/paymentsToReplay.csv")));

            restActions
                .postWithMultiPartFileData("/replay-credit-account-payments",
                    csvFile, "isReplayPBAPayments", "true")
                .andExpect(status().isOk())
                .andReturn();

            csvParseMapWithIncorrectPayRef.forEach((key, value) -> {
                List<Payment> paymentList = db.findByCcdCaseNumber(value.getCcdCaseNumber());

                Assert.assertEquals(1, paymentList.size());
                Assert.assertNotEquals(key, paymentList.getFirst().getReference());

                //Old payment status should be pending
                Assert.assertEquals("pending", paymentList.getFirst().getPaymentStatus().getName());
            });
        } finally {
            //Delete test csvfile
            Files.delete(paymentsToReplayCSV);
        }
    }

    private void createCSV(Map<String, CreditAccountPaymentRequest> csvParseMap, String fileName) throws IOException {
        String csvFile = "src/test/resources/" + fileName;
        FileWriter writer = new FileWriter(csvFile);

        //for header
        CSVUtil.writeLine
            (writer, Arrays.asList("index_col", "impacted.payment.reference", "payment.amount", "payment.ccd_case_number",
                "payment.pba_number", "payment.description", "payment.case_reference", "payment.service",
                "payment.currency", "payment.customer_reference", "payment.organisation_name", "payment.site_id",
                "fee.code", "fee.calculated_amount", "fee.version"));

        csvParseMap.forEach((key, request) -> {
            List<String> list = new ArrayList<>();
            list.add("");
            list.add(key);
            list.add(request.getAmount().toString());
            list.add(request.getCcdCaseNumber());
            list.add(request.getAccountNumber());
            list.add(request.getDescription());
            list.add(request.getCaseReference());
            list.add("CMC");
            list.add("GBP");
            list.add(request.getCustomerReference());
            list.add(request.getOrganisationName());
            list.add(request.getSiteId());
            list.add(request.getFees().getFirst().getCode());
            list.add(request.getFees().getFirst().getCalculatedAmount().toString());
            list.add(request.getFees().getFirst().getVersion());

            try {
                CSVUtil.writeLine(writer, list);
            } catch (IOException e) {
                e.printStackTrace();
            }
        });

        writer.flush();
        writer.close();
    }

    private void createCreditAccountPayments(Map<String, CreditAccountPaymentRequest> csvParseMap, int noOfPayments) throws Exception {
        for (int i = 0; i < noOfPayments; i++) {
            when(featureToggler.getBooleanValue("apportion-feature", false)).thenReturn(true);

            Double calculatedAmount = Double.parseDouble(Integer.toString(ThreadLocalRandom.current().nextInt(99) + 1));

            List<FeeDto> fees = getFees(calculatedAmount);

            CreditAccountPaymentRequest request = getPBAPayment(calculatedAmount, fees);

            AccountDto accountActiveDto = new AccountDto(request.getAccountNumber(), "accountName",
                new BigDecimal(calculatedAmount), new BigDecimal(calculatedAmount), AccountStatus.ACTIVE, new Date());
            when(accountService.retrieve(request.getAccountNumber())).thenReturn(accountActiveDto);

            MvcResult result = restActions
                .post("/credit-account-payments", request)
                .andExpect(status().isCreated())
                .andReturn();

            //Overwrite for response validation
            request.setService("Civil Money Claims");

            PaymentDto paymentDto = objectMapper.readValue(result.getResponse().getContentAsByteArray(), PaymentDto.class);
            csvParseMap.put(paymentDto.getReference(), request);
        }
    }

    private CreditAccountPaymentRequest getPBAPayment(Double calculatedAmount, List<FeeDto> fees) {
        return CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .amount(new BigDecimal(calculatedAmount))
            .ccdCaseNumber("1607065" + ThreadLocalRandom.current().nextInt(999999999))
            .accountNumber("\"PBA0073" + ThreadLocalRandom.current().nextInt(999) + "\"")
            .description("Money Claim issue fee")
            .caseReference("\"9eb95270-7fee-48cf-afa2-e6c58ee" + ThreadLocalRandom.current().nextInt(999) + "ba\"")
            .service("CMC")
            .currency(CurrencyCode.GBP)
            .customerReference("DEA2682/1/SWG" + ThreadLocalRandom.current().nextInt(999))
            .organisationName("\"Slater & Gordon" + ThreadLocalRandom.current().nextInt(999) + "\"")
            .siteId("Y689")
            .fees(fees)
            .build();
    }

    @NotNull
    private List<FeeDto> getFees(Double calculatedAmount) {
        List<FeeDto> fees = new ArrayList<>();
        fees.add(FeeDto.feeDtoWith()
            .code("FEE020" + ThreadLocalRandom.current().nextInt(9))
            .version(Integer.toString(ThreadLocalRandom.current().nextInt(9)))
            .calculatedAmount(new BigDecimal(calculatedAmount)).build());
        return fees;
    }

}
