package uk.gov.hmcts.rse.ccd.lib.api;

import java.util.List;
import java.util.Locale;

/**
 * A service that requests hearings through HMC, for {@link CFTLibBoot#addHearingsService(HearingsService)}.
 *
 * @param jurisdiction the CCD jurisdiction ExUI's hearings tab finds the service's hearings component by
 * @param port         the port the service listens on in this JVM, where ExUI calls its hearings component, such as
 *                     {@code /serviceHearingValues}
 * @param subscription the subscription to HMC's hmc-to-cft topic the service reads hearing updates from
 * @param serviceIds   the HMCTS service ids, such as AAA7, whose hearings the subscription receives
 */
public record HearingsService(String jurisdiction, int port, String subscription, List<String> serviceIds) {

    public HearingsService {
        serviceIds = atLeastOne(serviceIds);
    }

    /**
     * A service whose subscription is named as the services' in an environment usually are, such as
     * hmc-to-civil-subscription for CIVIL.
     */
    public static HearingsService of(String jurisdiction, int port, String... serviceIds) {
        return new HearingsService(jurisdiction, port,
            "hmc-to-" + jurisdiction.toLowerCase(Locale.ROOT) + "-subscription", List.of(serviceIds));
    }

    public HearingsService withSubscription(String name) {
        return new HearingsService(jurisdiction, port, name, serviceIds);
    }

    private static List<String> atLeastOne(List<String> serviceIds) {
        if (serviceIds.isEmpty()) {
            throw new IllegalArgumentException("A hearings service needs at least one HMCTS service id");
        }
        return List.copyOf(serviceIds);
    }
}
