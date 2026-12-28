package com.mirukusora26.soj.problem;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public final class DmojProblemPackages implements ApplicationRunner {
    private static final String MANIFEST = "init.yml";
    private static final String FINGERPRINT = ".soj-sha256";

    private final JdbcClient db;
    private final Path root;

    DmojProblemPackages(JdbcClient db, @Value("${soj.dmoj.problem-directory:build/dmoj-problems}") Path root) {
        this.db = db;
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Files.createDirectories(root);
        var revisions = db.sql("""
                SELECT p.id, r.revision_no
                FROM problem_revisions r JOIN problems p ON p.id = r.problem_id
                WHERE EXISTS (SELECT 1 FROM problem_test_cases tc
                              WHERE (tc.problem_id, tc.revision_no) = (r.problem_id, r.revision_no))
                  AND (r.revision_no = p.published_revision_no OR EXISTS (
                          SELECT 1 FROM submissions s
                          WHERE (s.problem_id, s.problem_revision_no) = (r.problem_id, r.revision_no)))
                ORDER BY p.id, r.revision_no
                """).query((rs, row) -> new RevisionKey(rs.getLong("id"), rs.getInt("revision_no"))).list();
        for (var revision : revisions) {
            ensure(revision.problemId(), revision.revision());
        }
        for (long id : db.sql("SELECT id FROM exams WHERE scheduled_at IS NOT NULL ORDER BY id")
                .query(Long.class).list()) {
            prepareExam(id);
        }
    }

    /** 연습 문제와 분리된 고정 채점 자료만 전용 워커 볼륨에 내보낸다. */
    public void prepareExam(long examId) throws IOException {
        var cases = new java.util.LinkedHashMap<Long, List<CaseData>>();
        db.sql("""
                SELECT p.id, t.case_no, t.input_data, t.expected_output
                FROM exam_problems p JOIN exam_test_cases t ON t.problem_id=p.id
                WHERE p.exam_id=:exam ORDER BY p.id,t.case_no
                """).param("exam", examId).query(rs -> {
            cases.computeIfAbsent(rs.getLong("id"), key -> new java.util.ArrayList<>())
                    .add(new CaseData(rs.getInt("case_no"), rs.getBytes("input_data"), rs.getBytes("expected_output")));
        });
        if (cases.isEmpty()) throw new IOException("시험 문제가 없거나 채점 자료가 누락되었습니다.");
        for (var entry : cases.entrySet()) {
            writePackage(root, "exam", entry.getKey(), 1, entry.getValue());
        }
    }

    void ensure(long problemId, int revision) throws IOException {
        var cases = db.sql("""
                        SELECT case_no, input_data, expected_output
                        FROM problem_test_cases
                        WHERE problem_id = :problemId AND revision_no = :revision
                        ORDER BY case_no
                        """).param("problemId", problemId).param("revision", revision)
                .query((rs, row) -> new CaseData(rs.getInt("case_no"), rs.getBytes("input_data"),
                        rs.getBytes("expected_output"))).list();
        writePackage(root, problemId, revision, cases);
    }

    static void writePackage(Path root, long problemId, int revision, List<CaseData> cases) throws IOException {
        writePackage(root, "soj", problemId, revision, cases);
    }

    private static void writePackage(Path root, String prefix, long problemId, int revision, List<CaseData> cases)
            throws IOException {
        if (problemId < 1 || revision < 1 || cases.isEmpty()) {
            throw new IllegalArgumentException("채점 데이터에는 유효한 문제 버전과 테스트케이스가 필요합니다.");
        }

        Files.createDirectories(root);
        Path destination = root.resolve(prefix + problemId + "r" + revision);
        String manifest = manifest(cases);
        String fingerprint = fingerprint(manifest, cases);
        if (matches(destination, fingerprint)) {
            return;
        }

        // DMOJ는 init.yml을 기준으로 문제를 탐색한다. 숨김 디렉터리에서 완성한 뒤 한 번에 공개한다.
        Path staging = Files.createTempDirectory(root, ".soj-stage-");
        try {
            for (var test : cases) {
                writeFile(staging.resolve(test.number() + ".in"), test.input());
                writeFile(staging.resolve(test.number() + ".out"), test.output());
            }
            writeFile(staging.resolve(FINGERPRINT), fingerprint.getBytes(StandardCharsets.US_ASCII));
            writeFile(staging.resolve(MANIFEST), manifest.getBytes(StandardCharsets.UTF_8));
            applyPermissions(staging, "rwxr-xr-x");
            try {
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException error) {
                // 여러 SOJ 인스턴스가 같은 볼륨을 쓰면 같은 버전의 패키지를 동시에 복원할 수 있다.
                if (!matches(destination, fingerprint)) {
                    throw error;
                }
            }
        } finally {
            deleteStaging(staging);
        }
    }

    private static boolean matches(Path destination, String fingerprint) throws IOException {
        if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path marker = destination.resolve(FINGERPRINT);
        if (Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(destination.resolve(MANIFEST), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                && Files.size(marker) == fingerprint.length()
                && Files.readString(marker, StandardCharsets.US_ASCII).equals(fingerprint)) {
            return true;
        }
        throw new IOException("기존 채점 데이터와 문제 버전의 원본 데이터가 일치하지 않습니다.");
    }

    private static String manifest(List<CaseData> cases) {
        var yaml = new StringBuilder("""
                binary_data: true
                output_prefix_length: 0
                output_limit_length: 1048576
                test_cases:
                """);
        for (var test : cases) {
            int number = test.number();
            yaml.append("  - {in: ").append(number).append(".in, out: ").append(number).append(".out, points: 1}\n");
        }
        return yaml.toString();
    }

    private static String fingerprint(String manifest, List<CaseData> cases) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(manifest.getBytes(StandardCharsets.UTF_8));
            for (var test : cases) {
                digest.update(ByteBuffer.allocate(2 * Integer.BYTES)
                        .putInt(test.input().length).putInt(test.output().length).array());
                digest.update(test.input());
                digest.update(test.output());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void writeFile(Path file, byte[] data) throws IOException {
        Files.write(file, data);
        applyPermissions(file, "rw-r--r--");
    }

    private static void applyPermissions(Path path, String permissions) throws IOException {
        var view = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (view != null) {
            view.setPermissions(PosixFilePermissions.fromString(permissions));
        }
    }

    private static void deleteStaging(Path directory) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    record CaseData(int number, byte[] input, byte[] output) {}

    private record RevisionKey(long problemId, int revision) {}
}
