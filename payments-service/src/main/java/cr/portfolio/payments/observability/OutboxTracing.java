package cr.portfolio.payments.observability;

import cr.portfolio.payments.domain.OutboxEvent;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Une la traza a través del outbox. La petición HTTP termina antes de que el relay publique (y en otro proceso),
 * así que el agente de OpenTelemetry no puede seguirla solo: hay que guardar el contexto con el evento y
 * restaurarlo al publicarlo.
 *
 * <p>Se usa SIEMPRE el formato W3C {@code traceparent}, no los propagadores configurados: lo que se guarda en la
 * base tiene que poder leerse aunque mañana cambie la configuración de propagación.
 */
@Component
public class OutboxTracing {

    private static final String TRACEPARENT = "traceparent";
    private static final W3CTraceContextPropagator W3C = W3CTraceContextPropagator.getInstance();

    private static final TextMapSetter<Map<String, String>> SETTER = (carrier, key, value) -> carrier.put(key, value);
    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private final Tracer tracer;

    public OutboxTracing(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer("cr.portfolio.payments.outbox");
    }

    /** El traceparent del span activo, o null si no hay ninguna traza en curso (pruebas, agente apagado). */
    public String currentTraceParent() {
        var carrier = new HashMap<String, String>();
        W3C.inject(Context.current(), carrier, SETTER);
        return carrier.get(TRACEPARENT);
    }

    /**
     * Abre el span del relay como HIJO de la petición que creó el evento, para que API, relay y consumidor queden en
     * una sola traza. Quien lo llama tiene que hacerlo {@code makeCurrent()} mientras publica y cerrarlo con
     * {@code end()}. Un evento sin traceparent abre una traza nueva.
     */
    public Span startPublishSpan(OutboxEvent event) {
        var parent = event.getTraceParent() == null
                ? Context.root()
                : W3C.extract(Context.root(), Map.of(TRACEPARENT, event.getTraceParent()), GETTER);
        return tracer.spanBuilder("outbox relay " + event.getEventType())
                .setParent(parent)
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("outbox.event_id", event.getId().toString())
                .setAttribute("outbox.event_type", event.getEventType())
                .setAttribute("payment.id", event.getAggregateId().toString())
                // Cuánto esperó el evento en la tabla: la "latencia del outbox", que no se ve en ningún otro span.
                .setAttribute("outbox.wait_ms", Duration.between(event.getCreatedAt(), Instant.now()).toMillis())
                .startSpan();
    }
}
