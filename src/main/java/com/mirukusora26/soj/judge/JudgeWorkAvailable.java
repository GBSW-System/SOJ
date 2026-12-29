package com.mirukusora26.soj.judge;

import java.util.Set;

/** A submission or manual rejudge added a new attempt in the current transaction. */
public record JudgeWorkAvailable(long problemId, int revision, String language, boolean exam) {
    public JudgeWorkAvailable(long problemId, int revision, String language) {
        this(problemId, revision, language, false);
    }

    boolean isSupportedBy(Set<String> problems, Set<String> languages) {
        return languages.contains(language) && problems.contains(JudgeQueue.problemCode(problemId, revision, exam));
    }
}
