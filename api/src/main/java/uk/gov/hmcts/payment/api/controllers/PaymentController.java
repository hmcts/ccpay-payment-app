package uk.gov.hmcts.payment.api.controllers;

import io.github.resilience4j.ratelimiter.annotation.RateLimiter;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.val;
import org.apache.commons.lang3.tuple.Pair;
import org.joda.time.LocalDateTime;
import org.joda.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import uk.gov.hmcts.payment.api.configuration.LaunchDarklyFeatureToggler;
import uk.gov.hmcts.payment.api.contract.FeeDto;
import uk.gov.hmcts.payment.api.contract.PaymentDto;
import uk.gov.hmcts.payment.api.contract.PaymentsResponse;
import uk.gov.hmcts.payment.api.contract.ReconciliationPaymentsResponse;
import uk.gov.hmcts.payment.api.contract.UpdatePaymentRequest;
import uk.gov.hmcts.payment.api.dto.PaymentSearchCriteria;
import uk.gov.hmcts.payment.api.dto.SupplementaryPaymentDto;
import uk.gov.hmcts.payment.api.dto.mapper.PaymentDtoMapper;
import uk.gov.hmcts.payment.api.model.FeePayApportion;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.PaymentFee;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.model.PaymentFeeLinkRepository;
import uk.gov.hmcts.payment.api.model.PaymentFeeRepository;
import uk.gov.hmcts.payment.api.model.PaymentStatusRepository;
import uk.gov.hmcts.payment.api.service.CallbackService;
import uk.gov.hmcts.payment.api.service.IacService;
import uk.gov.hmcts.payment.api.service.PaymentService;
import uk.gov.hmcts.payment.api.util.DateUtil;
import uk.gov.hmcts.payment.api.util.ServiceRequestCaseUtil;
import uk.gov.hmcts.payment.api.util.ServiceRequests;
import uk.gov.hmcts.payment.api.util.PaymentMethodType;
import uk.gov.hmcts.payment.api.v1.model.exceptions.PaymentException;
import uk.gov.hmcts.payment.api.v1.model.exceptions.PaymentNotFoundException;
import uk.gov.hmcts.payment.api.validators.PaymentValidator;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.springframework.web.bind.annotation.RequestMethod.PATCH;

@RestController
@Tag(name = "PaymentController", description = "Payment REST API")
public class PaymentController {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentController.class);
    private static final String PAYMENT_BY_ACCOUNT = "payment by account";
    private final PaymentService<PaymentFeeLink, String> paymentService;
    private final CallbackService callbackService;
    private final PaymentStatusRepository paymentStatusRepository;
    private final PaymentDtoMapper paymentDtoMapper;
    private final PaymentValidator validator;
    private final DateTimeFormatter formatter;
    private final PaymentFeeRepository paymentFeeRepository;
    private final LaunchDarklyFeatureToggler featureToggler;

    @Value("${pba.payments.reconciliation.stop.datetime}")
    private Instant pbaPaymentsReconciliationStopDatetime;

    @Autowired
    private ServiceRequestCaseUtil serviceRequestCaseUtil;

    @Autowired
    private IacService iacService;

    @Autowired
    private PaymentFeeLinkRepository paymentFeeLinkRepository;

    @Autowired
    public PaymentController(PaymentService<PaymentFeeLink, String> paymentService,
                             PaymentStatusRepository paymentStatusRepository, CallbackService callbackService,
                             PaymentDtoMapper paymentDtoMapper, PaymentValidator paymentValidator,
                             DateUtil dateUtil, PaymentFeeRepository paymentFeeRepository,
                             LaunchDarklyFeatureToggler featureToggler) {
        this.paymentService = paymentService;
        this.callbackService = callbackService;
        this.paymentStatusRepository = paymentStatusRepository;
        this.paymentDtoMapper = paymentDtoMapper;
        this.validator = paymentValidator;
        this.formatter = dateUtil.getIsoDateTimeFormatter();
        this.paymentFeeRepository = paymentFeeRepository;
        this.featureToggler = featureToggler;
    }

    @Operation(summary = "Update case reference by payment reference", description = "Update case reference by payment reference")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "No content"),
        @ApiResponse(responseCode = "409", description = "Service request has been cancelled"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @RateLimiter(name = "default-rate-limiter")
    @RequestMapping(value = "/payments/{reference}", method = PATCH)
    @Transactional
    public ResponseEntity updateCaseReference(@PathVariable("reference") String reference,
                                              @RequestBody @Validated UpdatePaymentRequest request) {
        Optional<Payment> payment = getPaymentByReferenceForUpdate(reference);

        if (payment.isPresent()) {
            ServiceRequests.requireNotCancelled(payment.get().getPaymentLink());
            if (request.getCaseReference() != null) {
                payment.get().setCaseReference(request.getCaseReference());
            }
            if (request.getCcdCaseNumber() != null) {
                payment.get().setCcdCaseNumber(request.getCcdCaseNumber());
            }

            serviceRequestCaseUtil.updateServiceRequestCaseDetails(payment.get().getPaymentLink(), payment.get());

            return ResponseEntity.noContent().build();
        }

        return ResponseEntity.notFound().build();
    }

    /*
     * This API is used only for testing purposes mainly for the Refunds feature.
     * There is a requirement for Testing mainly for the Front End Tests to rollback the
     * payment made by the hours so that the payment can be eligible for a Refund.
     * All the Refunds tests hinge on this requirement.
     * Please do not use this for an Application  feature or build purposes.
     */
    @RateLimiter(name = "default-rate-limiter")
    @RequestMapping(value = "/payments/ccd_case_reference/{ccd_case_number}/lag_time/{lag_time}", method = PATCH)
    @Transactional
    public ResponseEntity
        updatePaymentsForCCDCaseNumberByCertainDays(@PathVariable("ccd_case_number")
                                                        final String ccd_case_number, @PathVariable("lag_time") final String lag_time) {
        paymentService.updatePaymentsForCCDCaseNumberByCertainDays(ccd_case_number, lag_time);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Get payments for between dates", description = "Get list of payments. You can optionally provide start date and end dates which can include times as well. Following are the supported date/time formats. These are yyyy-MM-dd, dd-MM-yyyy," +
        "yyyy-MM-dd HH:mm:ss, dd-MM-yyyy HH:mm:ss, yyyy-MM-dd'T'HH:mm:ss, dd-MM-yyyy'T'HH:mm:ss")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payments retrieved"),
        @ApiResponse(responseCode = "400", description = "Bad request")
    })
    @RateLimiter(name = "default-rate-limiter")
    @GetMapping(value = "/payments")
    @PaymentExternalAPI
    public PaymentsResponse retrievePayments(@RequestParam(name = "start_date", required = false) Optional<String> startDateTimeString,
                                             @RequestParam(name = "end_date", required = false) Optional<String> endDateTimeString,
                                             @RequestParam(name = "payment_method", required = false) Optional<String> paymentMethodType,
                                             @RequestParam(name = "service_name", required = false) Optional<String> serviceType,
                                             @RequestParam(name = "ccd_case_number", required = false) String ccdCaseNumber,
                                             @RequestParam(name = "pba_number", required = false) String pbaNumber
    ) {

        validatePullRequest(startDateTimeString, endDateTimeString, paymentMethodType, serviceType);

        Date fromDateTime = getFromDateTime(startDateTimeString);

        Date toDateTime = getToDateTime(endDateTimeString, fromDateTime);

        List<PaymentFeeLink> paymentFeeLinks = paymentService
            .search(
                getSearchCriteria(paymentMethodType, serviceType, ccdCaseNumber, pbaNumber, fromDateTime, toDateTime)
            );

        final List<PaymentDto> paymentDtos = new ArrayList<>();
        LOG.info("No of paymentFeeLinks retrieved for Liberata Pull : {}", paymentFeeLinks.size());
        for (final PaymentFeeLink paymentFeeLink : paymentFeeLinks) {
            populatePaymentDtos(paymentDtos, paymentFeeLink, fromDateTime, toDateTime);
        }
        return new PaymentsResponse(paymentDtos);
    }

    @Operation(summary = "Get payments for Reconciliation for between dates", description = "Get list of payments. You can optionally provide start date and end dates which can include times as well. Following are the supported date/time formats. These are yyyy-MM-dd, dd-MM-yyyy," +
        "yyyy-MM-dd HH:mm:ss, dd-MM-yyyy HH:mm:ss, yyyy-MM-dd'T'HH:mm:ss, dd-MM-yyyy'T'HH:mm:ss")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payments retrieved"),
        @ApiResponse(responseCode = "400", description = "Bad request"),
        @ApiResponse(responseCode = "206", description = "Supplementary details partially retrieved"),
    })
    @RateLimiter(name = "default-rate-limiter")
    @GetMapping(value = "/reconciliation-payments")
    @PaymentExternalAPI
    public ResponseEntity<ReconciliationPaymentsResponse> retrievePaymentsWithApportion(@RequestParam(name = "start_date", required = false) Optional<String> startDateTimeString,
                                                          @RequestParam(name = "end_date", required = false) Optional<String> endDateTimeString,
                                                          @RequestParam(name = "payment_method", required = false) Optional<String> paymentMethodType,
                                                          @RequestParam(name = "service_name", required = false) Optional<String> serviceType,
                                                          @RequestParam(name = "ccd_case_number", required = false) String ccdCaseNumber,
                                                          @RequestParam(name = "pba_number", required = false) String pbaNumber
    ) {

        validatePullRequest(startDateTimeString, endDateTimeString, paymentMethodType, serviceType);
        String iacServiceName = paymentService.getServiceNameByCode("IAC");

        Date fromDateTime = getFromDateTime(startDateTimeString);

        Date toDateTime = getToDateTime(endDateTimeString, fromDateTime);

        List<Payment> payments = paymentService
            .searchByCriteria(
                getSearchCriteria(paymentMethodType, serviceType, ccdCaseNumber, pbaNumber, fromDateTime, toDateTime)
            );
        if (Instant.now().isAfter(pbaPaymentsReconciliationStopDatetime)) {
            payments = excludePbaPayments(payments);
        }

        final List<PaymentDto> paymentDtos = new ArrayList<>();
        LOG.info("No of paymentFeeLinks retrieved for Liberata Pull : {}", payments.size());
        populatePaymentDtos(paymentDtos, payments);

        Optional<Payment> iacPaymentAny = payments.stream()
            .filter(p -> p.getServiceType().equalsIgnoreCase(iacServiceName)).findAny();
        boolean iacSupplementaryDetailsFeature = featureToggler.getBooleanValue("iac-supplementary-details-feature",false);
        LOG.info("IAC Supplementary Details feature flag in liberata API: {}", iacSupplementaryDetailsFeature);
        LOG.info("Is any IAC payment present: {}", iacPaymentAny.isPresent());

        if(iacPaymentAny.isPresent() && iacSupplementaryDetailsFeature){
            ResponseEntity<SupplementaryPaymentDto> iacResponse = iacService.getIacSupplementaryInfo(paymentDtos, iacServiceName);
            SupplementaryPaymentDto iacResponseBody = iacResponse.getBody();

            List<PaymentDto> iacPayments = iacResponseBody != null && iacResponseBody.getPayments() != null
                ? iacResponseBody.getPayments()
                : paymentDtos;

            return new ResponseEntity<>(
                new ReconciliationPaymentsResponse(
                    paymentDtoMapper.toReconciliationPaymentDtos(iacPayments),
                    iacResponseBody != null ? iacResponseBody.getSupplementaryInfo() : null
                ),
                iacResponse.getStatusCode()
            );
        }

        return new ResponseEntity<>(
            new ReconciliationPaymentsResponse(paymentDtoMapper.toReconciliationPaymentDtos(paymentDtos)),
            HttpStatus.OK
        );

    }

    @Operation(summary = "Update payment status by payment reference", description = "Update payment status by payment reference")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "204", description = "No content"),
        @ApiResponse(responseCode = "409", description = "Service request has been cancelled"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @PaymentExternalAPI
    @RateLimiter(name = "default-rate-limiter")
    @PatchMapping("/payments/{reference}/status/{status}")
    @Transactional
    public ResponseEntity updatePaymentStatus(@PathVariable(value = "reference", required = true) String reference,
                                              @PathVariable(value = "status", required = true) String status) {
        Optional<Payment> payment = getPaymentByReferenceForUpdate(reference);

        if (payment.isPresent()) {
            ServiceRequests.requireNotCancelled(payment.get().getPaymentLink());
            payment.get().setPaymentStatus(paymentStatusRepository.findByNameOrThrow(status));
            if (payment.get().getServiceCallbackUrl() != null) {
                callbackService.callback(payment.get().getPaymentLink(), payment.get());
            }
            return ResponseEntity.noContent().build();
        }

        return ResponseEntity.notFound().build();
    }

    @Operation(summary = "Get payment details by payment reference", description = "Get payment details for supplied payment reference")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payment retrieved"),
        @ApiResponse(responseCode = "403", description = "Payment info forbidden"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @RateLimiter(name = "default-rate-limiter")
    @GetMapping(value = "/payments/{reference}")
    public PaymentDto retrievePayment(@PathVariable("reference") String paymentReference) {

        PaymentFeeLink paymentFeeLink = paymentService.retrievePayment(paymentReference);
        Optional<Payment> payment = paymentFeeLink.getPayments().stream()
            .filter(p -> p.getReference().equals(paymentReference)).findAny();
        Payment payment1 = null;
        if (payment.isPresent()) {
            payment1 = payment.get();
        }
        return paymentDtoMapper.toGetPaymentResponseDtos(payment1);
    }

    @Operation(summary = "Get payment details by multiple payment references", description = "Get payment details for supplied list of payment references")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "Payment retrieved"),
        @ApiResponse(responseCode = "403", description = "Payment info forbidden"),
        @ApiResponse(responseCode = "404", description = "Payment not found")
    })
    @RateLimiter(name = "default-rate-limiter")
    @GetMapping(value = "/refunds/payments")
    @PaymentExternalAPI
    public List<PaymentDto> retrievePayments(@RequestParam List<String> paymentReferenceList) {

        List<Payment> paymentList = paymentService.retrievePayment(paymentReferenceList);

        return paymentDtoMapper.toGetPaymentResponseDtos(paymentList);
    }

    private PaymentSearchCriteria getSearchCriteria(@RequestParam(name = "payment_method", required = false) Optional<String> paymentMethodType, @RequestParam(name = "service_name", required = false) Optional<String> serviceType, @RequestParam(name = "ccd_case_number", required = false) String ccdCaseNumber, @RequestParam(name = "pba_number", required = false) String pbaNumber, Date fromDateTime, Date toDateTime) {
        return PaymentSearchCriteria
            .searchCriteriaWith()
            .startDate(fromDateTime)
            .endDate(toDateTime)
            .ccdCaseNumber(ccdCaseNumber)
            .pbaNumber(pbaNumber)
            .paymentMethod(paymentMethodType.map(value -> PaymentMethodType.valueOf(value.toUpperCase()).getType()).orElse(null))
            .serviceType(serviceType.orElse(null))
            .build();
    }

    private Date getFromDateTime(@RequestParam(name = "start_date", required = false) Optional<String> startDateTimeString) {
        return Optional.ofNullable(startDateTimeString.map(formatter::parseLocalDateTime).orElse(null))
            .map(LocalDateTime::toDate)
            .orElse(null);
    }

    private void validatePullRequest(@RequestParam(name = "start_date", required = false) Optional<String> startDateTimeString, @RequestParam(name = "end_date", required = false) Optional<String> endDateTimeString, @RequestParam(name = "payment_method", required = false) Optional<String> paymentMethodType, @RequestParam(name = "service_name", required = false) Optional<String> serviceType) {
        validator.validate(paymentMethodType, startDateTimeString, endDateTimeString);
    }

    private Date getToDateTime(@RequestParam(name = "end_date", required = false) Optional<String> endDateTimeString, Date fromDateTime) {
        return Optional.ofNullable(endDateTimeString.map(formatter::parseLocalDateTime).orElse(null))
            .map(s -> fromDateTime != null && s.getHourOfDay() == 0 ? s.plusDays(1).minusSeconds(1).toDate() : s.toDate())
            .orElse(null);
    }

    private Optional<Payment> getPaymentByReferenceForUpdate(String reference) {
        PaymentFeeLink paymentFeeLink = paymentService.retrievePayment(reference);
        PaymentFeeLink lockedServiceRequest = paymentFeeLinkRepository.findByIdForUpdate(paymentFeeLink.getId())
            .orElseThrow(PaymentNotFoundException::new);
        return lockedServiceRequest.getPayments().stream()
            .filter(p -> p.getReference().equals(reference)).findAny();
    }

    private List<Payment> excludePbaPayments(List<Payment> payments) {
        val allPaymentsBefore = payments.stream()
            .filter(payment -> payment.getPaymentMethod() != null  && compareDatesBefore(payment.getDateUpdated())
            ).collect(Collectors.toList());

        val allPaymentsAfterWithoutPBA = payments.stream().filter(payment ->
                ( payment.getPaymentMethod() == null || !PAYMENT_BY_ACCOUNT.equalsIgnoreCase(payment.getPaymentMethod().getName()) )
                    && compareDatesAfter(payment.getDateUpdated())
        ).collect(Collectors.toList());

        return Stream.concat(allPaymentsBefore.stream(), allPaymentsAfterWithoutPBA.stream()).toList();
    }


    private boolean compareDatesBefore(Date date){
        return date.before(new Date(pbaPaymentsReconciliationStopDatetime.toEpochMilli()));
    }

    private boolean compareDatesAfter(Date date){
        return date.after(new Date(pbaPaymentsReconciliationStopDatetime.toEpochMilli()));
    }

    private void populatePaymentDtos(final List<PaymentDto> paymentDtos, final PaymentFeeLink paymentFeeLink, Date fromDateTime, Date toDateTime) {
        //Adding this filter to exclude Exela payments if the bulk scan toggle feature is disabled.
        List<Payment> payments = paymentFeeLink.getPayments();

        //Additional filter to retrieve payments within specified Date Range for Liberata Pull
        if (null != fromDateTime && null != toDateTime) {
            payments = payments.stream().filter(payment -> (payment.getDateUpdated().compareTo(fromDateTime) >= 0
                && payment.getDateUpdated().compareTo(toDateTime) <= 0))
                .collect(Collectors.toList());
        } else if (null != fromDateTime) {
            payments = payments.stream().filter(payment -> (payment.getDateUpdated().compareTo(fromDateTime) >= 0))
                .collect(Collectors.toList());
        } else if (null != toDateTime) {
            payments = payments.stream().filter(payment -> (payment.getDateUpdated().compareTo(toDateTime) <= 0))
                .collect(Collectors.toList());
        }

        boolean apportionFeature = featureToggler.getBooleanValue("apportion-feature", false);

        LOG.info("BSP Feature ON : No of Payments retrieved for Liberata Pull : {}", payments.size());
        LOG.info("Apportion feature flag in liberata API: {}", apportionFeature);
        for (final Payment payment : payments) {
            final String paymentReference = paymentFeeLink.getPaymentReference();
            //Apportion logic added for pulling allocation amount
            populateApportionedFees(paymentDtos, paymentFeeLink, apportionFeature, payment, paymentReference);
        }
    }

    private void populatePaymentDtos(final List<PaymentDto> paymentDtos, final List<Payment> payments) {
        boolean apportionFeature = featureToggler.getBooleanValue("apportion-feature", false);

        LOG.info("BSP Feature ON : No of Payments retrieved for Liberata Pull : {}", payments.size());
        LOG.info("Apportion feature flag in liberata API: {}", apportionFeature);
        for (final Payment payment : payments) {
            final String paymentReference = payment.getPaymentLink() != null ? payment.getPaymentLink().getPaymentReference() : null;
            //Apportion logic added for pulling allocation amount
            populateApportionedFees(paymentDtos, payment.getPaymentLink(), apportionFeature, payment, paymentReference);
        }
    }

    private void populateApportionedFees(List<PaymentDto> paymentDtos, PaymentFeeLink paymentFeeLink, boolean apportionFeature, Payment payment, String paymentReference) {
        boolean apportionCheck = payment.getPaymentChannel() != null
            && !payment.getPaymentChannel().getName().equalsIgnoreCase(paymentService.getServiceNameByCode("DIGITAL_BAR"));
        LOG.info("Apportion check value in liberata API: {}", apportionCheck);
        List<PaymentFee> fees = paymentFeeLink.getFees();
        boolean isPaymentAfterApportionment = false;
        if (apportionCheck && apportionFeature) {
            LOG.debug("Apportion check and feature passed");
            final List<FeePayApportion> feePayApportionList = paymentService.findByPaymentId(payment.getId());
            if (feePayApportionList != null && !feePayApportionList.isEmpty()) {
                LOG.debug("Apportion details available in PaymentController");
                fees = new ArrayList<>();
                getApportionedDetails(fees, feePayApportionList);
                isPaymentAfterApportionment = true;
            }
        }
        //End of Apportion logic
        PaymentDto paymentDto =
            paymentDtoMapper.toReconciliationResponseDtoForLibereta(payment, paymentReference, fees, isPaymentAfterApportionment);
        paymentDto = filterFeeCode(paymentDto);
        paymentDtos.add(paymentDto);
    }


    private void getApportionedDetails(List<PaymentFee> fees, List<FeePayApportion> feePayApportionList) {
        LOG.debug("Getting Apportionment Details!!!");
        for (FeePayApportion feePayApportion : feePayApportionList) {
            Optional<PaymentFee> apportionedFee = paymentFeeRepository.findById(feePayApportion.getFeeId());
            if (apportionedFee.isPresent()) {
                LOG.debug("Apportioned fee is present");
                PaymentFee fee = apportionedFee.get();
                if (feePayApportion.getApportionAmount() != null) {
                    LOG.debug("Apportioned Amount is available!!!");
                    BigDecimal allocatedAmount = feePayApportion.getApportionAmount()
                        .add(feePayApportion.getCallSurplusAmount() != null
                            ? feePayApportion.getCallSurplusAmount()
                            : BigDecimal.valueOf(0));
                    LOG.info("Allocated amount in PaymentController: {}", allocatedAmount);
                    fee.setAllocatedAmount(allocatedAmount);
                    fee.setDateApportioned(feePayApportion.getDateCreated());
                }
                fees.add(fee);
            }
        }
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(PaymentNotFoundException.class)
    public String notFound(PaymentNotFoundException ex) {
        return ex.getMessage();
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(PaymentException.class)
    public String return400(PaymentException ex) {
        return ex.getMessage();
    }

    private PaymentDto filterFeeCode(PaymentDto paymentDto) {
        LOG.info("Start Function filterFeeCode: {}" , paymentDto);
            List<List<FeeDto>> groupedFee = paymentDto.getFees().stream()
                .collect(Collectors.groupingBy(o -> Pair.of(o.getCode(), o.getNaturalAccountCode())))
                .entrySet().stream()
                .map(Map.Entry::getValue).collect(Collectors.toList());
        LOG.info("Groupedfee List size: {}" , groupedFee.size());
        List<FeeDto> feeDTOList = new ArrayList<FeeDto>();
            Iterator< List<FeeDto> > groupedFeeIterator = groupedFee.iterator();
            while(groupedFeeIterator.hasNext()) {
                List<FeeDto> feeDTOL  = groupedFeeIterator.next();
                BigDecimal calculatedAmount = BigDecimal.ZERO, apportionedPayment = BigDecimal.ZERO;Integer volume = 0;
                FeeDto feeDto = new FeeDto();
                Iterator< FeeDto > feeDtoIterator = feeDTOL.iterator();
                while(feeDtoIterator.hasNext()) {
                    feeDto  = feeDtoIterator.next();
                    LOG.debug("NaturalAccountCode: FeeCode: {} ",feeDto.getNaturalAccountCode()+ feeDto.getCode());
                    if(feeDto.getCalculatedAmount()!=null)
                        calculatedAmount = calculatedAmount.add(feeDto.getCalculatedAmount());
                    if(feeDto.getApportionedPayment()!=null)
                        apportionedPayment = apportionedPayment.add(feeDto.getApportionedPayment());
                    if(feeDto.getVolume()!=null)
                        volume = volume + feeDto.getVolume();
                    feeDto.setVolume(volume);
                    feeDto.setApportionedPayment(apportionedPayment);
                    feeDto.setCalculatedAmount(calculatedAmount);
                }
                LOG.debug("feeDto: {}" ,feeDto);
                feeDTOList.add(feeDto);
            }
            paymentDto.setFees(feeDTOList);
        LOG.info("End Function filterFeeCode: {} " , paymentDto);
        return paymentDto;
    }
}
