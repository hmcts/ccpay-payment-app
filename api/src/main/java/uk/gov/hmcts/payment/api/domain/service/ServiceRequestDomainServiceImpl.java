package uk.gov.hmcts.payment.api.domain.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Lists;
import com.microsoft.azure.servicebus.ClientFactory;
import com.microsoft.azure.servicebus.IMessage;
import com.microsoft.azure.servicebus.IMessageReceiver;
import com.microsoft.azure.servicebus.Message;
import com.microsoft.azure.servicebus.ReceiveMode;
import com.microsoft.azure.servicebus.primitives.ConnectionStringBuilder;
import com.microsoft.azure.servicebus.primitives.ServiceBusException;
import lombok.val;
import org.apache.commons.validator.routines.checkdigit.CheckDigitException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MultiValueMap;
import uk.gov.hmcts.payment.api.configuration.LaunchDarklyFeatureToggler;
import uk.gov.hmcts.payment.api.domain.mapper.ServiceRequestDomainDataEntityMapper;
import uk.gov.hmcts.payment.api.domain.mapper.ServiceRequestDtoDomainMapper;
import uk.gov.hmcts.payment.api.domain.mapper.ServiceRequestPaymentDomainDataEntityMapper;
import uk.gov.hmcts.payment.api.domain.mapper.ServiceRequestPaymentDtoDomainMapper;
import uk.gov.hmcts.payment.api.domain.model.ServiceRequestBo;
import uk.gov.hmcts.payment.api.domain.model.ServiceRequestOnlinePaymentBo;
import uk.gov.hmcts.payment.api.domain.model.ServiceRequestPaymentBo;
import uk.gov.hmcts.payment.api.domain.service.ServiceRequestCancellationEligibilityService.Eligibility;
import uk.gov.hmcts.payment.api.dto.AccountDto;
import uk.gov.hmcts.payment.api.dto.OnlineCardPaymentRequest;
import uk.gov.hmcts.payment.api.dto.OnlineCardPaymentResponse;
import uk.gov.hmcts.payment.api.dto.OrganisationalServiceDto;
import uk.gov.hmcts.payment.api.dto.PaymentStatusDto;
import uk.gov.hmcts.payment.api.dto.ServiceRequestResponseDto;
import uk.gov.hmcts.payment.api.dto.mapper.PaymentDtoMapper;
import uk.gov.hmcts.payment.api.dto.mapper.PaymentGroupDtoMapper;
import uk.gov.hmcts.payment.api.dto.servicerequest.DeadLetterDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestCpoDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestDto;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestPaymentDto;
import uk.gov.hmcts.payment.api.exceptions.ServiceRequestCancellationException;
import uk.gov.hmcts.payment.api.exceptions.ServiceRequestReferenceNotFoundException;
import uk.gov.hmcts.payment.api.external.client.dto.CreatePaymentRequest;
import uk.gov.hmcts.payment.api.external.client.dto.GovPayPayment;
import uk.gov.hmcts.payment.api.mapper.PBAPaymentMapper;
import uk.gov.hmcts.payment.api.mapper.PBAStatusErrorMapper;
import uk.gov.hmcts.payment.api.model.IdempotencyKeys;
import uk.gov.hmcts.payment.api.model.IdempotencyKeysPK;
import uk.gov.hmcts.payment.api.model.IdempotencyKeysRepository;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.Payment2Repository;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.model.PaymentFeeLinkRepository;
import uk.gov.hmcts.payment.api.model.PaymentStatus;
import uk.gov.hmcts.payment.api.model.StatusHistory;
import uk.gov.hmcts.payment.api.jpaaudit.model.AuditEventsType;
import uk.gov.hmcts.payment.api.jpaaudit.model.PaymentAuditHistory;
import uk.gov.hmcts.payment.api.jpaaudit.model.PaymentAuditHistoryRepository;
import uk.gov.hmcts.payment.api.service.AccountService;
import uk.gov.hmcts.payment.api.service.DelegatingPaymentService;
import uk.gov.hmcts.payment.api.service.FeePayApportionService;
import uk.gov.hmcts.payment.api.service.FeesService;
import uk.gov.hmcts.payment.api.service.LiberataRealTimeAPI;
import uk.gov.hmcts.payment.api.service.PaymentGroupService;
import uk.gov.hmcts.payment.api.service.PaymentService;
import uk.gov.hmcts.payment.api.service.ReferenceDataService;
import uk.gov.hmcts.payment.api.servicebus.TopicClientProxy;
import uk.gov.hmcts.payment.api.servicebus.TopicClientService;
import uk.gov.hmcts.payment.api.util.PayStatusToPayHubStatus;
import uk.gov.hmcts.payment.api.util.LogSanitizer;
import uk.gov.hmcts.payment.api.util.ServiceRequests;
import uk.gov.hmcts.payment.api.v1.model.exceptions.PaymentGroupNotFoundException;
import uk.gov.hmcts.payment.api.v1.model.exceptions.ServiceRequestExceptionForNoAmountDue;
import uk.gov.hmcts.payment.api.v1.model.exceptions.ServiceRequestExceptionForNoMatchingAmount;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class ServiceRequestDomainServiceImpl implements ServiceRequestDomainService {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceRequestDomainServiceImpl.class);
    private static final String PAYMENT_PROVIDER_GOV_PAY= "gov pay";
    private static final String MSGCONTENTTYPE = "application/json";

    private final String callBackUrl;
    private final String connectionString;

    private static final String TOPIC = "ccpay-service-request-cpo-update-topic";

    private final String topicCardPBA = "ccpay-service-callback-topic";

    private final ServiceRequestDtoDomainMapper serviceRequestDtoDomainMapper;
    private final ServiceRequestDomainDataEntityMapper serviceRequestDomainDataEntityMapper;
    private final PaymentGroupDtoMapper paymentGroup;
    private final ServiceRequestPaymentDtoDomainMapper serviceRequestPaymentDtoDomainMapper;
    private final ServiceRequestPaymentDomainDataEntityMapper serviceRequestPaymentDomainDataEntityMapper;
    private final Payment2Repository paymentRepository;
    private final ReferenceDataService referenceDataService;
    private final PaymentGroupService paymentGroupService;
    private final List<String> pbaConfig1ServiceNames;
    private final AccountService<AccountDto, String> accountService;
    private final PBAStatusErrorMapper pbaStatusErrorMapper;
    private final LaunchDarklyFeatureToggler featureToggler;
    private final FeePayApportionService feePayApportionService;
    private final ServiceRequestBo serviceRequestBo;
    private final PaymentFeeLinkRepository paymentFeeLinkRepository;
    private final IdempotencyKeysRepository idempotencyKeysRepository;
    private final DelegatingPaymentService<GovPayPayment, String> delegateGovPay;
    private final DelegatingPaymentService<PaymentFeeLink, String> delegatingPaymentService;
    private final TopicClientService topicClientService;
    private final PaymentDtoMapper paymentDtoMapper;
    private final FeesService feeService;
    private final PaymentService<PaymentFeeLink, String> paymentService;
    private final PBAPaymentMapper pBAPaymentMapper;
    private final LiberataRealTimeAPI liberataRealTimeAPI;
    private final ServiceRequestCancellationEligibilityService cancellationEligibilityService;
    private final PaymentAuditHistoryRepository paymentAuditHistoryRepository;

    public ServiceRequestDomainServiceImpl(
        @Value("${case-payment-orders.api.url}") String callBackUrl,
        @Value("${azure.servicebus.connection-string}") String connectionString,
        ServiceRequestDtoDomainMapper serviceRequestDtoDomainMapper,
        ServiceRequestDomainDataEntityMapper serviceRequestDomainDataEntityMapper,
        PaymentGroupDtoMapper paymentGroup,
        ServiceRequestPaymentDtoDomainMapper serviceRequestPaymentDtoDomainMapper,
        ServiceRequestPaymentDomainDataEntityMapper serviceRequestPaymentDomainDataEntityMapper,
        Payment2Repository paymentRepository,
        ReferenceDataService referenceDataService,
        PaymentGroupService paymentGroupService,
        @Value("#{'${pba.config1.service.names}'.split(',')}") List<String> pbaConfig1ServiceNames,
        AccountService<AccountDto, String> accountService,
        PBAStatusErrorMapper pbaStatusErrorMapper,
        LaunchDarklyFeatureToggler featureToggler,
        FeePayApportionService feePayApportionService,
        ServiceRequestBo serviceRequestBo,
        PaymentFeeLinkRepository paymentFeeLinkRepository,
        IdempotencyKeysRepository idempotencyKeysRepository,
        DelegatingPaymentService<GovPayPayment, String> delegateGovPay,
        DelegatingPaymentService<PaymentFeeLink, String> delegatingPaymentService,
        TopicClientService topicClientService,
        PaymentDtoMapper paymentDtoMapper,
        FeesService feeService,
        PaymentService<PaymentFeeLink, String> paymentService,
        PBAPaymentMapper pBAPaymentMapper,
        LiberataRealTimeAPI liberataRealTimeAPI,
        ServiceRequestCancellationEligibilityService cancellationEligibilityService,
        PaymentAuditHistoryRepository paymentAuditHistoryRepository
    ) {
        this.callBackUrl = callBackUrl;
        this.connectionString = connectionString;
        this.serviceRequestDtoDomainMapper = serviceRequestDtoDomainMapper;
        this.serviceRequestDomainDataEntityMapper = serviceRequestDomainDataEntityMapper;
        this.paymentGroup = paymentGroup;
        this.serviceRequestPaymentDtoDomainMapper = serviceRequestPaymentDtoDomainMapper;
        this.serviceRequestPaymentDomainDataEntityMapper = serviceRequestPaymentDomainDataEntityMapper;
        this.paymentRepository = paymentRepository;
        this.referenceDataService = referenceDataService;
        this.paymentGroupService = paymentGroupService;
        this.pbaConfig1ServiceNames = pbaConfig1ServiceNames;
        this.accountService = accountService;
        this.pbaStatusErrorMapper = pbaStatusErrorMapper;
        this.featureToggler = featureToggler;
        this.feePayApportionService = feePayApportionService;
        this.serviceRequestBo = serviceRequestBo;
        this.paymentFeeLinkRepository = paymentFeeLinkRepository;
        this.idempotencyKeysRepository = idempotencyKeysRepository;
        this.delegateGovPay = delegateGovPay;
        this.delegatingPaymentService = delegatingPaymentService;
        this.topicClientService = topicClientService;
        this.paymentDtoMapper = paymentDtoMapper;
        this.feeService = feeService;
        this.paymentService = paymentService;
        this.pBAPaymentMapper = pBAPaymentMapper;
        this.liberataRealTimeAPI = liberataRealTimeAPI;
        this.cancellationEligibilityService =  cancellationEligibilityService;
        this.paymentAuditHistoryRepository = paymentAuditHistoryRepository;
    }

    private Function<PaymentFeeLink, Payment> getFirstSuccessPayment = serviceRequest -> serviceRequest.getPayments().stream().
        filter(payment -> payment.getPaymentStatus().getName().equalsIgnoreCase(PaymentStatus.SUCCESS.getName())).collect(Collectors.toList()).get(0);

    @Override
    public List<PaymentFeeLink> findByCcdCaseNumber(String ccdCaseNumber) {
        Optional<List<PaymentFeeLink>> paymentFeeLinks = paymentFeeLinkRepository.findByCcdCaseNumber(ccdCaseNumber);
        return paymentFeeLinks.orElseThrow(() -> new PaymentGroupNotFoundException("ServiceRequest detail not found for given ccdcasenumber " + ccdCaseNumber));
    }

    @Override
    public PaymentFeeLink find(String serviceRequestReference) {
        return (PaymentFeeLink) paymentGroupService.findByPaymentGroupReference(serviceRequestReference);
    }

    @Override
    @Transactional
    public ServiceRequestResponseDto create(ServiceRequestDto serviceRequestDto, MultiValueMap<String, String> headers) {
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(serviceRequestDto.getHmctsOrgId()))
            .log("Ref data from service request HMCTSorgid---- {} ");
        OrganisationalServiceDto organisationalServiceDto = referenceDataService.getOrganisationalDetail(Optional.empty(),
            Optional.ofNullable(serviceRequestDto.getHmctsOrgId()), headers);
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(organisationalServiceDto.getOrgUnit()))
            .log("Ref data from service request orgunit---- {} ");
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(organisationalServiceDto.getServiceDescription()))
            .log("Ref data from service request Description---- {} ");
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(organisationalServiceDto.getServiceId()))
            .log("Ref data from service request service---- {} ");
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(organisationalServiceDto.getServiceCode()))
            .log("Ref data from service request ---- {} ");
        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(organisationalServiceDto.getCcdServiceName()))
            .log("Ref data from service request ---- {} ");
        ServiceRequestBo serviceRequestDomain = serviceRequestDtoDomainMapper.toDomain(serviceRequestDto, organisationalServiceDto);
        return serviceRequestBo.createServiceRequest(serviceRequestDomain);

    }

    @Transactional
    @Override
    public ResponseEntity<OnlineCardPaymentResponse> create(OnlineCardPaymentRequest onlineCardPaymentRequest, String serviceRequestReference, String returnUrl, String serviceCallbackURL) throws CheckDigitException {

        // Find service request
        PaymentFeeLink serviceRequest = paymentFeeLinkRepository.findByPaymentReferenceForUpdate(serviceRequestReference)
            .orElseThrow(() -> new ServiceRequestReferenceNotFoundException("Order reference doesn't exist"));

        ServiceRequests.requireNotCancelled(serviceRequest);

        LOG.atInfo()
            .addArgument(() -> LogSanitizer.sanitize(returnUrl))
            .log("returnURL {}");

        // General business validation
        businessValidationForOnlinePaymentServiceRequestOrder(serviceRequest, onlineCardPaymentRequest);

        // Check if successful online card payment exists, return to return-url.
        if (hasOnlineCardPaymentAlreadySuccess(serviceRequest)) {
            LOG.atInfo()
                .addArgument(() -> LogSanitizer.sanitize(returnUrl))
                .log("Successful payment found, returning user back to {}");
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.LOCATION, returnUrl);  // Set the URL to redirect to
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            return new ResponseEntity<>(headers, HttpStatus.FOUND);
        }

        // If exist, will cancel existing payment channel session with gov pay
        checkOnlinePaymentAlreadyExistWithCreatedState(serviceRequest);

        // Payment - Boundary Object
        ServiceRequestOnlinePaymentBo requestOnlinePaymentBo = serviceRequestDtoDomainMapper.toDomain(onlineCardPaymentRequest, returnUrl, serviceCallbackURL);

        // GovPay - Request and creation
        CreatePaymentRequest createGovPayRequest = serviceRequestDtoDomainMapper.createGovPayRequest(requestOnlinePaymentBo);
        LOG.info("Reaching card payment");
        GovPayPayment govPayPayment = delegateGovPay.create(createGovPayRequest, serviceRequest.getEnterpriseServiceName());

        // Payment - Entity creation
        Payment paymentEntity = serviceRequestDomainDataEntityMapper.toPaymentEntity(requestOnlinePaymentBo, govPayPayment, serviceRequest);
        paymentEntity.setPaymentLink(serviceRequest);
        serviceRequest.getPayments().add(paymentEntity);
        paymentRepository.save(paymentEntity);

        // Trigger Apportion based on the launch darkly feature flag
        boolean apportionFeature = featureToggler.getBooleanValue("apportion-feature", false);
        LOG.info("ApportionFeature Flag Value in online card payment : {}", apportionFeature);
        if (apportionFeature) {
            // Apportion payment
            feePayApportionService.processApportion(paymentEntity);
        }

        return new ResponseEntity<>(OnlineCardPaymentResponse.onlineCardPaymentResponseWith()
            .dateCreated(paymentEntity.getDateCreated())
            .externalReference(paymentEntity.getExternalReference())
            .nextUrl(paymentEntity.getNextUrl())
            .paymentReference(paymentEntity.getReference())
            .status(PayStatusToPayHubStatus.valueOf(paymentEntity.getPaymentStatus().getName()).getMappedStatus())
            .build(), HttpStatus.CREATED);
    }

    @Transactional
    @Override
    public ServiceRequestPaymentBo addPayments(String serviceRequestReference,
                                               ServiceRequestPaymentDto serviceRequestPaymentDto) throws CheckDigitException {

        LOG.info("PBA add payment started");

        PaymentFeeLink serviceRequest = paymentFeeLinkRepository.findByPaymentReferenceForUpdate(serviceRequestReference)
            .orElseThrow(() -> new ServiceRequestReferenceNotFoundException("Service request not found"));

        ServiceRequests.requireNotCancelled(serviceRequest);

        businessValidationForServiceRequests(serviceRequest, serviceRequestPaymentDto);

        ServiceRequestPaymentBo serviceRequestPaymentBo = serviceRequestPaymentDtoDomainMapper.toDomain(serviceRequestPaymentDto);
        serviceRequestPaymentBo.setStatus(PaymentStatus.CREATED.getName());
        Payment payment = serviceRequestPaymentDomainDataEntityMapper.toEntity(serviceRequestPaymentBo, serviceRequest);
        payment.setPaymentLink(serviceRequest);

        // Account check for PBA-Payment and make a payment by calling the Liberata Real Time API and updating the payment status and histories based on the response received from the API.
        payment = preparePayment(serviceRequest, serviceRequestPaymentDto, payment);
        makeAPayment(serviceRequest, serviceRequestPaymentDto, payment, serviceRequestReference);

        // Update payments list
        serviceRequest.setPayments(Collections.singletonList(payment));
        String serviceRequestStatus = paymentGroup.toPaymentGroupDto(serviceRequest).getServiceRequestStatus();

        PaymentStatusDto paymentStatusDto = paymentDtoMapper.toPaymentStatusDto(
            serviceRequestReference,
            serviceRequestPaymentBo.getAccountNumber(),
            payment,
            serviceRequestStatus
        );

        PaymentFeeLink serviceRequestCallbackURL = paymentFeeLinkRepository.findByPaymentReference(serviceRequestReference)
            .orElseThrow(() -> new ServiceRequestReferenceNotFoundException("Order reference doesn't exist"));

        if (PaymentStatus.FAILED.getName().equals(payment.getPaymentStatus().getName())) {
            sendMessageToTopic(paymentStatusDto, serviceRequestCallbackURL.getCallBackUrl());
            LOG.info("Send PBA payment status to topic completed");
            LOG.info("CreditAccountPayment Response 402(FORBIDDEN) for ccdCaseNumber : {} PaymentStatus : {}",
                payment.getCcdCaseNumber(), payment.getPaymentStatus().getName());
            return serviceRequestPaymentDomainDataEntityMapper.toDomain(payment);
        }

        // Auto-Apportionment of Payment against serviceRequest Fees
        extractApportionmentForPBA(serviceRequest);

        // Send message to Topic for PBA Payment status
        sendMessageToTopic(paymentStatusDto, serviceRequestCallbackURL.getCallBackUrl());
        LOG.info("Send PBA payment status to topic completed");
        LOG.info("PBA add payment completed");

        return serviceRequestPaymentDomainDataEntityMapper.toDomain(payment);
    }

    private void extractApportionmentForPBA(PaymentFeeLink serviceRequest) {
        // trigger Apportion based on the launch darkly feature flag
        boolean apportionFeature = featureToggler.getBooleanValue("apportion-feature", false);
        LOG.info("ApportionFeature Flag Value in CreditAccountPaymentController : {}", apportionFeature);
        if (apportionFeature) {
            //get first successful payment
            Payment pbaPayment = getFirstSuccessPayment.apply(serviceRequest);
            pbaPayment.setPaymentLink(serviceRequest);
            feePayApportionService.processApportion(pbaPayment);

            // Update Fee Amount Due as Payment Status received from PBA Payment as SUCCESS
            if (Lists.newArrayList(PaymentStatus.SUCCESS.getName(), PaymentStatus.PENDING.getName()).contains(pbaPayment.getPaymentStatus().getName().toLowerCase())) {
                LOG.info("Update Fee Amount Due as Payment Status received from PBA Payment as %s" + pbaPayment.getPaymentStatus().getName());
                feePayApportionService.updateFeeAmountDue(pbaPayment);
            }
        }
    }
    //  This method is used to make a payment by calling the Liberata Real Time API and updating the payment status and histories based on the response received from the API.
    private void makeAPayment(PaymentFeeLink paymentFeeLink, ServiceRequestPaymentDto serviceRequestPaymentDto, Payment payment, String serviceRequestReference){

        val paymentByAccountRequest = pBAPaymentMapper.mapToPaymentByAccountRequestFromServiceRequestPaymentDto(serviceRequestPaymentDto, serviceRequestReference, payment,paymentFeeLink);
        val paymentResponse = liberataRealTimeAPI.payByAccount(paymentByAccountRequest);
        pbaStatusErrorMapper.setPaymentStatusAndHistories(serviceRequestPaymentDto.getAccountNumber(), payment, paymentResponse);
    }

    private Payment preparePayment(PaymentFeeLink serviceRequest, ServiceRequestPaymentDto serviceRequestPaymentDto, Payment payment) {
        LOG.info("PBA Old Config Service Names : {}", pbaConfig1ServiceNames);
        Boolean isPBAConfig1Journey = pbaConfig1ServiceNames.contains(serviceRequest.getEnterpriseServiceName());

        if (isPBAConfig1Journey) {
            LOG.info("Setting status to pending");
            payment.setPaymentStatus(PaymentStatus.paymentStatusWith().name("pending").build());
            LOG.info("CreditAccountPayment received for ccdCaseNumber : {} PaymentStatus : {} - Account Balance Sufficient!!!", payment.getCcdCaseNumber(), payment.getPaymentStatus().getName());
        }
        //status history from created -> success
        if (payment.getPaymentStatus().getName().equalsIgnoreCase(PaymentStatus.SUCCESS.getName())) {
            payment.setStatusHistories(Collections.singletonList(StatusHistory.statusHistoryWith()
                .status(payment.getPaymentStatus().getName())
                .build()));
        }

        //save the payment in paymentFeeLink
        serviceRequest.getPayments().add(payment);
        paymentFeeLinkRepository.save(serviceRequest);

        //Last Payment added in serviceRequest
        return serviceRequest.getPayments().get(serviceRequest.getPayments().size() - 1);
    }

    public PaymentFeeLink businessValidationForServiceRequests(PaymentFeeLink serviceRequest, ServiceRequestPaymentDto serviceRequestPaymentDto) {

        //Business validation for amount
        Optional<BigDecimal> totalCalculatedAmount = serviceRequest.getFees().stream().map(paymentFee -> paymentFee.getCalculatedAmount()).reduce(BigDecimal::add);
        if (totalCalculatedAmount.isPresent() && (totalCalculatedAmount.get().compareTo(serviceRequestPaymentDto.getAmount()) != 0)) {
            throw new ServiceRequestExceptionForNoMatchingAmount("The amount should be equal to serviceRequest balance");
        }


        //Business validation for amount due for fees
        Optional<BigDecimal> totalAmountDue = serviceRequest.getFees().stream().map(paymentFee -> paymentFee.getAmountDue()).reduce(BigDecimal::add);
        if (totalAmountDue.isPresent() && totalAmountDue.get().compareTo(BigDecimal.ZERO) == 0) {
            throw new ServiceRequestExceptionForNoAmountDue("The serviceRequest has already been paid");
        }

        return serviceRequest;
    }

    private void businessValidationForOnlinePaymentServiceRequestOrder(PaymentFeeLink order, OnlineCardPaymentRequest request) {

        //Business validation for amount
        Optional<BigDecimal> totalCalculatedAmount = order.getFees().stream().map(paymentFee -> paymentFee.getCalculatedAmount()).reduce(BigDecimal::add);
        if (totalCalculatedAmount.isPresent() && (totalCalculatedAmount.get().compareTo(request.getAmount()) != 0)) {
            throw new ServiceRequestExceptionForNoMatchingAmount("The amount should be equal to serviceRequest balance");
        }

        //Business validation for amount due for fees
        Optional<BigDecimal> totalAmountDue = order.getFees().stream().map(paymentFee -> paymentFee.getAmountDue()).reduce(BigDecimal::add);
        if (totalAmountDue.isPresent() && totalAmountDue.get().compareTo(BigDecimal.ZERO) == 0) {
            throw new ServiceRequestExceptionForNoAmountDue("The serviceRequest has already been paid");
        }
    }

    private boolean hasOnlineCardPaymentAlreadySuccess(PaymentFeeLink paymentFeeLink) {

        // Find an existing successful payment in DB
        Optional<Payment> successPayment = paymentFeeLink.getPayments().stream()
            .filter(payment -> payment.getPaymentStatus().getName().equalsIgnoreCase(PaymentStatus.SUCCESS.getName())
                && payment.getPaymentProvider().getName().equalsIgnoreCase(PAYMENT_PROVIDER_GOV_PAY))
            .findFirst();

        if (successPayment.isPresent()) {
            LOG.info("Payment {} for serviceRequest {} already exists with status success in PayHub.",
                    successPayment.map(Payment::getReference).orElse("N/A"),
                    successPayment.map(apayment -> apayment.getPaymentLink().getPaymentReference()).orElse("N/A"));
            return true;
        }

        // Already created state payment exists, is this successful?
        Date ninetyMinAgo = new Date(System.currentTimeMillis() - 90 * 60 * 1000);
        Optional<Payment> existingPayment = paymentFeeLink.getPayments().stream()
            .filter(payment -> payment.getPaymentStatus().getName().equalsIgnoreCase(PaymentStatus.CREATED.getName())
                && payment.getPaymentProvider().getName().equalsIgnoreCase(PAYMENT_PROVIDER_GOV_PAY)
                && payment.getDateCreated().compareTo(ninetyMinAgo) >= 0).findFirst();

        if (existingPayment.isPresent()) {
            GovPayPayment payment = delegateGovPay.retrieve(existingPayment.get().getExternalReference());
            if (payment.getState().getStatus().equals("success")) {
                LOG.info("Payment {} for serviceRequest {} already exists with status success in GovPay.",
                        existingPayment.map(Payment::getReference).orElse("N/A"),
                        existingPayment.map(apayment -> apayment.getPaymentLink().getPaymentReference()).orElse("N/A"));
                return true;
            }
        }

        return false;
    }

    private void checkOnlinePaymentAlreadyExistWithCreatedState(PaymentFeeLink paymentFeeLink) {

        // Already created state payment existed, then cancel gov pay section present
        Date ninetyMinAgo = new Date(System.currentTimeMillis() - 90 * 60 * 1000);
        Optional<Payment> existingPayment = paymentFeeLink.getPayments().stream()
            .filter(payment -> payment.getPaymentStatus().getName().equalsIgnoreCase(PaymentStatus.CREATED.getName())
                && payment.getPaymentProvider().getName().equalsIgnoreCase(PAYMENT_PROVIDER_GOV_PAY)
                && payment.getDateCreated().compareTo(ninetyMinAgo) >= 0).max(Comparator.comparing(Payment::getDateCreated));

        if (existingPayment.isPresent()) {
            GovPayPayment payment = delegateGovPay.retrieve(existingPayment.get().getExternalReference());
            if (canCancelPayment(payment)) {
                delegatingPaymentService.cancel(existingPayment.get(), paymentFeeLink.getCcdCaseNumber(), paymentFeeLink.getEnterpriseServiceName());
            }
        }
    }

    public ResponseEntity createIdempotencyRecord(ObjectMapper objectMapper, String idempotencyKey, String serviceRequestReference,
                                                  String responseJson, IdempotencyKeys.ResponseStatusType responseStatus, ResponseEntity<?> responseEntity,
                                                  ServiceRequestPaymentDto serviceRequestPaymentDto) throws JsonProcessingException {
        String requestJson = objectMapper.writeValueAsString(serviceRequestPaymentDto);
        Integer requestHashCode = serviceRequestPaymentDto.hashCodeWithServiceRequestReference(serviceRequestReference);

        IdempotencyKeys idempotencyRecord = IdempotencyKeys
            .idempotencyKeysWith()
            .idempotencyKey(idempotencyKey)
            .requestBody(requestJson)
            .requestHashcode(requestHashCode)   //save the hashcode
            .responseBody(responseJson)
            .responseCode(responseEntity != null?responseEntity.getStatusCodeValue():null)
            .responseStatus(responseStatus)
            .build();

        try {
            Optional<IdempotencyKeys> idempotencyKeysRecord = idempotencyKeysRepository.findById(
                IdempotencyKeysPK.idempotencyKeysPKWith().idempotencyKey(idempotencyKey).requestHashcode(requestHashCode).build());
            if (idempotencyKeysRecord.isPresent()){
                if (idempotencyKeysRecord.get().getResponseStatus().equals(IdempotencyKeys.ResponseStatusType.completed)) {
                    return new ResponseEntity<>(objectMapper.readValue(idempotencyKeysRecord.get().getResponseBody(), ServiceRequestPaymentBo.class), HttpStatus.valueOf(idempotencyKeysRecord.get().getResponseCode()));
                } else if (idempotencyKeysRecord.get().getResponseStatus().equals(IdempotencyKeys.ResponseStatusType.pending)) {
                    // If saving again after the initial creation, then retain the date created.
                    idempotencyRecord.setDateCreated(idempotencyKeysRecord.get().getDateCreated());
                }
            }
            idempotencyKeysRepository.saveAndFlush(idempotencyRecord);

        } catch (DataIntegrityViolationException exception) {
            LOG.error("An error occurred writing the idempotency record. ", exception);
            responseEntity = new ResponseEntity<>("Too many requests. PBA Payment currently is in progress for this serviceRequest", HttpStatus.TOO_EARLY);
        }

        return responseEntity;
    }

    @Override
    public Boolean isDuplicate(String serviceRequestReference) {
        return Optional.of(find(serviceRequestReference)).isPresent();
    }

    @Override
    public IMessageReceiver createDLQConnection() throws ServiceBusException, InterruptedException {

        String subName = "serviceRequestCpoUpdateSubscription";
        IMessageReceiver subscriptionClient = ClientFactory.createMessageReceiverFromConnectionStringBuilder(new ConnectionStringBuilder(connectionString, TOPIC+"/subscriptions/" + subName+"/$deadletterqueue"), ReceiveMode.RECEIVEANDDELETE);
        return subscriptionClient;
    }

    @Override
    public void deadLetterProcess(IMessageReceiver subscriptionClient) throws ServiceBusException, InterruptedException, IOException {

        int receivedMessages =0;
        TopicClientProxy topicClientCPO = topicClientService.getTopicClientProxy();
        LOG.info("topicClientCPO : " + topicClientCPO );
        while (true)
        {
            IMessage receivedMessage = subscriptionClient.receive();
            LOG.info("receivedMessage\n", receivedMessage);
            if (receivedMessage != null) {
                String  msgProperties = receivedMessage.getProperties().toString();
                LOG.info("Received message properties: {}", msgProperties);
                boolean isFound503 =  msgProperties.indexOf("503") !=-1? true: false;
                if (isFound503) {
                    byte[] body = receivedMessage.getBody();
                    ObjectMapper objectMapper = new ObjectMapper();
                    DeadLetterDto deadLetterDto = objectMapper.readValue(body, DeadLetterDto.class);
                    ObjectMapper objectMapper1 = new ObjectMapper();
                    Message msg = new Message(objectMapper1.writeValueAsString(deadLetterDto));
                    msg.setContentType(MSGCONTENTTYPE);
                    LOG.info("Message to be sent back to Topic from DLQ {}", msg.getBody());
                    topicClientCPO.send(msg);
                }
                receivedMessages++;
            }
            else
            {
                topicClientCPO.close();
                subscriptionClient.close();
                break;
            }
        }
        LOG.info("Number of messages received from subscrition: {}", receivedMessages);
    }

    @Override
    public void sendMessageTopicCPO(ServiceRequestDto serviceRequestDto, String serviceRequestReference){

        try {
            TopicClientProxy topicClientCPO = null;
            Message msg = null;
            ObjectMapper objectMapper = new ObjectMapper();

            LOG.info("Connection String: {}", connectionString);

            ServiceRequestCpoDto serviceRequestCpoDto = ServiceRequestCpoDto.serviceRequestCpoDtoWith()
                    .action(serviceRequestDto.getCasePaymentRequest().getAction())
                    .case_id(serviceRequestDto.getCcdCaseNumber())
                    .order_reference(serviceRequestReference)
                    .responsible_party(serviceRequestDto.getCasePaymentRequest().getResponsibleParty())
                    .build();

            msg = new Message(objectMapper.writeValueAsString(serviceRequestCpoDto));

            topicClientCPO = new TopicClientProxy(connectionString, TOPIC);
            LOG.info("sending message started..");
            LOG.info("Message sent: {}", msg);
            LOG.info("message content Action: {}",serviceRequestCpoDto.getAction() );
            LOG.info("message content case id: {}",serviceRequestCpoDto.getCase_id() );
            LOG.info("message content order reference: {}",serviceRequestCpoDto.getOrder_reference() );
            LOG.info("message content res party: {}",serviceRequestCpoDto.getResponsible_party() );

            if(msg!=null && topicClientCPO!=null){
                msg.setContentType(MSGCONTENTTYPE);
                msg.setLabel("Service Callback Message");
                msg.setProperties(Collections.singletonMap("serviceCallbackUrl",
                    callBackUrl+"/case-payment-orders"));
                topicClientCPO.send(msg);
                topicClientCPO.close();
            }
        } catch (Exception e) {
            LOG.error("Error sending message to topic for case {} : {}", serviceRequestDto.getCcdCaseNumber(), e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void sendMessageToTopic(PaymentStatusDto payment, String callBackUrl){
        try {
            TopicClientProxy topicClientCPO = null;
            Message msg = null;
            ObjectMapper objectMapper = new ObjectMapper();

            LOG.info("Callback URL: {}", callBackUrl);

            if(payment!=null){
                msg = new Message(objectMapper.writeValueAsString(payment));
                topicClientCPO = new TopicClientProxy(connectionString, topicCardPBA);

                msg.setCorrelationId(UUID.randomUUID().toString());

                LOG.info("correlation id: {}, sending message started..", msg.getCorrelationId());
                LOG.info("correlation id: {}, Connection String CardPBA: {}", msg.getCorrelationId(), connectionString);

                msg.setContentType(MSGCONTENTTYPE);
                msg.setLabel("Service Callback Message");
                msg.setProperties(Collections.singletonMap("serviceCallbackUrl",callBackUrl));

                LOG.info("correlation id: {}, Case id: {}, Service request reference: {}",
                    msg.getCorrelationId(), payment.getCcdCaseNumber(), payment.getServiceRequestReference());
                LOG.info("correlation id: {}, Message sent: {}", msg.getCorrelationId(), msg);

                topicClientCPO.send(msg);
                topicClientCPO.close();
            }
        } catch (Exception e) {
            LOG.error("Error sending message to topic: {}", e.getMessage(), e);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean canCancelPayment(GovPayPayment payment){
        boolean allowCancel =false;
        if(null != payment && null != payment.getLinks() && null != payment.getLinks().getCancel() &&
            null != payment.getLinks().getCancel().getHref() && !payment.getLinks().getCancel().getHref().isEmpty()){
            allowCancel =true;
        }
        return allowCancel;
    }

    /**
     * @param serviceRequestReference reference of the service request to cancel
     * @param cancelledBy             identifier of the user or service requesting the cancellation
     * @param reason                  cancellation reason
     */
    @Override
    @Transactional
    public void cancel(String serviceRequestReference, String cancelledBy, String reason) {

        PaymentFeeLink paymentFeeLink = paymentFeeLinkRepository.findByPaymentReferenceForUpdate(serviceRequestReference)
            .orElseThrow(() -> {
                LOG.warn("Service request {} not found, so cannot be cancelled", serviceRequestReference);
                return new ServiceRequestReferenceNotFoundException("Service request not found");
            });

        // check again if already cancelled now locked
        if (paymentFeeLink.isCancelled()) {
            LOG.info("{} is already cancelled after lock", paymentFeeLink);
            return;
        }

        Eligibility eligibility = cancellationEligibilityService.checkEligibility(paymentFeeLink);
        if (!eligibility.cancellable()) {
            LOG.warn("{} cannot be cancelled: {}", paymentFeeLink, eligibility.reason());
            throw new ServiceRequestCancellationException(eligibility.reason());
        }

        paymentFeeLink.setCancelled(true);
        paymentFeeLink.setCancelledBy(cancelledBy);
        paymentFeeLink.setCancellationReason(reason);
        paymentFeeLink.setDateCancelled(new Date());

        AuditEventsType auditEventsType = AuditEventsType.ORDER_CANCELLED;

        paymentAuditHistoryRepository.save(PaymentAuditHistory.paymentAuditHistoryWith()
            .ccdCaseNo(cancellationEligibilityService.ccdCaseNumbers(paymentFeeLink).stream().findFirst().orElse(null))
            .auditType(auditEventsType)
            .auditPayload(paymentFeeLink.toString())
            .auditDescription(auditEventsType.getDescription())
            .build());

        LOG.info("{} cancelled by {}", paymentFeeLink, cancelledBy);
    }

}
