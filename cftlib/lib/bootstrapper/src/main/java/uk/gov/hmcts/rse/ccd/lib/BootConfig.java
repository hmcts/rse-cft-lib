package uk.gov.hmcts.rse.ccd.lib;

import java.io.File;
import java.net.URLClassLoader;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;

import lombok.SneakyThrows;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBoot;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;

/**
 * What the build's {@link CFTLibBootConfigurer}s configured, which the runtime reads as it starts its containers. It
 * is in the bootstrapper, on the system classloader, so the runtime's classloader shares it.
 */
public final class BootConfig implements CFTLibBoot {
    static final String SERVICE_FILE = "META-INF/services/" + CFTLibBootConfigurer.class.getName();
    // The manifests CftLibPlugin writes for the build's application and its cftlibTest suite. The others are the CFT
    // services', which have no configurers, so their jars aren't searched.
    static final Set<String> APPLICATION_MANIFESTS = Set.of("hostApplication", "libTest");

    private static volatile BootConfig current = new BootConfig();

    private final Map<String, HearingsService> hearings = new LinkedHashMap<>();

    public static BootConfig get() {
        return current;
    }

    /**
     * Replace the configuration, as each boot and test does.
     */
    public static void set(BootConfig config) {
        current = Objects.requireNonNull(config);
    }

    /**
     * Run the boot configurers on the classpaths of the build's application and its tests. A configurer on both runs
     * once.
     */
    @SneakyThrows
    public static BootConfig load(List<String> manifests, Set<String> features) {
        var config = new BootConfig();
        var ran = new LinkedHashSet<String>();
        var thread = Thread.currentThread();
        var contextLoader = thread.getContextClassLoader();
        for (var manifest : manifests) {
            if (!APPLICATION_MANIFESTS.contains(new File(manifest).getName())) {
                continue;
            }
            // Closed once its configurers have run, so it doesn't hold the application's jars open.
            try (var loader = new URLClassLoader(new File(manifest).getName() + "-boot",
                LibRunner.classpath(manifest), ClassLoader.getSystemClassLoader())) {
                // So a configurer can read its application's resources as it would in Spring.
                thread.setContextClassLoader(loader);
                for (var configurer : ServiceLoader.load(CFTLibBootConfigurer.class, loader)) {
                    if (ran.add(configurer.getClass().getName())) {
                        configurer.configure(config);
                    }
                }
            } finally {
                thread.setContextClassLoader(contextLoader);
            }
        }
        if (!ran.isEmpty()) {
            System.out.println("**** Cftlib boot configured by " + String.join(", ", ran));
        }
        config.check(features).forEach(System.out::println);
        return config;
    }

    /**
     * Warn about what configures a feature the build hasn't turned on, which nothing will read. A build may turn a
     * feature on only sometimes, such as hmc only when docker is available, so this isn't an error.
     *
     * @return the warnings
     */
    List<String> check(Set<String> features) {
        if (!hearings.isEmpty() && !features.contains("hmc")) {
            return List.of("**** Cftlib is ignoring the hearings services a CFTLibBootConfigurer gave, as the hmc "
                + "feature is off. Add features 'hmc' to the cftlib task to run them.");
        }
        return List.of();
    }

    @Override
    public synchronized void addHearingsService(HearingsService service) {
        var jurisdiction = service.jurisdiction().toUpperCase(Locale.ROOT);
        for (var other : hearings.values()) {
            if (!other.jurisdiction().equalsIgnoreCase(jurisdiction) && other.subscription()
                .equals(service.subscription())) {
                throw new IllegalArgumentException("The hearings services for " + other.jurisdiction() + " and "
                    + service.jurisdiction() + " both read from " + service.subscription()
                    + ". Give one another subscription with withSubscription.");
            }
        }
        hearings.put(jurisdiction, service);
    }

    public synchronized List<HearingsService> hearingsServices() {
        return List.copyOf(hearings.values());
    }
}
