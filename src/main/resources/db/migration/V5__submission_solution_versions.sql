ALTER TABLE submissions
    ADD CONSTRAINT uq_submissions_solution_owner UNIQUE (id, submitter_user_id, problem_id);

ALTER TABLE submission_sources
    ADD COLUMN decomposition_strategy TEXT NOT NULL DEFAULT '',
    ADD CONSTRAINT chk_submission_sources_strategy_size
        CHECK (OCTET_LENGTH(decomposition_strategy) <= 16384);

CREATE TABLE submission_solution_version_counters (
    owner_user_id BIGINT NOT NULL CHECK (owner_user_id > 0),
    problem_id BIGINT NOT NULL REFERENCES problems (id),
    last_version INTEGER NOT NULL CHECK (last_version > 0),
    PRIMARY KEY (owner_user_id, problem_id)
);

CREATE TABLE submission_solution_versions (
    submission_id BIGINT PRIMARY KEY REFERENCES submission_sources (submission_id),
    owner_user_id BIGINT NOT NULL,
    problem_id BIGINT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    UNIQUE (owner_user_id, problem_id, version),
    CONSTRAINT fk_submission_solution_owner FOREIGN KEY (submission_id, owner_user_id, problem_id)
        REFERENCES submissions (id, submitter_user_id, problem_id)
);

-- 이전 제출은 저장된 원본이 있는 경우 사용자와 문제별 제출 ID 순서로 번호를 부여한다.
INSERT INTO submission_solution_versions (submission_id, owner_user_id, problem_id, version)
SELECT s.id, s.submitter_user_id, s.problem_id,
       CAST(ROW_NUMBER() OVER (PARTITION BY s.submitter_user_id, s.problem_id ORDER BY s.id) AS INTEGER)
FROM submissions s JOIN submission_sources src ON src.submission_id = s.id;

INSERT INTO submission_solution_version_counters (owner_user_id, problem_id, last_version)
SELECT owner_user_id, problem_id, MAX(version)
FROM submission_solution_versions GROUP BY owner_user_id, problem_id;

-- 원본이 실제로 저장됐을 때만 번호를 부여한다. 제출 롤백은 번호 증가도 함께 되돌린다.
CREATE FUNCTION add_submission_solution_version() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    WITH numbered AS (
        INSERT INTO submission_solution_version_counters AS counter (owner_user_id, problem_id, last_version)
        SELECT submitter_user_id, problem_id, 1 FROM submissions WHERE id = NEW.submission_id
        ON CONFLICT (owner_user_id, problem_id) DO UPDATE SET last_version = counter.last_version + 1
        RETURNING owner_user_id, problem_id, last_version
    )
    INSERT INTO submission_solution_versions (submission_id, owner_user_id, problem_id, version)
    SELECT NEW.submission_id, owner_user_id, problem_id, last_version FROM numbered;
    RETURN NULL;
END;
$$;

CREATE TRIGGER record_submission_solution_version
    AFTER INSERT ON submission_sources
    FOR EACH ROW EXECUTE FUNCTION add_submission_solution_version();
