package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GateListTest {

    private static GateList parse(String text) {
        return GateList.parse("gate.txt", new StringReader(text));
    }

    @Test
    void readsCoveredBaselineAndExemptEntriesAndSkipsComments() {
        GateList list = parse("""
            # header
            services/a/Dockerfile services/a

            services/b baseline
            services/c exempt: local development only
            services/d
            """);

        assertEquals(
            List.of(
                new GateList.Entry("services/a/Dockerfile", GateList.Status.COVERED, "services/a"),
                new GateList.Entry("services/b", GateList.Status.BASELINE, ""),
                new GateList.Entry("services/c", GateList.Status.EXEMPT, "local development only"),
                new GateList.Entry("services/d", GateList.Status.COVERED, "")
            ),
            List.copyOf(list.entries())
        );
        assertTrue(list.entry("services/missing").isEmpty());
        assertEquals("gate.txt", list.name());
    }

    @Test
    void rejectsAnExemptionWithNoReason() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parse("services/c exempt:\n"));

        assertTrue(error.getMessage().contains("services/c"), error.getMessage());
    }

    @Test
    void rejectsAPathListedTwice() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parse("services/a\nservices/a baseline\n"));

        assertTrue(error.getMessage().contains("twice"), error.getMessage());
    }

    @Test
    void loadsAListFromDisk(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve(".github/gates"));
        Files.writeString(root.resolve(".github/gates/list.txt"), "services/a baseline\n");

        GateList list = GateList.load(root, ".github/gates/list.txt");

        assertEquals(GateList.Status.BASELINE, list.entry("services/a").orElseThrow().status());
    }

    @Test
    void failsWhenTheListIsMissing(@TempDir Path root) {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> GateList.load(root, ".github/gates/gone.txt"));

        assertTrue(error.getMessage().contains(".github/gates/gone.txt does not exist"), error.getMessage());
    }
}
