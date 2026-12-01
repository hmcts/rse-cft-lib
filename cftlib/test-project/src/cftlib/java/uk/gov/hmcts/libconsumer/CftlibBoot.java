package uk.gov.hmcts.libconsumer;

import static uk.gov.hmcts.rse.ccd.lib.api.CaseFlag.category;
import static uk.gov.hmcts.rse.ccd.lib.api.CaseFlag.flag;

import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBoot;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.HearingsService;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

/**
 * What this project configures before cftlib starts, listed in
 * META-INF/services/uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer. RefDataTests reads the reference data alongside
 * what's under src/cftlib/refdata, and HmcTests reads hearing updates from the hearings service's subscription.
 */
public class CftlibBoot implements CFTLibBootConfigurer {

    // NFD's HMCTS service id.
    private static final String SERVICE_ID = "ABA1";

    @Override
    public void configure(CFTLibBoot boot) {
        boot.setListOfValues(SERVICE_ID, "HearingType",
            ListValue.of("ABA1-FHR", "First Hearing", "Gwrandawiad Cyntaf"),
            ListValue.of("ABA1-DIR", "Directions", "Cyfarwyddiadau"));
        boot.setCaseFlags(SERVICE_ID,
            category("Case",
                flag("CF0007", "Urgent case").welsh("Achos brys").relevantToHearings()).welsh("Achos"),
            category("Party",
                flag("PF0002", "Vulnerable user").welsh("Defnyddiwr agored i niwed").relevantToHearings())
                .welsh("Parti"));
        boot.addCourtVenues(CourtVenue.of("20262", "Central London County Court", "10")
            .inRegion("1", "London")
            .at("Thomas More Building, Royal Courts of Justice", "WC2A 2LL"));
        // This application, on the port src/cftlib/resources/application.properties gives it.
        boot.addHearingsService(HearingsService.of("DIVORCE", 4013, SERVICE_ID));
    }
}
