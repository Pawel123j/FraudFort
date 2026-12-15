package io.fraudfort.orchestrator.transaction;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository extends JpaRepository<Transaction, UUID> {

    Optional<Transaction> findByIdAndClientId(UUID id, String clientId);

    Page<Transaction> findAllByClientId(String clientId, Pageable pageable);

    Optional<Transaction> findByClientIdAndSourceEventId(String clientId, String sourceEventId);

    /** Alerts (REVIEW / BLOCKED) an analyst has not reviewed yet. */
    @Query("""
            select t from Transaction t
            where t.decision in (io.fraudfort.orchestrator.decision.Decision.REVIEW,
                                 io.fraudfort.orchestrator.decision.Decision.BLOCKED)
              and not exists (select 1 from AnalystReview r where r.transactionId = t.id)""")
    Page<Transaction> findOpenAlerts(Pageable pageable);

    /** Alerts (REVIEW / BLOCKED) that already carry an analyst verdict. */
    @Query("""
            select t from Transaction t
            where t.decision in (io.fraudfort.orchestrator.decision.Decision.REVIEW,
                                 io.fraudfort.orchestrator.decision.Decision.BLOCKED)
              and exists (select 1 from AnalystReview r where r.transactionId = t.id)""")
    Page<Transaction> findReviewedAlerts(Pageable pageable);
}
