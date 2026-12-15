package io.fraudfort.orchestrator.review;

import io.fraudfort.orchestrator.transaction.ClientPrincipal;
import io.fraudfort.orchestrator.transaction.api.TransactionResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * Analyst API (scope {@code transactions:analyst}, enforced in {@code SecurityConfig}):
 * <ul>
 *   <li>{@code GET /api/v1/alerts?state=OPEN|REVIEWED} — REVIEW/BLOCKED transactions, newest first;</li>
 *   <li>{@code POST /api/v1/transactions/{id}/review} — record a FRAUD / LEGIT verdict (once);</li>
 *   <li>{@code GET /api/v1/transactions/{id}/review} — read it back.</li>
 * </ul>
 */
@RestController
public class ReviewController {

    public record ReviewRequest(@NotNull Verdict verdict, @Size(max = 500) String note) {
    }

    public record ReviewResponse(UUID transactionId, Verdict verdict, String note, String analystId,
                                 Instant reviewedAt) {
        static ReviewResponse from(AnalystReview r) {
            return r == null ? null : new ReviewResponse(r.getTransactionId(), r.getVerdict(), r.getNote(),
                    r.getAnalystId(), r.getReviewedAt());
        }
    }

    public record AlertResponse(TransactionResponse transaction, ReviewResponse review) {
    }

    private final ReviewService service;

    public ReviewController(ReviewService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/alerts")
    public Page<AlertResponse> alerts(@RequestParam(defaultValue = "OPEN") ReviewService.AlertState state,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id")));
        return service.alerts(state, pageable)
                .map(a -> new AlertResponse(TransactionResponse.from(a.transaction()), ReviewResponse.from(a.review())));
    }

    @GetMapping("/api/v1/transactions/{id}/review")
    public ResponseEntity<ReviewResponse> getReview(@PathVariable UUID id) {
        return service.find(id).map(ReviewResponse::from).map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/api/v1/transactions/{id}/review")
    public ResponseEntity<?> review(@PathVariable UUID id, @Valid @RequestBody ReviewRequest request,
                                    Authentication authentication) {
        ReviewService.ReviewResult result;
        try {
            result = service.review(id, request.verdict(), request.note(), ClientPrincipal.from(authentication));
        } catch (DataIntegrityViolationException concurrentReview) {
            return conflict("Transaction was reviewed concurrently by another analyst.");
        }
        return switch (result) {
            case ReviewService.ReviewResult.Created created ->
                    ResponseEntity.status(HttpStatus.CREATED).body(ReviewResponse.from(created.review()));
            case ReviewService.ReviewResult.AlreadyReviewed already ->
                    conflict("Transaction already reviewed: " + already.existing().getVerdict()
                            + " at " + already.existing().getReviewedAt() + ".");
            case ReviewService.ReviewResult.NotFound ignored -> ResponseEntity.notFound().build();
            case ReviewService.ReviewResult.NoDecision ignored -> conflict(
                    "Transaction has no recorded intake decision (stored before the decision engine).");
        };
    }

    private static ResponseEntity<ProblemDetail> conflict(String detail) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.CONFLICT);
        problem.setTitle("Review not recorded");
        problem.setDetail(detail);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
    }
}
