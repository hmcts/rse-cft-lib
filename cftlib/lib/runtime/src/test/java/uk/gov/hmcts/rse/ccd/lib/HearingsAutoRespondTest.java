package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HearingsAutoRespondTest {

    @AfterEach
    void tearDown() {
        Hearings.autoRespond(false);
    }

    @Test
    void stopsAutoRespondingWhenTheApplicationThatAskedConfiguresAgainWithoutAsking() {
        ControlPlane.configure("service", () -> Hearings.autoRespond(true));
        ControlPlane.configure("other", () -> { });
        assertThat(Hearings.autoResponding()).isTrue();

        // As after a devtools restart, its configurer no longer asking.
        ControlPlane.configure("service", () -> { });

        assertThat(Hearings.autoResponding()).isFalse();
    }
}
