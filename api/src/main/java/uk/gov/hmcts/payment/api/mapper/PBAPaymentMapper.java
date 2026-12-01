package uk.gov.hmcts.payment.api.mapper;

import lombok.val;

import org.apache.commons.lang3.StringUtils;
import org.joda.time.DateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import org.springframework.stereotype.Component;
import uk.gov.hmcts.fees2.register.api.contract.Fee2Dto;
import uk.gov.hmcts.fees2.register.api.contract.FeeVersionDto;
import uk.gov.hmcts.payment.api.contract.CreditAccountPaymentRequest;
import uk.gov.hmcts.payment.api.contract.FeeDto;
import uk.gov.hmcts.payment.api.contract.PaymentDto;
import uk.gov.hmcts.payment.api.contract.util.CurrencyCode;
import uk.gov.hmcts.payment.api.dto.liberata.FeeRequest;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentAccountRequest;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentByAccountRequest;
import uk.gov.hmcts.payment.api.dto.liberata.PaymentRequest;
import uk.gov.hmcts.payment.api.dto.servicerequest.ServiceRequestPaymentDto;
import uk.gov.hmcts.payment.api.email.Email;
import uk.gov.hmcts.payment.api.email.EmailFailedException;
import uk.gov.hmcts.payment.api.email.EmailService;
import uk.gov.hmcts.payment.api.exception.IACServiceException;
import uk.gov.hmcts.payment.api.model.Payment;
import uk.gov.hmcts.payment.api.model.PaymentFee;
import uk.gov.hmcts.payment.api.model.PaymentFeeLink;
import uk.gov.hmcts.payment.api.reports.FeesService;
import uk.gov.hmcts.payment.api.service.IacService;
import uk.gov.hmcts.payment.api.service.PaymentService;
import uk.gov.hmcts.payment.api.util.LogSanitizer;
import uk.gov.hmcts.payment.api.v1.model.exceptions.PaymentException;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

@Component
public class PBAPaymentMapper {

    private static final Logger LOG = LoggerFactory.getLogger(PBAStatusErrorMapper.class);
    private static final String NOT_APPLICABLE_IAC = "Not applicable, the service type is not IAC";
    public static final String IAC_SERVICE_NAME = "Immigration and Asylum Appeals";
    private static final String IAC_SERVICE_CODE = "IAC";
    public static final String IAC_ERROR_MSG="IAC PBA Payment Failed - Missing Supplementary Data. No further actions required, and our technical team have been notified.";

    @Autowired
    private FeesService feesService;

    @Autowired
    private final PaymentService<PaymentFeeLink, String> paymentService;

    private final EmailService emailService;
    private final String missingIacSurnameEmailFrom;
    private final String[] missingIacSurnameEmailTo;
    private final String missingIacSurnameEmailBaseMessage;

    @Autowired
    private IacService iacService;
    public PBAPaymentMapper(PaymentService<PaymentFeeLink, String> paymentService, FeesService feesService, IacService iacService,
                            EmailService emailService,
                            @Value("${pba.iac.missing.surname.email.from:no-reply@reform.hmcts.net}") String missingIacSurnameEmailFrom,
                            @Value("${pba.iac.missing.surname.email.to:dummy@reform.hmcts.net}") String[] missingIacSurnameEmailTo,
                            @Value("${pba.iac.missing.surname.email.base-message:The IAC response is missing}") String missingIacSurnameEmailBaseMessage) {
        this.paymentService = paymentService;
        this.feesService = feesService;
        this.iacService = iacService;
        this.emailService = emailService;
        this.missingIacSurnameEmailFrom = missingIacSurnameEmailFrom;
        this.missingIacSurnameEmailTo = missingIacSurnameEmailTo;
        this.missingIacSurnameEmailBaseMessage = missingIacSurnameEmailBaseMessage;
    }

    public PaymentAccountRequest mapToPaymentByAccountRequestFromServiceRequestPaymentDto(ServiceRequestPaymentDto serviceRequestPaymentDto, String groupReference, Payment payment, PaymentFeeLink paymentFeeLink ) {
        val paymentDto = mapPaymentAccountPaymentFromServiceRequestPaymentDto(serviceRequestPaymentDto, groupReference,payment,paymentFeeLink);
        val  paymentByAccountRequest = PaymentByAccountRequest.paymentByAccountRequestWith()
            .pbaNumber(serviceRequestPaymentDto.getAccountNumber())
            .payment(paymentDto)
            .build();

        return PaymentAccountRequest.paymentAccountRequestWith()
            .paymentByAccountRequest(paymentByAccountRequest).build();
    }

    public PaymentAccountRequest mapToPaymentByAccountRequest(CreditAccountPaymentRequest creditAccountPaymentRequest, String groupReference, Payment payment, PaymentFeeLink paymentFeeLink ) {
        val paymentDto = mapPaymentAccountPayment(creditAccountPaymentRequest, groupReference,payment,paymentFeeLink);
        val  paymentByAccountRequest = PaymentByAccountRequest.paymentByAccountRequestWith()
            .pbaNumber(creditAccountPaymentRequest.getAccountNumber())
            .payment(paymentDto)
            .build();

        return PaymentAccountRequest.paymentAccountRequestWith()
            .paymentByAccountRequest(paymentByAccountRequest).build();
    }

    private boolean isACService(String serviceCode) {
        val serviceName = paymentService.getServiceNameByCode(IAC_SERVICE_CODE);
        LOG.info("Checking if service code {} from DB  is an IAC service. Retrieved service name: {}", serviceCode, serviceName);
        return  serviceName.equals(serviceCode);
    }


    private String getSurname(Payment payment, CreditAccountPaymentRequest creditAccountPaymentRequest, String paymentReference) {
        if ( isACService(payment.getServiceType()) ){
            val  iacServiceName = paymentService.getServiceNameByCode(IAC_SERVICE_CODE);
            val paymentDto =  getPaymentDtoFromModel(payment, paymentReference, creditAccountPaymentRequest);
            try {
                val iacResponse = iacService.getIacSupplementaryInfo(List.of(paymentDto), iacServiceName);
                val supplementaryInfo = iacResponse != null
                        && iacResponse.getBody() != null
                        && iacResponse.getBody().getSupplementaryInfo() != null
                        && !iacResponse.getBody().getSupplementaryInfo().isEmpty()
                    ? iacResponse.getBody().getSupplementaryInfo().getFirst() : null;
                val supplementaryDetails = supplementaryInfo == null ? null : supplementaryInfo.getSupplementaryDetails();
                val surname = supplementaryDetails == null ? null : supplementaryDetails.getSurname();
                val ccdCaseNumber = supplementaryInfo == null ? null : supplementaryInfo.getCcdCaseNumber();

                 if (StringUtils.isBlank(surname)
                    || StringUtils.isBlank(ccdCaseNumber)) {
                    sendEmailForMissingIacFields(paymentReference, surname, paymentDto.getCcdCaseNumber(), ccdCaseNumber);
                    throw new IACServiceException(IAC_ERROR_MSG);
                }

                return iacResponse.getBody().getSupplementaryInfo().getFirst().getSupplementaryDetails().getSurname();

            } catch (IACServiceException exception) {
                throw exception;
            } catch (Exception exception) {
                LOG.error("Error occurred while fetching supplementary info from IAC service for payment reference: {}", LogSanitizer.sanitize(paymentReference), exception);
                exception.printStackTrace();
                throw new EmailFailedException("Error occurred while fetching supplementary info from IAC service for payment reference: "
                    + paymentReference + ". Error: " + exception.getMessage());
            }
        } else {
            return NOT_APPLICABLE_IAC;
        }
    }

    private void sendEmailForMissingIacFields(String paymentReference, String surname, String ccdCaseNumber, String caseReference) {
        LOG.info("IAC response missing surname/case reference for payment reference: {}", LogSanitizer.sanitize(paymentReference));
        LOG.info("email config from={}, to={},", LogSanitizer.sanitize(missingIacSurnameEmailFrom), LogSanitizer.sanitize(missingIacSurnameEmailTo));

        val message = missingIacSurnameEmailBaseMessage
            .replace("{surname}", StringUtils.isBlank(surname) ? "not found" : surname )
            .replace("{caseReference}", StringUtils.isBlank(caseReference) ? "not found" : caseReference)
            .replace("{16digitReference}", StringUtils.isBlank(ccdCaseNumber) ? "16 digit reference not found" : ccdCaseNumber)
            .replace("{timestamp}", DateTime.now().toString());
        try {
            emailService.sendEmail(Email.emailWith()
                .from(missingIacSurnameEmailFrom)
                .to(missingIacSurnameEmailTo)
                .subject("IAC PBA Payment Failed")
                .message(message)
                .build());
        } catch (Exception exception) {
            LOG.error("Failed to send email for missing IAC fields for payment reference: {}. Email config - from: {}, to: {}, message: {}",
                LogSanitizer.sanitize(paymentReference), LogSanitizer.sanitize(missingIacSurnameEmailFrom), LogSanitizer.sanitize(missingIacSurnameEmailTo), LogSanitizer.sanitize(message), exception);
            throw (exception);
        }
    }

    public PaymentDto getPaymentDtoFromModel(Payment payment, String paymentReference, CreditAccountPaymentRequest creditAccountPaymentReques) {
        return PaymentDto.payment2DtoWith()
            .paymentReference(payment.getReference())
            .paymentGroupReference(paymentReference)
            .serviceName(payment.getServiceType())
            .siteId(payment.getSiteId())
            .amount(payment.getAmount())
            .caseReference(payment.getCaseReference())
            .ccdCaseNumber(payment.getCcdCaseNumber())
            .accountNumber(payment.getPbaNumber())
            .organisationName(payment.getOrganisationName())
            .customerReference(payment.getCustomerReference())
            .channel(payment.getPaymentChannel() != null ? payment.getPaymentChannel().getName() : null)
            .currency(CurrencyCode.valueOf(payment.getCurrency()))
            .status(payment.getPaymentStatus().getName())
            .dateCreated(payment.getDateCreated())
            .dateUpdated(payment.getDateUpdated())
            .method(payment.getPaymentMethod().getName())
            .bankedDate(payment.getBankedDate())
            .giroSlipNo(payment.getGiroSlipNo())
            .externalProvider(payment.getPaymentProvider() != null ? payment.getPaymentProvider().getName() : null)
            .externalReference(payment.getExternalReference())
            .fees(creditAccountPaymentReques.getFees())
            .build();
    }

    private PaymentRequest mapPaymentAccountPaymentFromServiceRequestPaymentDto(ServiceRequestPaymentDto serviceRequestPaymentDto, String groupReference, Payment payment, PaymentFeeLink paymentFeeLink) {
        val surname = getSurnameForServiceRequestPaymentDto(payment, serviceRequestPaymentDto, groupReference, paymentFeeLink);
        return PaymentRequest.paymentDtoWith()
            .groupReference(paymentFeeLink.getPaymentReference())
            .paymentReference(paymentFeeLink.getPaymentReference())
            .surname(surname)
            .serviceName(paymentFeeLink.getEnterpriseServiceName())
            .amount(serviceRequestPaymentDto.getAmount().toString())
            .currency(serviceRequestPaymentDto.getCurrency())
            .siteId(paymentFeeLink.getOrgId())
            .caseReference(paymentFeeLink.getCaseReference())
            .ccdCaseNumber(paymentFeeLink.getCcdCaseNumber())
            .customerReference(serviceRequestPaymentDto.getCustomerReference())
            .fee(mapPaymentAccountFee(paymentFeeLink))
            .dateCreated(new Date())
            .build();
    }

    private String getSurnameForServiceRequestPaymentDto(Payment payment, ServiceRequestPaymentDto serviceRequestPaymentDto,
                                                         String paymentReference, PaymentFeeLink paymentFeeLink) {

        val  accountPaymentRequest = CreditAccountPaymentRequest.createCreditAccountPaymentRequestDtoWith()
            .service(paymentFeeLink.getEnterpriseServiceName())
            .amount(serviceRequestPaymentDto.getAmount())
            .currency(CurrencyCode.valueOf(serviceRequestPaymentDto.getCurrency()))
            .siteId(paymentFeeLink.getOrgId())
            .caseReference(paymentFeeLink.getCaseReference())
            .ccdCaseNumber(paymentFeeLink.getCcdCaseNumber())
            .customerReference(serviceRequestPaymentDto.getCustomerReference())
            .fees(mapFeeDtos(paymentFeeLink))
            .build();
        return  getSurname( payment, accountPaymentRequest, paymentReference);
    }



    private PaymentRequest mapPaymentAccountPayment(CreditAccountPaymentRequest creditAccountPaymentRequest, String groupReference,Payment payment, PaymentFeeLink paymentFeeLink) {
        val surname = getSurname(payment, creditAccountPaymentRequest, groupReference);
        return PaymentRequest.paymentDtoWith()
                .groupReference(groupReference)
                .paymentReference(groupReference)
                .surname(surname)
                .serviceName(creditAccountPaymentRequest.getService())
                .amount(creditAccountPaymentRequest.getAmount().toString())
                .currency(creditAccountPaymentRequest.getCurrency().getCode())
                .siteId(creditAccountPaymentRequest.getSiteId())
                .caseReference(creditAccountPaymentRequest.getCaseReference())
                .ccdCaseNumber(creditAccountPaymentRequest.getCcdCaseNumber())
                .customerReference(creditAccountPaymentRequest.getCustomerReference())
                .fee(mapPaymentAccountFee(creditAccountPaymentRequest.getFees(), paymentFeeLink))
                .dateCreated(new Date())
                .build();
    }

    private List<FeeRequest> mapPaymentAccountFee(PaymentFeeLink paymentFeeLink) {
        val feeDtos = paymentFeeLink.getFees().stream()
            .map(paymentFee -> convertPaymentFeeToFeeDto(FeeDto.feeDtoWith().build(), paymentFee))
            .toList();
        return mapPaymentAccountFee(feeDtos,paymentFeeLink);
    }

    private List<FeeDto> mapFeeDtos(PaymentFeeLink paymentFeeLink) {
        return paymentFeeLink.getFees().stream()
            .map(paymentFee -> convertPaymentFeeToFeeDto(FeeDto.feeDtoWith().build(), paymentFee))
            .toList();
    }

    private List<FeeRequest> mapPaymentAccountFee(List<FeeDto> fees,PaymentFeeLink paymentFeeLink) {

        return fees.stream().map(feeDto -> {
            val feeVersionDto = populateFeeDetails(feeDto.getCode(), feeDto.getVersion());
            val fee2Dto = getFee2Dto(feeDto.getCode());
            val feeID = paymentFeeLink.getFees().stream()
                .filter(f -> f.getCode().equals(feeDto.getCode()) && f.getVersion().equals(feeDto.getVersion()))
                .findFirst()
                .map(f -> f.getId())
                .orElseThrow(() -> new PaymentException("Fee ID not found for feeCode: " + feeDto.getCode() + " and version: " + feeDto.getVersion()));

            return FeeRequest.feeWith()
                .code(feeDto.getCode())
                .id(feeID)
                .version(feeDto.getVersion())
                .memoline(feeVersionDto.getMemoLine())
                .nac(feeVersionDto.getNaturalAccountCode())
                .jurisdiction1(fee2Dto.getJurisdiction1Dto().getName())
                .jurisdiction2(fee2Dto.getJurisdiction1Dto().getName())
                .volume(getVolume(feeDto))
                .calculatedAmount(feeDto.getCalculatedAmount().toString())
                .build();
        }).toList();
    }

    /**
     * Return the fee volume as a String.
     * If not preset (null) or zero, defaults to "1".
     */
    private String getVolume(FeeDto feeDto) {
        if (feeDto == null || feeDto.getVolume() == null || feeDto.getVolume().intValue() == 0) {
            return "1";
        }
        return feeDto.getVolume().toString();
    }

    private FeeVersionDto populateFeeDetails(String feeCode, String version) {
        val optionalFeeVersionDto =feesService.getFeeVersion(feeCode,version);
       return optionalFeeVersionDto.orElseThrow(()-> new PaymentException("Fee details not found for feeCode: " + feeCode + " and version: " + version));
    }

    private FeeDto convertPaymentFeeToFeeDto(FeeDto feeDto, PaymentFee paymentFee) {
        feeDto.setCode(paymentFee.getCode());
        feeDto.setVersion(paymentFee.getVersion());
        feeDto.setCalculatedAmount(paymentFee.getCalculatedAmount());
        feeDto.setVolume(paymentFee.getVolume());
        return feeDto;
    }

    private Fee2Dto  getFee2Dto(String feeCode){
        val optFrFeeMap = Optional.ofNullable(feesService.getFeesDtoMap());
        if (optFrFeeMap.isPresent() && optFrFeeMap.get().containsKey(feeCode)) {
            val frFeeMap = optFrFeeMap.get();
            return frFeeMap.get(feeCode);
        } else {
            throw new PaymentException("Fee details not found for feeCode: " + feeCode);
        }
    }
}
