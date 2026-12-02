package io.fraudfort.orchestrator.transaction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
