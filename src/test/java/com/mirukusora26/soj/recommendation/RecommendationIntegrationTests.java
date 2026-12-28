package com.mirukusora26.soj.recommendation;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "SOJ_SOLUTION_TEST_JDBC_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.docker.compose.enabled=false", "sbe.core.service-token=", "sbe.core.allow-loopback-http=true",
        "soj.judge.enabled=false", "soj.notifications.enabled=false", "server.address=127.0.0.1"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecommendationIntegrationTests {
    private static final String SCHEMA = "recommend_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final String URL = System.getenv("SOJ_SOLUTION_TEST_JDBC_URL");
    private static final String USER = System.getenv("SOJ_SOLUTION_TEST_DB_USER");
    private static final String PASSWORD = System.getenv("SOJ_SOLUTION_TEST_DB_PASSWORD");
    private final HttpClient http = HttpClient.newHttpClient();
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired RecommendationData data;
    @Autowired ObjectMapper mapper;
    @MockitoBean CoreDelegationClient core;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry config) {
        config.add("spring.datasource.url", () -> URL);
        config.add("spring.datasource.username", () -> USER);
        config.add("spring.datasource.password", () -> PASSWORD);
        config.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        config.add("spring.flyway.schemas", () -> SCHEMA);
    }

    @BeforeAll
    void seed() {
        jdbc.execute("""
                INSERT INTO problems(id, code, created_by_user_id)
                    SELECT i, 'problem-'||i, 5 FROM generate_series(1,107) i;
                INSERT INTO problem_revisions(problem_id, revision_no, title, statement, input_description,
                    output_description, time_limit_ms, memory_limit_kib, created_by_user_id, difficulty, tags)
                    SELECT id,1,'title','text','','',1000,65536,5,(id-1)%5+1,ARRAY['dp'] FROM problems;
                INSERT INTO problem_revision_languages SELECT id,1,'PY3' FROM problems;
                UPDATE problems SET published_revision_no=1 WHERE id BETWEEN 99 AND 106;
                INSERT INTO submissions(id,submitter_user_id,problem_id,problem_revision_no,language,submitted_at)
                    SELECT i, CASE WHEN i=101 THEN 20 ELSE 10 END, i,1,'PY3',
                        '2025-01-01 00:00:00+00'::timestamptz + i * interval '1 minute' FROM generate_series(1,101) i;
                INSERT INTO submission_sources(submission_id,source_code) SELECT id,'private-code' FROM submissions;
                INSERT INTO judge_attempts(submission_id, problem_id, problem_revision_no, attempt_no, status, verdict,
                        judge_id, started_at, finished_at)
                    SELECT id, problem_id, 1, 1, 'FINISHED', CASE WHEN (id-1)%5 < 3 THEN 'AC' ELSE 'WA' END,
                        'worker',submitted_at,submitted_at+interval '1 second' FROM submissions;
                INSERT INTO judge_attempts(submission_id,problem_id,problem_revision_no,attempt_no,status,verdict,
                        judge_id,started_at,finished_at)
                    VALUES (99,99,1,2,'FINISHED','AC','worker','2025-02-01 00:00:00+00','2025-02-02 00:00:00+00');
                """);
    }

    @AfterAll
    void clean() {
        Flyway.configure().dataSource(new DriverManagerDataSource(URL, USER, PASSWORD))
                .schemas(SCHEMA).cleanDisabled(false).load().clean();
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM recommendation_models");
        when(core.requireStudent("Bearer student", "oj.self")).thenReturn(10L);
        when(core.requireStudent("Bearer new", "oj.self")).thenReturn(30L);
        when(core.requireStudent(null, "oj.self")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(core.requireStudent("Bearer teacher", "oj.self")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private JsonNode get(String bearer, String query, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/api/soj/problems/recommendations" + query));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        var response = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        if (status != 200) return null;
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.body()).doesNotContain("private-code", "userId", "submitter", "sourceCode", "coefficients");
        return mapper.readTree(response.body());
    }

    @Test
    void requiresStudentAndRejectsInvalidLimits() throws Exception {
        get(null, "", 401);
        get("teacher", "", 403);
        get("student", "?limit=0", 400);
        get("student", "?limit=51", 400);
        get("student", "?limit=invalid", 400);
        verify(core).requireStudent("Bearer teacher", "oj.self");
    }

    @Test
    void coldStartAndHistoryAreScopedAndDoNotExposeFirstAttemptOutcomes() throws Exception {
        var response = get("new", "?userId=10&limit=1", 200);
        assertThat(response.path("method").asString()).isEqualTo("DIFFICULTY_TAGS");
        assertThat(response.path("items").size()).isEqualTo(1);
        assertThat(response.at("/items/0/difficulty").asInt()).isEqualTo(2);
        assertThat(response.at("/items/0/predictedProbability").isNull()).isTrue();
        var items = get("student", "", 200).path("items");
        assertThat(items.size()).isEqualTo(7);
        assertThat(items.valueStream().map(n -> n.path("problemId").asLong()).toList())
                .containsExactlyInAnyOrder(100L, 101L, 102L, 103L, 104L, 105L, 106L);
        assertThat(items.get(6).path("problemId").asLong()).isEqualTo(100);
        assertThat(data.history(10, data.cutoff())).filteredOn(a -> a.accepted()).hasSize(60);
        assertThat(data.history(20, data.cutoff())).hasSize(1);
    }

    @Test
    void candidateCutoffCountsOwnNonAcceptedSubmissionsWithoutRemovingTheProblem() {
        var boundary = OffsetDateTime.parse("2025-02-02T00:00:00Z");
        Map<Long, Boolean> atBoundary = attemptsByCandidate(10, boundary);
        assertThat(atBoundary).containsEntry(99L, true).containsEntry(100L, true)
                .containsEntry(101L, false).doesNotContainKey(107L);

        Map<Long, Boolean> afterAccepted = attemptsByCandidate(10, boundary.plusNanos(1_000));
        assertThat(afterAccepted).doesNotContainKey(99L).containsEntry(100L, true)
                .containsEntry(101L, false);
    }

    private Map<Long, Boolean> attemptsByCandidate(long owner, OffsetDateTime cutoff) {
        Map<Long, Boolean> attempted = new HashMap<>();
        data.candidates(owner, cutoff, candidate -> attempted.put(candidate.id(), candidate.attempted()));
        return attempted;
    }

    @Test
    void trainsPersistsAndRanksNearTargetThenFallsBackOnUnreadableModel() throws Exception {
        assertThat(RecommendationTrainer.train(data, 10)).isTrue();
        var response = get("student", "", 200);
        assertThat(response.path("method").asString()).isEqualTo("LOGISTIC_REGRESSION");
        assertThat(response.path("modelVersion").asString()).isEqualTo(LogisticModel.VERSION);
        var items = response.path("items");
        assertThat(get("student", "?limit=2", 200).path("items").valueStream().toList())
                .containsExactly(items.get(0), items.get(1));
        double last = -1;
        for (int i = 0; i < 6; i++) {
            double p = items.get(i).path("predictedProbability").doubleValue();
            assertThat(p).isBetween(0.0, 1.0);
            assertThat(Math.abs(p - LogisticModel.TARGET)).isGreaterThanOrEqualTo(last);
            last = Math.abs(p - LogisticModel.TARGET);
        }
        assertThat(items.get(0).path("difficulty").asInt()).isGreaterThan(1);
        assertThat(items.get(6).path("predictedProbability").isNull()).isTrue();
        assertThat(get("new", "", 200).path("modelVersion").isNull()).isTrue();
        jdbc.update("UPDATE recommendation_models SET coefficients=ARRAY[1.0,2.0]");
        assertThat(get("student", "", 200).path("method").asString()).isEqualTo("DIFFICULTY_TAGS");
        jdbc.execute("ALTER TABLE recommendation_models RENAME TO offline_models");
        try {
            assertThat(get("student", "", 200).path("method").asString()).isEqualTo("DIFFICULTY_TAGS");
        } finally {
            jdbc.execute("ALTER TABLE offline_models RENAME TO recommendation_models");
        }
    }
}
