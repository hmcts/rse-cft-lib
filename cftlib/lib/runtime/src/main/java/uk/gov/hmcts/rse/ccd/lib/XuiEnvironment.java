package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;

/**
 * The environment the two XUI apps run with, for both docker and host process mode.
 *
 * <p>Docker compose consumes this via the generated env_file that {@link ComposeRunner} writes,
 * and {@link Xui} passes it straight to the node process. The {@code ${VAR:-default}} semantics
 * of the compose file are preserved by {@link #value}: a variable that is unset or empty in the
 * interpolation source falls back to the default.
 */
final class XuiEnvironment {
    // The script ExUI loads to show the hearings services' jurisdictions, in the runtime's resources.
    static final String HEARINGS_PRELOAD = "/xui/cftlib-hearings.js";
    // Where compose mounts it in the ExUI container.
    static final String CONTAINER_HEARINGS_PRELOAD = "/opt/cftlib/cftlib-hearings.js";
    // Where a build sets the hearings component ExUI calls for a jurisdiction, in place of a hearings service's: any
    // variable passed to ExUI as it is, and the one cftlib passes on itself.
    private static final String HEARINGS_COMPONENT_OVERRIDE = "RSE_LIB_XUI_ENV_SERVICES_HEARINGS_COMPONENT_API_";
    private static final String PRIVATELAW_HEARINGS_COMPONENT = "XUI_SERVICES_HEARINGS_COMPONENT_API_PRIVATELAW";


    static final String XUI_ENV_PREFIX = "RSE_LIB_XUI_ENV_";
    // ExUI's URLs for rd-commondata-api, rd-location-ref-api and rd-judicial-api, which the refData feature serves.
    static final List<String> REF_DATA_SERVICES = List.of("SERVICES_PRD_COMMONDATA_API", "SERVICES_PRD_LOCATION_API",
        "SERVICES_LOCATION_API", "SERVICES_LOCATION_REF_API_URL", "SERVICES_PRD_JUDICIAL_API",
        "SERVICES_CASE_JUDICIAL_API");

    private static final String DOCKER_JVM_HOST = "host.docker.internal";
    private static final String APPINSIGHTS_CONNECTION_STRING =
        "InstrumentationKey=dummy-key;IngestionEndpoint=https://uksouth-0.in.applicationinsights.azure.com/";

    /**
     * Where an XUI app runs relative to the JVM hosting the CFT services.
     */
    enum Network {
        /** In a container, reaching the JVM across the docker bridge. */
        DOCKER,
        /** On the host, reaching the JVM on localhost. */
        HOST
    }

    private XuiEnvironment() {
    }

    /**
     * The variables compose interpolates from, which are the JVM's environment overlaid with its
     * system properties. Auto-managed AAT secrets are set as system properties and must be visible
     * here for both modes to resolve them the same way.
     */
    static Map<String, String> interpolationSource() {
        return interpolationSource(System.getenv(), System.getProperties());
    }

    static Map<String, String> interpolationSource(Map<String, String> env, Properties properties) {
        var source = new LinkedHashMap<String, String>();
        if (env != null) {
            source.putAll(env);
        }
        if (properties != null) {
            for (var key : properties.stringPropertyNames()) {
                source.put(key, properties.getProperty(key));
            }
        }
        return source;
    }

    static Map<String, String> manageCases(Map<String, String> rawSource, Network network, int port) {
        var source = withLocalAuth(rawSource, network);
        var jvm = "http://" + jvmHost(source, network);
        var datastore = jvm + ":4452";
        var caseAssignment = jvm + ":4454";
        var roleAssignment = jvm + ":4096";
        var docAssembly = value(source, "XUI_EM_DOCASSEMBLY_API",
            "http://dg-docassembly-aat.service.core-compute-aat.internal");
        var waTaskApi = value(source, "SERVICES_WORK_ALLOCATION_TASK_API",
            "http://wa-task-management-api-aat.service.core-compute-aat.internal");
        var locationRefApi = "http://rd-location-ref-api-aat.service.core-compute-aat.internal";
        var judicialApi = "http://rd-judicial-api-aat.service.core-compute-aat.internal";

        var env = new LinkedHashMap<String, String>();
        env.put("PORT", Integer.toString(port));
        env.put("FEATURE_APP_INSIGHTS_ENABLED", "false");
        env.put("FEATURE_SECURE_COOKIE_ENABLED", "false");
        env.put("FEATURE_REDIS_ENABLED", "false");
        env.put("JURISDICTIONS", value(source, "XUI_JURISDICTIONS",
            "DIVORCE,PROBATE,SSCS,PRIVATELAW,PUBLICLAW,ADOPTION,CIVIL,EMPLOYMENT"));
        env.put("MICROSERVICE", "xui_webapp");
        env.put("PROTOCOL", "http");
        env.put("XUI_ENV", "local");
        env.put("DEBUG", "*:*");
        env.put("SERVICES_DOCUMENTS_API", value(source, "XUI_DOCUMENTS_API",
            "http://dm-store-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_DOCUMENTS_API_V2", value(source, "XUI_DOCUMENTS_API_V2", jvm + ":4455"));
        env.put("SERVICES_PAYMENTS_URL", "http://payment-api-aat.service.core-compute-aat.internal");
        env.put("SERVICES_EM_ANNO_API", datastore);
        env.put("SERVICES_CCD_COMPONENT_API", datastore);
        env.put("SERVICES_CCD_DATA_STORE_API", datastore);
        env.put("SERVICES_CCD_CASE_ASSIGNMENT_API", caseAssignment);
        env.put("SERVICES_IDAM_API_URL", value(source, "XUI_IDAM_API_URL",
            "https://idam-api.aat.platform.hmcts.net"));
        env.put("SERVICES_IDAM_CLIENT_ID", "xuiwebapp");
        env.put("SERVICES_IDAM_LOGIN_URL", value(source, "XUI_IDAM_LOGIN_URL",
            "https://idam-web-public.aat.platform.hmcts.net"));
        env.put("SERVICES_IDAM_INDEX_URL", "/");
        env.put("SERVICES_IDAM_OAUTH_CALLBACK_URL", "/oauth2/callback");
        env.put("SERVICES_EM_DOCASSEMBLY_API", docAssembly);
        env.put("HEALTH_EM_DOCASSEMBLY_API", docAssembly + "/health");
        env.put("SERVICES_S2S", value(source, "XUI_S2S_URL",
            "http://rpe-service-auth-provider-aat.service.core-compute-aat.internal"));
        env.put("SYSTEM_USER_NAME", value(source, "XUI_SYSTEM_USER_NAME", "cwd_system@mailinator.com"));
        env.put("SYSTEM_USER_PASSWORD", value(source, "XUI_SYSTEM_USER_PASSWORD", "password"));
        env.put("REDISCLOUD_URL", "http://localhost:6780");
        env.put("HEALTH_CCD_COMPONENT_API", datastore + "/health");
        env.put("HEALTH_CCD_DATA_API", datastore + "/health");
        env.put("SERVICES_PRD_API", professionalApi(source, network));
        env.put("APPINSIGHTS_INSTRUMENTATIONKEY", "TESTVAR");
        env.put("APPINSIGHTS_CONNECTION_STRING", APPINSIGHTS_CONNECTION_STRING);
        env.put("IDAM_SECRET", value(source, "XUI_OAUTH_SECRET", "AAAAAAAAAAAAAAA"));
        env.put("S2S_SECRET", value(source, "XUI_SERVICE_KEY", "AAAAAAAAAAAAAAAA"));
        env.put("SESSION_SECRET", value(source, "XUI_SESSION_SECRET", "secretSauce"));
        env.put("LAUNCH_DARKLY_CLIENT_ID", value(source, "XUI_LD_ID", "5de6610b23ce5408280f2268"));
        env.put("SERVICES_ROLE_ASSIGNMENT_API", roleAssignment);
        env.put("HEALTH_ROLE_ASSIGNMENT_API", roleAssignment + "/health");
        env.put("SERVICES_PRD_COMMONDATA_API", value(source, "SERVICES_PRD_COMMONDATA_API",
            "http://rd-commondata-api-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_PRD_LOCATION_API", value(source, "SERVICES_PRD_LOCATION_API", locationRefApi));
        env.put("SERVICES_PRD_JUDICIAL_API", value(source, "SERVICES_PRD_JUDICIAL_API", judicialApi));
        env.put("SERVICES_CASE_CASEWORKER_API", value(source, "SERVICES_CASE_CASEWORKER_API",
            "http://rd-caseworker-ref-api-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_CASE_JUDICIAL_API", value(source, "SERVICES_CASE_JUDICIAL_API", judicialApi));
        env.put("SERVICES_CASE_JUDICALWORKER_API", value(source, "SERVICES_CASE_JUDICALWORKER_API",
            "http://rd-judicial-ref-api-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_LOCATION_API", value(source, "SERVICES_LOCATION_API", locationRefApi));
        env.put("SERVICES_WORK_ALLOCATION_TASK_API", waTaskApi);
        env.put("HEALTH_WORK_ALLOCATION_TASK_API", waTaskApi + "/health");
        env.put("SERVICES_LOCATION_REF_API_URL", value(source, "SERVICES_LOCATION_REF_API_URL", locationRefApi));
        env.put("FEATURE_WORKALLOCATION_ENABLED", value(source, "FEATURE_WORKALLOCATION_ENABLED", "false"));
        env.put("WA_SUPPORTED_JURISDICTIONS", value(source, "WA_SUPPORTED_JURISDICTIONS",
            "IA,CIVIL,PRIVATELAW,PUBLICLAW,EMPLOYMENT,ST_CIC"));
        env.put("SERVICES_HMC_HEARINGS_COMPONENT_API", value(source, "XUI_SERVICES_HMC_HEARINGS_COMPONENT_API",
            "http://hmc-cft-hearing-service-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_HEARINGS_COMPONENT_API_PRIVATELAW",
            value(source, "XUI_SERVICES_HEARINGS_COMPONENT_API_PRIVATELAW",
                "http://fis-hmc-api-aat.service.core-compute-aat.internal"));
        env.put("SERVICES_JUDICIAL_BOOKING_API_PATH", value(source, "SERVICES_JUDICIAL_BOOKING_API_PATH",
            "http://am-judicial-booking-service-aat.service.core-compute-aat.internal"));
        env.put("DOCUMENT_UPLOAD_THROTTLE_INITIAL_MS", "0");
        env.put("DOCUMENT_UPLOAD_THROTTLE_MAX_MS", "0");

        var services = Features.enabled(source, "hmc")
            ? BootConfig.get().hearingsServices() : List.<HearingsService>of();
        if (!services.isEmpty()) {
            if (services.stream().anyMatch(service -> service.jurisdiction().equalsIgnoreCase("PRIVATELAW"))
                && value(source, PRIVATELAW_HEARINGS_COMPONENT, null) == null) {
                // Only cftlib's default, which the PRIVATELAW hearings service replaces.
                env.remove("SERVICES_HEARINGS_COMPONENT_API_PRIVATELAW");
            }
            hearingsComponentSettings(rawSource, services).forEach(setting -> System.out.println("**** Cftlib: "
                + setting + " is set. Where it is the hearings component ExUI reads for a jurisdiction a "
                + "CFTLibBootConfigurer gave a HearingsService for, ExUI calls it in place of that service, and says "
                + "so in its log. Remove it if you meant the HearingsService."));
            env.putAll(hearingsServices(services, jvm, hearingsPreload(network)));
        }
        var overrides = overrides(rawSource);
        if (env.containsKey("NODE_OPTIONS") && overrides.containsKey("NODE_OPTIONS")) {
            overrides.put("NODE_OPTIONS", env.get("NODE_OPTIONS") + " " + overrides.get("NODE_OPTIONS"));
        }
        env.putAll(overrides);
        return forNetwork(env, network);
    }

    /**
     * What ExUI needs to show each hearings service's hearings, in this JVM, for a case in its jurisdiction: the
     * services, and the script that reads them as ExUI starts. ExUI shows the Hearings tab only for the jurisdictions
     * in a list compiled into it, and reads the hearings component from services.hearings.{jurisdiction}.serviceApi
     * only for a jurisdiction in HEARINGS_JURISDICTIONS, so the script adds to both, using ExUI's own config files for
     * the defaults and the variables' names. See {@code xui/cftlib-hearings.js}.
     */
    static Map<String, String> hearingsServices(List<HearingsService> services, String jvm, String preload) {
        var env = new LinkedHashMap<String, String>();
        if (services.isEmpty()) {
            return env;
        }
        var json = new JsonArray();
        for (var service : services) {
            var item = new JsonObject();
            item.addProperty("jurisdiction", service.jurisdiction().toUpperCase(Locale.ROOT));
            item.addProperty("serviceApi", jvm + ":" + service.port());
            json.add(item);
        }
        env.put("CFTLIB_HEARINGS_SERVICES", json.toString());
        // Node reads a backslash in NODE_OPTIONS as an escape, and takes a Windows path with forward slashes.
        env.put("NODE_OPTIONS", "--require \"" + preload.replace('\\', '/') + "\"");
        return env;
    }

    /**
     * Where the ExUI on a network loads the hearings script from: mounted in the container, or written beside cftlib's
     * other files on the host.
     */
    static String hearingsPreload(Network network) {
        return network == Network.DOCKER ? CONTAINER_HEARINGS_PRELOAD : hostHearingsPreload().toString();
    }

    // Named for its content, so builds on other cftlib versions sharing the temporary directory don't change the
    // script under one another's ExUI.
    static Path hostHearingsPreload() {
        try (var script = Objects.requireNonNull(XuiEnvironment.class.getResourceAsStream(HEARINGS_PRELOAD))) {
            var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(script.readAllBytes()));
            return Path.of(System.getProperty("java.io.tmpdir"), "cftlib",
                "cftlib-hearings-" + hash.substring(0, 12) + ".js");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Writes the hearings script, which ExUI loads only when a build declares hearings services. It is written beside
     * the file and moved into place, so a node process starting meanwhile never reads part of it.
     */
    static void writeHearingsPreload(Path file) {
        try (var script = Objects.requireNonNull(XuiEnvironment.class.getResourceAsStream(HEARINGS_PRELOAD))) {
            Files.createDirectories(file.getParent());
            var written = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                Files.copy(script, written, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(written, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(written);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // The settings a build has given that ExUI reads as a jurisdiction's hearings component, which win over a hearings
    // service's for that jurisdiction: those passed to ExUI as they are, and PRIVATELAW's, which cftlib passes on.
    static List<String> hearingsComponentSettings(Map<String, String> source, List<HearingsService> services) {
        var privateLaw = services.stream().anyMatch(service -> service.jurisdiction().equalsIgnoreCase("PRIVATELAW"));
        return source.entrySet().stream()
            .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
            .map(Map.Entry::getKey)
            .filter(key -> key.startsWith(HEARINGS_COMPONENT_OVERRIDE)
                || privateLaw && key.equals(PRIVATELAW_HEARINGS_COMPONENT))
            .sorted()
            .toList();
    }

    /**
     * Consuming builds set XUI variables of their own pointing at the docker host alias, which
     * means nothing to a process on that host, so the alias is rewritten wherever it appears
     * rather than only in the values computed here.
     */
    private static Map<String, String> forNetwork(Map<String, String> env, Network network) {
        if (network != Network.HOST) {
            return env;
        }
        var rewritten = new LinkedHashMap<String, String>();
        env.forEach((key, value) -> rewritten.put(key,
            value == null ? null : value.replace(DOCKER_JVM_HOST, "localhost")));
        return rewritten;
    }

    static Map<String, String> manageOrg(Map<String, String> rawSource, Network network, int port) {
        var source = withLocalAuth(rawSource, network);
        var jvm = "http://" + jvmHost(source, network);
        var caseAssignment = jvm + ":4454";

        var env = new LinkedHashMap<String, String>();
        env.put("PORT", Integer.toString(port));
        env.put("DEBUG", "*:*");
        env.put("IDAM_API_SERVICE", value(source, "XUI_IDAM_API_URL",
            "https://idam-api.aat.platform.hmcts.net"));
        env.put("IDAM_WEB_SERVICE", value(source, "XUI_IDAM_LOGIN_URL",
            "https://idam-web-public.aat.platform.hmcts.net"));
        env.put("RD_PROFESSIONAL_API_SERVICE", professionalApi(source, network));
        env.put("S2S_SERVICE", value(source, "XUI_S2S_URL",
            "http://rpe-service-auth-provider-aat.service.core-compute-aat.internal"));
        env.put("FEE_AND_PAY_API", "http://payment-api-aat.service.core-compute-aat.internal");
        env.put("SERVICES_CCD_DATA_STORE_API", jvm + ":4452");
        env.put("SYSTEM_USER_NAME", value(source, "XUI_SYSTEM_USER_NAME", "cwd_system@mailinator.com"));
        env.put("SYSTEM_USER_PASSWORD", value(source, "XUI_SYSTEM_USER_PASSWORD", "password"));
        env.put("ACA_SERVICE_API_BASEURL", caseAssignment);
        env.put("SERVICES_MCA_PROXY_API", caseAssignment);
        env.put("APPINSIGHTS_INSTRUMENTATIONKEY", "AAAAAAAAAAAAAAAC");
        env.put("APPINSIGHTS_CONNECTION_STRING", APPINSIGHTS_CONNECTION_STRING);
        env.put("IDAM_SECRET", value(source, "XUI_MANAGE_ORG_OAUTH_SECRET", "AAAAAAAAAAAAAAA"));
        env.put("S2S_SECRET", value(source, "XUI_SERVICE_KEY", "AAAAAAAAAAAAAAAA"));
        env.put("LAUNCH_DARKLY_CLIENT_ID", value(source, "XUI_LD_ID", "5de6610b23ce5408280f2268"));
        env.put("APPINSIGHTS_INSTRUMENTATIONKEY_MO", "AAAAAAAAAAAAAAAC");
        env.put("GOOGLE_ANALYTICS_KEY", "AAAAAAAAAAAAAAAC");
        env.put("REDISCLOUD_URL", "AAAAAAAAAAAAAAAC");
        env.put("NODE_CONFIG_ENV", "local");
        env.put("IDAM_CLIENT", "xuimowebapp");
        env.put("MICROSERVICE", "xui_webapp");
        env.put("OAUTH_CALLBACK_URL", "/oauth2/callback");
        env.put("PROTOCOL", "http");
        env.put("SESSION_SECRET", value(source, "XUI_SESSION_SECRET", "secretSauce"));
        env.put("CASE_TYPES", value(source, "XUI_MANAGE_ORGANISATIONS_CASETYPES",
            "NFD,Caveat,GrantOfRepresentation"));
        env.put("FEATURE_APP_INSIGHTS_ENABLED", "false");
        env.put("FEATURE_PROXY_ENABLED", "false");
        env.put("FEATURE_SECURE_COOKIE_ENABLED", "false");
        env.put("FEATURE_TERMS_AND_CONDITIONS_ENABLED", "false");
        env.put("FEATURE_HELMET_ENABLED", "false");
        env.put("FEATURE_REDIS_ENABLED", "false");
        env.put("FEATURE_OIDC_ENABLED", "false");
        env.put("LOGGING", "debug");

        // Declared with no value in compose, which passes the variable through only when it is set.
        passThrough(env, rawSource, "LOGIN_ROLE_MATCHER");
        passThrough(env, rawSource, "SERVICES_TERMS_AND_CONDITIONS_API_SERVICE");
        passThrough(env, rawSource, "MANAGE_CASE_LINK");
        passThrough(env, rawSource, "MANAGE_ORG_LINK");

        return forNetwork(env, network);
    }

    /**
     * rd-professional-api, as XUI reaches it. RD_PROFESSIONAL_API_URL is the build's own service's variable, so it
     * names the host as that service sees it: a stub on localhost is the JVM's host to XUI in a container.
     */
    private static String professionalApi(Map<String, String> source, Network network) {
        var url = value(source, "RD_PROFESSIONAL_API_URL",
            "http://rd-professional-api-aat.service.core-compute-aat.internal");
        var host = "//" + jvmHost(source, network);
        return url.replace("//localhost", host).replace("//127.0.0.1", host);
    }

    /**
     * The host XUI uses to reach the JVM. In process mode there is no container network, so the
     * {@code JVM_HOST} indirection collapses to localhost.
     */
    static String jvmHost(Map<String, String> source, Network network) {
        if (network == Network.HOST) {
            return "localhost";
        }
        return value(source, "JVM_HOST", DOCKER_JVM_HOST);
    }

    /**
     * The URL XUI redirects the browser to for login, which must be reachable from the browser
     * rather than from within the docker network.
     */
    static String xuiIdamLoginUrl(Map<String, String> source) {
        return value(source, "XUI_IDAM_LOGIN_URL",
            value(source, "IDAM_SIMULATOR_BASE_URL_OUTSIDE_NETWORK", "http://localhost:5062"));
    }

    /**
     * Arbitrary extra variables for manage cases, supplied as {@code RSE_LIB_XUI_ENV_<NAME>}
     * environment variables or system properties.
     */
    static Map<String, String> overrides(Map<String, String> source) {
        var output = new LinkedHashMap<String, String>();
        if (source == null) {
            return output;
        }
        for (var entry : source.entrySet()) {
            var key = entry.getKey();
            if (key == null || !key.startsWith(XUI_ENV_PREFIX)) {
                continue;
            }
            var stripped = key.substring(XUI_ENV_PREFIX.length());
            var value = entry.getValue();
            if (!stripped.isBlank() && value != null && !value.isBlank()) {
                output.put(stripped, value);
            }
        }
        return output;
    }

    /**
     * Points the XUI service URLs at the locally running CFT services when cftlib is managing auth.
     */
    private static Map<String, String> withLocalAuth(Map<String, String> source, Network network) {
        if (!"localAuth".equals(source.get("RSE_LIB_AUTH-MODE"))) {
            // ExUI keeps AAT's IDAM and S2S, but AAT's hearing service and task API cannot see the cases in cftlib's
            // CCD, so ExUI calls the ones in this JVM when the build runs them.
            var resolved = new LinkedHashMap<>(source);
            withLocalHearings(resolved, source, network);
            if (Features.enabled(source, "wa")) {
                resolved.put("SERVICES_WORK_ALLOCATION_TASK_API", value(source, "SERVICES_WORK_ALLOCATION_TASK_API",
                    "http://" + jvmHost(source, network) + ":8087"));
            }
            return resolved;
        }
        var host = "http://" + jvmHost(source, network);
        var runtime = host + ":5062";

        var resolved = new LinkedHashMap<>(source);
        resolved.put("XUI_S2S_URL", host + ":" + value(source, "RSE_LIB_S2S_PORT", "8489"));
        resolved.put("XUI_IDAM_API_URL", runtime);
        resolved.put("XUI_IDAM_LOGIN_URL", xuiIdamLoginUrl(source));
        resolved.put("SERVICES_WORK_ALLOCATION_TASK_API", host + ":8087");
        withLocalHearings(resolved, source, network);
        if (Features.enabled(source, "refData")) {
            // The reference data stand-in is in the runtime, on the S2S port.
            var refData = host + ":" + value(source, "RSE_LIB_S2S_PORT", "8489");
            for (var service : REF_DATA_SERVICES) {
                resolved.put(service, value(source, service, refData));
            }
        }
        // Placeholders so the XUI health checks pass without these services running.
        resolved.put("XUI_EM_DOCASSEMBLY_API", value(source, "XUI_EM_DOCASSEMBLY_API", runtime));
        resolved.put("XUI_DOCUMENTS_API", value(source, "XUI_DOCUMENTS_API", runtime));
        // Not XUI_DOCUMENTS_API_V2: that is CDAM, which is in the stack, and a placeholder there fails every upload
        // made in the browser.
        return resolved;
    }

    /**
     * Points ExUI at the hearing service in this JVM when the build runs hmc, unless the build names one itself. Only
     * that key is written, so whatever {@code resolved} already holds stays as it is.
     */
    private static void withLocalHearings(Map<String, String> resolved, Map<String, String> source, Network network) {
        if (Features.enabled(source, "hmc")) {
            var key = "XUI_SERVICES_HMC_HEARINGS_COMPONENT_API";
            resolved.put(key, value(source, key, "http://" + jvmHost(source, network) + ":" + Hearings.HEARING_SERVICE_PORT));
        }
    }

    private static void passThrough(Map<String, String> env, Map<String, String> source, String key) {
        var value = source.get(key);
        if (value != null) {
            env.put(key, value);
        }
    }

    private static String value(Map<String, String> source, String key, String defaultValue) {
        var value = source.get(key);
        return value == null || value.isEmpty() ? defaultValue : value;
    }
}
