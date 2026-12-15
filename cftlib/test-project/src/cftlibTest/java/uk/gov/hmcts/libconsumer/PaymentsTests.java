package uk.gov.hmcts.libconsumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import lombok.SneakyThrows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import uk.gov.hmcts.rse.ccd.lib.test.CftlibTest;

/**
 * The payments feature's stand-ins for the payment service and GOV.UK Pay: a service request is paid with a card on the
 * hosted pages, and the service is called back.
 */
// The same context as LibConsumerApplicationTests, which Spring reuses rather than starting another on the same port.
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentsTests extends CftlibTest {

    // cftlib's runtime, on the S2S port this project sets.
    private static final String RUNTIME = "http://localhost:7431";

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final Gson gson = new Gson();
    private final BlockingQueue<JsonObject> callbacks = new LinkedBlockingQueue<>();
    private HttpServer service;

    @BeforeAll
    @SneakyThrows
    void startService() {
        service = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        service.createContext("/payment-update", exchange -> {
            callbacks.add(gson.fromJson(new String(exchange.getRequestBody().readAllBytes()), JsonObject.class));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        service.start();
    }

    @AfterAll
    void stopService() {
        service.stop(0);
    }

    @Test
    @SneakyThrows
    void aServiceRequestPaidWithACardCallsTheServiceBack() {
        var created = send("POST", "/payments/service-request", """
            {"call_back_url": "http://localhost:%d/payment-update", "case_reference": "ref",
             "ccd_case_number": "1234567890123456", "hmcts_org_id": "ABC1",
             "case_payment_request": {"action": "payment", "responsible_party": "Pat"},
             "fees": [{"code": "FEE1", "version": "1", "calculated_amount": 25.00, "volume": 1}]}"""
            .formatted(service.getAddress().getPort()));
        assertThat(created.statusCode(), equalTo(201));
        var serviceRequest = gson.fromJson(created.body(), JsonObject.class).get("service_request_reference")
            .getAsString();

            "{\"amount\": 25.00, \"currency\": \"GBP\", \"language\": \"en\", "
                + "\"return-url\": \"http://x.example/pay\"}");
            "{\"amount\": 25.00, \"currency\": \"GBP\", \"language\": \"en\", \"return-url\": \"http://x.example/pay\"}");
        var nextUrl = gson.fromJson(card.body(), JsonObject.class).get("next_url").getAsString();
        assertThat(nextUrl, startsWith(RUNTIME + "/payment-web/card-payment/"));
        assertThat(http.send(HttpRequest.newBuilder(URI.create(nextUrl)).build(),
            HttpResponse.BodyHandlers.ofString()).body(), containsString("Enter card details"));

        post(nextUrl, "cardNo=4444333322221111&cardholderName=Pat");
        var confirmed = post(nextUrl + "/confirm", "");

        assertThat(confirmed.statusCode(), equalTo(303));
        // As in ccpay, the service is called back when the payment's status is read.
        var internalReference = nextUrl.substring(nextUrl.lastIndexOf('/') + 1);
        var status = http.send(HttpRequest.newBuilder(
            URI.create(RUNTIME + "/payments/card-payments/" + internalReference + "/status")).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(gson.fromJson(status.body(), JsonObject.class).get("status").getAsString(), equalTo("Success"));
        var callback = callbacks.poll(10, TimeUnit.SECONDS);
        assertThat("the callback the service was sent", callback, notNullValue());
        assertThat(callback.get("service_request_reference").getAsString(), equalTo(serviceRequest));
        assertThat(callback.get("service_request_status").getAsString(), equalTo("Paid"));
    }

    @SneakyThrows
    private HttpResponse<String> send(String method, String path, String json) {
        return http.send(HttpRequest.newBuilder(URI.create(RUNTIME + path))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @SneakyThrows
    private HttpResponse<String> post(String url, String form) {
        return http.send(HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
