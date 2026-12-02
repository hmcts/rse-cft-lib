package uk.gov.hmcts.rse.ccd.lib.api;

/**
 * A court venue, as rd-location-ref-api keeps it, for {@link CFTLib#addCourtVenues(CourtVenue...)}. It is open, a
 * hearing location and a case management location, and its court_venue_id is its ePIMMS id. A site with several court
 * types is a venue for each.
 *
 * @param epimmsId    the venue's ePIMMS id, which cases and hearing requests name it by
 * @param siteName    the venue's name, which ExUI shows
 * @param courtTypeId the court type, such as 10 for the County Court
 * @param regionId    the region's id, which work allocation reads
 * @param region      the region's name
 * @param address     the venue's address, which ExUI's venue search matches
 * @param postcode    the venue's postcode, which ExUI's venue search matches too
 */
public record CourtVenue(String epimmsId, String siteName, String courtTypeId, String regionId, String region,
                         String address, String postcode) {

    public static CourtVenue of(String epimmsId, String siteName, String courtTypeId) {
        return new CourtVenue(epimmsId, siteName, courtTypeId, null, null, null, null);
    }

    public CourtVenue inRegion(String id, String name) {
        return new CourtVenue(epimmsId, siteName, courtTypeId, id, name, address, postcode);
    }

    public CourtVenue at(String venueAddress, String venuePostcode) {
        return new CourtVenue(epimmsId, siteName, courtTypeId, regionId, region, venueAddress, venuePostcode);
    }
}
