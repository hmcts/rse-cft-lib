package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final String RETURN = "http://return.example/pay";

    @Configuration
    @EnableWebFlux
    static class WebConfig {
    }

    private record Callback(String method, String serviceAuthorization, String raw, JsonNode body) {
    }

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final BlockingQueue<Callback> callbacks = new LinkedBlockingQueue<>();
    private final AtomicInteger refusals = new AtomicInteger();
    private volatile java.util.concurrent.CountDownLatch refused = new java.util.concurrent.CountDownLatch(1);
    private Payments payments;
    private AnnotationConfigApplicationContext context;
    private LoopResources loops;
    private DisposableServer runtime;
    private HttpServer service;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        payments = new Payments(() -> new uk.gov.hmcts.rse.ccd.lib.controller.S2S()
            .lease(Map.of("microservice", Payments.CALLBACK_SERVICE)).getBody(), Duration.ofMillis(300));
        context = new AnnotationConfigApplicationContext();
        context.register(WebConfig.class);
        context.getBeanFactory().registerSingleton("paymentApi", new PaymentApi(payments));
        context.getBeanFactory().registerSingleton("paymentWeb", new PaymentWeb(payments));
        context.refresh();
        loops = LoopResources.create("payments-test", 1, true);
        runtime = reactor.netty.http.server.HttpServer.create().port(0).runOn(loops)
            .handle(new ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(context).build()))
            .bindNow();
        base = "http://localhost:" + runtime.port();

        service = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        service.createContext("/payment-update", exchange -> {
            var raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (refusals.getAndDecrement() > 0) {
                exchange.sendResponseHeaders(500, -1);
                refused.countDown();
            } else {
                callbacks.add(new Callback(exchange.getRequestMethod(),
                    exchange.getRequestHeaders().getFirst("ServiceAuthorization"), raw, JSON.readTree(raw)));
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        service.start();
    }

    @AfterEach
    void tearDown() {
        payments.awaitCallbacks(Duration.ofSeconds(10));
        service.stop(0);
        runtime.disposeNow();
        loops.disposeLater().block(Duration.ofSeconds(10));
        context.close();
    }

    @Test
    void confirmedCardPaymentIsReportedPaidWhenItsStatusIsRead() throws Exception {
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
        var confirmed = post(nextUrl + "/confirm", Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(303);
        assertThat(confirmed.headers().firstValue("Location"))
            .hasValue(RETURN + "/" + internalReference + "/confirmation?language=en");
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();

        assertThat(status(internalReference)).isEqualTo("Success");

        var callback = nextCallback();
        assertThat(callback.method()).isEqualTo("PUT");
        assertThat(callback.serviceAuthorization()).startsWith("Bearer ");
        assertThat(JWT.decode(callback.serviceAuthorization().substring("Bearer ".length())).getSubject())
            .isEqualTo("payment_app");
        assertThat(callback.body().get("service_request_reference").asText()).isEqualTo(serviceRequest);
        assertThat(callback.body().get("ccd_case_number").asText()).isEqualTo("1234567890123456");
        assertThat(callback.body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(callback.raw()).contains("\"service_request_amount\":2500.00")
            .contains("\"payment_amount\":2500.00");
        var payment = callback.body().get("payment");
        assertThat(payment.get("payment_reference").asText()).isEqualTo(created.get("payment_reference").asText());
        assertThat(payment.get("payment_method").asText()).isEqualTo("card");
        assertThat(payment.get("case_reference").asText()).isEqualTo("case-ref");

        status(internalReference);
        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(post(nextUrl + "/confirm", Map.of()).statusCode()).isEqualTo(303);
        assertThat(createCardPayment(serviceRequest, "2500.00").statusCode()).isEqualTo(412);
    }

    @Test
    void anInitiatedPaymentIsReportedNotPaid() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        assertThat(status(internalReference)).isEqualTo("Initiated");

        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Not paid");
    }

    @Test
    void declinedCardFailsThePaymentAndIsReportedNotPaid() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var declined = submitCard(nextUrl, "4000000000000002", "Pat Smith");

        assertThat(declined.body()).contains("Your payment has been declined")
            .contains("href=\"" + RETURN + "/" + internalReference + "/confirmation?language=en\"");
        assertThat(post(nextUrl + "/confirm", Map.of()).headers().firstValue("Location"))
            .hasValueSatisfying(location -> assertThat(location).doesNotContain("confirmation"));
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Not paid");
    }

    @Test
    void technicalErrorFailsThePaymentAndIsReportedNotPaid() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var error = submitCard(nextUrl, "4000000000000119", "Pat Smith");

        assertThat(error.body()).contains("We’re experiencing technical problems");
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Not paid");
    }

    @Test
    void cancellingFailsThePaymentAndIsReportedNotPaid() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");

        var cancelled = get(nextUrl + "/cancel");

        assertThat(cancelled.body()).contains("Your payment has been cancelled")
            .contains("href=\"" + RETURN + "/" + internalReference + "/confirmation?language=en\"");
        post(nextUrl + "/confirm", Map.of());
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Not paid");
    }

    @Test
    void paymentIsNotPaidWithoutAnAuthorisedCard() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var confirmed = post(nextUrl + "/confirm", Map.of());

        assertThat(confirmed.headers().firstValue("Location"))
            .hasValue("/payment-web/card-payment/" + internalReference);
        assertThat(status(internalReference)).isEqualTo("Initiated");
    }

    @Test
    void sendsTheUserBackWhenTheFormOrConfirmIsSubmittedAfterThePaymentFinished() throws Exception {
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");
        post(nextUrl + "/confirm", Map.of());

        var again = submitCard(nextUrl, "4242424242424242", "Pat Smith");

        assertThat(again.statusCode()).isEqualTo(303);
        assertThat(again.headers().firstValue("Location"))
            .hasValue(RETURN + "/" + internalReference + "/confirmation?language=en");
        assertThat(post(nextUrl + "/confirm", Map.of()).statusCode()).isEqualTo(303);
    }

    @Test
    void pbaPaymentSucceedsAndCallsTheServiceBack() throws Exception {
        var serviceRequest = createServiceRequest("2500.00");

        var response = post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            pba("2500.0", "k1"));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).contains("\"amount\":2500.00");
        var created = JSON.readTree(response.body());
        assertThat(created.get("status").asText()).isEqualTo("Success");
        var callback = nextCallback();
        assertThat(callback.body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(callback.body().get("payment").get("payment_method").asText()).isEqualTo("payment by account");
        assertThat(callback.body().get("payment").get("account_number").asText()).isEqualTo("PBA0012345");
        assertThat(callback.body().get("payment").get("payment_reference").asText())
            .isEqualTo(created.get("payment_reference").asText());
        assertThat(callback.raw()).contains("\"service_request_amount\":2500.00");
        assertThat(JWT.decode(callback.serviceAuthorization().substring("Bearer ".length())).getSubject())
            .isEqualTo("payment_app");
    }

    @Test
    void repeatingAnIdempotencyKeyGivesTheStoredResponseWithoutAnotherCallback() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var url = base + "/payments/service-request/" + serviceRequest + "/pba-payments";
        var first = post(url, pba("100.00", "same"));
        nextCallback();

        var repeat = post(url, pba("100.00", "same"));
        var differentBody = post(url, pba("55.00", "same"));

        assertThat(repeat.statusCode()).isEqualTo(201);
        assertThat(repeat.body()).isEqualTo(first.body());
        assertThat(differentBody.statusCode()).isEqualTo(201);
        assertThat(differentBody.body()).isEqualTo(first.body());
        assertThat(callbacks.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(post(url, pba("100.00", "another")).statusCode()).isEqualTo(409);
        var other = createServiceRequest("100.00");
        assertThat(post(base + "/payments/service-request/" + other + "/pba-payments", pba("100.00", "same"))
            .statusCode()).isEqualTo(409);
    }

    @Test
    void doesNotRetryACallbackAfterANewerOneForTheServiceRequest() throws Exception {
        refusals.set(1);
        final var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        status(internalReference);
        assertThat(refused.await(10, TimeUnit.SECONDS)).isTrue();
        submitCard(nextUrl, "4242424242424242", "Pat Smith");
        post(nextUrl + "/confirm", Map.of());

        status(internalReference);

        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(callbacks.poll(1, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void retriesACallbackTheServiceRefuses() throws Exception {
        refusals.set(2);

        post(base + "/payments/service-request/" + createServiceRequest("100.00") + "/pba-payments",
            pba("100.00", "k"));

        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Paid");
        assertThat(refusals.get()).isLessThan(0);
    }

    @Test
    void pbaPaymentFailsACardPaymentInProgress() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var nextUrl = nextUrl(createCardPayment(serviceRequest, "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");

        assertThat(post(base + "/payments/service-request/" + serviceRequest + "/pba-payments",
            pba("100.00", "k")).statusCode()).isEqualTo(201);
        nextCallback();

        post(nextUrl + "/confirm", Map.of());
        assertThat(status(internalReference)).isEqualTo("Failed");
        assertThat(nextCallback().body().get("service_request_status").asText()).isEqualTo("Paid");
    }

    @Test
    void checksThePbaAmountBeforeWhetherTheServiceRequestIsPaid() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var nextUrl = nextUrl(createCardPayment(serviceRequest, "100.00"));
        submitCard(nextUrl, "4242424242424242", "Pat Smith");
        post(nextUrl + "/confirm", Map.of());
        var url = base + "/payments/service-request/" + serviceRequest + "/pba-payments";

        assertThat(post(url, pba("99.00", "k1")).statusCode()).isEqualTo(417);
        assertThat(post(url, pba("100.00", "k2")).statusCode()).isEqualTo(412);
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
    void validatesTheBodyBeforeLookingUpTheServiceRequest() throws Exception {
        var unknown = base + "/payments/service-request/2026-0000000000000";

        assertThat(post(unknown + "/card-payments", "{\"currency\": \"GBP\"}").statusCode()).isEqualTo(422);
        assertThat(post(unknown + "/pba-payments", "{\"currency\": \"GBP\"}").statusCode()).isEqualTo(422);
        assertThat(post(unknown + "/pba-payments", pba("100.00", "k")).statusCode()).isEqualTo(404);
    }

    @Test
    void requiresWhatCcpayDoesOfAPbaPayment() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var url = base + "/payments/service-request/" + serviceRequest + "/pba-payments";

        assertThat(post(url, pba("100.00", "k").replace("\"currency\": \"GBP\", ", "")).statusCode()).isEqualTo(422);
        assertThat(post(url, pba("100.00", "k").replace("GBP", "USD")).statusCode()).isEqualTo(422);
        assertThat(post(url, pba("100.001", "k")).statusCode()).isEqualTo(422);
    }

    @Test
    void requiresWhatCcpayDoesOfAServiceRequest() throws Exception {
        var request = """
            {"call_back_url": "http://localhost:1/payment-update", "case_reference": "case-ref",
             "ccd_case_number": "1234567890123456", "hmcts_org_id": "ABC1",
             "case_payment_request": %s,
             "fees": [%s]}""";
        var party = "{\"action\": \"payment\", \"responsible_party\": \"Pat\"}";
        var fee = "{\"code\": \"F1\", \"version\": \"1\", \"calculated_amount\": 10}";

        assertThat(post(base + "/payments/service-request", request.formatted(party, fee)).statusCode())
            .isEqualTo(201);
        assertThat(post(base + "/payments/service-request", request.formatted("{}", fee)).statusCode())
            .isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(party, fee + "," + fee)).statusCode())
            .isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(party,
            "{\"code\": \"F1\", \"version\": \"1\", \"volume\": 0, \"calculated_amount\": 10}")).statusCode())
            .isEqualTo(422);
        assertThat(post(base + "/payments/service-request", request.formatted(party,
            "{\"code\": \"F1\", \"version\": \"1\", \"volume\": 2, \"calculated_amount\": 10}")).statusCode())
            .isEqualTo(201);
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
    void refusesAMalformedReturnUrlButAcceptsHostsWithUnderscores() throws Exception {
        var serviceRequest = createServiceRequest("100.00");

        assertThat(createCardPayment(serviceRequest, "100.00", "not a url").statusCode()).isEqualTo(422);
        assertThat(createCardPayment(serviceRequest, "100.00", "ftp://x.example/a").statusCode()).isEqualTo(422);
        var spaced = createCardPayment(serviceRequest, "100.00", "http://localhost:3000/pay?next=a b");
        final var spacedUrl = nextUrl(spaced);
        submitCard(spacedUrl, "4242424242424242", "Pat Smith");
        assertThat(post(spacedUrl + "/confirm", Map.of()).headers().firstValue("Location")).hasValue(
            "http://localhost:3000/pay?next=a b/" + spacedUrl.substring(spacedUrl.lastIndexOf('/') + 1)
                + "/confirmation&language=en");
        var other = createServiceRequest("100.00");
        assertThat(createCardPayment(other, "99.00", "not a url").statusCode()).isEqualTo(422);
        var underscore = createCardPayment(other, "100.00", "http://my_frontend:3000/pay");
        var nextUrl = nextUrl(underscore);
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        submitCard(nextUrl, "4242424242424242", "Pat Smith");
        assertThat(post(nextUrl + "/confirm", Map.of()).headers().firstValue("Location"))
            .hasValue("http://my_frontend:3000/pay/" + internalReference + "/confirmation?language=en");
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
            pba("\"25.00\"", "k"));
        assertThat(pba.statusCode()).isEqualTo(201);
        assertThat(nextCallback().raw()).contains("\"service_request_amount\":25.00");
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
    void requiresTheCardPaymentFieldsCcpayDoes() throws Exception {
        var serviceRequest = createServiceRequest("100.00");
        var url = base + "/payments/service-request/" + serviceRequest + "/card-payments";

        var missingCurrency = post(url,
            "{\"amount\": 100.00, \"language\": \"en\", \"return-url\": \"http://r.example\"}");
        assertThat(missingCurrency.statusCode()).isEqualTo(422);
        assertThat(missingCurrency.body()).contains("currency can't be Blank");
        assertThat(post(url,
            "{\"amount\": 100.00, \"currency\": \"EUR\", \"language\": \"en\", \"return-url\": \"http://r.example\"}")
            .statusCode()).isEqualTo(422);
        assertThat(post(url, "{\"currency\": \"GBP\", \"language\": \"en\", \"return-url\": \"http://r.example\"}")
            .statusCode()).isEqualTo(422);
        assertThat(post(url, "{\"amount\": 100.00, \"currency\": \"GBP\", \"language\": \"en\"}").statusCode())
            .isEqualTo(422);
    }

    @Test
    void acceptsTheDocumentedMastercardTwoSeriesCards() throws Exception {
        for (var card : new String[] {"222100000000000", "2221000000000009"}) {
            var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
            assertThat(submitCard(nextUrl, card, "Pat Smith").body()).contains("Confirm your payment");
        }
    }

    @Test
    void slowOrRefusingCallbackDoesNotStallOtherRequests() throws Exception {
        refusals.set(3);
        var nextUrl = nextUrl(createCardPayment(createServiceRequest("100.00"), "100.00"));
        final var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);

        var started = System.nanoTime();
        status(internalReference);
        var elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed).isLessThan(Duration.ofMillis(1000));
        assertThat(nextCallback()).isNotNull();
    }

    private Callback nextCallback() throws InterruptedException {
        var callback = callbacks.poll(10, TimeUnit.SECONDS);
        assertThat(callback).as("the callback the service was sent").isNotNull();
        return callback;
    }

    private String pba(String amount, String idempotencyKey) {
        return "{\"amount\": " + amount + ", \"currency\": \"GBP\", \"customer_reference\": \"ref\", "
            + "\"account_number\": \"PBA0012345\", \"idempotency_key\": \"" + idempotencyKey + "\", "
            + "\"organisation_name\": \"Org\"}";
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
        return createCardPayment(serviceRequest, amount, RETURN);
    }

    private HttpResponse<String> createCardPayment(String serviceRequest, String amount, String returnUrl)
        throws Exception {
        return post(base + "/payments/service-request/" + serviceRequest + "/card-payments",
            JSON.writeValueAsString(Map.of("amount", new BigDecimal(amount), "currency", "GBP",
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
