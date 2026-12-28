package com.mirukusora26.soj.judge;

import com.mirukusora26.sbe.starter.CoreNotificationsClient;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "SOJ_SOLUTION_TEST_JDBC_URL", matches = ".+")
class JudgeNotificationTests {
    private static NamedParameterJdbcTemplate jdbc;
    private static JudgeQueue queue;
    private static Flyway flyway;

    @BeforeAll
    static void migrate() {
        var name = "notif_test_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(System.getenv("SOJ_SOLUTION_TEST_JDBC_URL"),
                System.getenv("SOJ_SOLUTION_TEST_DB_USER"), System.getenv("SOJ_SOLUTION_TEST_DB_PASSWORD"));
        flyway = Flyway.configure().dataSource(source).schemas(name).cleanDisabled(false).load();
        flyway.migrate();
        source.setSchema(name);
        jdbc = new NamedParameterJdbcTemplate(source);
        queue = new JudgeQueue(jdbc, new JdbcTransactionManager(source), true);
        jdbc.getJdbcTemplate().execute("""
                INSERT INTO problems (id, code, created_by_user_id) VALUES (15, 'fixture', 21);
                INSERT INTO problem_revisions (problem_id, revision_no, title, statement, input_description,
                    output_description, time_limit_ms, memory_limit_kib, created_by_user_id)
                VALUES (15, 1, 'fixture', 'body', 'in', 'out', 1500, 16384, 21),
                       (15, 2, 'fixture', 'body', 'in', 'out', 1500, 16384, 21);
                INSERT INTO problem_revision_languages (problem_id, revision_no, language)
                VALUES (15, 1, 'PY3'), (15, 2, 'PY3');
                """);
    }

    @AfterAll
    static void clean() {
        if (flyway != null) flyway.clean();
    }

    @Test
    void finalResultPersistsOneNotificationAndRetriesWithSameKey() {
        insertAttempt(100, 1);
        var job = new JudgeQueue.Job(100, 15, 1, 1, "PY3", "", 1500, 16384, List.of());
        queue.finish(job, "fixture-worker", "AC", 1, 200, null, List.of());
        queue.finish(job, "fixture-worker", "AC", 1, 200, null, List.of());
        assertThat(attempts(100)).containsExactly(0);

        var client = mock(CoreNotificationsClient.class);
        when(client.isConfigured()).thenReturn(true);
        when(client.send(21, "submission.graded", "100", "judge-attempt:100")).thenReturn(false, true);
        var dispatcher = new JudgeNotificationDispatcher(jdbc, client);
        dispatcher.dispatch();
        assertThat(attempts(100)).containsExactly(1);
        jdbc.update("UPDATE judge_notification_outbox SET next_attempt_at=statement_timestamp() WHERE attempt_id=100",
                Map.of());
        dispatcher.dispatch();
        verify(client, org.mockito.Mockito.times(2)).send(21, "submission.graded", "100", "judge-attempt:100");
        assertThat(attempts(100)).isEmpty();
    }

    @Test
    void onlyTerminalInfrastructureFailureIsEnqueued() {
        insertAttempt(200, 1);
        queue.retry(200, "fixture-worker");
        assertThat(attempts(200)).isEmpty();
        assertThat(jdbc.queryForList("SELECT status FROM judge_attempts WHERE submission_id=200 ORDER BY attempt_no",
                Map.of(), String.class)).containsExactly("FINISHED", "PENDING");

        insertAttempt(300, 3);
        queue.retry(300, "fixture-worker");
        assertThat(attempts(300)).containsExactly(0);
        // 다른 테스트와는 별개인 실패 알림을 정리한다.
        jdbc.update("DELETE FROM judge_notification_outbox WHERE attempt_id=300", Map.of());
    }

    @Test
    void expiredLeaseRecoveryKeepsTheRetryDelayAndTerminalNotification() {
        insertAttempt(600, 1);
        insertAttempt(700, 3);
        jdbc.update("""
                UPDATE judge_attempts
                SET started_at = statement_timestamp() - interval '46 seconds',
                    lease_expires_at = statement_timestamp() - interval '1 second'
                WHERE id IN (600, 700)
                """, Map.of());

        queue.recoverExpired();
        queue.recoverExpired();

        assertThat(jdbc.queryForObject("""
                SELECT retry.status = 'PENDING' AND failed.verdict = 'IE'
                    AND retry.available_at >= failed.finished_at + interval '3 seconds'
                FROM judge_attempts failed JOIN judge_attempts retry ON retry.submission_id = failed.submission_id
                WHERE failed.id = 600 AND retry.attempt_no = 2
                """, Map.of(), Boolean.class)).isTrue();
        assertThat(attempts(600)).isEmpty();
        assertThat(attempts(700)).containsExactly(0);
        jdbc.update("DELETE FROM judge_notification_outbox WHERE attempt_id=700", Map.of());
    }

    @Test
    void claimSkipsFutureAttemptsAndRequiresAnAdvertisedRevisionAndLanguage() {
        insertAttempt(400, 1, 2);
        insertAttempt(500, 1, 2);
        jdbc.update("""
                UPDATE judge_attempts SET status = 'PENDING', judge_id = NULL, started_at = NULL,
                    lease_expires_at = NULL, available_at = statement_timestamp() + interval '1 hour'
                WHERE id = 400
                """, Map.of());
        jdbc.update("""
                UPDATE judge_attempts SET status = 'PENDING', judge_id = NULL, started_at = NULL,
                    lease_expires_at = NULL, available_at = statement_timestamp() - interval '1 second'
                WHERE id = 500
                """, Map.of());

        assertThat(queue.claim("fixture-worker", Set.of("soj15r3"), Set.of("PY3"))).isEmpty();
        assertThat(queue.claim("fixture-worker", Set.of("soj15r2"), Set.of("CPP17"))).isEmpty();
        assertThat(queue.claim("fixture-worker", Set.of("soj15r2", "soj15r3"), Set.of("PY3", "CPP17")))
                .get().satisfies(job -> {
                    assertThat(job.id()).isEqualTo(500);
                    assertThat(job.language()).isEqualTo("PY3");
                });
        assertThat(jdbc.queryForList("SELECT status FROM judge_attempts WHERE id=400", Map.of(), String.class))
                .containsExactly("PENDING");
    }

    @Test
    void wakeSignalRequiresTheAdvertisedRevisionAndLanguage() {
        var work = new JudgeWorkAvailable(15, 2, "PY3");
        assertThat(work.isSupportedBy(Set.of("soj15r2"), Set.of("PY3"))).isTrue();
        assertThat(work.isSupportedBy(Set.of("soj15r1"), Set.of("PY3"))).isFalse();
        assertThat(work.isSupportedBy(Set.of("soj15r2"), Set.of("CPP17"))).isFalse();
    }

    private static void insertAttempt(long id, int attempt) {
        insertAttempt(id, attempt, 1);
    }

    private static void insertAttempt(long id, int attempt, int revision) {
        var p = Map.of("id", id, "attempt", attempt, "revision", revision);
        jdbc.update("""
                INSERT INTO submissions (id, submitter_user_id, problem_id, problem_revision_no, language)
                VALUES (:id, 21, 15, :revision, 'PY3')
                """, p);
        jdbc.update("INSERT INTO submission_sources (submission_id, source_code) VALUES (:id, 'print(1)')", p);
        jdbc.update("""
                INSERT INTO judge_attempts (id, submission_id, problem_id, problem_revision_no, attempt_no,
                    status, judge_id, started_at, lease_expires_at)
                VALUES (:id, :id, 15, :revision, :attempt, 'RUNNING', 'fixture-worker',
                    statement_timestamp(), statement_timestamp() + interval '45 seconds')
                """, p);
    }

    private List<Integer> attempts(long id) {
        return jdbc.queryForList("SELECT attempts FROM judge_notification_outbox WHERE attempt_id=:id",
                Map.of("id", id), Integer.class);
    }
}
