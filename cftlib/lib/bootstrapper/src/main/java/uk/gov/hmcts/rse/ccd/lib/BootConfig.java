package uk.gov.hmcts.rse.ccd.lib;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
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
     * Run the boot configurers listed in the applications' manifests, skipping the runtime's, which is the first. A
     * configurer on several classpaths, such as the application's and its tests', runs once.
     */
    @SneakyThrows
    static BootConfig load(List<String> manifests, Set<String> features) {
        var config = new BootConfig();
        var ran = new LinkedHashSet<String>();
        for (var manifest : manifests.subList(1, manifests.size())) {
            var urls = classpath(manifest);
            if (!declaresConfigurer(urls)) {
                continue;
            }
            var loader = new URLClassLoader(new File(manifest).getName() + "-boot", urls,
                ClassLoader.getSystemClassLoader());
            for (var configurer : ServiceLoader.load(CFTLibBootConfigurer.class, loader)) {
                if (ran.add(configurer.getClass().getName())) {
                    configurer.configure(config);
                }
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
        hearings.put(service.jurisdiction().toUpperCase(Locale.ROOT), service);
    }

    public synchronized List<HearingsService> hearingsServices() {
        return List.copyOf(hearings.values());
    }

    @SneakyThrows
    private static URL[] classpath(String manifest) {
        // The first line is the main class.
        return Files.readAllLines(Path.of(manifest)).stream().skip(1)
            .filter(line -> !line.isBlank())
            .map(LibRunner::toURL)
            .toArray(URL[]::new);
    }

    @SneakyThrows
    private static boolean declaresConfigurer(URL[] urls) {
        // No parent, so the bootstrapper's own resources don't count.
        try (var resources = new URLClassLoader(urls, null)) {
            return resources.findResource(SERVICE_FILE) != null;
        }
    }
}
