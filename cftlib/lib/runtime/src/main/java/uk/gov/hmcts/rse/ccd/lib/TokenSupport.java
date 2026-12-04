package uk.gov.hmcts.rse.ccd.lib;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.google.gson.Gson;
import lombok.SneakyThrows;
import org.apache.commons.codec.binary.Base32;

/**
 * Tokens cftlib asks IDAM and the service auth provider for, cached until shortly before they expire, and the retry
 * rules for getting them.
 */
final class TokenSupport {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    // A token is replaced this long before it expires, so one in use is not rejected on its way.
    static final Duration EXPIRY_MARGIN = Duration.ofSeconds(60);
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(5);

    private TokenSupport() {
    }

    record CachedToken(String value, Instant expiresAt) {
    boolean usable(Instant now) {
        return now.isBefore(expiresAt.minus(EXPIRY_MARGIN));
    }

    // The value is a credential.
    @Override
    public String toString() {
        return "CachedToken[expiresAt=" + expiresAt + "]";
    }
    }

    interface Attempt<T> {
        T get() throws Exception;
    }

    /**
     * The service refused the user, client or secret, which retrying will not change.
     */
    static class RefusedException extends IllegalStateException {
        RefusedException(String message) {
            super(message);
        }
    }

    static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * Whether retrying could change the answer. A 4xx other than a timeout or throttling is a refusal.
     */
    static boolean refused(int status) {
        return status >= 400 && status < 500 && status != 408 && status != 429;
    }

    /**
     * Try again with backoff, as a service can be briefly unavailable as a pod starts, until a refusal or the timeout.
     */
    @SneakyThrows
    static <T> T retrying(String failure, Duration timeout, Duration firstDelay, Attempt<T> attempt) {
        var deadline = System.nanoTime() + timeout.toNanos();
        var delay = firstDelay;
        while (true) {
            try {
                return attempt.get();
            } catch (RefusedException e) {
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure + ": interrupted", e);
            } catch (Exception e) {
                if (System.nanoTime() + delay.toNanos() > deadline) {
                    throw new IllegalStateException(failure + " within " + timeout + ": " + e.getMessage(), e);
                }
                System.out.println("**** Cftlib is waiting, as " + failure + ": " + e.getMessage());
                try {
                    TimeUnit.MILLISECONDS.sleep(delay.toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure + ": interrupted while waiting to retry", interrupted);
                }
                delay = delay.multipliedBy(2).compareTo(Duration.ofSeconds(10)) > 0
                    ? Duration.ofSeconds(10) : delay.multipliedBy(2);
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String body) {
        try {
            var parsed = new Gson().fromJson(body, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * A lease of a service token from the service auth provider, for a service whose one time password secret is given.
     */
    @SneakyThrows
    static CachedToken leaseS2sToken(HttpClient http, String s2sUrl, String microservice, String secret,
                                     Instant now) {
        var body = new Gson().toJson(Map.of("microservice", microservice,
            "oneTimePassword", totp(secret, now.getEpochSecond())));
        var response = http.send(HttpRequest.newBuilder(URI.create(s2sUrl + "/lease"))
                .header("Content-Type", "application/json")
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        var status = response.statusCode();
        var token = response.body() == null ? "" : response.body().trim();
        if (status != 200 || token.isEmpty()) {
            var message = "The service auth provider would not lease a token for " + microservice + ": " + status;
            throw refused(status) || status == 200
                ? new RefusedException(message + ". Check its one time password secret.")
                : new IllegalStateException(message);
        }
        return new CachedToken(token, jwtExpiry(token, now));
    }

    // A JWT's exp claim, or a short lifetime for a token that is not one.
    static Instant jwtExpiry(String jwt, Instant now) {
        try {
            var payload = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
            var exp = parseObject(payload).get("exp");
            if (exp instanceof Number n) {
                return Instant.ofEpochSecond(n.longValue());
            }
        } catch (RuntimeException e) {
            // Not a JWT.
        }
        return now.plus(DEFAULT_LIFETIME);
    }

    /**
     * The service auth provider's one time password: RFC 6238 with a base32 secret, a 30 second step and 6 digits.
     */
    @SneakyThrows
    static String totp(String base32Secret, long epochSeconds) {
        var mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(new Base32().decode(base32Secret.trim().replace(" ", "")), "HmacSHA1"));
        var hash = mac.doFinal(ByteBuffer.allocate(8).putLong(epochSeconds / 30).array());
        var offset = hash[hash.length - 1] & 0xf;
        var binary = ((hash[offset] & 0x7f) << 24) | ((hash[offset + 1] & 0xff) << 16)
            | ((hash[offset + 2] & 0xff) << 8) | (hash[offset + 3] & 0xff);
        return String.format("%06d", binary % 1_000_000);
    }
}
