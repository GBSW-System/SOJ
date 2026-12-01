package com.mirukusora26.soj.submission;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SolutionVersionService {
    private static final int MAX_FEEDBACK_BYTES = 16 * 1024;
    private final JdbcClient db;

    SolutionVersionService(JdbcClient db) {
        this.db = db;
    }

    public record Detail(int version, long submissionId, long problemId, int problemRevision, String language,
                         String decompositionStrategy, String sourceCode, OffsetDateTime submittedAt,
                         StrategyFeedback strategyFeedback) {}

    public record StrategyFeedback(int score, String feedback, OffsetDateTime createdAt) {}

    public record Claim(UUID token, StrategyFeedback existing) {}

    record Summary(int version, long submissionId, long problemId, int problemRevision, String language,
                   OffsetDateTime submittedAt) {}

    record Page(List<Summary> items, Integer nextBeforeVersion) {}

    Page list(long ownerId, long problemId, Integer beforeVersion, int limit) {
        if (problemId < 1 || (beforeVersion != null && beforeVersion < 1) || limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "문제 ID, 버전 번호 또는 페이지 크기를 확인하세요.");
        }
        var rows = db.sql("""
                SELECT v.version, v.submission_id, v.problem_id, s.problem_revision_no, s.language, s.submitted_at
                  FROM submission_solution_versions v JOIN submissions s ON s.id = v.submission_id
                 WHERE v.owner_user_id = :owner AND v.problem_id = :problem
                   AND (CAST(:beforeVersion AS INTEGER) IS NULL OR v.version < :beforeVersion)
                 ORDER BY v.version DESC LIMIT :rowCount
                """).param("owner", ownerId).param("problem", problemId).param("beforeVersion", beforeVersion)
                .param("rowCount", limit + 1)
                .query((rs, row) -> new Summary(rs.getInt("version"), rs.getLong("submission_id"),
                        rs.getLong("problem_id"), rs.getInt("problem_revision_no"), rs.getString("language"),
                        rs.getObject("submitted_at", OffsetDateTime.class))).list();
        if (rows.size() <= limit) {
            return new Page(rows, null);
        }
        return new Page(List.copyOf(rows.subList(0, limit)), rows.get(limit - 1).version());
    }

    public Detail get(long ownerId, long problemId, int version) {
        requireVersion(problemId, version);
        return db.sql("""
                SELECT v.version, v.submission_id, v.problem_id, s.problem_revision_no, s.language, s.submitted_at,
                       src.decomposition_strategy, src.source_code, f.score, f.feedback,
                       f.created_at AS feedback_created_at
                  FROM submission_solution_versions v
                  JOIN submissions s ON s.id = v.submission_id
                  JOIN submission_sources src ON src.submission_id = v.submission_id
                  LEFT JOIN submission_solution_strategy_feedback f ON f.submission_id = v.submission_id
                 WHERE v.owner_user_id = :owner AND v.problem_id = :problem AND v.version = :version
                """).param("owner", ownerId).param("problem", problemId).param("version", version)
                .query((rs, row) -> new Detail(rs.getInt("version"), rs.getLong("submission_id"),
                        rs.getLong("problem_id"), rs.getInt("problem_revision_no"), rs.getString("language"),
                        rs.getString("decomposition_strategy"), rs.getString("source_code"),
                        rs.getObject("submitted_at", OffsetDateTime.class), readFeedback(rs))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "내 풀이 버전을 찾을 수 없습니다."));
    }

    public Claim claim(long ownerId, long problemId, int version) {
        var detail = get(ownerId, problemId, version);
        if (detail.strategyFeedback() != null) {
            return new Claim(null, detail.strategyFeedback());
        }
        if (detail.decompositionStrategy().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "저장된 문제 분해 전략이 없습니다.");
        }

        UUID token = UUID.randomUUID();
        var claimed = db.sql("""
                INSERT INTO submission_solution_strategy_feedback AS saved (submission_id, claim_token, claim_expires_at)
                VALUES (:submission, :token, clock_timestamp() + INTERVAL '90 seconds')
                ON CONFLICT (submission_id) DO UPDATE
                    SET claim_token = EXCLUDED.claim_token, claim_expires_at = clock_timestamp() + INTERVAL '90 seconds'
                    WHERE saved.claim_expires_at <= clock_timestamp()
                RETURNING claim_token
                """).param("submission", detail.submissionId()).param("token", token).query(UUID.class).optional();
        if (claimed.isPresent()) {
            return new Claim(claimed.get(), null);
        }
        var saved = get(ownerId, problemId, version).strategyFeedback();
        if (saved != null) {
            return new Claim(null, saved);
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "이 풀이 버전의 전략 피드백을 생성 중입니다.");
    }

    public StrategyFeedback complete(long ownerId, long problemId, int version, UUID token, int score, String feedback) {
        if (score < 0 || score > 100 || feedback == null || feedback.isBlank() || feedback.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(feedback)
                || feedback.getBytes(StandardCharsets.UTF_8).length > MAX_FEEDBACK_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 전략 피드백 결과가 올바르지 않습니다.");
        }
        return db.sql("""
                UPDATE submission_solution_strategy_feedback AS f
                   SET claim_token = NULL, claim_expires_at = NULL,
                       score = :score, feedback = :feedback, created_at = clock_timestamp()
                  FROM submission_solution_versions v
                 WHERE f.submission_id = v.submission_id AND v.owner_user_id = :owner AND v.problem_id = :problem
                   AND v.version = :version AND f.claim_token = :token AND f.claim_expires_at > clock_timestamp()
                RETURNING f.score, f.feedback, f.created_at AS feedback_created_at
                """).param("owner", ownerId).param("problem", problemId).param("version", version)
                .param("token", token).param("score", score).param("feedback", feedback)
                .query((rs, row) -> readFeedback(rs)).optional().orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.CONFLICT, "이 전략 피드백 요청이 만료됐습니다."));
    }

    public void release(long ownerId, long problemId, int version, UUID token) {
        db.sql("""
                DELETE FROM submission_solution_strategy_feedback f USING submission_solution_versions v
                 WHERE f.submission_id = v.submission_id AND v.owner_user_id = :owner AND v.problem_id = :problem
                   AND v.version = :version AND f.claim_token = :token
                """).param("owner", ownerId).param("problem", problemId).param("version", version)
                .param("token", token).update();
    }

    private static StrategyFeedback readFeedback(ResultSet rs) throws SQLException {
        Integer score = rs.getObject("score", Integer.class);
        return score == null ? null : new StrategyFeedback(score, rs.getString("feedback"),
                rs.getObject("feedback_created_at", OffsetDateTime.class));
    }

    private static void requireVersion(long problemId, int version) {
        if (problemId < 1 || version < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "문제 ID와 버전 번호는 양의 정수여야 합니다.");
        }
    }
}
