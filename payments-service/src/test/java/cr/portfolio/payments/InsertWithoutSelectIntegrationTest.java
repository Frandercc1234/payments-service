package cr.portfolio.payments;

import static org.assertj.core.api.Assertions.assertThat;

import cr.portfolio.payments.domain.Account;
import cr.portfolio.payments.domain.Currency;
import cr.portfolio.payments.repository.AccountRepository;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

/**
 * Un pago nuevo se guarda con INSERT directo, sin un SELECT previo de la misma fila.
 *
 * <p>Las entidades tienen el id asignado en el código ({@code UUID.randomUUID()}), no generado por la base. Con eso,
 * {@code repository.save()} de Spring Data no sabe si la entidad es nueva (el id nunca es null) y llama a
 * {@code merge()}, que primero hace un SELECT por id para ver si existe. Es una ida y vuelta a la base de más por
 * cada fila: en un pago, una para el pago, dos para los asientos del libro mayor y una para el outbox.
 *
 * <p>Un {@link StatementInspector} de Hibernate ve cada sentencia SQL antes de mandarla. Se registran solo las del
 * hilo de la petición HTTP (el relay del outbox corre en otro hilo y sí consulta {@code outbox_events}).
 */
@TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "cr.portfolio.payments.InsertWithoutSelectIntegrationTest$RecordingInspector")
class InsertWithoutSelectIntegrationTest extends AbstractIntegrationTest {

    public static class RecordingInspector implements StatementInspector {
        static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

        @Override
        public String inspect(String sql) {
            if (Thread.currentThread().getName().startsWith("http-nio")) {
                STATEMENTS.add(sql.toLowerCase(Locale.ROOT));
            }
            return sql;
        }
    }

    @Autowired AccountRepository accounts;

    @Test
    void aNewPaymentIsInsertedWithoutSelectingItsOwnRowsFirst() {
        var from = accounts.save(Account.open("Origen", Currency.CRC, 10_000));
        var to = accounts.save(Account.open("Destino", Currency.CRC, 0));
        RecordingInspector.STATEMENTS.clear();

        var response = postPayment(paymentBody(from, to, 1_000, "CRC"), "sin-select-" + from.getId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var statements = List.copyOf(RecordingInspector.STATEMENTS);
        assertThat(statements).as("las sentencias de la petición").anyMatch(s -> s.startsWith("insert into payments"));
        for (var table : List.of("payments", "ledger_entries", "outbox_events")) {
            assertThat(statements)
                    .as("SELECT de %s antes de insertar (merge en lugar de persist)", table)
                    .noneMatch(s -> s.startsWith("select") && s.contains(" from " + table + " "));
        }
    }
}
