package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBoot;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;

class BootConfigTest {

    /**
     * A service's boot configurer, as the service's manifest lists it.
     */
    public static class ServiceBoot implements CFTLibBootConfigurer {
        static final AtomicInteger RUNS = new AtomicInteger();

        @Override
        public void configure(CFTLibBoot boot) {
            RUNS.incrementAndGet();
            boot.addHearingsService(HearingsService.of("civil", 4000, "AAA7"));
        }
    }

    /**
     * A configurer on cftlib's runtime classpath, which isn't searched either.
     */
    public static class RuntimeBoot implements CFTLibBootConfigurer {
        @Override
        public void configure(CFTLibBoot boot) {
            boot.addHearingsService(HearingsService.of("SSCS", 4002, "BBA3"));
        }
    }

    /**
     * A configurer on a CFT service's classpath, which isn't searched.
     */
    public static class CftServiceBoot implements CFTLibBootConfigurer {
        @Override
        public void configure(CFTLibBoot boot) {
            boot.addHearingsService(HearingsService.of("PRIVATELAW", 4001, "ABA5"));
        }
    }

    @AfterEach
    void reset() {
        BootConfig.set(new BootConfig());
    }

    @Test
    void runsTheConfigurersOnTheApplicationsAndTestsClasspathsOnce(@TempDir Path dir) throws Exception {
        ServiceBoot.RUNS.set(0);
        var cftService = dir.resolve("cft-service");
        Files.createDirectories(cftService.resolve("META-INF/services"));
        Files.writeString(cftService.resolve(BootConfig.SERVICE_FILE), CftServiceBoot.class.getName() + "\n");
        var runtimeClasses = dir.resolve("runtime-classes");
        Files.createDirectories(runtimeClasses.resolve("META-INF/services"));
        Files.writeString(runtimeClasses.resolve(BootConfig.SERVICE_FILE), RuntimeBoot.class.getName() + "\n");
        var services = dir.resolve("services");
        Files.createDirectories(services.resolve("META-INF/services"));
        Files.writeString(services.resolve(BootConfig.SERVICE_FILE), ServiceBoot.class.getName() + "\n");

        var config = BootConfig.load(List.of(manifest(dir, "runtime", runtimeClasses),
            manifest(dir, "ccd-data-store-api", cftService), manifest(dir, "hostApplication", services),
            manifest(dir, "libTest", services)), Set.of("hmc"));

        assertThat(config.hearingsServices()).extracting(HearingsService::jurisdiction).containsExactly("civil");
        assertThat(ServiceBoot.RUNS).hasValue(1);
    }

    @Test
    void needsNothingWhenNoApplicationHasAConfigurer(@TempDir Path dir) throws Exception {
        var config = BootConfig.load(List.of(manifest(dir, "runtime", dir), manifest(dir, "hostApplication", dir)),
            Set.of());

        assertThat(config.hearingsServices()).isEmpty();
    }

    @Test
    void warnsAboutHearingsWithoutTheHmcFeature() {
        var config = new BootConfig();
        config.addHearingsService(HearingsService.of("CIVIL", 4000, "AAA7"));

        assertThat(config.check(Set.of("refData"))).singleElement().asString().contains("features 'hmc'");
        assertThat(config.check(Set.of("hmc"))).isEmpty();
    }

    @Test
    void jurisdictionGivenAgainReplacesTheFirst() {
        var config = new BootConfig();
        config.addHearingsService(HearingsService.of("CIVIL", 4000, "AAA7"));
        config.addHearingsService(HearingsService.of("civil", 4001, "AAA7"));

        assertThat(config.hearingsServices()).extracting(HearingsService::port).containsExactly(4001);
    }

    @Test
    void refusesTwoHearingsServicesReadingOneSubscription() {
        var config = new BootConfig();
        config.addHearingsService(HearingsService.of("CIVIL", 4000, "AAA7").withSubscription("hearings"));

        assertThatThrownBy(() -> config.addHearingsService(HearingsService.of("SSCS", 4001, "BBA3")
            .withSubscription("hearings"))).hasMessageContaining("withSubscription");
    }

    @Test
    void configurerReadsItsApplicationsResources(@TempDir Path dir) throws Exception {
        var services = dir.resolve("services");
        Files.createDirectories(services.resolve("META-INF/services"));
        Files.writeString(services.resolve(BootConfig.SERVICE_FILE), ResourceBoot.class.getName() + "\n");
        Files.writeString(services.resolve("jurisdiction.txt"), "SSCS");

        var manifests = List.of(manifest(dir, "runtime", services), manifest(dir, "hostApplication", services));

        var config = BootConfig.load(manifests, Set.of("hmc"));

        assertThat(config.hearingsServices()).extracting(HearingsService::jurisdiction).containsExactly("SSCS");
    }

    /**
     * A configurer that reads its application's resources, as one using Spring's or Guava's resource helpers does.
     */
    public static class ResourceBoot implements CFTLibBootConfigurer {
        @Override
        public void configure(CFTLibBoot boot) throws Exception {
            try (var in = Thread.currentThread().getContextClassLoader().getResourceAsStream("jurisdiction.txt")) {
                boot.addHearingsService(HearingsService.of(new String(in.readAllBytes()), 4000, "BBA3"));
            }
        }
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
