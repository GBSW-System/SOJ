package com.mirukusora26.soj.submission;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/problems/{problemId}/solution-versions")
class SolutionVersionController {
    private static final String SELF_SCOPE = "oj.self";
    private final CoreDelegationClient core;
    private final SolutionVersionService versions;

    SolutionVersionController(CoreDelegationClient core, SolutionVersionService versions) {
        this.core = core;
        this.versions = versions;
    }

    @GetMapping
    ResponseEntity<SolutionVersionService.Page> list(@PathVariable long problemId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token,
            @RequestParam(required = false) Integer beforeVersion, @RequestParam(defaultValue = "25") int limit) {
        var page = versions.list(core.requireUser(token, SELF_SCOPE), problemId, beforeVersion, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/{version}")
    ResponseEntity<SolutionVersionService.Detail> get(@PathVariable long problemId, @PathVariable int version,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String token) {
        var detail = versions.get(core.requireUser(token, SELF_SCOPE), problemId, version);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(detail);
    }
}
