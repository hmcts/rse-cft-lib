package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.rse.ccd.lib.controller.PaymentsOnly;
import uk.gov.hmcts.rse.ccd.lib.controller.S2S;

/**
 * The state behind the payments feature's stand-ins for the HMCTS payment service (ccpay-payment-app) and GOV.UK
 * Pay's hosted card pages: service requests, card and PBA payments against them, and the callback to the service
 * when one is paid.
 *
 * <p>State is in memory, so it is gone when cftlib restarts.
 */
@Component
@Conditional(PaymentsOnly.class)
public class Payments {

    public static final String CALLBACK_SERVICE = "payment_app";
    public static final String INITIATED = "Initiated";
    public static final String SUCCESS = "Success";
    public static final String FAILED = "Failed";

    private static final Logger LOG = LoggerFactory.getLogger(Payments.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    // The mock cards GOV.UK Pay's documentation lists as successful, including its Mastercard 2-series card as the 15
    // digit 222100000000000, and the 16 digit 2221000000000009. Those that require 3DS there are treated as successful,
    // as 3DS is not simulated.
    private static final Set<String> AUTHORISED_CARDS = Set.of(
        "4444333322221111", "4917610000000000", "4917610000000000003", "2221000000000009",
        "36006666333344", "3569990010095841", "5555440012345670", "5355630012345678", "4000620000000007",
        "370000000000002", "4000008260000000", "4000058260000005", "4000002500000003", "4000002500003155",
        "4000056655665556", "371449635398431", "3566002020360505",
        "6011000990139424", "36148900647913", "4242424242424242", "5105105105105100", "222100000000000",
        "4000000000000010", "4000160000000004", "4000020000000000", "4988080000000000", "4111111111111111",
        "4293189100000008", "5101180000000007", "4131840000000003", "4000180000000002", "5200828282828210");
    // The cards GOV.UK Pay declines. Any other card number is a technical problem, as 4000000000000119 is.
    private static final Set<String> DECLINED_CARDS = Set.of("4000000000000002", "4000000000000069",
        "4000000000000127");

    /**
     * A PBA payment: the response to give, and the callback to make once it has been given.
     */
    public record PbaPayment(ObjectNode response, Runnable callback) {
    }

    public enum CardOutcome {
        AUTHORISED,
        DECLINED,
        ERROR
    }

    /**
     * A request the payment service would refuse, with the status it would answer.
     */
    public static class Rejection extends RuntimeException {
        private final int status;

        public Rejection(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    public static class ServiceRequest {
        final String reference;
        final String ccdCaseNumber;
        final String caseReference;
        final String callBackUrl;
        final BigDecimal amount;
        boolean paid;

        ServiceRequest(String reference, JsonNode body) {
            this.reference = reference;
            this.ccdCaseNumber = body.path("ccd_case_number").asText();
            this.caseReference = body.path("case_reference").asText();
            this.callBackUrl = body.path("call_back_url").asText();
            var total = BigDecimal.ZERO;
            for (var fee : body.path("fees")) {
                total = total.add(feeAmount(fee));
            }
            this.amount = total;
        }

        public String reference() {
            return reference;
        }
    }

    public static class CardPayment {
        final String internalReference = UUID.randomUUID().toString();
        final String paymentReference = paymentReference();
        final String externalReference = randomId(26);
        final ServiceRequest serviceRequest;
        final BigDecimal amount;
        final String returnUrl;
        final String language;
        final Instant created = Instant.now();
        volatile String status = INITIATED;
        volatile boolean authorised;

        CardPayment(ServiceRequest serviceRequest, BigDecimal amount, String returnUrl, String language) {
            this.language = language;
            this.serviceRequest = serviceRequest;
            this.amount = amount;
            this.returnUrl = returnUrl;
        }

        public String internalReference() {
            return internalReference;
        }

        public String status() {
            return status;
        }

        public BigDecimal amount() {
            return amount;
        }

        /**
         * Where GOV.UK Pay sends the user back to, as ccpay builds it: the service's return URL, the payment's internal
         * reference, /confirmation and the language, cy or en. The service reads the payment's status by the reference.
         * ccpay also adds a hash for return URLs containing "paymentoutcome", which is not simulated.
         */
        public String returnTo() {
            var confirmation = returnUrl + "/" + internalReference + "/confirmation";
            return confirmation + (confirmation.contains("?") ? "&" : "?") + "language=" + language;
        }
    }

    private final Map<String, ServiceRequest> serviceRequests = new ConcurrentHashMap<>();
    private final Map<String, CardPayment> cardPayments = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Supplier<String> serviceToken;

    public Payments() {
        this(Payments::s2sToken);
    }

    Payments(Supplier<String> serviceToken) {
        this.serviceToken = serviceToken;
    }

    /**
     * POST /service-request. The service request's amount is the sum of its fees' calculated amounts.
     */
    public synchronized String createServiceRequest(JsonNode body) {
        var ccdCaseNumber = body.path("ccd_case_number").asText("");
        if (!ccdCaseNumber.matches("[0-9]{16}")) {
            throw new Rejection(422, "ccd_case_number should be 16 digit");
        }
        if (!body.path("fees").isArray() || body.path("fees").isEmpty()) {
            throw new Rejection(422, "fees must not be empty");
        }
        for (var field : List.of("case_reference", "call_back_url", "hmcts_org_id")) {
            if (body.path(field).asText("").isBlank()) {
                throw new Rejection(422, field + " should not be blank");
            }
        }
        if (!body.path("case_payment_request").isObject()) {
            throw new Rejection(422, "case_payment_request must not be null");
        }
        var reference = Instant.now().atZone(ZoneOffset.UTC).getYear() + "-" + uniqueMillis();
        serviceRequests.put(reference, new ServiceRequest(reference, body));
        return reference;
    }

    /**
     * POST /service-request/{ref}/card-payments. The amount must be the service request's, as ccpay requires.
     */
    public synchronized CardPayment createCardPayment(String serviceRequestReference, JsonNode body) {
        final var serviceRequest = serviceRequest(serviceRequestReference);
        final var amount = amount(body);
        if (body.path("currency").asText("").isBlank()) {
            throw new Rejection(422, "currency can't be Blank");
        }
        var returnUrl = body.path("return-url").asText("");
        if (returnUrl.isBlank()) {
            throw new Rejection(422, "return-url can't be Blank");
        }
        if (!isHttpUrl(returnUrl)) {
            throw new Rejection(422, "return-url is not a valid HTTP URL");
        }
        var requested = body.path("language").asText("");
        if (requested.isBlank()) {
            throw new Rejection(422, "language can't be Blank");
        }
        final var language = "cy".equalsIgnoreCase(requested) ? "cy" : "en";
        if (amount.compareTo(serviceRequest.amount) != 0) {
            throw new Rejection(417, "The amount should be equal to serviceRequest balance");
        }
        if (serviceRequest.paid) {
            throw new Rejection(412, "The serviceRequest has already been paid");
        }
        failUnfinishedCardPayments(serviceRequest);
        var payment = new CardPayment(serviceRequest, amount, returnUrl, language);
        cardPayments.put(payment.internalReference, payment);
        return payment;
    }

    public CardPayment cardPayment(String internalReference) {
        var payment = cardPayments.get(internalReference);
        if (payment == null) {
            throw new Rejection(404, "Payment not found for internal reference " + internalReference);
        }
        return payment;
    }

    /**
     * GET /card-payments/{internalReference}/status. ccpay maps GOV.UK Pay's failed, cancelled and error to Failed.
     */
    public synchronized ObjectNode cardPaymentStatus(String internalReference) {
        var payment = cardPayment(internalReference);
        var status = JSON.createObjectNode();
        status.put("payment_reference", payment.paymentReference);
        status.put("external_reference", payment.externalReference);
        status.put("internal_reference", payment.internalReference);
        status.put("amount", payment.amount);
        status.put("currency", "GBP");
        status.put("status", payment.status);
        status.put("method", "card");
        status.put("channel", "online");
        status.put("provider", "gov pay");
        status.put("ccd_case_number", payment.serviceRequest.ccdCaseNumber);
        status.put("case_reference", payment.serviceRequest.caseReference);
        status.put("service_request_reference", payment.serviceRequest.reference);
        status.put("date_created", payment.created.toString());
        return status;
    }

    /**
     * The hosted page's verdict on the card entered. Anything but an authorised card fails the payment.
     */
    public synchronized CardOutcome submitCard(String internalReference, String cardNumber) {
        var payment = cardPayment(internalReference);
        if (!INITIATED.equals(payment.status)) {
            return CardOutcome.ERROR;
        }
        var number = cardNumber == null ? "" : cardNumber.replaceAll("[\\s-]", "");
        if (AUTHORISED_CARDS.contains(number)) {
            payment.authorised = true;
            return CardOutcome.AUTHORISED;
        }
        payment.status = FAILED;
        return DECLINED_CARDS.contains(number) ? CardOutcome.DECLINED : CardOutcome.ERROR;
    }

    /**
     * Confirms a payment whose card was authorised, which pays the service request and calls the service back before
     * the user is sent to it. A payment that was not authorised is left as it is.
     */
    public CardPayment confirm(String internalReference) {
        CardPayment payment;
        synchronized (this) {
            payment = cardPayment(internalReference);
            if (!payment.authorised || !INITIATED.equals(payment.status)) {
                return payment;
            }
            if (payment.serviceRequest.paid) {
                payment.status = FAILED;
                return payment;
            }
            payment.status = SUCCESS;
            payment.serviceRequest.paid = true;
        }
        callBack(payment.serviceRequest, payment.paymentReference, payment.amount, "card", "");
        return payment;
    }

    public synchronized CardPayment cancel(String internalReference) {
        var payment = cardPayment(internalReference);
        if (INITIATED.equals(payment.status)) {
            payment.status = FAILED;
        }
        return payment;
    }

    /**
     * POST /service-request/{ref}/pba-payments. Every account has the funds, so the payment succeeds, and the
     * callback follows once the caller has the response.
     */
    public synchronized PbaPayment createPbaPayment(String serviceRequestReference, JsonNode body) {
        final var serviceRequest = serviceRequest(serviceRequestReference);
        final var amount = amount(body);
        for (var field : List.of("account_number", "customer_reference", "idempotency_key", "organisation_name")) {
            if (body.path(field).asText("").isBlank()) {
                throw new Rejection(422, field + " can't be Blank");
            }
        }
        if (amount.compareTo(serviceRequest.amount) != 0) {
            throw new Rejection(417, "The amount should be equal to serviceRequest balance");
        }
        if (serviceRequest.paid) {
            throw new Rejection(412, "The serviceRequest has already been paid");
        }
        failUnfinishedCardPayments(serviceRequest);
        serviceRequest.paid = true;
        var paymentReference = paymentReference();
        var accountNumber = body.path("account_number").asText();
        var response = JSON.createObjectNode();
        response.put("payment_reference", paymentReference);
        response.put("amount", amount);
        response.put("currency", body.path("currency").asText("GBP"));
        response.put("customer_reference", body.path("customer_reference").asText());
        response.put("account_number", accountNumber);
        response.put("organisation_name", body.path("organisation_name").asText());
        response.put("status", SUCCESS);
        response.put("date_created", Instant.now().toString());
        return new PbaPayment(response,
            () -> callBack(serviceRequest, paymentReference, amount, "payment by account", accountNumber));
    }

    /**
     * Calls the service back as ccpay-callback-function does: a PUT of the service request's status to the
     * call_back_url the service gave, with a service token for payment_app. A failure is logged and not retried.
     */
    void callBack(ServiceRequest serviceRequest, String paymentReference, BigDecimal paymentAmount,
                  String method, String accountNumber) {
        var body = JSON.createObjectNode();
        body.put("service_request_reference", serviceRequest.reference);
        body.put("ccd_case_number", serviceRequest.ccdCaseNumber);
        body.put("service_request_amount", serviceRequest.amount);
        body.put("service_request_status", "Paid");
        var payment = body.putObject("payment");
        payment.put("payment_amount", paymentAmount);
        payment.put("payment_reference", paymentReference);
        payment.put("payment_method", method);
        payment.put("case_reference", serviceRequest.caseReference);
        payment.put("account_number", accountNumber);
        try {
            var request = HttpRequest.newBuilder(URI.create(serviceRequest.callBackUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("ServiceAuthorization", "Bearer " + serviceToken.get())
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 != 2) {
                LOG.warn("Payment callback to {} for {} was answered {}", serviceRequest.callBackUrl,
                    serviceRequest.reference, response.statusCode());
            } else {
                LOG.info("Payment callback to {} for {} delivered", serviceRequest.callBackUrl,
                    serviceRequest.reference);
            }
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Payment callback to {} for {} failed: {}", serviceRequest.callBackUrl, serviceRequest.reference,
                e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void failUnfinishedCardPayments(ServiceRequest serviceRequest) {
        cardPayments.values().stream()
            .filter(p -> p.serviceRequest == serviceRequest && INITIATED.equals(p.status))
            .forEach(p -> p.status = FAILED);
    }

    private ServiceRequest serviceRequest(String reference) {
        var serviceRequest = serviceRequests.get(reference);
        if (serviceRequest == null) {
            throw new Rejection(404, "Order reference doesn't exist");
        }
        return serviceRequest;
    }

    /**
     * A fee must have a code, a version and a calculated amount of at most two decimal places, as ccpay requires.
     */
    private static BigDecimal feeAmount(JsonNode fee) {
        for (var field : List.of("code", "version")) {
            if (fee.path(field).asText("").isEmpty()) {
                throw new Rejection(422, field + " should not be empty");
            }
        }
        var amount = decimal(fee.path("calculated_amount"));
        if (amount == null || amount.scale() > 2 && amount.stripTrailingZeros().scale() > 2) {
            throw new Rejection(422, "Fee calculated amount is required, with no more than 2 decimal places");
        }
        return amount;
    }

    private static BigDecimal amount(JsonNode body) {
        var amount = decimal(body.path("amount"));
        if (amount == null || amount.compareTo(new BigDecimal("0.01")) < 0) {
            throw new Rejection(422, "amount can't be Blank");
        }
        return amount;
    }

    /**
     * A JSON number, or a string holding one, which ccpay's BigDecimal binding also accepts. Null when it is neither.
     */
    private static BigDecimal decimal(JsonNode node) {
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            try {
                return new BigDecimal(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean isHttpUrl(String url) {
        try {
            var uri = URI.create(url);
            return uri.getHost() != null && ("http".equalsIgnoreCase(uri.getScheme())
                || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String s2sToken() {
        return new S2S().lease(Map.of("microservice", CALLBACK_SERVICE)).getBody();
    }

    private static long lastMillis;

    private static synchronized long uniqueMillis() {
        lastMillis = Math.max(System.currentTimeMillis(), lastMillis + 1);
        return lastMillis;
    }

    private static String paymentReference() {
        var digits = randomId(16);
        return "RC-" + digits.substring(0, 4) + "-" + digits.substring(4, 8) + "-" + digits.substring(8, 12)
            + "-" + digits.substring(12);
    }

    private static String randomId(int length) {
        var id = new StringBuilder();
        for (var i = 0; i < length; i++) {
            id.append(ThreadLocalRandom.current().nextInt(10));
        }
        return id.toString();
    }
}
