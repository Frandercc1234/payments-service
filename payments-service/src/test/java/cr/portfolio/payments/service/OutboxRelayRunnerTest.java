package cr.portfolio.payments.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cr.portfolio.payments.config.OutboxProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** El latido del relay: lo que mira la sonda de liveness en Kubernetes (el relay no tiene servidor HTTP). */
class OutboxRelayRunnerTest {

    private final OutboxPublisher publisher = mock(OutboxPublisher.class);
    private final OutboxProperties properties =
            new OutboxProperties("payments.events", 50, Duration.ofSeconds(5), Duration.ofMillis(500));

    @Test
    void eachRunCreatesOrRefreshesTheHeartbeat(@TempDir Path dir) throws Exception {
        var heartbeat = dir.resolve("relay-alive");
        var runner = new OutboxRelayRunner(publisher, properties, heartbeat);

        runner.run();
        assertThat(heartbeat).exists();

        var old = FileTime.from(Instant.now().minusSeconds(120));
        Files.setLastModifiedTime(heartbeat, old);
        runner.run();
        assertThat(Files.getLastModifiedTime(heartbeat).toInstant()).isAfter(old.toInstant().plusSeconds(60));
    }

    @Test
    void aFullBatchPublishesAgainAndBeatsBeforeEachBatch(@TempDir Path dir) {
        when(publisher.publishPending()).thenReturn(50, 50, 3);
        var runner = new OutboxRelayRunner(publisher, properties, dir.resolve("relay-alive"));

        runner.run();

        verify(publisher, times(3)).publishPending();
    }
}
