package com.mirukusora26.soj.recommendation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 학습과 추천이 보는 판정, 문제 버전과 시각 경계를 일치시킨다. */
@Repository
class RecommendationData {
    private final JdbcTemplate jdbc;
    private final JdbcClient db;

    RecommendationData(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.db = JdbcClient.create(jdbc);
    }

    OffsetDateTime cutoff() {
        return db.sql("SELECT statement_timestamp()").query(OffsetDateTime.class).single();
    }

    // 첫 제출에 대한 최초 유효 판정만 사용한다. IE 이후의 정상 판정은 허용하고 재채점으로 정답을 바꾸지 않는다.
    List<PracticeHistory.Attempt> history(long owner, OffsetDateTime before) {
        return db.sql("""
                SELECT s.submitted_at, j.finished_at, j.verdict, r.difficulty, r.tags
                  FROM submission_solution_versions v
                  JOIN submissions s ON s.id = v.submission_id
                  JOIN problem_revisions r ON (r.problem_id, r.revision_no) = (s.problem_id, s.problem_revision_no)
                  JOIN LATERAL (
                     SELECT finished_at, verdict FROM judge_attempts
                      WHERE submission_id = v.submission_id AND status = 'FINISHED' AND verdict <> 'IE'
                        AND finished_at < :cutoff
                      ORDER BY attempt_no LIMIT 1
                  ) j ON true
                 WHERE v.owner_user_id = :owner AND v.version = 1 AND s.submitted_at <= j.finished_at
                """).param("owner", owner).param("cutoff", before)
                .query((rs, row) -> new PracticeHistory.Attempt(
                        rs.getObject("submitted_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("finished_at", OffsetDateTime.class).toInstant(),
                        problem(rs), "AC".equals(rs.getString("verdict")))).list();
    }

    private static PracticeHistory.Problem problem(ResultSet rs) throws SQLException {
        return new PracticeHistory.Problem(rs.getInt("difficulty"), List.of((String[]) readArray(rs, "tags")));
    }

    private static Object readArray(ResultSet rs, String column) throws SQLException {
        var array = rs.getArray(column);
        try {
            return array.getArray();
        } finally {
            array.free();
        }
    }

    record Candidate(long id, PracticeHistory.Problem problem, boolean attempted) {}

    /** 게시 포인터와 본인의 제출만 검사한다. 페이지 크기와 무관하게 전체 후보에서 상위 K개를 찾는다. */
    void candidates(long owner, OffsetDateTime before, Consumer<Candidate> accept) {
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    WITH mine AS (
                        SELECT s.problem_id, bool_or(EXISTS (
                            SELECT 1 FROM judge_attempts a
                             WHERE a.submission_id = s.id AND a.status = 'FINISHED'
                               AND a.verdict = 'AC' AND a.finished_at < ?
                        )) AS solved
                          FROM submissions s
                          JOIN problems published ON published.id = s.problem_id
                           AND published.published_revision_no IS NOT NULL
                         WHERE s.submitter_user_id = ? AND s.submitted_at < ?
                         GROUP BY s.problem_id
                    )
                    SELECT p.id, r.difficulty, r.tags, mine.problem_id IS NOT NULL AS attempted
                      FROM problems p
                      JOIN problem_revisions r ON (r.problem_id, r.revision_no) = (p.id, p.published_revision_no)
                      LEFT JOIN mine ON mine.problem_id = p.id
                     WHERE mine.solved IS NOT TRUE
                    """);
            statement.setObject(1, before);
            statement.setLong(2, owner);
            statement.setObject(3, before);
            statement.setFetchSize(256);
            return statement;
        }, rs -> {
            accept.accept(new Candidate(rs.getLong("id"), problem(rs), rs.getBoolean("attempted")));
        });
    }

    // 모델 저장소만 읽을 수 없을 때는 이 저장점까지만 되돌려 기본 추천을 계속한다.
    @Transactional(readOnly = true, propagation = Propagation.NESTED)
    public Optional<LogisticModel> load(long owner, OffsetDateTime before, int available) {
        return db.sql("""
                SELECT model_version, sample_count, coefficients FROM recommendation_models
                 WHERE owner_user_id = :owner AND trained_before <= :cutoff AND sample_count <= :available
                   AND array_ndims(coefficients) = 1
                """).param("owner", owner).param("cutoff", before).param("available", available)
                .query((rs, row) -> LogisticModel.load(rs.getString("model_version"), rs.getInt("sample_count"),
                        (Double[]) readArray(rs, "coefficients"))).optional().orElse(Optional.empty());
    }

    boolean save(long owner, OffsetDateTime before, int count, LogisticModel model) {
        return jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO recommendation_models(owner_user_id, model_version, trained_before, sample_count, coefficients)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (owner_user_id) DO UPDATE SET model_version = excluded.model_version,
                        trained_before = excluded.trained_before, sample_count = excluded.sample_count,
                        coefficients = excluded.coefficients
                    WHERE recommendation_models.trained_before < excluded.trained_before
                    """);
            statement.setLong(1, owner);
            statement.setString(2, LogisticModel.VERSION);
            statement.setObject(3, before);
            statement.setInt(4, count);
            statement.setArray(5, connection.createArrayOf("float8", Arrays.stream(model.coefficients()).boxed().toArray()));
            return statement;
        }) == 1;
    }
}
