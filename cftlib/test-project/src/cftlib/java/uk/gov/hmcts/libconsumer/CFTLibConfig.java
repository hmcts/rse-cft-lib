package uk.gov.hmcts.libconsumer;

import static uk.gov.hmcts.rse.ccd.lib.api.CaseFlag.category;
import static uk.gov.hmcts.rse.ccd.lib.api.CaseFlag.flag;

import java.nio.charset.StandardCharsets;

import com.google.common.io.Resources;
import lombok.SneakyThrows;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLib;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibConfigurer;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.IdamUser;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

@Component
public class CFTLibConfig implements CFTLibConfigurer {
    @SneakyThrows
    @Override
    public void configure(CFTLib lib) {
        lib.createIdamUser("a@b.com", "caseworker", "caseworker-divorce", "caseworker-divorce-solicitor",
            "caseworker-caa", "pui-organisation-manager");
        lib.createIdamUser(IdamUser.quickLogin("Judges", "Quick", "Judge", "quick-login-judge@example.com",
            "caseworker", "caseworker-divorce"));
        // RefDataTests: the judge the refData feature's stand-in for rd-judicial-api offers.
        lib.createJudicialUser("quick-login-judge@example.com", "9000001");
        // RefDataTests: reference data for NFD's service id, served alongside what's under src/cftlib/refdata.
        lib.setCommonDataList("ABA1", "HearingType",
            ListValue.of("ABA1-FHR", "First Hearing", "Gwrandawiad Cyntaf"),
            ListValue.of("ABA1-DIR", "Directions", "Cyfarwyddiadau"));
        lib.setCaseFlags("ABA1",
            category("Case",
                flag("CF0007", "Urgent case").welsh("Achos brys").relevantToHearings()).welsh("Achos"),
            category("Party",
                flag("PF0002", "Vulnerable user").welsh("Defnyddiwr agored i niwed").relevantToHearings())
                .welsh("Parti"));
        lib.addCourtVenues(CourtVenue.of("20262", "Central London County Court", "10")
            .inRegion("1", "London")
            .at("Thomas More Building, Royal Courts of Justice", "WC2A 2LL"));
        lib.createProfile("banderous", "DIVORCE", "NO_FAULT_DIVORCE", "Submitted");
        lib.createRoles(
            "caseworker-divorce-courtadmin_beta",
            "caseworker-divorce-superuser",
            "caseworker-divorce-courtadmin-la",
            "caseworker-divorce-courtadmin",
            "caseworker-divorce-solicitor",
            "caseworker-divorce-pcqextractor",
            "caseworker-divorce-systemupdate",
            "caseworker-divorce-bulkscan",
            "caseworker-caa",
            "citizen"
        );
        var json = Resources.toString(Resources.getResource("cftlib-am-role-assignments.json"), StandardCharsets.UTF_8);
        lib.configureRoleAssignments(json);


        lib.importDefinition(Resources.toByteArray(Resources.getResource("NFD-dev.xlsx")));
    }
}
