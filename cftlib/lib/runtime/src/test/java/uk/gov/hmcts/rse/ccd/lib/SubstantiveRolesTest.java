package uk.gov.hmcts.rse.ccd.lib;

import java.util.Set;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SubstantiveRolesTest {

    private final SubstantiveRoles roles = new SubstantiveRoles(Set.of("judge/JUDICIAL/ORGANISATION"));

    @Test
    void marksEachAssignmentAsTheServiceWould() {
        var marked = JsonParser.parseString(roles.mark("""
            [{"id": "1", "roleAssignments": [
              {"roleName": "judge", "roleCategory": "JUDICIAL", "roleType": "ORGANISATION",
               "attributes": {"jurisdiction": "CIVIL"}},
              {"roleName": "hmcts-judiciary", "roleCategory": "JUDICIAL", "roleType": "ORGANISATION"},
              {"roleName": "judge", "roleCategory": "LEGAL_OPERATIONS", "roleType": "ORGANISATION",
               "attributes": {}}
            ]}]
            """)).getAsJsonArray().get(0).getAsJsonObject().getAsJsonArray("roleAssignments");

        assertThat(marked.get(0).getAsJsonObject().getAsJsonObject("attributes").toString())
            .isEqualTo("{\"jurisdiction\":\"CIVIL\",\"substantive\":\"Y\"}");
        assertThat(marked.get(1).getAsJsonObject().getAsJsonObject("attributes").get("substantive").getAsString())
            .isEqualTo("N");
        assertThat(marked.get(2).getAsJsonObject().getAsJsonObject("attributes").get("substantive").getAsString())
            .isEqualTo("N");
    }

    @Test
    void keepsAMarkABuildGives() {
        var marked = roles.mark("""
            [{"id": "1", "roleAssignments": [
              {"roleName": "judge", "roleCategory": "JUDICIAL", "roleType": "ORGANISATION",
               "attributes": {"substantive": "N"}}
            ]}]
            """);

        assertThat(marked).contains("\"substantive\":\"N\"").doesNotContain("\"substantive\":\"Y\"");
    }

    @Test
    void readsTheServicesListFromTheBuild() {
        var marked = SubstantiveRoles.fromServiceConfiguration().mark("""
            [{"id": "1", "roleAssignments": [
              {"roleName": "circuit-judge", "roleCategory": "JUDICIAL", "roleType": "ORGANISATION"},
              {"roleName": "task-supervisor", "roleCategory": "JUDICIAL", "roleType": "ORGANISATION"}
            ]}]
            """);

        assertThat(marked).containsSubsequence("circuit-judge", "\"substantive\":\"Y\"",
            "task-supervisor", "\"substantive\":\"N\"");
    }
}
