package com.mirukusora26.soj.exam;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 시험용 요청과 응답. 시험지·채점 자료·답안은 목록이나 성적부에 포함되지 않는다. */
final class ExamModel {
    private ExamModel() {}

    record GroupInput(String name, List<Long> groupIds, List<Long> userIds, List<Long> excludeUserIds, String mode, Boolean inviteOnly) {}
    record Group(long id, String name, String mode, boolean inviteOnly) {}
    record GroupView(long id, String name, String mode, List<Member> items, boolean inviteOnly, java.util.Set<Long> acceptedUserIds) {}
    record Member(long userId, String name) {}
    record DirectoryPage(String selectionId, List<Member> items, Long nextAfterId) {}
    record Draft(long groupId, String title, String notice, OffsetDateTime startsAt, OffsetDateTime endsAt,
                 int attemptLimit, List<String> languages, List<Question> problems) {}
    record Question(String title, String statement, String inputDescription, String outputDescription,
                    int points, int timeLimitMs, int memoryLimitKib, List<TestCase> testCases) {}
    record TestCase(byte[] inputBase64, byte[] outputBase64) {}
    record Problem(long id, int revision, String title, String statement, String inputDescription,
                   String outputDescription, int points, int timeLimitMs, int memoryLimitKib) {}
    record Info(long id, long groupId, String title, String notice, OffsetDateTime startsAt, OffsetDateTime endsAt,
                int attemptLimit, List<String> languages, int totalPoints, boolean scheduled, boolean released,
                OffsetDateTime closedAt) {}
    record Paper(long id, Info exam, List<Problem> problems) {}
    record Answer(long problemId, String language, String sourceCode) {
        @Override public String toString() { return "Answer[redacted]"; }
    }
    record Receipt(long id, long problemId, String language, OffsetDateTime submittedAt) {}
    record Accepted(Receipt receipt, boolean replay) {}
    record Release(Boolean released) {}
    record Adjustment(long userId, int extraAttempts, int extraMinutes, String reason) {}
    record Close(String reason) {}
    record Change(String action, Long userId, Long submissionId, Integer extraMinutes, Integer extraAttempts,
                  String reason, OffsetDateTime changedAt) {}
    record Mark(long userId, Integer score, int attempts, OffsetDateTime adjustedEndsAt) {}
    record Gradebook(long examId, long teacherId, OffsetDateTime startsAt, OffsetDateTime endsAt, int totalPoints,
                     long revision, boolean published, List<Mark> items) {}
    record Grade(long userId, long examId, Integer score, boolean published, long revision, int totalPoints, int attempts) {}
    record Verdict(long id, long userId, long problemId, String language, OffsetDateTime submittedAt,
                   int attemptNo, String status, String verdict) {}
    record Results(long examId, long revision, boolean published, List<Mark> items, List<Verdict> submissions) {}
    record Result(long userId, long examId, Integer score, int totalPoints, long revision, List<Verdict> submissions) {}

    static void check(boolean condition, String message) {
        if (!condition) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "시험 접근 권한이 없습니다.");
    }

    static boolean valid(String value, int length, boolean required) {
        return value != null && (!required || !value.isBlank()) && value.length() <= length && value.indexOf(0) < 0;
    }

    static void validate(Draft draft) {
        check(valid(draft.title(), 160, true) && valid(draft.notice(), 8000, false), "제목과 공지를 확인하세요.");
        check(draft.startsAt() != null && draft.endsAt() != null && draft.startsAt().isBefore(draft.endsAt())
                && draft.startsAt().getYear() >= 2000 && draft.endsAt().getYear() <= 9999, "시험 기간을 확인하세요.");
        check(draft.attemptLimit() > 0 && draft.attemptLimit() <= 100, "문제별 허용 횟수는 1~100입니다.");
        check(draft.languages() != null && !draft.languages().isEmpty() && draft.languages().size() <= 32
                && draft.languages().stream().allMatch(s -> s != null && s.matches("[A-Z][A-Z0-9]{0,15}")),
                "허용 언어를 확인하세요.");
        check(draft.problems() != null && !draft.problems().isEmpty() && draft.problems().size() <= 30,
                "문제는 1~30개까지 등록할 수 있습니다.");
        for (Question q : draft.problems()) {
            check(q != null && valid(q.title(), 160, true) && valid(q.statement(), 65536, true)
                    && valid(q.inputDescription(), 16384, false) && valid(q.outputDescription(), 16384, false)
                    && q.points() > 0 && q.points() <= 10000 && q.timeLimitMs() > 0 && q.timeLimitMs() <= 30000
                    && q.memoryLimitKib() > 0 && q.memoryLimitKib() <= 1048576, "문제와 배점·제한을 확인하세요.");
            check(q.testCases() != null && !q.testCases().isEmpty() && q.testCases().size() <= 100
                    && q.testCases().stream().allMatch(t -> t != null && t.inputBase64() != null
                    && t.inputBase64().length <= 1048576 && t.outputBase64() != null
                    && t.outputBase64().length <= 1048576), "문제별 채점 자료를 확인하세요.");
        }
    }
}
