-- 연습 문제, 학습 이력, AI 문맥 및 공개 재채점 경로와 외래 키를 공유하지 않는다.
CREATE TABLE exam_groups (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    teacher_id bigint NOT NULL CHECK (teacher_id > 0),
    name varchar(120) NOT NULL,
    selection_id varchar(256) NOT NULL,
    mode text NOT NULL CHECK (mode IN ('SNAPSHOT','SYNC')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE exams (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    group_id bigint NOT NULL REFERENCES exam_groups,
    title varchar(160) NOT NULL,
    notice text NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (ends_at > starts_at),
    attempt_limit integer NOT NULL CHECK (attempt_limit BETWEEN 1 AND 100),
    languages text[] NOT NULL CHECK (cardinality(languages) > 0),
    total_points integer NOT NULL CHECK (total_points > 0),
    scheduled_at timestamptz,
    closed_at timestamptz,
    released boolean NOT NULL DEFAULT false,
    revision bigint NOT NULL DEFAULT 1,
    CHECK (NOT released OR scheduled_at IS NOT NULL)
);

-- 문제를 수정할 때는 새 세트로 등록한다. 확정한 버전과 채점 자료는 재채점에도 그대로 사용한다.
CREATE TABLE exam_problems (
    id bigint GENERATED ALWAYS AS IDENTITY (START WITH 1000000000001) PRIMARY KEY,
    exam_id bigint NOT NULL REFERENCES exams,
    revision integer NOT NULL DEFAULT 1 CHECK (revision = 1),
    title varchar(160) NOT NULL,
    statement text NOT NULL,
    input_description text NOT NULL,
    output_description text NOT NULL,
    points integer NOT NULL CHECK (points BETWEEN 1 AND 10000),
    time_limit_ms integer NOT NULL CHECK (time_limit_ms BETWEEN 1 AND 30000),
    memory_limit_kib integer NOT NULL CHECK (memory_limit_kib BETWEEN 1 AND 1048576),
    UNIQUE (exam_id, id, revision)
);
CREATE TABLE exam_test_cases (
    problem_id bigint NOT NULL REFERENCES exam_problems,
    case_no integer NOT NULL CHECK (case_no BETWEEN 1 AND 100),
    input_data bytea NOT NULL,
    expected_output bytea NOT NULL,
    PRIMARY KEY (problem_id, case_no)
);

-- 예약 공지 시점의 응시자 명단. 이후 명단 유입은 차단하고 접근 시 코어 회수를 별도로 확인한다.
CREATE TABLE exam_candidates (
    exam_id bigint NOT NULL REFERENCES exams,
    user_id bigint NOT NULL CHECK (user_id > 0),
    entered_at timestamptz,
    extra_attempts integer NOT NULL DEFAULT 0 CHECK (extra_attempts BETWEEN 0 AND 100),
    extra_minutes integer NOT NULL DEFAULT 0 CHECK (extra_minutes BETWEEN 0 AND 10080),
    grade_revision bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (exam_id, user_id)
);

CREATE TABLE exam_submissions (
    id bigint GENERATED ALWAYS AS IDENTITY (START WITH 1000000000001) PRIMARY KEY,
    exam_id bigint NOT NULL,
    user_id bigint NOT NULL,
    problem_id bigint NOT NULL,
    revision integer NOT NULL,
    language varchar(16) COLLATE "C" NOT NULL REFERENCES languages (code),
    request_key uuid NOT NULL,
    source_code text NOT NULL CHECK (octet_length(source_code) BETWEEN 1 AND 65536),
    submitted_at timestamptz NOT NULL,
    FOREIGN KEY (exam_id, user_id) REFERENCES exam_candidates,
    FOREIGN KEY (exam_id, problem_id, revision) REFERENCES exam_problems (exam_id, id, revision),
    UNIQUE (exam_id, user_id, request_key)
);

CREATE TABLE exam_attempts (
    id bigint GENERATED ALWAYS AS IDENTITY (START WITH 1000000000001) PRIMARY KEY,
    submission_id bigint NOT NULL REFERENCES exam_submissions,
    attempt_no integer NOT NULL CHECK (attempt_no > 0),
    retry_no integer NOT NULL DEFAULT 0 CHECK (retry_no BETWEEN 0 AND 2),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','FINISHED')),
    judge_id text,
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    started_at timestamptz,
    lease_expires_at timestamptz,
    finished_at timestamptz,
    verdict text,
    UNIQUE (submission_id, attempt_no),
    CHECK ((status = 'FINISHED') = (verdict IS NOT NULL)),
    CHECK ((status = 'RUNNING') = (lease_expires_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_exam_active ON exam_attempts (submission_id) WHERE status <> 'FINISHED';
CREATE INDEX ix_exam_queue ON exam_attempts (available_at,id) WHERE status = 'PENDING';
CREATE INDEX ix_exam_expired ON exam_attempts (lease_expires_at,id) WHERE status = 'RUNNING';

CREATE TABLE exam_changes (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    exam_id bigint NOT NULL REFERENCES exams,
    teacher_id bigint NOT NULL,
    action text NOT NULL CHECK (action IN ('PUBLISH','ADJUST','CLOSE','REJUDGE','RELEASE','WITHDRAW')),
    user_id bigint,
    submission_id bigint REFERENCES exam_submissions,
    extra_minutes integer,
    extra_attempts integer,
    reason varchar(500),
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (exam_id, user_id) REFERENCES exam_candidates,
    CHECK (action NOT IN ('ADJUST','CLOSE') OR length(btrim(reason)) > 0 AND reason IS NOT NULL)
);
