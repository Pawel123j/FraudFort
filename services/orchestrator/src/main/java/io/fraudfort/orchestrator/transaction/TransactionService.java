package io.fraudfort.orchestrator.transaction;

import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.scoring.ScoringClient;
import io.fraudfort.orchestrator.transaction.api.CreateTransactionRequest;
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

    public TransactionService(TransactionRepository repository, ScoringClient scoringClient) {
        this.repository = repository;
        this.scoringClient = scoringClient;
    }

    /**
     * Creates and persists a transaction, scoring it at intake.
     *
     * <p>Deliberately not {@code @Transactional}: scoring is an external HTTP call,
     * and we don't want it holding a pooled DB connection. We score first (the call
     * falls back gracefully if the scorer is down), then persist the transaction together
     * with that outcome in one insert, so a stored transaction always carries the score,
     * reasons and model version it was scored with, or the reason scoring was unavailable.
     */
    public Transaction create(CreateTransactionRequest request, ClientPrincipal client) {
        Transaction transaction = new Transaction(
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
        ScoreResult score = scoringClient.score(transaction);
        transaction.recordScore(score);
        return repository.save(transaction);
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
