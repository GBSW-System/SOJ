package com.mirukusora26.soj.submission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mirukusora26.soj.judge.JudgeWorkAvailable;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named = "SOJ_SOLUTION_TEST_JDBC_URL", matches = ".+")
class SolutionVersionIntegrationTests {
    private static final long OWNER = 21;
    private static final long OTHER = 22;
    private static final String SOURCE = "print(42)\n";
    private static final String STRATEGY = "1. 입력을 읽는다.\n2. 답을 출력한다.\n";
    private static final UUID LEGACY_REQUEST = UUID.randomUUID();
    private static final String SCHEMA = "solution_test_" + UUID.randomUUID().toString().replace("-", "");
    private static JdbcClient db;
    private static Flyway cleanup;
    private static TransactionTemplate transactions;
    private static SubmissionService submissions;
    private static SolutionVersionService versions;

    @BeforeAll
    static void initialize() {
        var source = new DriverManagerDataSource(System.getenv("SOJ_SOLUTION_TEST_JDBC_URL"),
                System.getenv("SOJ_SOLUTION_TEST_DB_USER"), System.getenv("SOJ_SOLUTION_TEST_DB_PASSWORD"));
        var config = Flyway.configure().dataSource(source).schemas(SCHEMA).cleanDisabled(false);
        cleanup = config.load();
        config.target(MigrationVersion.fromVersion("4")).load().migrate();
        source.setSchema(SCHEMA);
        db = JdbcClient.create(source);
        transactions = new TransactionTemplate(new JdbcTransactionManager(source));
        submissions = new SubmissionService(db, event -> {});
        versions = new SolutionVersionService(db);

        setupProblem(10);
        db.sql("""
                INSERT INTO submissions (id, submitter_user_id, problem_id, problem_revision_no, language, request_key)
                VALUES (920, 21, 10, 1, 'PY3', :request), (910, 21, 10, 1, 'PY3', NULL),
                       (930, 22, 10, 1, 'PY3', NULL)
                """).param("request", LEGACY_REQUEST).update();
        db.sql("""
                INSERT INTO submission_sources (submission_id, source_code)
                VALUES (920, 'print(42)'), (910, 'print(1)'), (930, 'print(3)')
                """).update();
        Flyway.configure().dataSource(source).schemas(SCHEMA).load().migrate();
        setupProblem(20);
        setupProblem(30);
        setupProblem(40);
        setupProblem(50);
    }

    @AfterAll
    static void clean() {
        if (cleanup != null) {
            cleanup.clean();
        }
    }

    @Test
    void migrationBackfillsByOwnerAndProblemAndPreservesReplay() {
        var firstPage = versions.list(OWNER, 10, null, 1);
        assertThat(firstPage.nextBeforeVersion()).isEqualTo(2);
        assertThat(firstPage.items()).singleElement().satisfies(item -> assertThat(item.submissionId()).isEqualTo(920));
        assertThat(versions.list(OWNER, 10, 2, 25).items()).singleElement()
                .satisfies(item -> assertThat(item.submissionId()).isEqualTo(910));
        assertThat(versions.get(OTHER, 10, 1).submissionId()).isEqualTo(930);
        assertStatus(HttpStatus.NOT_FOUND, () -> versions.get(OTHER, 10, 2));
        assertThat(versions.get(OWNER, 10, 2).decompositionStrategy()).isEmpty();

        var replay = create(OWNER, 10, "print(42)", "", LEGACY_REQUEST);
        assertThat(replay).isEqualTo(new SubmissionService.Created(920, 2, false));
        assertStatus(HttpStatus.CONFLICT, () -> create(OWNER, 10, "print(42)", STRATEGY, LEGACY_REQUEST));
        assertThat(create(OWNER, 10, SOURCE, STRATEGY, null).solutionVersion()).isEqualTo(3);
    }

    @Test
    void newSubmissionsAndManualRejudgesSignalWorkButReplaysDoNot() {
        var events = new ArrayList<Object>();
        var service = new SubmissionService(db, events::add);
        var requestKey = UUID.randomUUID();
        long owner = 35;
        var submitted = transactions.execute(status -> service.create(owner, 50, "PY3", SOURCE, STRATEGY, requestKey));
        var replay = transactions.execute(status -> service.create(owner, 50, "PY3", SOURCE, STRATEGY, requestKey));

        assertThat(replay).isEqualTo(new SubmissionService.Created(submitted.id(), submitted.solutionVersion(), false));
        var expected = new JudgeWorkAvailable(50, 1, "PY3");
        assertThat(events).containsExactly(expected);
        assertStatus(HttpStatus.CONFLICT, () -> transactions.execute(status -> service.rejudge(submitted.id())));
        assertThat(events).hasSize(1);

        db.sql("""
                UPDATE judge_attempts SET status = 'FINISHED', verdict = 'IE', finished_at = clock_timestamp()
                WHERE submission_id = :id
                """).param("id", submitted.id()).update();
        Integer rejudged = transactions.execute(status -> service.rejudge(submitted.id()));
        assertThat(rejudged).isEqualTo(2);
        assertThat(events).containsExactly(expected, expected);
    }

    @Test
    void retriesAndRollbacksDoNotConsumeVersionNumbers() throws Exception {
        assertThatThrownBy(() -> transactions.execute(status -> {
            submissions.create(OWNER, 20, "PY3", "print(0)", "rollback", null);
            throw new IllegalStateException("Force rollback");
        })).isInstanceOf(IllegalStateException.class);

        UUID key = UUID.randomUUID();
        var repeated = submitConcurrently(OWNER, 20, key);
        assertThat(repeated.stream().filter(SubmissionService.Created::created).count()).isEqualTo(1);
        assertThat(repeated).extracting(SubmissionService.Created::id).containsOnly(repeated.getFirst().id());
        assertThat(repeated).extracting(SubmissionService.Created::solutionVersion).containsOnly(1);

        assertThat(submitConcurrently(OWNER, 20, null)).extracting(SubmissionService.Created::solutionVersion)
                .containsExactlyInAnyOrder(2, 3, 4, 5, 6, 7);
        var first = versions.get(OWNER, 20, 1);
        assertThat(first.sourceCode()).isEqualTo(SOURCE);
        assertThat(first.decompositionStrategy()).isEqualTo(STRATEGY);
        assertStatus(HttpStatus.NOT_FOUND, () -> versions.get(OTHER, 20, 1));
        assertThat(create(OTHER, 20, SOURCE, STRATEGY, null).solutionVersion()).isEqualTo(1);

        db.sql("""
                UPDATE judge_attempts SET status = 'FINISHED', verdict = 'IE', finished_at = NOW()
                WHERE submission_id = :id
                """).param("id", first.submissionId()).update();
        int attemptNo = transactions.execute(status -> submissions.rejudge(first.submissionId()));
        assertThat(attemptNo).isEqualTo(2);
        assertThat(versions.list(OWNER, 20, null, 25).items()).hasSize(7);
    }

    @Test
    void feedbackIsOwnedCachedAndProtectedAgainstAStaleProvider() {
        var first = create(OWNER, 30, SOURCE, STRATEGY, null);
        assertThat(versions.get(OWNER, 30, 1).strategyFeedback()).isNull();
        assertStatus(HttpStatus.NOT_FOUND, () -> versions.claim(OTHER, 30, 1));
        var oldClaim = versions.claim(OWNER, 30, 1);
        assertThat(oldClaim.token()).isNotNull();
        assertStatus(HttpStatus.CONFLICT, () -> versions.claim(OWNER, 30, 1));

        db.sql("""
                UPDATE submission_solution_strategy_feedback SET claim_expires_at = clock_timestamp() - INTERVAL '1 second'
                WHERE submission_id = :id
                """).param("id", first.id()).update();
        var newClaim = versions.claim(OWNER, 30, 1);
        assertThat(newClaim.token()).isNotEqualTo(oldClaim.token());
        assertStatus(HttpStatus.CONFLICT, () -> versions.complete(OWNER, 30, 1, oldClaim.token(), 20, "오래된 응답"));
        versions.release(OWNER, 30, 1, oldClaim.token());
        versions.release(OTHER, 30, 1, newClaim.token());
        assertStatus(HttpStatus.BAD_GATEWAY, () -> versions.complete(OWNER, 30, 1, newClaim.token(), 101, "잘못된 점수"));
        var saved = versions.complete(OWNER, 30, 1, newClaim.token(), 92, "출력 조건을 검토해 보세요.");
        assertThat(saved.score()).isEqualTo(92);
        assertThat(saved.createdAt()).isNotNull();
        assertThat(versions.claim(OWNER, 30, 1)).isEqualTo(new SolutionVersionService.Claim(null, saved));
        assertThat(versions.get(OWNER, 30, 1).strategyFeedback()).isEqualTo(saved);
        assertStatus(HttpStatus.CONFLICT, () -> versions.complete(OWNER, 30, 1, newClaim.token(), 80, "다른 응답"));
        assertThat(create(OWNER, 30, SOURCE, "", null).solutionVersion()).isEqualTo(2);
        assertStatus(HttpStatus.UNPROCESSABLE_CONTENT, () -> versions.claim(OWNER, 30, 2));
    }

    @Test
    void feedbackCanBeRetriedAfterRelease() {
        create(OWNER, 40, SOURCE, STRATEGY, null);
        var first = versions.claim(OWNER, 40, 1);
        versions.release(OWNER, 40, 1, first.token());
        var second = versions.claim(OWNER, 40, 1);
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(versions.complete(OWNER, 40, 1, second.token(), 0, "다시 작성해 보세요.").score()).isZero();
    }

    @Test
    void listingCursorAndFiltersUseOnlyTheLatestAttempt() {
        var rejudged = create(OWNER, 50, SOURCE, STRATEGY, null);
        db.sql("""
                UPDATE judge_attempts SET status = 'FINISHED', verdict = 'IE', finished_at = statement_timestamp()
                WHERE submission_id = :id
                """).param("id", rejudged.id()).update();
        transactions.execute(status -> submissions.rejudge(rejudged.id()));
        var latest = create(OWNER, 50, SOURCE, STRATEGY, null);
        create(OTHER, 50, SOURCE, STRATEGY, null);

        var first = submissions.list(OWNER, null, 50L, "PENDING", null, 1);
        assertThat(first.nextBeforeId()).isEqualTo(latest.id());
        assertThat(first.items()).extracting(SubmissionService.Summary::id).containsExactly(latest.id());
        var second = submissions.list(OWNER, first.nextBeforeId(), 50L, "PENDING", null, 1);
        assertThat(second.nextBeforeId()).isNull();
        assertThat(second.items()).extracting(SubmissionService.Summary::id).containsExactly(rejudged.id());
        assertThat(submissions.list(OWNER, null, 50L, null, "IE", 10).items()).isEmpty();
        assertThat(submissions.list(OWNER, null, 10L, null, null, 10).items())
                .anySatisfy(summary -> assertThat(summary.latestAttempt()).isNull());
    }

    private static void setupProblem(long id) {
        db.sql("INSERT INTO problems (id, code, created_by_user_id) VALUES (:id, :code, :owner)")
                .param("id", id).param("code", "test-" + id).param("owner", OWNER).update();
        db.sql("""
                INSERT INTO problem_revisions (problem_id, revision_no, title, statement, input_description,
                                               output_description, time_limit_ms, memory_limit_kib, created_by_user_id)
                VALUES (:id, 1, '문제', '정답 출력', '', '42', 1000, 65536, :owner)
                """).param("id", id).param("owner", OWNER).update();
        db.sql("INSERT INTO problem_revision_languages VALUES (:id, 1, 'PY3')").param("id", id).update();
        db.sql("INSERT INTO problem_test_cases VALUES (:id, 1, 1, ''::BYTEA, '42'::BYTEA)").param("id", id).update();
        db.sql("UPDATE problems SET published_revision_no = 1 WHERE id = :id").param("id", id).update();
    }

    private static SubmissionService.Created create(long owner, long problem, String source, String strategy, UUID key) {
        return transactions.execute(status -> submissions.create(owner, problem, "PY3", source, strategy, key));
    }

    private static List<SubmissionService.Created> submitConcurrently(long owner, long problem, UUID key) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures = new ArrayList<Future<SubmissionService.Created>>();
            for (int i = 0; i < 6; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return create(owner, problem, SOURCE, STRATEGY, key);
                }));
            }
            start.countDown();
            var results = new ArrayList<SubmissionService.Created>();
            for (var future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private static void assertStatus(HttpStatus status, Runnable request) {
        assertThatThrownBy(request::run)
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode()).isEqualTo(status));
    }
}
