package cr.portfolio.payments;

import static org.assertj.core.api.Assertions.assertThat;

import cr.portfolio.payments.domain.Account;
import cr.portfolio.payments.domain.Currency;
import cr.portfolio.payments.repository.AccountRepository;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;

/**
 * Lo que lee Prometheus: las métricas que usa el dashboard de Grafana tienen que existir con estos nombres.
 * {@code @AutoConfigureObservability}: en las pruebas Spring Boot apaga los exportadores de métricas salvo que se pidan.
 */
@AutoConfigureObservability(tracing = false)
class MetricsIntegrationTest extends AbstractIntegrationTest {

    @Autowired AccountRepository accounts;

    @Test
    void exposesTheMetricsTheDashboardUses() {
        var from = accounts.save(Account.open("Ana", Currency.CRC, 10_000));
        var to = accounts.save(Account.open("Beto", Currency.CRC, 0));
        postPayment(paymentBody(from, to, 1_000, "CRC"), UUID.randomUUID().toString());

        var body = rest.getForEntity("/actuator/prometheus", String.class).getBody();

        assertThat(body).contains("payments_accepted_total");
        assertThat(body).contains("outbox_events_pending");
        assertThat(body).contains("outbox_oldest_pending_age_seconds");
        assertThat(body).as("cubetas del histograma: sin ellas no hay p95 en Prometheus")
                .contains("http_server_requests_seconds_bucket");
        // Sin relay en esta prueba, el evento del pago sigue pendiente.
        assertThat(valueOf(body, "outbox_events_pending")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void aRejectedPaymentIsNotCounted() {
        var before = valueOf(rest.getForEntity("/actuator/prometheus", String.class).getBody(), "payments_accepted_total");
        var from = accounts.save(Account.open("Ana", Currency.CRC, 100));
        var to = accounts.save(Account.open("Beto", Currency.CRC, 0));

        postPayment(paymentBody(from, to, 5_000, "CRC"), UUID.randomUUID().toString());   // saldo insuficiente

        var after = valueOf(rest.getForEntity("/actuator/prometheus", String.class).getBody(), "payments_accepted_total");
        assertThat(after).isEqualTo(before);
    }

    private static double valueOf(String body, String metric) {
        var m = Pattern.compile("(?m)^" + metric + "\\{[^}]*\\} (\\S+)$").matcher(body);
        assertThat(m.find()).as("la métrica %s está en /actuator/prometheus", metric).isTrue();
        return Double.parseDouble(m.group(1));
    }
}
