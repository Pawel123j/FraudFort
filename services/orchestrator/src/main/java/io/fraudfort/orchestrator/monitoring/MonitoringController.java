package io.fraudfort.orchestrator.monitoring;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;

/**
 * Latest model / drift report written by {@code services/drift-monitor} (V6), for the analyst
 * panel. Scope {@code transactions:analyst}. The orchestrator does not compute drift itself.
 */
@RestController
public class MonitoringController {

    public record DriftReportResponse(long id, Instant createdAt, String status, int referenceSize,
                                      int currentSize, Double psi, Double ksStatistic, Double jsDivergence,
                                      JsonNode details) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public MonitoringController(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping("/api/v1/monitoring/drift")
    public ResponseEntity<DriftReportResponse> latestDrift() {
        List<DriftReportResponse> rows = jdbc.query("""
                        SELECT id, created_at, status, reference_size, current_size, psi, ks_statistic,
                               js_divergence, details
                        FROM drift_reports ORDER BY created_at DESC, id DESC LIMIT 1""",
                (rs, i) -> new DriftReportResponse(
                        rs.getLong("id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("status"),
                        rs.getInt("reference_size"),
                        rs.getInt("current_size"),
                        rs.getObject("psi", Double.class),
                        rs.getObject("ks_statistic", Double.class),
                        rs.getObject("js_divergence", Double.class),
                        json.readTree(rs.getString("details"))));
        return rows.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(rows.getFirst());
    }
}
