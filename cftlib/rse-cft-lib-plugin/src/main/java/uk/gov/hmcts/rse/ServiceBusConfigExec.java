package uk.gov.hmcts.rse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;

/**
 * Writes the Service Bus emulator's Config.json for an emulator that cftlib does not start, with the entities a boot
 * with the same features and RSE_LIB_SERVICEBUS_CONFIG would give it.
 */
public class ServiceBusConfigExec extends JavaExec {
    public List<String> features = new ArrayList<>();

    public ServiceBusConfigExec() {
        CftlibExec.useJava21(this);
    }

    public void features(String... names) {
        features.addAll(Arrays.asList(names));
    }

    @Internal
    public Set<Feature> getResolvedFeatures() {
        return Feature.resolve(features, getEnvironment());
    }

    @Override
    public void exec() {
        environment("RSE_LIB_FEATURES", getResolvedFeatures().stream().map(Enum::name)
            .collect(Collectors.joining(",")));
        super.exec();
    }
}
