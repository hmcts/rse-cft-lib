package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AddressLookupStubTest {

    @Test
    void returnsSeveralAddressesAtThePostcodeAskedFor() {
        var response = AddressLookupStub.lookup("td124as");
        assertThat(response.get("header").get("uri").asText()).endsWith("postcode=TD12 4AS");

        var results = response.get("results");
        assertThat(results).hasSize(AddressLookupStub.ADDRESSES);
        for (var result : results) {
            assertThat(result.get("DPA").get("POSTCODE").asText()).isEqualTo("TD12 4AS");
            assertThat(result.get("DPA").get("THOROUGHFARE_NAME").asText()).isEqualTo("RSE Way");
        }
        assertThat(results.get(1).get("DPA").get("BUILDING_NUMBER").asInt()).isEqualTo(2);
        assertThat(results.get(0).get("DPA").get("UPRN").asText())
            .isNotEqualTo(results.get(1).get("DPA").get("UPRN").asText());
    }

    @Test
    void formatsThePostcodeAsAUkPostcode() {
        assertThat(AddressLookupStub.format("W3 7RX")).isEqualTo("W3 7RX");
        assertThat(AddressLookupStub.format("cf116qx")).isEqualTo("CF11 6QX");
        assertThat(AddressLookupStub.format(" sy13  2lh ")).isEqualTo("SY13 2LH");
    }
}
