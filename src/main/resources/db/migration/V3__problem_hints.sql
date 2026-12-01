-- 힌트의 순서와 본문은 함께 게시되는 문제 버전에 속한다.
CREATE TABLE problem_hints (
    problem_id BIGINT NOT NULL,
    revision_no INTEGER NOT NULL,
    hint_no INTEGER NOT NULL,
    hint_text TEXT NOT NULL,
    PRIMARY KEY (problem_id, revision_no, hint_no),
    CONSTRAINT fk_problem_hints_revision
        FOREIGN KEY (problem_id, revision_no) REFERENCES problem_revisions (problem_id, revision_no),
    CONSTRAINT chk_problem_hints_number CHECK (hint_no > 0),
    CONSTRAINT chk_problem_hints_text CHECK (hint_text ~ '[^[:space:]]')
);
