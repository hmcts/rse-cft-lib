package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Marks configured role assignments substantive or not, as the role assignment service does to each one it creates:
 * "Y" where its configuration says the role is substantive, "N" otherwise. XUI's work allocation pages read the mark
 * and fail for a user whose assignments lack it.
 */
final class SubstantiveRoles {

    private static final String ATTRIBUTE = "substantive";

    private final Set<String> substantive;

    SubstantiveRoles(Set<String> substantive) {
        this.substantive = substantive;
    }

    /**
     * The service's own list, which the build takes from its role configuration.
     */
    static SubstantiveRoles fromServiceConfiguration() {
        try (var list = SubstantiveRoles.class.getClassLoader().getResourceAsStream("am/substantive-roles.txt")) {
            if (list == null) {
                return new SubstantiveRoles(Set.of());
            }
            return new SubstantiveRoles(new String(list.readAllBytes(), StandardCharsets.UTF_8).lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .collect(Collectors.toSet()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The JSON given to configureRoleAssignments, with the mark on each assignment that doesn't carry one.
     */
    String mark(String json) {
        JsonElement parsed = JsonParser.parseString(json);
        if (!parsed.isJsonArray()) {
            return json;
        }
        for (JsonElement entry : parsed.getAsJsonArray()) {
            if (entry.isJsonObject() && entry.getAsJsonObject().get("roleAssignments") instanceof JsonArray roles) {
                roles.forEach(this::mark);
            }
        }
        return new Gson().toJson(parsed);
    }

    private void mark(JsonElement element) {
        if (!element.isJsonObject()) {
            return;
        }
        JsonObject assignment = element.getAsJsonObject();
        if (!(assignment.get("attributes") instanceof JsonObject)) {
            assignment.add("attributes", new JsonObject());
        }
        JsonObject attributes = assignment.getAsJsonObject("attributes");
        if (!attributes.has(ATTRIBUTE)) {
            var role = text(assignment, "roleName") + "/" + text(assignment, "roleCategory") + "/"
                + text(assignment, "roleType");
            attributes.addProperty(ATTRIBUTE, substantive.contains(role) ? "Y" : "N");
        }
    }

    private static String text(JsonObject assignment, String field) {
        var value = assignment.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }
}
