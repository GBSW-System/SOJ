package com.mirukusora26.soj.problem;

import static com.mirukusora26.soj.problem.ProblemModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.mirukusora26.soj.web.JsonRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ProblemMetadataTests {
    private final JsonMapper json = JsonMapper.builder().build();

    private RevisionInput revision(String fields) throws IOException {
        var body = """
                {"title":"합","statement":"합을 출력하세요.","inputDescription":"","outputDescription":"",
                 "timeLimitMs":1000,"memoryLimitKib":65536,"languages":["PY3"],
                 "testCases":[{"inputBase64":"","outputBase64":"NDI="}]%s}
                """.formatted(fields.isEmpty() ? "" : "," + fields);
        var stream = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        return JsonRequest.read(json, stream, 4096, RevisionInput.class);
    }

    @Test
    void rejectsMalformedOrAmbiguousMetadataBeforeWriting() {
        var db = mock(JdbcClient.class);
        var problems = new ProblemService(db, mock(JdbcTemplate.class), mock(DmojProblemPackages.class));
        for (var fields : List.of(
                "\"difficulty\":0", "\"difficulty\":6", "\"difficulty\":2.7", "\"difficulty\":\"3\"",
                "\"tags\":[null]", "\"tags\":[42]", "\"tags\":[\"dp\",\"dp\"]", "\"tags\":[\"\"]",
                "\"tags\":[\"_bad\"]", "\"tags\":[\"DP\"]", "\"tags\":[\"" + "a".repeat(33) + "\"]",
                "\"tags\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\",\"i\",\"j\",\"k\"]")) {
            assertThatThrownBy(() -> problems.create(1, new CreateInput("add", revision(fields))))
                    .as(fields).isInstanceOfSatisfying(ResponseStatusException.class,
                            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        verifyNoInteractions(db);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SOJ_SOLUTION_TEST_JDBC_URL", matches = ".+")
    void upgradeAndPublicationPreserveHistoricalMetadata(@TempDir Path packages) throws IOException {
        var source = new DriverManagerDataSource(System.getenv("SOJ_SOLUTION_TEST_JDBC_URL"),
                System.getenv("SOJ_SOLUTION_TEST_DB_USER"), System.getenv("SOJ_SOLUTION_TEST_DB_PASSWORD"));
        var schema = "metadata_test_" + UUID.randomUUID().toString().replace("-", "");
        var config = Flyway.configure().dataSource(source).schemas(schema).cleanDisabled(false);
        var migrations = config.load();
        try {
            config.target(MigrationVersion.fromVersion("7")).load().migrate();
            source.setSchema(schema);
            var db = JdbcClient.create(source);
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                    INSERT INTO problems (id, code, created_by_user_id) VALUES (100, 'legacy', 1);
                    INSERT INTO problem_revisions (problem_id, revision_no, title, statement, input_description,
                        output_description, time_limit_ms, memory_limit_kib, created_by_user_id)
                    VALUES (100, 1, '이전 문제', '본문', '', '', 1000, 65536, 1);
                    """);
            Flyway.configure().dataSource(source).schemas(schema).load().migrate();
            var service = new ProblemService(db, jdbc, new DmojProblemPackages(db, packages));
            var tx = new TransactionTemplate(new JdbcTransactionManager(source));
            var legacy = service.getRevision(100, 1).detail();
            assertThat(legacy.difficulty()).isEqualTo(3);
            assertThat(legacy.tags()).isEmpty();
            assertThatThrownBy(() -> jdbc.execute("UPDATE problem_revisions SET tags = ARRAY['dp','dp'] WHERE problem_id = 100"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.execute("UPDATE problem_revisions SET difficulty = 6 WHERE problem_id = 100"))
                    .isInstanceOf(DataIntegrityViolationException.class);

            var plain = revision("");
            long plainId = tx.execute(status -> service.create(1, new CreateInput("plain", plain))).id();
            var defaults = service.getRevision(plainId, 1).detail();
            assertThat(defaults.difficulty()).isEqualTo(3);
            assertThat(defaults.tags()).isEmpty();
            var first = revision("\"difficulty\":1,\"tags\":[\"math\",\"기초-연산\"]");
            var second = revision("\"difficulty\":5,\"tags\":[\"dp\"]");
            var clear = revision("\"tags\":[]");
            long id = tx.execute(status -> service.create(1, new CreateInput("add", first))).id();
            tx.execute(status -> service.publish(id, new PublishInput(1, null)));
            tx.execute(status -> service.append(1, id, second));
            tx.execute(status -> service.append(1, id, plain));
            tx.execute(status -> service.append(1, id, clear));

            assertThat(service.listPublished(null, 10).items()).singleElement().satisfies(problem -> {
                assertThat(problem.difficulty()).isEqualTo(1);
                assertThat(problem.tags()).containsExactly("math", "기초-연산");
            });
            assertThat(service.getPublished(id).tags()).isEqualTo(first.tags());
            assertThat(service.listRevisions(id, null, 10).items()).extracting(RevisionSummary::difficulty)
                    .containsExactly(5, 5, 5, 1);
            assertThat(service.getRevision(id, 4).detail().tags()).isEmpty();
            tx.execute(status -> service.publish(id, new PublishInput(3, 1)));
            assertThat(service.getPublished(id).tags()).containsExactly("dp");
            assertThat(service.getPublished(id).difficulty()).isEqualTo(5);
            assertThat(service.getRevision(id, 1).detail().tags()).isEqualTo(first.tags());
        } finally {
            migrations.clean();
        }
    }
}
