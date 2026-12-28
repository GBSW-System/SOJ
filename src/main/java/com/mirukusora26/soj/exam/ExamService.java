package com.mirukusora26.soj.exam;

import com.mirukusora26.soj.judge.JudgeWorkAvailable;
import com.mirukusora26.soj.problem.DmojProblemPackages;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static com.mirukusora26.soj.exam.ExamModel.*;

/** 타 서비스 호출을 마친 뒤 시작하는 짧은 시험 트랜잭션. 채점은 항상 커밋 뒤에 시작한다. */
@Service
class ExamService {
    private final JdbcClient db;
    private final JdbcTemplate batch;
    private final ApplicationEventPublisher events;
    private final DmojProblemPackages packages;

    ExamService(JdbcClient db, JdbcTemplate batch, ApplicationEventPublisher events, DmojProblemPackages packages) {
        this.db = db;
        this.batch = batch;
        this.events = events;
        this.packages = packages;
    }

    @Transactional
    Paper create(long owner, Draft draft) {
        validate(draft);
        int languages = db.sql("SELECT count(*) FROM languages WHERE code IN (:codes)")
                .param("codes", draft.languages()).query(Integer.class).single();
        check(languages == draft.languages().size(), "미지원 언어 또는 중복 언어입니다.");
        long id = db.sql("""
                INSERT INTO exams (group_id,title,notice,starts_at,ends_at,attempt_limit,languages,total_points)
                SELECT id,:title,:notice,:start,:end,:attempts,string_to_array(:langs,','),:points
                FROM exam_groups WHERE id=:group AND teacher_id=:owner RETURNING id
                """).param("group", draft.groupId()).param("owner", owner).param("title", draft.title())
                .param("notice", draft.notice()).param("start", draft.startsAt()).param("end", draft.endsAt())
                .param("attempts", draft.attemptLimit()).param("langs", String.join(",", draft.languages()))
                .param("points", draft.problems().stream().mapToInt(Question::points).sum())
                .query(Long.class).optional().orElseThrow(ExamModel::forbidden);
        for (Question q : draft.problems()) {
            long problem = db.sql("""
                    INSERT INTO exam_problems (exam_id,title,statement,input_description,output_description,
                                               points,time_limit_ms,memory_limit_kib)
                    VALUES (:exam,:title,:statement,:input,:output,:points,:time,:memory) RETURNING id
                    """).param("exam", id).param("title", q.title()).param("statement", q.statement())
                    .param("input", q.inputDescription()).param("output", q.outputDescription())
                    .param("points", q.points()).param("time", q.timeLimitMs()).param("memory", q.memoryLimitKib())
                    .query(Long.class).single();
            batch.batchUpdate("""
                    INSERT INTO exam_test_cases (problem_id,case_no,input_data,expected_output) VALUES (?,?,?,?)
                    """, java.util.stream.IntStream.range(0, q.testCases().size()).mapToObj(i -> new Object[] {
                            problem, i + 1, q.testCases().get(i).inputBase64(), q.testCases().get(i).outputBase64()
                    }).toList());
        }
        return paper(lock(id, owner));
    }

    private Info lock(long exam, long owner) {
        return db.sql("""
                SELECT e.*,array_to_string(e.languages, ',') AS lang
                FROM exams e JOIN exam_groups g ON g.id=e.group_id
                WHERE e.id=:exam AND g.teacher_id=:owner FOR UPDATE OF e
                """).param("exam", exam).param("owner", owner).query((rs, n) -> ExamAccess.info(rs, false))
                .optional().orElseThrow(ExamModel::forbidden);
    }

    private Paper paper(Info info) {
        var questions = db.sql("""
                SELECT id,revision,title,statement,input_description,output_description,points,time_limit_ms,memory_limit_kib
                FROM exam_problems WHERE exam_id=:exam ORDER BY id
                """).param("exam", info.id()).query(Problem.class).list();
        return new Paper(info.id(), info, questions);
    }

    @Transactional
    Info publish(long owner, long exam, List<Member> roster) {
        var info = lock(exam, owner);
        require(!info.scheduled() && !roster.isEmpty(), "미공지 시험과 한 명 이상의 응시자가 필요합니다.");
        require(db.sql("SELECT ends_at > clock_timestamp() FROM exams WHERE id=:exam").param("exam", exam)
                .query(Boolean.class).single(), "종료 시간이 지났습니다.");
        try {
            packages.prepareExam(exam);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "격리된 채점 자료를 준비할 수 없습니다.");
        }
        batch.batchUpdate("INSERT INTO exam_candidates (exam_id,user_id) VALUES (?,?)", roster, 500,
                (ps, m) -> { ps.setLong(1, exam); ps.setLong(2, m.userId()); });
        db.sql("UPDATE exams SET scheduled_at=clock_timestamp(),revision=revision+1 WHERE id=:exam")
                .param("exam", exam).update();
        audit(owner, exam, "PUBLISH", null);
        return lock(exam, owner);
    }

    @Transactional
    Info close(long owner, long exam, String reason) {
        var info = lock(exam, owner);
        require(info.scheduled() && info.closedAt() == null, "시험이 공지되지 않았거나 이미 종료되었습니다.");
        check(valid(reason, 500, true), "조기 마감 사유가 필요합니다.");
        require(db.sql("""
                UPDATE exams SET closed_at=clock_timestamp(),revision=revision+1
                WHERE id=:exam AND NOT released AND starts_at<=clock_timestamp() AND ends_at>clock_timestamp()
                """).param("exam", exam).update() == 1, "시험 진행 중에만 조기 마감할 수 있습니다.");
        audit(owner, exam, "CLOSE", reason);
        return lock(exam, owner);
    }

    @Transactional
    Info adjust(long owner, long exam, Adjustment change) {
        var info = lock(exam, owner);
        require(info.scheduled() && !info.released() && info.closedAt() == null, "공지된 미공개 시험이 필요합니다.");
        check(change.extraAttempts() >= 0 && change.extraAttempts() <= 100 && change.extraMinutes() >= 0
                && change.extraMinutes() <= 10080 && change.extraAttempts() + change.extraMinutes() > 0
                && valid(change.reason(), 500, true), "추가 기회·시간과 사유를 확인하세요.");
        var args = Map.of("exam", exam, "owner", owner, "user", change.userId(), "attempts", change.extraAttempts(),
                "minutes", change.extraMinutes(), "reason", change.reason());
        require(db.sql("""
                UPDATE exam_candidates SET extra_attempts=extra_attempts+:attempts,extra_minutes=extra_minutes+:minutes,
                    grade_revision=grade_revision+1
                WHERE exam_id=:exam AND user_id=:user AND extra_attempts+:attempts<=100 AND extra_minutes+:minutes<=10080
                """).params(args).update() == 1, "응시자 또는 누적 추가 한도를 확인하세요.");
        db.sql("""
                INSERT INTO exam_changes (exam_id,teacher_id,action,user_id,extra_minutes,extra_attempts,reason)
                VALUES (:exam,:owner,'ADJUST',:user,:minutes,:attempts,:reason)
                """).params(args).update();
        return info;
    }

    @Transactional
    Info release(long owner, long exam, boolean release) {
        var info = lock(exam, owner);
        require(info.scheduled(), "미공지 시험입니다.");
        if (release == info.released()) return info;
        if (release) {
            require(db.sql("""
                    SELECT e.closed_at IS NOT NULL OR e.ends_at + (
                        SELECT max(extra_minutes) FROM exam_candidates WHERE exam_id=e.id
                    ) * INTERVAL '1 minute' <= clock_timestamp() FROM exams e WHERE id=:exam
                    """).param("exam", exam).query(Boolean.class).single(), "추가 시간을 포함한 시험 종료 후 공개하세요.");
            require(!db.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM exam_submissions s JOIN LATERAL (
                            SELECT status,verdict FROM exam_attempts WHERE submission_id=s.id ORDER BY attempt_no DESC LIMIT 1
                        ) a ON true WHERE s.exam_id=:exam AND (a.status<>'FINISHED' OR a.verdict='IE'))
                    """).param("exam", exam).query(Boolean.class).single(), "미채점 또는 채점기 오류가 남아 있습니다.");
        }
        db.sql("UPDATE exams SET released=:release,revision=revision+1 WHERE id=:id")
                .param("release", release).param("id", exam).update();
        audit(owner, exam, release ? "RELEASE" : "WITHDRAW", null);
        return lock(exam, owner);
    }

    private void audit(long owner, long exam, String action, String reason) {
        db.sql("INSERT INTO exam_changes (exam_id,teacher_id,action,reason) VALUES (:exam,:owner,:action,:reason)")
                .param("exam", exam).param("owner", owner).param("action", action).param("reason", reason).update();
    }

    List<Change> changes(long exam) {
        return db.sql("""
                SELECT action,user_id,submission_id,extra_minutes,extra_attempts,reason,changed_at
                FROM exam_changes WHERE exam_id=:exam ORDER BY id DESC
                """).param("exam", exam).query(Change.class).list();
    }

    // 응시자마다 독립적으로 직렬화한다. 조기 종료나 공개 변경은 시험 행의 배타 락으로 제출과 순서가 정해진다.
    private record Seat(Info info, OffsetDateTime enteredAt) {}

    private Seat seat(long exam, long user) {
        return db.sql("""
                SELECT e.*,array_to_string(e.languages, ',') AS lang,c.extra_minutes,c.extra_attempts,c.entered_at
                FROM exam_candidates c JOIN exams e ON e.id=c.exam_id
                WHERE c.exam_id=:exam AND c.user_id=:user AND e.scheduled_at IS NOT NULL
                FOR SHARE OF e FOR UPDATE OF c
                """).param("exam", exam).param("user", user).query((rs, n) ->
                new Seat(ExamAccess.info(rs, true), rs.getObject("entered_at", OffsetDateTime.class)))
                .optional().orElseThrow(ExamModel::forbidden);
    }

    private static void window(Info info, OffsetDateTime received) {
        require(!info.released() && info.closedAt() == null && !received.isBefore(info.startsAt())
                && received.isBefore(info.endsAt()), "시험 시간이 아닙니다.");
    }

    @Transactional
    Paper enter(long user, long exam, OffsetDateTime received) {
        var seat = seat(exam, user);
        window(seat.info(), received);
        if (seat.enteredAt() == null) {
            db.sql("UPDATE exam_candidates SET entered_at=:at WHERE exam_id=:exam AND user_id=:user")
                    .param("at", received).param("exam", exam).param("user", user).update();
        }
        return paper(seat.info());
    }

    @Transactional
    Accepted submit(long user, long exam, OffsetDateTime received, Answer answer, UUID key) {
        check(valid(answer.language(), 16, true) && valid(answer.sourceCode(), 65536, true)
                && StandardCharsets.UTF_8.newEncoder().canEncode(answer.sourceCode())
                && answer.sourceCode().getBytes(StandardCharsets.UTF_8).length <= 65536, "언어와 답안을 확인하세요.");
        var seat = seat(exam, user);
        Map<String,Object> args = Map.of("exam", exam, "user", user, "key", key, "question", answer.problemId(),
                "lang", answer.language(), "code", answer.sourceCode(), "at", received);
        var previous = db.sql("""
                SELECT id,problem_id,language,submitted_at,source_code=:code AS same
                FROM exam_submissions WHERE exam_id=:exam AND user_id=:user AND request_key=:key
                """).params(args).query((rs, n) -> {
                    require(rs.getBoolean("same") && rs.getLong("problem_id")==answer.problemId()
                            && rs.getString("language").equals(answer.language()), "이미 다른 답안에 사용한 요청 키입니다.");
                    return new Receipt(rs.getLong("id"), answer.problemId(), answer.language(),
                            rs.getObject("submitted_at", OffsetDateTime.class));
                }).optional();
        if (previous.isPresent()) return new Accepted(previous.get(), true);
        window(seat.info(), received);
        require(seat.enteredAt() != null && !received.isBefore(seat.enteredAt()), "먼저 시험에 입장하세요.");
        check(seat.info().languages().contains(answer.language()), "허용되지 않은 언어입니다.");
        var receipt = db.sql("""
                WITH accepted AS (
                    INSERT INTO exam_submissions (exam_id,user_id,problem_id,revision,language,request_key,source_code,submitted_at)
                    SELECT :exam,:user,p.id,p.revision,:lang,:key,:code,:at FROM exam_problems p
                    WHERE p.exam_id=:exam AND p.id=:question AND (
                        SELECT count(*) FROM exam_submissions
                        WHERE exam_id=:exam AND user_id=:user AND problem_id=:question
                    ) < :cap RETURNING id,problem_id,language,submitted_at
                ), queued AS (
                    INSERT INTO exam_attempts (submission_id,attempt_no) SELECT id,1 FROM accepted
                ), changed AS (
                    UPDATE exam_candidates SET grade_revision=grade_revision+1
                    WHERE exam_id=:exam AND user_id=:user AND EXISTS (SELECT 1 FROM accepted)
                )
                SELECT * FROM accepted
                """).params(args).param("cap", seat.info().attemptLimit()).query(Receipt.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "시험 문제 또는 제출 횟수를 확인하세요."));
        events.publishEvent(new JudgeWorkAvailable(receipt.problemId(), 1, receipt.language(), true));
        return new Accepted(receipt, false);
    }

    List<Receipt> receipts(long exam, long user) {
        return db.sql("""
                SELECT id,problem_id,language,submitted_at FROM exam_submissions
                WHERE exam_id=:exam AND user_id=:user ORDER BY id
                """).param("exam", exam).param("user", user).query(Receipt.class).list();
    }

    @Transactional
    Receipt rejudge(long owner, long exam, long submission) {
        lock(exam, owner);
        var receipt = db.sql("""
                SELECT id,problem_id,language,submitted_at FROM exam_submissions
                WHERE exam_id=:exam AND id=:id FOR UPDATE
                """).param("exam", exam).param("id", submission).query(Receipt.class).optional()
                .orElseThrow(ExamModel::forbidden);
        int next = db.sql("""
                SELECT CASE WHEN status='FINISHED' THEN attempt_no+1 ELSE 0 END
                FROM exam_attempts WHERE submission_id=:id ORDER BY attempt_no DESC LIMIT 1
                """).param("id", submission).query(Integer.class).single();
        require(next > 0, "이미 채점 중입니다.");
        db.sql("UPDATE exams SET released=false,revision=revision+1 WHERE id=:id").param("id", exam).update();
        db.sql("""
                INSERT INTO exam_changes (exam_id,teacher_id,action,submission_id)
                VALUES (:exam,:owner,'REJUDGE',:submission)
                """).param("exam", exam).param("owner", owner).param("submission", submission).update();
        db.sql("INSERT INTO exam_attempts(submission_id,attempt_no) VALUES (:id,:n)")
                .param("id", receipt.id()).param("n", next).update();
        events.publishEvent(new JudgeWorkAvailable(receipt.problemId(), 1, receipt.language(), true));
        return receipt;
    }
}
