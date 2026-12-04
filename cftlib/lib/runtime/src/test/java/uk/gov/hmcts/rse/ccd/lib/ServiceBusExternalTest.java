package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceBusExternalTest {

    @Test
    void cftlibStartsTheEmulatorUnlessToldOtherwise() {
        assertThat(CftlibConfig.serviceBusMode(Map.of())).isEqualTo(CftlibConfig.ServiceBusMode.DOCKER);
        assertThat(CftlibConfig.serviceBusMode(Map.of("RSE_LIB_SERVICEBUS", " ")))
            .isEqualTo(CftlibConfig.ServiceBusMode.DOCKER);
        assertThat(CftlibConfig.serviceBusMode(Map.of("RSE_LIB_SERVICEBUS", " External ")))
            .isEqualTo(CftlibConfig.ServiceBusMode.EXTERNAL);
    }

    @Test
    void rejectsAChoiceItDoesNotKnow() {
        assertThatThrownBy(() -> CftlibConfig.serviceBusMode(Map.of("RSE_LIB_SERVICEBUS", "stub")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("RSE_LIB_SERVICEBUS=stub is not valid")
            .hasMessageContaining("EXTERNAL");
    }

    @Test
    void probesLocalhostOnTheUsualPortUnlessTheEmulatorIsExternal() {
        assertThat(CftlibConfig.serviceBusHost(Map.of())).isEqualTo("localhost");
        assertThat(CftlibConfig.serviceBusHttpPort(Map.of())).isEqualTo(5300);
        assertThat(CftlibConfig.serviceBusHost(Map.of("RSE_LIB_SERVICEBUS_HOST", "sb.internal")))
            .isEqualTo("localhost");
        assertThat(CftlibConfig.serviceBusHost(Map.of("RSE_LIB_SERVICEBUS", "external",
            "RSE_LIB_SERVICEBUS_HOST", "sb.internal"))).isEqualTo("sb.internal");
        assertThat(CftlibConfig.serviceBusHost(Map.of("RSE_LIB_SERVICEBUS", "external"))).isEqualTo("localhost");
        assertThat(CftlibConfig.serviceBusHttpPort(Map.of("SERVICEBUS_HTTP_PORT", "5301"))).isEqualTo(5301);
    }

    @Test
    void processModeCannotStartTheEmulator() {
        var env = Map.of("COMPOSE_PROFILES", "servicebus");

        assertThatThrownBy(() -> DependencyBoot.requireServiceBusSupport(env))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("RSE_LIB_SERVICEBUS=external");
    }

    @Test
    void processModeAcceptsAnEmulatorSomethingElseStarted() {
        assertThatCode(() -> DependencyBoot.requireServiceBusSupport(Map.of("COMPOSE_PROFILES", "servicebus",
            "RSE_LIB_SERVICEBUS", "external"))).doesNotThrowAnyException();
        assertThatCode(() -> DependencyBoot.requireServiceBusSupport(Map.of())).doesNotThrowAnyException();
    }

    @Test
    void readyOnceTheEmulatorsHealthEndpointAnswers() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var healthy = new boolean[] {false};
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(healthy[0] ? 200 : 503, -1);
            exchange.close();
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var readiness = new Readiness();

            assertThat(readiness.serviceBusReady("127.0.0.1", port)).isFalse();
            healthy[0] = true;
            assertThat(readiness.serviceBusReady("127.0.0.1", port)).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void notReadyWhereNothingListens() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        assertThat(new Readiness().serviceBusReady("127.0.0.1", port)).isFalse();
    }

    @Test
    void writesTheConfigAnEmulatorStartedAlongsideCftlibReads(@TempDir Path dir) throws Exception {
        var file = dir.resolve("servicebus/Config.json");
        var services = Files.writeString(dir.resolve("services.json"), """
            {"Queues": [{"Name": "my-queue"}]}
            """);
        var before = BootConfig.get();
        try {
            ServiceBusConfigMain.run(new String[] {file.toString()},
                Map.of("RSE_LIB_FEATURES", "servicebus", "RSE_LIB_SERVICEBUS_CONFIG", services.toString()));
        } finally {
            BootConfig.set(before);
        }

        var namespace = JsonParser.parseString(Files.readString(file)).getAsJsonObject()
            .getAsJsonObject("UserConfig").getAsJsonArray("Namespaces").get(0).getAsJsonObject();
        assertThat(namespace.get("Name").getAsString()).isEqualTo("sbemulatorns");
        assertThat(namespace.getAsJsonArray("Queues").get(0).getAsJsonObject().get("Name").getAsString())
            .isEqualTo("my-queue");
    }

    @Test
    void servicesReachAnExternalEmulatorAtTheHostItIsGiven() {
        assertThat(LibRunner.serviceBusHost(Map.of())).isEqualTo("localhost");
        assertThat(LibRunner.serviceBusHost(Map.of("RSE_LIB_SERVICEBUS_HOST", "sb.internal")))
            .isEqualTo("localhost");
        assertThat(LibRunner.serviceBusHost(Map.of("RSE_LIB_SERVICEBUS", "External",
            "RSE_LIB_SERVICEBUS_HOST", "sb.internal"))).isEqualTo("sb.internal");
    }

    @Test
    void theWriterNeedsAFile() {
        assertThatThrownBy(() -> ServiceBusConfigMain.run(new String[0], Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
