package io.fraudfort.orchestrator.transaction;

import io.fraudfort.orchestrator.decision.DecisionEngine;
import io.fraudfort.orchestrator.decision.DecisionOutcome;
import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.scoring.ScoringClient;
import io.fraudfort.orchestrator.transaction.api.CreateTransactionRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Service
public class TransactionService {

    private final TransactionRepository repository;
    private final ScoringClient scoringClient;
    private final DecisionEngine decisionEngine;
    private final MeterRegistry meters;
    private final Timer scoringTimer;

    public TransactionService(TransactionRepository repository, ScoringClient scoringClient,
                              DecisionEngine decisionEngine, MeterRegistry meters) {
        this.repository = repository;
        this.scoringClient = scoringClient;
        this.decisionEngine = decisionEngine;
        this.meters = meters;
        this.scoringTimer = Timer.builder("fraudfort.scoring.latency")
                .description("Time spent calling the scoring service at intake")
                .register(meters);
    }

    /**
     * Creates and persists a transaction received over the API: score, decide, store.
     *
     * <p>Deliberately not {@code @Transactional}: scoring is an external HTTP call,
     * and we don't want it holding a pooled DB connection. We score first (the call
     * falls back gracefully if the scorer is down), decide, then persist the transaction together
     * with both outcomes in one insert, so a stored transaction always carries the score, the
     * decision and the reasons it was taken with.
     */
    public Transaction create(CreateTransactionRequest request, ClientPrincipal client) {
        return scoreDecideAndSave(newTransaction(request, client));
    }

    /**
     * Ingests a transaction event from the stream. Delivery is at-least-once, so an event whose id
     * was already stored for this client is not stored again: the existing row is returned.
     */
    public IngestResult ingestEvent(String eventId, CreateTransactionRequest request, ClientPrincipal client) {
        Optional<Transaction> existing = repository.findByClientIdAndSourceEventId(client.clientId(), eventId);
        if (existing.isPresent()) {
            meters.counter("fraudfort.intake.duplicates").increment();
            return new IngestResult(existing.get(), true);
        }
        Transaction transaction = newTransaction(request, client);
        transaction.receivedFromEvent(eventId);
        try {
            return new IngestResult(scoreDecideAndSave(transaction), false);
        } catch (DataIntegrityViolationException race) {
            // Two deliveries of the same event raced past the lookup; the unique index kept one.
            return repository.findByClientIdAndSourceEventId(client.clientId(), eventId)
                    .map(stored -> {
                        meters.counter("fraudfort.intake.duplicates").increment();
                        return new IngestResult(stored, true);
                    })
                    .orElseThrow(() -> race);
        }
    }

    public record IngestResult(Transaction transaction, boolean duplicate) {
    }

    private Transaction scoreDecideAndSave(Transaction transaction) {
        ScoreResult score = scoringTimer.record(() -> scoringClient.score(transaction));
        transaction.recordScore(score);
        DecisionOutcome decision = decisionEngine.decide(transaction.getAmount(), score);
        transaction.recordDecision(decision);
        Transaction saved = repository.save(transaction);
        meters.counter("fraudfort.decisions",
                "decision", decision.decision().name(),
                "channel", transaction.getIntakeChannel().name(),
                "scoring", score.status()).increment();
        return saved;
    }

    private static Transaction newTransaction(CreateTransactionRequest request, ClientPrincipal client) {
        return new Transaction(
                UUID.randomUUID(),
                client.clientId(),
                request.cardId(),
                request.customerId(),
                request.amount(),
                request.currency(),
                request.merchantCategory(),
                request.country(),
                request.deviceId(),
                request.occurredAt()
        );
    }

    @Transactional(readOnly = true)
    public Optional<Transaction> findById(UUID id, ClientPrincipal client) {
        // Object-level authorization in the query itself: a client never loads another
        // client's row, so "exists but forbidden" and "does not exist" are both 404.
        return client.analyst()
                ? repository.findById(id)
                : repository.findByIdAndClientId(id, client.clientId());
    }

    @Transactional(readOnly = true)
    public Page<Transaction> list(Pageable pageable, ClientPrincipal client) {
        return client.analyst()
                ? repository.findAll(pageable)
                : repository.findAllByClientId(client.clientId(), pageable);
    }
}
