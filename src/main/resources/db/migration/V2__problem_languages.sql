-- code는 SOJ 제출과 DMOJ 채점 요청에서 공통으로 사용하는 실행기 ID다.
CREATE TABLE languages (
    code VARCHAR(16) COLLATE "C" NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    PRIMARY KEY (code)
);

INSERT INTO languages (code, display_name) VALUES
    ('PY3', 'Python 3'),
    ('PYPY3', 'PyPy 3'),
    ('CPP17', 'C++17'),
    ('CPP20', 'C++20'),
    ('CPP23', 'C++23'),
    ('C11', 'C11'),
    ('C23', 'C23'),
    ('RUST', 'Rust'),
    ('JAVA', 'Java'),
    ('KOTLIN', 'Kotlin'),
    ('GO', 'Go'),
    ('NODEJS', 'JavaScript (Node.js)'),
    ('MONOCS', 'C# (Mono)'),
    ('SWIFT', 'Swift'),
    ('RUBY', 'Ruby'),
    ('PHP', 'PHP'),
    ('DART', 'Dart'),
    ('LUA', 'Lua'),
    ('SCALA', 'Scala'),
    ('PAS', 'Pascal');

-- 새 버전은 작성자가 허용 언어를 지정한 뒤 해당 언어로 제출을 받을 수 있다.
CREATE TABLE problem_revision_languages (
    problem_id BIGINT NOT NULL,
    revision_no INTEGER NOT NULL,
    language VARCHAR(16) COLLATE "C" NOT NULL,
    PRIMARY KEY (problem_id, revision_no, language),
    CONSTRAINT fk_problem_revision_languages_revision
        FOREIGN KEY (problem_id, revision_no) REFERENCES problem_revisions (problem_id, revision_no),
    CONSTRAINT fk_problem_revision_languages_language
        FOREIGN KEY (language) REFERENCES languages (code)
);

-- V1에서 존재하던 버전에는 이전에 허용되던 두 언어를 유지한다.
INSERT INTO problem_revision_languages (problem_id, revision_no, language)
SELECT revision.problem_id, revision.revision_no, language.code
FROM problem_revisions AS revision
CROSS JOIN languages AS language
WHERE language.code IN ('PY3', 'CPP17');

ALTER TABLE submissions
    ADD CONSTRAINT fk_submissions_allowed_language
        FOREIGN KEY (problem_id, problem_revision_no, language)
        REFERENCES problem_revision_languages (problem_id, revision_no, language),
    DROP CONSTRAINT chk_submissions_language;
