package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibConfigurer;

class LibAgentShutdownTest {

    // One test, since a hold is only released by Spring's shutdown hook as this JVM exits.
    @Test
    void holdsTheDependenciesOnceReadyUnlessSpringRunsNoShutdownHook() throws Exception {
        agent(false).onReady();
        assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isTrue();

        agent(true).onReady();
        assertThat(ControlPlane.awaitAppsClosed(Duration.ofMillis(100))).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static LibAgent agent(boolean registerShutdownHook) {
        ObjectProvider<CFTLibConfigurer> configurers = mock(ObjectProvider.class);
        when(configurers.orderedStream()).thenReturn(Stream.empty());
        var agent = new LibAgent(configurers);
        ReflectionTestUtils.setField(agent, "serviceName", "test");
        ReflectionTestUtils.setField(agent, "registerShutdownHook", registerShutdownHook);
        return agent;
    }
}
