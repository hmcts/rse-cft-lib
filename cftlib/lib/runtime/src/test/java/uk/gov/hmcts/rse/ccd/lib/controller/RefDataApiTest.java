package uk.gov.hmcts.rse.ccd.lib.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.rse.ccd.lib.ControlPlane;
import uk.gov.hmcts.rse.ccd.lib.RefData;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;

class RefDataApiTest {

    private static final String APP = "refdata-api-test";

    private final RefDataApi api = new RefDataApi();

    @BeforeEach
    void setUp() {
        ControlPlane.configure(APP, () -> RefData.addCourtVenues(
            List.of(CourtVenue.of("366796", "East London", "14").inRegion("1", "London"))));
    }

    @AfterEach
    void tearDown() {
        ControlPlane.configure(APP, () -> { });
    }

    @Test
    void answersForRegionsAsRdLocationRefApiDoes() {
        assertThat(api.regions(null, null).getStatusCode().value()).isEqualTo(200);
        assertThat(api.regions("ALL", null).getBody()).hasSize(1);
        assertThat(api.regions(null, "London").getBody()).hasSize(1);
        assertThat(api.regions("7", null).getStatusCode().value()).isEqualTo(404);
        assertThat(api.regions(null, "Wales").getStatusCode().value()).isEqualTo(404);
        assertThat(api.regions("1", "London").getStatusCode().value()).isEqualTo(400);
    }
}
