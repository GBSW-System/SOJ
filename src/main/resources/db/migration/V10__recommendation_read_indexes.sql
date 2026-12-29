CREATE INDEX ix_solution_versions_first_owner
    ON submission_solution_versions (owner_user_id, submission_id) WHERE version = 1;

CREATE INDEX ix_judge_attempts_recommendation_ac
    ON judge_attempts (submission_id, finished_at) WHERE status = 'FINISHED' AND verdict = 'AC';
