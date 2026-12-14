package uk.gov.hmcts.payment.api.model;

import org.springframework.data.repository.CrudRepository;

public interface TelephonyCallbackAlertRepository extends CrudRepository<TelephonyCallbackAlert, Integer> {

    boolean existsByPaymentReference(String paymentReference);
}
