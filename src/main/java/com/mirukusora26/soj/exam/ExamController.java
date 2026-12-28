package com.mirukusora26.soj.exam;

import com.mirukusora26.sbe.starter.CoreDelegationClient;
import com.mirukusora26.soj.web.JsonRequest;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import static com.mirukusora26.soj.exam.ExamModel.*;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@SecurityScheme(name = "examDelegation", type = SecuritySchemeType.HTTP, scheme = "bearer",
        description = "교사는 groups.teach, 학생은 groups.self SOJ 위임 토큰")
@SecurityRequirement(name = "examDelegation")
@RestController
final class ExamController {
    private final CoreDelegationClient core;
    private final ExamDirectory directory;
    private final ExamAccess access;
    private final ExamService exams;
    private final ExamGrades grades;
    private final ExamInvitations invitations;
    private final ObjectMapper mapper;

    ExamController(CoreDelegationClient core, ExamDirectory directory, ExamAccess access,
                   ExamService exams, ExamGrades grades, ExamInvitations invitations, ObjectMapper mapper) {
        this.core = core;
        this.directory = directory;
        this.access = access;
        this.exams = exams;
        this.grades = grades;
        this.invitations = invitations;
        this.mapper = mapper;
    }

    private long teacher(String token) { return core.requireUser(token, "groups.teach"); }

    private long owner(String token, long id) {
        long teacher = teacher(token);
        access.teacher(teacher, id, token);
        return teacher;
    }

    private long student(String token, long id) {
        long user = core.requireStudent(token, "groups.self");
        access.student(user, id, token);
        return user;
    }

    @GetMapping("/teaching/directory/{type}")
    ExamDirectory.Search findExamMembers(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable String type,
            @RequestParam(defaultValue = "") String query, @RequestParam(required = false) Long afterId) {
        teacher(token);
        return directory.search(token, type, query, afterId);
    }

    @GetMapping("/teaching/groups")
    List<Group> examGroups(@RequestHeader(name = "Authorization", required = false) String token) {
        return access.groups(teacher(token));
    }

    @GetMapping("/teaching/groups/{id}")
    GroupView examGroup(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return access.group(teacher(token), id, token);
    }

    @PostMapping(path = "/teaching/groups", consumes = APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = GroupInput.class)))
    GroupView createExamGroup(@RequestHeader(name = "Authorization", required = false) String token, HttpServletRequest request) throws IOException {
        return access.create(teacher(token), token, JsonRequest.read(mapper, request.getInputStream(), 65536, GroupInput.class));
    }

    @PostMapping(path = "/teaching/groups/{id}/invitations", consumes = APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ExamInvitations.Invite.class)))
    ExamInvitations.Invitation inviteCandidate(@RequestHeader(name = "Authorization", required = false) String token,
            @PathVariable long id, HttpServletRequest request) throws IOException {
        return invitations.issue(access.group(teacher(token), id, token),
                JsonRequest.read(mapper, request.getInputStream(), 2048, ExamInvitations.Invite.class));
    }

    @PostMapping(path = "/exams/invitations/accept", consumes = APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ExamInvitations.InvitationToken.class)))
    ExamInvitations.Joined acceptInvitation(@RequestHeader(name = "Authorization", required = false) String token,
            HttpServletRequest request) throws IOException {
        return invitations.accept(core.requireStudent(token, "groups.self"), token,
                JsonRequest.read(mapper, request.getInputStream(), 2048, ExamInvitations.InvitationToken.class));
    }

    @GetMapping("/teaching/exams")
    List<Info> teachingExams(@RequestHeader(name = "Authorization", required = false) String token) {
        return access.teaching(teacher(token));
    }

    @PostMapping(path = "/teaching/exams", consumes = APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Draft.class)))
    Paper createExam(@RequestHeader(name = "Authorization", required = false) String token, HttpServletRequest request) throws IOException {
        long user = teacher(token);
        var draft = JsonRequest.read(mapper, request.getInputStream(), 8 * 1024 * 1024, Draft.class);
        access.group(user, draft.groupId(), token);
        return exams.create(user, draft);
    }

    @PostMapping("/teaching/exams/{id}/publish")
    Info publishExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        long user = teacher(token);
        return exams.publish(user, id, invitations.roster(id, access.teacher(user, id, token)));
    }

    @PostMapping(path = "/teaching/exams/{id}/close", consumes = APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Close.class)))
    Info closeExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id, HttpServletRequest request) throws IOException {
        return exams.close(owner(token, id), id, JsonRequest.read(mapper, request.getInputStream(), 4096, Close.class).reason());
    }

    @PostMapping(path = "/teaching/exams/{id}/adjustments", consumes = APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Adjustment.class)))
    Info adjustExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id, HttpServletRequest request) throws IOException {
        return exams.adjust(owner(token, id), id, JsonRequest.read(mapper, request.getInputStream(), 4096, Adjustment.class));
    }

    @GetMapping("/teaching/exams/{id}/changes")
    List<Change> examChanges(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        owner(token, id);
        return exams.changes(id);
    }

    @PutMapping(path = "/teaching/exams/{id}/release", consumes = APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Release.class)))
    Info releaseExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id, HttpServletRequest request) throws IOException {
        long user = owner(token, id);
        var change = JsonRequest.read(mapper, request.getInputStream(), 1024, Release.class);
        check(change.released() != null, "공개 여부가 필요합니다.");
        return exams.release(user, id, change.released());
    }

    @PostMapping("/teaching/exams/{id}/submissions/{submissionId}/rejudge")
    Receipt rejudgeExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id, @PathVariable long submissionId) {
        return exams.rejudge(owner(token, id), id, submissionId);
    }

    @GetMapping("/teaching/exams/{id}/gradebook")
    Gradebook examGradebook(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return grades.book(owner(token, id), id);
    }

    @GetMapping("/teaching/exams/{id}/results")
    Results examResults(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return grades.results(owner(token, id), id);
    }

    record ExamIdentity(long userId) {}

    @GetMapping("/exams/session")
    ExamIdentity examIdentity(@RequestHeader(name = "Authorization", required = false) String token,
                              @RequestParam String role) {
        check("teacher".equals(role) || "student".equals(role), "역할을 확인하세요.");
        return new ExamIdentity("teacher".equals(role) ? teacher(token) : core.requireStudent(token, "groups.self"));
    }

    @GetMapping("/exams")
    List<Info> myExams(@RequestHeader(name = "Authorization", required = false) String token) {
        return access.mine(core.requireStudent(token, "groups.self"), token);
    }

    @PostMapping("/exams/{id}/enter")
    Paper enterExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        long user = core.requireStudent(token, "groups.self");
        return exams.enter(user, id, access.student(user, id, token));
    }

    @PostMapping(path = "/exams/{id}/submissions", consumes = APPLICATION_JSON_VALUE)
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Answer.class)))
    ResponseEntity<Receipt> submitExam(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id,
            @RequestHeader("Idempotency-Key") UUID key, HttpServletRequest request) throws IOException {
        long user = core.requireStudent(token, "groups.self");
        var answer = JsonRequest.read(mapper, request.getInputStream(), 524288, Answer.class);
        var result = exams.submit(user, id, access.student(user, id, token), answer, key);
        return ResponseEntity.status(result.replay() ? HttpStatus.OK : HttpStatus.CREATED).body(result.receipt());
    }

    @GetMapping("/exams/{id}/submissions")
    List<Receipt> myExamSubmissions(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return exams.receipts(id, student(token, id));
    }

    @GetMapping("/exams/{id}/grade")
    Grade myExamGrade(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return grades.grade(student(token, id), id);
    }

    @GetMapping("/exams/{id}/result")
    Result myExamResult(@RequestHeader(name = "Authorization", required = false) String token, @PathVariable long id) {
        return grades.result(student(token, id), id);
    }
}
