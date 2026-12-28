package com.mirukusora26.soj.exam;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import static com.mirukusora26.soj.exam.ExamModel.*;

/** 위임 주체는 컨트롤러가 확인한다. 여기서는 SOJ 소유권과 코어 명단 회수를 모두 확인한다. */
@Component
class ExamAccess {
    private static final String LIST = """
            SELECT e.*, g.selection_id, array_to_string(e.languages, ',') AS lang
            FROM exams e JOIN exam_groups g ON g.id = e.group_id
            """;
    private final JdbcClient db;
    private final ExamDirectory directory;

    private final ExamInvitations invitations;

    ExamAccess(JdbcClient db, ExamDirectory directory, ExamInvitations invitations) {
        this.invitations = invitations;
        this.db = db;
        this.directory = directory;
    }

    GroupView create(long owner, String bearer, GroupInput group) {
        var selection = directory.select(bearer, group);
        boolean byInvitation = Boolean.TRUE.equals(group.inviteOnly());
        long id = db.sql("""
                INSERT INTO exam_groups (teacher_id,name,selection_id,mode,invite_only)
                VALUES (:owner,:name,:key,:mode,:invite) RETURNING id
                """).param("owner", owner).param("name", group.name()).param("key", selection.selectionId())
                .param("mode", group.mode()).param("invite", byInvitation).query(Long.class).single();
        return new GroupView(id, group.name(), group.mode(), selection.items(), byInvitation, java.util.Set.of());
    }

    List<Group> groups(long owner) {
        return db.sql("SELECT id,name,mode,invite_only FROM exam_groups WHERE teacher_id=:owner ORDER BY id DESC LIMIT 200")
                .param("owner", owner).query(Group.class).list();
    }

    GroupView group(long owner, long group, String token) {
        record Source(String name, String mode, String selectionId, boolean inviteOnly) {}
        var source = db.sql("SELECT name,mode,selection_id,invite_only FROM exam_groups WHERE id=:id AND teacher_id=:owner")
                .param("id", group).param("owner", owner).query(Source.class).optional()
                .orElseThrow(ExamModel::forbidden);
        var members = directory.members(token, source.selectionId());
        var visible = new java.util.HashSet<Long>();
        if (source.inviteOnly()) {
            var accepted = invitations.accepted(group);
            members.stream().map(Member::userId).filter(accepted::contains).forEach(visible::add);
        }
        return new GroupView(group, source.name(), source.mode(), members, source.inviteOnly(), visible);
    }

    List<Member> teacher(long owner, long examId, String token) {
        var key = db.sql("""
                SELECT g.selection_id FROM exams e JOIN exam_groups g ON g.id=e.group_id
                WHERE e.id=:id AND g.teacher_id=:owner
                """).param("id", examId).param("owner", owner).query(String.class).optional()
                .orElseThrow(ExamModel::forbidden);
        return directory.members(token, key);
    }

    // 네트워크 호출 중에는 DB 락을 잡지 않는다. 인증된 요청의 서버 도착 시각을 DB에서 먼저 정한다.
    OffsetDateTime student(long user, long examId, String token) {
        record Entry(String selectionId, OffsetDateTime receivedAt) {}
        var entry = db.sql("""
                SELECT g.selection_id, statement_timestamp() AS received_at
                FROM exam_candidates c JOIN exams e ON e.id=c.exam_id JOIN exam_groups g ON g.id=e.group_id
                WHERE c.exam_id=:id AND c.user_id=:user AND e.scheduled_at IS NOT NULL
                """).param("id", examId).param("user", user).query(Entry.class).optional()
                .orElseThrow(ExamModel::forbidden);
        if (!directory.mine(token).contains(entry.selectionId())) throw forbidden();
        return entry.receivedAt();
    }

    List<Info> teaching(long owner) {
        return db.sql(LIST + " WHERE g.teacher_id=:owner ORDER BY e.id DESC LIMIT 200")
                .param("owner", owner).query((rs, i) -> info(rs, false)).list();
    }

    List<Info> mine(long user, String token) {
        record Item(String key, Info info) {}
        var items = db.sql(LIST.replace("SELECT e.*", "SELECT e.*,c.extra_minutes,c.extra_attempts") + """
                JOIN exam_candidates c ON c.exam_id=e.id
                WHERE c.user_id=:user AND e.scheduled_at IS NOT NULL
                ORDER BY e.starts_at DESC,e.id DESC LIMIT 200
                """).param("user", user).query((rs, i) -> new Item(rs.getString("selection_id"), info(rs, true))).list();
        if (items.isEmpty()) return List.of();
        var selections = directory.mine(token);
        return items.stream().filter(item -> selections.contains(item.key())).map(Item::info).toList();
    }

    static Info info(ResultSet rs, boolean personal) throws SQLException {
        return new Info(rs.getLong("id"), rs.getLong("group_id"), rs.getString("title"),
                rs.getString("notice"), rs.getObject("starts_at", OffsetDateTime.class),
                rs.getObject("ends_at", OffsetDateTime.class).plusMinutes(personal ? rs.getInt("extra_minutes") : 0),
                rs.getInt("attempt_limit") + (personal ? rs.getInt("extra_attempts") : 0),
                Arrays.asList(rs.getString("lang").split(",")), rs.getInt("total_points"),
                rs.getObject("scheduled_at") != null, rs.getBoolean("released"),
                rs.getObject("closed_at", OffsetDateTime.class));
    }
}
