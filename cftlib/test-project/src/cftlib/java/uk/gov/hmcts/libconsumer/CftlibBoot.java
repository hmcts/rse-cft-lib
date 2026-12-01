package uk.gov.hmcts.libconsumer;

import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBoot;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;

/**
 * What this project configures before cftlib starts, listed in
 * META-INF/services/uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer. HmcTests reads hearing updates from the
 * hearings service's subscription.
 */
public class CftlibBoot implements CFTLibBootConfigurer {

    @Override
    public void configure(CFTLibBoot boot) {
        // This application, on the port src/cftlib/resources/application.properties gives it, for NFD's service id.
        boot.addHearingsService(HearingsService.of("DIVORCE", 4013, "ABA1"));
    }
}
