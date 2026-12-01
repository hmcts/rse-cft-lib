package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBoot;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

class BootConfigTest {

    /**
     * A service's boot configurer, as the service's manifest lists it.
     */
    public static class ServiceBoot implements CFTLibBootConfigurer {
        @Override
        public void configure(CFTLibBoot boot) {
            boot.setListOfValues("aaa7", "HearingType", ListValue.of("AAA7-TRI", "Trial"));
            boot.addCourtVenues(CourtVenue.of("20262", "Central London", "10"));
        }
    }

    @AfterEach
    void reset() {
        BootConfig.set(new BootConfig());
    }

    @Test
    void runsTheConfigurersTheApplicationsListOnce(@TempDir Path dir) throws Exception {
        var services = dir.resolve("services");
        Files.createDirectories(services.resolve("META-INF/services"));
        Files.writeString(services.resolve(BootConfig.SERVICE_FILE), ServiceBoot.class.getName() + "\n");
        var runtime = manifest(dir, "runtime", services);
        var application = manifest(dir, "application", services);
        var tests = manifest(dir, "libTest", services);
        var other = manifest(dir, "ccdDataStoreApi", dir.resolve("empty"));

        var config = BootConfig.load(List.of(runtime, other, application, tests), Set.of("refData"));

        assertThat(config.lists()).singleElement().satisfies(list -> {
            assertThat(list.serviceId()).isEqualTo("AAA7");
            assertThat(list.values()).extracting(ListValue::key).containsExactly("AAA7-TRI");
        });
        assertThat(config.courtVenues()).hasSize(1);
    }

    @Test
    void needsNothingWhenNoApplicationHasAConfigurer(@TempDir Path dir) throws Exception {
        var config = BootConfig.load(List.of(manifest(dir, "runtime", dir), manifest(dir, "application", dir)),
            Set.of());

        assertThat(config.lists()).isEmpty();
        assertThat(config.hearingsServices()).isEmpty();
    }

    @Test
    void warnsAboutReferenceDataWithoutTheRefDataFeature() {
        var config = new BootConfig();
        config.setCaseFlags("AAA7", "{\"flags\": []}");

        assertThat(config.check(Set.of("hmc"))).singleElement().asString().contains("features 'refData'");
        assertThat(config.check(Set.of("refData"))).isEmpty();
    }

    @Test
    void warnsAboutHearingsWithoutTheHmcFeature() {
        var config = new BootConfig();
        config.addHearingsService(HearingsService.of("CIVIL", 4000, "AAA7"));

        assertThat(config.check(Set.of("refData"))).singleElement().asString().contains("features 'hmc'");
        assertThat(config.check(Set.of("hmc"))).isEmpty();
    }

    @Test
    void listsAndVenuesGivenAgainReplaceTheFirst() {
        var config = new BootConfig();
        config.setListOfValues("AAA7", "HearingType", ListValue.of("A", "First"));
        config.setListOfValues("aaa7", "HearingType", ListValue.of("B", "Second"));
        config.setListOfValues(null, "HearingType", ListValue.of("C", "Every service"));
        config.addCourtVenues(CourtVenue.of("1", "Old", "10"));
        config.addCourtVenues(CourtVenue.of("1", "New", "10"));

        assertThat(config.lists()).extracting(list -> list.values().get(0).key()).containsExactly("B", "C");
        assertThat(config.courtVenues()).extracting(CourtVenue::siteName).containsExactly("New");
    }

    @Test
    void namesASubscriptionAsAnEnvironmentDoes() {
        assertThat(HearingsService.of("CIVIL", 4000, "AAA7").subscription()).isEqualTo("hmc-to-civil-subscription");
        assertThat(HearingsService.of("CIVIL", 4000, "AAA7").withSubscription("mine").subscription())
            .isEqualTo("mine");
        assertThatThrownBy(() -> HearingsService.of("CIVIL", 4000)).isInstanceOf(IllegalArgumentException.class);
    }

    // A manifest as the plugin writes them: the main class, then the classpath.
    private static String manifest(Path dir, String name, Path classpath) throws Exception {
        var file = dir.resolve(name);
        Files.writeString(file, "Main\n" + classpath + "\n");
        return file.toString();
    }
}
