package io.fraudfort.orchestrator.intake;

import io.fraudfort.orchestrator.transaction.api.CreateTransactionRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Message on the transactions topic (JSON, UTF-8):
 * <pre>{"eventId": "gen-42-000017", "transaction": { ...same fields as POST /api/v1/transactions... }}</pre>
 * {@code eventId} makes redelivery idempotent: the same id is stored once.
 */
public record TransactionEvent(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}", message = "1-64 chars of [A-Za-z0-9._:-]")
        String eventId,
        @NotNull @Valid CreateTransactionRequest transaction
) {
}
