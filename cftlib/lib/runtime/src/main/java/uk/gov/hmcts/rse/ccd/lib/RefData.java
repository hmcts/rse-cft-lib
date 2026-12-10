package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.gov.hmcts.rse.ccd.lib.api.CaseFlag;
import uk.gov.hmcts.rse.ccd.lib.api.CourtVenue;
import uk.gov.hmcts.rse.ccd.lib.api.ListValue;

/**
 * Reference data with the refData feature: the lists of values and case flags rd-commondata-api keeps, the court
 * venues and regions rd-location-ref-api keeps and the judges rd-judicial-api keeps, which ExUI reads for case flags,
 * case links and its hearing journeys.
 *
 * <p>The lists, flags and venues are files under RSE_LIB_REFDATA_DIR, read on each request so edits apply without a
 * restart. Each file is either the body the real API returns, so a response from AAT can be saved as it is, or the
 * same rows as a JSON array:
 * <ul>
 *   <li>{@code lov/<category>.json}: rows of that category for any service, each naming its service in
 *       {@code service_id}, or none to apply to every service.</li>
 *   <li>{@code lov/<service id>/<category>.json}: rows for that service.</li>
 *   <li>{@code caseflags/<service id>.json}: the service's case flags.</li>
 *   <li>{@code court-venues.json}: court venues.</li>
 * </ul>
 * A row's {@code child_nodes} are rows too, as rd-commondata-api returns them with isChildRequired=Y. The regions are
 * those the venues name.
 *
 * <p>A service's {@code CFTLibConfigurer} can give the same data with {@code CFTLib}, in Java or as saved responses.
 * What it gives replaces the files': a service's case flags replace its file, a list replaces the file's lists of the
 * same categories, its children's included, for the same service, and a venue replaces the file's rows for the same
 * site and court type. When devtools restarts an application, what its configurers gave before is forgotten.
 *
 * <p>Judges are the IDAM users a service names with {@code CFTLib.createJudicialUser}, so the judges people can sign in
 * as are the judges ExUI offers.
 */
public class RefData {
    static final String DIRECTORY = "RSE_LIB_REFDATA_DIR";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> LOV_FIELDS = List.of("category_key", "key", "value_en", "value_cy",
        "hint_text_en", "hint_text_cy", "lov_order", "parent_category", "parent_key", "active_flag");
    private static final List<String> LOV_OPTIONAL_FIELDS = List.of("external_reference_type", "external_reference");
    private static final Map<String, Person> PEOPLE = new LinkedHashMap<>();
    private static final Map<String, String> JUDGES = new LinkedHashMap<>();
    // What services gave with CFTLib: lists by service id and category, flags by service id, venues by site and court
    // type. Each is kept with the application whose configurer gave it.
    private static final Map<String, Configured<ConfiguredList>> LISTS = new LinkedHashMap<>();
    private static final Map<String, Configured<JsonNode>> CASE_FLAGS = new LinkedHashMap<>();
    private static final Map<String, Configured<JsonNode>> VENUES = new LinkedHashMap<>();

    static {
        ControlPlane.onConfigure(RefData::forget);
    }

    // A list's rows, as rd-commondata-api returns them.
    private record ConfiguredList(String serviceId, String category, JsonNode rows) {
    }

    // Something a service gave, and the application whose configurer gave it: null if it wasn't a configurer.
    private record Configured<T>(T value, String app) {
    }

    private static <T> Configured<T> configured(T value) {
        return new Configured<>(value, ControlPlane.configuringApp());
    }

    private final Path root;

    public RefData(Path root) {
        this.root = root;
    }

    public static RefData fromEnvironment() {
        var directory = System.getenv(DIRECTORY);
        return new RefData(Path.of(directory == null || directory.isBlank() ? "src/cftlib/refdata" : directory));
    }

    /**
     * Records an IDAM user's name, which a judge created from the user takes.
     */
    public static synchronized void recordIdamUser(String email, String id, String forename, String surname) {
        PEOPLE.put(email.toLowerCase(Locale.ROOT), new Person(id, forename, surname, email));
    }

    public static synchronized void addJudge(String email, String personalCode) {
        var key = email.toLowerCase(Locale.ROOT);
        if (!PEOPLE.containsKey(key)) {
            throw new IllegalArgumentException("No IDAM user " + email + ". Create the user with createIdamUser before"
                + " naming them as a judge.");
        }
        JUDGES.put(key, Objects.requireNonNull(personalCode, "personalCode"));
    }

    public static synchronized void setCommonDataList(String serviceId, String category, List<ListValue> values) {
        setList(serviceId, category, lovRows(category, "", "", values));
    }

    public static void setCommonDataList(String serviceId, String category, String json) {
        var what = "The " + category + " list of values";
        var parsed = parse(json, what);
        var rows = parsed.isArray() ? parsed : parsed.path("list_of_values");
        if (!rows.isArray()) {
            throw new IllegalArgumentException(what + " given to cftlib is neither an array of rows nor an object "
                + "with a list_of_values array, as rd-commondata-api gives it");
        }
        requireObjects(rows, what + "'s rows");
        for (var row : rows) {
            if (row.hasNonNull("category_key") && !row.get("category_key").asText().equals(category)) {
                throw new IllegalArgumentException(what + " given to cftlib has a row of the "
                    + row.get("category_key").asText() + " list. Give each category's list on its own: " + row);
            }
        }
        synchronized (RefData.class) {
            setList(serviceId, category, rows);
        }
    }

    public static synchronized void setCaseFlags(String serviceId, List<CaseFlag> flags) {
        CASE_FLAGS.put(serviceId(serviceId), configured(flagDetails(flags, List.of())));
    }

    public static void setCaseFlags(String serviceId, String json) {
        var what = serviceId + "'s case flags";
        var parsed = parse(json, what);
        var details = parsed.isArray() ? parsed : parsed.path("flags").path(0).path("FlagDetails");
        if (!details.isArray()) {
            throw new IllegalArgumentException(what + " given to cftlib are neither an array of flags nor an object "
                + "with flags[0].FlagDetails, as rd-commondata-api gives them");
        }
        requireObjects(details, what);
        synchronized (RefData.class) {
            CASE_FLAGS.put(serviceId(serviceId), configured(parsed));
        }
    }

    public static synchronized void addCourtVenues(List<CourtVenue> venues) {
        venues.forEach(venue -> addVenue(venueJson(venue)));
    }

    public static void addCourtVenues(String json) {
        var parsed = parse(json, "Court venues");
        if (!parsed.isArray()) {
            throw new IllegalArgumentException("Court venues given to cftlib must be a JSON array, as "
                + "rd-location-ref-api gives them");
        }
        requireObjects(parsed, "Court venues");
        for (var venue : parsed) {
            if (venue.path("epimms_id").asText("").isBlank()) {
                throw new IllegalArgumentException("A court venue given to cftlib has no epimms_id, which cases and "
                    + "hearings name a venue by: " + venue);
            }
        }
        synchronized (RefData.class) {
            parsed.forEach(RefData::addVenue);
        }
    }

    static synchronized void clearConfigured() {
        LISTS.clear();
        CASE_FLAGS.clear();
        VENUES.clear();
    }

    // Forget what an application's configurers gave, as they are about to run again after a devtools restart.
    static synchronized void forget(String app) {
        Stream.of(LISTS, CASE_FLAGS, VENUES)
            .forEach(configured -> configured.values().removeIf(item -> Objects.equals(item.app(), app)));
    }

    private static void setList(String serviceId, String category, JsonNode rows) {
        LISTS.put(listKey(serviceId, category),
            configured(new ConfiguredList(optionalServiceId(serviceId), category, rows)));
    }

    private static void requireObjects(JsonNode array, String what) {
        for (var item : array) {
            if (!item.isObject()) {
                throw new IllegalArgumentException(what + " given to cftlib must be JSON objects, not " + item);
            }
        }
    }

    static synchronized void clearJudges() {
        PEOPLE.clear();
        JUDGES.clear();
    }

    /**
     * Lists of values, as rd-commondata-api's GET /refdata/commondata/lov/categories/{categoryId} answers them: a
     * service's own rows, or the rows with no service if it has none.
     *
     * @return the rows, or empty if no file has rows of the category
     */
    public List<ObjectNode> listOfValues(String category, String serviceId, String parentCategory, String parentKey,
                                         String key, String isChildRequired) {
        var table = lovTable();
        var childRequired = "Y".equalsIgnoreCase(isChildRequired) && parentCategory == null && parentKey == null;
        var rows = select(table, category, serviceId, parentCategory, parentKey, key, childRequired);
        if (rows.isEmpty() && serviceId != null) {
            rows = select(table, category, "", parentCategory, parentKey, key, childRequired);
        }
        var output = rows.stream()
            .sorted(Comparator.comparing((Row row) -> row.json().path("lov_order").isNumber()
                    ? row.json().path("lov_order").asLong() : Long.MAX_VALUE)
                .thenComparing(row -> row.json().path("value_en").asText("")))
            .toList();
        return childRequired ? nest(output) : output.stream().map(row -> lovJson(row, null)).toList();
    }

    /**
     * A service's case flags, as rd-commondata-api's GET /refdata/commondata/caseflags/service-id={id} answers them.
     *
     * @return the response, or empty if the service has no case flags, which rd-commondata-api answers with a 404
     */
    public Optional<ObjectNode> caseFlags(String serviceId, String flagType, String welshRequired,
                                          String availableExternalFlag) {
        var service = serviceId.trim().toUpperCase(Locale.ROOT);
        var json = configuredCaseFlags(service);
        if (json == null) {
            json = read(root.resolve("caseflags").resolve(service + ".json"));
        }
        if (json == null) {
            return Optional.empty();
        }
        var details = json.isArray() ? json : json.path("flags").path(0).path("FlagDetails");
        var flags = MAPPER.createArrayNode();
        for (var flag : details) {
            if (flagType == null || flagType.isBlank()
                || flag.path("name").asText().equalsIgnoreCase(flagType.trim())) {
                flags.add(flag.deepCopy());
            }
        }
        if (!yes(welshRequired)) {
            removeWelsh(flags);
        }
        if (yes(availableExternalFlag)) {
            removeInternal(flags);
        }
        if (flags.isEmpty()) {
            return Optional.empty();
        }
        var response = MAPPER.createObjectNode();
        response.putArray("flags").addObject().set("FlagDetails", flags);
        return Optional.of(response);
    }

    /**
     * Court venues, as rd-location-ref-api's GET /refdata/location/court-venues answers them.
     */
    public List<JsonNode> courtVenues(Map<String, String> query) {
        var epimmsIds = list(query.get("epimms_id"));
        return venues()
            .filter(venue -> epimmsIds.isEmpty() || epimmsIds.contains(venue.path("epimms_id").asText("")))
            .filter(matches(query, "court_type_id", "court_type_id"))
            .filter(matches(query, "region_id", "region_id"))
            .filter(matches(query, "cluster_id", "cluster_id"))
            .filter(matches(query, "court_venue_name", "court_name"))
            .filter(locationFilters(query, "is_hearing_location", "is_case_management_location", "location_type",
                "is_temporary_location"))
            .toList();
    }

    /**
     * A service's court venues, as rd-location-ref-api's GET /refdata/location/court-venues/services answers them,
     * which ExUI reads for the locations of a work allocation user. The venues are those that name the service
     * code; when no venue names any, they are all a build's venues, which are its own service's. Empty when there
     * are none, which rd-location-ref-api answers as not found.
     */
    public Optional<ObjectNode> courtVenuesOfService(String serviceCode) {
        var all = venues().toList();
        var named = all.stream().anyMatch(venue -> !venue.path("service_code").asText("").isBlank());
        var venues = all.stream()
            .filter(venue -> !named || serviceCode.equalsIgnoreCase(venue.path("service_code").asText("")))
            .toList();
        if (venues.isEmpty()) {
            return Optional.empty();
        }
        var response = MAPPER.createObjectNode();
        response.put("service_code", serviceCode);
        for (var field : List.of("court_type_id", "court_type", "welsh_court_type")) {
            response.put(field, venues.get(0).path(field).asText(""));
        }
        response.putArray("court_venues").addAll(venues);
        return Optional.of(response);
    }

    /**
     * Court venues, as rd-location-ref-api's GET /refdata/location/court-venues/venue-search answers them: those whose
     * name, site, address or postcode contains the search string.
     */
    public List<JsonNode> searchCourtVenues(Map<String, String> query) {
        var term = query.getOrDefault("search-string", "").trim().toLowerCase(Locale.ROOT);
        var courtTypes = list(query.get("court-type-id"));
        return venues()
            .filter(venue -> Stream.of("court_name", "site_name", "court_address", "postcode")
                .anyMatch(field -> venue.path(field).asText("").toLowerCase(Locale.ROOT).contains(term)))
            .filter(venue -> courtTypes.isEmpty() || courtTypes.contains(venue.path("court_type_id").asText("")))
            .filter(locationFilters(query, "is_hearing_location", "is_case_management_location", "location_type",
                "is_temporary_location"))
            .toList();
    }

    /**
     * Regions, as rd-location-ref-api's GET /refdata/location/regions answers them: those the venues name, all of them
     * for regionId=ALL or with neither parameter, or those with the ids or descriptions asked for.
     */
    public List<ObjectNode> regions(String regionId, String region) {
        var regions = new LinkedHashMap<String, ObjectNode>();
        venues().forEach(venue -> {
            var id = venue.path("region_id").asText("");
            if (!id.isEmpty() && !regions.containsKey(id)) {
                var json = MAPPER.createObjectNode();
                json.put("region_id", id);
                json.put("description", venue.path("region").asText(""));
                json.putNull("welsh_description");
                regions.put(id, json);
            }
        });
        var ids = "ALL".equalsIgnoreCase(Objects.requireNonNullElse(regionId, "").trim()) ? List.<String>of()
            : list(regionId);
        var descriptions = list(region);
        return regions.values().stream()
            .filter(json -> ids.isEmpty() || ids.contains(json.path("region_id").asText()))
            .filter(json -> descriptions.isEmpty() || descriptions.stream()
                .anyMatch(description -> description.equalsIgnoreCase(json.path("description").asText())))
            .sorted(Comparator.comparing((ObjectNode json) -> json.path("region_id").asText().length())
                .thenComparing(json -> json.path("region_id").asText()))
            .toList();
    }

    /**
     * Judges, as rd-judicial-api's POST /refdata/judicial/users answers a request naming them by IDAM id, object id
     * or personal code.
     */
    public List<ObjectNode> judicialUsers(JsonNode request) {
        var ids = new ArrayList<String>();
        Stream.of("sidam_ids", "object_ids", "personal_code")
            .forEach(field -> request.path(field).forEach(id -> ids.add(id.asText())));
        return judges().stream()
            .filter(judge -> ids.contains(judge.person().id()) || ids.contains(judge.personalCode()))
            .map(RefData::user)
            .toList();
    }

    /**
     * Judges, as rd-judicial-api's POST /refdata/judicial/users/search answers a search: those whose name or email
     * contains the search string.
     */
    public List<ObjectNode> searchJudicialUsers(JsonNode request) {
        var term = request.path("searchString").asText("").toLowerCase(Locale.ROOT);
        return judges().stream()
            .filter(judge -> fullName(judge.person()).toLowerCase(Locale.ROOT).contains(term)
                || judge.person().email().toLowerCase(Locale.ROOT).contains(term))
            .map(RefData::searchResult)
            .toList();
    }

    private static synchronized List<Judge> judges() {
        return JUDGES.entrySet().stream()
            .map(judge -> new Judge(PEOPLE.get(judge.getKey()), judge.getValue()))
            .toList();
    }

    private List<Row> lovTable() {
        var rows = new ArrayList<Row>();
        for (var list : configuredLists()) {
            flatten(list.rows(), list.category(), list.serviceId(), rows);
        }
        // The lists given replace the files' lists of the same service and category, including their children's, even
        // when a list given is empty.
        var configured = new HashSet<String>();
        configuredLists().forEach(list -> configured.add(listKey(list.serviceId(), list.category())));
        rows.forEach(row -> configured.add(listKey(emptyToNull(row.serviceId()), text(row, "category_key"))));
        var directory = root.resolve("lov");
        if (!Files.isDirectory(directory)) {
            return rows;
        }
        try (var files = Files.walk(directory, 2)) {
            files.filter(file -> file.getFileName().toString().endsWith(".json"))
                .sorted()
                .forEach(file -> {
                    var name = file.getFileName().toString();
                    var category = name.substring(0, name.length() - ".json".length());
                    var service = file.getParent().equals(directory) ? null : file.getParent().getFileName().toString();
                    var json = read(file);
                    var values = json == null ? null : json.isArray() ? json : json.path("list_of_values");
                    if (values != null) {
                        flatten(notConfigured(values, category, service, configured), category, service, rows);
                    }
                });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return rows;
    }

    // A file's values, less those of a list a service gave with CFTLib for the same service and category, and their
    // children likewise.
    private static List<JsonNode> notConfigured(JsonNode values, String category, String service,
                                                Set<String> configured) {
        var kept = new ArrayList<JsonNode>();
        for (var value : values) {
            if (!value.isObject()) {
                continue;
            }
            var valueService = value.hasNonNull("service_id") ? value.get("service_id").asText() : service;
            var valueCategory = value.hasNonNull("category_key") ? value.get("category_key").asText() : category;
            var children = value.path("child_nodes");
            var keptChildren = children.isArray()
                ? notConfigured(children, valueCategory, emptyToNull(valueService), configured) : null;
            if (!configured.contains(listKey(emptyToNull(valueService), valueCategory))) {
                var row = (ObjectNode) value.deepCopy();
                if (keptChildren != null) {
                    row.set("child_nodes", MAPPER.valueToTree(keptChildren));
                }
                kept.add(row);
            } else if (keptChildren != null) {
                // A child list the service didn't give is still served, without its replaced parent.
                for (var child : keptChildren) {
                    if (!child.hasNonNull("service_id") && valueService != null && !valueService.isEmpty()) {
                        ((ObjectNode) child).put("service_id", valueService);
                    }
                    if (!child.hasNonNull("category_key")) {
                        ((ObjectNode) child).put("category_key", valueCategory);
                    }
                    kept.add(child);
                }
            }
        }
        return kept;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static void flatten(Iterable<JsonNode> values, String category, String service, List<Row> rows) {
        for (var value : values) {
            if (!value.isObject()) {
                continue;
            }
            var row = (ObjectNode) value.deepCopy();
            var children = row.remove("child_nodes");
            if (!row.hasNonNull("category_key")) {
                row.put("category_key", category);
            }
            var serviceId = row.hasNonNull("service_id") ? row.get("service_id").asText()
                : service == null ? "" : service;
            rows.add(new Row(row, serviceId));
            if (children != null && children.isArray()) {
                flatten(children, category, serviceId.isEmpty() ? null : serviceId, rows);
            }
        }
    }

    private static List<Row> select(List<Row> table, String category, String serviceId, String parentCategory,
                                    String parentKey, String key, boolean childRequired) {
        return table.stream().filter(row -> {
            var base = category.equals(text(row, "category_key"))
                && (serviceId == null || serviceId.equals(row.serviceId()))
                && (parentCategory == null || parentCategory.equals(text(row, "parent_category")))
                && (parentKey == null || parentKey.equals(text(row, "parent_key")))
                && (key == null || key.equals(text(row, "key")));
            var child = childRequired
                && category.equals(text(row, "parent_category"))
                && (key == null || key.equals(text(row, "parent_key")))
                && (serviceId == null || serviceId.equals(row.serviceId()));
            return base || child;
        }).toList();
    }

    // As rd-commondata-api: a row with no parent takes the rows that name it as their parent as its child_nodes. If
    // every row has a parent, they are returned as they are.
    private static List<ObjectNode> nest(List<Row> rows) {
        var parents = rows.stream().filter(row -> text(row, "parent_key").isEmpty()).toList();
        if (parents.isEmpty()) {
            return rows.stream().map(row -> lovJson(row, null)).toList();
        }
        return parents.stream().map(parent -> {
            var children = rows.stream()
                .filter(row -> !text(row, "parent_key").isEmpty()
                    && text(row, "parent_key").equals(text(parent, "key"))
                    && text(row, "parent_category").equals(text(parent, "category_key"))
                    && row.serviceId().equals(parent.serviceId()))
                .map(row -> lovJson(row, null))
                .toList();
            return lovJson(parent, children.isEmpty() ? null : children);
        }).toList();
    }

    private static ObjectNode lovJson(Row row, List<ObjectNode> children) {
        var json = MAPPER.createObjectNode();
        for (var field : LOV_FIELDS) {
            var value = row.json().get(field);
            if (value != null) {
                json.set(field, value);
            } else if (field.equals("active_flag")) {
                json.put(field, "Y");
            } else if (field.equals("lov_order")) {
                json.putNull(field);
            } else {
                json.put(field, "");
            }
        }
        for (var field : LOV_OPTIONAL_FIELDS) {
            var value = row.json().get(field);
            if (value != null && !value.asText("").isEmpty()) {
                json.set(field, value);
            }
        }
        if (children == null) {
            json.putNull("child_nodes");
        } else {
            json.putArray("child_nodes").addAll(children);
        }
        return json;
    }

    private static void removeWelsh(ArrayNode flags) {
        for (var flag : flags) {
            ((ObjectNode) flag).remove("name_cy");
            if (flag.path("childFlags").isArray()) {
                removeWelsh((ArrayNode) flag.get("childFlags"));
            }
        }
    }

    // As rd-commondata-api with available-external-flag=Y: only the flags people outside HMCTS may raise, without
    // the categories left empty.
    private static void removeInternal(ArrayNode flags) {
        for (var i = flags.size() - 1; i >= 0; i--) {
            var flag = flags.get(i);
            var children = flag.path("childFlags");
            if (children.isArray()) {
                removeInternal((ArrayNode) children);
            }
            var parent = flag.path("isParent").asBoolean(false);
            if (parent ? children.isEmpty() : !flag.path("externallyAvailable").asBoolean(false)) {
                flags.remove(i);
            }
        }
    }

    // Every row of the file, as rd-location-ref-api has a row for each of a site's court types, then those services
    // gave. A venue given replaces the file's rows for the same site and court type.
    private Stream<JsonNode> venues() {
        Map<String, JsonNode> configured;
        synchronized (RefData.class) {
            configured = new LinkedHashMap<>();
            VENUES.forEach((key, venue) -> configured.put(key, venue.value()));
        }
        var venues = new ArrayList<JsonNode>();
        var file = read(root.resolve("court-venues.json"));
        if (file != null) {
            file.forEach(venue -> {
                if (!configured.containsKey(venueKey(venue))) {
                    venues.add(venue);
                }
            });
        }
        venues.addAll(configured.values());
        return venues.stream();
    }

    // Keyed by site and court type, so a venue given again replaces the first.
    private static void addVenue(JsonNode venue) {
        VENUES.put(venueKey(venue), configured(venue));
    }

    private static String venueKey(JsonNode venue) {
        return venue.path("epimms_id").asText("") + "/" + venue.path("court_type_id").asText("");
    }

    private static synchronized List<ConfiguredList> configuredLists() {
        return LISTS.values().stream().map(Configured::value).toList();
    }

    private static synchronized JsonNode configuredCaseFlags(String serviceId) {
        var flags = CASE_FLAGS.get(serviceId);
        return flags == null ? null : flags.value();
    }

    private static String listKey(String serviceId, String category) {
        return Objects.requireNonNullElse(optionalServiceId(serviceId), "") + "/"
            + Objects.requireNonNull(category, "category");
    }

    private static String optionalServiceId(String serviceId) {
        return serviceId == null ? null : serviceId(serviceId);
    }

    private static String serviceId(String serviceId) {
        return Objects.requireNonNull(serviceId, "serviceId").trim().toUpperCase(Locale.ROOT);
    }

    // As rd-commondata-api returns them: positions are orders, and children name their parent.
    private static ArrayNode lovRows(String category, String parentCategory, String parentKey,
                                     List<ListValue> values) {
        var rows = MAPPER.createArrayNode();
        for (var i = 0; i < values.size(); i++) {
            var value = values.get(i);
            var row = rows.addObject();
            row.put("category_key", category);
            row.put("key", value.key());
            row.put("value_en", value.valueEn());
            row.put("value_cy", Objects.requireNonNullElse(value.valueCy(), ""));
            row.put("hint_text_en", Objects.requireNonNullElse(value.hintTextEn(), ""));
            row.put("hint_text_cy", Objects.requireNonNullElse(value.hintTextCy(), ""));
            row.put("lov_order", i + 1);
            row.put("parent_category", parentCategory);
            row.put("parent_key", parentKey);
            row.put("active_flag", "Y");
            if (!value.children().isEmpty()) {
                row.set("child_nodes", lovRows(value.childCategory(), category, value.key(), value.children()));
            }
        }
        return rows;
    }

    // As rd-commondata-api returns them, with each flag's path and whether it is a parent.
    private static ArrayNode flagDetails(List<CaseFlag> flags, List<String> path) {
        var details = MAPPER.createArrayNode();
        for (var flag : flags) {
            var json = details.addObject();
            json.put("name", flag.name());
            if (flag.nameCy() != null) {
                json.put("name_cy", flag.nameCy());
            }
            json.put("hearingRelevant", flag.hearingRelevant());
            json.put("flagComment", flag.flagComment());
            json.put("defaultStatus", flag.defaultStatus());
            json.put("externallyAvailable", flag.externallyAvailable());
            json.put("flagCode", flag.flagCode());
            var childPath = new ArrayList<>(path);
            childPath.add(flag.name());
            json.set("childFlags", flagDetails(flag.childFlags(), childPath));
            json.set("Path", MAPPER.valueToTree(path));
            json.put("isParent", CaseFlag.CATEGORY.equals(flag.flagCode()) || !flag.childFlags().isEmpty());
        }
        return details;
    }

    // As rd-location-ref-api returns an open court that is a hearing and case management location. Its court_venue_id
    // is its ePIMMS id, which its rows for other court types share.
    private static ObjectNode venueJson(CourtVenue venue) {
        var json = MAPPER.createObjectNode();
        json.put("court_venue_id", venue.epimmsId());
        json.put("epimms_id", venue.epimmsId());
        json.put("site_name", venue.siteName());
        json.put("court_name", venue.siteName());
        json.put("venue_name", venue.siteName());
        json.put("court_type_id", Objects.requireNonNullElse(venue.courtTypeId(), ""));
        json.put("region_id", Objects.requireNonNullElse(venue.regionId(), ""));
        json.put("region", Objects.requireNonNullElse(venue.region(), ""));
        json.put("court_address", Objects.requireNonNullElse(venue.address(), ""));
        json.put("postcode", Objects.requireNonNullElse(venue.postcode(), ""));
        json.put("court_status", "Open");
        json.put("open_for_public", "Yes");
        json.put("location_type", "Court");
        json.put("is_case_management_location", "Y");
        json.put("is_hearing_location", "Y");
        json.put("is_temporary_location", "N");
        return json;
    }

    private static JsonNode parse(String json, String what) {
        try {
            return MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("Not one JSON value: " + what + " given to cftlib", e);
        }
    }

    private static Predicate<JsonNode> matches(Map<String, String> query, String parameter, String field) {
        var wanted = query.get(parameter);
        return venue -> wanted == null || wanted.isBlank()
            || list(wanted).stream().anyMatch(value -> value.equalsIgnoreCase(venue.path(field).asText("")));
    }

    private static Predicate<JsonNode> locationFilters(Map<String, String> query, String... parameters) {
        return Arrays.stream(parameters)
            .map(parameter -> matches(query, parameter, parameter))
            .reduce(venue -> true, Predicate::and);
    }

    private static List<String> list(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
    }

    private static boolean yes(String value) {
        return value != null && value.trim().equalsIgnoreCase("Y");
    }

    private static JsonNode read(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read reference data from " + file, e);
        }
    }

    private record Row(ObjectNode json, String serviceId) {
    }

    private record Person(String id, String forename, String surname, String email) {
    }

    private record Judge(Person person, String personalCode) {
    }

    private static String text(Row row, String field) {
        return row.json().path(field).asText("");
    }

    private static List<String> names(Person person) {
        return Stream.of(person.forename(), person.surname()).filter(Objects::nonNull).filter(name -> !name.isBlank())
            .toList();
    }

    private static String fullName(Person person) {
        return String.join(" ", names(person));
    }

    private static String initials(Person person) {
        return names(person).stream().map(name -> name.substring(0, 1).toUpperCase(Locale.ROOT))
            .collect(Collectors.joining());
    }

    private static ObjectNode user(Judge judge) {
        var person = judge.person();
        var json = MAPPER.createObjectNode();
        json.put("sidam_id", person.id());
        json.put("object_id", person.id());
        json.put("known_as", person.forename());
        json.put("surname", person.surname());
        json.put("full_name", fullName(person));
        json.put("post_nominals", "");
        json.put("email_id", person.email());
        json.put("personal_code", judge.personalCode());
        json.put("title", "");
        json.put("initials", initials(person));
        json.putNull("retirement_date");
        json.put("active_flag", "Y");
        json.put("deleted_flag", "N");
        json.putArray("appointments");
        json.putArray("authorisations");
        json.putArray("roles");
        return json;
    }

    private static ObjectNode searchResult(Judge judge) {
        var person = judge.person();
        var json = MAPPER.createObjectNode();
        json.put("title", "");
        json.put("knownAs", person.forename());
        json.put("surname", person.surname());
        json.put("fullName", fullName(person));
        json.put("emailId", person.email());
        json.put("idamId", person.id());
        json.put("initials", initials(person));
        json.put("postNominals", "");
        json.put("personalCode", judge.personalCode());
        return json;
    }
}
