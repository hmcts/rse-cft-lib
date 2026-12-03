package uk.gov.hmcts.rse.ccd.lib.api;

/**
 * What a {@link CFTLibBootConfigurer} can configure before cftlib starts: what the containers cftlib starts read once,
 * as they start. Everything else, such as users and reference data, is configured with {@link CFTLib} from a
 * {@link CFTLibConfigurer}.
 */
public interface CFTLibBoot {

    /**
     * With the hmc feature, a service that requests hearings: ExUI's hearings tab calls its hearings component, and
     * the Service Bus emulator gets the subscription it reads HMC's hearing updates from.
     */
    void addHearingsService(HearingsService service);
}
