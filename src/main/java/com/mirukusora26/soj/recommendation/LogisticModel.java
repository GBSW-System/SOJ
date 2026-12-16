package com.mirukusora26.soj.recommendation;

import java.util.List;
import java.util.Optional;

/** 개인별 첫 제출 AC 확률을 추정한다. 학습과 예측 모두 동일한 특징 추출기를 사용한다. */
final class LogisticModel {
    static final String VERSION = "first-ac-lr-v1";
    static final int MIN_SAMPLES = 30;
    static final double TARGET = 0.65;
    private static final int DIMENSION = 5;
    private final double[] weights;

    private LogisticModel(double[] weights) {
        this.weights = weights;
    }

    static Optional<LogisticModel> load(String version, int sampleCount, Double[] values) {
        if (!VERSION.equals(version) || sampleCount < MIN_SAMPLES || values == null || values.length != DIMENSION) {
            return Optional.empty();
        }
        double[] weights = new double[DIMENSION];
        for (int i = 0; i < DIMENSION; i++) {
            if (values[i] == null || !Double.isFinite(values[i]) || Math.abs(values[i]) > 100) {
                return Optional.empty();
            }
            weights[i] = values[i];
        }
        return Optional.of(new LogisticModel(weights));
    }

    double[] coefficients() {
        return weights.clone();
    }

    double predict(PracticeHistory.Features features) {
        return sigmoid(dot(weights, features.vector()));
    }

    static double sigmoid(double logit) {
        return 1.0 / (1.0 + Math.exp(-logit));
    }

    private static double dot(double[] a, double[] b) {
        double value = 0;
        for (int j = 0; j < a.length; j++) value += a[j] * b[j];
        return value;
    }

    /** 절편을 제외한 계수에 L2 규제를 적용하고, 평균 로그 손실의 기울기를 따라 갱신한다. */
    static Optional<LogisticModel> fit(List<PracticeHistory.Sample> samples) {
        int n = samples.size();
        long positives = samples.stream().filter(PracticeHistory.Sample::accepted).count();
        if (n < MIN_SAMPLES || positives < 5 || n - positives < 5
                || samples.stream().map(s -> s.features().difficulty()).distinct().limit(2).count() < 2) {
            return Optional.empty();
        }
        var x = samples.stream().map(s -> s.features().vector()).toArray(double[][]::new);
        var w = new double[DIMENSION];
        for (int step = 0; step < 500; step++) {
            var gradient = new double[DIMENSION];
            for (int i = 0; i < n; i++) {
                double error = sigmoid(dot(w, x[i])) - (samples.get(i).accepted() ? 1 : 0);
                for (int j = 0; j < DIMENSION; j++) gradient[j] += error * x[i][j];
            }
            double maxChange = 0;
            for (int j = 0; j < DIMENSION; j++) {
                double change = 0.75 * (gradient[j] / n + (j == 0 ? 0 : 0.01 * w[j]));
                w[j] -= change;
                maxChange = Math.max(maxChange, Math.abs(change));
            }
            if (maxChange < 1e-7) break;
        }
        return Optional.of(new LogisticModel(w));
    }
}
