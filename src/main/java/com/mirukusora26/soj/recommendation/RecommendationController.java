package com.mirukusora26.soj.recommendation;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityScheme(name = "studentDelegation", type = SecuritySchemeType.HTTP, scheme = "bearer",
        description = "학생 본인의 oj.self 위임 토큰")
final class RecommendationController {
    private final CoreDelegationClient core;
    private final RecommendationService service;

    RecommendationController(CoreDelegationClient core, RecommendationService service) {
        this.core = core;
        this.service = service;
    }

    @GetMapping(value = "/problems/recommendations", produces = "application/json")
    @Operation(summary = "내 미해결 게시 문제 추천", description = "첫 제출 정답 확률 65%에 가까운 미시도 문제를 우선합니다.",
            security = @SecurityRequirement(name = "studentDelegation"))
    @ApiResponse(responseCode = "200", description = "학생 본인의 추천 목록", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "limit 범위 오류", content = @Content)
    @ApiResponse(responseCode = "401", description = "유효한 위임 토큰 필요", content = @Content)
    @ApiResponse(responseCode = "403", description = "학생 계정 또는 권한 확인 실패", content = @Content)
    @ApiResponse(responseCode = "502", description = "코어의 위임 확인 응답 오류", content = @Content)
    @ApiResponse(responseCode = "503", description = "코어 연결 실패", content = @Content)
    ResponseEntity<RecommendationService.Recommendations> recommend(
            @Parameter(hidden = true) @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @Parameter(schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "50", defaultValue = "10"))
            @RequestParam(defaultValue = "10") int limit) {
        // 사용자 ID를 HTTP 요청에서 받지 않고 매번 코어에 학생 위임을 확인한다.
        long owner = core.requireStudent(token, "oj.self");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.recommend(owner, limit));
    }
}
