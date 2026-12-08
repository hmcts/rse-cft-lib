package uk.gov.hmcts.libconsumer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.google.common.io.Resources;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import lombok.SneakyThrows;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.util.EntityUtils;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.util.FileSystemUtils;
import uk.gov.hmcts.rse.ccd.lib.Database;
import uk.gov.hmcts.rse.ccd.lib.api.IdamUser;
import uk.gov.hmcts.rse.ccd.lib.test.CftlibTest;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LibConsumerApplicationTests extends CftlibTest {

    public static String buildJwt() {
        return JWT.create()
            .withSubject("banderous")
            .withNotBefore(new Date())
            .withIssuedAt(new Date())
            .withClaim("tokenName", "access_token")
            .withExpiresAt(Date.from(LocalDateTime.now().plusDays(100).toInstant(ZoneOffset.UTC)))
            .sign(Algorithm.HMAC256("a secret"));
    }

    @SneakyThrows
    @Test
    void testController() {
        var request = buildGet("http://localhost:7431/health");
        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
    }

    @SneakyThrows
    @Test
    void addressLookup() {
        var request = buildGet("http://localhost:4452/addresses/?postcode=td124as");
        var response = HttpClientBuilder.create().build().execute(request);

        var entity = EntityUtils.toString(response.getEntity());
        var m = new Gson().fromJson(entity, Map.class);

        assertThat(m.containsKey("header"), is(true));
        var results = (List<Map<String, Map<String, Object>>>) m.get("results");
        assertThat(results.size(), is(3));
        assertThat(results.get(1).get("DPA").get("POSTCODE"), is("TD12 4AS"));
    }

    @SneakyThrows
    @Test
    void invalidS2STokenIsRejected() {
        var request = buildGet("http://localhost:4452/addresses");
        request.removeHeaders("ServiceAuthorization");
        request.addHeader("ServiceAuthorization", "nonsense");
        var response = HttpClientBuilder.create().build().execute(request);

        assertThat(response.getStatusLine().getStatusCode(), is(403));
    }

    @SneakyThrows
    @Test
    void listJurisdictions() {
        var request = buildGet("http://localhost:4452/aggregated/caseworkers/:uid/jurisdictions?access=read");
        // Test xui talking direct to ccd without the gateway.
        // The s2s subject should be rewritten to ccd_gw by the lib.
        request.removeHeaders("ServiceAuthorization");
        request.addHeader("ServiceAuthorization", generateDummyS2SToken("xui_webapp"));
        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));

        var entity = EntityUtils.toString(response.getEntity());
        var list = new Gson().fromJson(entity, List.class);

        assertThat(list.size(), equalTo(1));
    }

    @SneakyThrows
    @Test
    void getWorkbasketInputs() {
        var request = buildGet("http://localhost:4452/data/internal/case-types/NFD/work-basket-inputs");
        request.addHeader("experimental", "true");

        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));

        var entity = EntityUtils.toString(response.getEntity());
        var m = new Gson().fromJson(entity, Map.class);
        List l = (List) m.get("workbasketInputs");

        assertThat(l.size(), greaterThan(0));
    }

    @SneakyThrows
    @Test
    void getPaginationMetadata() {
        var request = buildGet(
            "http://localhost:4452/data/caseworkers/:uid/jurisdictions/DIVORCE/case-types/NFD/cases/pagination_metadata");

        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
    }

    // S2S tokens should be leasable by s2s simulator under two endpoints
    @SneakyThrows
    @Test
    void leaseS2SToken() {
        var request = buildRequest("http://localhost:7431/lease", HttpPost::new);
        request.setEntity(
            new StringEntity(new Gson().toJson(Map.of("microservice", "foo")), ContentType.APPLICATION_JSON));

        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
        request = buildRequest("http://localhost:7431/testing-support/lease", HttpPost::new);
        request.setEntity(
            new StringEntity(new Gson().toJson(Map.of("microservice", "foo")), ContentType.APPLICATION_JSON));
        response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
    }

    @Test
    @SneakyThrows
    void connectToDatabases() {
        for (Database db : Database.values()) {
            try (var c = cftlib().getConnection(db)) {
                // All OK
            }
        }
    }

    @Order(1)
    @Test
    @SneakyThrows
    void testRoleAssignments() {
        // Reload the role assignments a second time.
        var json = Resources.toString(
                Resources.getResource("cftlib-am-role-assignments.json"), StandardCharsets.UTF_8);
        cftlib().configureRoleAssignments(json);
        try (var c = cftlib().getConnection(Database.AM)) {
            var query = """
                select actor_id, count(*)
                from role_assignment
                where actor_id in ('1', '2')
                group by actor_id
                order by actor_id asc
                """;
            var v = c.createStatement().executeQuery(query);
            v.next();
            // User id '1' specifies clean assignments.
            assertThat(v.getString(1), equalTo("1"));
            assertThat(v.getInt(2), equalTo(7));

            // User id '2' specifies additive assignments.
            v.next();
            assertThat(v.getString(1), equalTo("2"));
            assertThat(v.getInt(2), greaterThan(1));
        }
    }

    // The id the IDAM simulator gives quick-login-judge@example.com, which cftlib-am-role-assignments.json names.
    private static final String QUICK_LOGIN_JUDGE_ID = "1d57dc7d-a8d4-3f78-97a9-4632749587a8";

    @Order(1)
    @Test
    @SneakyThrows
    void replacesOnlyAUsersOrganisationRoles() {
        // A case role the user gained while using the stack.
        cftlib().configureRoleAssignments(new Gson().toJson(List.of(Map.of(
            "id", QUICK_LOGIN_JUDGE_ID,
            "roleAssignments", List.of(Map.of(
                "roleType", "CASE",
                "roleName", "[APPONESOLICITOR]",
                "grantType", "SPECIFIC",
                "roleCategory", "JUDICIAL",
                "classification", "RESTRICTED",
                "readOnly", false,
                "attributes", Map.of("caseType", "NFD", "jurisdiction", "DIVORCE", "caseId", "1"),
                "authorisations", List.of()
            ))
        ))));
        // The next boot loads the user's organisational roles again.
        cftlib().configureRoleAssignments(Resources.toString(
            Resources.getResource("cftlib-am-role-assignments.json"), StandardCharsets.UTF_8));

        try (var c = cftlib().getConnection(Database.AM)) {
            var s = c.prepareStatement("""
                select count(*) filter (where role_type = 'ORGANISATION'),
                       count(*) filter (where role_type = 'CASE')
                from role_assignment
                where actor_id = ?
                """);
            s.setString(1, QUICK_LOGIN_JUDGE_ID);
            var v = s.executeQuery();
            v.next();
            assertThat(v.getInt(1), equalTo(2));
            assertThat(v.getInt(2), greaterThan(0));
        }
    }

    @Test
    @SneakyThrows
    void offersQuickLoginUsersOnTheLoginPage() {
        var loginPage = HttpClientBuilder.create().build().execute(
            new HttpGet("http://localhost:5062/login?redirect_uri=http://localhost:3000/oauth2/callback&client_id=xuiwebapp"));
        var html = EntityUtils.toString(loginPage.getEntity());
        assertThat(html.contains("quick-login-judge@example.com"), is(true));
        assertThat(html.contains("Judges"), is(true));

        var account = HttpClientBuilder.create().build().execute(
            new HttpGet("http://localhost:5062/testing-support/accounts?email=quick-login-judge@example.com"));
        var details = new Gson().fromJson(EntityUtils.toString(account.getEntity()), Map.class);
        assertThat(details.get("forename"), equalTo("Quick"));
        assertThat(details.get("surname"), equalTo("Judge"));
        assertThat(details.get("id"), equalTo(QUICK_LOGIN_JUDGE_ID));
    }

    @Test
    void returnsTheIdTheSimulatorGivesAUser() {
        var id = cftlib().createIdamUser(IdamUser.quickLogin("Judges", "Quick", "Judge", "quick-login-judge@example.com",
            "caseworker", "caseworker-divorce"));
        assertThat(id, equalTo(QUICK_LOGIN_JUDGE_ID));
    }

    @Order(2)
    @Test
    void caseCreation() throws IOException {
        var request = buildGet(
            "http://localhost:4452/data/internal/case-types/NFD/event-triggers/create-test-application?ignore-warning=false");
        request.addHeader("experimental", "true");
        request.addHeader("Accept",
            "application/vnd.uk.gov.hmcts.ccd-data-store-api.ui-start-case-trigger.v2+json;charset=UTF-8");

        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));

        var token = new Gson().fromJson(EntityUtils.toString(response.getEntity()), Map.class)
            .get("event_token");

        var body = Map.of(
            "data", Map.of(
                "applicationType", "soleApplication",
                "applicant1SolicitorRepresented", "No",
                "applicant2SolicitorRepresented", "No",
                "applicant2UserId", "93b108b7-4b26-41bf-ae8f-6e356efb11b3",
                "stateToTransitionApplicationTo", "Draft"
            ),
            "event", Map.of(
                "id", "create-test-application",
                "summary", "",
                "description", ""
            ),
            "event_token", token,
            "ignore_warning", false
        );

        var createCase =
            buildRequest("http://localhost:4452/data/case-types/NFD/cases?ignore-warning=false", HttpPost::new);
        createCase.addHeader("experimental", "true");
        createCase.addHeader("Accept",
            "application/vnd.uk.gov.hmcts.ccd-data-store-api.create-case.v2+json;charset=UTF-8");

        createCase.setEntity(new StringEntity(new Gson().toJson(body), ContentType.APPLICATION_JSON));
        response = HttpClientBuilder.create().build().execute(createCase);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(201));
    }

    @Order(3)
    @SneakyThrows
    @Test
    void searchCases() {
        // Give some time to index the case created by the previous test
        await()
            .timeout(Duration.ofSeconds(60))
            .until(this::caseAppearsInSearch);
    }

    @Order(4)
    @SneakyThrows
    @Test
    void globalSearchCases() {
        // Case must have SearchCriteria to be indexed into globalsearch index.
        try (var c = cftlib().getConnection(Database.Datastore)) {
            var query = """
                    update case_data set data = data || '{"SearchCriteria": {}}';
                """;
            c.prepareStatement(query).execute();
        }
        // Give some time to index the case created by the previous test
        await()
                .timeout(Duration.ofSeconds(60))
                .until(this::caseAppearsInGlobalSearch);
    }


    @Order(5)
    @SneakyThrows
    @Test
    void testJsonDefinitionImport(@TempDir Path definition) {
        copyJsonImportFixture(definition);
        cftlib().importJsonDefinition(definition.toFile());
    }

    @Order(6)
    @SneakyThrows
    @Test
    void importsNestedComplexTypesInDefinitionProcessorsOrder(@TempDir Path definition) {
        copyJsonImportFixture(definition);
        var nested = Files.createDirectories(definition.resolve("ComplexTypes/CaseProgression"));

        // By code point "LocationTypes" sorts before "LocationsModel", which it uses; the definition store only
        // accepts a complex type after the types it uses, as ccd-definition-processor orders them.
        Files.writeString(nested.resolve("TaskManagementLocationTypes.json"), """
            [{"ID": "TaskManagementLocationTypes", "ListElementCode": "hearing", "ElementLabel": "Hearing",
              "FieldType": "TaskManagementLocationsModel", "SecurityClassification": "Public"}]
            """);
        // A file may hold a single row rather than an array.
        Files.writeString(nested.resolve("TaskManagementLocationsModel.json"), """
            {"ID": "TaskManagementLocationsModel", "ListElementCode": "region", "ElementLabel": "Region",
             "FieldType": "Text", "SecurityClassification": "Public"}
            """);

        cftlib().importJsonDefinition(definition.toFile());
    }

    private static void copyJsonImportFixture(Path definition) throws IOException {
        FileSystemUtils.copyRecursively(Path.of("../lib/cftlib-agent/src/test/resources/definition"), definition);
        // Import tests must not replace the NFD definition and callbacks used by case and hearing journeys.
        try (var files = Files.walk(definition)) {
            for (var file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
                Files.writeString(file, Files.readString(file).replace("\"NFD\"", "\"NFD_JSON_IMPORT\""));
            }
        }
    }

    @Test
    void xuiContainerReceivesPrefixedEnvVars() {
        assumeTrue("docker".equalsIgnoreCase(System.getenv().getOrDefault("RSE_LIB_XUI", "docker")),
            "XUI is not running as a container");
        var expected = "DECENTRALISED_EVENT_BASE_URLS={\"E2E\":\"https://example.com\"}";

        var containerIds = await()
            .timeout(Duration.ofSeconds(30))
            .pollInterval(Duration.ofSeconds(1))
            .until(() -> dockerCompose("ps", "-aq", "xui-manage-cases"),
                ids -> ids != null && ids.lines().anyMatch(id -> !id.isBlank()));

        var containerId = containerIds.lines()
            .map(String::trim)
            .filter(id -> !id.isBlank())
            .findFirst()
            .orElseThrow();

        var env = docker("inspect", containerId, "--format", "{{range .Config.Env}}{{println .}}{{end}}");
        assertThat(env.contains(expected), is(true));
        // The refData feature points ExUI's reference data at the runtime, on the S2S port this project sets.
        assertThat(env.contains("SERVICES_PRD_COMMONDATA_API=http://host.docker.internal:7431"), is(true));
        // CftlibBoot's hearings service: the hearings tab calls this application for NFD's hearings. ExUI has no
        // variable of its own for DIVORCE, so it goes in NODE_CONFIG. A node started in the container loads the
        // hearings script through NODE_OPTIONS as ExUI's does, and reads the image's config files as it does. ExUI's
        // image keeps no config library of its own to ask, as its server bundles it.
        var hearings = docker("exec", containerId, "node", "-e", "const e = process.env;"
            + " console.log(e.HEARINGS_JURISDICTIONS.split(',').includes('DIVORCE'),"
            + " JSON.parse(e.NODE_CONFIG).services.hearings.divorce.serviceApi)");
        assertThat(hearings.trim(), is("true http://host.docker.internal:4013"));
    }


    @Test
    void exUiShowsTheHearingsTabForTheHearingsServicesJurisdiction() {
        assumeTrue(!"off".equalsIgnoreCase(System.getenv().getOrDefault("RSE_LIB_XUI", "docker")),
            "XUI is not running");
        // ExUI's browser code shows the Hearings tab for the jurisdictions its server lists in its UI configuration,
        // which it compiles in, and has read that from /external/config/ui/ since EXUI-3967. Asked as a browser holding
        // a copy already would ask, which would have a 304 rather than the services.
        var configuration = await()
            .timeout(Duration.ofMinutes(3))
            .pollInterval(Duration.ofSeconds(2))
            .ignoreExceptions()
            .until(() -> {
                var request = new HttpGet("http://localhost:3000/external/config/ui/");
                request.addHeader("If-None-Match", "*");
                var response = HttpClientBuilder.create().build().execute(request);
                return response.getStatusLine().getStatusCode() == 200
                    ? EntityUtils.toString(response.getEntity()) : null;
            }, body -> body != null);

        var tab = JsonParser.parseString(configuration).getAsJsonObject()
            .getAsJsonObject("hearingJurisdictionConfig").getAsJsonObject("hearingJurisdictions")
            .getAsJsonArray(".+");
        var divorce = tab.asList().stream().map(JsonElement::getAsJsonObject)
            .filter(variation -> variation.get("jurisdiction").getAsString().equals("DIVORCE"))
            .findFirst().orElseThrow(() -> new AssertionError("No DIVORCE in " + tab));
        assertThat(divorce.getAsJsonArray("includeCaseTypes").get(0).getAsString(), is(".+"));
    }

    @SneakyThrows
    private Boolean caseAppearsInSearch() {
        var request = buildRequest(
            "http://localhost:4452/data/internal/searchCases?ctid=NFD&use_case=WORKBASKET&view=WORKBASKET&page=1",
            HttpPost::new);
        var query =
            "{\"native_es_query\":{\"from\":0,\"query\":{\"bool\":{\"must\":[]}},\"size\":25,\"sort\":[]},"
                + "\"supplementary_data\":[\"*\"]}";
        request.setEntity(new StringEntity(query, ContentType.APPLICATION_JSON));
        var response = HttpClientBuilder.create().build().execute(request);
        var body = EntityUtils.toString(response.getEntity());
        if (response.getStatusLine().getStatusCode() == 400
            && (body.contains("index_not_found_exception")
            || body.contains("no_shard_available_action_exception"))) {
            return false;
        }
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));
        var total = (int) Double.parseDouble(new Gson().fromJson(body, Map.class)
            .get("total").toString());
        return total > 0;
    }

    @SneakyThrows
    private Boolean caseAppearsInGlobalSearch() {
        var request = buildRequest(
                "http://localhost:4452/globalSearch",
                HttpPost::new);
        var body = """
                {
                  "searchCriteria": {
                    "CCDJurisdictionIds": [
                      "DIVORCE"
                    ]
                  },
                  "sortCriteria": [
                    {
                      "sortBy": "caseName",
                      "sortDirection": "descending"
                    },
                    {
                      "sortBy": "caseManagementCategoryName",
                      "sortDirection": "ascending"
                    },
                    {
                      "sortBy": "createdDate",
                      "sortDirection": "ascending"
                    }
                  ],
                  "maxReturnRecordCount": 500,
                  "startRecordNumber": 1
                }
                """;
        request.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
        var response = HttpClientBuilder.create().build().execute(request);
        assertThat(response.getStatusLine().getStatusCode(), equalTo(200));

        var result = new Gson().fromJson(EntityUtils.toString(response.getEntity()), Map.class);
        var total = (double) ((Map)result.get("resultInfo")).get("casesReturned");
        return total > 0;
    }


    HttpGet buildGet(String url) {
        return buildRequest(url, HttpGet::new);
    }

    <T extends HttpRequestBase> T buildRequest(String url, Function<String, T> ctor) {
        var request = ctor.apply(url);
        request.addHeader("Content-Type", "application/json");
        request.addHeader("ServiceAuthorization", generateDummyS2SToken("ccd_gw"));
        request.addHeader("Authorization", "Bearer " + buildJwt());
        return request;
    }

    private String dockerCompose(String... args) {
        var cmd = new String[args.length + 3];
        cmd[0] = "compose";
        cmd[1] = "-p";
        cmd[2] = "cftlib";
        System.arraycopy(args, 0, cmd, 3, args.length);
        return docker(cmd);
    }

    private String docker(String... args) {
        var cmd = new String[args.length + 1];
        cmd[0] = "docker";
        System.arraycopy(args, 0, cmd, 1, args.length);
        return runCommand(cmd);
    }

    private String runCommand(String... cmd) {
        try {
            var process = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start();
            try (InputStream is = process.getInputStream()) {
                var output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                if (process.waitFor() != 0) {
                    throw new IllegalStateException(String.join(" ", cmd) + " failed: " + output);
                }
                return output;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

}
