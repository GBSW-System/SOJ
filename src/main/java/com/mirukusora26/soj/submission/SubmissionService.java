package com.mirukusora26.soj.submission;

import com.mirukusora26.soj.judge.JudgeWorkAvailable;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class SubmissionService {
    private static final String SUMMARY = """
            SELECT s.id, s.problem_id, s.problem_revision_no, s.language, s.submitted_at,
                   j.attempt_no, j.status, j.verdict, j.time_ms, j.memory_kib, j.started_at, j.finished_at
              FROM submissions s
              LEFT JOIN LATERAL (
                    SELECT attempt_no, status, verdict, time_ms, memory_kib, started_at, finished_at
                      FROM judge_attempts WHERE submission_id = s.id ORDER BY attempt_no DESC LIMIT 1
              ) j ON true
            """;

    private final JdbcClient db;
    private final ApplicationEventPublisher events;

    SubmissionService(JdbcClient db, ApplicationEventPublisher events) {
        this.db = db;
        this.events = events;
    }

    record Created(long id, int solutionVersion, boolean created) {}
    record Attempt(int attemptNo, String status, String verdict, Integer timeMs, Integer memoryKib,
                   OffsetDateTime startedAt, OffsetDateTime finishedAt) {}
    record Summary(long id, long problemId, int problemRevision, String language,
                   OffsetDateTime submittedAt, Attempt latestAttempt) {}
    record Page(List<Summary> items, Long nextBeforeId) {}
    record Source(long submissionId, String language, String sourceCode) {}
    record CaseResult(int caseNo, String verdict, Integer timeMs, Integer memoryKib) {}
    record AttemptDetail(Attempt attempt, String compileLog, List<CaseResult> testCases) {}

    private record SavedSubmission(long id, long problemId, String language, String code, String decompositionStrategy,
                                   int solutionVersion) {}
    private record PublishedRevision(int number, boolean hasCases) {}
    private record RejudgeTarget(long problemId, int revision, String language, boolean hasSource, boolean hasCases) {}
    private record AttemptRow(long id, Attempt attempt, String compileLog) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Created create(long userId, long problemId, String language, String code, String decompositionStrategy,
                          UUID requestKey) {
        if (requestKey != null) {
            var existing = byRequestKey(userId, requestKey);
            if (existing.isPresent()) {
                return replay(existing.get(), problemId, language, code, decompositionStrategy);
            }
        }

        var published = db.sql("""
                SELECT p.published_revision_no, EXISTS (
                    SELECT 1 FROM problem_test_cases c
                     WHERE c.problem_id = p.id AND c.revision_no = p.published_revision_no
                ) AS has_cases FROM problems p
                 WHERE p.id = :problem AND p.published_revision_no IS NOT NULL FOR SHARE OF p
                """).param("problem", problemId).query((rs, row) -> new PublishedRevision(
                rs.getInt("published_revision_no"), rs.getBoolean("has_cases"))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "게시된 문제가 없습니다."));
        if (!published.hasCases()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "게시된 문제에 채점 데이터가 없습니다.");
        }
        int revision = published.number();

        boolean allowed = db.sql("""
                SELECT 1 FROM problem_revision_languages
                 WHERE problem_id = :problem AND revision_no = :revision AND language = :language FOR KEY SHARE
                """).param("problem", problemId).param("revision", revision).param("language", language)
                .query(Integer.class).optional().isPresent();
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "이 문제에서 허용하는 언어가 아닙니다.");
        }

        var inserted = db.sql("""
                INSERT INTO submissions (submitter_user_id, problem_id, problem_revision_no, language, request_key)
                VALUES (:owner, :problem, :revision, :language, :requestKey)
                ON CONFLICT (submitter_user_id, request_key) DO NOTHING RETURNING id
                """).param("owner", userId).param("problem", problemId).param("revision", revision)
                .param("language", language).param("requestKey", requestKey, Types.OTHER)
                .query(Long.class).optional();
        if (inserted.isEmpty()) {
            var existing = byRequestKey(userId, requestKey).orElseThrow();
            return replay(existing, problemId, language, code, decompositionStrategy);
        }

        long id = inserted.get();
        db.sql("""
                INSERT INTO submission_sources (submission_id, source_code, decomposition_strategy)
                VALUES (:id, :code, :strategy)
                """).param("id", id).param("code", code).param("strategy", decompositionStrategy).update();
        addAttempt(id, problemId, revision, 1, language);
        int version = db.sql("SELECT version FROM submission_solution_versions WHERE submission_id = :id")
                .param("id", id).query(Integer.class).single();
        return new Created(id, version, true);
    }

    private Optional<SavedSubmission> byRequestKey(long userId, UUID requestKey) {
        return db.sql("""
                SELECT s.id, s.problem_id, s.language, src.source_code, src.decomposition_strategy, v.version
                  FROM submissions s
                  JOIN submission_sources src ON src.submission_id = s.id
                  JOIN submission_solution_versions v ON v.submission_id = s.id
                 WHERE s.submitter_user_id = :owner AND s.request_key = :requestKey
                """).param("owner", userId).param("requestKey", requestKey)
                .query((rs, row) -> new SavedSubmission(rs.getLong("id"), rs.getLong("problem_id"),
                        rs.getString("language"), rs.getString("source_code"), rs.getString("decomposition_strategy"),
                        rs.getInt("version"))).optional();
    }

    private Created replay(SavedSubmission existing, long problemId, String language, String code,
                           String decompositionStrategy) {
        if (existing.problemId() != problemId || !existing.language().equals(language) || !existing.code().equals(code)
                || !existing.decompositionStrategy().equals(decompositionStrategy)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "같은 요청 키에 다른 제출 내용이 있습니다.");
        }
        return new Created(existing.id(), existing.solutionVersion(), false);
    }

    Page list(long userId, Long beforeId, Long problemId, String status, String verdict, int limit) {
        // 사용 중인 필터만 고정 SQL로 붙이면 재사용된 쿼리 계획도 커서·문제 인덱스를 사용할 수 있다.
        var sql = new StringBuilder(SUMMARY).append("WHERE s.submitter_user_id = :owner");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("owner", userId);
        parameters.put("limit", limit + 1);
        if (beforeId != null) {
            sql.append(" AND s.id < :beforeId");
            parameters.put("beforeId", beforeId);
        }
        if (problemId != null) {
            sql.append(" AND s.problem_id = :problem");
            parameters.put("problem", problemId);
        }
        if (status != null) {
            sql.append(" AND j.status = :status");
            parameters.put("status", status);
        }
        if (verdict != null) {
            sql.append(" AND j.verdict = :verdict");
            parameters.put("verdict", verdict);
        }
        var rows = db.sql(sql.append(" ORDER BY s.id DESC LIMIT :limit").toString()).params(parameters)
                .query((rs, row) -> summary(rs)).list();
        if (rows.size() <= limit) {
            return new Page(rows, null);
        }
        return new Page(List.copyOf(rows.subList(0, limit)), rows.get(limit - 1).id());
    }

    Summary get(long userId, long id) {
        return db.sql(SUMMARY + "WHERE s.submitter_user_id = :owner AND s.id = :id")
                .param("owner", userId).param("id", id).query((rs, row) -> summary(rs)).optional()
                .orElseThrow(SubmissionService::notFound);
    }

    Source source(long userId, long id) {
        return db.sql("""
                SELECT s.id, s.language, src.source_code FROM submissions s
                  JOIN submission_sources src ON src.submission_id = s.id
                 WHERE s.submitter_user_id = :owner AND s.id = :id
                """).param("owner", userId).param("id", id)
                .query((rs, row) -> new Source(rs.getLong("id"), rs.getString("language"),
                        rs.getString("source_code"))).optional().orElseThrow(SubmissionService::notFound);
    }

    List<Attempt> attempts(long userId, long id) {
        boolean owned = db.sql("SELECT EXISTS (SELECT 1 FROM submissions WHERE id = :id AND submitter_user_id = :owner)")
                .param("id", id).param("owner", userId).query(Boolean.class).single();
        if (!owned) {
            throw notFound();
        }
        return db.sql("""
                SELECT a.* FROM judge_attempts a JOIN submissions s ON s.id = a.submission_id
                 WHERE s.id = :id AND s.submitter_user_id = :owner ORDER BY a.attempt_no DESC
                """).param("id", id).param("owner", userId).query((rs, row) -> attempt(rs)).list();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AttemptDetail attemptDetail(long userId, long id, int attemptNo) {
        var row = db.sql("""
                SELECT a.* FROM judge_attempts a JOIN submissions s ON s.id = a.submission_id
                 WHERE s.id = :id AND s.submitter_user_id = :owner AND a.attempt_no = :attemptNo
                """).param("id", id).param("owner", userId).param("attemptNo", attemptNo)
                .query((rs, index) -> new AttemptRow(rs.getLong("id"), attempt(rs), rs.getString("compile_log")))
                .optional().orElseThrow(SubmissionService::notFound);
        var cases = db.sql("""
                SELECT case_no, verdict, time_ms, memory_kib
                  FROM judge_case_results WHERE attempt_id = :id ORDER BY case_no
                """).param("id", row.id()).query((rs, index) -> new CaseResult(rs.getInt("case_no"),
                rs.getString("verdict"), rs.getObject("time_ms", Integer.class),
                rs.getObject("memory_kib", Integer.class))).list();
        return new AttemptDetail(row.attempt(), row.compileLog(), cases);
    }

    @Transactional
    public int rejudge(long id) {
        // 워커의 재시도와 동일하게 제출 행을 먼저 잠근다.
        var target = db.sql("""
                SELECT s.problem_id, s.problem_revision_no, s.language,
                       EXISTS (SELECT 1 FROM submission_sources src WHERE src.submission_id = s.id) AS has_source,
                       EXISTS (SELECT 1 FROM problem_test_cases c WHERE c.problem_id = s.problem_id
                               AND c.revision_no = s.problem_revision_no) AS has_cases
                  FROM submissions s WHERE s.id = :id FOR UPDATE OF s
                """).param("id", id).query((rs, row) -> new RejudgeTarget(rs.getLong("problem_id"),
                rs.getInt("problem_revision_no"), rs.getString("language"),
                rs.getBoolean("has_source"), rs.getBoolean("has_cases")))
                .optional().orElseThrow(SubmissionService::notFound);
        if (!target.hasSource()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "재채점할 제출 소스가 없습니다.");
        }
        if (!target.hasCases()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "제출 당시의 채점 데이터가 없습니다.");
        }
        var latest = db.sql("""
                SELECT * FROM judge_attempts WHERE submission_id = :id ORDER BY attempt_no DESC LIMIT 1 FOR UPDATE
                """).param("id", id).query((rs, row) -> attempt(rs)).optional();
        if (latest.isPresent() && !"FINISHED".equals(latest.get().status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 대기 중이거나 채점 중입니다.");
        }
        int next = latest.map(attempt -> Math.addExact(attempt.attemptNo(), 1)).orElse(1);
        addAttempt(id, target.problemId(), target.revision(), next, target.language());
        return next;
    }

    private void addAttempt(long id, long problemId, int revision, int attemptNo, String language) {
        db.sql("""
                INSERT INTO judge_attempts (submission_id, problem_id, problem_revision_no, attempt_no)
                VALUES (:id, :problem, :revision, :attemptNo)
                """).param("id", id).param("problem", problemId).param("revision", revision)
                .param("attemptNo", attemptNo).update();
        events.publishEvent(new JudgeWorkAvailable(problemId, revision, language));
    }

    private static Summary summary(ResultSet rs) throws SQLException {
        return new Summary(rs.getLong("id"), rs.getLong("problem_id"), rs.getInt("problem_revision_no"),
                rs.getString("language"), rs.getObject("submitted_at", OffsetDateTime.class),
                rs.getObject("attempt_no", Integer.class) == null ? null : attempt(rs));
    }

    private static Attempt attempt(ResultSet rs) throws SQLException {
        return new Attempt(rs.getInt("attempt_no"), rs.getString("status"), rs.getString("verdict"),
                rs.getObject("time_ms", Integer.class), rs.getObject("memory_kib", Integer.class),
                rs.getObject("started_at", OffsetDateTime.class), rs.getObject("finished_at", OffsetDateTime.class));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "제출 또는 채점 기록을 찾을 수 없습니다.");
    }
}
