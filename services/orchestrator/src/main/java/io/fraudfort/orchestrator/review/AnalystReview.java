package io.fraudfort.orchestrator.review;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** One analyst verdict per transaction (V5). Never changes the intake decision. */
@Entity
@Table(name = "analyst_reviews")
public class AnalystReview implements Persistable<UUID> {

    @Id
    @Column(name = "transaction_id", nullable = false, updatable = false)
    private UUID transactionId;

    @Enumerated(EnumType.STRING)
    @Column(name = "verdict", nullable = false, length = 8, updatable = false)
    private Verdict verdict;

    @Column(name = "note", length = 500, updatable = false)
    private String note;

    @Column(name = "analyst_id", nullable = false, length = 255, updatable = false)
    private String analystId;

    @Column(name = "reviewed_at", nullable = false, updatable = false)
    private Instant reviewedAt;

    /** New reviews are always inserted (never merged), so a duplicate fails on the primary key. */
    @Transient
    private boolean isNew = true;

    protected AnalystReview() {
        // for JPA
    }

    public AnalystReview(UUID transactionId, Verdict verdict, String note, String analystId) {
        this.transactionId = transactionId;
        this.verdict = verdict;
        this.note = note;
        this.analystId = analystId;
    }

    @PrePersist
    void onPersist() {
        if (reviewedAt == null) {
            reviewedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        }
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        isNew = false;
    }

    @Override
    public UUID getId() {
        return transactionId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public UUID getTransactionId() {
        return transactionId;
    }

    public Verdict getVerdict() {
        return verdict;
    }

    public String getNote() {
        return note;
    }

    public String getAnalystId() {
        return analystId;
    }

    public Instant getReviewedAt() {
        return reviewedAt;
    }
}
