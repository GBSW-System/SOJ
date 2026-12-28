package com.mirukusora26.soj.judge;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class JudgeQueue {
    private static final int LEASE_SECONDS = 45;
    private static final int MAX_ATTEMPTS = 3;
    private static final String ELIGIBLE_ATTEMPT = """
            a.id = :id AND a.status = 'RUNNING'
                AND ((:expired AND a.lease_expires_at <= clock_timestamp())
                    OR (NOT :expired AND a.judge_id = :judge))
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final boolean notify;
    private final ExamJudgeQueue exams;
    private final java.util.concurrent.atomic.AtomicBoolean preferExam = new java.util.concurrent.atomic.AtomicBoolean(true);

    JudgeQueue(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager,
               @Value("${soj.notifications.enabled:false}") boolean notify) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.notify = notify;
        this.exams = new ExamJudgeQueue(jdbc, transaction, LEASE_SECONDS);
    }

    Optional<Job> claim(String judge, Set<String> problems, Set<String> languages) {
        if (problems.isEmpty() || languages.isEmpty()) {
            return Optional.empty();
        }
        boolean exam = problems.stream().anyMatch(code -> code.startsWith("exam"));
        if (!exam) return practice(judge, problems, languages);
        if (problems.stream().noneMatch(code -> code.startsWith("soj"))) return exams.claim(judge, problems, languages);
        // 양쪽 작업이 밀렸을 때 한 대기열이 다른 대기열을 독점하지 않게 순서를 번갈아 가며 정한다.
        boolean first = preferExam.get();
        preferExam.compareAndSet(first, !first);
        return first ? exams.claim(judge, problems, languages).or(() -> practice(judge, problems, languages))
                : practice(judge, problems, languages).or(() -> exams.claim(judge, problems, languages));
    }

    private Optional<Job> practice(String judge, Set<String> problems, Set<String> languages) {
        // 선택 시각은 SQL 문 시작 시각으로 고정해야 대기열 인덱스에서 탐색 범위를 제한할 수 있다.
        List<Job> jobs = jdbc.query("""
                WITH candidate AS (
                    SELECT a.id FROM judge_attempts a JOIN submissions s ON s.id = a.submission_id
                    WHERE a.status = 'PENDING' AND a.available_at <= statement_timestamp()
                        AND ('soj' || a.problem_id || 'r' || a.problem_revision_no) = ANY (:problems)
                        AND s.language = ANY (:languages)
                    ORDER BY a.available_at, a.id
                    LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                ), claimed AS (
                    UPDATE judge_attempts AS a
                    SET status = 'RUNNING', judge_id = :judge, started_at = clock_timestamp(),
                        lease_expires_at = clock_timestamp() + :seconds * INTERVAL '1 second'
                    FROM candidate c WHERE a.id = c.id
                    RETURNING a.id, a.submission_id, a.problem_id, a.problem_revision_no, a.attempt_no
                )
                SELECT a.*, s.language, src.source_code, r.time_limit_ms, r.memory_limit_kib,
                    ARRAY(SELECT tc.case_no FROM problem_test_cases tc WHERE tc.problem_id = a.problem_id
                        AND tc.revision_no = a.problem_revision_no ORDER BY tc.case_no) AS case_numbers
                FROM claimed a
                JOIN submissions s ON s.id = a.submission_id
                JOIN submission_sources src ON src.submission_id = s.id
                JOIN problem_revisions r ON r.problem_id = a.problem_id AND r.revision_no = a.problem_revision_no
                """, Map.of("judge", judge, "problems", new SqlArrayValue("text", problems.toArray()),
                        "languages", new SqlArrayValue("varchar", languages.toArray()), "seconds", LEASE_SECONDS),
                (row, index) -> {
                    java.sql.Array cases = row.getArray("case_numbers");
                    try {
                        return new Job(row.getLong("id"), row.getLong("problem_id"), row.getInt("problem_revision_no"),
                                row.getInt("attempt_no"), row.getString("language"), row.getString("source_code"),
                                row.getInt("time_limit_ms"), row.getInt("memory_limit_kib"),
                                List.copyOf(Arrays.asList((Integer[]) cases.getArray())));
                    } finally {
                        cases.free();
                    }
                });
        return jobs.stream().findFirst();
    }

    boolean renew(Job job, String judge) {
        if (job.exam()) return exams.renew(job.id(), judge);
        long id = job.id();
        return jdbc.update("""
                UPDATE judge_attempts SET lease_expires_at = clock_timestamp() + :seconds * INTERVAL '1 second'
                WHERE id = :id AND status = 'RUNNING' AND judge_id = :judge AND lease_expires_at > clock_timestamp()
                """, Map.of("id", id, "judge", judge, "seconds", LEASE_SECONDS)) == 1;
    }

    void finish(Job job, String judge, String verdict, Integer timeMs, Integer memoryKib,
                String compileLog, Collection<CaseResult> cases) {
        if (job.exam()) {
            exams.finish(job.id(), judge, verdict);
            return;
        }
        transaction.executeWithoutResult(status -> {
            int updated = jdbc.update("""
                    UPDATE judge_attempts SET status = 'FINISHED', verdict = :verdict,
                        finished_at = clock_timestamp(), lease_expires_at = NULL,
                        time_ms = :timeMs, memory_kib = :memoryKib, compile_log = :compileLog
                    WHERE id = :id AND status = 'RUNNING' AND judge_id = :judge
                        AND lease_expires_at > clock_timestamp()
                    """, new MapSqlParameterSource()
                    .addValue("id", job.id()).addValue("judge", judge).addValue("verdict", verdict)
                    .addValue("timeMs", timeMs).addValue("memoryKib", memoryKib).addValue("compileLog", compileLog));
            if (updated == 1 && !cases.isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO judge_case_results
                            (attempt_id, problem_id, problem_revision_no, case_no, verdict, time_ms, memory_kib)
                        VALUES (:id, :problemId, :revision, :caseNo, :verdict, :timeMs, :memoryKib)
                        """, cases.stream().map(result -> new MapSqlParameterSource()
                        .addValue("id", job.id()).addValue("problemId", job.problemId())
                        .addValue("revision", job.revision()).addValue("caseNo", result.number())
                        .addValue("verdict", result.verdict()).addValue("timeMs", result.timeMs())
                        .addValue("memoryKib", result.memoryKib())).toArray(MapSqlParameterSource[]::new));
            }
            if (updated == 1 && notify) enqueueNotification(job.id());
        });
    }

    void retry(Job job, String judge) {
        if (job.exam()) exams.retry(job.id(), judge, false);
        else retry(job.id(), judge);
    }

    void retry(long id, String judge) {
        failAndRequeue(id, judge, false);
    }

    void recoverExpired() {
        exams.recoverExpired();
        jdbc.queryForList("""
                SELECT id FROM judge_attempts
                WHERE status = 'RUNNING' AND lease_expires_at <= statement_timestamp()
                ORDER BY lease_expires_at, id LIMIT 100
                """, Map.of(), Long.class).forEach(id -> failAndRequeue(id, "", true));
    }

    private void failAndRequeue(long id, String judge, boolean expired) {
        Map<String, Object> parameters = Map.of("id", id, "judge", judge, "expired", expired,
                "maxAttempts", MAX_ATTEMPTS);
        transaction.executeWithoutResult(status -> {
            // Manual rejudge locks the same submission before checking its attempts.
            boolean eligible = !jdbc.queryForList("""
                    SELECT s.id FROM submissions s JOIN judge_attempts a ON a.submission_id = s.id
                    WHERE %s FOR UPDATE OF s
                    """.formatted(ELIGIBLE_ATTEMPT), parameters, Long.class).isEmpty();
            if (eligible) {
                jdbc.queryForList("""
                        WITH failed AS (
                            UPDATE judge_attempts a SET status = 'FINISHED', verdict = 'IE',
                                finished_at = clock_timestamp(), lease_expires_at = NULL
                            WHERE %s
                            RETURNING id, submission_id, problem_id, problem_revision_no, attempt_no
                        ), retried AS (
                            INSERT INTO judge_attempts (submission_id, problem_id, problem_revision_no,
                                                        attempt_no, available_at)
                            SELECT submission_id, problem_id, problem_revision_no, attempt_no + 1,
                                clock_timestamp() + attempt_no * INTERVAL '3 seconds'
                            FROM failed WHERE attempt_no < :maxAttempts
                        )
                        SELECT id FROM failed WHERE attempt_no >= :maxAttempts
                        """.formatted(ELIGIBLE_ATTEMPT), parameters, Long.class)
                        .forEach(attemptId -> {
                            if (notify) enqueueNotification(attemptId);
                        });
            }
        });
    }

    private void enqueueNotification(long attemptId) {
        jdbc.update("INSERT INTO judge_notification_outbox (attempt_id) VALUES (:id) ON CONFLICT DO NOTHING",
                Map.of("id", attemptId));
    }

    static String problemCode(long problemId, int revision) {
        return problemCode(problemId, revision, false);
    }

    static String problemCode(long problemId, int revision, boolean exam) {
        return (exam ? "exam" : "soj") + problemId + "r" + revision;
    }

    record Job(long id, long problemId, int revision, int attemptNo, String language, String source,
               int timeLimitMs, int memoryLimitKib, List<Integer> caseNumbers, boolean exam) {
        Job(long id, long problemId, int revision, int attemptNo, String language, String source,
            int timeLimitMs, int memoryLimitKib, List<Integer> caseNumbers) {
            this(id, problemId, revision, attemptNo, language, source, timeLimitMs, memoryLimitKib, caseNumbers, false);
        }

        String code() {
            return problemCode(problemId, revision, exam);
        }

        @Override
        public String toString() {
            return "Job[id=" + id + ", code=" + code() + ", language=" + language + "]";
        }
    }

    record CaseResult(int number, String verdict, int timeMs, int memoryKib) {}
}
