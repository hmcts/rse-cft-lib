package uk.gov.hmcts.rse.ccd.lib;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers ExUI's postcode lookup, which it sends to the data store as its CCD component API, with addresses at the
 * postcode asked for. Services check the postcode they are given, for example to decide whether a property is near a
 * border, so a fixed postcode would send every journey down the same path.
 */
@RestController
@ConditionalOnProperty(name = "idam.s2s-auth.microservice", havingValue = "ccd_data")
class AddressLookupStub {

    static final int ADDRESSES = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectNode TEMPLATE = readTemplate();

    // ExUI asks for /addresses/, with the slash, which Spring no longer matches to /addresses.
    @GetMapping(value = {"/addresses", "/addresses/"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode addresses(@RequestParam(name = "postcode", defaultValue = "SW11 1PD") String postcode) {
        return lookup(postcode);
    }

    static ObjectNode lookup(String requested) {
        var postcode = format(requested);
        var response = TEMPLATE.deepCopy();
        var example = (ObjectNode) response.withArray("results").get(0).get("DPA");
        ArrayNode results = MAPPER.createArrayNode();
        IntStream.rangeClosed(1, ADDRESSES).forEach(number -> {
            var dpa = example.deepCopy();
            dpa.put("UPRN", String.valueOf(12101280 + number));
            dpa.put("UDPRN", String.valueOf(2392689 + number));
            dpa.put("BUILDING_NUMBER", number);
            dpa.put("POSTCODE", postcode);
            dpa.put("ADDRESS", number + ", RSE Way, LONDON, " + postcode);
            results.add(MAPPER.createObjectNode().set("DPA", dpa));
        });
        response.set("results", results);
        var header = (ObjectNode) response.get("header");
        header.put("uri", "https://api.ordnancesurvey.co.uk/places/v1/addresses/postcode?postcode=" + postcode);
        header.put("query", "postcode=" + postcode);
        header.put("totalresults", ADDRESSES);
        return response;
    }

    /** Upper case, with the space a UK postcode has before its last three characters. */
    static String format(String postcode) {
        var compact = postcode.replaceAll("\\s", "").toUpperCase(Locale.UK);
        return compact.length() > 3
            ? compact.substring(0, compact.length() - 3) + " " + compact.substring(compact.length() - 3)
            : compact;
    }

    private static ObjectNode readTemplate() {
        try (InputStream template = AddressLookupStub.class.getResourceAsStream("/static/addresses")) {
            return (ObjectNode) MAPPER.readTree(template);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
