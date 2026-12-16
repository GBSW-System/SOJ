package com.mirukusora26.soj.recommendation;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.ToDoubleFunction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 웹 요청과 분리한 SOJ 전용 학습 작업. 한 번에 지정한 한 사용자의 계수만 평가하고 갱신한다. */
public final class RecommendationTrainer {
    private RecommendationTrainer() {}

    public static void main(String[] args) {
        long user = Long.parseLong(required("SOJ_TRAIN_USER_ID"));
        if (user < 1) throw new IllegalArgumentException("양수 사용자 ID가 필요합니다.");
        var source = new DriverManagerDataSource(required("SPRING_DATASOURCE_URL"),
                required("SPRING_DATASOURCE_USERNAME"), required("SPRING_DATASOURCE_PASSWORD"));
        train(new RecommendationData(new JdbcTemplate(source)), user);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " 환경변수가 필요합니다.");
        return value;
    }

    static boolean train(RecommendationData data, long user) {
        var cutoff = data.cutoff();
        var samples = PracticeHistory.timeline(data.history(user, cutoff));
        var evaluation = evaluate(samples);
        if (evaluation.isEmpty()) {
            System.out.println("시간순 학습·평가 데이터가 부족합니다. 기존 모델은 변경하지 않습니다.");
            return false;
        }
        System.out.println(evaluation.get());
        var model = LogisticModel.fit(samples).orElseThrow();
        boolean saved = data.save(user, cutoff, samples.size(), model);
        System.out.println(saved ? "저장 완료 " + LogisticModel.VERSION : "더 최근의 학습 결과가 있습니다.");
        return saved;
    }

    record Evaluation(int trainCount, int testCount, Metrics baseline, Metrics logistic) {}

    /** 평가 시점 이후에 채점이 끝난 제출은 학습에 포함하지 않는다. 동일한 시각의 제출은 모두 같은 편에 둔다. */
    static Optional<Evaluation> evaluate(List<PracticeHistory.Sample> timeline) {
        if (timeline.size() < LogisticModel.MIN_SAMPLES) return Optional.empty();
        Instant split = timeline.get(timeline.size() * 4 / 5).submitted();
        var train = timeline.stream().filter(s -> s.submitted().isBefore(split) && s.finished().isBefore(split)).toList();
        var test = timeline.stream().filter(s -> !s.submitted().isBefore(split)).toList();
        if (test.size() < 8) return Optional.empty();
        return LogisticModel.fit(train).map(model -> new Evaluation(train.size(), test.size(),
                measure(test, PracticeHistory.Features::baseline), measure(test, model::predict)));
    }

    record Metrics(double brier, double calibrationError, double top10AcRate, double top10TargetGap) {
        @Override public String toString() {
            return String.format(Locale.ROOT, "Brier=%.4f ECE=%.4f top10AC=%.4f targetGap=%.4f",
                    brier, calibrationError, top10AcRate, top10TargetGap);
        }
    }

    // 동일한 평가 제출 집합에서 확률 오차, 10구간 보정 오차와 목표 확률에 가까운 상위 10건의 실제 AC 비율을 비교한다.
    private static Metrics measure(List<PracticeHistory.Sample> test, ToDoubleFunction<PracticeHistory.Features> predict) {
        double[] gaps = new double[10];
        double squared = 0;
        for (var row : test) {
            double p = predict.applyAsDouble(row.features());
            double gap = p - (row.accepted() ? 1 : 0);
            gaps[Math.min(9, (int) (p * 10))] += gap;
            squared += gap * gap;
        }
        double calibration = 0;
        for (double gap : gaps) calibration += Math.abs(gap);
        var nearest = test.stream().sorted(Comparator.comparingDouble(
                row -> Math.abs(predict.applyAsDouble(row.features()) - LogisticModel.TARGET))).limit(10).toList();
        double ac = nearest.stream().filter(PracticeHistory.Sample::accepted).count() / (double) nearest.size();
        return new Metrics(squared / test.size(), calibration / test.size(), ac, Math.abs(ac - LogisticModel.TARGET));
    }
}
