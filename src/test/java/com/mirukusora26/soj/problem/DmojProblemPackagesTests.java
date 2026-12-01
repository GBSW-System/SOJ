package com.mirukusora26.soj.problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DmojProblemPackagesTests {
    @TempDir
    private Path root;

    @Test
    void keepsRawBytesAndStableCaseOrderInPublishedPackage() throws Exception {
        byte[] input = {1, 0, 13, 10, (byte) 255};
        byte[] output = {2, 32, 13, 10};
        var cases = List.of(new DmojProblemPackages.CaseData(2, input, output),
                new DmojProblemPackages.CaseData(9, new byte[0], new byte[0]));

        DmojProblemPackages.writePackage(root, 12, 3, cases);
        DmojProblemPackages.writePackage(root, 12, 3, cases);

        Path published = root.resolve("soj12r3");
        assertThat(Files.readAllBytes(published.resolve("2.in"))).containsExactly(input);
        assertThat(Files.readAllBytes(published.resolve("2.out"))).containsExactly(output);
        assertThat(Files.readAllBytes(published.resolve("9.in"))).isEmpty();
        assertThat(Files.readString(published.resolve("init.yml")))
                .contains("binary_data: true", "output_prefix_length: 0")
                .containsSubsequence("{in: 2.in, out: 2.out, points: 1}", "{in: 9.in, out: 9.out, points: 1}");
        try (var paths = Files.list(root)) {
            assertThat(paths).containsExactly(published);
        }
    }

    @Test
    void blocksReplacingAnExistingRevisionWithDifferentTestData() throws Exception {
        var published = List.of(new DmojProblemPackages.CaseData(1, new byte[] {1}, new byte[] {2}));
        var changed = List.of(new DmojProblemPackages.CaseData(1, new byte[] {1}, new byte[] {3}));
        DmojProblemPackages.writePackage(root, 12, 3, published);

        assertThatThrownBy(() -> DmojProblemPackages.writePackage(root, 12, 3, changed))
                .isInstanceOf(IOException.class);
        assertThat(Files.readAllBytes(root.resolve("soj12r3/1.out"))).containsExactly((byte) 2);
    }
}
