package uk.gov.hmcts.rse;

import com.azure.identity.AzureCliCredentialBuilder;
import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import lombok.SneakyThrows;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.options.Option;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaToolchainService;

import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class CftlibExec extends JavaExec {
    /** The compose profiles cftlib manages itself, one per optional service. */
    private static final List<String> OWN_PROFILES = List.of("xui", "xui-mo");

    public AuthMode authMode = AuthMode.AAT;
    // Set by the plugin for a task that only works with one mode, which RSE_LIB_AUTH_MODE then cannot change.
    public boolean authModeFixed;
    public DependencyMode dependencyMode = DependencyMode.Docker;
    // Optional parts of the stack this task runs, as Feature names. RSE_LIB_FEATURES adds more for one run.
    public List<String> features = new ArrayList<>();
    private List<String> testPatterns = List.of();

    public CftlibExec() {
        useJava21(this);
    }

    @Option(option = "tests", description = "Run matching cftlibTest classes; supports simple names, full names and *.")
    public void setTests(List<String> patterns) {
        if (!"cftlibTest".equals(getName())) {
            throw new InvalidUserDataException("--tests is supported by cftlibTest only.");
        }
        testPatterns = List.copyOf(patterns);
    }

    public void features(String... names) {
        features.addAll(Arrays.asList(names));
    }

    /**
     * The auth mode, which RSE_LIB_AUTH_MODE (local or aat) overrides, so a deployment can choose without the build
     * script changing.
     */
    @Internal
    public AuthMode getResolvedAuthMode() {
        if (authModeFixed) {
            return authMode;
        }
        var chosen = getEnvironment().get("RSE_LIB_AUTH_MODE");
        if (chosen == null || String.valueOf(chosen).isBlank()) {
            return authMode;
        }
        return switch (String.valueOf(chosen).trim().toLowerCase()) {
            case "local" -> AuthMode.Local;
            case "aat" -> AuthMode.AAT;
            default -> throw new InvalidUserDataException("RSE_LIB_AUTH_MODE=" + chosen
                + " is not valid. Expected one of [local, aat].");
        };
    }

    @Internal
    public Set<Feature> getResolvedFeatures() {
        return Feature.resolve(features, getEnvironment(), getResolvedAuthMode() == AuthMode.Local);
    }

    void checkFeaturesSupportAuthMode() {
        if (getResolvedAuthMode() == AuthMode.Local) {
            return;
        }
        var localOnly = getResolvedFeatures().stream().filter(Feature::requiresLocalAuth).map(Enum::name).toList();
        if (!localOnly.isEmpty()) {
            throw new InvalidUserDataException("The " + String.join(" and ", localOnly)
                + (localOnly.size() == 1 ? " feature needs" : " features need") + " authMode = AuthMode.Local on "
                + getName() + ", since it serves the reference data that ExUI reads from AAT otherwise.");
        }
    }

    @Internal
    public List<String> getTestArguments() {
        if (testPatterns.isEmpty()) {
            return List.of("execute", "--select-package=uk.gov.hmcts");
        }
        String expression = testPatterns.stream().map(pattern -> {
            String regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
            return pattern.contains(".") ? regex : "(?:.*[.$])?" + regex;
        }).collect(Collectors.joining("|"));
        return List.of("execute", "--select-package=uk.gov.hmcts",
            "--include-classname=" + expression, "--fail-if-no-tests");
    }

    @Override
    public void exec() {
        configure();
        super.exec();
    }

    void configure() {
        checkFeaturesSupportAuthMode();
        setRequiredJvmArgs();
        setStandardEnvVars();
        resolveDependencies();
        persistIdamUsers();
        if (getResolvedAuthMode() == AuthMode.Local) {
            environment("RSE_LIB_AUTH-MODE", "localAuth");

            // S2S simulator
            environment("IDAM_S2S-AUTH_URL", "http://localhost:${RSE_LIB_S2S_PORT:8489}");
            // Required by CDAM
            environment("S2S_URL", "http://localhost:${RSE_LIB_S2S_PORT:8489}");

            // Idam simulator
            environment("IDAM_API_URL", "${IDAM_SIMULATOR_BASE_URL:http://localhost:5062}");

            environment("CASE_DOCUMENT_AM_URL", "http://localhost:4455");

            environment("RSE_LIB_IDAM_OIDC_URL", "${IDAM_API_URL}");
            environment("OIDC_ISSUER", "${IDAM_API_URL}");
            environment("IDAM_SECURITY_ALLOWED_ISSUER_0", "${IDAM_API_URL}/o");
            environment("SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_ISSUER_URI",
                "${IDAM_API_URL}/o");
        } else {
            // AAT
            fetchAndSetAATSecrets();
            setAatOidc();
        }
    }

    void setAatOidc() {
        setAatIssuers();
        environment("SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_ISSUER_URI",
            getEnvironment().get("RSE_LIB_IDAM_OIDC_URL") + "/o");
    }

    // The services add /o themselves, so a value given with /o, or a trailing slash, would double it.
    static String oidcBase(String url) {
        return url.trim().replaceAll("(/+o)?/*$", "");
    }

    @SneakyThrows
    void persistIdamUsers() {
        if (getResolvedAuthMode() != AuthMode.Local || !"bootWithCCD".equals(getName())) {
            return;
        }
        var store = CftLibPlugin.cftlibBuildDir(getProject()).dir("idam-simulator");
        if (getEnvironment().get("RSE_LIB_CLEAN_BOOT") != null || getEnvironment().get("CI") != null) {
            getProject().delete(store);
        }
        defaultTo("SIMULATOR_STORAGE_TYPE", "persistent");
        defaultTo("SIMULATOR_STORAGE_PERSISTENT_FILE", store.file("users.db").getAsFile().getCanonicalPath());
    }

    /**
     * Settles which dependencies this run brings up. Done here rather than when the task is
     * created, because {@link #dependencyMode} is assigned by the consuming build afterwards.
     */
    void resolveDependencies() {
        // An inherited or explicitly configured value wins, so the mode can be flipped
        // from the environment without editing the build script. Blank counts as unset, as it
        // does everywhere else it is read.
        if (unset("RSE_LIB_DEPENDENCY_MODE")) {
            environment("RSE_LIB_DEPENDENCY_MODE", dependencyMode.name().toLowerCase());
        }
        // A test suite needs XUI only if it drives the browser. In process mode starting it
        // clones and builds it from source before the suite runs, and fails the boot outright
        // where the host's node is too old, so a process mode cftlibTest leaves it out unless
        // the suite asks for it. Docker mode starts the containers as it always has: a
        // consumer's suite may drive them, and nfdiv's does.
        if ("cftlibTest".equals(getName()) && processMode()) {
            offUnlessChosen("RSE_LIB_XUI");
            offUnlessChosen("RSE_LIB_XUI_MO");
        }
        checkServiceBusChoice();
        setComposeProfiles();
    }

    void checkServiceBusChoice() {
        if (!unset("RSE_LIB_SERVICEBUS")) {
            var value = String.valueOf(getEnvironment().get("RSE_LIB_SERVICEBUS")).trim();
            if (!List.of("docker", "external").contains(value.toLowerCase())) {
                throw new InvalidUserDataException("RSE_LIB_SERVICEBUS=" + value
                    + " is not valid. Expected one of [docker, external].");
            }
        }
    }

    // The issuers on AAT IDAM's tokens, as AAT deploys ccd-data-store-api, hmc-cft-hearing-service and
    // wa-task-management-api to accept them. Cftlib's services otherwise reject AAT tokens, as their defaults
    // are the simulator's or a local IDAM's. Anything already in the environment, such as from AAT's vault, wins.
    static final String AAT_FORGEROCK_ISSUER = "https://forgerock-am.service.core-compute-idam-aat2.internal:8443"
        + "/openam/oauth2/realms/root/realms/hmcts";
    static final String AAT_IDAM_OIDC_URL = "https://idam-web-public.aat.platform.hmcts.net";
    static final String AAT_WEB_PUBLIC_ISSUER = AAT_IDAM_OIDC_URL + "/o";
    static final String AAT_ACCESS_ISSUER = "https://hmcts-access.aat.platform.hmcts.net/o";

    void setAatIssuers() {
        // OIDC discovery is served by idam-web-public, as AAT deploys WA and HMC; IDAM_API_URL (from aat-env) is
        // idam-api, which the services keep for their API calls.
        defaultTo("RSE_LIB_IDAM_OIDC_URL", AAT_IDAM_OIDC_URL);
        environment("RSE_LIB_IDAM_OIDC_URL", oidcBase(String.valueOf(getEnvironment().get("RSE_LIB_IDAM_OIDC_URL"))));
        // Data-store always runs, so it always needs them.
        defaultTo("OIDC_ALLOWED_ISSUERS", String.join(",", AAT_WEB_PUBLIC_ISSUER, AAT_ACCESS_ISSUER,
            AAT_FORGEROCK_ISSUER));
        var features = getResolvedFeatures();
        if (features.contains(Feature.hmc)) {
            defaultTo("OIDC_ISSUER", AAT_FORGEROCK_ISSUER);
            var forgerock = unset("OIDC_ISSUER_FORGEROCK") ? AAT_FORGEROCK_ISSUER
                : String.valueOf(getEnvironment().get("OIDC_ISSUER_FORGEROCK"));
            defaultTo("RSE_LIB_OIDC_ISSUER_FORGEROCK", forgerock);
            defaultTo("OIDC_ISSUER_WEB_PUBLIC", AAT_WEB_PUBLIC_ISSUER);
            defaultTo("OIDC_ISSUER_HMCTS_ACCESS", AAT_ACCESS_ISSUER);
        }
        if (features.contains(Feature.wa)) {
            defaultTo("IDAM_SECURITY_ALLOWED_ISSUER_0", AAT_FORGEROCK_ISSUER);
            defaultTo("IDAM_SECURITY_ALLOWED_ISSUER_1", AAT_ACCESS_ISSUER);
            defaultTo("IDAM_SECURITY_ALLOWED_ISSUER_2", AAT_WEB_PUBLIC_ISSUER);
        }
    }

    private boolean processMode() {
        var mode = String.valueOf(getEnvironment().get("RSE_LIB_DEPENDENCY_MODE"));
        return "process".equalsIgnoreCase(mode.trim());
    }

    private void offUnlessChosen(String variable) {
        defaultTo(variable, "off");
    }

    private void defaultTo(String variable, String value) {
        if (unset(variable)) {
            environment(variable, value);
        }
    }

    private boolean unset(String variable) {
        var value = getEnvironment().get(variable);
        return value == null || String.valueOf(value).isBlank();
    }

    // The XUI containers sit behind a compose profile so that a run which does not want them
    // does not pay for the image pull. Compose started them whatever RSE_LIB_XUI said before.
    // The task's features bring their own profiles too.
    private void setComposeProfiles() {
        var profiles = new ArrayList<String>();
        if (wanted("RSE_LIB_XUI")) {
            profiles.add("xui");
        }
        if (wanted("RSE_LIB_XUI_MO")) {
            profiles.add("xui-mo");
        }
        var resolved = getResolvedFeatures();
        resolved.forEach(feature -> feature.composeProfiles.stream()
            .filter(profile -> !externalServiceBus(profile))
            .filter(profile -> !profiles.contains(profile))
            .forEach(profiles::add));
        // Read by the runtime, which prepares the features' dependencies such as their databases.
        environment("RSE_LIB_FEATURES", resolved.stream().map(Enum::name).collect(Collectors.joining(",")));
        var inherited = String.valueOf(getEnvironment().getOrDefault("COMPOSE_PROFILES", ""));
        for (var profile : inherited.split(",")) {
            var name = profile.trim();
            // A profile of cftlib's own is decided by the variable or feature that owns it, so an
            // ambient COMPOSE_PROFILES cannot bring back a service this run asked to keep down. Any
            // other profile is the consumer's and is passed along.
            if (name.isBlank() || profiles.contains(name) || ownProfile(name)) {
                continue;
            }
            profiles.add(name);
        }
        environment("COMPOSE_PROFILES", String.join(",", profiles));
    }

    // The emulator is the one something else starts, so compose is not to start another.
    private boolean externalServiceBus(String profile) {
        return "servicebus".equals(profile)
            && "external".equalsIgnoreCase(String.valueOf(getEnvironment().get("RSE_LIB_SERVICEBUS")).trim());
    }

    private static boolean ownProfile(String name) {
        return OWN_PROFILES.contains(name)
            || Arrays.stream(Feature.values()).anyMatch(feature -> feature.composeProfiles.contains(name));
    }

    private boolean wanted(String var) {
        return !"off".equalsIgnoreCase(String.valueOf(getEnvironment().get(var)));
    }

    // All services share a Java 21 JVM, and the classes they run are built for it.
    static void useJava21(JavaExec task) {
        var launcher = task.getProject().getExtensions().getByType(JavaToolchainService.class)
            .launcherFor(x -> {
                x.getLanguageVersion().set(JavaLanguageVersion.of("21"));
            });
        task.getJavaLauncher().set(launcher);
    }

    @SneakyThrows
    private void fetchAndSetAATSecrets() {
        // Cannot pull secrets running on continuous integration
        if (System.getenv("CI") != null) {
            return;
        }

        // Pin to a specific version of the .env file for reproducible builds.
        // This will need to be updated when the keyvault is modified.
        String version = "9965bd45e4b9480fbcef609a8a0151f3";

        var env = CftLibPlugin.cftlibBuildDir(getProject()).file(".aat-env-" + version).getAsFile();
        if (!env.exists()) {
            try (var os = new OutputStreamWriter(new FileOutputStream(getProject().file(env)))) {
                SecretClient secretClient = new SecretClientBuilder()
                        .credential(new AzureCliCredentialBuilder().build())
                        .vaultUrl("https://rse-cft-lib.vault.azure.net")
                        .buildClient();

                KeyVaultSecret secret = secretClient.getSecret("aat-env", version);

                os.write(secret.getValue());
            }
        }

        var lines = Files.readAllLines(env.toPath());
        for (String line : lines) {
            var index = line.indexOf("=");
            if (index != -1) {
                var key = line.substring(0, index);
                var value = line.substring(index + 1);
                environment(key, value);
            }
        }

    }

    @SneakyThrows
    private void setStandardEnvVars() {
        // We use a URLClassLoader for running spring applications so we must set this for spring's devtools to activate
        systemProperty("spring.devtools.restart.enabled", true);
        environment("APPINSIGHTS_INSTRUMENTATIONKEY", "key");
        environment("CORE_CASE_DATA_API_URL", "http://localhost:4452");
        environment("RSE_LIB_LOG_FOLDER", getProject().getLayout()
                .getBuildDirectory().dir("cftlib/logs").get().getAsFile().getCanonicalPath());
        // Documents stored by the runtime's dm-store stand-in.
        environment("RSE_LIB_DM_STORE_DIR", getProject().getLayout()
                .getBuildDirectory().dir("cftlib/dm-store").get().getAsFile().getCanonicalPath());
        // The hearing requests the runtime's HMI stand-in has received, which its /hmi page lists.
        environment("RSE_LIB_HMI_DIR", getProject().getLayout()
                .getBuildDirectory().dir("cftlib/hmi").get().getAsFile().getCanonicalPath());
        // The reference data the refData feature's stand-in serves, which the service supplies.
        defaultTo("RSE_LIB_REFDATA_DIR", getProject().file("src/cftlib/refdata").getCanonicalPath());
    }

    private void setRequiredJvmArgs() {
        jvmArgs("-Xverify:none");
        jvmArgs("-XX:TieredStopAtLevel=1");

        // Required by Access Management for Java 17.
        // https://github.com/x-stream/xstream/issues/101
        List.of("java.lang", "java.util", "java.lang.reflect", "java.text", "java.awt.font").forEach(x -> {
            jvmArgs("--add-opens", "java.base/" + x + "=ALL-UNNAMED");
        });
        jvmArgs("--add-opens", "java.desktop/java.awt.font=ALL-UNNAMED");
        // Every CFT application compiles into this one cache. Once it is full the JIT stops, and the method handles
        // an application then needs fail with "Out of space in CodeCache". 128m no longer fits them all.
        jvmArgs("-XX:ReservedCodeCacheSize=256m");
    }
}
