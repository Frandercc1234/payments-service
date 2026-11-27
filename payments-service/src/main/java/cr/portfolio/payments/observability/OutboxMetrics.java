package cr.portfolio.payments.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cuánto trabajo tiene el relay por delante. Si estos valores crecen sin bajar, el relay está caído o el broker
 * no acepta mensajes, aunque la API siga respondiendo bien: es la alerta que el outbox necesita.
 *
 * <p>Los gauges se calculan solo cuando Prometheus los lee (cada pocos segundos), y las dos consultas usan el índice
 * parcial de filas pendientes, que se mantiene pequeño.
 */
@Configuration
public class OutboxMetrics {

    public OutboxMetrics(MeterRegistry registry, JdbcTemplate jdbc) {
        Gauge.builder("outbox.events.pending", jdbc,
                        j -> j.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Long.class))
                .description("Eventos del outbox que el relay todavía no publicó")
                .register(registry);
        Gauge.builder("outbox.oldest.pending.age", jdbc, OutboxMetrics::oldestPendingAgeSeconds)
                .description("Antigüedad del evento pendiente más viejo (0 si no hay pendientes)")
                .baseUnit("seconds")
                .register(registry);
    }

    private static double oldestPendingAgeSeconds(JdbcTemplate jdbc) {
        Double age = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (now() - min(created_at)))
                FROM outbox_events WHERE published_at IS NULL
                """, Double.class);
        return age == null ? 0 : age;
    }
}
