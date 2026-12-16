package com.mirukusora26.soj.recommendation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToDoubleFunction;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static com.mirukusora26.soj.recommendation.PracticeHistory.*;
import static org.assertj.core.api.Assertions.assertThat;

class LogisticModelTests {
    private static final Problem DP = new Problem(3, List.of("dp"));

    private Attempt attempt(long submitted, long finished, boolean accepted) {
        return new Attempt(Instant.ofEpochSecond(submitted), Instant.ofEpochSecond(finished), DP, accepted);
    }

    @Test
    void lateGradesAndFutureOutcomesNeverEnterEarlierFeatures() {
        var a = timeline(List.of(attempt(10, 30, true), attempt(20, 21, false),
                attempt(30, 31, true), attempt(40, 41, false)));
        var b = timeline(List.of(attempt(40, 41, true), attempt(30, 31, false),
                attempt(20, 21, false), attempt(10, 30, false)));
        assertThat(a.get(0).features()).isEqualTo(a.get(1).features());
        assertThat(a.get(2).features().accuracy()).isEqualTo(0.4);
        assertThat(a.get(2).features().tagAccuracy()).isLessThan(0.4);
        assertThat(a.get(2).features()).isEqualTo(b.get(2).features());
        assertThat(a.get(3).features()).isNotEqualTo(b.get(3).features());
    }

    @Test
    void missingClassesOrDamagedModelsCannotBecomePredictions() {
        assertThat(LogisticModel.fit(timeline(java.util.Collections.nCopies(60, attempt(1, 2, true))))).isEmpty();
        assertThat(LogisticModel.load("future-version", 50, new Double[]{1., 0., 0., 0., 0.})).isEmpty();
        assertThat(LogisticModel.load(LogisticModel.VERSION, 50, new Double[]{1., Double.NaN, 0., 0., 0.})).isEmpty();
        assertThat(LogisticModel.load(LogisticModel.VERSION, 50, new Double[]{1., 0.})).isEmpty();
    }

    @Test
    void timeSplitPurgesUnfinishedTrainingRowsAndComparesBothRankers() {
        var random = new Random(20261216);
        var events = new ArrayList<Attempt>();
        for (int i = 0; i < 1200; i++) {
            int level = 1 + random.nextInt(5);
            String tag = random.nextBoolean() ? "math" : "graph";
            double probability = syntheticProbability(level, tag);
            events.add(new Attempt(Instant.ofEpochSecond(i * 10L), Instant.ofEpochSecond(i == 900 ? 9800 : i * 10L + 1),
                    new Problem(level, List.of(tag)), random.nextDouble() < probability));
        }
        var rows = timeline(events);
        var result = RecommendationTrainer.evaluate(rows).orElseThrow();
        System.out.println("Synthetic history " + result);
        assertThat(result.trainCount()).isEqualTo(959);
        assertThat(result.testCount()).isEqualTo(240);
        assertThat(result.logistic().brier()).isLessThan(result.baseline().brier());
        assertThat(result.logistic().calibrationError()).isBetween(0.0, 0.2);
        assertThat(result.logistic().top10TargetGap()).isLessThan(0.35);
        var model = LogisticModel.fit(rows).orElseThrow();
        var profile = new PracticeHistory();
        events.forEach(profile::observe);
        var easy = profile.features(new Problem(1, List.of("math")));
        var hard = profile.features(new Problem(5, List.of("graph")));
        assertThat(model.predict(easy)).isGreaterThan(model.predict(hard));
        assertThat(model.predict(profile.features(new Problem(3, List.of("math")))))
                .isGreaterThan(model.predict(profile.features(new Problem(3, List.of("graph")))));
    }

    private static double syntheticProbability(int level, String tag) {
        return LogisticModel.sigmoid(0.6 - 1.5 * (level - 3) + (tag.equals("math") ? 1.2 : -1.2));
    }

    // 합성 데이터에서만 알 수 있는 실제 생성 확률과 65% 목표 간 거리로 순위를 점검한다.
    private record Candidate(Features features, double truth) {}

    private static double targetError(List<Candidate> candidates, ToDoubleFunction<Features> predict) {
        return candidates.stream().sorted(Comparator.comparingDouble(
                row -> Math.abs(predict.applyAsDouble(row.features()) - LogisticModel.TARGET)))
                .limit(10).mapToDouble(row -> Math.abs(row.truth() - LogisticModel.TARGET)).average().orElseThrow();
    }

    @Test
    void comparesRankingAtOneFixedCutoffAcrossIndependentSyntheticStudents() {
        double baseline = 0;
        double learned = 0;
        for (int learner = 0; learner < 20; learner++) {
            var profile = new PracticeHistory();
            var rows = new ArrayList<Attempt>();
            var candidates = new ArrayList<Candidate>();
            var random = new Random(1000 + learner);
            for (int i = 0; i < 600; i++) {
                var problem = new Problem(1 + random.nextInt(5), List.of(random.nextBoolean() ? "math" : "graph"));
                double p = syntheticProbability(problem.difficulty(), problem.tags().getFirst());
                if (i < 500) {
                    var attempt = new Attempt(Instant.ofEpochSecond(2L * i), Instant.ofEpochSecond(2L * i + 1),
                            problem, random.nextDouble() < p);
                    rows.add(attempt);
                    profile.observe(attempt);
                } else {
                    candidates.add(new Candidate(profile.features(problem), p));
                }
            }
            var model = LogisticModel.fit(timeline(rows)).orElseThrow();
            baseline += targetError(candidates, Features::baseline);
            learned += targetError(candidates, model::predict);
        }
        System.out.printf(java.util.Locale.ROOT, "Synthetic top10 mean distance baseline=%.4f logistic=%.4f%n",
                baseline / 20, learned / 20);
        assertThat(learned).isLessThan(baseline);
    }
}
