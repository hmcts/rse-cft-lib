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

/**
 * Runs the script ExUI loads for hearings services in node, against a stand-in for ExUI: its config files, and a
 * server that answers /external/configuration-ui as ExUI's does: through middleware that sends the headers first,
 * compressed when asked, and in more than one write.
 */
class XuiHearingsPreloadTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        const server = http.createServer((req, res) => {
          compression(res);
          res.setHeader('Content-Type', 'application/json');
          let body = Buffer.from(configuration);
          if ((req.headers['accept-encoding'] || '').includes('gzip')) {
            body = zlib.gzipSync(body);
            res.setHeader('Content-Encoding', 'gzip');
          }
          res.setHeader('Content-Length', body.length);
          res.write(body.subarray(0, 10));
          res.end(body.subarray(10));
        });
        server.listen(0, () => {
          const child = execFileSync(process.execPath,
            ['-e', 'console.log(process.env.HEARINGS_JURISDICTIONS + "|" + process.env.NODE_CONFIG)']).toString();
          http.get({port: server.address().port, path: '/external/configuration-ui',
                    headers: {'accept-encoding': 'gzip'}}, (res) => {
            const chunks = [];
            res.on('data', (c) => chunks.push(c));
            res.on('end', () => {
              const body = Buffer.concat(chunks).toString();
              console.log(JSON.stringify({
                jurisdictions: process.env.HEARINGS_JURISDICTIONS,
                civil: process.env.SERVICES_HEARINGS_COMPONENT_API_CIVIL,
                ia: process.env.SERVICES_HEARINGS_COMPONENT_API_IAC,
                nodeConfig: process.env.NODE_CONFIG,
                child: child.trim(),
                encoding: res.headers['content-encoding'] || null,
                length: Number(res.headers['content-length']),
                bodyLength: Buffer.byteLength(body),
                body: JSON.parse(body)
              }));
              server.close();
            });
          });
        });
        """;

    @Test
    void addsTheServicesToExUisConfigAndHearingsTab(@TempDir Path dir) throws Exception {
        assumeTrue(nodeAvailable(), "node is not on the PATH");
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
        process.environment().put("CFTLIB_HEARINGS_SERVICES", """
            [{"jurisdiction": "CIVIL", "serviceApi": "http://jvm:4000"},
             {"jurisdiction": "IA", "serviceApi": "http://jvm:4001"},
             {"jurisdiction": "DIVORCE", "serviceApi": "http://jvm:4003"}]
            """);
        process.environment().put("SERVICES_HEARINGS_COMPONENT_API_IAC", "http://set-by-the-build");
        process.environment().remove("HEARINGS_JURISDICTIONS");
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

        assertThat(result.get("encoding").isNull()).isTrue();
        assertThat(result.get("length").asInt()).isEqualTo(result.get("bodyLength").asInt());
        var tab = result.at("/body/hearingJurisdictionConfig/hearingJurisdictions/.+");
        assertThat(tab).extracting(variation -> variation.get("jurisdiction").asText())
            .containsExactly("SSCS", "CIVIL", "IA", "DIVORCE");
        assertThat(tab.get(1).get("includeCaseTypes")).extracting(JsonNode::asText).containsExactly("CIVIL");
        assertThat(tab.get(3).get("includeCaseTypes")).extracting(JsonNode::asText).containsExactly(".+");
        assertThat(result.at("/body/hearingJurisdictionConfig/hearingAmendment/.+")).isEmpty();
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
