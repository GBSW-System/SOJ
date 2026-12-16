package com.mirukusora26.soj.recommendation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/** 단일 사용자의 첫 제출에서 얻은 유효한 첫 판정만 누적한다. 소스, 이름, 다른 사용자의 통계는 받지 않는다. */
final class PracticeHistory {
    record Problem(int difficulty, List<String> tags) {}
    record Attempt(Instant submitted, Instant finished, Problem problem, boolean accepted) {}
    record Sample(Instant submitted, Instant finished, Features features, boolean accepted) {}

    record Features(int difficulty, double accuracy, double tagAccuracy, double familiarity, double level) {
        // 순서나 정규화 방식을 변경할 때는 저장 모델의 VERSION도 변경한다.
        double[] vector() {
            return new double[]{1, (difficulty - 3) / 2.0, 2 * accuracy - 1, 2 * tagAccuracy - 1, familiarity};
        }

        // 첫 이력이 없으면 2단계에서 시작한다. 익숙한 태그와 본인의 평균 수준을 반영하는 단순 비교 기준이다.
        double baseline() {
            return LogisticModel.sigmoid(0.62 + 0.9 * (level - difficulty) + (tagAccuracy - accuracy));
        }
    }

    private static final class Score {
        int count;
        int correct;

        void add(boolean accepted) {
            count++;
            if (accepted) correct++;
        }

        double rate(double prior) {
            return (correct + 4 * prior) / (count + 4.0);
        }
    }

    private final Score all = new Score();
    private final Map<String, Score> byTag = new HashMap<>();
    private int difficultySum;

    void observe(Attempt attempt) {
        all.add(attempt.accepted());
        difficultySum += attempt.problem().difficulty();
        for (String tag : attempt.problem().tags()) {
            byTag.computeIfAbsent(tag, ignored -> new Score()).add(attempt.accepted());
        }
    }

    Features features(Problem problem) {
        double accuracy = all.rate(0.5);
        double tagAccuracy = 0;
        double familiarity = 0;
        for (String tag : problem.tags()) {
            var score = byTag.get(tag);
            tagAccuracy += score == null ? accuracy : score.rate(accuracy);
            if (score != null) familiarity += score.count / (score.count + 4.0);
        }
        int size = problem.tags().size();
        double level = (8.0 + difficultySum) / (4 + all.count) + 2 * (accuracy - 0.5);
        return new Features(problem.difficulty(), accuracy, size == 0 ? accuracy : tagAccuracy / size,
                size == 0 ? 0 : familiarity / size, level);
    }

    /** 제출 순서와 채점 완료 순서가 다를 수 있다. 동시각 결과도 아직 알 수 없는 정보로 취급한다. */
    static List<Sample> timeline(List<Attempt> attempts) {
        var profile = new PracticeHistory();
        var pending = new PriorityQueue<>(Comparator.comparing(Attempt::finished));
        var samples = new ArrayList<Sample>(attempts.size());
        for (var event : attempts.stream().sorted(Comparator.comparing(Attempt::submitted)).toList()) {
            while (!pending.isEmpty() && pending.peek().finished().isBefore(event.submitted())) {
                profile.observe(pending.remove());
            }
            samples.add(new Sample(event.submitted(), event.finished(), profile.features(event.problem()), event.accepted()));
            pending.add(event);
        }
        return samples;
    }
}
