package com.mirukusora26.soj.judge;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "SOJ_SOLUTION_TEST_JDBC_URL", matches = ".+")
class ExamJudgeQueueTests {
    @Test
    void expiredAttemptIsFencedAndCannotPublishAPracticeResult() {
        String name = "exam_queue_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(System.getenv("SOJ_SOLUTION_TEST_JDBC_URL"),
                System.getenv("SOJ_SOLUTION_TEST_DB_USER"), System.getenv("SOJ_SOLUTION_TEST_DB_PASSWORD"));
        var flyway = Flyway.configure().dataSource(source).schemas(name).cleanDisabled(false).load();
        flyway.migrate();
        source.setSchema(name);
        try {
            var jdbc = new NamedParameterJdbcTemplate(source);
            var sql = jdbc.getJdbcTemplate();
            var queue = new JudgeQueue(jdbc, new JdbcTransactionManager(source), true);
            sql.execute("""
                    INSERT INTO exam_groups (teacher_id,name,selection_id,mode) VALUES (1,'cohort','test','SNAPSHOT');
                    INSERT INTO exams (group_id,title,notice,starts_at,ends_at,attempt_limit,languages,total_points,scheduled_at)
                    VALUES (1,'test','notice',now()-interval '1 hour',now()-interval '1 minute',1,ARRAY['PY3'],30,now());
                    INSERT INTO exam_candidates (exam_id,user_id,entered_at) VALUES (1,51,now()-interval '1 hour');
                    INSERT INTO exam_problems (exam_id,title,statement,input_description,output_description,points,
                        time_limit_ms,memory_limit_kib) VALUES (1,'fixture','body','in','out',30,2000,65536);
                    INSERT INTO exam_test_cases VALUES (1000000000001,1,'a','b');
                    INSERT INTO exam_submissions (exam_id,user_id,problem_id,revision,language,request_key,source_code,submitted_at)
                    VALUES (1,51,1000000000001,1,'PY3',gen_random_uuid(),'# inert',now()-interval '2 minutes');
                    INSERT INTO exam_attempts (submission_id,attempt_no) VALUES (1000000000001,1);
                    """);
            var codes = Set.of("exam1000000000001r1");
            var languages = Set.of("PY3");
            assertThat(queue.claim("one", Set.of("soj1000000000001r1"), languages)).isEmpty();
            assertThat(queue.claim("one", codes, Set.of("JAVA"))).isEmpty();
            var original = queue.claim("one", codes, languages).orElseThrow();
            assertThat(original.exam()).isTrue();
            assertThat(original.caseNumbers()).containsExactly(1);
            assertThat(queue.renew(original, "two")).isFalse();
            sql.execute("UPDATE exam_attempts SET lease_expires_at=now()-interval '1 minute'");
            assertThat(queue.renew(original, "one")).isFalse();
            queue.recoverExpired();
            sql.execute("UPDATE exam_attempts SET available_at=now() WHERE status='PENDING'");
            var retry = queue.claim("two", codes, languages).orElseThrow();
            assertThat(retry.id()).isNotEqualTo(original.id());
            assertThat(queue.renew(retry, "two")).isTrue();
            queue.finish(original, "one", "AC", 1, 1, null, List.of());
            queue.finish(retry, "one", "AC", 1, 1, null, List.of());
            queue.finish(retry, "two", "WA", 1, 1, null, List.of());
            assertThat(sql.queryForList("SELECT verdict FROM exam_attempts ORDER BY attempt_no", String.class))
                    .containsExactly("IE", "WA");
            assertThat(sql.queryForObject("SELECT grade_revision FROM exam_candidates", Long.class)).isEqualTo(2);
            for (String table : List.of("judge_attempts", "judge_notification_outbox", "submission_solution_versions")) {
                assertThat(sql.queryForObject("SELECT count(*) FROM " + table, Long.class)).isZero();
            }
        } finally {
            flyway.clean();
        }
    }
}
