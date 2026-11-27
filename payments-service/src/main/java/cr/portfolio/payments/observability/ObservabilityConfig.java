package cr.portfolio.payments.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ObservabilityConfig {

    /**
     * Con el agente Java, {@link GlobalOpenTelemetry} es la instancia del agente (la que exporta a Tempo); sin agente
     * es un no-op y la aplicación funciona igual. Se expone como bean para poder reemplazarlo en las pruebas.
     */
    @Bean
    OpenTelemetry openTelemetry() {
        return GlobalOpenTelemetry.get();
    }
}
