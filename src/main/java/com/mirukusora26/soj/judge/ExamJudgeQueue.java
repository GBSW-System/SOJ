package com.mirukusora26.soj.judge;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.transaction.support.TransactionTemplate;

/** 시험 답안 전용 큐. 연습 알림·추천·풀이 기록을 생성하지 않으며 학생 코드나 채점 로그를 출력하지 않는다. */
final class ExamJudgeQueue {
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int leaseSeconds;

    ExamJudgeQueue(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx, int leaseSeconds) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.leaseSeconds = leaseSeconds;
    }

    Optional<JudgeQueue.Job> claim(String judge, Set<String> problems, Set<String> languages) {
        return jdbc.query("""
                WITH candidate AS (
                    SELECT a.id FROM exam_attempts a JOIN exam_submissions s ON s.id=a.submission_id
                    WHERE a.status='PENDING' AND a.available_at<=statement_timestamp()
                      AND ('exam'||s.problem_id||'r'||s.revision)=ANY(:problems)
                      AND s.language=ANY(:languages)
                    ORDER BY a.available_at,a.id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                ), claimed AS (
                    UPDATE exam_attempts a SET status='RUNNING',judge_id=:judge,started_at=clock_timestamp(),
                        lease_expires_at=clock_timestamp()+:lease*INTERVAL '1 second'
                    FROM candidate c WHERE a.id=c.id RETURNING a.id,a.submission_id,a.attempt_no
                )
                SELECT a.id,a.attempt_no,s.problem_id,s.revision,s.language,s.source_code,
                    p.time_limit_ms,p.memory_limit_kib,
                    ARRAY(SELECT case_no FROM exam_test_cases WHERE problem_id=p.id ORDER BY case_no) case_numbers
                FROM claimed a JOIN exam_submissions s ON s.id=a.submission_id JOIN exam_problems p ON p.id=s.problem_id
                """, Map.of("judge", judge, "lease", leaseSeconds,
                "problems", new SqlArrayValue("text", problems.toArray()),
                "languages", new SqlArrayValue("varchar", languages.toArray())), (rs, n) -> {
            var cases = rs.getArray("case_numbers");
            try {
                return new JudgeQueue.Job(rs.getLong("id"), rs.getLong("problem_id"), rs.getInt("revision"),
                        rs.getInt("attempt_no"), rs.getString("language"), rs.getString("source_code"),
                        rs.getInt("time_limit_ms"), rs.getInt("memory_limit_kib"),
                        Arrays.asList((Integer[]) cases.getArray()), true);
            } finally {
                cases.free();
            }
        }).stream().findFirst();
    }

    boolean renew(long id, String judge) {
        return jdbc.update("""
                UPDATE exam_attempts SET lease_expires_at=clock_timestamp()+:lease*INTERVAL '1 second'
                WHERE id=:id AND status='RUNNING' AND judge_id=:judge AND lease_expires_at>clock_timestamp()
                """, Map.of("id", id, "lease", leaseSeconds, "judge", judge)) == 1;
    }

    void finish(long id, String judge, String verdict) {
        complete(id, judge, verdict, false);
    }

    void recoverExpired() {
        jdbc.queryForList("""
                SELECT id FROM exam_attempts WHERE status='RUNNING' AND lease_expires_at<=statement_timestamp()
                ORDER BY lease_expires_at,id LIMIT 100
                """, Map.of(), Long.class).forEach(id -> retry(id, "", true));
    }

    void retry(long id, String judge, boolean expired) {
        complete(id, judge, "IE", expired);
    }

    private void complete(long id, String judge, String verdict, boolean expired) {
        // 매 재시도마다 새 시도 ID를 배정한다. 늦게 도착한 과거 응답은 소유권 및 만료 검사에서 제외된다.
        tx.executeWithoutResult(ignored -> jdbc.update("""
                WITH done AS (
                    UPDATE exam_attempts a SET status='FINISHED',verdict=:verdict,
                        lease_expires_at=NULL,finished_at=clock_timestamp()
                    WHERE a.id=:id AND a.status='RUNNING' AND (
                        (:expired AND a.lease_expires_at<=clock_timestamp()) OR
                        (NOT :expired AND a.judge_id=:judge AND a.lease_expires_at>clock_timestamp()))
                    RETURNING a.submission_id,a.attempt_no,a.retry_no
                ), retried AS (
                    INSERT INTO exam_attempts (submission_id,attempt_no,retry_no,available_at)
                    SELECT submission_id,attempt_no+1,retry_no+1,clock_timestamp()+(retry_no+1)*INTERVAL '3 seconds'
                    FROM done WHERE :verdict='IE' AND retry_no<2
                )
                UPDATE exam_candidates c SET grade_revision=grade_revision+1
                FROM done d JOIN exam_submissions s ON s.id=d.submission_id
                WHERE c.exam_id=s.exam_id AND c.user_id=s.user_id
                """, Map.of("id", id, "judge", judge, "verdict", verdict, "expired", expired)));
    }
}
