package dev.reportserv.domain;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** The local cabinet has a server-selected identity. Grants are read afresh for each operation. */
@Component
public class ReportAccess {
    private static final List<String> ROLES = List.of("reader", "tester", "publisher");
    private final JdbcTemplate jdbc;
    private final String actor;
    private final int roleLimit;
    private final List<String> departments;

    public ReportAccess(JdbcTemplate jdbc, @Value("${REPORT_ACTOR:demo}") String actor,
                        @Value("${REPORT_ROLE:publisher}") String role,
                        @Value("${REPORT_DEPARTMENTS:}") String departments) {
        this.jdbc = jdbc;
        this.actor = actor;
        this.roleLimit = ROLES.indexOf(role);
        if (roleLimit < 0 || actor.isBlank()) throw new IllegalArgumentException("Invalid cabinet identity or role");
        this.departments = departments.isBlank() ? null :
            Arrays.stream(departments.split(",")).map(String::trim).toList();
    }

    public String actor() { return actor; }
    public boolean canTest() { return grant(actor).rank() >= 1; }
    public boolean canPublish() { return grant(actor).rank() >= 2; }
    public void requireTester() { if (!canTest()) throw denied(); }
    public void requirePublisher() { if (!canPublish()) throw denied(); }

    public void check(String owner, boolean trial, Map<String, Object> parameters) {
        Grant access = grant(owner);
        Object department = parameters.get("department");
        if (access.rank() < (trial ? 1 : 0)
            || (access.departments() != null && (department == null || !access.departments().contains(department)))
            || (departments != null && (department == null || !departments.contains(department)))) throw denied();
    }

    public void checkOwner(ReportRecord report) {
        if (!actor.equals(report.ownerId())) throw new ApiException(404, "JOB_NOT_FOUND", "Задание не найдено.");
        check(actor, report.trial(), report.parameters());
    }

    private Grant grant(String actorId) {
        var matches = jdbc.query("SELECT role,departments FROM report_access WHERE actor_id=?", (rs, row) -> {
            var array = rs.getArray("departments");
            try {
                return new Grant(Math.min(roleLimit, ROLES.indexOf(rs.getString("role"))),
                    array == null ? null : Arrays.asList((String[]) array.getArray()));
            } finally { if (array != null) array.free(); }
        }, actorId);
        return matches.isEmpty() ? new Grant(-1, null) : matches.getFirst();
    }

    private record Grant(int rank, List<String> departments) { }
    private static ApiException denied() {
        return new ApiException(403, "ACCESS_DENIED", "Недостаточно прав для отчёта или выбранного подразделения.");
    }
}
