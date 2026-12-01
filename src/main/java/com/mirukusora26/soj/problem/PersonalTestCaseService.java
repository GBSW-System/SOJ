package com.mirukusora26.soj.problem;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class PersonalTestCaseService {
    static final int MAX_TEXT_BYTES = 1024 * 1024;

    private final JdbcClient db;

    PersonalTestCaseService(JdbcClient db) {
        this.db = db;
    }

    Page list(long userId, long problemId, Long beforeId, int limit) {
        ProblemService.requirePositiveId(problemId);
        ProblemService.validatePage(beforeId, limit);
        var rows = db.sql("""
                SELECT id, problem_id, problem_revision_no, created_at
                FROM personal_test_cases
                WHERE owner_user_id = :owner AND problem_id = :problemId
                  AND (CAST(:beforeId AS bigint) IS NULL OR id < :beforeId)
                ORDER BY id DESC LIMIT :rowCount
                """).param("owner", userId).param("problemId", problemId).param("beforeId", beforeId)
                .param("rowCount", limit + 1).query((rs, row) -> new Summary(rs.getLong("id"), rs.getLong("problem_id"),
                        rs.getInt("problem_revision_no"), rs.getObject("created_at", OffsetDateTime.class))).list();
        return new Page(ProblemService.pageItems(rows, limit), rows.size() > limit ? rows.get(limit - 1).id() : null);
    }

    Detail create(long userId, long problemId, Input input) {
        ProblemService.requirePositiveId(problemId);
        if (input == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "테스트케이스의 입력과 출력을 지정하세요.");
        }
        ProblemService.validateText(input.input(), MAX_TEXT_BYTES, true, "테스트케이스 입력");
        ProblemService.validateText(input.output(), MAX_TEXT_BYTES, true, "테스트케이스 출력");
        return db.sql("""
                INSERT INTO personal_test_cases (owner_user_id, problem_id, problem_revision_no, input_text, expected_output)
                SELECT :owner, id, published_revision_no, :input, :output
                FROM problems WHERE id = :problemId AND published_revision_no IS NOT NULL
                RETURNING id, problem_id, problem_revision_no, input_text, expected_output, created_at
                """).param("owner", userId).param("problemId", problemId).param("input", input.input())
                .param("output", input.output()).query((rs, row) -> detail(rs)).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "게시된 문제를 찾을 수 없습니다."));
    }

    Detail get(long userId, long problemId, long caseId) {
        ProblemService.requirePositiveId(problemId);
        ProblemService.requirePositiveId(caseId);
        return db.sql("""
                SELECT id, problem_id, problem_revision_no, input_text, expected_output, created_at
                FROM personal_test_cases WHERE id = :id AND owner_user_id = :owner AND problem_id = :problemId
                """).param("id", caseId).param("owner", userId).param("problemId", problemId)
                .query((rs, row) -> detail(rs)).optional().orElseThrow(PersonalTestCaseService::notFound);
    }

    void delete(long userId, long problemId, long caseId) {
        ProblemService.requirePositiveId(problemId);
        ProblemService.requirePositiveId(caseId);
        int deleted = db.sql("""
                DELETE FROM personal_test_cases WHERE id = :id AND owner_user_id = :owner AND problem_id = :problemId
                """).param("id", caseId).param("owner", userId).param("problemId", problemId).update();
        if (deleted == 0) {
            throw notFound();
        }
    }

    private static Detail detail(ResultSet rs) throws SQLException {
        return new Detail(rs.getLong("id"), rs.getLong("problem_id"), rs.getInt("problem_revision_no"),
                rs.getString("input_text"), rs.getString("expected_output"), rs.getObject("created_at", OffsetDateTime.class));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "내 테스트케이스를 찾을 수 없습니다.");
    }

    record Input(String input, String output) {}

    record Summary(long id, long problemId, int problemRevision, OffsetDateTime createdAt) {}

    record Detail(long id, long problemId, int problemRevision, String input, String output, OffsetDateTime createdAt) {}

    record Page(List<Summary> items, Long nextBeforeId) {}
}
