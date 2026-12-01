package com.mirukusora26.soj.web;

import com.mirukusora26.soj.judge.DmojBridge;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class HealthController {
    private final JdbcClient db;
    private final ObjectProvider<DmojBridge> bridge;

    HealthController(JdbcClient db, ObjectProvider<DmojBridge> bridge) {
        this.db = db;
        this.bridge = bridge;
    }

    record Health(String status, List<String> judgeLanguages) {}

    @GetMapping("/health")
    Health health() {
        try {
            db.sql("SELECT 1").query(Integer.class).single();
            var worker = bridge.getIfAvailable();
            return new Health("UP", worker == null ? List.of() : worker.onlineLanguages());
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "데이터베이스에 연결할 수 없습니다.");
        }
    }
}
