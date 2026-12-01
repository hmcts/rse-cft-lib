package uk.gov.hmcts.rse.ccd.lib.api;

/**
 * Configures cftlib before anything starts, for what has to be known as its containers start: ExUI reads its
 * environment, and the Service Bus emulator its topics and subscriptions, only then. {@link CFTLibConfigurer} runs once
 * cftlib is up, which is too late for these, and is where everything else is configured, such as users, definitions
 * and reference data.
 *
 * <p>cftlib finds implementations with {@link java.util.ServiceLoader}, so a service lists its implementation in
 * {@code src/cftlib/resources/META-INF/services/uk.gov.hmcts.rse.ccd.lib.api.CFTLibBootConfigurer}. Spring hasn't
 * started, so an implementation needs a public no-argument constructor and can't be injected with anything.
 */
public interface CFTLibBootConfigurer {
    void configure(CFTLibBoot boot) throws Exception;
}
