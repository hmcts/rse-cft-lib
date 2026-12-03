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
    void setsTheCredentialsTheServicesReadAsConfiguration() {
        var keys = new String[] {"RSE_LIB_WA_SYSTEM_USERNAME", "RSE_LIB_WA_SYSTEM_PASSWORD",
            "RSE_LIB_HMC_SYSTEM_USERNAME", "RSE_LIB_HMC_SYSTEM_PASSWORD"};
        try {
            LibRunner.setSystemUserProperties(Map.of("RSE_LIB_FEATURES", "wa,hmc", "RSE_LIB_AUTH-MODE", "localAuth"));

            assertThat(System.getProperty("RSE_LIB_WA_SYSTEM_USERNAME")).isEqualTo("wa-system-user@cftlib.local");
            assertThat(System.getProperty("RSE_LIB_HMC_SYSTEM_PASSWORD")).isEqualTo("password");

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
