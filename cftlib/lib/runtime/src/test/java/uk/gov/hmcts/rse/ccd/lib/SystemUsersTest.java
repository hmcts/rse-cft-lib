package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

class SystemUsersTest {

    private static final Map<String, String> LOCAL = Map.of("RSE_LIB_AUTH-MODE", "localAuth");

    @Test
    void localAuthKeepsTheUsersTheSimulatorGetsWhateverTheEnvironmentSays() {
        var env = Map.of("RSE_LIB_AUTH-MODE", "localAuth", "RSE_LIB_WA_SYSTEM_USERNAME", "someone@aat",
            "RSE_LIB_WA_SYSTEM_PASSWORD", "secret");

        assertThat(SystemUsers.wa(env)).isEqualTo(new SystemUsers.Credentials("wa-system-user@cftlib.local",
            "password"));
        assertThat(SystemUsers.hmc(LOCAL)).isEqualTo(new SystemUsers.Credentials("hmc-system-user@cftlib.local",
            "password"));
        assertThat(SystemUsers.hmcClient(LOCAL)).isEqualTo(new SystemUsers.Credentials("hmi", "hmi"));
    }

    @Test
    void aatAuthTakesTheUsersFromTheEnvironment() {
        var env = Map.of("RSE_LIB_WA_SYSTEM_USERNAME", " wa@aat ", "RSE_LIB_WA_SYSTEM_PASSWORD", "wa-secret",
            "RSE_LIB_HMC_SYSTEM_USERNAME", "hmc@aat", "RSE_LIB_HMC_SYSTEM_PASSWORD", "hmc-secret",
            "RSE_LIB_HMC_IDAM_CLIENT_ID", "client", "RSE_LIB_HMC_IDAM_CLIENT_SECRET", "client-secret");

        assertThat(SystemUsers.wa(env)).isEqualTo(new SystemUsers.Credentials("wa@aat", "wa-secret"));
        assertThat(SystemUsers.hmc(env)).isEqualTo(new SystemUsers.Credentials("hmc@aat", "hmc-secret"));
        assertThat(SystemUsers.hmcClient(env)).isEqualTo(new SystemUsers.Credentials("client", "client-secret"));
    }

    @Test
    void aatAuthFailsClearlyWithoutTheCredentials() {
        assertThatThrownBy(() -> SystemUsers.wa(Map.of("RSE_LIB_WA_SYSTEM_USERNAME", "wa@aat")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("RSE_LIB_WA_SYSTEM_USERNAME and RSE_LIB_WA_SYSTEM_PASSWORD")
            .hasMessageContaining("AuthMode.AAT");
        assertThatThrownBy(() -> SystemUsers.hmc(Map.of("RSE_LIB_HMC_SYSTEM_USERNAME", " ",
            "RSE_LIB_HMC_SYSTEM_PASSWORD", "x"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SystemUsers.hmcClient(Map.of())).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("RSE_LIB_HMC_IDAM_CLIENT_ID");
    }

    @Test
    void waSignsInWithItsOwnIdamClient() {
        assertThat(SystemUsers.waClient(LOCAL)).isEqualTo(new SystemUsers.Credentials("wa", "something"));
        assertThat(SystemUsers.waClient(Map.of("RSE_LIB_WA_IDAM_CLIENT_ID", "wa-aat",
            "RSE_LIB_WA_IDAM_CLIENT_SECRET", "s"))).isEqualTo(new SystemUsers.Credentials("wa-aat", "s"));
        assertThatThrownBy(() -> SystemUsers.waClient(Map.of())).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("RSE_LIB_WA_IDAM_CLIENT_ID and RSE_LIB_WA_IDAM_CLIENT_SECRET");
    }

    @Test
    void setsTheCredentialsTheServicesReadAsConfiguration() {
        var keys = new String[] {"RSE_LIB_WA_SYSTEM_USERNAME", "RSE_LIB_WA_SYSTEM_PASSWORD",
            "RSE_LIB_HMC_SYSTEM_USERNAME", "RSE_LIB_HMC_SYSTEM_PASSWORD", "RSE_LIB_WA_IDAM_CLIENT_ID",
            "RSE_LIB_WA_IDAM_CLIENT_SECRET"};
        try {
            LibRunner.setSystemUserProperties(Map.of("RSE_LIB_FEATURES", "wa,hmc", "RSE_LIB_AUTH-MODE", "localAuth"));

            assertThat(System.getProperty("RSE_LIB_WA_SYSTEM_USERNAME")).isEqualTo("wa-system-user@cftlib.local");
            assertThat(System.getProperty("RSE_LIB_HMC_SYSTEM_PASSWORD")).isEqualTo("password");
            assertThat(System.getProperty("RSE_LIB_WA_IDAM_CLIENT_ID")).isEqualTo("wa");

            assertThatThrownBy(() -> LibRunner.setSystemUserProperties(Map.of("RSE_LIB_FEATURES", "wa")))
                .isInstanceOf(IllegalStateException.class);
        } finally {
            for (var key : keys) {
                System.clearProperty(key);
            }
        }
    }

    @Test
    void looksUpTheIdAatsIdamGivesTheUser() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var tokenForm = new String[1];
        server.createContext("/o/token", exchange -> {
            tokenForm[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, "{\"access_token\":\"t0ken\"}");
        });
        server.createContext("/o/userinfo", exchange -> {
            var authorised = "Bearer t0ken".equals(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, authorised ? 200 : 401, "{\"uid\":\"1234-aat\",\"sub\":\"hmc@aat\"}");
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            var id = Hearings.lookUpUserId(HttpClient.newHttpClient(), url,
                new SystemUsers.Credentials("hmc@aat", "p&ss"), new SystemUsers.Credentials("client", "sec"));

            assertThat(id).isEqualTo("1234-aat");
            assertThat(tokenForm[0]).contains("grant_type=password", "username=hmc%40aat", "password=p%26ss",
                "client_id=client", "client_secret=sec");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesWhileIdamIsUnavailable() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/o/token", exchange -> {
            if (calls.incrementAndGet() < 3) {
                respond(exchange, 503, "unavailable");
            } else {
                respond(exchange, 200, "{\"access_token\":\"t\"}");
            }
        });
        server.createContext("/o/userinfo", exchange -> respond(exchange, 200, "{\"uid\":\"abc\"}"));
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            var id = Hearings.lookUpUserId(HttpClient.newHttpClient(), url, new SystemUsers.Credentials("u", "p"),
                new SystemUsers.Credentials("c", "s"), java.time.Duration.ofSeconds(10),
                java.time.Duration.ofMillis(10));

            assertThat(id).isEqualTo("abc");
            assertThat(calls.get()).isEqualTo(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void givesUpWhenIdamStaysUnavailable() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/o/token", exchange -> respond(exchange, 503, "unavailable"));
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url,
                new SystemUsers.Credentials("u", "p"), new SystemUsers.Credentials("c", "s"),
                java.time.Duration.ofMillis(200), java.time.Duration.ofMillis(20)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("did not say who u is");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotRetryAUserOrClientIdamRefuses() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/o/token", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 401, "{\"error\":\"invalid_client\"}");
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url,
                new SystemUsers.Credentials("u", "bad"), new SystemUsers.Credentials("c", "s")))
                .isInstanceOf(Hearings.IdamRefusedException.class)
                .hasMessageContaining("Check the user's password");
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void masksPasswordsAndSecretsInText() {
        var text = new SystemUsers.Credentials("hmc@aat", "s3cret").toString();

        assertThat(text).contains("hmc@aat").doesNotContain("s3cret");
    }

    @Test
    void treatsAPermanent4xxFromIdamAsRefusalEvenWithAnEmptyOrOddBody() throws Exception {
        for (var body : new String[] {"", "<html>no</html>"}) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/o/token", exchange -> respond(exchange, 400, body));
            server.start();
            try {
                var url = "http://127.0.0.1:" + server.getAddress().getPort();

                assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url,
                    new SystemUsers.Credentials("u", "p"), new SystemUsers.Credentials("c", "s")))
                    .isInstanceOf(Hearings.IdamRefusedException.class);
            } finally {
                server.stop(0);
            }
        }
        assertThat(TokenSupport.refused(401)).isTrue();
        assertThat(TokenSupport.refused(408)).isFalse();
        assertThat(TokenSupport.refused(429)).isFalse();
        assertThat(TokenSupport.refused(503)).isFalse();
    }

    @Test
    void failsAtOnceWhenUserinfoRefusesOrHasNoUid() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/o/token", exchange -> respond(exchange, 200, "{\"access_token\":\"t\"}"));
        var userinfo = new String[] {"401", ""};
        server.createContext("/o/userinfo", exchange ->
            respond(exchange, Integer.parseInt(userinfo[0]), userinfo[1]));
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var user = new SystemUsers.Credentials("u", "p");
            var client = new SystemUsers.Credentials("c", "s");

            assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url, user, client))
                .isInstanceOf(Hearings.IdamRefusedException.class);

            userinfo[0] = "200";
            userinfo[1] = "{\"sub\":\"u@aat\"}";
            assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url, user, client))
                .isInstanceOf(Hearings.IdamRefusedException.class).hasMessageContaining("no uid");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generatesTheOneTimePasswordsTheServiceAuthProviderExpects() {
        // RFC 6238's SHA-1 test secret and times, as the last six digits.
        var secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

        assertThat(TokenSupport.totp(secret, 59)).isEqualTo("287082");
        assertThat(TokenSupport.totp(secret, 1111111109)).isEqualTo("081804");
        assertThat(TokenSupport.totp(secret.toLowerCase(), 20000000000L)).isEqualTo("353130");
    }

    @Test
    void leasesAServiceTokenAsTheInboundAdapter() throws Exception {
        var exp = java.time.Instant.now().plusSeconds(3600).getEpochSecond();
        var jwt = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS512\"}".getBytes())
            + "." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            ("{\"sub\":\"hmc_hmi_inbound_adapter\",\"exp\":" + exp + "}").getBytes()) + ".sig";
        var requestBody = new String[1];
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/lease", exchange -> {
            requestBody[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, jwt);
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var now = java.time.Instant.ofEpochSecond(59);

            var token = TokenSupport.leaseS2sToken(HttpClient.newHttpClient(), url, "hmc_hmi_inbound_adapter",
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", now);

            assertThat(token.value()).isEqualTo(jwt);
            assertThat(token.expiresAt().getEpochSecond()).isEqualTo(exp);
            assertThat(requestBody[0]).contains("\"microservice\":\"hmc_hmi_inbound_adapter\"")
                .contains("\"oneTimePassword\":\"287082\"");
            assertThat(token.usable(java.time.Instant.now())).isTrue();
            assertThat(token.usable(java.time.Instant.ofEpochSecond(exp - 30))).isFalse();
            assertThat(token.toString()).doesNotContain("sig");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotRetryAServiceAuthProviderThatRefusesTheSecret() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/lease", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 401, "");
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            assertThatThrownBy(() -> TokenSupport.retrying("failed", java.time.Duration.ofSeconds(5),
                java.time.Duration.ofMillis(10), () -> TokenSupport.leaseS2sToken(HttpClient.newHttpClient(), url,
                    "hmc_hmi_inbound_adapter", "GEZDGNBV", java.time.Instant.now())))
                .isInstanceOf(TokenSupport.RefusedException.class).hasMessageContaining("one time password");
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aatAuthNeedsTheServiceAuthSecretsOfTheServicesAFeatureRuns() {
        var secrets = new String[] {"S2S_SECRET_CASE_EVENT_HANDLER", "S2S_SECRET_WORKFLOW_API"};

        SystemUsers.requireS2sSecrets(LOCAL, "wa", secrets);
        SystemUsers.requireS2sSecrets(Map.of("S2S_SECRET_CASE_EVENT_HANDLER", "a", "S2S_SECRET_WORKFLOW_API", "b"),
            "wa", secrets);
        assertThatThrownBy(() -> SystemUsers.requireS2sSecrets(Map.of("S2S_SECRET_WORKFLOW_API", " "), "wa", secrets))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("S2S_SECRET_CASE_EVENT_HANDLER, S2S_SECRET_WORKFLOW_API")
            .hasMessageContaining("wa feature");
    }

    @Test
    void bootFailsWithAatAuthWhenAServicesS2sSecretIsMissing() {
        var aat = Map.of("RSE_LIB_FEATURES", "wa", "RSE_LIB_WA_SYSTEM_USERNAME", "u", "RSE_LIB_WA_SYSTEM_PASSWORD", "p",
            "RSE_LIB_WA_IDAM_CLIENT_ID", "c", "RSE_LIB_WA_IDAM_CLIENT_SECRET", "s");

        try {
            assertThatThrownBy(() -> LibRunner.setSystemUserProperties(aat))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("S2S_SECRET_TASK_MONITOR");
        } finally {
            System.clearProperty("RSE_LIB_WA_SYSTEM_USERNAME");
            System.clearProperty("RSE_LIB_WA_SYSTEM_PASSWORD");
        }
    }

    @Test
    void stopsRetryingWhenInterrupted() {
        Thread.currentThread().interrupt();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        try {
            assertThatThrownBy(() -> TokenSupport.retrying("failed", java.time.Duration.ofSeconds(30),
                java.time.Duration.ofSeconds(5), () -> {
                    attempts.incrementAndGet();
                    throw new java.io.IOException("down");
                })).isInstanceOf(IllegalStateException.class).hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(attempts.get()).isEqualTo(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void needsTheInboundAdaptersServiceAuthSecretOnlyWithAatAuth() {
        assertThat(SystemUsers.hmiInboundAdapterS2sSecret(LOCAL)).isNull();
        assertThat(SystemUsers.hmiInboundAdapterS2sSecret(Map.of("IDAM_KEY_HMI_INBOUND_ADAPTER", " abc ")))
            .isEqualTo("abc");
        assertThatThrownBy(() -> SystemUsers.hmiInboundAdapterS2sSecret(Map.of()))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("IDAM_KEY_HMI_INBOUND_ADAPTER");
        assertThatThrownBy(() -> Hearings.s2sUrl(Map.of())).hasMessageContaining("S2S_URL");
        assertThat(SystemUsers.s2sUrl(LOCAL)).isNull();
        assertThat(Hearings.s2sUrl(Map.of("S2S_URL", "http://s2s"))).isEqualTo("http://s2s");
    }

    @Test
    void anAnswerWithNoTokenIsARefusalNotARetry() throws Exception {
        for (var body : new String[] {"{\"scope\":\"x\"}", "not json", ""}) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            server.createContext("/o/token", exchange -> {
                calls.incrementAndGet();
                respond(exchange, 200, body);
            });
            server.start();
            try {
                var url = "http://127.0.0.1:" + server.getAddress().getPort();

                assertThatThrownBy(() -> TokenSupport.retrying("failed", java.time.Duration.ofSeconds(5),
                    java.time.Duration.ofMillis(10), () -> Hearings.fetchPasswordToken(HttpClient.newHttpClient(),
                        url, new SystemUsers.Credentials("u", "p"), new SystemUsers.Credentials("c", "s"))))
                    .isInstanceOf(Hearings.IdamRefusedException.class);
                assertThat(calls.get()).isEqualTo(1);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void keepsAnIdamTokenUntilShortlyBeforeItExpires() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/o/token", exchange -> respond(exchange, 200,
            "{\"access_token\":\"t\",\"expires_in\":600}"));
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            var token = Hearings.fetchPasswordToken(HttpClient.newHttpClient(), url,
                new SystemUsers.Credentials("u", "p"), new SystemUsers.Credentials("c", "s"));

            assertThat(token.usable(java.time.Instant.now().plusSeconds(500))).isTrue();
            assertThat(token.usable(java.time.Instant.now().plusSeconds(560))).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesAThrottledIdam() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/o/token", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 429, "slow down");
            } else {
                respond(exchange, 200, "{\"access_token\":\"t\"}");
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            var token = TokenSupport.retrying("failed", java.time.Duration.ofSeconds(5),
                java.time.Duration.ofMillis(10), () -> Hearings.fetchPasswordToken(HttpClient.newHttpClient(), url,
                    new SystemUsers.Credentials("u", "p"), new SystemUsers.Credentials("c", "s")));

            assertThat(token.value()).isEqualTo("t");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsWhenIdamRefusesTheUser() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/o/token", exchange -> respond(exchange, 401, "{\"error\":\"invalid_grant\"}"));
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();

            assertThatThrownBy(() -> Hearings.lookUpUserId(HttpClient.newHttpClient(), url,
                new SystemUsers.Credentials("hmc@aat", "bad"), new SystemUsers.Credentials("c", "s")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hmc@aat");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void signsInToTheSimulatorWithLocalAuthAndToIdamApiUrlWithout() {
        assertThat(Hearings.idamUrl(LOCAL)).isEqualTo("http://localhost:5062");
        assertThat(Hearings.idamUrl(Map.of("RSE_LIB_AUTH-MODE", "localAuth", "IDAM_SIMULATOR_BASE_URL", "http://sim:5062",
            "IDAM_API_URL", "${IDAM_SIMULATOR_BASE_URL:http://localhost:5062}"))).isEqualTo("http://sim:5062");
        assertThat(Hearings.idamUrl(Map.of("IDAM_API_URL", "https://idam.example"))).isEqualTo("https://idam.example");
        assertThat(Hearings.idamUrl(Map.of())).isEqualTo("https://idam-api.aat.platform.hmcts.net");
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
        throws java.io.IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
