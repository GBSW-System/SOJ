-- 시험 우선 PK만 있으면 본인 목록도 다른 응시자 전체를 훑는다.
CREATE INDEX ix_exam_candidates_user ON exam_candidates (user_id, exam_id);
CREATE INDEX ix_exam_groups_teacher ON exam_groups (teacher_id, id);
CREATE INDEX ix_exam_changes_history ON exam_changes (exam_id, id);
