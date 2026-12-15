package uk.gov.hmcts.rse.ccd.lib.controller;

import java.time.Duration;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import uk.gov.hmcts.rse.ccd.lib.Payments;

/**
 * A stand-in for the HMCTS payment service (ccpay-payment-app), with the payments feature. A service sets its payment
 * API URL to this path on the runtime's port, as {@code http://localhost:8489/payments}, and calls what it calls in
 * ccpay: service requests and the card and PBA payments against them. A card payment's next_url is the hosted card
 * pages of {@link PaymentWeb}.
 */
@Conditional(PaymentsOnly.class)
@RestController
@RequestMapping(PaymentApi.PATH)
public class PaymentApi {

    public static final String PATH = "/payments";

    // The PBA callback follows the response by this long, so the service has the payment it asked for by then.
    private static final Duration PBA_CALLBACK_DELAY = Duration.ofMillis(300);

    private final Payments payments;

    public PaymentApi(Payments payments) {
        this.payments = payments;
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    @PostMapping(value = "/service-request", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> createServiceRequest(@RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(Map.of("service_request_reference", payments.createServiceRequest(body)));
    }

    @PostMapping(value = "/service-request/{serviceRequestReference}/card-payments",
        produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> createCardPayment(
        ServerWebExchange exchange, @PathVariable("serviceRequestReference") String serviceRequestReference,
        @RequestBody JsonNode body) {
        var payment = payments.createCardPayment(serviceRequestReference, body);
        var status = payments.cardPaymentStatus(payment.internalReference());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
            "payment_reference", status.get("payment_reference").asText(),
            "external_reference", status.get("external_reference").asText(),
            "status", payment.status(),
            "next_url", PaymentWeb.webBase(exchange) + PaymentWeb.PATH + "/card-payment/"
                + payment.internalReference(),
            "date_created", status.get("date_created").asText()));
    }

    @GetMapping(value = "/card-payments/{internalReference}/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode cardPaymentStatus(@PathVariable("internalReference") String internalReference) {
        return payments.cardPaymentStatus(internalReference);
    }

    @PostMapping(value = "/service-request/{serviceRequestReference}/pba-payments",
        produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<ObjectNode>> createPbaPayment(
        @PathVariable("serviceRequestReference") String serviceRequestReference, @RequestBody JsonNode body) {
        var payment = payments.createPbaPayment(serviceRequestReference, body);
        Mono.delay(PBA_CALLBACK_DELAY).publishOn(Schedulers.boundedElastic())
            .subscribe(tick -> payment.callback().run());
        return Mono.just(ResponseEntity.status(HttpStatus.CREATED).body(payment.response()));
    }

    @ExceptionHandler(Payments.Rejection.class)
    public ResponseEntity<Map<String, String>> rejected(Payments.Rejection rejection) {
        return ResponseEntity.status(rejection.status()).body(Map.of("message", rejection.getMessage()));
    }
}
