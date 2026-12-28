package com.mirukusora26.soj.exam;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import static com.mirukusora26.soj.exam.ExamModel.*;

/** 공식 코어 API 전용 연결. 토큰은 리다이렉트·응답·예외에 전달하지 않는다. */
@Component
final class ExamDirectory {
    private static final String DELEGATED = "/service-account/delegations/directory/";
    private final HttpClient transport;
    private final RestClient http;
    private final boolean configured;

    ExamDirectory(RestClient.Builder builder, @Value("${sbe.core.base-url}") String base,
                  Environment environment,
                  @Value("${sbe.core.allow-loopback-http:false}") boolean local,
                  @Value("${sbe.core.connect-timeout:2s}") Duration connect,
                  @Value("${sbe.core.read-timeout:4s}") Duration read) {
        URI uri = URI.create(base);
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !("https".equalsIgnoreCase(uri.getScheme()) || (local && "http".equalsIgnoreCase(uri.getScheme())
                && InetAddress.ofLiteral(uri.getHost()).isLoopbackAddress()))) {
            throw new IllegalArgumentException("코어 API 주소를 확인하세요.");
        }
        String token = environment.getRequiredProperty("sbe.core.service-token");
        configured = !token.isBlank();
        String prefix = base.replaceFirst("/+$", "");
        transport = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(read);
        http = builder.clone().baseUrl(prefix.endsWith("/api/sbe") ? prefix : prefix + "/api/sbe")
                .requestFactory(factory).defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    @PreDestroy void close() { transport.shutdownNow(); }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Match(Long groupId, Long userId, String kind, String name) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Search(List<Match> items, Long nextAfterId) {}

    Search search(String authorization, String type, String query, Long afterId) {
        check("groups".equals(type) || "users".equals(type), "검색 종류를 확인하세요.");
        check(valid(query, 100, false) && (afterId == null || afterId > 0), "검색어와 커서를 확인하세요.");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", authorization.substring(7));
        if (!query.isBlank()) body.put("query", query);
        if (afterId != null) body.put("afterId", afterId);
        body.put("limit", 50);
        return request(DELEGATED + type + "/search", body, Search.class);
    }

    DirectoryPage select(String authorization, GroupInput in) {
        check(valid(in.name(), 120, true) && ("SNAPSHOT".equals(in.mode()) || "SYNC".equals(in.mode())),
                "그룹명과 명단 방식을 확인하세요.");
        var groups = ids(in.groupIds());
        check(groups.size() <= 100, "그룹은 최대 100개까지 선택할 수 있습니다.");
        var users = ids(in.userIds());
        check(!groups.isEmpty() || !users.isEmpty(), "하나 이상의 그룹 또는 개인을 선택하세요.");
        return collect(authorization, request(DELEGATED + "selections/resolve",
                Map.of("token", authorization.substring(7), "groupIds", groups,
                        "userIds", users, "excludeUserIds", ids(in.excludeUserIds()), "mode", in.mode()),
                DirectoryPage.class));
    }

    private List<Long> ids(List<Long> values) {
        if (values == null) return List.of();
        check(values.size() <= 500 && values.stream().allMatch(v -> v != null && v > 0), "대상 ID를 확인하세요.");
        return values.stream().distinct().toList();
    }

    private record Membership(List<String> selectionIds) {}

    // 그룹마다 명단을 내려받지 않고 본인에게 아직 유효한 선택 ID만 가져온다. 요청 간 캐시하지 않는다.
    Set<String> mine(String authorization) {
        var result = request(DELEGATED + "my-selections", Map.of("token", authorization.substring(7)), Membership.class);
        if (result.selectionIds() == null || result.selectionIds().stream().anyMatch(id -> id == null || id.isBlank())) {
            throw unavailable();
        }
        return Set.copyOf(result.selectionIds());
    }

    // 교사 조회는 모든 페이지에서 현재 위임을 새로 검증한다. 서비스 동기화로 대체하지 않는다.
    List<Member> members(String authorization, String selectionId) {
        var page = page(authorization, selectionId, null);
        if (!selectionId.equals(page.selectionId())) throw unavailable();
        return collect(authorization, page).items();
    }

    private DirectoryPage page(String authorization, String selectionId, Long after) {
        String token = authorization.substring(7);
        return request("/service-account/directory/selections/{id}/members",
                after == null ? Map.of("token", token) : Map.of("token", token, "afterId", after),
                DirectoryPage.class, selectionId);
    }

    private DirectoryPage collect(String authorization, DirectoryPage page) {
        String id = page.selectionId();
        if (id == null || !id.matches("[a-zA-Z0-9_-]{1,256}")) throw unavailable();
        Map<Long, Member> users = new LinkedHashMap<>();
        long cursor = 0;
        for (int n = 0; n < 100; n++) {
            if (!id.equals(page.selectionId()) || page.items() == null) throw unavailable();
            for (Member member : page.items()) {
                if (member == null || member.userId() < 1) throw unavailable();
                users.put(member.userId(), member);
            }
            if (users.size() > 10000) throw unavailable();
            if (page.nextAfterId() == null) return new DirectoryPage(id, List.copyOf(users.values()), null);
            if (page.nextAfterId() <= cursor) throw unavailable();
            cursor = page.nextAfterId();
            page = page(authorization, id, cursor);
        }
        throw unavailable();
    }

    private <T> T request(String path, Object body, Class<T> type, Object... args) {
        if (!configured) throw unavailable();
        try {
            T result = http.post().uri(path, args).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(type);
            if (result == null) throw unavailable();
            return result;
        } catch (RestClientResponseException e) {
            switch (e.getStatusCode().value()) {
                case 400 -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "명단 조건을 확인하세요.");
                case 401, 403, 404, 410 -> throw forbidden();
                default -> throw unavailable();
            }
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "코어 명단을 확인할 수 없습니다.");
    }
}
