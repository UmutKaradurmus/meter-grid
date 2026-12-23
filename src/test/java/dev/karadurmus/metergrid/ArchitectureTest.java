package dev.karadurmus.metergrid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

class ArchitectureTest {

    private static final Path SOURCES = Path.of("src/main/java/dev/karadurmus/metergrid");

    /** The measured detection quality is only worth something if the detector cannot see the answers. */
    @Test
    void theServerNeverSeesTheSimulatorOrTheGroundTruth() throws IOException {
        for (String pkg : List.of("detect", "ingest", "window", "api", "storage", "reading", "city")) {
            try (Stream<Path> files = Files.walk(SOURCES.resolve(pkg))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    assertThat(Files.readString(file)).as(file.toString())
                            .doesNotContain("metergrid.sim.", "metergrid.evaluation.", "FaultPlan");
                }
            }
        }
    }
}
