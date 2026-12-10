package uk.gov.hmcts.rse.ccd.lib;

import java.io.File;
import java.io.FileNotFoundException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.google.common.io.Resources;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import lombok.SneakyThrows;
import org.apache.http.HttpEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.mime.MultipartEntityBuilder;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.springframework.util.DigestUtils;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLib;
import uk.gov.hmcts.rse.ccd.lib.api.CaseFlag;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.IdamUser;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

public class CFTLibApiImpl implements CFTLib {

    private String lastImportHash;

    @Override
    public void importCamundaDefinitions(String tenantId, File... files) {
        new WorkAllocation(this, List.of()).importCamundaDefinitions(tenantId, files);
    }

    @Override
    public void deliverCaseEvents() {
        WorkAllocation.get().deliverCaseEvents();
    }

    @Override
    public void runWaTaskMonitorJob(String jobName) {
        WorkAllocation.get().runTaskMonitorJob(jobName);
    }

    @Override
    public List<String> getHmiRequests(String hearingId) {
        return Hearings.get(this).hmiRequests(hearingId);
    }

    @Override
    public void rejectNextHmiRequest(int errorCode, String description) {
        Hearings.get(this).rejectNextHmiRequest(errorCode, description);
    }

    @Override
    public void rejectNextHmiRequest(String caseReference, int errorCode, String description) {
        Hearings.get(this).rejectNextHmiRequest(caseReference, errorCode, description);
    }

    @Override
    public void sendHmiListing(String hearingId, String body) {
        Hearings.get(this).sendHmiListing(hearingId, body);
    }

    @Override
    public void setHmiAutoRespond(boolean enabled) {
        Hearings.autoRespond(enabled);
    }

    @Override
    public void setCommonDataList(String serviceId, String category, ListValue... values) {
        RefData.setCommonDataList(serviceId, category, List.of(values));
    }

    @Override
    public void setCommonDataList(String serviceId, String category, String json) {
        RefData.setCommonDataList(serviceId, category, json);
    }

    @Override
    public void setCaseFlags(String serviceId, CaseFlag... flags) {
        RefData.setCaseFlags(serviceId, List.of(flags));
    }

    @Override
    public void setCaseFlags(String serviceId, String json) {
        RefData.setCaseFlags(serviceId, json);
    }

    @Override
    public void addCourtVenues(CourtVenue... venues) {
        RefData.addCourtVenues(List.of(venues));
    }

    @Override
    public void addCourtVenues(String json) {
        RefData.addCourtVenues(json);
    }

    @Override
    public String generateDummyS2SToken(String serviceName) {
        return JWT.create()
            .withSubject(serviceName)
            .withIssuedAt(new Date())
            .sign(Algorithm.HMAC256("secret"));
    }

    public String buildJwt() {
        return JWT.create()
            .withSubject("banderous")
            .withNotBefore(new Date())
            .withIssuedAt(new Date())
            .withExpiresAt(Date.from(LocalDateTime.now().plusDays(100).toInstant(ZoneOffset.UTC)))
            .withClaim("tokenName", "access_token")
            .sign(Algorithm.HMAC256("secret"));
    }

    @SneakyThrows
    @Override
    public void dumpDefinitionSnapshots() {
        dumpDefinitionSnapshots(new File("build/cftlib/definition-snapshots"));
    }

    @SneakyThrows
    void dumpDefinitionSnapshots(File outputDir) {
        Files.createDirectories(outputDir.toPath());
        System.out.println("Dumping definition snapshots to " + outputDir.getCanonicalPath());

        List<String> caseTypeReferences = getCaseTypeReferences();
        System.out.println("Found case types: " + String.join(", ", caseTypeReferences));

        for (String caseTypeRef : caseTypeReferences) {
            System.out.println("Dumping definition for: " + caseTypeRef);
            try {
                String definitionJson = getCaseTypeDefinitionFromDefinitionStore(caseTypeRef);
                var outputFile = new File(outputDir, caseTypeRef + ".json");
                Files.writeString(outputFile.toPath(), definitionJson, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new RuntimeException("Failed to dump definition for " + caseTypeRef, e);
            }
        }
        System.out.println("Definition snapshot dump finished.");
    }

    @SneakyThrows
    List<String> getCaseTypeReferences() {
        List<String> caseTypeReferences = new ArrayList<>();
        try (Connection c = getConnection(Database.Definitionstore);
             var s = c.createStatement();
             var rs = s.executeQuery("select distinct reference from case_type")) {
            while (rs.next()) {
                caseTypeReferences.add(rs.getString("reference"));
            }
        }
        return caseTypeReferences;
    }

    @Override
    public void createIdamUser(String email, String... roles) {
        createIdamUser(new IdamUser(null, "A", "User", email, List.of(roles)));
    }

    @SneakyThrows
    @Override
    public String createIdamUser(IdamUser user) {
        // TODO: Allow creation of augmented accounts.
        if (!"localAuth".equals(System.getenv("RSE_LIB_AUTH-MODE"))) {
            return null;
        }
        var account = new LinkedHashMap<String, Object>();
        account.put("email", user.email());
        account.put("forename", user.forename());
        account.put("surname", user.surname());
        account.put("password", "password");
        account.put("roles", user.roles().stream().map(x -> Map.of("code", x)).collect(Collectors.toList()));
        if (user.quickLoginLabel() != null) {
            account.put("quickLogin", true);
            account.put("quickLoginLabel", user.quickLoginLabel());
        }
        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:5062/testing-support/accounts"))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(account)))
            .build();

        var client = HttpClient.newHttpClient();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (!String.valueOf(response.statusCode()).startsWith("2")) {
            throw new RuntimeException("Failed to create idam account" + response.statusCode());
        }
        var id = JsonParser.parseString(response.body()).getAsJsonObject().get("uuid").getAsString();
        RefData.recordIdamUser(user.email(), id, user.forename(), user.surname());
        return id;
    }

    @Override
    public void createJudicialUser(String email, String personalCode) {
        RefData.addJudge(email, personalCode);
    }

    @SneakyThrows
    public void createProfile(String id, String jurisdiction, String caseType, String state) {
        var json = new Gson().toJson(List.of(Map.of(
            "id", id,
            "work_basket_default_jurisdiction", jurisdiction,
            "work_basket_default_case_type", caseType,
            "work_basket_default_state", state
        )));
        var request = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:4453/user-profile/users"))
            .header("content-type", "application/json")
            .header("ServiceAuthorization", generateDummyS2SToken("ccd_data"))
            .PUT(HttpRequest.BodyPublishers.ofString(json))
            .build();

        var client = HttpClient.newHttpClient();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (!String.valueOf(response.statusCode()).startsWith("2")) {
            throw new RuntimeException("Failed to create user profile: HTTP " + response.statusCode());
        }
    }

    @SneakyThrows
    public void createRoles(String... roles) {
        for (String role : roles) {
            var json = new Gson().toJson(Map.of(
                "role", role,
                "security_classification", "PUBLIC"
            ));

            var request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:4451/api/user-role"))
                .header("content-type", "application/json")
                .header("Authorization", "Bearer " + buildJwt())
                .header("ServiceAuthorization", generateDummyS2SToken("ccd_data"))
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build();

            var client = HttpClient.newHttpClient();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (!String.valueOf(response.statusCode()).startsWith("2")) {
                throw new RuntimeException(
                    "Failed to create role: HTTP " + response.statusCode() + " " + response.body());
            }
        }
    }

    @SneakyThrows
    public void configureRoleAssignments(String json) {
        try (var c = getConnection(Database.AM)) {
            // To use the uuid generation function.
            c.createStatement().execute(
                "create extension if not exists pgcrypto"
            );

            var url = CFTLibApiImpl.class.getClassLoader().getResource("cftlib-populate-am.sql");
            var sql = Resources.toString(url, StandardCharsets.UTF_8);
            var p = c.prepareStatement(sql);
            p.setString(1, SubstantiveRoles.fromServiceConfiguration().mark(json));
            p.execute();
        }
    }

    @SneakyThrows
    public void importDefinition(byte[] def) {
        // Track the last imported definition and skip the import if there is no change.
        var hash = DigestUtils.md5DigestAsHex(def);
        if (lastImportHash != null) {
            if (hash.equals(lastImportHash)) {
                System.out.println("Definition up to date, no import necessary!");
                return;
            }
        }
        lastImportHash = hash;
        postDefinition(def);
    }

    @SneakyThrows
    @Override
    public void importDefinition(File def) {
        importDefinition(Files.readAllBytes(def.toPath()));
    }

    @SneakyThrows
    @Override
    public void importJsonDefinition(File defFolder) {
        if (!defFolder.isDirectory()) {
            throw new FileNotFoundException(defFolder.getCanonicalPath());
        }
        postDefinition(defFolder.getCanonicalPath().getBytes(StandardCharsets.UTF_8));
    }

    @SneakyThrows
    @Override
    public void importJsonDefinition(File defFolder, File template, Map<String, String> substitutions,
                                     String... excludedFilenamePatterns) {
        if (!defFolder.isDirectory()) {
            throw new FileNotFoundException(defFolder.getCanonicalPath());
        }
        if (template != null && !template.isFile()) {
            throw new FileNotFoundException(template.getCanonicalPath());
        }
        var request = new JsonDefinitionImport(
                defFolder.getCanonicalPath(),
                template == null ? null : template.getCanonicalPath(),
                substitutions,
                List.of(excludedFilenamePatterns)
        );
        postDefinition((JsonDefinitionImport.PREFIX + new Gson().toJson(request)).getBytes(StandardCharsets.UTF_8));
    }

    @SneakyThrows
    void postDefinition(byte[] data) {
        HttpPost uploadFile = new HttpPost("http://localhost:4451/import");
        uploadFile.addHeader("Authorization", "Bearer " + buildJwt());
        uploadFile.addHeader("ServiceAuthorization", generateDummyS2SToken("ccd_gw"));
        MultipartEntityBuilder builder = MultipartEntityBuilder.create();
        builder.addBinaryBody(
                "file",
                data,
                ContentType.MULTIPART_FORM_DATA,
                "definition"
        );

        HttpEntity multipart = builder.build();
        uploadFile.setEntity(multipart);
        CloseableHttpClient httpClient = HttpClients.createDefault();
        CloseableHttpResponse response = httpClient.execute(uploadFile);

        if (!String.valueOf(response.getStatusLine().getStatusCode()).startsWith("2")) {
            var body = EntityUtils.toString(response.getEntity());
            throw new RuntimeException(
                    "Failed to import definition: HTTP " + response.getStatusLine().getStatusCode() + " " + body);
        }
    }


    @SneakyThrows
    @Override
    public Connection getConnection(Database database) {
        return DriverManager.getConnection(
                "jdbc:postgresql://" + CftlibConfig.dbHost() + ":" + CftlibConfig.dbPort()
                    + "/" + String.valueOf(database).toLowerCase(),
                CftlibConfig.dbUsername(), CftlibConfig.dbPassword());
    }

    @SneakyThrows
    @Override
    public void createGlobalSearchIndex() {
        if (CftlibConfig.esMode() == CftlibConfig.EsMode.STUB) {
            // The definition store's elastic support, including this endpoint, is switched off
            // alongside the indexers, and the stub derives the global search index from case data.
            return;
        }
        HttpPost create = new HttpPost("http://localhost:4451/elastic-support/global-search/index");
        create.addHeader("Authorization", "Bearer " + buildJwt());
        create.addHeader("ServiceAuthorization", generateDummyS2SToken("ccd_gw"));
        var response = HttpClients.createDefault().execute(create);

        if (!String.valueOf(response.getStatusLine().getStatusCode()).startsWith("2")) {
            var body = EntityUtils.toString(response.getEntity());
            throw new RuntimeException(
                    "Failed to create GlobalSearch ElasticSearch index: HTTP "
                            + response.getStatusLine().getStatusCode() + " " + body);
        }
    }

    /**
     * Retrieves the definition for a given case type as a JSON string.
     * This calls the ccd-definition-store API endpoint to get the fully resolved
     * case type definition.
     */
    @SneakyThrows
    String getCaseTypeDefinitionFromDefinitionStore(String caseTypeId) {
        var url = "http://localhost:4451/api/data/case-type/" + caseTypeId;
        var request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer " + buildJwt())
            .header("ServiceAuthorization", generateDummyS2SToken("ccd_data"))
            .GET()
            .build();

        var client = HttpClient.newHttpClient();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());

        if (!String.valueOf(response.statusCode()).startsWith("2")) {
            throw new RuntimeException("Failed to get case type '" + caseTypeId + "'. HTTP Status: "
                + response.statusCode() + ", Body: " + response.body());
        }

        return response.body();
    }
}
