package net.enthusia.frontier.adapter.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import net.enthusia.frontier.application.RegionReclaimResult;
import net.enthusia.frontier.domain.RegionKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionDirectorySnapshotTest {
    private static final RegionKey EMPTY = new RegionKey("world", 1, 2);
    private static final RegionKey OCCUPIED = new RegionKey("world", 2, 2);
    private static final RegionKey SIDECAR = new RegionKey("world", -1, -2);
    private static final RegionKey ALTERNATIVE = new RegionKey("world", 3, 2);

    @TempDir
    Path folder;

    @Test
    void indexesMixedCandidatesFromOneDirectoryWithoutConfusingMatchingPrefixes() throws Exception {
        writeRegion(EMPTY, 0);
        writeRegion(OCCUPIED, 0x00000201);
        writeRegion(SIDECAR, 0);
        writeRegion(ALTERNATIVE, 0);
        Files.createFile(folder.resolve("c.-1.-33.mcc"));
        Files.createFile(folder.resolve("r.3.2.linear"));
        Files.createFile(folder.resolve("r.1.23.linear"));
        Files.createFile(folder.resolve("r.001.2.linear"));
        Files.createFile(folder.resolve("other.txt"));

        var result = inspect(folder, List.of(EMPTY, OCCUPIED, SIDECAR, ALTERNATIVE));
        var empty = result.get(EMPTY);
        assertNull(empty.blocker());
        assertTrue(empty.fileWasPresent());
        assertTrue(empty.directoryUnchanged());
        assertTrue(empty.fileUnchanged());
        assertEquals(RegionReclaimResult.NOT_EMPTY, result.get(OCCUPIED).blocker());
        assertEquals(RegionReclaimResult.NOT_EMPTY, result.get(SIDECAR).blocker());
        assertEquals(RegionReclaimResult.UNSUPPORTED, result.get(ALTERNATIVE).blocker());
    }

    @Test
    void detectsLiveEntryChangesEvenWhenTheDirectoryIsUnchanged() throws Exception {
        Path file = writeRegion(EMPTY, 0);
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_000));
        var inspection = inspect(folder, List.of(EMPTY)).get(EMPTY);
        writeRegion(EMPTY, 0x00000201);

        assertTrue(inspection.directoryUnchanged());
        assertFalse(inspection.fileUnchanged());
        assertFalse(McaRegionFileInspector.hasEmptyLocationTable(file));
    }

    @Test
    void detectsNamespaceChangesAndRequiresRefreshAfterAnEarlierUnlink() throws Exception {
        Path first = writeRegion(EMPTY, 0);
        writeRegion(OCCUPIED, 0);
        Files.setLastModifiedTime(folder, FileTime.fromMillis(1_000));
        var batch = inspect(folder, List.of(EMPTY, OCCUPIED));
        assertTrue(batch.get(EMPTY).directoryUnchanged());
        assertTrue(batch.get(OCCUPIED).directoryUnchanged());

        Files.delete(first);
        assertFalse(batch.get(OCCUPIED).directoryUnchanged());
        var refreshed = inspect(folder, List.of(EMPTY, OCCUPIED));
        assertFalse(refreshed.get(EMPTY).fileWasPresent());
        assertTrue(refreshed.get(OCCUPIED).directoryUnchanged());
        assertTrue(refreshed.get(OCCUPIED).fileUnchanged());

        Files.setLastModifiedTime(folder, FileTime.fromMillis(2_000));
        var candidate = inspect(folder, List.of(OCCUPIED)).get(OCCUPIED);
        Files.createFile(folder.resolve("c.64.64.mcc"));
        assertFalse(candidate.directoryUnchanged());
        assertEquals(RegionReclaimResult.NOT_EMPTY,
                inspect(folder, List.of(OCCUPIED)).get(OCCUPIED).blocker());
    }

    @Test
    void anAbsentStorageDirectoryBecomingPresentInvalidatesInspection() throws Exception {
        Path missing = folder.resolve("poi");
        var inspection = inspect(missing, List.of(EMPTY)).get(EMPTY);
        assertTrue(inspection.directoryUnchanged());
        assertFalse(inspection.fileWasPresent());

        Files.createDirectory(missing);
        Files.createFile(missing.resolve("r.1.2.linear"));
        assertFalse(inspection.directoryUnchanged());
        assertEquals(RegionReclaimResult.UNSUPPORTED,
                inspect(missing, List.of(EMPTY)).get(EMPTY).blocker());
    }

    @Test
    void malformedMcaAndMalformedSidecarFailClosed() throws Exception {
        Path invalid = folder.resolve(McaRegionFileInspector.regionName(EMPTY.x(), EMPTY.z()));
        Files.createFile(invalid);
        assertThrows(IOException.class, () -> inspect(folder, List.of(EMPTY)));
        Files.delete(invalid);

        Files.createFile(folder.resolve("c.2147483648.0.mcc"));
        assertThrows(IOException.class, () -> inspect(folder, List.of(EMPTY)));
    }

    @Test
    void changedLaterStorePreservesEarlierFileUntilAllStoresPassFreshInspection() throws Exception {
        Path regionFile = writeRegion(EMPTY, 0);
        Path entities = Files.createDirectory(folder.resolve("entities"));
        Path entityFile = Files.write(entities.resolve(regionFile.getFileName()),
                new byte[McaRegionFileInspector.HEADER_BYTES]);
        var region = inspect(folder, List.of(EMPTY)).get(EMPTY);
        var entity = inspect(entities, List.of(EMPTY)).get(EMPTY);

        var contents = new byte[McaRegionFileInspector.HEADER_BYTES];
        ByteBuffer.wrap(contents).putInt(0x00000201);
        Files.write(entityFile, contents);
        Files.setLastModifiedTime(entityFile, FileTime.fromMillis(500));
        assertEquals(RegionReclaimResult.DEFERRED_CHANGED,
                RegionDirectorySnapshot.reclaimUnderStorageLocks(List.of(region, entity)));
        assertTrue(Files.exists(regionFile));
        assertTrue(Files.exists(entityFile));
        assertEquals(RegionReclaimResult.NOT_EMPTY, RegionDirectorySnapshot.reclaimUnderStorageLocks(
                List.of(region, inspect(entities, List.of(EMPTY)).get(EMPTY))));

        Files.write(entityFile, new byte[McaRegionFileInspector.HEADER_BYTES]);
        assertEquals(RegionReclaimResult.RECLAIMED, RegionDirectorySnapshot.reclaimUnderStorageLocks(
                List.of(region, inspect(entities, List.of(EMPTY)).get(EMPTY))));
        assertFalse(Files.exists(regionFile));
        assertFalse(Files.exists(entityFile));
        assertEquals(RegionReclaimResult.ABSENT, RegionDirectorySnapshot.reclaimUnderStorageLocks(
                List.of(inspect(folder, List.of(EMPTY)).get(EMPTY), inspect(entities, List.of(EMPTY)).get(EMPTY))));
    }

    @Test
    void defersScansOfRecentlyMutatedDirectories() throws Exception {
        writeRegion(EMPTY, 0);
        Files.setLastModifiedTime(folder, FileTime.from(Instant.now()));
        assertEquals(RegionReclaimResult.DEFERRED_CHANGED,
                RegionDirectorySnapshot.inspect(folder, List.of(EMPTY)).get(EMPTY).blocker());
    }

    private static Map<RegionKey, RegionDirectorySnapshot.Inspection> inspect(Path folder, List<RegionKey> regions)
            throws IOException {
        // A deterministic observation time after fixture writes have settled.
        return RegionDirectorySnapshot.inspect(folder, regions, Instant.now().plusSeconds(10));
    }

    private Path writeRegion(RegionKey region, int location) throws IOException {
        byte[] bytes = new byte[McaRegionFileInspector.HEADER_BYTES];
        ByteBuffer.wrap(bytes).putInt(location);
        return Files.write(folder.resolve(McaRegionFileInspector.regionName(region.x(), region.z())), bytes);
    }
}
