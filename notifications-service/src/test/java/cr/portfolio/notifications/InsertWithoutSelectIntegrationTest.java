package cr.portfolio.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessagePropertiesBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Una notificación nueva se guarda con INSERT directo, sin un SELECT previo por id. El id se asigna en el código, así
 * que sin {@code Persistable} Spring Data llama a {@code merge()} y consulta la fila antes de insertarla.
 * El {@link StatementInspector} de Hibernate registra cada sentencia SQL que sale.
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

    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcTemplate jdbc;
    @Value("${app.events.exchange}") String exchange;

    @Test
    void aNewNotificationIsInsertedWithoutSelectingItFirst() {
        var paymentId = UUID.randomUUID();
        RecordingInspector.STATEMENTS.clear();

        var body = """
                {"eventId":"%s","version":1,"type":"payment.created","occurredAt":"2026-11-19T12:00:00Z",
                 "payment":{"id":"%s","sourceAccountId":"%s","destinationAccountId":"%s","amount":1000,
                            "currency":"CRC","status":"PENDING"}}""".formatted(UUID.randomUUID(), paymentId,
                UUID.randomUUID(), UUID.randomUUID());
        var props = MessagePropertiesBuilder.newInstance().setMessageId(UUID.randomUUID().toString())
                .setContentType("application/json").build();
        rabbit.send(exchange, "payment.created", new Message(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), props));

        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE payment_id = ?", Integer.class, paymentId) == 1);
        var statements = List.copyOf(RecordingInspector.STATEMENTS);
        assertThat(statements).anyMatch(s -> s.startsWith("insert into notifications"));
        assertThat(statements)
                .as("SELECT de notifications antes de insertar (merge en lugar de persist)")
                .noneMatch(s -> s.startsWith("select") && s.contains(" from notifications "));
    }
}
