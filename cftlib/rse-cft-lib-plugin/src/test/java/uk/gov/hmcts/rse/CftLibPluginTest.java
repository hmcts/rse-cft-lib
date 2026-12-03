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

    private CftlibExec task(String name) {
        Project project = ProjectBuilder.builder().build();
        project.getPlugins().apply("java");
        CftlibExec task = project.getTasks().create(name, CftlibExec.class);
        // A task inherits this process's environment, which must not decide these tests.
        task.getEnvironment().keySet().removeAll(
            List.of("RSE_LIB_XUI", "RSE_LIB_XUI_MO", "RSE_LIB_DEPENDENCY_MODE", "COMPOSE_PROFILES",
                "SIMULATOR_STORAGE_TYPE", "SIMULATOR_STORAGE_PERSISTENT_FILE", "RSE_LIB_CLEAN_BOOT", "CI",
                "RSE_LIB_SERVICEBUS", "RSE_LIB_FEATURES"));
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
