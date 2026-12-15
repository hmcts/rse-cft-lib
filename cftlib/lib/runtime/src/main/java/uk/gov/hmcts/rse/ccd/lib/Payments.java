package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import uk.gov.hmcts.rse.ccd.lib.controller.PaymentsOnly;
import uk.gov.hmcts.rse.ccd.lib.controller.S2S;

/**
 * The state behind the payments feature's stand-ins for the HMCTS payment service (ccpay-payment-app) and GOV.UK
 * Pay's hosted card pages: service requests, card and PBA payments against them, and the callbacks to the service.
 *
 * <p>As in ccpay, a card payment's callback is sent each time its status is read, whatever the status, and a PBA
 * payment's when it is made. Callbacks are delivered in the background, and retried with backoff when the service
 * refuses or cannot be reached.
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
    private static final int CALLBACK_ATTEMPTS = 5;
    private static final Duration CALLBACK_BACKOFF = Duration.ofMillis(500);
    private static final BigDecimal MINIMUM_PAYMENT = new BigDecimal("0.01");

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

    public enum CardOutcome {
        AUTHORISED,
        DECLINED,
        ERROR,
        FINISHED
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
        volatile boolean paid;
        final AtomicLong latestCallback = new AtomicLong();

        ServiceRequest(String reference, JsonNode body, BigDecimal amount) {
            this.reference = reference;
            this.ccdCaseNumber = body.path("ccd_case_number").asText();
            this.caseReference = body.path("case_reference").asText();
            this.callBackUrl = body.path("call_back_url").asText();
            this.amount = amount;
        }
    }

    public static class CardPayment {
        final String internalReference = UUID.randomUUID().toString();
        final String paymentReference = newPaymentReference();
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

        public String paymentReference() {
            return paymentReference;
        }

        public String externalReference() {
            return externalReference;
        }

        public Instant created() {
            return created;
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

    private record PbaRecord(String serviceRequestReference, ObjectNode response) {
    }

    private final Map<String, ServiceRequest> serviceRequests = new ConcurrentHashMap<>();
    private final Map<String, CardPayment> cardPayments = new ConcurrentHashMap<>();
    private final Map<String, PbaRecord> pbaPayments = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<Void>> pendingCallbacks = ConcurrentHashMap.newKeySet();
    private final ExecutorService callbackThreads = Executors.newCachedThreadPool(runnable -> {
        var thread = new Thread(runnable, "payment-callback");
        thread.setDaemon(true);
        return thread;
    });
    private final Supplier<String> serviceToken;
    private final Duration backoff;

    public Payments() {
        this(Payments::s2sToken, CALLBACK_BACKOFF);
    }

    Payments(Supplier<String> serviceToken, Duration backoff) {
        this.serviceToken = serviceToken;
        this.backoff = backoff;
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
        var casePaymentRequest = body.path("case_payment_request");
        if (!casePaymentRequest.isObject()) {
            throw new Rejection(422, "case_payment_request must not be null");
        }
        if (casePaymentRequest.path("action").asText("").isBlank()) {
            throw new Rejection(422, "action should not be blank");
        }
        if (casePaymentRequest.path("responsible_party").asText("").isBlank()) {
            throw new Rejection(422, "responsibleParty should not be blank");
        }
        var total = BigDecimal.ZERO;
        var codes = new HashSet<String>();
        for (var fee : body.path("fees")) {
            total = total.add(feeAmount(fee));
            if (!codes.add(fee.path("code").asText())) {
                throw new Rejection(422, "Fee code cannot be duplicated");
            }
        }
        var reference = Instant.now().atZone(ZoneOffset.UTC).getYear() + "-" + uniqueMillis();
        serviceRequests.put(reference, new ServiceRequest(reference, body, money(total)));
        return reference;
    }

    /**
     * POST /service-request/{ref}/card-payments. The body is validated before the service request is looked up, as
     * ccpay's request binding does, and the amount must be the service request's.
     */
    public synchronized CardPayment createCardPayment(String serviceRequestReference, JsonNode body) {
        final var amount = amount(body);
        if (!"GBP".equalsIgnoreCase(body.path("currency").asText(""))) {
            throw new Rejection(422, body.path("currency").asText("").isBlank()
                ? "currency can't be Blank" : "Invalid currency. Accepted value GBP");
        }
        final var requested = body.path("language").asText("");
        if (requested.isBlank()) {
            throw new Rejection(422, "language can't be Blank");
        }
        final var returnUrl = body.path("return-url").asText("");
        if (returnUrl.isBlank()) {
            throw new Rejection(422, "return-url can't be Blank");
        }
        if (!isHttpUrl(returnUrl)) {
            throw new Rejection(422, "return-url is not a valid HTTP URL");
        }
        final var serviceRequest = serviceRequest(serviceRequestReference);
        if (amount.compareTo(serviceRequest.amount) != 0) {
            throw new Rejection(417, "The amount should be equal to serviceRequest balance");
        }
        if (serviceRequest.paid) {
            throw new Rejection(412, "The serviceRequest has already been paid");
        }
        failUnfinishedCardPayments(serviceRequest);
        var payment = new CardPayment(serviceRequest, amount, returnUrl,
            "cy".equalsIgnoreCase(requested) ? "cy" : "en");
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
     * GET /card-payments/{internalReference}/status. ccpay maps GOV.UK Pay's failed, cancelled and error to Failed,
     * and, as it does on every read, sends the service the service request's status with this payment's details.
     */
    public synchronized ObjectNode cardPaymentStatus(String internalReference) {
        var payment = cardPayment(internalReference);
        var serviceRequest = payment.serviceRequest;
        sendCallback(serviceRequest, payment.paymentReference, payment.amount, "card", "");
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
        status.put("ccd_case_number", serviceRequest.ccdCaseNumber);
        status.put("case_reference", serviceRequest.caseReference);
        status.put("service_request_reference", serviceRequest.reference);
        status.put("date_created", payment.created.toString());
        return status;
    }

    /**
     * The hosted page's verdict on the card entered. Anything but an authorised card fails the payment.
     */
    public synchronized CardOutcome submitCard(String internalReference, String cardNumber) {
        var payment = cardPayment(internalReference);
        if (!INITIATED.equals(payment.status)) {
            return CardOutcome.FINISHED;
        }
        var number = cardNumber == null ? "" : cardNumber.replaceAll("[\\s-]", "");
        if (AUTHORISED_CARDS.contains(number)) {
            payment.authorised = true;
            return CardOutcome.AUTHORISED;
        }
        payment.authorised = false;
        payment.status = FAILED;
        return DECLINED_CARDS.contains(number) ? CardOutcome.DECLINED : CardOutcome.ERROR;
    }

    /**
     * Confirms a payment whose card was authorised, which pays the service request. The service is told when it
     * reads the payment's status. A payment that was not authorised is left as it is.
     */
    public synchronized CardPayment confirm(String internalReference) {
        var payment = cardPayment(internalReference);
        if (!payment.authorised || !INITIATED.equals(payment.status)) {
            return payment;
        }
        if (payment.serviceRequest.paid) {
            payment.status = FAILED;
            return payment;
        }
        payment.status = SUCCESS;
        payment.serviceRequest.paid = true;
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
     * POST /service-request/{ref}/pba-payments. Every account has the funds, so the payment succeeds, and the service
     * is called back. As in ccpay, a repeat of an idempotency key gets the stored response, with no second payment
     * or callback, whatever else the request says; another key for a service request that has a PBA payment, or the
     * key of another service request's, is a conflict.
     */
    public synchronized ObjectNode createPbaPayment(String serviceRequestReference, JsonNode body) {
        final var amount = amount(body);
        if (!"GBP".equalsIgnoreCase(body.path("currency").asText(""))) {
            throw new Rejection(422, body.path("currency").asText("").isBlank()
                ? "currency can't be Blank" : "Invalid currency. Accepted value GBP");
        }
        for (var field : List.of("customer_reference", "account_number", "idempotency_key", "organisation_name")) {
            if (body.path(field).asText("").isBlank()) {
                throw new Rejection(422, field + " can't be Blank");
            }
        }
        final var key = body.path("idempotency_key").asText();
        var current = pbaPayments.get(key);
        var serviceRequestHasPayment = pbaPayments.values().stream()
            .anyMatch(record -> record.serviceRequestReference().equals(serviceRequestReference));
        if (current != null || serviceRequestHasPayment) {
            if (current != null && current.serviceRequestReference().equals(serviceRequestReference)) {
                return current.response().deepCopy();
            }
            throw new Rejection(409, "Payment already present with conflicting payment details");
        }
        final var serviceRequest = serviceRequest(serviceRequestReference);
        if (amount.compareTo(serviceRequest.amount) != 0) {
            throw new Rejection(417, "The amount should be equal to serviceRequest balance");
        }
        if (serviceRequest.paid) {
            throw new Rejection(412, "The serviceRequest has already been paid");
        }
        failUnfinishedCardPayments(serviceRequest);
        serviceRequest.paid = true;
        var paymentReference = newPaymentReference();
        var accountNumber = body.path("account_number").asText();
        var response = JSON.createObjectNode();
        response.put("payment_reference", paymentReference);
        response.put("amount", amount);
        response.put("currency", "GBP");
        response.put("customer_reference", body.path("customer_reference").asText());
        response.put("account_number", accountNumber);
        response.put("organisation_name", body.path("organisation_name").asText());
        response.put("status", SUCCESS);
        response.put("date_created", Instant.now().toString());
        pbaPayments.put(key, new PbaRecord(serviceRequestReference, response.deepCopy()));
        sendCallback(serviceRequest, paymentReference, amount, "payment by account", accountNumber);
        return response;
    }

    /**
     * Waits for the callbacks being delivered or retried, which tests use so that none outlives them.
     */
    public void awaitCallbacks(Duration timeout) {
        try {
            CompletableFuture.allOf(pendingCallbacks.toArray(new CompletableFuture[0]))
                .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            LOG.warn("Payment callbacks were still being delivered after {}", timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Calls the service back as ccpay-callback-function does: a PUT of the service request's status, "Paid" or "Not
     * paid" as it stands, to the call_back_url the service gave, with a service token for payment_app. It is delivered
     * in the background, and tried again with backoff if the service refuses it or cannot be reached.
     */
    private void sendCallback(ServiceRequest serviceRequest, String paymentReference, BigDecimal paymentAmount,
                              String method, String accountNumber) {
        var body = JSON.createObjectNode();
        body.put("service_request_reference", serviceRequest.reference);
        body.put("ccd_case_number", serviceRequest.ccdCaseNumber);
        body.put("service_request_amount", paymentAmount);
        body.put("service_request_status", serviceRequest.paid ? "Paid" : "Not paid");
        var payment = body.putObject("payment");
        payment.put("payment_amount", paymentAmount);
        payment.put("payment_reference", paymentReference);
        payment.put("payment_method", method);
        payment.put("case_reference", serviceRequest.caseReference);
        payment.put("account_number", accountNumber);
        var sequence = serviceRequest.latestCallback.incrementAndGet();
        var future = CompletableFuture.runAsync(() -> deliver(serviceRequest, sequence, body.toString()),
            callbackThreads);
        pendingCallbacks.add(future);
        future.whenComplete((done, error) -> pendingCallbacks.remove(future));
    }

    private void deliver(ServiceRequest serviceRequest, long sequence, String body) {
        var delay = backoff;
        for (var attempt = 1; attempt <= CALLBACK_ATTEMPTS; attempt++) {
            // A newer callback for the service request carries its newer status, so an older one is not tried again.
            if (serviceRequest.latestCallback.get() != sequence) {
                LOG.info("Payment callback for {} was superseded by a later one", serviceRequest.reference);
                return;
            }
            try {
                var status = put(serviceRequest.callBackUrl, body);
                if (status / 100 == 2) {
                    LOG.info("Payment callback to {} for {} delivered", serviceRequest.callBackUrl,
                        serviceRequest.reference);
                    return;
                }
                LOG.warn("Payment callback to {} for {} was answered {} (attempt {})", serviceRequest.callBackUrl,
                    serviceRequest.reference, status, attempt);
            } catch (IOException | IllegalArgumentException e) {
                LOG.warn("Payment callback to {} for {} failed (attempt {}): {}", serviceRequest.callBackUrl,
                    serviceRequest.reference, attempt, e.toString());
            }
            if (attempt < CALLBACK_ATTEMPTS) {
                try {
                    Thread.sleep(delay.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                delay = delay.multipliedBy(2);
            }
        }
        LOG.error("Payment callback to {} for {} was given up on", serviceRequest.callBackUrl,
            serviceRequest.reference);
    }

    // HttpURLConnection rather than java.net.http, which refuses the hosts with underscores that Docker Compose
    // service names have.
    private int put(String url, String body) throws IOException {
        var connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            connection.setRequestMethod("PUT");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("ServiceAuthorization", "Bearer " + serviceToken.get());
            connection.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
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
     * A fee must have a code, a version, a calculated amount of at most two decimal places and, if it has a volume,
     * a positive one, as ccpay requires. ccpay does not require the amount to be positive.
     */
    private static BigDecimal feeAmount(JsonNode fee) {
        for (var field : List.of("code", "version")) {
            if (fee.path(field).asText("").isEmpty()) {
                throw new Rejection(422, field + " should not be empty");
            }
        }
        if (fee.hasNonNull("volume")) {
            var volume = decimal(fee.get("volume"));
            if (volume == null || volume.signum() <= 0 || volume.stripTrailingZeros().scale() > 0) {
                throw new Rejection(422, "volume should be positive");
            }
        }
        var amount = decimal(fee.path("calculated_amount"));
        if (amount == null || amount.stripTrailingZeros().scale() > 2) {
            throw new Rejection(422, "Fee calculated amount is required, with no more than 2 decimal places");
        }
        return money(amount);
    }

    private static BigDecimal amount(JsonNode body) {
        var amount = decimal(body.path("amount"));
        if (amount == null) {
            throw new Rejection(422, "amount can't be Blank");
        }
        if (amount.compareTo(MINIMUM_PAYMENT) < 0) {
            throw new Rejection(422, "amount must be greater than or equal to 0.01");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new Rejection(422, "Payment amount cannot have more than 2 decimal places");
        }
        return money(amount);
    }

    private static BigDecimal money(BigDecimal amount) {
        return amount.setScale(2, java.math.RoundingMode.HALF_UP);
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

    // What UriComponentsBuilder.fromHttpUrl accepts, as ccpay builds the return URL with it: unlike java.net.URI, it
    // takes hosts with underscores.
    private static boolean isHttpUrl(String url) {
        try {
            var components = UriComponentsBuilder.fromUriString(url).build();
            var scheme = components.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && components.getHost() != null && !components.getHost().isBlank();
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

    private static String newPaymentReference() {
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
