package uk.gov.hmcts.payment.api.controllers;

import io.github.resilience4j.ratelimiter.annotation.RateLimiter;


import com.google.common.collect.Lists;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.val;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.validator.routines.checkdigit.CheckDigitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import uk.gov.hmcts.payment.api.configuration.LaunchDarklyFeatureToggler;
import uk.gov.hmcts.payment.api.contract.CreditAccountPaymentRequest;
import uk.gov.hmcts.payment.api.contract.PaymentDto;
import uk.gov.hmcts.payment.api.dto.AccountDto;
import uk.gov.hmcts.payment.api.dto.OrganisationalServiceDto;
import uk.gov.hmcts.payment.api.dto.mapper.CreditAccountDtoMapper;
import uk.gov.hmcts.payment.api.exception.AccountNotFoundException;
import uk.gov.hmcts.payment.api.exception.AccountServiceUnavailableException;
import uk.gov.hmcts.payment.api.exception.IACServiceException;
import uk.gov.hmcts.payment.api.mapper.CreditAccountPaymentRequestMapper;
import uk.gov.hmcts.payment.api.mapper.PBAPaymentMapper;
import uk.gov.hmcts.payment.api.mapper.PBAStatusErrorMapper;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.PaymentFee;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.model.PaymentStatus;
import uk.gov.hmcts.payment.api.service.*;
import uk.gov.hmcts.payment.api.util.LogSanitizer;
import uk.gov.hmcts.payment.api.v1.model.exceptions.*;
import uk.gov.hmcts.payment.api.validators.DuplicatePaymentValidator;
import uk.gov.hmcts.reform.authorisation.generators.AuthTokenGenerator;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Optional;

import static org.springframework.web.bind.annotation.RequestMethod.GET;

@RestController
@Tag(name = "Credit Account Payment")
public class CreditAccountPaymentController {

    private static final Logger LOG = LoggerFactory.getLogger(CreditAccountPaymentController.class);

    private static final String FAILED = "failed";


    private final CreditAccountPaymentService<PaymentFeeLink, String> creditAccountPaymentService;
    private final CreditAccountDtoMapper creditAccountDtoMapper;
    private final DuplicatePaymentValidator paymentValidator;
    private final FeePayApportionService feePayApportionService;
    private final LaunchDarklyFeatureToggler featureToggler;
    private final PBAStatusErrorMapper pbaStatusErrorMapper;
    private final CreditAccountPaymentRequestMapper requestMapper;
    private final List<String> pbaConfig1ServiceNames;
    private final PaymentService<PaymentFeeLink, String> paymentService;
    private final ReferenceDataService referenceDataService;
    private final AuthTokenGenerator authTokenGenerator;

    private final PaymentReference paymentReference;
    private final PBAPaymentMapper pBAPaymentMapper;
    private final LiberataRealTimeAPI liberataRealTimeAPI;

    public CreditAccountPaymentController(
        @Qualifier("loggingCreditAccountPaymentService") CreditAccountPaymentService<PaymentFeeLink, String> creditAccountPaymentService,
        CreditAccountDtoMapper creditAccountDtoMapper,
        DuplicatePaymentValidator paymentValidator,
        FeePayApportionService feePayApportionService, LaunchDarklyFeatureToggler featureToggler,
        PBAStatusErrorMapper pbaStatusErrorMapper,
        CreditAccountPaymentRequestMapper requestMapper, @Value("#{'${pba.config1.service.names}'.split(',')}") List<String> pbaConfig1ServiceNames,
        PaymentService<PaymentFeeLink, String> paymentService, ReferenceDataService referenceDataService,
        AuthTokenGenerator authTokenGenerator,
        PaymentReference paymentReference, PBAPaymentMapper pBAPaymentMapper, LiberataRealTimeAPI liberataRealTimeAPI) {
        this.creditAccountPaymentService = creditAccountPaymentService;
        this.creditAccountDtoMapper = creditAccountDtoMapper;
        this.paymentValidator = paymentValidator;
        this.feePayApportionService = feePayApportionService;
        this.featureToggler = featureToggler;
        this.pbaStatusErrorMapper = pbaStatusErrorMapper;
        this.requestMapper = requestMapper;
        this.pbaConfig1ServiceNames = pbaConfig1ServiceNames;
        this.paymentService = paymentService;
        this.referenceDataService = referenceDataService;
        this.authTokenGenerator = authTokenGenerator;
        this.paymentReference = paymentReference;
        this.pBAPaymentMapper = pBAPaymentMapper;
        this.liberataRealTimeAPI = liberataRealTimeAPI;
    }

    @Operation(summary = "Create credit account payment", description = "Create credit account payment")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "201", description = "Payment created"),
        @ApiResponse(responseCode = "400", description = "Payment creation failed"),
        @ApiResponse(responseCode = "403", description = "Payment failed due to insufficient funds, the account being inactive, on hold, or deleted"),
        @ApiResponse(responseCode = "404", description = "Account information could not be found, \t\n No Service found for given CaseType"),
        @ApiResponse(responseCode = "504", description = "Unable to retrieve account information, please try again later \t\n Unable to retrieve service information. Please try again later"),
        @ApiResponse(responseCode = "422", description = "Invalid or missing attribute")
    })
    @RateLimiter(name = "default-rate-limiter")
    @PostMapping(value = "/credit-account-payments")
    @ResponseBody
    @Transactional(rollbackFor = {LiberataIdentityException.class,NoServiceFoundException.class, GatewayTimeoutException.class})
    public ResponseEntity<Object> createCreditAccountPayment(@Valid @RequestBody CreditAccountPaymentRequest creditAccountPaymentRequest, @RequestHeader(required = false) MultiValueMap<String, String> headers) throws CheckDigitException {

        val paymentGroupReference = paymentReference.getNext();
        /*
        Following piece of code to be removed once all Services are on-boarded to PBA Config 2
         */
        LOG.info("PBA Old Config Service Names : {}", pbaConfig1ServiceNames);
        val isPBAConfig1Journey = pbaConfig1ServiceNames.contains(creditAccountPaymentRequest.getService());

        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(creditAccountPaymentRequest.getCaseType()))
            .log("Case Type: {} ");
        if (StringUtils.isNotBlank(creditAccountPaymentRequest.getCaseType())) {
            OrganisationalServiceDto organisationalServiceDto = referenceDataService.getOrganisationalDetail(Optional.ofNullable(creditAccountPaymentRequest.getCaseType()),Optional.empty(), headers);
            creditAccountPaymentRequest.setSiteId(organisationalServiceDto.getServiceCode());
            creditAccountPaymentRequest.setService(organisationalServiceDto.getServiceDescription());
        } else {
            creditAccountPaymentRequest.setService(paymentService.getServiceNameByCode(creditAccountPaymentRequest.getService()));
        }
        Payment payment = requestMapper.mapPBARequest(creditAccountPaymentRequest);
        List<PaymentFee> fees = requestMapper.mapPBAFeesFromRequest(creditAccountPaymentRequest);

        LOG.info("payment site map  Id : {}", payment.getSiteId());
        LOG.debug("Create credit account request for PaymentGroupRef:" + paymentGroupReference + " ,with Payment and " + fees.size() + " - Fees");
        LOG.info("CreditAccountPayment received for ccdCaseNumber : {} serviceType : {} pbaNumber : {} amount : {} NoOfFees : {}",
            payment.getCcdCaseNumber(), payment.getServiceType(), payment.getPbaNumber(), payment.getAmount(), fees.size());

        checkDuplication(payment, fees);
         val paymentFeeLink = creditAccountPaymentService.create(payment, fees, paymentGroupReference);
        payment= paymentFeeLink.getPayments().get(0);
        if (!isPBAConfig1Journey) {
            try {
                val paymentByAccountRequest = pBAPaymentMapper.mapToPaymentByAccountRequest(creditAccountPaymentRequest, paymentGroupReference, payment, paymentFeeLink);
                val paymentResponse = liberataRealTimeAPI.payByAccount(paymentByAccountRequest);
                pbaStatusErrorMapper.setPaymentStatusAndHistories(creditAccountPaymentRequest.getAccountNumber(), payment, paymentResponse);
            } catch (IACServiceException iACServiceException) {
                return new ResponseEntity<>(iACServiceException.getMessage(), HttpStatus.BAD_REQUEST);
            }
        } else {
            LOG.info("Setting status to pending");
            payment.setPaymentStatus(PaymentStatus.paymentStatusWith().name("pending").build());
            LOG.info("CreditAccountPayment received for ccdCaseNumber : {} PaymentStatus : {} - Account Balance Sufficient!!!", payment.getCcdCaseNumber(), payment.getPaymentStatus().getName());
        }

        // if there is any sort of error in the payment, we will return 403 FORBIDDEN with the payment status and error code/message
        if (payment.getPaymentStatus().getName().equals(FAILED)) {
            LOG.info("CreditAccountPayment Response 403(FORBIDDEN) for ccdCaseNumber : {} PaymentStatus : {}", payment.getCcdCaseNumber(), payment.getPaymentStatus().getName());
            return new ResponseEntity<>(creditAccountDtoMapper.toCreateCreditAccountPaymentResponse(paymentFeeLink), HttpStatus.FORBIDDEN);
        }

        // trigger Apportion based on the launch darkly feature flag
        boolean apportionFeature = featureToggler.getBooleanValue("apportion-feature", false);
        LOG.info("ApportionFeature Flag Value in CreditAccountPaymentController : {}", apportionFeature);
        if (apportionFeature) {
            Payment pbaPayment = paymentFeeLink.getPayments().get(0);
            pbaPayment.setPaymentLink(paymentFeeLink);
            feePayApportionService.processApportion(pbaPayment);

            // Update Fee Amount Due as Payment Status received from PBA Payment as SUCCESS
            if (Lists.newArrayList("success", "pending").contains(pbaPayment.getPaymentStatus().getName().toLowerCase())) {
                LOG.info("Update Fee Amount Due as Payment Status received from PBA Payment as {}" + pbaPayment.getPaymentStatus().getName());
                feePayApportionService.updateFeeAmountDue(pbaPayment);
            }
        }

        LOG.info("CreditAccountPayment Response 201(CREATED) for ccdCaseNumber : {} PaymentStatus : {}", payment.getCcdCaseNumber(), payment.getPaymentStatus().getName());
        return new ResponseEntity<>(creditAccountDtoMapper.toCreateCreditAccountPaymentResponse(paymentFeeLink), HttpStatus.CREATED);
    }


    @Operation(summary = "Get credit account payment details by payment reference", description = "Get payment details for supplied payment reference")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payment retrieved"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @RateLimiter(name = "default-rate-limiter")
    @RequestMapping(value = "/credit-account-payments/{paymentReference}", method = GET)
    public ResponseEntity<PaymentDto> retrieve(@PathVariable("paymentReference") String paymentReference) {
        PaymentFeeLink paymentFeeLink = creditAccountPaymentService.retrieveByPaymentReference(paymentReference);
        Payment payment = paymentFeeLink.getPayments().stream().filter(p -> p.getReference().equals(paymentReference))
            .findAny()
            .orElseThrow(PaymentNotFoundException::new);
        List<PaymentFee> fees = paymentFeeLink.getFees();
        return new ResponseEntity<>(creditAccountDtoMapper.toRetrievePaymentResponse(payment, fees), HttpStatus.OK);
    }

    @Operation(summary = "Get credit account payment statuses by payment reference", description = "Get payment statuses for supplied payment reference")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payment retrieved"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @RateLimiter(name = "default-rate-limiter")
    @RequestMapping(value = "/credit-account-payments/{paymentReference}/statuses", method = GET)
    public ResponseEntity<PaymentDto> retrievePaymentStatus(@PathVariable("paymentReference") String paymentReference) {
        PaymentFeeLink paymentFeeLink = creditAccountPaymentService.retrieveByPaymentReference(paymentReference);
        Payment payment = paymentFeeLink.getPayments().stream().filter(p -> p.getReference().equals(paymentReference))
            .findAny()
            .orElseThrow(PaymentNotFoundException::new);

        return new ResponseEntity<>(creditAccountDtoMapper.toRetrievePaymentStatusResponse(payment), HttpStatus.OK);
    }

    @Operation(summary = "Delete credit account payment details by payment reference", description = "Delete payment details for supplied payment reference")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "204", description = "Payment deleted successfully"),
            @ApiResponse(responseCode = "409", description = "Service request has been cancelled"),
            @ApiResponse(responseCode = "404", description = "Payment not found for the given reference")
    })
    @RateLimiter(name = "default-rate-limiter")
    @DeleteMapping(value = "/credit-account-payments/{paymentReference}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteByPaymentReference(@PathVariable("paymentReference") String paymentReference) {
        creditAccountPaymentService.deleteByPaymentReference(paymentReference);
    }

    @ExceptionHandler(value = {PaymentNotFoundException.class})
    public ResponseEntity httpClientErrorException() {
        return ResponseEntity.notFound().build();
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(PaymentException.class)
    public String return400(PaymentException ex) {
        LOG.error("Error while processing payment request:", ex);
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(DuplicatePaymentException.class)
    public String returnDuplicateError(DuplicatePaymentException ex) {
        LOG.error("Duplicate pba payments error:", ex);
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(AccountNotFoundException.class)
    public String return404(AccountNotFoundException ex) {
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.GATEWAY_TIMEOUT)
    @ExceptionHandler(AccountServiceUnavailableException.class)
    public String return504(AccountServiceUnavailableException ex) {
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(value = {NoServiceFoundException.class})
    public String return404(NoServiceFoundException ex) {
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.GATEWAY_TIMEOUT)
    @ExceptionHandler(GatewayTimeoutException.class)
    public String return504(GatewayTimeoutException ex) {
        return ex.getMessage();
    }

    private void checkDuplication(Payment payment, List<PaymentFee> fees) {
        paymentValidator.checkDuplication(payment, fees);

    }

}
