package cr.portfolio.payments.service;

import cr.portfolio.payments.config.OutboxProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Ejecuta el relay periódicamente. Solo existe cuando {@code app.outbox.relay.enabled=true} (perfil
 * {@code relay}): la API nunca publica, para que su camino de petición no dependa del broker.
 *
 * <p>Latido: antes de cada lote toca un archivo ({@code app.outbox.relay.heartbeat-file}). El relay no tiene servidor
 * HTTP, así que en Kubernetes la sonda de liveness mira la antigüedad de ese archivo: si el ciclo de publicación se
 * colgó (y no solo si murió el proceso), el archivo deja de actualizarse y el pod se reinicia.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.outbox.relay.enabled", havingValue = "true")
public class OutboxRelayRunner {

    private final OutboxPublisher publisher;
    private final OutboxProperties properties;
    private final Path heartbeat;

    public OutboxRelayRunner(OutboxPublisher publisher, OutboxProperties properties,
            @Value("${app.outbox.relay.heartbeat-file:/tmp/relay-alive}") Path heartbeat) {
        this.publisher = publisher;
        this.properties = properties;
        this.heartbeat = heartbeat;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval:500ms}")
    public void run() {
        int published;
        do {
            beat();
            published = publisher.publishPending();
        } while (published >= properties.batchSize());   // lote lleno: probablemente hay más esperando
    }

    void beat() {
        try {
            if (Files.notExists(heartbeat)) {
                Files.createFile(heartbeat);
            }
            Files.setLastModifiedTime(heartbeat, FileTime.from(Instant.now()));
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo actualizar el latido del relay: " + heartbeat, e);
        }
    }
}
