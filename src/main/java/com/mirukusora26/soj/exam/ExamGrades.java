package com.mirukusora26.soj.exam;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.mirukusora26.soj.exam.ExamModel.*;

/** 성적부 버전과 점수를 동일한 PostgreSQL 스냅샷에서 읽고 공개 전 학생 조회는 점수 계산도 생략한다. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class ExamGrades {
    private final JdbcClient db;

    ExamGrades(JdbcClient db) { this.db = db; }

    private record Header(long teacherId, OffsetDateTime startsAt, OffsetDateTime endsAt, int totalPoints,
                          long revision, boolean published) {}

    private Header header(long exam) {
        // 시험 전체 행에 제출·완료가 몰리지 않게 응시자별 증가량을 합산한다.
        return db.sql("""
                SELECT g.teacher_id,e.starts_at,e.ends_at,e.total_points,
                       (e.revision + (SELECT sum(grade_revision) FROM exam_candidates WHERE exam_id=e.id))::bigint AS revision,
                       e.released AS published
                FROM exams e JOIN exam_groups g ON g.id=e.group_id
                WHERE e.id=:exam AND scheduled_at IS NOT NULL
                """).param("exam", exam).query(Header.class).optional().orElseThrow(ExamModel::forbidden);
    }

    private List<Mark> marks(long exam, long user) {
        return db.sql("""
                WITH per_problem AS (
                    SELECT s.user_id,s.problem_id,count(*) AS attempts,
                           bool_or(a.status<>'FINISHED' OR a.verdict='IE') AS pending,
                           bool_or(a.verdict='AC') AS accepted
                    FROM exam_submissions s
                    JOIN LATERAL (
                        SELECT status,verdict FROM exam_attempts WHERE submission_id=s.id ORDER BY attempt_no DESC LIMIT 1
                    ) a ON true
                    WHERE s.exam_id=:exam AND (:user=0 OR s.user_id=:user)
                    GROUP BY s.user_id,s.problem_id
                )
                SELECT c.user_id,CASE WHEN sum(p.attempts) IS NULL OR bool_or(p.pending) THEN NULL
                          ELSE sum(CASE WHEN p.accepted THEN q.points ELSE 0 END)::integer END AS score,
                       COALESCE(sum(p.attempts),0)::integer AS attempts,
                       LEAST(e.closed_at,e.ends_at+c.extra_minutes*INTERVAL '1 minute') AS adjusted_ends_at
                FROM exam_candidates c JOIN exams e ON e.id=c.exam_id
                LEFT JOIN per_problem p ON p.user_id=c.user_id
                LEFT JOIN exam_problems q ON q.id=p.problem_id
                WHERE c.exam_id=:exam AND (:user=0 OR c.user_id=:user)
                GROUP BY c.user_id,c.extra_minutes,e.closed_at,e.ends_at ORDER BY c.user_id
                """).param("exam", exam).param("user", user).query(Mark.class).list();
    }

    private List<Verdict> verdicts(long exam, long user) {
        return db.sql("""
                SELECT s.id,s.user_id,s.problem_id,s.language,s.submitted_at,a.attempt_no,a.status,a.verdict
                FROM exam_submissions s JOIN LATERAL (
                    SELECT attempt_no,status,verdict FROM exam_attempts WHERE submission_id=s.id
                    ORDER BY attempt_no DESC LIMIT 1
                ) a ON true WHERE s.exam_id=:exam AND (:user=0 OR s.user_id=:user) ORDER BY s.id
                """).param("exam", exam).param("user", user).query(Verdict.class).list();
    }

    Gradebook book(long owner, long exam) {
        var h = header(exam);
        if (h.teacherId() != owner) throw forbidden();
        return new Gradebook(exam, owner, h.startsAt(), h.endsAt(), h.totalPoints(), h.revision(),
                h.published(), marks(exam, 0));
    }

    Results results(long owner, long exam) {
        var book = book(owner, exam);
        return new Results(exam, book.revision(), book.published(), book.items(), verdicts(exam, 0));
    }

    Grade grade(long user, long exam) {
        var h = header(exam);
        if (!h.published()) return new Grade(user, exam, null, false, h.revision(), h.totalPoints(), 0);
        var mark = marks(exam, user).stream().findFirst().orElseThrow(ExamModel::forbidden);
        return new Grade(user, exam, mark.score(), true, h.revision(), h.totalPoints(), mark.attempts());
    }

    Result result(long user, long exam) {
        var grade = grade(user, exam);
        if (!grade.published()) throw forbidden();
        return new Result(user, exam, grade.score(), grade.totalPoints(), grade.revision(), verdicts(exam, user));
    }
}
