package com.vemo.codereview.shadow.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.vemo.codereview.auth.service.CurrentUserService;
import com.vemo.codereview.common.exception.DomainException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "true")
class ShadowProjectService {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final JdbcTemplate db;
    private final CurrentUserService currentUser;

    static String format(Timestamp value) {
        return value == null ? null : value.toLocalDateTime().format(DATE_TIME);
    }

    static DomainException forbidden() {
        return new DomainException("AUTH_FORBIDDEN", "无权访问影子审查");
    }

    // Session roles can outlive permission changes. Membership alone never grants shadow access.
    private Viewer viewer() {
        long id = currentUser.requireCurrentUserId();
        List<String> roles = db.queryForList("SELECT role FROM sys_user WHERE id=? AND status='ENABLE'", String.class, id);
        if (roles.isEmpty()) {
            throw forbidden();
        }
        return new Viewer(id, currentUser.isAdmin() && "ADMIN".equals(roles.get(0)));
    }

    Viewer requireReader(Long projectId) {
        Viewer viewer = viewer();
        if (!viewer.admin) {
            String query = "SELECT COUNT(*) FROM review_shadow_project g JOIN project_profile p ON p.id=g.project_id"
                + " WHERE g.enabled=1 AND p.active=1 AND p.owner_user_id=?";
            Integer count = projectId == null
                ? db.queryForObject(query, Integer.class, viewer.id)
                : db.queryForObject(query + " AND p.id=?", Integer.class, viewer.id, projectId);
            if (count == null || count == 0) {
                throw forbidden();
            }
        }
        return viewer;
    }

    private long requireAdmin() {
        Viewer viewer = viewer();
        if (!viewer.admin) {
            throw forbidden();
        }
        return viewer.id;
    }

    Access access() {
        Viewer viewer = viewer();
        String sql = "SELECT p.id,p.project_name,g.round_no FROM review_shadow_project g"
            + " JOIN project_profile p ON p.id=g.project_id"
            + (viewer.admin ? "" : " WHERE g.enabled=1 AND p.active=1 AND p.owner_user_id=?")
            + " ORDER BY p.project_name,p.id";
        List<ProjectRef> projects = db.query(sql,
            (rs, i) -> new ProjectRef(rs.getLong("id"), rs.getString("project_name"), rs.getInt("round_no")),
            viewer.admin ? new Object[0] : new Object[]{viewer.id});
        return new Access(viewer.admin || !projects.isEmpty(), viewer.admin, projects);
    }

    List<Project> projects() {
        requireAdmin();
        return db.query("SELECT p.id,p.project_name,p.active,u.display_name,g.enabled,g.round_no,"
                + "COALESCE(g.sample_rate,100) AS sample_rate,g.enabled_at FROM project_profile p"
                + " LEFT JOIN sys_user u ON u.id=p.owner_user_id LEFT JOIN review_shadow_project g ON g.project_id=p.id"
                + " ORDER BY p.project_name,p.id",
            (rs, i) -> new Project(rs.getLong("id"), rs.getString("project_name"), rs.getString("display_name"),
                rs.getBoolean("active"), rs.getBoolean("enabled"), rs.getInt("sample_rate"), rs.getInt("round_no"),
                format(rs.getTimestamp("enabled_at"))));
    }

    @Transactional
    public void configure(long projectId, JsonNode body) {
        long userId = requireAdmin();
        JsonNode rate = body.path("sampleRate");
        if (!body.path("enabled").isBoolean() || !rate.isIntegralNumber() || !rate.canConvertToInt()
                || rate.intValue() < 1 || rate.intValue() > 100) {
            throw new IllegalArgumentException("请指定启用状态和 1 到 100 之间的整数采样比例");
        }
        boolean enable = body.get("enabled").booleanValue();
        String project = "SELECT COUNT(*) FROM project_profile WHERE id=?" + (enable ? " AND active=1" : "");
        if (db.queryForObject(project, Integer.class, projectId) == 0) {
            throw new IllegalArgumentException("项目不存在或已停用");
        }
        long boundary = enable ? db.queryForObject("SELECT COALESCE(MAX(id),0) FROM code_review_result", Long.class) : 0;
        // The unique project key serializes concurrent first activations without locking formal project rows.
        if (enable) {
            db.update("INSERT INTO review_shadow_project(project_id,sample_rate,created_by,updated_by,start_result_id)"
                    + " VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE project_id=VALUES(project_id)",
                projectId, rate.intValue(), userId, userId, boundary);
        }
        List<Round> rounds = db.query("SELECT id,enabled,round_no FROM review_shadow_project WHERE project_id=? FOR UPDATE",
            (rs, i) -> new Round(rs.getLong("id"), rs.getBoolean("enabled"), rs.getInt("round_no")), projectId);
        if (rounds.isEmpty()) {
            return;
        }
        Round round = rounds.get(0);
        if (enable && !round.enabled) {
            db.update("UPDATE review_shadow_project SET round_no=round_no+1,enabled_at=NOW(),"
                    + "start_result_id=?,scan_result_id=0,rescan_result_id=0,rescan_floor_id=0,rescan_at=NULL WHERE id=?",
                boundary, round.id);
        }
        // A higher rate must not retroactively bill for previously scanned, unsampled results.
        db.update("UPDATE review_shadow_project SET enabled=?,"
                + "rescan_floor_id=CASE WHEN sample_rate<>? THEN scan_result_id ELSE rescan_floor_id END,"
                + "sample_rate=?,updated_by=?,updated_at=NOW() WHERE id=?",
            enable ? 1 : 0, rate.intValue(), rate.intValue(), userId, round.id);
        if (!enable) {
            db.update("UPDATE review_shadow_task SET status='CANCELED',execution_token=NULL,lease_until=NULL,"
                    + "next_retry_at=NULL,finished_at=NOW(),updated_at=NOW() WHERE shadow_project_id=? AND round_no=?"
                    + " AND status IN ('PENDING','RUNNING')", round.id, round.number);
        }
    }

    @RequiredArgsConstructor
    static class Viewer {
        final long id;
        final boolean admin;
    }

    @RequiredArgsConstructor
    private static class Round {
        final long id;
        final boolean enabled;
        final int number;
    }

    @Getter
    @RequiredArgsConstructor
    static class Access {
        static final Access DISABLED = new Access(false, false, Collections.emptyList());
        private final boolean visible;
        private final boolean admin;
        private final List<ProjectRef> projects;
    }

    @Getter
    @RequiredArgsConstructor
    static class ProjectRef {
        private final long projectId;
        private final String projectName;
        private final int roundNo;
    }

    @Getter
    @RequiredArgsConstructor
    static class Project {
        private final long projectId;
        private final String projectName;
        private final String ownerName;
        private final boolean active;
        private final boolean enabled;
        private final int sampleRate;
        private final int roundNo;
        private final String enabledAt;
    }
}
