package uk.gov.hmcts.rse.ccd.lib.controller;

import java.net.URI;
import java.time.Year;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import uk.gov.hmcts.rse.ccd.lib.PaymentPages;
import uk.gov.hmcts.rse.ccd.lib.Payments;

/**
 * A stand-in for GOV.UK Pay's hosted card pages, with the payments feature, which the next_url of a card payment
 * made through {@link PaymentApi} opens. The user enters a card, confirms the payment and goes back to the
 * service's return URL, or cancels. The cards are GOV.UK Pay's sandbox's.
 */
@Conditional(PaymentsOnly.class)
@RestController
@RequestMapping(PaymentWeb.PATH)
public class PaymentWeb {

    public static final String PATH = "/payment-web";

    private static final String HTML = "text/html;charset=UTF-8";

    private final Payments payments;

    public PaymentWeb(Payments payments) {
        this.payments = payments;
    }

    /**
     * The base of the hosted pages' URLs, which RSE_LIB_PAYMENTS_WEB_URL sets when the user's browser reaches the
     * runtime by another address than the service does. Otherwise it is the address the request came in on.
     */
    public static String webBase(ServerWebExchange exchange) {
        var configured = System.getenv("RSE_LIB_PAYMENTS_WEB_URL");
        if (configured != null && !configured.isBlank()) {
            return configured.trim().replaceAll("/+$", "");
        }
        var uri = exchange.getRequest().getURI();
        return uri.getScheme() + "://" + uri.getAuthority();
    }

    @GetMapping(value = "/assets/govuk-frontend.min.css", produces = "text/css")
    public ResponseEntity<String> stylesheet() {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "max-age=86400")
            .body(PaymentPages.asset("govuk-frontend.min.css"));
    }

    @GetMapping(value = "/assets/card-details.js", produces = "text/javascript")
    public String script() {
        return PaymentPages.asset("card-details.js");
    }

    @GetMapping(value = "/card-payment/{reference}", produces = HTML)
    public ResponseEntity<String> cardDetails(@PathVariable("reference") String reference) {
        var payment = payments.cardPayment(reference);
        if (!Payments.INITIATED.equals(payment.status())) {
            return redirect(payment);
        }
        return html(PaymentPages.page("Enter card details", "card-details", Map.of(
            "reference", reference,
            "amount", amount(payment),
            "exampleYear", String.format("%02d", (Year.now().getValue() + 3) % 100))));
    }

    @PostMapping(value = "/card-payment/{reference}", produces = HTML)
    public Mono<ResponseEntity<String>> submitCard(ServerWebExchange exchange,
                                                   @PathVariable("reference") String reference) {
        return exchange.getFormData().map(form -> {
            var payment = payments.cardPayment(reference);
            var outcome = payments.submitCard(reference, form.getFirst("cardNo"));
            var values = Map.of("returnUrl", payment.returnTo());
            return switch (outcome) {
                case AUTHORISED -> html(PaymentPages.page("Confirm your payment", "confirm", confirmValues(
                    reference, payment, form)));
                case DECLINED -> html(PaymentPages.page("There was a problem with your payment", "declined", values));
                case ERROR -> html(PaymentPages.page("We’re experiencing technical problems",
                    "technical-problems", values));
            };
        });
    }

    @PostMapping("/card-payment/{reference}/confirm")
    public Mono<ResponseEntity<String>> confirm(@PathVariable("reference") String reference) {
        // The service is called back before the user is sent to it, which blocks, so not on the event loop.
        return Mono.fromCallable(() -> payments.confirm(reference)).subscribeOn(Schedulers.boundedElastic())
            .map(payment -> Payments.SUCCESS.equals(payment.status())
                ? redirect(payment)
                : ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(PATH + "/card-payment/" + reference)).<String>build());
    }

    @GetMapping(value = "/card-payment/{reference}/cancel", produces = HTML)
    public ResponseEntity<String> cancel(@PathVariable("reference") String reference) {
        var payment = payments.cancel(reference);
        if (Payments.SUCCESS.equals(payment.status())) {
            return redirect(payment);
        }
        return html(PaymentPages.page("Your payment has been cancelled", "cancelled",
            Map.of("returnUrl", payment.returnTo())));
    }

    @ExceptionHandler(Payments.Rejection.class)
    public ResponseEntity<String> rejected(Payments.Rejection rejection) {
        return ResponseEntity.status(rejection.status()).contentType(MediaType.parseMediaType(HTML))
            .body(PaymentPages.page("Page not found", "not-found", Map.of()));
    }

    private static Map<String, String> confirmValues(String reference, Payments.CardPayment payment,
                                                     MultiValueMap<String, String> form) {
        var digits = form.getFirst("cardNo") == null ? "" : form.getFirst("cardNo").replaceAll("\\D", "");
        var address = Stream.of("addressLine1", "addressLine2", "addressCity", "addressPostcode", "addressCountry")
            .map(form::getFirst)
            .filter(part -> part != null && !part.isBlank())
            .collect(Collectors.joining(", "));
        return Map.of(
            "reference", reference,
            "amount", amount(payment),
            "lastFour", digits.substring(Math.max(0, digits.length() - 4)),
            "expiryMonth", orEmpty(form, "expiryMonth"),
            "expiryYear", orEmpty(form, "expiryYear"),
            "cardholderName", orEmpty(form, "cardholderName"),
            "address", address,
            "email", orEmpty(form, "email"));
    }

    private static String orEmpty(MultiValueMap<String, String> form, String name) {
        var value = form.getFirst(name);
        return value == null ? "" : value;
    }

    private static String amount(Payments.CardPayment payment) {
        return String.format(Locale.UK, "%,.2f", payment.amount());
    }

    private static ResponseEntity<String> html(String page) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(HTML)).body(page);
    }

    private static ResponseEntity<String> redirect(Payments.CardPayment payment) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(payment.returnTo())).build();
    }
}
