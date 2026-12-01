package uk.gov.hmcts.rse.ccd.lib;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import uk.gov.hmcts.rse.ccd.lib.api.CaseFlag;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

/**
 * What the build's {@link CFTLibBootConfigurer}s configured, which the runtime reads as it starts its containers and
 * serves reference data. It is in the bootstrapper, on the system classloader, so the runtime's classloader shares it.
 */
public final class BootConfig implements CFTLibBoot {
    static final String SERVICE_FILE = "META-INF/services/" + CFTLibBootConfigurer.class.getName();

    private static volatile BootConfig current = new BootConfig();

    /**
     * A list of values, as values or as a saved response.
     */
    public record Lov(String serviceId, String category, List<ListValue> values, String json) {
    }

    /**
     * A service's case flags, as flags or as a saved response.
     */
    public record Flags(List<CaseFlag> flags, String json) {
    }

    private final Map<String, Lov> lists = new LinkedHashMap<>();
    private final Map<String, Flags> caseFlags = new LinkedHashMap<>();
    private final Map<String, CourtVenue> venues = new LinkedHashMap<>();
    private final List<String> venueJson = new ArrayList<>();
    private final Map<String, HearingsService> hearings = new LinkedHashMap<>();
    private Boolean hmiAutoRespond;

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
        var warnings = new ArrayList<String>();
        var refData = !lists.isEmpty() || !caseFlags.isEmpty() || !venues.isEmpty() || !venueJson.isEmpty();
        if (refData && !features.contains("refData")) {
            warnings.add("**** Cftlib is ignoring the reference data a CFTLibBootConfigurer gave, as the refData "
                + "feature is off. Add features 'refData' to the cftlib task to serve it.");
        }
        if ((!hearings.isEmpty() || hmiAutoRespond != null) && !features.contains("hmc")) {
            warnings.add("**** Cftlib is ignoring the hearings a CFTLibBootConfigurer configured, as the hmc feature "
                + "is off. Add features 'hmc' to the cftlib task to run them.");
        }
        return warnings;
    }

    @Override
    public synchronized void setListOfValues(String serviceId, String category, ListValue... values) {
        lists.put(key(serviceId, category), new Lov(optionalServiceId(serviceId), category, List.of(values), null));
    }

    @Override
    public synchronized void setListOfValues(String serviceId, String category, String json) {
        lists.put(key(serviceId, category),
            new Lov(optionalServiceId(serviceId), category, List.of(), Objects.requireNonNull(json)));
    }

    @Override
    public synchronized void setCaseFlags(String serviceId, CaseFlag... flags) {
        caseFlags.put(serviceId(serviceId), new Flags(List.of(flags), null));
    }

    @Override
    public synchronized void setCaseFlags(String serviceId, String json) {
        caseFlags.put(serviceId(serviceId), new Flags(List.of(), Objects.requireNonNull(json)));
    }

    @Override
    public synchronized void addCourtVenues(CourtVenue... added) {
        for (var venue : added) {
            venues.put(Objects.requireNonNull(venue.epimmsId(), "epimmsId"), venue);
        }
    }

    @Override
    public synchronized void addCourtVenues(String json) {
        venueJson.add(Objects.requireNonNull(json));
    }

    @Override
    public synchronized void addHearingsService(HearingsService service) {
        hearings.put(service.jurisdiction().toUpperCase(Locale.ROOT), service);
    }

    @Override
    public synchronized void setHmiAutoRespond(boolean enabled) {
        hmiAutoRespond = enabled;
    }

    public synchronized List<Lov> lists() {
        return List.copyOf(lists.values());
    }

    /**
     * The services' case flags, by service id in upper case.
     */
    public synchronized Map<String, Flags> caseFlags() {
        return Map.copyOf(caseFlags);
    }

    public synchronized List<CourtVenue> courtVenues() {
        return List.copyOf(venues.values());
    }

    public synchronized List<String> courtVenueJson() {
        return List.copyOf(venueJson);
    }

    public synchronized List<HearingsService> hearingsServices() {
        return List.copyOf(hearings.values());
    }

    /**
     * Whether a configurer turned the HMI stand-in's automatic responses on or off, or null if none said.
     */
    public synchronized Boolean hmiAutoRespond() {
        return hmiAutoRespond;
    }

    private static String key(String serviceId, String category) {
        return Objects.requireNonNullElse(optionalServiceId(serviceId), "") + "/"
            + Objects.requireNonNull(category, "category");
    }

    private static String optionalServiceId(String serviceId) {
        return serviceId == null ? null : serviceId(serviceId);
    }

    private static String serviceId(String serviceId) {
        return Objects.requireNonNull(serviceId, "serviceId").trim().toUpperCase(Locale.ROOT);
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
