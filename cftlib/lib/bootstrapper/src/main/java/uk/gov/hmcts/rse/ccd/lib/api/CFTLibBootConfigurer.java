package uk.gov.hmcts.rse.ccd.lib.api;

/**
 * Configures cftlib before anything starts: what has to be known as containers and services boot, such as ExUI's
 * environment and the Service Bus emulator's subscriptions, and the reference data the refData feature serves.
 * {@link CFTLibConfigurer}, by contrast, runs once the services are up, to create users and import definitions.
 *
 * <p>cftlib finds implementations with {@link java.util.ServiceLoader}, so a service lists its implementation in
 * {@code src/cftlib/resources/META-INF/services/uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer}. Spring hasn't
 * started, so an implementation needs a public no-argument constructor and can't be injected with anything.
 */
public interface CFTLibBootConfigurer {
    void configure(CFTLibBoot boot) throws Exception;
}
