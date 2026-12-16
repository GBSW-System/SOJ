package com.mirukusora26.soj.problem;

import static com.mirukusora26.soj.problem.ProblemModels.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class ProblemService {
    private static final Pattern PROBLEM_CODE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern LANGUAGE_CODE = Pattern.compile("[A-Z0-9]{1,16}");
    private static final Pattern TAG = Pattern.compile("[a-z0-9가-힣][a-z0-9가-힣_-]{0,31}");
    private static final int MAX_CASE_BYTES = 1024 * 1024;
    private static final int MAX_CASE_COUNT = 100;
    private static final int MAX_PUBLIC_EXAMPLES = 20;
    private static final int MAX_HINT_COUNT = 20;
    private static final int MAX_HINT_BYTES = 8 * 1024;
    private static final int MAX_LIMIT = 100;

    private final JdbcClient db;
    private final JdbcTemplate batch;
    private final DmojProblemPackages packages;

    ProblemService(JdbcClient db, JdbcTemplate batch, DmojProblemPackages packages) {
        this.db = db;
        this.batch = batch;
        this.packages = packages;
    }

    List<Language> languages() {
        return db.sql("SELECT code, display_name FROM languages ORDER BY display_name, code")
                .query((rs, row) -> new Language(rs.getString("code"), rs.getString("display_name"))).list();
    }

    ProblemPage listPublished(Long beforeId, int limit) {
        validatePage(beforeId, limit);
        var rows = db.sql("""
                SELECT p.id, p.code, r.revision_no, r.title, r.time_limit_ms, r.memory_limit_kib, r.difficulty, r.tags,
                       ARRAY(SELECT a.language FROM problem_revision_languages a
                             WHERE (a.problem_id, a.revision_no) = (r.problem_id, r.revision_no)
                             ORDER BY a.language) AS language_ids
                FROM problems p
                JOIN problem_revisions r ON (r.problem_id, r.revision_no) = (p.id, p.published_revision_no)
                WHERE CAST(:beforeId AS bigint) IS NULL OR p.id < :beforeId
                ORDER BY p.id DESC LIMIT :rowCount
                """).param("beforeId", beforeId).param("rowCount", limit + 1)
                .query((rs, row) -> new ProblemSummary(rs.getLong("id"), rs.getString("code"),
                        rs.getInt("revision_no"), rs.getString("title"), rs.getInt("time_limit_ms"),
                        rs.getInt("memory_limit_kib"), strings(rs, "language_ids"), rs.getInt("difficulty"),
                        strings(rs, "tags"))).list();
        return new ProblemPage(pageItems(rows, limit), rows.size() > limit ? rows.get(limit - 1).id() : null);
    }

    ProblemDetail getPublished(long id) {
        var problem = findPublished(id);
        return detail(problem, problem.publishedRevision());
    }

    void requirePublished(long id) {
        findPublished(id);
    }

    private AdminProblem findPublished(long id) {
        requirePositiveId(id);
        return db.sql("""
                SELECT id, code, published_revision_no FROM problems
                WHERE id = :id AND published_revision_no IS NOT NULL
                """).param("id", id).query((rs, row) -> mapProblem(rs)).optional()
                .orElseThrow(() -> notFound("게시된 문제를 찾을 수 없습니다."));
    }

    AdminProblemPage listAll(Long beforeId, int limit) {
        validatePage(beforeId, limit);
        var rows = db.sql("""
                SELECT id, code, published_revision_no FROM problems
                WHERE CAST(:beforeId AS bigint) IS NULL OR id < :beforeId
                ORDER BY id DESC LIMIT :rowCount
                """).param("beforeId", beforeId).param("rowCount", limit + 1)
                .query((rs, row) -> mapProblem(rs)).list();
        return new AdminProblemPage(pageItems(rows, limit), rows.size() > limit ? rows.get(limit - 1).id() : null);
    }

    RevisionPage listRevisions(long id, Integer beforeRevision, int limit) {
        validatePage(beforeRevision, limit);
        var problem = findProblem(id, false);
        var rows = db.sql("""
                SELECT revision_no, title, created_by_user_id, created_at, difficulty, tags FROM problem_revisions
                WHERE problem_id = :id AND (CAST(:beforeRevision AS integer) IS NULL OR revision_no < :beforeRevision)
                ORDER BY revision_no DESC LIMIT :rowCount
                """).param("id", id).param("beforeRevision", beforeRevision).param("rowCount", limit + 1)
                .query((rs, row) -> new RevisionSummary(rs.getInt("revision_no"), rs.getString("title"),
                        rs.getLong("created_by_user_id"), rs.getObject("created_at", OffsetDateTime.class),
                        rs.getInt("difficulty"), strings(rs, "tags"))).list();
        return new RevisionPage(id, problem.code(), problem.publishedRevision(), pageItems(rows, limit),
                rows.size() > limit ? rows.get(limit - 1).revision() : null);
    }

    AdminRevision getRevision(long id, int revision) {
        var detail = detail(findProblem(id, false), revision);
        var cases = db.sql("""
                        SELECT input_data, expected_output FROM problem_test_cases
                        WHERE problem_id = :id AND revision_no = :revision ORDER BY case_no
                        """).param("id", id).param("revision", revision)
                .query((rs, row) -> new TestCase(rs.getBytes("input_data"), rs.getBytes("expected_output"))).list();
        return new AdminRevision(detail, cases);
    }

    @Transactional
    public RevisionUpdated create(long userId, CreateInput input) {
        if (input == null || input.code() == null || !PROBLEM_CODE.matcher(input.code()).matches()) {
            throw badRequest("문제 코드는 소문자 영문 또는 숫자로 시작하고, -, _를 포함해 64자 이하여야 합니다.");
        }
        validateRevision(input.revision());
        long id;
        try {
            id = db.sql("INSERT INTO problems (code, created_by_user_id) VALUES (:code, :userId) RETURNING id")
                    .param("code", input.code()).param("userId", userId).query(Long.class).single();
        } catch (DuplicateKeyException duplicate) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 사용 중인 문제 코드입니다.");
        }
        writeRevision(userId, id, PreviousRevision.NONE, input.revision());
        return new RevisionUpdated(id, input.code(), 1, null);
    }

    @Transactional
    public RevisionUpdated append(long userId, long id, RevisionInput input) {
        validateRevision(input);
        var problem = findProblem(id, true);
        var previous = db.sql("""
                SELECT revision_no, difficulty, tags FROM problem_revisions
                WHERE problem_id = :id ORDER BY revision_no DESC LIMIT 1
                """).param("id", id).query((rs, row) -> new PreviousRevision(rs.getInt("revision_no"),
                        rs.getInt("difficulty"), strings(rs, "tags"))).optional().orElse(PreviousRevision.NONE);
        if (previous.number() == Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "문제 버전 번호가 한도에 도달했습니다.");
        }
        int revision = writeRevision(userId, id, previous, input);
        return new RevisionUpdated(id, problem.code(), revision, problem.publishedRevision());
    }

    @Transactional
    public RevisionUpdated publish(long id, PublishInput input) {
        if (input == null || input.revision() == null || input.revision() < 1
                || (input.expectedPublishedRevision() != null && input.expectedPublishedRevision() < 1)) {
            throw badRequest("게시할 버전과 현재 게시 버전에는 양의 정수를 입력하세요.");
        }
        var problem = findProblem(id, true);
        Integer current = problem.publishedRevision();
        int revision = input.revision();
        if (!Objects.equals(current, revision) && !Objects.equals(current, input.expectedPublishedRevision())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "현재 게시 버전이 변경되었습니다.");
        }
        boolean packageable = db.sql("""
                SELECT EXISTS (SELECT 1 FROM problem_revision_languages a
                               WHERE (a.problem_id, a.revision_no) = (r.problem_id, r.revision_no))
                   AND EXISTS (SELECT 1 FROM problem_test_cases c
                               WHERE (c.problem_id, c.revision_no) = (r.problem_id, r.revision_no))
                FROM problem_revisions r WHERE problem_id = :id AND revision_no = :revision
                """).param("id", id).param("revision", revision).query(Boolean.class).optional()
                .orElseThrow(() -> notFound("문제 버전을 찾을 수 없습니다."));
        if (!packageable) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "게시하려면 허용 언어와 테스트케이스가 필요합니다.");
        }
        try {
            packages.ensure(id, revision);
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "채점 데이터를 저장하지 못했습니다.", failure);
        }
        db.sql("UPDATE problems SET published_revision_no = :revision WHERE id = :id")
                .param("revision", revision).param("id", id).update();
        return new RevisionUpdated(id, problem.code(), revision, revision);
    }

    private AdminProblem findProblem(long id, boolean lock) {
        requirePositiveId(id);
        String sql = "SELECT id, code, published_revision_no FROM problems WHERE id = :id";
        return db.sql(lock ? sql + " FOR UPDATE" : sql).param("id", id).query((rs, row) -> mapProblem(rs)).optional()
                .orElseThrow(() -> notFound("문제를 찾을 수 없습니다."));
    }

    private static AdminProblem mapProblem(ResultSet rs) throws SQLException {
        return new AdminProblem(rs.getLong("id"), rs.getString("code"), rs.getObject("published_revision_no", Integer.class));
    }

    private ProblemDetail detail(AdminProblem problem, int revision) {
        var row = findRevision(problem.id(), revision);
        var examples = db.sql("""
                        SELECT input_text, expected_output, explanation FROM problem_examples
                        WHERE problem_id = :id AND revision_no = :revision ORDER BY example_no
                        """).param("id", problem.id()).param("revision", revision)
                .query((rs, n) -> new Example(rs.getString("input_text"), rs.getString("expected_output"),
                        rs.getString("explanation"))).list();
        var hints = db.sql("""
                        SELECT hint_text FROM problem_hints
                        WHERE problem_id = :id AND revision_no = :revision ORDER BY hint_no
                        """).param("id", problem.id()).param("revision", revision).query(String.class).list();
        return new ProblemDetail(problem.id(), problem.code(), revision, row.title(), row.statement(),
                row.inputDescription(), row.outputDescription(), row.timeLimitMs(), row.memoryLimitKib(),
                row.languages(), examples, hints, row.difficulty(), row.tags());
    }

    String strategyFeedbackContext(long problemId, int revision) {
        var row = findRevision(problemId, revision);
        return "제목: " + row.title() + "\n본문: " + row.statement()
                + "\n입력: " + row.inputDescription() + "\n출력: " + row.outputDescription()
                + "\n시간 제한: " + row.timeLimitMs() + " ms\n메모리 제한: " + row.memoryLimitKib() + " KiB";
    }

    private DetailRow findRevision(long problemId, int revision) {
        requirePositiveId(revision);
        return db.sql("""
                SELECT title, statement, input_description, output_description, time_limit_ms, memory_limit_kib,
                       difficulty, tags,
                       ARRAY(SELECT a.language FROM problem_revision_languages a
                             WHERE (a.problem_id, a.revision_no) = (r.problem_id, r.revision_no)
                             ORDER BY a.language) AS language_ids
                FROM problem_revisions r WHERE problem_id = :id AND revision_no = :revision
                """).param("id", problemId).param("revision", revision)
                .query((rs, n) -> new DetailRow(rs.getString("title"), rs.getString("statement"),
                        rs.getString("input_description"), rs.getString("output_description"),
                        rs.getInt("time_limit_ms"), rs.getInt("memory_limit_kib"), strings(rs, "language_ids"),
                        rs.getInt("difficulty"), strings(rs, "tags"))).optional()
                .orElseThrow(() -> notFound("문제 버전을 찾을 수 없습니다."));
    }

    private int writeRevision(long userId, long id, PreviousRevision previous, RevisionInput input) {
        int revision = previous.number() + 1;
        // 기존 편집기가 메타데이터를 생략하면 직전 버전의 값을 보존한다. 빈 배열은 태그를 지운다.
        int difficulty = input.difficulty() == null ? previous.difficulty() : input.difficulty();
        var tags = input.tags() == null ? previous.tags() : input.tags();
        db.sql("""
                INSERT INTO problem_revisions (problem_id, revision_no, title, statement, input_description,
                        output_description, time_limit_ms, memory_limit_kib, created_by_user_id, difficulty, tags)
                VALUES (:id, :revision, :title, :statement, :inputDescription, :outputDescription, :timeLimit,
                        :memoryLimit, :userId, :difficulty, :tags)
                """).param("id", id).param("revision", revision).param("title", input.title())
                .param("statement", input.statement()).param("inputDescription", input.inputDescription())
                .param("outputDescription", input.outputDescription()).param("timeLimit", input.timeLimitMs())
                .param("memoryLimit", input.memoryLimitKib()).param("userId", userId)
                .param("difficulty", difficulty).param("tags", new SqlArrayValue("text", tags.toArray())).update();
        int added = db.sql("""
                INSERT INTO problem_revision_languages (problem_id, revision_no, language)
                SELECT :id, :revision, code FROM languages WHERE code IN (:languages)
                """).param("id", id).param("revision", revision).param("languages", input.languages()).update();
        if (added != input.languages().size()) {
            throw badRequest("등록되지 않은 제출 언어가 있습니다.");
        }
        var examples = input.examples() == null ? List.<Example>of() : input.examples();
        batch.batchUpdate("""
                INSERT INTO problem_examples (problem_id, revision_no, example_no, input_text, expected_output, explanation)
                VALUES (?, ?, ?, ?, ?, ?)
                """, IntStream.range(0, examples.size()).mapToObj(position -> {
            var example = examples.get(position);
            return new Object[] {id, revision, position + 1, example.input(), example.output(), example.explanation()};
        }).toList());
        var hints = input.hints() == null ? List.<String>of() : input.hints();
        batch.batchUpdate("""
                INSERT INTO problem_hints (problem_id, revision_no, hint_no, hint_text) VALUES (?, ?, ?, ?)
                """, IntStream.range(0, hints.size()).mapToObj(position ->
                new Object[] {id, revision, position + 1, hints.get(position)}).toList());
        var tests = input.testCases();
        batch.batchUpdate("""
                INSERT INTO problem_test_cases (problem_id, revision_no, case_no, input_data, expected_output)
                VALUES (?, ?, ?, ?, ?)
                """, IntStream.range(0, tests.size()).mapToObj(position -> {
            var test = tests.get(position);
            return new Object[] {id, revision, position + 1, test.inputBase64(), test.outputBase64()};
        }).toList());
        return revision;
    }

    private static void validateRevision(RevisionInput input) {
        if (input == null) {
            throw badRequest("문제 버전을 입력하세요.");
        }
        if (input.title() == null || input.title().codePointCount(0, input.title().length()) > 200) {
            throw badRequest("문제 제목은 1자 이상 200자 이하여야 합니다.");
        }
        validateText(input.title(), 800, false, "제목");
        validateText(input.statement(), 256 * 1024, false, "문제 본문");
        validateText(input.inputDescription(), 64 * 1024, true, "입력 설명");
        validateText(input.outputDescription(), 64 * 1024, true, "출력 설명");
        if (input.difficulty() != null && (input.difficulty() < 1 || input.difficulty() > 5)) {
            throw badRequest("난이도는 1~5 사이의 정수로 지정하세요.");
        }
        if (input.tags() != null) {
            if (input.tags().size() > 10) {
                throw badRequest("태그는 최대 10개까지 등록할 수 있습니다.");
            }
            var tags = new HashSet<String>();
            for (var tag : input.tags()) {
                if (tag == null || !TAG.matcher(tag).matches() || !tags.add(tag)) {
                    throw badRequest("태그는 영문 소문자, 숫자, 한글로 시작하고 -, _를 포함해 1~32자로 중복 없이 지정하세요.");
                }
            }
        }
        if (input.timeLimitMs() == null || input.timeLimitMs() < 1 || input.timeLimitMs() > 30_000
                || input.memoryLimitKib() == null || input.memoryLimitKib() < 1 || input.memoryLimitKib() > 1_048_576) {
            throw badRequest("시간 제한은 1~30000ms, 메모리 제한은 1~1048576KiB로 지정하세요.");
        }
        var languages = new HashSet<String>();
        if (input.languages() == null || input.languages().isEmpty() || input.languages().size() > 64) {
            throw badRequest("제출 가능한 언어를 1개 이상 64개 이하로 지정하세요.");
        }
        for (var language : input.languages()) {
            if (language == null || !LANGUAGE_CODE.matcher(language).matches() || !languages.add(language)) {
                throw badRequest("대문자 언어 코드를 중복 없이 지정하세요.");
            }
        }
        if (input.examples() != null && input.examples().size() > MAX_PUBLIC_EXAMPLES) {
            throw badRequest("공개 예제는 최대 20개까지 등록할 수 있습니다.");
        }
        for (var example : input.examples() == null ? List.<Example>of() : input.examples()) {
            if (example == null) {
                throw badRequest("공개 예제의 입력과 출력을 지정하세요.");
            }
            validateText(example.input(), 64 * 1024, true, "예제 입력");
            validateText(example.output(), 64 * 1024, true, "예제 출력");
            if (example.explanation() != null) {
                validateText(example.explanation(), 64 * 1024, true, "예제 설명");
            }
        }
        if (input.hints() != null) {
            if (input.hints().size() > MAX_HINT_COUNT) {
                throw badRequest("힌트는 최대 20개까지 등록할 수 있습니다.");
            }
            for (var hint : input.hints()) {
                validateText(hint, MAX_HINT_BYTES, false, "힌트");
            }
        }
        if (input.testCases() == null || input.testCases().isEmpty() || input.testCases().size() > MAX_CASE_COUNT) {
            throw badRequest("테스트케이스를 1개 이상 100개 이하로 지정하세요.");
        }
        for (var test : input.testCases()) {
            if (test == null || test.inputBase64() == null || test.outputBase64() == null
                    || test.inputBase64().length > MAX_CASE_BYTES || test.outputBase64().length > MAX_CASE_BYTES) {
                throw badRequest("테스트케이스 입력과 출력은 Base64로 지정하며 각각 최대 1MiB입니다.");
            }
        }
    }

    static void validateText(String value, int maxBytes, boolean allowBlank, String field) {
        if (value == null || (!allowBlank && value.isBlank()) || value.indexOf('\0') >= 0
                || value.length() > maxBytes || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw badRequest(field + "의 내용 또는 길이가 올바르지 않습니다.");
        }
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        var array = rs.getArray(column);
        try {
            return List.of((String[]) array.getArray());
        } finally {
            array.free();
        }
    }

    static void validatePage(Number before, int limit) {
        if ((before != null && before.longValue() < 1) || limit < 1 || limit > MAX_LIMIT) {
            throw badRequest("조회 기준은 양의 정수이며 페이지 크기는 1~100이어야 합니다.");
        }
    }

    static <T> List<T> pageItems(List<T> rows, int limit) {
        return List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
    }

    static void requirePositiveId(long id) {
        if (id < 1) {
            throw badRequest("식별자는 양의 정수여야 합니다.");
        }
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private record DetailRow(String title, String statement, String inputDescription, String outputDescription,
            int timeLimitMs, int memoryLimitKib, List<String> languages, int difficulty, List<String> tags) {}

    private record PreviousRevision(int number, int difficulty, List<String> tags) {
        static final PreviousRevision NONE = new PreviousRevision(0, 3, List.of());
    }
}
