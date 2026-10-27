package dev.ledgerline.api.seed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The seed's health marker (issue #184): it carries the current container's start time, is cleared
 * before a run and is never confused with a marker an earlier run left on the bind mount.
 */
class SeedMarkerTest {

    @TempDir
    Path directory;

    @Test
    void theMarkerCarriesTheRunId() throws IOException {
        Path marker = directory.resolve("nested").resolve("seed.done");

        DemoSeed.writeMarker(marker, "1793107824");

        assertEquals("1793107824\n", Files.readString(marker, StandardCharsets.UTF_8));
    }

    @Test
    void clearingRemovesAStaleMarkerAndToleratesAMissingOne() throws IOException {
        Path marker = directory.resolve("seed.done");
        Files.writeString(marker, "1770000000\n", StandardCharsets.UTF_8);

        DemoSeed.deleteMarker(marker);
        assertFalse(Files.exists(marker));

        DemoSeed.deleteMarker(marker);
        assertFalse(Files.exists(marker));
    }

    @Test
    void theRunIdIsTheWholeSecondCreationTimeOfTheProcessFile() throws IOException {
        Path process = directory.resolve("proc-1");
        Files.writeString(process, "");
        Files.setLastModifiedTime(process, FileTime.fromMillis(1_793_107_824_909L));

        assertEquals("1793107824", DemoSeed.runId(process));
    }

    @Test
    void anUnreadableProcessFileFailsLoudlyInsteadOfWritingAnUnverifiableMarker() {
        Path missing = directory.resolve("no-such-process");

        assertThrows(SeedException.class, () -> DemoSeed.runId(missing));
    }
}
