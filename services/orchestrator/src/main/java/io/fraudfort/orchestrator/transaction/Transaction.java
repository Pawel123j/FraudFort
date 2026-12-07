package io.fraudfort.orchestrator.transaction;

import io.fraudfort.orchestrator.scoring.ScoreResult;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Entity
@Table(name = "transactions")
public class Transaction {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /** API client (JWT subject) that submitted the transaction; drives read authorization. */
    @Column(name = "client_id", nullable = false, updatable = false, length = 255)
    private String clientId;

    @Column(name = "card_id", nullable = false, length = 64)
    private String cardId;

    @Column(name = "customer_id", nullable = false, length = 64)
    private String customerId;

    @Column(name = "amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "merchant_category", nullable = false, length = 4)
    private String merchantCategory;

    @Column(name = "country", nullable = false, length = 2)
    private String country;

    @Column(name = "device_id", length = 64)
    private String deviceId;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    // --- Scoring outcome taken at intake (V3). All null on rows stored before V3. ---

    @Column(name = "scoring_status", length = 16, updatable = false)
    private String scoringStatus;

    @Column(name = "fraud_score", updatable = false)
    private Double fraudScore;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "score_reasons", columnDefinition = "text[]", updatable = false)
    private String[] scoreReasons;

    @Column(name = "scoring_model_version", length = 128, updatable = false)
    private String scoringModelVersion;

    @Column(name = "scored_at", updatable = false)
    private Instant scoredAt;

    @Column(name = "scoring_failure", length = 64, updatable = false)
    private String scoringFailure;

    protected Transaction() {
        // for JPA
    }

    public Transaction(UUID id,
                       String clientId,
                       String cardId,
                       String customerId,
                       BigDecimal amount,
                       String currency,
                       String merchantCategory,
                       String country,
                       String deviceId,
                       Instant occurredAt) {
        this.id = id;
        this.clientId = clientId;
        this.cardId = cardId;
        this.customerId = customerId;
        this.amount = amount;
        this.currency = currency;
        this.merchantCategory = merchantCategory;
        this.country = country;
        this.deviceId = deviceId;
        this.occurredAt = toStoredPrecision(occurredAt);
    }

    /**
     * Records the scoring outcome taken at intake. Allowed once, before the row is stored;
     * the columns are not updatable and a database trigger rejects later changes.
     */
    public void recordScore(ScoreResult score) {
        if (score == null) {
            throw new IllegalArgumentException("score is required");
        }
        if (scoringStatus != null) {
            throw new IllegalStateException("Scoring outcome already recorded for transaction " + id);
        }
        scoringStatus = score.status();
        if (score.available()) {
            fraudScore = score.fraudScore();
            scoreReasons = score.reasons().toArray(String[]::new);
            scoringModelVersion = score.modelVersion();
            scoredAt = toStoredPrecision(score.scoredAt());
        } else {
            scoringFailure = score.failure();
        }
    }

    /**
     * The scoring outcome recorded at intake, exactly as stored, or empty for a row stored
     * before outcomes were persisted (nothing was recorded, so nothing is reconstructed).
     */
    public Optional<ScoreResult> recordedScore() {
        if (scoringStatus == null) {
            return Optional.empty();
        }
        if (ScoreResult.STATUS_SCORED.equals(scoringStatus)) {
            return Optional.of(ScoreResult.scored(fraudScore, scoringModelVersion,
                    scoreReasons == null ? List.of() : List.of(scoreReasons), scoredAt));
        }
        return Optional.of(ScoreResult.unavailable(scoringFailure));
    }

    @PrePersist
    void onPersist() {
        if (createdAt == null) {
            createdAt = toStoredPrecision(Instant.now());
        }
    }

    /**
     * PostgreSQL {@code timestamp} keeps microseconds and rounds anything finer half-up.
     * Applying the same rounding before the value is used anywhere keeps the create response,
     * the scoring request and every later read of the record identical.
     */
    static Instant toStoredPrecision(Instant instant) {
        return instant == null ? null : instant.plusNanos(500).truncatedTo(ChronoUnit.MICROS);
    }

    public UUID getId() {
        return id;
    }

    public String getClientId() {
        return clientId;
    }

    public String getCardId() {
        return cardId;
    }

    public String getCustomerId() {
        return customerId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getMerchantCategory() {
        return merchantCategory;
    }

    public String getCountry() {
        return country;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
