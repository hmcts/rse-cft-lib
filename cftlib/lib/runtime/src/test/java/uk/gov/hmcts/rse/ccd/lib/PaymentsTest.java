package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.auth0.jwt.JWT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.DisposableServer;
import reactor.netty.resources.LoopResources;
import uk.gov.hmcts.rse.ccd.lib.controller.PaymentApi;
import uk.gov.hmcts.rse.ccd.lib.controller.PaymentWeb;

/**
 * The payment stand-ins over HTTP, with a service's callback endpoint of the test's own.
 */
class PaymentsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Configuration
    @EnableWebFlux
    static class WebConfig {
    }

    private record Callback(String method, String serviceAuthorization, JsonNode body) {
    }

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final BlockingQueue<Callback> callbacks = new LinkedBlockingQueue<>();
    private AnnotationConfigApplicationContext context;
    private DisposableServer runtime;
    private HttpServer service;
    private volatile long callbackDelayMillis;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        var payments = new Payments();
        context = new AnnotationConfigApplicationContext();
        context.register(WebConfig.class);
        context.getBeanFactory().registerSingleton("paymentApi", new PaymentApi(payments));
        context.getBeanFactory().registerSingleton("paymentWeb", new PaymentWeb(payments));
        context.refresh();
        runtime = reactor.netty.http.server.HttpServer.create().port(0)
            .runOn(LoopResources.create("payments-test", 1, true))
            .handle(new ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(context).build()))
            .bindNow();
        base = "http://localhost:" + runtime.port();

        service = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        service.createContext("/payment-update", exchange -> {
            var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            try {
                Thread.sleep(callbackDelayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            callbacks.add(new Callback(exchange.getRequestMethod(),
                exchange.getRequestHeaders().getFirst("ServiceAuthorization"), body));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        service.start();
    }

    @AfterEach
    void tearDown() {
        service.stop(0);
        runtime.disposeNow();
        context.close();
    }

    @Test
    void confirmedCardPaymentCallsTheServiceBack() throws Exception {
        var serviceRequest = createServiceRequest("2500.00");
        var card = createCardPayment(serviceRequest, "2500.00");

        assertThat(card.statusCode()).isEqualTo(201);
        var created = JSON.readTree(card.body());
        assertThat(created.get("status").asText()).isEqualTo("Initiated");
        assertThat(created.get("payment_reference").asText()).matches("RC-\\d{4}-\\d{4}-\\d{4}-\\d{4}");
        var nextUrl = created.get("next_url").asText();
        assertThat(nextUrl).startsWith(base + "/payment-web/card-payment/");
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var page = get(nextUrl);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Type")).hasValueSatisfying(type ->
            assertThat(type).startsWith("text/html"));
        assertThat(page.body()).contains("Enter card details").contains("£2,500.00");
        assertThat(get(base + "/payment-web/assets/govuk-frontend.min.css").body()).contains("govuk-button");
        assertThat(get(base + "/payment-web/assets/card-details.js").statusCode()).isEqualTo(200);

        var review = submitCard(nextUrl, "4444333322221111", "Pat Smith");
        assertThat(review.body()).contains("Confirm your payment").contains("************1111").contains("Pat Smith");
        assertThat(status(internalReference)).isEqualTo("Initiated");
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();

        var confirmed = post(nextUrl + "/confirm", Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(303);
        assertThat(confirmed.headers().firstValue("Location"))
            .hasValue("http://return.example/pay/" + internalReference + "/confirmation?language=en");
        assertThat(status(internalReference)).isEqualTo("Success");

        var callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertThat(callback).isNotNull();
        assertThat(callback.method()).isEqualTo("PUT");
        assertThat(callback.serviceAuthorization()).startsWith("Bearer ");
        assertThat(JWT.decode(callback.serviceAuthorization().substring("Bearer ".length())).getSubject())
            .isEqualTo("payment_app");
        assertThat(callback.body().get("service_request_reference").asText()).isEqualTo(serviceRequest);
        assertThat(callback.body().get("ccd_case_number").asText()).isEqualTo("1234567890123456");
        assertThat(callback.body().get("service_request_amount").decimalValue()).isEqualByComparingTo("2500.00");
        assertThat(callback.body().get("service_request_status").asText()).isEqualTo("Paid");
        var payment = callback.body().get("payment");
        assertThat(payment.get("payment_reference").asText()).isEqualTo(created.get("payment_reference").asText());
        assertThat(payment.get("payment_method").asText()).isEqualTo("card");
        assertThat(payment.get("payment_amount").decimalValue()).isEqualByComparingTo("2500.00");
        assertThat(payment.get("case_reference").asText()).isEqualTo("case-ref");

        assertThat(post(nextUrl + "/confirm", Map.of()).statusCode()).isEqualTo(303);
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(createCardPayment(serviceRequest, "2500.00").statusCode()).isEqualTo(412);
    }

    @Test
    void declinedCardFailsThePaymentWithoutACallback() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var declined = submitCard(nextUrl, "4000000000000002", "Pat Smith");

        assertThat(declined.body()).contains("Your payment has been declined")
            .contains("href=\"http://return.example/pay/" + internalReference + "/confirmation?language=en\"");
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(post(nextUrl + "/confirm", Map.of()).headers().firstValue("Location"))
            .hasValueSatisfying(location -> assertThat(location).doesNotContain("confirmation"));
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void technicalErrorFailsThePaymentWithoutACallback() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var error = submitCard(nextUrl, "4000000000000119", "Pat Smith");

        assertThat(error.body()).contains("We’re experiencing technical problems");
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void cancellingFailsThePaymentWithoutACallback() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");

        var cancelled = get(nextUrl + "/cancel");

        assertThat(cancelled.body()).contains("Your payment has been cancelled")
            .contains("href=\"http://return.example/pay/" + internalReference + "/confirmation?language=en\"");
        assertThat(status(internalReference)).isEqualTo("Failed");
        post(nextUrl + "/confirm", Map.of());
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void paymentIsNotPaidWithoutAnAuthorisedCard() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));

        var confirmed = post(nextUrl + "/confirm", Map.of());

        assertThat(confirmed.headers().firstValue("Location")).hasValue(
            "/payment-web/card-payment/" + nextUrl.substring(nextUrl.lastIndexOf('/') + 1));
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void pbaPaymentSucceedsAndCallsTheServiceBack() throws Exception {
        var serviceRequest = createServiceRequest("2500.00");

        var response = post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            """
            {"amount": 2500.00, "currency": "GBP", "customer_reference": "ref", "account_number": "PBA0012345",
             "idempotency_key": "key-1", "organisation_name": "Org"}""");

        assertThat(response.statusCode()).isEqualTo(201);
        var created = JSON.readTree(response.body());
        assertThat(created.get("status").asText()).isEqualTo("Success");
        assertThat(created.get("payment_reference").asText()).startsWith("RC-");
        var callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertThat(callback).isNotNull();
        assertThat(callback.body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(callback.body().get("payment").get("payment_method").asText()).isEqualTo("payment by account");
        assertThat(callback.body().get("payment").get("account_number").asText()).isEqualTo("PBA0012345");
        assertThat(callback.body().get("payment").get("payment_reference").asText())
            .isEqualTo(created.get("payment_reference").asText());
        assertThat(JWT.decode(callback.serviceAuthorization().substring("Bearer ".length())).getSubject())
            .isEqualTo("payment_app");
        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            "{\"amount\": 2500.00, \"customer_reference\": \"r\", \"account_number\": \"PBA1\", "
                + "\"idempotency_key\": \"key-2\", \"organisation_name\": \"Org\"}").statusCode()).isEqualTo(412);
    }

    @Test
    void refusesWhatTheRealServiceWould() throws Exception {
        var serviceRequest = createServiceRequest("100.00");

        assertThat(createCardPayment(serviceRequest, "99.00").statusCode()).isEqualTo(417);
        assertThat(createCardPayment("2026-0000000000000", "100.00").statusCode()).isEqualTo(404);
        assertThat(post(base + "/payments/service-request", "{\"ccd_case_number\": \"123\"}").statusCode())
            .isEqualTo(422);
        assertThat(get(base + "/payments/card-payments/unknown/status").statusCode()).isEqualTo(404);
        assertThat(get(base + "/payment-web/card-payment/unknown").statusCode()).isEqualTo(404);
        assertThat(get(base + "/payments/health").body()).contains("UP");
    }

    @Test
    void escapesWhatTheUserTypedAndWhatTheServiceSent() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00",
            "http://return.example/pay?a=1&b='x'"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var review = submitCard(nextUrl, "4242424242424242", "<script>alert('x')</script>");
        assertThat(review.body()).doesNotContain("<script>alert").contains("&lt;script&gt;alert(&#39;x&#39;)");

        var cancelled = get(nextUrl + "/cancel");
        assertThat(cancelled.body()).doesNotContain("b='x'")
            .contains("a=1&amp;b=&#39;x&#39;/" + internalReference + "/confirmation&amp;language=en");
    }

    @Test
    void returnsTheUserWithTheLanguageAsCcpayDoes() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var welsh = post(base + "/payments/service-request/" + serviceRequest + "/card-payments",
            "{\"amount\": 100.00, \"currency\": \"GBP\", \"language\": \"CY\", \"return-url\": \"https://x.example/a\"}");
        var nextUrl = nextUrl(welsh);
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        assertThat(get(nextUrl + "/cancel").body())
            .contains("href=\"https://x.example/a/" + internalReference + "/confirmation?language=cy\"");
        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/card-payments",
            "{\"amount\": 100.00, \"currency\": \"GBP\", \"return-url\": \"https://x.example/a\"}").statusCode())
            .isEqualTo(422);
    }

    @Test
    void refusesAMalformedReturnUrlWhenThePaymentIsCreated() throws Exception {
        var serviceRequest = createServiceRequest("100.00");

        assertThat(createCardPayment(serviceRequest, "100.00", "not a url").statusCode()).isEqualTo(422);
        assertThat(createCardPayment(serviceRequest, "100.00", "ftp://x.example/a").statusCode()).isEqualTo(422);
    }

    @Test
    void acceptsAmountsAsNumericStringsAsCcpayDoes() throws Exception {
        var created = post(base + "/payments/service-request", """
            {"call_back_url": "http://localhost:%d/payment-update", "case_reference": "case-ref",
             "ccd_case_number": "1234567890123456", "hmcts_org_id": "ABC1",
             "case_payment_request": {"action": "payment", "responsible_party": "Pat Smith"},
             "fees": [{"code": "FEE0001", "version": "1", "calculated_amount": "25.00", "volume": 1}]}"""
            .formatted(service.getAddress().getPort()));
        var serviceRequest = JSON.readTree(created.body()).get("service_request_reference").asText();

        var card = post(base + "/payments/service-request/" + serviceRequest + "/card-payments",
            "{\"amount\": \"25.00\", \"currency\": \"GBP\", \"language\": \"en\", \"return-url\": \"http://r.example\"}");

        assertThat(card.statusCode()).isEqualTo(201);
        var pba = post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            "{\"amount\": \"25.00\", \"customer_reference\": \"r\", \"account_number\": \"PBA1\", "
                + "\"idempotency_key\": \"k\", \"organisation_name\": \"Org\"}");
        assertThat(pba.statusCode()).isEqualTo(201);
        assertThat(callbacks.poll(5, TimeUnit.SECONDS).body().get("service_request_amount").decimalValue())
            .isEqualByComparingTo("25.00");
    }

    @Test
    void pbaPaymentFailsACardPaymentInProgressAndIsNotPaidTwice() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var nextUrl = nextUrl(createCardPayment(serviceRequest, "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");

        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            "{\"amount\": 100.00, \"customer_reference\": \"r\", \"account_number\": \"PBA1\", "
                + "\"idempotency_key\": \"k\", \"organisation_name\": \"Org\"}").statusCode()).isEqualTo(201);
        assertThat(callbacks.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(status(internalReference)).isEqualTo("Failed");

        post(nextUrl + "/confirm", Map.of());

        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(callbacks.poll(500, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void acceptsTheDocumentedMastercardTwoSeriesCards() throws Exception {
        for (var card : new String[] {"222100000000000", "2221000000000009"}) {
            var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
            assertThat(submitCard(nextUrl, card, "Pat Smith").body()).contains("Confirm your payment");
        }
    }

    @Test
    void slowCallbackDoesNotStallOtherRequests() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");
        callbackDelayMillis = 2000;

        final var confirming = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return post(nextUrl + "/confirm", Map.of());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(500);
        var started = System.nanoTime();
        var polled = get(base + "/payments/health");
        var elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(polled.statusCode()).isEqualTo(200);
        assertThat(elapsed).isLessThan(Duration.ofMillis(1000));
        assertThat(confirming.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(303);
        assertThat(callbacks.poll(1, TimeUnit.SECONDS)).isNotNull();
        assertThat(status(internalReference)).isEqualTo("Success");
    }

    @Test
    void checksThePbaAmountBeforeWhetherTheServiceRequestIsPaid() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var pba = "{\"amount\": %s, \"customer_reference\": \"r\", \"account_number\": \"PBA1\", "
            + "\"idempotency_key\": \"k\", \"organisation_name\": \"Org\"}";
        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            pba.formatted("100.00")).statusCode()).isEqualTo(201);

        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            pba.formatted("99.00")).statusCode()).isEqualTo(417);
        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            pba.formatted("100.00")).statusCode()).isEqualTo(412);
    }

    @Test
    void refusesAFeeWithoutANumericCalculatedAmount() throws Exception {
        var request = """
            {"call_back_url": "http://localhost:1/payment-update", "case_reference": "case-ref",
             "ccd_case_number": "1234567890123456", "hmcts_org_id": "ABC1",
             "case_payment_request": {"action": "payment", "responsible_party": "Pat Smith"},
             "fees": [%s]}""";

        assertThat(post(base + "/payments/service-request",
            request.formatted("{\"code\": \"F\", \"version\": \"1\", \"volume\": 1}")).statusCode()).isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(
            "{\"code\": \"F\", \"version\": \"1\", \"calculated_amount\": \"abc\"}")).statusCode()).isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(
            "{\"code\": \"F\", \"version\": \"1\", \"calculated_amount\": 1.234}")).statusCode()).isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(
            "{\"code\": \"\", \"version\": \"1\", \"calculated_amount\": 1}")).statusCode()).isEqualTo(422);
    }

    @Test
    void addsTheLanguageToAReturnUrlThatHasAQuery() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00",
            "http://return.example/pay?a=1"));
        var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        assertThat(get(nextUrl + "/cancel").body()).contains(
            "href=\"http://return.example/pay?a=1/" + internalReference + "/confirmation&amp;language=en\"");
    }

    @Test
    void requiresTheCardPaymentFieldsCcpayDoes() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var url = base + "/payments/service-request/" + serviceRequest + "/card-payments";

        var missingCurrency = post(url,
            "{\"amount\": 100.00, \"language\": \"en\", \"return-url\": \"http://r.example\"}");
        assertThat(missingCurrency.statusCode()).isEqualTo(422);
        assertThat(missingCurrency.body()).contains("currency can't be Blank");
        assertThat(post(url, "{\"currency\": \"GBP\", \"language\": \"en\", \"return-url\": \"http://r.example\"}")
            .statusCode()).isEqualTo(422);
        assertThat(post(url, "{\"amount\": 100.00, \"currency\": \"GBP\", \"language\": \"en\"}").statusCode())
            .isEqualTo(422);
    }

    private String createServiceRequest(String amount) throws Exception {
        var response = post(base + "/payments/service-request", """
            {"call_back_url": "http://localhost:%d/payment-update", "case_reference": "case-ref",
             "ccd_case_number": "1234567890123456", "hmcts_org_id": "ABC1",
             "case_payment_request": {"action": "payment", "responsible_party": "Pat Smith"},
             "fees": [{"code": "FEE0001", "version": "1", "calculated_amount": %s, "volume": 1}]}"""
            .formatted(service.getAddress().getPort(), amount));
        assertThat(response.statusCode()).isEqualTo(201);
        var reference = JSON.readTree(response.body()).get("service_request_reference").asText();
        assertThat(reference).matches("\\d{4}-\\d{13}");
        return reference;
    }

    private HttpResponse<String> createCardPayment(String serviceRequest, String amount) throws Exception {
        return createCardPayment(serviceRequest, amount, "http://return.example/pay");
    }

    private HttpResponse<String> createCardPayment(String serviceRequest, String amount, String returnUrl)
        throws Exception {
        return post(base + "/payments/service-request/" + serviceRequest + "/card-payments",
            JSON.writeValueAsString(Map.of("amount", new java.math.BigDecimal(amount), "currency", "GBP",
                "language", "en", "return-url", returnUrl)));
    }

    private String nextUrl(HttpResponse<String> cardPayment) throws Exception {
        assertThat(cardPayment.statusCode()).isEqualTo(201);
        return JSON.readTree(cardPayment.body()).get("next_url").asText();
    }

    private HttpResponse<String> submitCard(String cardUrl, String cardNo, String name) throws Exception {
        var form = new LinkedHashMap<String, String>();
        form.put("cardNo", cardNo);
        form.put("expiryMonth", "12");
        form.put("expiryYear", "2099");
        form.put("cardholderName", name);
        form.put("cvc", "123");
        form.put("addressLine1", "1 High Street");
        form.put("addressCity", "London");
        form.put("addressPostcode", "SW1A 1AA");
        form.put("email", "pat@example.com");
        return post(cardUrl, form);
    }

    private String status(String internalReference) throws Exception {
        return JSON.readTree(get(base + "/payments/card-payments/" + internalReference + "/status").body())
            .get("status").asText();
    }

    private HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String url, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String url, Map<String, String> form) throws Exception {
        var body = form.entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
        return http.send(HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
