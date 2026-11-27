package cr.portfolio.payments.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cr.portfolio.payments.config.OutboxProperties;
import cr.portfolio.payments.domain.OutboxEvent;
import cr.portfolio.payments.repository.OutboxEventRepository;
import cr.portfolio.payments.service.OutboxPublisher;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * La traza sobrevive al outbox: lo que se guarda con el evento es lo que el relay usa como padre al publicar.
 * Usa un SDK de OpenTelemetry en memoria, sin agente ni Tempo.
 */
class OutboxTracingTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private final OutboxTracing tracing = new OutboxTracing(otel.getOpenTelemetry());
    private final OutboxEventRepository repo = mock(OutboxEventRepository.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final OutboxPublisher publisher = new OutboxPublisher(repo, rabbit,
            new OutboxProperties("payments.events", 50, Duration.ofSeconds(1), Duration.ofMillis(500)), tracing);

    @Test
    void withoutAnActiveSpanThereIsNothingToStore() {
        assertThat(tracing.currentTraceParent()).isNull();
    }

    @Test
    void storesTheW3cTraceParentOfTheActiveSpan() {
        var request = otel.getOpenTelemetry().getTracer("test").spanBuilder("POST /payments").startSpan();
        String traceParent;
        try (var ignored = request.makeCurrent()) {
            traceParent = tracing.currentTraceParent();
        } finally {
            request.end();
        }

        var ctx = request.getSpanContext();
        assertThat(traceParent).isEqualTo("00-" + ctx.getTraceId() + "-" + ctx.getSpanId() + "-01");
    }

    @Test
    void theRelayPublishesInsideAChildSpanOfTheOriginalRequest() {
        var traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        var requestSpanId = "00f067aa0ba902b7";
        var event = event("payment.created");
        event.attachTraceParent("00-" + traceId + "-" + requestSpanId + "-01");
        when(repo.lockPending(anyInt())).thenReturn(List.of(event));

        // Lo que vería la instrumentación de RabbitMQ en el momento de publicar.
        var activeWhileSending = new AtomicReference<SpanContext>();
        doAnswer(invocation -> {
            activeWhileSending.set(Span.current().getSpanContext());
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        assertThat(publisher.publishPending()).isEqualTo(1);

        var spans = otel.getSpans();
        assertThat(spans).hasSize(1);
        var relay = spans.get(0);
        assertThat(relay.getName()).isEqualTo("outbox relay payment.created");
        assertThat(relay.getTraceId()).as("misma traza que la petición").isEqualTo(traceId);
        assertThat(relay.getParentSpanId()).as("hijo del span de la petición").isEqualTo(requestSpanId);
        assertThat(relay.getAttributes().asMap().toString()).contains(event.getAggregateId().toString());
        assertThat(activeWhileSending.get().getSpanId()).as("se publica con el span del relay activo")
                .isEqualTo(relay.getSpanId());
    }

    @Test
    void anEventWithoutTraceParentStartsANewTrace() {
        var event = event("payment.created");
        when(repo.lockPending(anyInt())).thenReturn(List.of(event));
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        publisher.publishPending();

        var relay = otel.getSpans().get(0);
        assertThat(relay.getParentSpanContext().isValid()).as("sin padre: raíz de una traza nueva").isFalse();
    }

    @Test
    void aFailedPublishMarksTheSpanAsError() {
        var event = event("payment.created");
        when(repo.lockPending(anyInt())).thenReturn(List.of(event));
        doAnswer(invocation -> {
            throw new AmqpConnectException(new IOException("broker caído"));
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        assertThat(publisher.publishPending()).isZero();

        var relay = otel.getSpans().get(0);
        assertThat(relay.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(relay.getEvents()).as("la excepción queda registrada en el span")
                .anySatisfy(e -> assertThat(e.getName()).isEqualTo("exception"));
    }

    private static OutboxEvent event(String type) {
        var id = UUID.randomUUID();
        return OutboxEvent.of(id, "payment", UUID.randomUUID(), type, "{\"eventId\":\"" + id + "\"}", Instant.now());
    }
}
