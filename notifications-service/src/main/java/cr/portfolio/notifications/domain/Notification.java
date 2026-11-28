package cr.portfolio.notifications.domain;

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

@Entity
@Table(name = "notifications")
public class Notification implements Persistable<UUID> {

    @Id
    private UUID id;

    /**
     * El id se asigna en el código, así que Spring Data no puede deducir por el id si la fila es nueva y haría
     * merge() (SELECT por id y después INSERT). Con esto save() hace persist() directo. No se guarda en la base.
     */
    @Transient
    private boolean newEntity = true;

    @Column(name = "message_id", nullable = false)
    private String messageId;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "event_type", nullable = false)
    private String eventType;

    @Column(nullable = false)
    private String channel;

    @Column(nullable = false)
    private String message;

    @Column(nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Notification() {
        // requerido por JPA
    }

    public static Notification sent(String messageId, UUID paymentId, String eventType, String channel, String message) {
        var n = new Notification();
        n.id = UUID.randomUUID();
        n.messageId = messageId;
        n.paymentId = paymentId;
        n.eventType = eventType;
        n.channel = channel;
        n.message = message;
        n.status = "SENT";
        n.createdAt = Instant.now();
        return n;
    }

    public UUID getId() { return id; }
    public String getMessageId() { return messageId; }
    public UUID getPaymentId() { return paymentId; }
    public String getEventType() { return eventType; }
    public String getChannel() { return channel; }
    public String getMessage() { return message; }
    public String getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }

    @Override
    public boolean isNew() { return newEntity; }

    @PostPersist
    @PostLoad
    void markNotNew() { this.newEntity = false; }
}
