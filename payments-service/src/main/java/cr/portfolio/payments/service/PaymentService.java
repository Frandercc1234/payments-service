package cr.portfolio.payments.service;

import cr.portfolio.payments.domain.Direction;
import cr.portfolio.payments.domain.EntryKind;
import cr.portfolio.payments.domain.LedgerEntry;
import cr.portfolio.payments.domain.Money;
import cr.portfolio.payments.domain.Payment;
import cr.portfolio.payments.repository.LedgerEntryRepository;
import cr.portfolio.payments.repository.PaymentRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final LedgerEntryRepository ledger;
    private final AccountLocks locks;
    private final OutboxService outbox;
    private final Counter created;

    public PaymentService(PaymentRepository payments, LedgerEntryRepository ledger, AccountLocks locks,
            OutboxService outbox, MeterRegistry metrics) {
        this.payments = payments;
        this.ledger = ledger;
        this.locks = locks;
        this.outbox = outbox;
        this.created = Counter.builder("payments.accepted")
                .description("Pagos creados (confirmados en la base; las repeticiones idempotentes no cuentan)")
                .register(metrics);
    }

    /**
     * Todo o nada: si algo lanza una RuntimeException (saldo insuficiente, moneda distinta),
     * Spring hace rollback y no queda ni el movimiento de saldo ni asientos a medias.
     * El pago nace PENDING: el dinero ya está reservado y el proveedor lo confirma o lo rechaza después.
     */
    @Transactional
    public Payment create(UUID sourceId, UUID destinationId, Money money) {
        var payment = Payment.create(sourceId, destinationId, money);   // valida origen != destino antes de bloquear

        var accounts = locks.lockInOrder(sourceId, destinationId);
        accounts.get(sourceId).debit(money);
        accounts.get(destinationId).credit(money);

        payments.save(payment);
        ledger.save(LedgerEntry.of(payment.getId(), sourceId, Direction.DEBIT, EntryKind.PAYMENT, money));
        ledger.save(LedgerEntry.of(payment.getId(), destinationId, Direction.CREDIT, EntryKind.PAYMENT, money));
        outbox.record(PaymentEventType.CREATED, payment);   // misma transacción: pago y evento, los dos o ninguno
        countAfterCommit();
        return payment;
    }

    /** Se cuenta solo si el COMMIT sale bien: un pago que hace rollback no existe y no debe aparecer en el panel. */
    private void countAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                created.increment();
            }
        });
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id).orElseThrow(() -> new ResourceNotFoundException("Pago", id));
    }
}
