package uk.gov.hmcts.rse.ccd.lib;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import lombok.SneakyThrows;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLib;

public class ControlPlane {
    private static final CountDownLatch DB_READY = new CountDownLatch(1);
    private static final CountDownLatch ES_READY = new CountDownLatch(1);
    private static final CountDownLatch AUTH_READY = new CountDownLatch(1);
    // Ready straight away unless the servicebus feature is on.
    private static final CountDownLatch SERVICEBUS_READY = new CountDownLatch(1);
    // Used to wait for all services to be ready; LibRunner sets the count to the apps it launches.
    private static volatile CountDownLatch APPS_READY = new CountDownLatch(Project.values().length);
    // Wait for the API to be provided from the runtime
    private static final CountDownLatch API_READY = new CountDownLatch(1);
    private static volatile Throwable INIT_EXCEPTION;
    private static volatile CFTLib api;
    // The application whose CFTLibConfigurers are running on this thread, which what they configure belongs to.
    private static final ThreadLocal<String> CONFIGURING = new ThreadLocal<>();
    // Every application whose configurers are running, for what they configure from threads of their own.
    private static final List<String> CONFIGURING_APPS = new CopyOnWriteArrayList<>();
    // Told when an application's configurers run, so what they configured last time can be forgotten.
    private static final List<Consumer<String>> CONFIGURING_LISTENERS = new CopyOnWriteArrayList<>();

    @SneakyThrows
    public static void waitForDB() {
        DB_READY.await();
        if (INIT_EXCEPTION != null) {
            throw INIT_EXCEPTION;
        }
    }

    @SneakyThrows
    public static void waitForES() {
        ES_READY.await();
        if (INIT_EXCEPTION != null) {
            throw INIT_EXCEPTION;
        }
    }

    @SneakyThrows
    public static void waitForServiceBus() {
        SERVICEBUS_READY.await();
        if (INIT_EXCEPTION != null) {
            throw INIT_EXCEPTION;
        }
    }

    public static void setServiceBusReady() {
        SERVICEBUS_READY.countDown();
    }

    public static void setDBReady() {
        DB_READY.countDown();
    }

    public static void setESReady() {
        ES_READY.countDown();
    }

    public static void setDBError(Throwable t) {
        INIT_EXCEPTION = t;
        DB_READY.countDown();
    }

    public static void setESError(Throwable t) {
        INIT_EXCEPTION = t;
        ES_READY.countDown();
    }

    private static volatile boolean booted;

    @SneakyThrows
    public static synchronized void waitForBoot() {
        APPS_READY.await();
        // Services and tests that use Service Bus may send as soon as cftlib reports it is up.
        waitForServiceBus();
        if (!booted) {
            // One-off global search index creation
            API_READY.await();
            api.createGlobalSearchIndex();
            booted = true;
        }
    }

    @SneakyThrows
    public static void waitForAuthServer() {
        AUTH_READY.await();
    }

    // The number of applications LibRunner launches, which depends on the optional features a build turns on.
    public static void expectApps(int count) {
        APPS_READY = new CountDownLatch(count);
    }

    // Signal that an application has booted.
    public static void appReady(String name) {
        APPS_READY.countDown();
        var c = APPS_READY.getCount();
        System.out.println("**** Cftlib application " + name + " is ready **** " + c + " remaining");
    }

    @SneakyThrows
    public static CFTLib getApi() {
        waitForBoot();
        return api;
    }

    /**
     * Run an application's CFTLibConfigurers. A devtools restart runs them again, so what they configured the last
     * time is forgotten first, leaving only what they configure now.
     */
    public static void configure(String app, Runnable configurers) {
        CONFIGURING_LISTENERS.forEach(listener -> listener.accept(app));
        CONFIGURING.set(app);
        CONFIGURING_APPS.add(app);
        try {
            configurers.run();
        } finally {
            CONFIGURING_APPS.remove(app);
            CONFIGURING.remove();
        }
    }

    /**
     * The application whose CFTLibConfigurers are running on this thread. On another thread, such as one a configurer
     * starts, it is the application whose configurers are running if only one's are. Otherwise null, as in a test.
     */
    public static String configuringApp() {
        var app = CONFIGURING.get();
        if (app != null) {
            return app;
        }
        var apps = List.copyOf(CONFIGURING_APPS);
        return apps.size() == 1 ? apps.get(0) : null;
    }

    /**
     * Be told the name of each application before its CFTLibConfigurers run.
     */
    public static void onConfigure(Consumer<String> listener) {
        CONFIGURING_LISTENERS.add(listener);
    }

    public static void setApi(CFTLib api) {
        ControlPlane.api = api;
        API_READY.countDown();
    }

    public static void setAuthReady() {
        AUTH_READY.countDown();
    }

    public static String getEnvVar(String var, Object defaultIfNull) {
        var v = System.getenv(var);
        return v == null
            ? defaultIfNull.toString()
            : v;
    }

    private static volatile Runnable shutdownTask = () -> {
    };

    private static final Set<Object> CLOSING_APPS = new HashSet<>();

    /**
     * Keeps the dependencies up as the JVM exits until the returned action runs, which an application's own shutdown
     * hook does once it has closed. The JVM runs its shutdown hooks all at once, and an application still closing when
     * its database stops waits out its connection pool's timeout.
     */
    public static Runnable holdDependenciesUntilClosed() {
        var token = new Object();
        synchronized (CLOSING_APPS) {
            CLOSING_APPS.add(token);
        }
        return () -> {
            synchronized (CLOSING_APPS) {
                CLOSING_APPS.remove(token);
                CLOSING_APPS.notifyAll();
            }
        };
    }

    /**
     * Waits for every application holding the dependencies to close, for at most the given time, since one whose
     * shutdown hook never runs would otherwise keep the JVM from exiting. Returns whether they all closed.
     */
    public static boolean awaitAppsClosed(Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        synchronized (CLOSING_APPS) {
            while (!CLOSING_APPS.isEmpty()) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(CLOSING_APPS, remaining);
            }
            return true;
        }
    }

    /**
     * Registers work to run before the JVM is halted, for dependencies cftlib started outside it:
     * halting runs no shutdown hooks, and this is the ordinary way a cftlib boot ends.
     */
    public static void setShutdownTask(Runnable task) {
        shutdownTask = task;
    }

    /**
     * Halts the JVM, having shut down the dependencies cftlib started outside it. Halting is how a
     * cftlib run ends, deliberately on the build-time paths and via {@link #failFast} on an error,
     * and it runs no shutdown hooks.
     */
    public static void shutdown(int status) {
        try {
            shutdownTask.run();
        } catch (Throwable t) {
            t.printStackTrace();
        }
        Runtime.getRuntime().halt(status);
    }

    // Immediately terminate upon an unhandled error that has caused a service to terminate.
    // This will ensure the JVM terminates even if we've started other threads.
    public static final Thread.UncaughtExceptionHandler failFast = (thread, exception) -> {
        exception.printStackTrace();
        try {
            shutdownTask.run();
        } catch (Throwable t) {
            t.printStackTrace();
        }
        System.out.println("*** Cftlib thread " + thread.getName() + " terminated with an unhandled exception ***");
        System.out.println("Logs are available in build/cftlib/logs");
        System.out.println("For further support visit https://moj.enterprise.slack.com/archives/C033F1GDD6Z");
        Runtime.getRuntime().halt(-1);
    };
}
