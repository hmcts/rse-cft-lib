package uk.gov.hmcts.rse;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CftLibPluginTest {

    @Test
    public void launchesSharedServicesOnJava21() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");

        CftlibExec task = project.getTasks().create("runServices", CftlibExec.class);

        assertThat(task.getJavaLauncher().get().getMetadata().getLanguageVersion().asInt()).isEqualTo(21);
    }

    @Test
    public void launchesTheRuntimeFirstAndTaskManagementWithWorkAllocationSettingsOnlyWithWa() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        project.getPlugins().apply(CftLibPlugin.class);
        CftlibExec task = (CftlibExec) project.getTasks().getByName("bootWithCCD");

        assertThat(manifests(task).get(0)).endsWith(File.separator + "runtime");
        assertThat(manifests(task)).anyMatch(m -> m.endsWith("cftlib" + File.separator + "wa-task-management-api"));

        task.features("wa");

        assertThat(manifests(task).get(0)).endsWith(File.separator + "runtime");
        assertThat(manifests(task)).anyMatch(m -> m.endsWith("wa" + File.separator + "wa-task-management-api"))
            .noneMatch(m -> m.endsWith("cftlib" + File.separator + "wa-task-management-api"));
    }

    private static List<String> manifests(CftlibExec task) {
        var args = new ArrayList<>(task.getArgs());
        task.getArgumentProviders().forEach(provider -> provider.asArguments().forEach(args::add));
        return args;
    }

    @Test
    public void leavesXuiOutOfAProcessModeTestSuiteHoweverTheModeWasChosen() {
        // The readme shows the build script form first, and a task's dependencyMode is assigned
        // after the plugin has created the task, so the choice can only be read as it runs.
        CftlibExec task = task("cftlibTest");
        task.dependencyMode = DependencyMode.Process;

        task.resolveDependencies();

        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_XUI", "off");
        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_XUI_MO", "off");
        assertThat(task.getEnvironment()).containsEntry("COMPOSE_PROFILES", "");
    }

    @Test
    public void startsTheXuiContainersForADockerModeTestSuite() {
        // Compose started them for every cftlibTest before the profiles existed, and a
        // consumer's suite may drive the browser.
        CftlibExec task = task("cftlibTest");

        task.resolveDependencies();

        assertThat(task.getEnvironment()).doesNotContainKey("RSE_LIB_XUI");
        assertThat(task.getEnvironment()).containsEntry("COMPOSE_PROFILES", "xui,xui-mo");
    }

    @Test
    public void testSuiteThatAsksForXuiInProcessModeGetsIt() {
        CftlibExec task = task("cftlibTest");
        task.dependencyMode = DependencyMode.Process;
        task.environment("RSE_LIB_XUI", "process");

        task.resolveDependencies();

        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_XUI", "process");
    }

    @Test
    public void processModeBootIsLeftWithItsXui() {
        // Only a test suite is given the default: bootWithCCD exists to be used.
        CftlibExec task = task("bootWithCCD");
        task.dependencyMode = DependencyMode.Process;

        task.resolveDependencies();

        assertThat(task.getEnvironment()).doesNotContainKey("RSE_LIB_XUI");
    }

    @Test
    public void startsTheServiceBusEmulatorWithTheServicebusFeature() {
        CftlibExec task = task("bootWithCCD");
        task.features("hmc");

        task.resolveDependencies();

        assertThat(task.getEnvironment().get("COMPOSE_PROFILES").toString().split(",")).contains("servicebus");
    }

    @Test
    public void leavesTheServiceBusEmulatorToTheBuildWhenItIsExternal() {
        CftlibExec task = task("bootWithCCD");
        task.dependencyMode = DependencyMode.Process;
        task.features("hmc");
        task.environment("RSE_LIB_SERVICEBUS", "external");
        task.environment("COMPOSE_PROFILES", "servicebus,mine");

        task.resolveDependencies();

        assertThat(task.getEnvironment()).containsEntry("COMPOSE_PROFILES", "xui,xui-mo,mine");
        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_FEATURES",
            "hmc,servicebus,localServices");
    }

    @Test
    public void rejectsAServiceBusChoiceItDoesNotKnow() {
        CftlibExec task = task("bootWithCCD");
        task.environment("RSE_LIB_SERVICEBUS", "embedded");

        assertThatThrownBy(task::resolveDependencies)
            .isInstanceOf(InvalidUserDataException.class)
            .hasMessageContaining("RSE_LIB_SERVICEBUS=embedded");
    }

    @Test
    public void writesTheServiceBusConfigWithTheFeaturesOfTheTaskThatNeedsIt() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        project.getPlugins().apply(CftLibPlugin.class);
        var task = (ServiceBusConfigExec) project.getTasks().getByName("writeServiceBusConfig");

        task.features("hmc");

        assertThat(task.getResolvedFeatures()).contains(Feature.servicebus, Feature.hmc);
        assertThat(task.getMainClass().get()).isEqualTo("uk.gov.hmcts.rse.ccd.lib.ServiceBusConfigMain");
    }

    @Test
    public void theEnvironmentChoosesTheAuthModeOverTheBuild() {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;

        assertThat(task.getResolvedAuthMode()).isEqualTo(AuthMode.Local);
        task.environment("RSE_LIB_AUTH_MODE", " AAT ");
        assertThat(task.getResolvedAuthMode()).isEqualTo(AuthMode.AAT);
        task.environment("RSE_LIB_AUTH_MODE", "local");
        task.authMode = AuthMode.AAT;
        assertThat(task.getResolvedAuthMode()).isEqualTo(AuthMode.Local);
        task.environment("RSE_LIB_AUTH_MODE", "");
        assertThat(task.getResolvedAuthMode()).isEqualTo(AuthMode.AAT);
    }

    @Test
    public void rejectsAnAuthModeItDoesNotKnow() {
        CftlibExec task = task("bootWithCCD");
        task.environment("RSE_LIB_AUTH_MODE", "simulator");

        assertThatThrownBy(task::getResolvedAuthMode)
            .isInstanceOf(InvalidUserDataException.class)
            .hasMessageContaining("RSE_LIB_AUTH_MODE=simulator");
    }

    @Test
    public void anAuthModeFromTheEnvironmentDecidesWhichFeaturesNeedLocalAuth() {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;
        task.features("refData");
        task.environment("RSE_LIB_AUTH_MODE", "aat");

        assertThatThrownBy(task::checkFeaturesSupportAuthMode).isInstanceOf(InvalidUserDataException.class);
    }

    @Test
    public void givesAatTokensTheIssuersAatDeploymentsAccept() {
        CftlibExec task = task("bootWithCCD");
        task.features("wa", "hmc");
        task.environment("OIDC_ISSUER", "https://mine");

        task.setAatIssuers();

        assertThat(task.getEnvironment())
            .containsEntry("OIDC_ISSUER", "https://mine")
            .containsEntry("RSE_LIB_OIDC_ISSUER_FORGEROCK", CftlibExec.AAT_FORGEROCK_ISSUER)
            .containsEntry("OIDC_ISSUER_WEB_PUBLIC", "https://idam-web-public.aat.platform.hmcts.net/o")
            .containsEntry("OIDC_ISSUER_HMCTS_ACCESS", "https://hmcts-access.aat.platform.hmcts.net/o")
            .containsEntry("IDAM_SECURITY_ALLOWED_ISSUER_0", CftlibExec.AAT_FORGEROCK_ISSUER)
            .containsEntry("IDAM_SECURITY_ALLOWED_ISSUER_1", "https://hmcts-access.aat.platform.hmcts.net/o")
            .containsEntry("IDAM_SECURITY_ALLOWED_ISSUER_2", "https://idam-web-public.aat.platform.hmcts.net/o");
        assertThat(CftlibExec.AAT_FORGEROCK_ISSUER).contains("idam-aat2.internal:8443/openam/oauth2/realms/root");
    }

    @Test
    public void pointsTheServicesOidcDiscoveryAtIdamWebPublicUnderAat() {
        CftlibExec task = task("bootWithCCD");
        task.setAatIssuers();
        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_IDAM_OIDC_URL", CftlibExec.AAT_IDAM_OIDC_URL);

        CftlibExec mine = task("cftlibTest");
        mine.environment("RSE_LIB_IDAM_OIDC_URL", "https://idam.example");
        mine.setAatIssuers();
        assertThat(mine.getEnvironment()).containsEntry("RSE_LIB_IDAM_OIDC_URL", "https://idam.example");

        var discovery = "${RSE_LIB_IDAM_OIDC_URL:${IDAM_API_URL}}";
        assertThat(Service.waTaskManagementApi.featureArgs(Feature.wa)).contains("--OPEN_ID_IDAM_URL=" + discovery);
        for (Service wa : List.of(Service.waCaseEventHandler, Service.waTaskMonitor)) {
            assertThat(wa.args).contains("--OPEN_ID_IDAM_URL=" + discovery);
        }
        for (Service hmc : List.of(Service.hmcCftHearingService, Service.hmcHmiInboundAdapter)) {
            assertThat(hmc.args).contains("--IDAM_OIDC_URL=" + discovery, "--idam.oidc.url=" + discovery);
        }
        assertThat(Service.ccdDataStoreApi.args).contains("--idam.oidc.url=" + discovery);
    }

    @Test
    public void givesTaskManagementTheIssuersOfTheIdamInUse() {
        // As an argument, which outranks the 'local' profile a build may run its own service with.
        assertThat(Service.waTaskManagementApi.args)
            .contains("--idam.security.allowed-issuers=${OIDC_ALLOWED_ISSUERS:${IDAM_API_URL}/o}");
    }

    @Test
    public void givesDataStoreTheIssuersOfTheIdamInUse() {
        // The simulator's, unless the environment names others.
        assertThat(Service.ccdDataStoreApi.args)
            .contains("--idam.security.allowed-issuers=${OIDC_ALLOWED_ISSUERS:${IDAM_API_URL}/o}");

        CftlibExec task = task("bootWithCCD");
        task.setAatIssuers();
        assertThat(task.getEnvironment()).containsEntry("OIDC_ALLOWED_ISSUERS",
            "https://idam-web-public.aat.platform.hmcts.net/o,https://hmcts-access.aat.platform.hmcts.net/o,"
                + CftlibExec.AAT_FORGEROCK_ISSUER);

        CftlibExec mine = task("cftlibTest");
        mine.environment("OIDC_ALLOWED_ISSUERS", "https://idam.example/o");
        mine.setAatIssuers();
        assertThat(mine.getEnvironment()).containsEntry("OIDC_ALLOWED_ISSUERS", "https://idam.example/o");
    }

    @Test
    public void publishesHearingUpdatesToAnHmcToCftTopicTheBuildCanMoveOffTheEmulator() {
        var emulator = "${RSE_LIB_SERVICEBUS_CONNECTION_STRING}";
        for (Service publisher : List.of(Service.hmcCftHearingService, Service.hmcHmiOutboundAdapter)) {
            assertThat(publisher.args).contains(
                "--HMC_SERVICE_BUS_CONNECTION_STRING=${RSE_LIB_HMC_TO_CFT_CONNECTION_STRING:" + emulator + "}",
                "--HMC_SERVICE_BUS_TOPIC=${RSE_LIB_HMC_TO_CFT_TOPIC:hmc-to-cft}");
        }
        assertThat(Service.hmcCftHearingService.args).contains(
            "--HMC_QUEUE_CONNECTION_STRING=" + emulator, "--HMC_OUTBOUND_QUEUE_CONNECTION_STRING=" + emulator);
        assertThat(Service.hmcHmiInboundAdapter.args).contains("--HMC_SERVICE_BUS_CONNECTION_STRING=" + emulator);
    }

    @Test
    public void basesEveryServicesIssuerUriOnTheOidcUrlUnderAat() {
        CftlibExec task = task("bootWithCCD");
        task.setAatOidc();
        assertThat(task.getEnvironment())
            .containsEntry("SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_ISSUER_URI", CftlibExec.AAT_WEB_PUBLIC_ISSUER);

        for (String given : List.of("https://idam.example/o", "https://idam.example/o/", "https://idam.example/")) {
            CftlibExec mine = task("cftlibTest");
            mine.environment("RSE_LIB_IDAM_OIDC_URL", given);
            mine.setAatOidc();
            assertThat(mine.getEnvironment())
                .containsEntry("RSE_LIB_IDAM_OIDC_URL", "https://idam.example")
                .containsEntry("SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_OIDC_ISSUER_URI", "https://idam.example/o");
        }
    }

    @Test
    public void anOidcIssuerForgerockInTheEnvironmentWinsOverAatsDefault() {
        CftlibExec task = task("bootWithCCD");
        task.features("hmc");
        task.environment("OIDC_ISSUER_FORGEROCK", "https://forgerock.example/o");

        task.setAatIssuers();

        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_OIDC_ISSUER_FORGEROCK",
            "https://forgerock.example/o");
        CftlibExec other = task("cftlibTest");
        other.features("hmc");
        other.setAatIssuers();
        assertThat(other.getEnvironment()).containsEntry("RSE_LIB_OIDC_ISSUER_FORGEROCK",
            CftlibExec.AAT_FORGEROCK_ISSUER);
    }

    @Test
    public void setsNoAatIssuersWithoutTheFeaturesThatNeedThem() {
        CftlibExec task = task("bootWithCCD");

        task.setAatIssuers();

        assertThat(task.getEnvironment()).doesNotContainKeys("OIDC_ISSUER", "IDAM_SECURITY_ALLOWED_ISSUER_0");
        assertThat(task.getEnvironment()).containsEntry("RSE_LIB_IDAM_OIDC_URL", CftlibExec.AAT_IDAM_OIDC_URL);
    }

    @Test
    public void writesTheServiceBusConfigOnlyAfterTheTestSourcesAreCompiled() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        project.getPlugins().apply(CftLibPlugin.class);
        var task = project.getTasks().getByName("writeServiceBusConfig");

        assertThat(task.getTaskDependencies().getDependencies(task).stream().map(Task::getName))
            .contains("cftlibClasses", "cftlibTestClasses", "manifestTest", "createManifestApplication");
    }

    @Test
    public void dumpingDefinitionsStaysOfflineWhateverRseLibAuthModeSays() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        project.getPlugins().apply(CftLibPlugin.class);
        var dump = (CftlibExec) project.getTasks().getByName("dumpCCDDefinitions");
        dump.environment("RSE_LIB_AUTH_MODE", "aat");
        var boot = (CftlibExec) project.getTasks().getByName("bootWithCCD");
        boot.environment("RSE_LIB_AUTH_MODE", "aat");

        assertThat(dump.getResolvedAuthMode()).isEqualTo(AuthMode.Local);
        assertThat(boot.getResolvedAuthMode()).isEqualTo(AuthMode.AAT);
    }

    @Test
    public void writesTheServiceBusConfigOnJava21() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        var task = project.getTasks().create("writeConfig", ServiceBusConfigExec.class);

        assertThat(task.getJavaLauncher().get().getMetadata().getLanguageVersion().asInt()).isEqualTo(21);
    }

    private CftlibExec task(String name) {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        CftlibExec task = project.getTasks().create(name, CftlibExec.class);
        // A task inherits this process's environment, which must not decide these tests.
        task.getEnvironment().keySet().removeAll(
            List.of("RSE_LIB_XUI", "RSE_LIB_XUI_MO", "RSE_LIB_DEPENDENCY_MODE", "COMPOSE_PROFILES",
                "SIMULATOR_STORAGE_TYPE", "SIMULATOR_STORAGE_PERSISTENT_FILE", "RSE_LIB_CLEAN_BOOT", "CI",
                "RSE_LIB_SERVICEBUS", "RSE_LIB_FEATURES", "RSE_LIB_AUTH_MODE", "OIDC_ISSUER",
                "RSE_LIB_OIDC_ISSUER_FORGEROCK", "RSE_LIB_IDAM_OIDC_URL",
                "OIDC_ISSUER_WEB_PUBLIC", "OIDC_ISSUER_HMCTS_ACCESS", "OIDC_ISSUER_FORGEROCK",
                "IDAM_SECURITY_ALLOWED_ISSUER_0",
                "IDAM_SECURITY_ALLOWED_ISSUER_1", "IDAM_SECURITY_ALLOWED_ISSUER_2"));
        return task;
    }

    @Test
    public void bootWithCcdKeepsIdamUsersInTheBuildDirectoryInLocalAuthMode() throws Exception {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;

        task.persistIdamUsers();

        var expected = new File(task.getProject().getLayout().getBuildDirectory().get().getAsFile(),
            "cftlib/idam-simulator/users.db").getCanonicalPath();
        assertThat(task.getEnvironment()).containsEntry("SIMULATOR_STORAGE_TYPE", "persistent");
        assertThat(task.getEnvironment()).containsEntry("SIMULATOR_STORAGE_PERSISTENT_FILE", expected);
    }

    @Test
    public void bootWithCcdLeavesIdamStorageAloneInAatAuthMode() {
        CftlibExec task = task("bootWithCCD");

        task.persistIdamUsers();

        assertThat(task.getEnvironment()).doesNotContainKeys("SIMULATOR_STORAGE_TYPE",
            "SIMULATOR_STORAGE_PERSISTENT_FILE");
    }

    @Test
    public void testAndDefinitionDumpTasksKeepIdamUsersInMemory() {
        for (String name : List.of("cftlibTest", "dumpCCDDefinitions")) {
            CftlibExec task = task(name);
            task.authMode = AuthMode.Local;

            task.persistIdamUsers();

            assertThat(task.getEnvironment()).doesNotContainKeys("SIMULATOR_STORAGE_TYPE",
                "SIMULATOR_STORAGE_PERSISTENT_FILE");
        }
    }

    @Test
    public void developerChosenIdamStorageWins() {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;
        task.environment("SIMULATOR_STORAGE_TYPE", "memory");
        task.environment("SIMULATOR_STORAGE_PERSISTENT_FILE", "/tmp/my-users.db");

        task.persistIdamUsers();

        assertThat(task.getEnvironment()).containsEntry("SIMULATOR_STORAGE_TYPE", "memory");
        assertThat(task.getEnvironment()).containsEntry("SIMULATOR_STORAGE_PERSISTENT_FILE", "/tmp/my-users.db");
    }

    @Test
    public void runningBootWithCcdInLocalAuthModeKeepsIdamUsersAndTrustsTheSimulatorIssuer() {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;

        task.configure();

        assertThat(task.getEnvironment()).containsEntry("SIMULATOR_STORAGE_TYPE", "persistent");
        assertThat(task.getEnvironment()).containsEntry("IDAM_SECURITY_ALLOWED_ISSUER_0", "${IDAM_API_URL}/o");
    }

    @Test
    public void cleanBootClearsTheStoredIdamUsers() throws Exception {
        for (String variable : List.of("RSE_LIB_CLEAN_BOOT", "CI")) {
            CftlibExec task = task("bootWithCCD");
            task.authMode = AuthMode.Local;
            task.environment(variable, "true");
            File store = storedUsers(task);

            task.persistIdamUsers();

            assertThat(store).doesNotExist();
        }
    }

    @Test
    public void ordinaryBootKeepsTheStoredIdamUsers() throws Exception {
        CftlibExec task = task("bootWithCCD");
        task.authMode = AuthMode.Local;
        File store = storedUsers(task);

        task.persistIdamUsers();

        assertThat(store).exists();
    }

    private static File storedUsers(CftlibExec task) throws Exception {
        File store = CftLibPlugin.cftlibBuildDir(task.getProject()).file("idam-simulator/users.db").getAsFile();
        assertThat(store.getParentFile().mkdirs()).isTrue();
        assertThat(store.createNewFile()).isTrue();
        return store;
    }

    @Test
    public void configuresLocalServiceBeforeItsJavaPluginIsApplied() {
        Project root = ProjectBuilder.builder().build();
        Project service = ProjectBuilder.builder().withName("wa-task-management-api").withParent(root).build();
        Project consumer = ProjectBuilder.builder().withName("et").withParent(root).build();

        consumer.getPlugins().apply(CftLibPlugin.class);
        service.getPlugins().apply("java");

        Task manifest = consumer.getTasks().getByName("writeManifestwa-task-management-api");
        assertThat(manifest.getTaskDependencies().getDependencies(manifest)
            .contains(service.getTasks().getByName("classes"))).isTrue();
    }

    @Test
    public void runsTheIdamSimulatorInLocalAuthModeOnly() {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply(CftLibPlugin.class);
        Task simulator = project.getTasks().getByName("writeManifestrse-idam-simulator");

        var boot = (CftlibExec) project.getTasks().getByName("bootWithCCD");
        assertThat(manifestNames(boot)).doesNotContain("rse-idam-simulator");
        assertThat(boot.getTaskDependencies().getDependencies(boot).contains(simulator)).isFalse();

        boot.authMode = AuthMode.Local;
        assertThat(manifestNames(boot)).contains("runtime", "rse-idam-simulator", "hostApplication");
        assertThat(boot.getTaskDependencies().getDependencies(boot).contains(simulator)).isTrue();

        var dump = (CftlibExec) project.getTasks().getByName("dumpCCDDefinitions");
        assertThat(manifestNames(dump)).contains("rse-idam-simulator");
    }

    private List<String> manifestNames(CftlibExec task) {
        var args = new ArrayList<>(task.getArgs());
        task.getArgumentProviders().forEach(provider -> provider.asArguments().forEach(args::add));
        return args.stream().map(arg -> new File(arg).getName()).collect(Collectors.toList());
    }
}
