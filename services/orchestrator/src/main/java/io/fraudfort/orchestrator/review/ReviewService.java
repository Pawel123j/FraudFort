package io.fraudfort.orchestrator.review;

import io.fraudfort.orchestrator.transaction.ClientPrincipal;
import io.fraudfort.orchestrator.transaction.Transaction;
import io.fraudfort.orchestrator.transaction.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Analyst queue and feedback (human in the loop). Callers must hold the analyst scope. */
@Service
public class ReviewService {

    public enum AlertState { OPEN, REVIEWED }

    public record Alert(Transaction transaction, AnalystReview review) {
    }

    public sealed interface ReviewResult {
        record Created(AnalystReview review) implements ReviewResult { }
        record AlreadyReviewed(AnalystReview existing) implements ReviewResult { }
        record NotFound() implements ReviewResult { }
        record NoDecision() implements ReviewResult { }
    }

    private final TransactionRepository transactions;
    private final AnalystReviewRepository reviews;
    private final MeterRegistry meters;

    public ReviewService(TransactionRepository transactions, AnalystReviewRepository reviews, MeterRegistry meters) {
        this.transactions = transactions;
        this.reviews = reviews;
        this.meters = meters;
    }

    @Transactional(readOnly = true)
    public Page<Alert> alerts(AlertState state, Pageable pageable) {
        Page<Transaction> page = state == AlertState.OPEN
                ? transactions.findOpenAlerts(pageable)
                : transactions.findReviewedAlerts(pageable);
        Map<UUID, AnalystReview> byTx = reviews.findAllByTransactionIdIn(
                        page.getContent().stream().map(Transaction::getId).toList())
                .stream().collect(Collectors.toMap(AnalystReview::getTransactionId, Function.identity()));
        return page.map(tx -> new Alert(tx, byTx.get(tx.getId())));
    }

    @Transactional(readOnly = true)
    public Optional<AnalystReview> find(UUID transactionId) {
        return reviews.findById(transactionId);
    }

    /**
     * Records the analyst's verdict. One verdict per transaction: a second one is refused with the
     * existing verdict, so two analysts cannot silently overwrite each other.
     */
    @Transactional
    public ReviewResult review(UUID transactionId, Verdict verdict, String note, ClientPrincipal analyst) {
        Optional<Transaction> tx = transactions.findById(transactionId);
        if (tx.isEmpty()) {
            return new ReviewResult.NotFound();
        }
        if (tx.get().recordedDecision().isEmpty()) {
            return new ReviewResult.NoDecision();
        }
        Optional<AnalystReview> existing = reviews.findById(transactionId);
        if (existing.isPresent()) {
            return new ReviewResult.AlreadyReviewed(existing.get());
        }
        // persist (not merge): a concurrent second review fails on the primary key instead of
        // silently overwriting the first; the controller answers that race with 409.
        AnalystReview saved = reviews.saveAndFlush(
                new AnalystReview(transactionId, verdict, note == null || note.isBlank() ? null : note.strip(),
                        analyst.clientId()));
        meters.counter("fraudfort.reviews", "verdict", verdict.name(),
                "decision", tx.get().recordedDecision().get().decision().name()).increment();
        return new ReviewResult.Created(saved);
    }
}
