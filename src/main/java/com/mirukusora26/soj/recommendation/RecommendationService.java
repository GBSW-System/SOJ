package com.mirukusora26.soj.recommendation;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class RecommendationService {
    private static final System.Logger LOG = System.getLogger(RecommendationService.class.getName());
    private final RecommendationData data;

    RecommendationService(RecommendationData data) {
        this.data = data;
    }

    enum Method { LOGISTIC_REGRESSION, DIFFICULTY_TAGS }
    record Recommendation(long problemId, @Schema(minimum = "1", maximum = "5") int difficulty,
                          List<String> tags,
                          @Schema(types = {"number", "null"}, description = "첫 제출 AC 확률. 기본 추천·재도전에서는 null", minimum = "0", maximum = "1")
                          Double predictedProbability, String reason) {}
    record Recommendations(Method method, @Schema(types = {"string", "null"}) String modelVersion,
                           List<Recommendation> items) {}

    private record Ranked(RecommendationData.Candidate candidate, double distance, double familiarity, Double probability) {
        Recommendation item() {
            String reason;
            if (candidate.attempted()) reason = "아직 해결하지 못한 문제에 다시 도전해 보세요.";
            else if (probability != null) {
                reason = probability < 0.55 ? "현재 수준보다 조금 어려운 도전 문제예요."
                        : probability > 0.75 ? "익힌 내용을 확인하기 좋은 문제예요." : "첫 시도 정답 확률이 목표 범위에 들어요.";
            } else if (familiarity > 0) reason = "이전에 풀어 본 태그를 연습할 수 있어요.";
            else reason = "현재 연습 단계에 맞춰 난이도를 골랐어요.";
            return new Recommendation(candidate.id(), candidate.problem().difficulty(), candidate.problem().tags(), probability, reason);
        }
    }

    private static final Comparator<Ranked> BEST = Comparator.comparing((Ranked row) -> row.candidate().attempted())
            .thenComparingDouble(Ranked::distance)
            .thenComparing(Comparator.comparingDouble(Ranked::familiarity).reversed())
            .thenComparingLong(row -> row.candidate().id());

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Recommendations recommend(long user, int limit) {
        if (limit < 1 || limit > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "추천 개수는 1~50으로 지정하세요.");
        }
        var before = data.cutoff();
        var attempts = data.history(user, before);
        var profile = new PracticeHistory();
        attempts.forEach(profile::observe);
        // 후보 조회와 같은 스냅숏에서 읽는다. 저장 모델 조회 오류가 전체 트랜잭션을 중단하지 않도록 분리한다.
        var model = loadModel(user, before, attempts.size());
        var best = new PriorityQueue<>(limit, BEST.reversed());
        data.candidates(user, before, candidate -> {
            var features = profile.features(candidate.problem());
            Double probability = candidate.attempted() || model == null ? null : model.predict(features);
            double score = probability == null ? features.baseline() : probability;
            var ranked = new Ranked(candidate, Math.abs(score - LogisticModel.TARGET), features.familiarity(), probability);
            if (best.size() < limit) {
                best.add(ranked);
            } else if (BEST.compare(ranked, best.element()) < 0) {
                best.remove();
                best.add(ranked);
            }
        });
        var items = best.stream().sorted(BEST).map(Ranked::item).toList();
        boolean predicted = items.stream().anyMatch(item -> item.predictedProbability() != null);
        return new Recommendations(predicted ? Method.LOGISTIC_REGRESSION : Method.DIFFICULTY_TAGS,
                predicted ? LogisticModel.VERSION : null, items);
    }

    private LogisticModel loadModel(long user, OffsetDateTime before, int size) {
        if (size < LogisticModel.MIN_SAMPLES) return null;
        try {
            return data.load(user, before, size).orElse(null);
        } catch (DataAccessException unavailable) {
            LOG.log(System.Logger.Level.WARNING, "추천 모델을 읽을 수 없어 기본 추천을 사용합니다.");
            return null;
        }
    }
}
