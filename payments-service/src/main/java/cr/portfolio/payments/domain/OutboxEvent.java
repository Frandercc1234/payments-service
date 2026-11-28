package cr.portfolio.payments.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/** Evento pendiente de publicar. Ver la migración V2 para el patrón completo. */
@Entity
@Table(name = "outbox_events")
public class OutboxEvent implements Persistable<UUID> {

    @Id
    private UUID id;

    /**
     * El id se asigna en el código, así que Spring Data no puede deducir por el id si la fila es nueva y haría
     * merge() (SELECT por id y después INSERT). Con esto save() hace persist() directo. No se guarda en la base.
     */
    @Transient
    private boolean newEntity = true;

    @Column(name = "aggregate_type", nullable = false)
    private String aggregateType;

    @Column(name = "aggregate_id", nullable = false)
    private UUID aggregateId;

    @Column(name = "event_type", nullable = false)
    private String eventType;

    @Column(nullable = false)
    private String payload;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    /** W3C traceparent de la petición que originó el evento (ver migración V3). Puede ser null. */
    @Column(name = "trace_parent")
    private String traceParent;

    protected OutboxEvent() {
        // requerido por JPA
    }

    public static OutboxEvent of(UUID id, String aggregateType, UUID aggregateId, String eventType,
            String payload, Instant createdAt) {
        var event = new OutboxEvent();
        event.id = id;
        event.aggregateType = aggregateType;
        event.aggregateId = aggregateId;
        event.eventType = eventType;
        event.payload = payload;
        event.createdAt = createdAt;
        return event;
    }

    public void attachTraceParent(String traceParent) {
        this.traceParent = traceParent;
    }

    public void markPublished(Instant when) {
        this.publishedAt = when;
    }

    public UUID getId() { return id; }
    public String getAggregateType() { return aggregateType; }
    public UUID getAggregateId() { return aggregateId; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getPublishedAt() { return publishedAt; }
    public String getTraceParent() { return traceParent; }

    @Override
    public boolean isNew() { return newEntity; }

    @PostPersist
    @PostLoad
    void markNotNew() { this.newEntity = false; }
}
