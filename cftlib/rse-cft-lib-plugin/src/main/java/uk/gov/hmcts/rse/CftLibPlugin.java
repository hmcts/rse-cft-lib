package uk.gov.hmcts.rse;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import com.google.common.base.Function;
import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import lombok.SneakyThrows;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.artifacts.repositories.MavenRepositoryContentDescriptor;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.ClasspathNormalizer;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.jvm.tasks.Jar;
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension;
import org.gradle.testing.jacoco.plugins.JacocoPlugin;
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension;

public class CftLibPlugin implements Plugin<Project> {

    final Map<Service, String> projects = Map.ofEntries(
            Map.entry(Service.amRoleAssignmentService, "uk.gov.hmcts.reform.roleassignment.RoleAssignmentApplication"),
            Map.entry(Service.ccdDataStoreApi, "uk.gov.hmcts.ccd.CoreCaseDataApplication"),
            Map.entry(Service.ccdDefinitionStoreApi, "uk.gov.hmcts.ccd.definition.store.CaseDataAPIApplication"),
            Map.entry(Service.ccdUserProfileApi, "uk.gov.hmcts.ccd.UserProfileApplication"),
            Map.entry(Service.aacManageCaseAssignment, "uk.gov.hmcts.reform.managecase.Application"),
            Map.entry(Service.ccdCaseDocumentAmApi, "uk.gov.hmcts.reform.ccd.documentam.Application"),
            Map.entry(Service.dgDocassemblyApi, "uk.gov.hmcts.reform.dg.docassembly.Application"),
            Map.entry(Service.waTaskManagementApi, "uk.gov.hmcts.reform.wataskmanagementapi.Application"),
            Map.entry(Service.rseIdamSimulator, "uk.gov.hmcts.reform.rse.idam.simulator.Application"),
            Map.entry(Service.camundaBpm, "uk.gov.hmcts.reform.camunda.bpm.CamundaApplication"),
            Map.entry(Service.waCaseEventHandler, "uk.gov.hmcts.reform.wacaseeventhandler.Application"),
            Map.entry(Service.waWorkflowApi, "uk.gov.hmcts.reform.waworkflowapi.Application"),
            Map.entry(Service.waTaskMonitor, "uk.gov.hmcts.reform.wataskmonitor.Application"),
            Map.entry(Service.hmcCftHearingService, "uk.gov.hmcts.reform.hmc.Application"),
            Map.entry(Service.hmcHmiInboundAdapter, "uk.gov.hmcts.reform.hmc.Application"),
            Map.entry(Service.hmcHmiOutboundAdapter, "uk.gov.hmcts.reform.hmc.Application")
    );
    private final List<File> manifests = new ArrayList<>();
    private final List<ManifestTask> manifestTasks = Lists.newArrayList();
    private File localAuthManifest;
    private ManifestTask localAuthManifestTask;
    // Services that only run with their feature, so their manifests are only written when a task needs them.
    private final Map<Service, File> optionalManifests = new LinkedHashMap<>();
    private final Map<Service, ManifestTask> optionalManifestTasks = new LinkedHashMap<>();
    // Services that run in every task but take extra arguments with some features. Each has its own manifest, and one
    // with each such feature's arguments added, which a task with that feature launches instead.
    private final Map<File, ManifestTask> variableManifestTasks = new LinkedHashMap<>();
    private final Map<File, Map<Feature, File>> featureManifests = new LinkedHashMap<>();
    private final Map<File, Map<Feature, ManifestTask>> featureManifestTasks = new LinkedHashMap<>();

    public void apply(Project project) {
        project.getPlugins().apply("java");

        createSourceSets(project);
        createConfigurations(project);

        registerDependencyRepositories(project);
        createManifestTasks(project);
        var manifestTask = createHostAppManifestTask(project);
        createBootWithCCDTask(project, manifestTask, "bootWithCCD");
        var dumpDefinitions = createBootWithCCDTask(project, manifestTask, "dumpCCDDefinitions");
        dumpDefinitions.environment("RSE_LIB_DUMP_DEFINITIONS", "true");
        // Dumping definitions does not involve XUI, and building it would cost minutes.
        dumpDefinitions.environment("RSE_LIB_XUI", "off");
        dumpDefinitions.environment("RSE_LIB_XUI_MO", "off");
        dumpDefinitions.authMode = AuthMode.Local;
        // It runs offline against the simulator, so RSE_LIB_AUTH_MODE for other tasks must not send it to AAT.
        dumpDefinitions.authModeFixed = true;
        dumpDefinitions.getOutputs().upToDateWhen(x -> false);

        configureJacoco(project, createTestTask(project));
        createServiceBusConfigTask(project, manifestTask);
        createCftlibJarTask(project);
    }

    /**
     * Apply Jacoco to the task if jacoco plugin is applied to the project.
     */
    private void configureJacoco(Project p, CftlibExec task) {
        if (p.getPlugins().hasPlugin(JacocoPlugin.class)) {
            var e = p.getExtensions().getByType(JacocoPluginExtension.class);
            e.applyTo(task);
            var jacoco = task.getExtensions().findByType(JacocoTaskExtension.class);
            if (jacoco != null) {
                // Drools' generated lexer has a method too large for JaCoCo to instrument reliably and can crash CI.
                jacoco.setExcludes(List.of("org/drools/**"));
            }
        }
    }

    static Directory cftlibBuildDir(Project project) {
        return project.getLayout().getBuildDirectory().dir("cftlib").get();
    }


    /**
     * Register the repositories that host the libraries used by the cftlib.
     */
    private void registerDependencyRepositories(Project project) {
        // We do this after evaluation to ensure these repositories are registered after those in the build script.
        project.afterEvaluate(p -> {
            String azureUrl = "https://pkgs.dev.azure.com/hmcts/Artifacts/_packaging/hmcts-lib/maven/v1";
            boolean azureRepoExists = project.getRepositories().stream()
                    .anyMatch(repo -> repo instanceof MavenArtifactRepository
                            && ((MavenArtifactRepository) repo).getUrl().toString().equals(azureUrl));

            if (!azureRepoExists) {
                p.getRepositories().maven(m -> {
                    m.setUrl(azureUrl);
                    m.setName("HMCTS Azure artifacts repository added by the Cftlib Gradle plugin");
                    m.mavenContent(MavenRepositoryContentDescriptor::releasesOnly);
                });
            }
        });
    }

    private void createCftlibJarTask(Project project) {
        var jar = project.getTasks().create("cftlibJar", Jar.class);
        jar.getArchiveFileName().set("cftlib-application.jar");
        SourceSetContainer s = project.getExtensions().getByType(SourceSetContainer.class);
        jar.from(s.getByName("main").getOutput().plus(s.getByName("cftlib").getOutput()));
    }

    private Configuration detachedConfiguration(Project project, Dependency... deps) {
        var result = project.getConfigurations().detachedConfiguration(deps);
        // We don't want Gradle to swap in dependency substitutions in composite builds.
        result.getResolutionStrategy().getUseGlobalDependencySubstitutionRules().set(false);
        return result;
    }

    private void createConfigurations(Project project) {
        project.getConfigurations().getByName("cftlibImplementation")
                .extendsFrom(project.getConfigurations().getByName("implementation"))
                .getDependencies().addAll(List.of(libDependencies(project, "bootstrapper", "cftlib-agent")));

        project.getConfigurations().getByName("cftlibRuntimeOnly")
                .extendsFrom(project.getConfigurations().getByName("runtimeOnly"));
        project.getConfigurations().getByName("cftlibTestImplementation")
                .extendsFrom(project.getConfigurations().getByName("cftlibImplementation"))
                .getDependencies().addAll(List.of(
                        project.getDependencies().create("com.github.hmcts.rse-cft-lib:test-runner:"
                                + getLibVersion(project))
                ));

        project.getConfigurations().getByName("cftlibTestRuntimeOnly")
                .extendsFrom(project.getConfigurations().getByName("cftlibRuntimeOnly"));
    }

    private void createSourceSets(Project project) {
        SourceSetContainer s = project.getExtensions().getByType(SourceSetContainer.class);
        s.add(s.create("cftlib", x -> {
            var main = s.getByName("main").getOutput();
            x.setCompileClasspath(main.plus(x.getCompileClasspath()));
            x.setRuntimeClasspath(main.plus(x.getRuntimeClasspath()));
        }));

        s.add(s.create("cftlibTest", x -> {
            var cftlib = s.getByName("cftlib").getOutput();
            var main = s.getByName("main").getOutput();

            x.setCompileClasspath(main.plus(cftlib).plus(x.getCompileClasspath()));
            x.setRuntimeClasspath(main.plus(cftlib).plus(x.getRuntimeClasspath()));
        }));
    }


    private CftlibExec createBootWithCCDTask(Project project, ManifestTask hostAppManifestTask, String name) {
        var exec = createRunTask(project, name);
        exec.dependsOn(hostAppManifestTask);

        exec.dependsOn("cftlibClasses");

        exec.args(getHostApplicationManifestFile(project));
        return exec;
    }


    // BootConfig looks for CFTLibBootConfigurers only in this manifest and libTest's, by their names.
    private File getHostApplicationManifestFile(Project project) {
        return cftlibBuildDir(project).file("hostApplication").getAsFile();
    }

    private ManifestTask createHostAppManifestTask(Project project) {
        SourceSetContainer s = project.getExtensions().getByType(SourceSetContainer.class);
        var lib = s.getByName("cftlib");

        var hostApplicationManifest = getHostApplicationManifestFile(project);
        var manifestTask = project.getTasks().create("createManifestApplication", ManifestTask.class);
        manifestTask.doFirst(m -> {
            JavaExec e = (JavaExec) project.getTasks().getByName("bootRun");
            String clazz = "";

            if (e.getMainClass().isPresent()) {
                clazz = e.getMainClass().get();
            } else {
                clazz = project.getProperties().get("mainClassName").toString();
            }

            var args = "--rse.lib.service_name=" + project.getName();
            // Prepend the runtimeclasspath with the project's resources folder to allow live editing of resources
            var files = project.files("src/main/resources").plus(lib.getRuntimeClasspath());
            writeManifests(project, files, clazz, hostApplicationManifest, args);
        });
        manifestTask.classpath = lib.getRuntimeClasspath();
        manifestTask.getInputs().files(manifestTask.classpath)
            .withPropertyName("classpath")
            .withNormalizer(ClasspathNormalizer.class);
        // Task performing main class name resolution changed in spring boot 3
        for (String name : List.of("resolveMainClassName", "bootRunMainClassName")) {
            var t = project.getTasks().findByName(name);
            if (null != t) {
                manifestTask.dependsOn(t);
            }
        }

        manifestTasks.add(manifestTask);
        return manifestTask;
    }

    private CftlibExec createTestTask(Project project) {
        SourceSetContainer s = project.getExtensions().getByType(SourceSetContainer.class);
        var lib = s.getByName("cftlibTest");

        var exec = createRunTask(project, "cftlibTest");
        var file = cftlibBuildDir(project).file("libTest").getAsFile();
        var app = createManifestTask(project, "manifestTest", lib.getRuntimeClasspath(),
                "org.junit.platform.console.ConsoleLauncher", file, project.provider(exec::getTestArguments));

        exec.dependsOn(app);
        exec.dependsOn("cftlibClasses");
        exec.dependsOn("cftlibTestClasses");
        exec.args(file);
        exec.environment("RSE_LIB_STUB_AUTH_OUTBOUND", "true");
        // Whether this suite gets XUI is settled by CftlibExec as it runs, once the consuming
        // build has had its say over the dependency mode.
        exec.getOutputs().upToDateWhen(x -> false);
        return exec;
    }

    /**
     * For a Service Bus emulator that cftlib does not start, which reads its config as it starts.
     */
    private void createServiceBusConfigTask(Project project, ManifestTask hostAppManifestTask) {
        var exec = project.getTasks().create("writeServiceBusConfig", ServiceBusConfigExec.class);
        exec.setDescription("Writes the Service Bus emulator's Config.json for an emulator cftlib does not start.");
        exec.getMainClass().set("uk.gov.hmcts.rse.ccd.lib.ServiceBusConfigMain");
        var output = cftlibBuildDir(project).file("servicebus/Config.json").getAsFile();
        var libTest = cftlibBuildDir(project).file("libTest").getAsFile();
        exec.dependsOn(hostAppManifestTask, "manifestTest", "cftlibClasses", "cftlibTestClasses");
        exec.args(output, getHostApplicationManifestFile(project), libTest);
        exec.getOutputs().upToDateWhen(x -> false);
        exec.doFirst(x -> exec.classpath(detachedConfiguration(project,
            libDependencies(project, "runtime", "bootstrapper"))));
    }

    private void createManifestTasks(Project project) {
        {
            // Runtime is always the first manifest
            var file = cftlibBuildDir(project).file("runtime").getAsFile();
            Configuration classpath = detachedConfiguration(project,
                libDependencies(project, "runtime"));
            var task =
                createManifestTask(project, "writeManifestRuntime", classpath,
                    "uk.gov.hmcts.rse.ccd.lib.Application", file);
            manifestTasks.add(task);
            manifests.add(file);
        }

        for (var e : projects.entrySet()) {
            var service = e.getKey();
            var file = cftlibBuildDir(project).file(service.id()).getAsFile();
            var args = Lists.newArrayList(
                "--rse.lib.service_name=" + service);

            args.addAll(service.args);
            var task = createServiceManifestTask(project, service, e.getValue(), file, args.toArray(String[]::new));
            if (service == Service.rseIdamSimulator) {
                // Only built and launched by tasks running in local auth mode.
                localAuthManifest = file;
                localAuthManifestTask = task;
            } else if (service.feature == null && hasFeatureArgs(service)) {
                variableManifestTasks.put(file, task);
                for (var feature : Feature.values()) {
                    if (!service.featureArgs(feature).isEmpty()) {
                        var variant = cftlibBuildDir(project).dir(feature.name()).file(service.id()).getAsFile();
                        var variantArgs = new ArrayList<>(args);
                        variantArgs.addAll(service.featureArgs(feature));
                        var variantTask = createServiceManifestTask(project, service, e.getValue(), variant,
                            "writeManifest" + service.id() + "-" + feature.name(), variantArgs.toArray(String[]::new));
                        featureManifests.computeIfAbsent(file, f -> new LinkedHashMap<>()).put(feature, variant);
                        featureManifestTasks.computeIfAbsent(file, f -> new LinkedHashMap<>())
                            .put(feature, variantTask);
                    }
                }
            } else if (service.feature == null) {
                manifestTasks.add(task);
                manifests.add(file);
            } else {
                optionalManifestTasks.put(service, task);
                optionalManifests.put(service, file);
            }
        }
    }

    private ManifestTask createManifestTask(Project project, String name, FileCollection configuration,
                                            String mainClass, File file, String... args) {
        return createManifestTask(project, name, configuration, mainClass, file,
            project.provider(() -> Arrays.asList(args)));
    }

    private ManifestTask createManifestTask(Project project, String name, FileCollection configuration,
                                            String mainClass, File file, Provider<List<String>> args) {
        var result = project.getTasks().create(name, ManifestTask.class);
        result.classpath = configuration;
        result.getInputs().files(configuration)
            .withPropertyName("classpath")
            .withNormalizer(ClasspathNormalizer.class);
        result.getInputs().property("mainClass", mainClass);
        result.getInputs().property("args", args);
        result.doFirst(x -> {
            writeManifests(project, configuration, mainClass, file, args.get().toArray(String[]::new));
        });
        result.getOutputs().file(file);
        return result;
    }

    @SneakyThrows
    private void writeManifests(Project project, FileCollection classpath, String mainClass, File file,
                                String... args) {
        cftlibBuildDir(project).getAsFile().mkdirs();
        writeManifest(file, mainClass, classpath, File::getAbsolutePath, args);
    }

    @SneakyThrows
    private void writeManifest(File file, String mainClass, FileCollection classpath,
                               Function<File, String> pathResolver, String... args) {
        try (PrintWriter writer = new PrintWriter(new FileWriter(file))) {
            writer.println(mainClass + " " + Joiner.on(" ").join(args));
            for (var f : classpath) {
                writer.println(pathResolver.apply(f));
            }
        }
    }

    private String getLibVersion(Project project) {
        return project.getBuildscript().getConfigurations()
            .getByName("classpath")
            .getDependencies()
            .stream()
            .filter(x -> x.getGroup().equals("com.github.hmcts.rse-cft-lib")
                && x.getName().equals("com.github.hmcts.rse-cft-lib.gradle.plugin"))
            .findFirst()
            .map(Dependency::getVersion)
            .orElse("DEV-SNAPSHOT");
    }

    private CftlibExec createRunTask(Project project, String name) {
        CftlibExec j = project.getTasks().create(name, CftlibExec.class);
        j.getMainClass().set("uk.gov.hmcts.rse.ccd.lib.LibRunner");
        // TODO: Wire inputs and outputs
        j.getOutputs().upToDateWhen(x -> false);


        j.doFirst(x -> {
            // Resolve the configuration as a detached configuration for isolation from
            // the project's build (eg. to prevent interference from spring boot's dependency mgmt plugin)
            j.classpath(detachedConfiguration(project, libDependencies(project, "bootstrapper")));
        });

        // The runtime's manifest first, as LibRunner launches it first.
        j.args(manifests);
        j.dependsOn(manifestTasks);
        // Each variable service's manifest, or its variant for one of the task's features.
        j.getArgumentProviders().add(() -> variableManifestTasks.keySet().stream()
            .map(file -> featureManifest(j, file, featureManifests).orElse(file).getAbsolutePath())
            .toList());
        j.dependsOn((Callable<List<ManifestTask>>) () -> variableManifestTasks.entrySet().stream()
            .map(e -> featureManifest(j, e.getKey(), featureManifestTasks).orElse(e.getValue()))
            .toList());
        // authMode is set by the consuming build after this task is created, so the idam simulator
        // can only be resolved once the task graph is built.
        j.dependsOn((Callable<Object>) () -> j.getResolvedAuthMode() == AuthMode.Local
            ? localAuthManifestTask
            : List.of());
        j.getArgumentProviders().add(() -> j.getResolvedAuthMode() == AuthMode.Local
            ? List.of(localAuthManifest.getAbsolutePath())
            : List.of());
        // The services of the task's features, decided once the build script has configured the task.
        j.dependsOn((Callable<List<ManifestTask>>) () -> enabledServices(j).stream()
            .map(optionalManifestTasks::get).toList());
        j.getArgumentProviders().add(() -> enabledServices(j).stream()
            .map(service -> optionalManifests.get(service).getAbsolutePath()).toList());
        return j;
    }


    private static boolean hasFeatureArgs(Service service) {
        var features = Arrays.stream(Feature.values()).filter(f -> !service.featureArgs(f).isEmpty()).toList();
        // A task launches one variant of a service's manifest, so a second feature's arguments would need a manifest
        // combining both.
        if (features.size() > 1) {
            throw new IllegalStateException(service + " takes arguments from more than one feature, " + features
                + ", but a task launches one feature's variant of its manifest.");
        }
        return !features.isEmpty();
    }

    private static <T> Optional<T> featureManifest(CftlibExec task, File manifest,
                                                   Map<File, Map<Feature, T>> variants) {
        var features = task.getResolvedFeatures();
        return variants.getOrDefault(manifest, Map.of()).entrySet().stream()
            .filter(variant -> features.contains(variant.getKey()))
            .map(Map.Entry::getValue)
            .findFirst();
    }

    private List<Service> enabledServices(CftlibExec task) {
        var features = task.getResolvedFeatures();
        return optionalManifestTasks.keySet().stream().filter(s -> features.contains(s.feature)).toList();
    }

    Dependency[] libDependencies(Project project, String... libDeps) {
        return Arrays.stream(libDeps)
                .map(d -> project.getDependencies()
                        .create("com.github.hmcts.rse-cft-lib:" + d + ":" + getLibVersion(project)))
                .toArray(Dependency[]::new);
    }

    private ManifestTask createServiceManifestTask(Project project, Service service, String mainClass, File file,
                                                   String... args) {
        return createServiceManifestTask(project, service, mainClass, file, "writeManifest" + service.id(), args);
    }

    private ManifestTask createServiceManifestTask(Project project, Service service, String mainClass, File file,
                                                   String taskName, String... args) {
        var result = project.getTasks().create(taskName, ManifestTask.class);
        var dependency = resolveDependencyFor(project, service);
        var localProject = resolveLocalProject(project, dependency);
        if (localProject != null) {
            localProject.getPlugins().withId("java",
                plugin -> result.dependsOn(localProject.getTasks().named("classes")));
        }
        FileCollection classpath = localProject != null
            ? localProjectClasspath(project, localProject)
            : detachedConfiguration(project, serviceManifestDependencies(project, dependency, service));
        result.classpath = classpath;
        result.getInputs().files(classpath)
            .withPropertyName("classpath")
            .withNormalizer(ClasspathNormalizer.class);
        result.getInputs().property("mainClass", mainClass);
        result.getInputs().property("args", Arrays.asList(args));
        result.doFirst(x -> {
            writeManifests(project, classpath, mainClass, file, args);
        });
        result.getOutputs().file(file);
        return result;
    }

    private Dependency[] serviceManifestDependencies(Project project, String dependency, Service service) {
        if (service == Service.rseIdamSimulator) {
            // The agent counts down the boot latch for each application it supervises, which is sized
            // for the CFT services only. The simulator is also up before they start, so has nothing to wait for.
            return libDependencies(project, dependency);
        }
        var dependencies = Lists.newArrayList(libDependencies(project, dependency, "cftlib-agent"));
        if (service == Service.ccdDefinitionStoreApi) {
            dependencies.add(project.getDependencies()
                .create("co.elastic.clients:elasticsearch-java:9.1.2"));
        }
        return dependencies.toArray(Dependency[]::new);
    }

    private String resolveDependencyFor(Project project, Service service) {
        return service.id();
    }

    private Project resolveLocalProject(Project project, String dependency) {
        if (dependency.startsWith("ccd-data-store-api") && project.findProject(":ccd-data-store-api") != null) {
            return project.getRootProject().project(":ccd-data-store-api");
        }
        if (dependency.startsWith("wa-task-management-api")
            && project.findProject(":wa-task-management-api") != null) {
            return project.getRootProject().project(":wa-task-management-api");
        }
        return null;
    }

    private FileCollection localProjectClasspath(Project project, Project localProject) {
        var runtimeClasspath = project.provider(() -> localProject.getExtensions()
            .getByType(SourceSetContainer.class).getByName("main").getRuntimeClasspath());
        var agent = detachedConfiguration(project, libDependencies(project, "cftlib-agent"));
        return project.files(runtimeClasspath, agent);
    }

}
