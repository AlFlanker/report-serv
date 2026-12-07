package dev.reportserv.domain;

import java.time.Instant;
import java.util.Map;

/** Business identity survives Spring Batch execution attempts and application upgrades. */
public record ReportRecord(long id, String reportId, Map<String, Object> parameters,
                           String status, String stage, Instant createdAt, Instant startedAt,
                           Instant completedAt, Instant expiresAt, Map<String, Object> result,
                           Map<String, Object> error, int definitionVersion, Long batchInstanceId,
                           Long lastExecutionId, Map<String, Object> definitionSnapshot,
                           String ownerId, boolean trial) {
    public int planVersion() { return definitionSnapshot == null ? definitionVersion : 1; }
    public String name(ReportCatalog catalog) {
        return definitionSnapshot == null ? catalog.get(reportId).name() : (String) definitionSnapshot.get("name");
    }
    public boolean nightOnly(ReportCatalog catalog) {
        return definitionSnapshot == null ? catalog.get(reportId).nightOnly() :
            !trial && Boolean.TRUE.equals(definitionSnapshot.get("nightOnly"));
    }
}
