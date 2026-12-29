package uk.gov.hmcts.rse.ccd.lib;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import lombok.SneakyThrows;
import org.awaitility.Awaitility;

/**
 * Starts cftlib's dependencies and opens the control plane gates as they become ready.
 */
public class DependencyBoot {

    /** Longer than the applications take to close, since this only runs out for one whose shutdown hook never runs. */
    static final Duration APPS_CLOSE_WAIT = Duration.ofSeconds(60);

    private final Readiness readiness = new Readiness();
    // Counted down once the provider has started the dependencies, so a probe can't reach a container it replaces.
    private final CountDownLatch started = new CountDownLatch(1);

    public void startBoot() {
        try {
            var provider = provider();
            // Halting runs no shutdown hooks, and failing fast on an unhandled error is the
            // ordinary way a boot ends, so teardown is registered with the control plane too.
            ControlPlane.setShutdownTask(provider::stop);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> stopAfterApps(provider), "cftlib-stop-dependencies"));

            // Before monitoring starts: a clean boot stops the database from the last boot and
            // deletes its data directory, and a probe that reached the old server in between
            // would create the databases in it and open the gates for good.
            provider.prepare();
            // Start our monitoring of the dependencies before we start them, since starting
            // can take a few seconds and we don't want to block boot if they are already running.
            var api = new CFTLibApiImpl();
            ControlPlane.setApi(api);
            createSystemUsers(api);
            // Both modes run the hmc feature's services in this JVM, and they read the file from disk.
            Hearings.writeRoomAttributes(System.getenv());
            WorkAllocation.startWhenBooted(api);
            Hearings.startWhenBooted(api);
            var recreatingContainers = provider instanceof ComposeRunner
                && (null != System.getenv("CI") || null != System.getenv("RSE_LIB_CLEAN_BOOT"));
            if (recreatingContainers) {
                // On CNP jenkins it is possible for daemonised containers to be left running
                // in between builds.
                // If we're running in CI we therefore re-create any existing containers
                // and cannot start monitoring them until after this restart.
                provider.start();
                started.countDown();
                monitor();
            } else {
                // Otherwise boot as fast as possible by immediately checking to
                // see if our dependencies are already up.
                monitor();
                provider.start();
                started.countDown();
            }
        } catch (Throwable e) {
            // A dependency that cannot start is fatal, and the control plane gates cannot carry
            // that: they may already be open, and a failure in any dependency would be reported
            // as a database or search error whatever it actually was.
            ControlPlane.failFast.uncaughtException(Thread.currentThread(), e);
        }
    }

    static void stopAfterApps(DependencyProvider provider) {
        try {
            if (!ControlPlane.awaitAppsClosed(APPS_CLOSE_WAIT)) {
                System.out.println("**** Cftlib is stopping its dependencies before every application has closed, "
                    + "having waited " + APPS_CLOSE_WAIT.toSeconds() + " seconds for them");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        provider.stop();
    }

    private DependencyProvider provider() {
        return switch (CftlibConfig.dependencyMode()) {
            case DOCKER -> dockerProvider();
            case PROCESS -> processProvider();
        };
    }

    private DependencyProvider processProvider() {
        requireServiceBusSupport(System.getenv());
        return new ProcessProvider();
    }

    /**
     * The Service Bus emulator, which the hmc feature brings, is only available as a container, so process mode
     * needs one that something else started.
     */
    static void requireServiceBusSupport(Map<String, String> env) {
        if (Readiness.composeProfiles(env).contains("servicebus")
            && CftlibConfig.serviceBusMode(env) != CftlibConfig.ServiceBusMode.EXTERNAL) {
            throw new IllegalStateException("The Service Bus emulator, which the servicebus and hmc features use, "
                + "only runs as a container, so cftlib cannot start it with RSE_LIB_DEPENDENCY_MODE=process. Use "
                + "RSE_LIB_DEPENDENCY_MODE=docker, or run the emulator yourself and set "
                + "RSE_LIB_SERVICEBUS=external.");
        }
    }

    /**
     * With local auth, create the IDAM users the services act as themselves, once the IDAM simulator is up.
     */
    private void createSystemUsers(CFTLibApiImpl api) {
        if (!CftlibConfig.localAuth() || !Features.enabled("localServices")) {
            return;
        }
        var thread = new Thread(() -> {
            ControlPlane.waitForAuthServer();
            // Data store looks up the roles of the user a case is created by. LibRunner sets a default unless the
            // build sets one in the environment.
            var dataStoreUser = System.getProperty("IDAM_DATA_STORE_SYSTEM_USER_USERNAME",
                System.getenv("IDAM_DATA_STORE_SYSTEM_USER_USERNAME"));
            if (dataStoreUser != null) {
                // A simulator container left by an older cftlib can answer the readiness check and then be removed
                // as compose's orphan, so retry until the simulator in this JVM answers.
                Awaitility.await()
                    .pollInterval(Duration.ofSeconds(1))
                    .ignoreExceptions()
                    .timeout(2, TimeUnit.MINUTES)
                    .until(() -> {
                        api.createIdamUser(dataStoreUser, "caseworker");
                        return true;
                    });
            }
        });
        thread.setName("cftlib system users");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler(ControlPlane.failFast);
        thread.start();
    }

    /**
     * Compose starts the containers whatever the individual dependencies are set to, and other
     * parts of the boot do honour those settings, so a value compose cannot deliver has to be
     * rejected rather than half applied.
     */
    private DependencyProvider dockerProvider() {
        // The container creates the postgres superuser and no other, as initdb does for the
        // embedded database, and every connection would fail for a role that does not exist.
        // Nothing read the variable before dependency modes existed, so this is worth saying
        // rather than leaving to the readiness timeout.
        if (!"postgres".equals(CftlibConfig.dbUsername())) {
            throw new IllegalStateException("RSE_LIB_DB_USERNAME=" + CftlibConfig.dbUsername()
                + " cannot be used with the database container, which only has the postgres "
                + "superuser. Leave the username unset, or reach a database that has that role "
                + "with RSE_LIB_DEPENDENCY_MODE=process and RSE_LIB_DB=external.");
        }
        requireDocker("RSE_LIB_DB", CftlibConfig.dbMode(), CftlibConfig.DbMode.DOCKER);
        requireDocker("RSE_LIB_ES", CftlibConfig.esMode(), CftlibConfig.EsMode.DOCKER);
        // Compose may leave the emulator to the build, but an unknown value should not pass unnoticed.
        CftlibConfig.serviceBusMode();
        // XUI can be turned off in docker mode, since its containers sit behind a compose profile.
        if (CftlibConfig.xuiMode() == CftlibConfig.XuiMode.PROCESS) {
            throw unsupported("RSE_LIB_XUI", "process");
        }
        if (CftlibConfig.xuiManageOrgMode() == CftlibConfig.XuiMode.PROCESS) {
            throw unsupported("RSE_LIB_XUI_MO", "process");
        }
        return new ComposeRunner();
    }

    private <T extends Enum<T>> void requireDocker(String var, T configured, T docker) {
        if (configured != docker) {
            throw unsupported(var, configured.name().toLowerCase());
        }
    }

    private IllegalStateException unsupported(String var, String value) {
        return new IllegalStateException(var + "=" + value + " cannot be combined with "
            + "RSE_LIB_DEPENDENCY_MODE=docker, which runs every dependency as a container. Set "
            + "RSE_LIB_DEPENDENCY_MODE=process to choose dependencies individually.");
    }

    /**
     * Monitors on its own thread, which fails the boot if a wait expires: nothing else would
     * notice, and the services would then wait on a gate that is never going to open.
     */
    private void monitor() {
        var t = new Thread(this::monitorStartingServices, "cftlib-readiness");
        t.setUncaughtExceptionHandler(ControlPlane.failFast);
        t.start();
    }

    @SneakyThrows
    private void monitorStartingServices() {
        Awaitility.await()
            .pollInSameThread()
            .pollInterval(Duration.ofMillis(100))
            .pollDelay(Duration.ZERO)
            .ignoreExceptions()
            .timeout(10, TimeUnit.MINUTES)
            .until(readiness::authReady);

        ControlPlane.setAuthReady();

        Awaitility.await()
            .pollInSameThread()
            .pollInterval(Duration.ofMillis(100))
            .pollDelay(Duration.ZERO)
            .ignoreExceptions()
            .timeout(10, TimeUnit.MINUTES)
            .until(readiness::dbReady);

        ControlPlane.setDBReady();

        // Wait for elasticsearch
        Awaitility.await()
            .pollInSameThread()
            .pollInterval(Duration.ofMillis(250))
            .pollDelay(Duration.ZERO)
            .ignoreExceptions()
            .timeout(10, TimeUnit.MINUTES)
            .until(readiness::esReady);

        ControlPlane.setESReady();

        if (ServiceBusConfig.enabled(System.getenv())) {
            // Compose recreates the emulator on every boot, as it mounts its config from a new directory each time,
            // and the one it replaces would pass the check. A message sent to that one is lost.
            started.await();
            // The emulator waits for its SQL Server before it opens, which takes a minute or two on first boot.
            Awaitility.await()
                .pollInSameThread()
                .pollInterval(Duration.ofSeconds(1))
                .pollDelay(Duration.ZERO)
                .ignoreExceptions()
                .timeout(10, TimeUnit.MINUTES)
                .until(readiness::serviceBusReady);
        }
        ControlPlane.setServiceBusReady();
    }
}
