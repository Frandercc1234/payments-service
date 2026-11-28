package cr.portfolio.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import cr.portfolio.notifications.messaging.PaymentEvent;
import cr.portfolio.notifications.service.NotificationService;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/**
 * Una notificación nueva se guarda con INSERT directo, sin un SELECT previo por id. El id se asigna en el código, así
 * que sin {@code Persistable} Spring Data llama a {@code merge()} y consulta la fila antes de insertarla.
 * El {@link StatementInspector} de Hibernate registra cada sentencia SQL que sale.
 *
 * <p>Se llama al servicio directamente, no por RabbitMQ: los contextos de Spring que otras clases de prueba dejaron en
 * caché siguen escuchando la misma cola, y el mensaje podía consumirlo un contexto sin este inspector.
 */
@TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "cr.portfolio.notifications.InsertWithoutSelectIntegrationTest$RecordingInspector")
class InsertWithoutSelectIntegrationTest extends AbstractIntegrationTest {

    public static class RecordingInspector implements StatementInspector {
        static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

        @Override
        public String inspect(String sql) {
            STATEMENTS.add(sql.toLowerCase(Locale.ROOT));
            return sql;
        }
    }

    @Autowired NotificationService notifications;

    @Test
    void aNewNotificationIsInsertedWithoutSelectingItFirst() {
        var event = new PaymentEvent(UUID.randomUUID(), 1, "payment.created", Instant.now(),
                new PaymentEvent.Payment(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1_000, "CRC", "PENDING"));
        RecordingInspector.STATEMENTS.clear();

        notifications.process(UUID.randomUUID().toString(), event);

        var statements = List.copyOf(RecordingInspector.STATEMENTS);
        assertThat(statements).anyMatch(s -> s.startsWith("insert into notifications"));
        assertThat(statements)
                .as("SELECT de notifications antes de insertar (merge en lugar de persist)")
                .noneMatch(s -> s.startsWith("select") && s.contains(" from notifications "));
    }
}
