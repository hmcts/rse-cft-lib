package uk.gov.hmcts.rse.ccd.lib;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * Writes the Config.json cftlib would give the Service Bus emulator, for an emulator that something else starts.
 *
 * <p>The arguments are the file to write, then the application manifests the Gradle plugin writes, which are read for
 * the build's {@code CFTLibBootConfigurer}s as a boot would. RSE_LIB_FEATURES and RSE_LIB_SERVICEBUS_CONFIG are read
 * from the environment as a boot reads them.
 */
public final class ServiceBusConfigMain {

    private ServiceBusConfigMain() {
    }

    public static void main(String[] args) {
        run(args, System.getenv());
    }

    static void run(String[] args, Map<String, String> env) {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: ServiceBusConfigMain <Config.json> [manifest...]");
        }
        var manifests = Arrays.asList(args).subList(1, args.length);
        BootConfig.set(BootConfig.load(manifests, Features.enabled(env)));
        var file = Path.of(args[0]).toAbsolutePath();
        ServiceBusConfig.write(file, env);
        System.out.println("Wrote the Service Bus emulator's config to " + file);
    }
}
