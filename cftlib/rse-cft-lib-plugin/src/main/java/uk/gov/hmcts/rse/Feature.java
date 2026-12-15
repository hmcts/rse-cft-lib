package uk.gov.hmcts.rse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.gradle.api.InvalidUserDataException;

/**
 * Optional parts of the stack, which a build turns on per task with {@code features 'camunda'} or, for one run,
 * with RSE_LIB_FEATURES=camunda,servicebus.
 */
public enum Feature {
    // HMCTS's Camunda engine, camunda-bpm, in-process.
    camunda(List.of(), List.of()),
    // Azure Service Bus emulator in docker. It is a .NET application, so cannot run in-process.
    servicebus(List.of("servicebus"), List.of()),
    // Local document storage and IDAM compatibility endpoints, without replacing existing consumers' defaults.
    localServices(List.of(), List.of()),
    // Work allocation: wa-case-event-handler, wa-workflow-api and wa-task-monitor in-process, on Camunda.
    wa(List.of(), List.of(camunda, localServices)),
    // A stand-in for the reference data ExUI reads: rd-commondata-api's lists of values and case flags,
    // rd-location-ref-api's court venues and rd-judicial-api's judges, from files the service supplies.
    refData(List.of(), List.of()),
    // Stand-ins for the HMCTS payment service (ccpay-payment-app) and GOV.UK Pay's hosted card pages, which call
    // a service back when it is paid.
    payments(List.of(), List.of()),
    // Hearings: hmc-cft-hearing-service and both HMI adapters in-process, on the Service Bus emulator, with a
    // stand-in for HMI. ExUI's hearing journeys read reference data.
    hmc(List.of(), List.of(servicebus, localServices, refData));

    // The docker compose profiles the feature starts.
    public final List<String> composeProfiles;
    // The features it needs.
    public final List<Feature> requires;

    Feature(List<String> composeProfiles, List<Feature> requires) {
        this.composeProfiles = composeProfiles;
        this.requires = requires;
    }

    /**
     * Whether the feature only runs with local auth. The reference data stand-in replaces what ExUI reads, which with
     * AAT auth is AAT's own, and the payment stand-in calls services back with a token from the S2S simulator. Work
     * allocation and hearings sign their system users in to whichever IDAM is in use, and the document and IDAM
     * endpoints of localServices are not mounted with AAT auth.
     */
    public boolean requiresLocalAuth() {
        return this == refData || this == payments;
    }

    /**
     * Why the feature needs local auth, for the message that refuses it with AAT auth.
     */
    public String localAuthReason() {
        return switch (this) {
            case refData -> "it serves the reference data that ExUI reads from AAT otherwise";
            case payments -> "it calls services back with a service token from the S2S simulator, "
                + "which AAT auth does not run";
            default -> "it needs the local simulators";
        };
    }

    /**
     * The features named, with the features they need.
     */
    public static Set<Feature> resolve(Iterable<String> names) {
        return resolve(names, true);
    }

    static Set<Feature> resolve(Iterable<String> names, boolean localAuth) {
        var result = new LinkedHashSet<Feature>();
        for (var name : names) {
            var trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                add(result, parse(trimmed), localAuth);
            }
        }
        return result;
    }

    public static Set<Feature> resolve(Iterable<String> configured, Map<String, ?> environment) {
        return resolve(configured, environment, true);
    }

    /**
     * With AAT auth hearings do not bring the reference data stand-in, as ExUI reads AAT's.
     */
    public static Set<Feature> resolve(Iterable<String> configured, Map<String, ?> environment, boolean localAuth) {
        var names = new ArrayList<String>();
        configured.forEach(names::add);
        var requested = environment.get("RSE_LIB_FEATURES");
        if (requested != null) {
            names.addAll(Arrays.asList(requested.toString().split(",")));
        }
        return resolve(names, localAuth);
    }

    private static void add(Set<Feature> result, Feature feature, boolean localAuth) {
        if (result.add(feature)) {
            feature.requires.stream()
                .filter(f -> localAuth || !f.requiresLocalAuth())
                .forEach(f -> add(result, f, localAuth));
        }
    }

    private static Feature parse(String name) {
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new InvalidUserDataException("Unknown cftlib feature '" + name + "'. Known features: "
                + Arrays.toString(values()));
        }
    }
}
