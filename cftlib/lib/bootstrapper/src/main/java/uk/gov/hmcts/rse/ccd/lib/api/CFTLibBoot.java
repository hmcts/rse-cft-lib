package uk.gov.hmcts.rse.ccd.lib.api;

/**
 * What a {@link CFTLibBootConfigurer} can configure before cftlib starts.
 *
 * <p>The reference data is served by the refData feature's stand-ins for rd-commondata-api and rd-location-ref-api,
 * alongside any under RSE_LIB_REFDATA_DIR. The {@code json} variants take a response saved from the real API as it
 * is, so data copied from AAT, or from a repo of stubs the service shares with its other environments, needs no
 * rewriting.
 */
public interface CFTLibBoot {

    /**
     * With the refData feature, a list of values, such as HearingType, in the order ExUI shows it. Replaces any list
     * of the category this configurer gave the service before.
     *
     * @param serviceId the HMCTS service id, such as AAA7, or null for the list every service without its own gets
     */
    void setListOfValues(String serviceId, String category, ListValue... values);

    /**
     * With the refData feature, a list of values as rd-commondata-api's GET
     * /refdata/commondata/lov/categories/{category} returns it: {@code {"list_of_values": [...]}}, or the array.
     */
    void setListOfValues(String serviceId, String category, String json);

    /**
     * With the refData feature, a service's case flags, which ExUI offers when a flag is raised and HMC sends with a
     * hearing request. Replaces any the service had.
     */
    void setCaseFlags(String serviceId, CaseFlag... flags);

    /**
     * With the refData feature, a service's case flags as rd-commondata-api's GET
     * /refdata/commondata/caseflags/service-id={id} returns them: {@code {"flags": [{"FlagDetails": [...]}]}}.
     */
    void setCaseFlags(String serviceId, String json);

    /**
     * With the refData feature, court venues, which ExUI's hearing journeys and case management location searches
     * offer. A venue with the same ePIMMS id as one added before replaces it.
     */
    void addCourtVenues(CourtVenue... venues);

    /**
     * With the refData feature, court venues as rd-location-ref-api's GET /refdata/location/court-venues returns them:
     * a JSON array.
     */
    void addCourtVenues(String json);

    /**
     * With the hmc feature, a service that requests hearings: ExUI's hearings tab calls its hearings component, and
     * the Service Bus emulator gets the subscription it reads HMC's hearing updates from.
     */
    void addHearingsService(HearingsService service);

    /**
     * With the hmc feature, whether the HMI stand-in answers each hearing request itself, as List Assist would,
     * rather than waiting for a test or someone on the runtime's /hmi page to. RSE_LIB_HMI_AUTO_RESPOND=true turns it
     * on too, and the /hmi page can change it while cftlib runs.
     */
    void setHmiAutoRespond(boolean enabled);
}
