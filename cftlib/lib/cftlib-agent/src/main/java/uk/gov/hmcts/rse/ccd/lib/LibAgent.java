package uk.gov.hmcts.rse.ccd.lib;

import java.util.List;

import lombok.SneakyThrows;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLib;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibConfigurer;

// Injected into the classpath of the applications we start
// to supervise the boot process and run any CftLibConfig once complete.
@Aspect
@Configuration
// Scan the rest of the package to pick up the other classes.
@ComponentScan
public class LibAgent {

    private final ObjectProvider<CFTLibConfigurer> configurerProvider;

    @Value("${rse.lib.service_name:unknown}")
    private String serviceName;

    @Value("${rse.lib.dump_definitions:false}")
    private boolean dumpDefinitions;

    // We use a provider for lazy loading to avoid circular bean dependencies
    // since we also have an aspect that blocks database use.
    @Autowired
    public LibAgent(ObjectProvider<CFTLibConfigurer> configurerProvider) {
        this.configurerProvider = configurerProvider;
    }

    // Block any database access until ready for use.
    @Before("execution(* javax.sql.DataSource.*(..))")
    public void waitForDB() {
        ControlPlane.waitForDB();
    }

    // Block any use of ElasticSearch until ready for use.
    @Before("execution(* uk.gov.hmcts.ccd.definition.store.elastic.client.*.*(..))")
    public void waitForES() {
        ControlPlane.waitForES();
    }

    @SneakyThrows
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        // If this application defines any cftlib configs then execute them once fully booted up.
        ControlPlane.appReady(serviceName);
        List<CFTLibConfigurer> configurers = configurerProvider.orderedStream().toList();
        if (!configurers.isEmpty()) {
            var api = ControlPlane.getApi();
            ControlPlane.configure(serviceName, () -> configurers.forEach(configurer -> configure(configurer, api)));
        } else {
            // After a devtools restart without the configurers it had, what they gave is forgotten all the same.
            ControlPlane.configure(serviceName, () -> { });
        }
        if (!configurers.isEmpty() && dumpDefinitions) {
            ControlPlane.getApi().dumpDefinitionSnapshots();
            // This is a one off build-time operation to capture static definition snapshots.
            ControlPlane.shutdown(0);
        }
    }

    @SneakyThrows
    private static void configure(CFTLibConfigurer configurer, CFTLib api) {
        configurer.configure(api);
    }
}
