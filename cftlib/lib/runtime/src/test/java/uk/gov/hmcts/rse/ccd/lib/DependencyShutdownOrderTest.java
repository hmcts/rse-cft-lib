package uk.gov.hmcts.rse.ccd.lib;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DependencyShutdownOrderTest {

    @Test
    void dependenciesStopOnlyOnceEveryHoldingAppHasClosed() throws Exception {
        var first = ControlPlane.holdDependenciesUntilClosed();
        var second = ControlPlane.holdDependenciesUntilClosed();
        var stopped = new CountDownLatch(1);
        var stopper = new Thread(() -> DependencyBoot.stopAfterApps(new DependencyProvider() {
            @Override
            public void start() {
            }

            @Override
            public void stop() {
                stopped.countDown();
            }
        }));
        stopper.start();
        try {
            first.run();
            assertThat(stopped.await(300, TimeUnit.MILLISECONDS)).isFalse();

            second.run();
            assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            first.run();
            second.run();
            stopper.join(TimeUnit.SECONDS.toMillis(10));
        }
    }

    @Test
    void waitingGivesUpOnAnAppThatNeverCloses() throws Exception {
        var release = ControlPlane.holdDependenciesUntilClosed();
        try {
            assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isFalse();
        } finally {
            release.run();
        }
        assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isTrue();
    }

    @Test
    void releasingTwiceReleasesOnlyThatApp() throws Exception {
        var once = ControlPlane.holdDependenciesUntilClosed();
        var other = ControlPlane.holdDependenciesUntilClosed();
        try {
            once.run();
            once.run();
            assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isFalse();
        } finally {
            other.run();
        }
        assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isTrue();
    }

    @Test
    void nothingHoldingStopsStraightAway() {
        var stopped = new AtomicBoolean();
        DependencyBoot.stopAfterApps(new DependencyProvider() {
            @Override
            public void start() {
            }

            @Override
            public void stop() {
                stopped.set(true);
            }
        });
        assertThat(stopped).isTrue();
    }
}
