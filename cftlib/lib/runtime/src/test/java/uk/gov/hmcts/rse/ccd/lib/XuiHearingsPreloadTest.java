package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs the script ExUI loads for hearings services in node, against a stand-in for ExUI: its config files, and a
 * server that answers for its UI configuration as ExUI's does, at /external/config/ui, which the browser reads, and
 * /external/configuration-ui, with an ETag and a 304 when the client has that copy already. By default it answers in
 * one end with nothing sending the headers first; with compression turned on, it is through middleware that sends the
 * headers first, compressed when asked, and in more than one write.
 */
class XuiHearingsPreloadTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    // Where ExUI answers for its UI configuration: the path the browser reads since EXUI-3967, the older one, and the
    // forms Express matches them in.
    private static final List<String> CONFIGURATION_UI = List.of("/external/config/ui/", "/external/config/ui",
        "/external/configuration-ui", "/external/configuration-ui/", "/External/Config/UI/?v=1");
    private static final String NOT_CONFIGURATION_UI = "/external/config/ui-other";

    // Starts a child process as ExUI's start script does, then asks for the UI configuration as the browser does.
    private static final String SERVER = """
        const http = require('http');
        const zlib = require('zlib');
        const { execFileSync } = require('child_process');
        const configuration = JSON.stringify({
          headerConfig: {},
          hearingJurisdictionConfig: {
            hearingJurisdictions: {'.+': [
              {jurisdiction: 'SSCS', includeCaseTypes: ['Benefit']},
              {jurisdiction: 'CIVIL', includeCaseTypes: ['CIVIL']}
            ]},
            hearingAmendment: {'.+': []}
          }
        });
        // As ExUI's compression middleware does, wrapping the response after the script and sending the headers
        // before passing the body on.
        function compression(res) {
          const write = res.write;
          const end = res.end;
          res.write = function (data, encoding) {
            if (!this._header) this.writeHead(this.statusCode);
            return write.call(this, data, encoding);
          };
          res.end = function (data, encoding) {
            if (!this._header) this.writeHead(this.statusCode);
            return end.call(this, data, encoding);
          };
        }
        const compressed = process.env.STAND_IN_COMPRESSION === 'true';
        const etag = 'W/"without-the-hearings-services"';
        const server = http.createServer((req, res) => {
          res.setHeader('Content-Type', 'application/json');
          res.setHeader('ETag', etag);
          if (req.headers['if-none-match'] === etag) {
            res.statusCode = 304;
            res.end();
            return;
          }
          if (!compressed) {
            res.end(configuration, 'utf8');
            return;
          }
          compression(res);
          let body = Buffer.from(configuration);
          if ((req.headers['accept-encoding'] || '').includes('gzip')) {
            body = zlib.gzipSync(body);
            res.setHeader('Content-Encoding', 'gzip');
          }
          res.setHeader('Content-Length', body.length);
          res.write(body.subarray(0, 10));
          res.end(body.subarray(10));
        });
        // Each as a browser holding the copy without the hearings services would ask for it.
        function get(path) {
          return new Promise((resolve, reject) => {
            http.get({port: server.address().port, path,
                      headers: {'accept-encoding': 'gzip', 'if-none-match': etag}}, (res) => {
              const chunks = [];
              res.on('data', (c) => chunks.push(c));
              res.on('end', () => {
                const body = Buffer.concat(chunks).toString();
                resolve({
                  path,
                  status: res.statusCode,
                  encoding: res.headers['content-encoding'] || null,
                  length: Number(res.headers['content-length']),
                  bodyLength: Buffer.byteLength(body),
                  body: body ? JSON.parse(body) : null
                });
              });
            }).on('error', reject);
          });
        }
        server.listen(0, async () => {
          const child = execFileSync(process.execPath,
            ['-e', 'console.log(process.env.HEARINGS_JURISDICTIONS + "|" + process.env.NODE_CONFIG)']).toString();
          try {
            const responses = [];
            for (const path of JSON.parse(process.env.STAND_IN_PATHS)) {
              responses.push(await get(path));
            }
            console.log(JSON.stringify({
              jurisdictions: process.env.HEARINGS_JURISDICTIONS,
              civil: process.env.SERVICES_HEARINGS_COMPONENT_API_CIVIL,
              ia: process.env.SERVICES_HEARINGS_COMPONENT_API_IAC,
              nodeConfig: process.env.NODE_CONFIG,
              child: child.trim(),
              responses
            }));
          } catch (e) {
            console.error(e.message);
            process.exit(1);
          }
          server.close();
        });
        """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void addsTheServicesToExUisConfigAndHearingsTab(boolean compression, @TempDir Path dir) throws Exception {
        assumeTrue(nodeAvailable(), "node is not on the PATH");
        var process = exUi(dir, compression);
        process.environment().put("SERVICES_HEARINGS_COMPONENT_API_IAC", "http://set-by-the-build");
        process.environment().remove("NODE_CONFIG");
        var output = run(process);

        var result = MAPPER.readTree(output.stdout().get(output.stdout().size() - 1));
        assertThat(result.get("jurisdictions").asText()).isEqualTo("SSCS,CIVIL,IA,DIVORCE");
        assertThat(result.get("civil").asText()).isEqualTo("http://jvm:4000");
        assertThat(result.get("ia").asText()).isEqualTo("http://set-by-the-build");
        assertThat(result.get("nodeConfig").asText())
            .isEqualTo("{\"services\":{\"hearings\":{\"divorce\":{\"serviceApi\":\"http://jvm:4003\"}}}}");
        // A process the first starts inherits what it set, rather than adding to it again.
        assertThat(result.get("child").asText()).isEqualTo("SSCS,CIVIL,IA,DIVORCE|"
            + "{\"services\":{\"hearings\":{\"divorce\":{\"serviceApi\":\"http://jvm:4003\"}}}}");
        assertThat(String.join("\n", output.stderr()))
            .contains("SERVICES_HEARINGS_COMPONENT_API_IAC is set to http://set-by-the-build");

        var responses = result.get("responses");
        assertThat(responses).hasSize(CONFIGURATION_UI.size() + 1);
        for (var response : responses) {
            var path = response.get("path").asText();
            if (!CONFIGURATION_UI.contains(path)) {
                // Any other response is left as it is.
                assertThat(response.get("status").asInt()).as(path).isEqualTo(304);
                continue;
            }
            // Not a 304 to the copy without the services, nor compressed, so the script could add to it.
            assertThat(response.get("status").asInt()).as(path).isEqualTo(200);
            assertThat(response.get("encoding").isNull()).as(path).isTrue();
            assertThat(response.get("length").asInt()).as(path).isEqualTo(response.get("bodyLength").asInt());
            var tab = response.at("/body/hearingJurisdictionConfig/hearingJurisdictions/.+");
            assertThat(tab).extracting(variation -> variation.get("jurisdiction").asText()).as(path)
                .containsExactly("SSCS", "CIVIL", "CIVIL", "IA", "DIVORCE");
            // ExUI's own entry for CIVIL is kept, and the service's adds its other case types.
            assertThat(tab.get(1).get("includeCaseTypes")).extracting(JsonNode::asText).containsExactly("CIVIL");
            assertThat(tab.get(2).get("includeCaseTypes")).extracting(JsonNode::asText).containsExactly(".+");
            assertThat(tab.get(4).get("includeCaseTypes")).extracting(JsonNode::asText).containsExactly(".+");
            assertThat(response.at("/body/hearingJurisdictionConfig/hearingAmendment/.+")).isEmpty();
        }
    }

    @Test
    void keepsWhatTheBuildPutInNodeConfig(@TempDir Path dir) throws Exception {
        assumeTrue(nodeAvailable(), "node is not on the PATH");
        var process = exUi(dir, false);
        // The config library reads NODE_CONFIG over the variables, so the services are added there.
        process.environment().put("NODE_CONFIG", """
            {"services": {"hearings": {"hearingsJurisdictions": "SSCS",
              "divorce": {"serviceApi": "http://set-by-the-build"}}}}
            """);
        var output = run(process);

        var result = MAPPER.readTree(output.stdout().get(output.stdout().size() - 1));
        var hearings = MAPPER.readTree(result.get("nodeConfig").asText()).at("/services/hearings");
        assertThat(hearings.get("hearingsJurisdictions").asText()).isEqualTo("SSCS,CIVIL,IA,DIVORCE");
        assertThat(hearings.at("/divorce/serviceApi").asText()).isEqualTo("http://set-by-the-build");
        // Not as a variable as well, which the config library would read under NODE_CONFIG.
        assertThat(result.has("jurisdictions")).isFalse();
        assertThat(String.join("\n", output.stderr()))
            .contains("NODE_CONFIG's services.hearings.divorce.serviceApi is set to http://set-by-the-build");
    }

    // ExUI's config files, the stand-in server and the script, with three hearings services declared.
    private static ProcessBuilder exUi(Path dir, boolean compression) throws Exception {
        var config = Files.createDirectories(dir.resolve("config"));
        Files.writeString(config.resolve("default.json"), """
            {"services": {"hearings": {"hearingsJurisdictions": "SSCS,CIVIL"}}}
            """);
        Files.writeString(config.resolve("custom-environment-variables.json"), """
            {"services": {"hearings": {
              "hearingsJurisdictions": "HEARINGS_JURISDICTIONS",
              "civil": {"serviceApi": "SERVICES_HEARINGS_COMPONENT_API_CIVIL"},
              "ia": {"serviceApi": "SERVICES_HEARINGS_COMPONENT_API_IAC"}
            }}}
            """);
        Files.writeString(dir.resolve("server.js"), SERVER);
        var preload = dir.resolve("cftlib-hearings.js");
        XuiEnvironment.writeHearingsPreload(preload);

        var process = new ProcessBuilder("node", "server.js").directory(dir.toFile());
        process.environment().put("NODE_OPTIONS", "--require \"" + preload + "\"");
        process.environment().put("STAND_IN_COMPRESSION", String.valueOf(compression));
        var paths = new ArrayList<>(CONFIGURATION_UI);
        paths.add(NOT_CONFIGURATION_UI);
        process.environment().put("STAND_IN_PATHS", MAPPER.writeValueAsString(paths));
        process.environment().put("CFTLIB_HEARINGS_SERVICES", """
            [{"jurisdiction": "CIVIL", "serviceApi": "http://jvm:4000"},
             {"jurisdiction": "IA", "serviceApi": "http://jvm:4001"},
             {"jurisdiction": "DIVORCE", "serviceApi": "http://jvm:4003"}]
            """);
        List.of("HEARINGS_JURISDICTIONS", "SERVICES_HEARINGS_COMPONENT_API_CIVIL",
            "SERVICES_HEARINGS_COMPONENT_API_IAC", "CFTLIB_HEARINGS_CONFIGURED", "NODE_CONFIG")
            .forEach(process.environment()::remove);
        return process;
    }

    @Test
    void changesNothingWithoutHearingsServices(@TempDir Path dir) throws Exception {
        assumeTrue(nodeAvailable(), "node is not on the PATH");
        var preload = dir.resolve("cftlib-hearings.js");
        XuiEnvironment.writeHearingsPreload(preload);

        var process = new ProcessBuilder("node", "--require", preload.toString(), "-e",
            "console.log(require('http').Server.prototype.emit === require('events').prototype.emit, "
                + "process.env.HEARINGS_JURISDICTIONS)").directory(dir.toFile());
        process.environment().remove("CFTLIB_HEARINGS_SERVICES");
        process.environment().remove("HEARINGS_JURISDICTIONS");

        assertThat(run(process).stdout()).containsExactly("true undefined");
    }

    private record Output(List<String> stdout, List<String> stderr) {
    }

    private static Output run(ProcessBuilder builder) throws Exception {
        var process = builder.start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        var stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        var stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(stderr).isZero();
        return new Output(lines(stdout), lines(stderr));
    }

    private static List<String> lines(String text) {
        return new ArrayList<>(text.lines().filter(line -> !line.isBlank()).toList());
    }

    private static boolean nodeAvailable() {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }
}
