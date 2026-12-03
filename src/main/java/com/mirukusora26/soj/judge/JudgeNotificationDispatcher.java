package com.mirukusora26.soj.judge;

import com.mirukusora26.sbe.starter.CoreNotificationsClient;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 결과 저장 후 별도 작업에서 코어에 알림을 보낸다. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "soj.notifications.enabled", havingValue = "true")
class JudgeNotificationDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(JudgeNotificationDispatcher.class);
    private final NamedParameterJdbcTemplate jdbc;
    private final CoreNotificationsClient notifications;

    JudgeNotificationDispatcher(NamedParameterJdbcTemplate jdbc, CoreNotificationsClient notifications) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        if (!notifications.isConfigured()) {
            throw new IllegalStateException("채점 알림을 사용하려면 코어 서비스 계정을 설정하세요.");
        }
    }

    /** 재시도 예정 시각을 먼저 저장해 여러 SOJ 인스턴스에서도 같은 행을 동시에 잡지 않는다. */
    @Scheduled(fixedDelay = 2000)
    void dispatch() {
        var pending = jdbc.query("""
                WITH due AS (
                    SELECT attempt_id FROM judge_notification_outbox
                    WHERE next_attempt_at <= statement_timestamp() AND attempts < 12
                    ORDER BY next_attempt_at, attempt_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE judge_notification_outbox n
                    SET attempts = n.attempts + 1,
                        next_attempt_at = statement_timestamp()
                            + make_interval(secs => LEAST(900, (20 * (1 << n.attempts))))
                    FROM due WHERE n.attempt_id = due.attempt_id
                    RETURNING n.attempt_id, n.attempts
                )
                SELECT n.attempt_id, n.attempts, s.id, s.submitter_user_id
                FROM claimed n JOIN judge_attempts a ON a.id = n.attempt_id
                JOIN submissions s ON s.id = a.submission_id
                """, Map.of(), (row, index) -> new Delivery(row.getLong(1), row.getInt(2),
                row.getLong(3), row.getLong(4)));
        for (var delivery : pending) {
            if (notifications.send(delivery.userId(), "submission.graded", Long.toString(delivery.submissionId()),
                    "judge-attempt:" + delivery.attemptId())) {
                jdbc.update("DELETE FROM judge_notification_outbox WHERE attempt_id=:id",
                        Map.of("id", delivery.attemptId()));
            } else if (delivery.attempt() == 12) {
                LOG.warn("채점 알림 전송 한도에 도달했습니다. attemptId={}", delivery.attemptId());
            }
        }
    }

    private record Delivery(long attemptId, int attempt, long submissionId, long userId) {}
}
