package uk.gov.hmcts.payment.api.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Date;

@Entity
@Table(name = "telephony_callback_alert")
@Getter
@Builder(builderMethodName = "telephonyCallbackAlertWith")
@AllArgsConstructor
@NoArgsConstructor
public class TelephonyCallbackAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    @Column(name = "payment_reference", nullable = false, unique = true)
    private String paymentReference;

    @Column(name = "date_created", nullable = false)
    private Date dateCreated;
}
