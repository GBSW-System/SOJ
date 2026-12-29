package com.mirukusora26.soj.exam;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.mirukusora26.soj.exam.ExamModel.*;

/** 초대는 교사가 선택한 범위만 좁힌다. URL을 받은 사람의 로그인과 현재 명단 포함 여부도 필요하다. */
@Service
class ExamInvitations {
    private final SecureRandom random = new SecureRandom();
    private final JdbcClient db;
    private final ExamDirectory directory;

    ExamInvitations(JdbcClient db, ExamDirectory directory) {
        this.db = db;
        this.directory = directory;
    }

    record Invite(long userId, int validMinutes) {}
    record InvitationToken(String token) {
        @Override public String toString() { return "InvitationToken[redacted]"; }
    }
    record Invitation(long groupId, long userId, OffsetDateTime expiresAt, String token) {
        @Override public String toString() { return "Invitation[redacted]"; }
    }
    record Joined(long groupId, OffsetDateTime acceptedAt) {}

    Invitation issue(GroupView group, Invite invite) {
        check(invite.validMinutes() >= 1 && invite.validMinutes() <= 10080, "초대 유효 시간은 1분~7일입니다.");
        if (!group.inviteOnly() || group.items().stream().noneMatch(m -> m.userId() == invite.userId())) {
            throw forbidden();
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var expires = db.sql("""
                INSERT INTO exam_group_invitations (group_id,user_id,token_hash,expires_at)
                VALUES (:group,:user,:hash,clock_timestamp()+:minutes*INTERVAL '1 minute')
                ON CONFLICT (group_id,user_id) DO UPDATE SET token_hash=excluded.token_hash,
                    issued_at=excluded.issued_at,expires_at=excluded.expires_at
                WHERE exam_group_invitations.accepted_at IS NULL
                RETURNING expires_at
                """).param("group", group.id()).param("user", invite.userId()).param("hash", digest(token))
                .param("minutes", invite.validMinutes()).query(OffsetDateTime.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "이미 수락한 초대입니다."));
        return new Invitation(group.id(), invite.userId(), expires, token);
    }

    Joined accept(long user, String bearer, InvitationToken invitation) {
        String token = invitation.token();
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw forbidden();
        byte[] hash = digest(token);
        String selection = db.sql("""
                SELECT g.selection_id FROM exam_group_invitations i JOIN exam_groups g ON g.id=i.group_id
                WHERE i.token_hash=:hash AND i.user_id=:user AND g.invite_only
                """).param("hash", hash).param("user", user).query(String.class).optional()
                .orElseThrow(ExamModel::forbidden);
        if (!directory.mine(bearer).contains(selection)) throw forbidden();
        return db.sql("""
                UPDATE exam_group_invitations SET accepted_at=statement_timestamp()
                WHERE token_hash=:hash AND user_id=:user AND accepted_at IS NULL AND expires_at>statement_timestamp()
                RETURNING group_id,accepted_at
                """).param("hash", hash).param("user", user).query(Joined.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "만료되었거나 이미 수락한 초대입니다."));
    }

    Set<Long> accepted(long group) {
        return Set.copyOf(db.sql("""
                SELECT user_id FROM exam_group_invitations WHERE group_id=:group AND accepted_at IS NOT NULL
                """).param("group", group).query(Long.class).list());
    }

    List<Member> roster(long exam, List<Member> current) {
        var group = db.sql("""
                SELECT g.id FROM exam_groups g JOIN exams e ON e.group_id=g.id WHERE e.id=:exam AND g.invite_only
                """).param("exam", exam).query(Long.class).optional();
        if (group.isEmpty()) return current;
        var accepted = accepted(group.get());
        return current.stream().filter(member -> accepted.contains(member.userId())).toList();
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
