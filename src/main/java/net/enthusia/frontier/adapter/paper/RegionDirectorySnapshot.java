package net.enthusia.frontier.adapter.paper;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.enthusia.frontier.application.RegionReclaimResult;
import net.enthusia.frontier.domain.RegionKey;

/** One off-thread directory enumeration, indexed by the coordinates of this scan's candidates. */
final class RegionDirectorySnapshot {
    // Do not trust identical timestamps across a write in the same filesystem clock tick.
    // The POSIX ctime plus a two-second quiet window protects against coarse metadata ticks
    // on ordinary local filesystems. Busy directories are retried in the next cleanup scan.
    private static final long METADATA_SETTLE_SECONDS = 2;
    private static final Pattern EXTERNAL_CHUNK = Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");
    private static final Pattern REGION_CONTAINER = Pattern.compile("(r\\.-?\\d+\\.-?\\d+\\.).*");

    private RegionDirectorySnapshot() {
    }

    static Map<RegionKey, Inspection> inspect(Path folder, List<RegionKey> candidates) throws IOException {
        return inspect(folder, candidates, Instant.now());
    }

    static Map<RegionKey, Inspection> inspect(Path folder, List<RegionKey> candidates, Instant started)
            throws IOException {
        Instant settledBefore = started.minusSeconds(METADATA_SETTLE_SECONDS);
        Stamp directory = stamp(folder, true);
        if (directory != null && !directory.settledBy(settledBefore)) {
            return deferred(folder, candidates);
        }
        Map<String, RegionKey> byPrefix = new HashMap<>();
        Map<Coordinates, RegionKey> byRegion = new HashMap<>();
        for (RegionKey candidate : candidates) {
            byPrefix.put("r." + candidate.x() + "." + candidate.z() + ".", candidate);
            byRegion.put(new Coordinates(candidate.x(), candidate.z()), candidate);
        }
        Set<RegionKey> alternative = new HashSet<>();
        Set<RegionKey> sidecar = new HashSet<>();
        if (directory != null) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
                for (Path entry : entries) {
                    Path fileName = entry.getFileName();
                    if (fileName == null) {
                        throw new IOException("region directory entry has no filename");
                    }
                    String name = fileName.toString();
                    Matcher container = REGION_CONTAINER.matcher(name);
                    if (container.matches() && !name.equals(container.group(1) + "mca")) {
                        RegionKey candidate = byPrefix.get(container.group(1));
                        if (candidate != null) {
                            alternative.add(candidate);
                        }
                    }
                    Matcher external = EXTERNAL_CHUNK.matcher(name);
                    if (external.matches()) {
                        try {
                            int chunkX = Integer.parseInt(external.group(1));
                            int chunkZ = Integer.parseInt(external.group(2));
                            RegionKey candidate = byRegion.get(new Coordinates(chunkX >> 5, chunkZ >> 5));
                            if (candidate != null) {
                                sidecar.add(candidate);
                            }
                        } catch (NumberFormatException exception) {
                            throw new IOException("invalid external chunk sidecar name", exception);
                        }
                    }
                }
            } catch (NoSuchFileException exception) {
                return deferred(folder, candidates);
            } catch (DirectoryIteratorException exception) {
                throw exception.getCause();
            }
        }
        if (!Objects.equals(directory, stamp(folder, true))) {
            return deferred(folder, candidates);
        }
        Map<RegionKey, Inspection> inspections = new HashMap<>();
        for (RegionKey candidate : candidates) {
            Path file = folder.resolve(McaRegionFileInspector.regionName(candidate.x(), candidate.z()));
            RegionReclaimResult blocker = alternative.contains(candidate) ? RegionReclaimResult.UNSUPPORTED
                    : sidecar.contains(candidate) ? RegionReclaimResult.NOT_EMPTY : null;
            Stamp before = null;
            if (blocker == null) {
                before = stamp(file, false);
                if (before != null && !before.settledBy(settledBefore)) {
                    blocker = RegionReclaimResult.DEFERRED_CHANGED;
                } else if (before != null) {
                    try {
                        if (!McaRegionFileInspector.hasEmptyLocationTable(file)) {
                            blocker = RegionReclaimResult.NOT_EMPTY;
                        }
                    } catch (IOException exception) {
                        if (before.equals(stamp(file, false))) {
                            // Never let an unchanged invalid container be considered empty.
                            throw exception;
                        }
                        blocker = RegionReclaimResult.DEFERRED_CHANGED;
                    }
                    if (!before.equals(stamp(file, false))) {
                        blocker = RegionReclaimResult.DEFERRED_CHANGED;
                    }
                }
            }
            inspections.put(candidate, new Inspection(folder, file, directory, before, blocker));
        }
        return Objects.equals(directory, stamp(folder, true))
                ? Map.copyOf(inspections) : deferred(folder, candidates);
    }

    /** Called only while the adapter owns the corresponding live storage-cache monitors. */
    static RegionReclaimResult reclaimUnderStorageLocks(List<Inspection> stores) throws IOException {
        for (Inspection store : stores) {
            if (store.blocker() == RegionReclaimResult.DEFERRED_CHANGED || !store.directoryUnchanged()) {
                return RegionReclaimResult.DEFERRED_CHANGED;
            }
            if (store.blocker() != null) {
                return store.blocker();
            }
            if (!store.fileUnchanged()) {
                return RegionReclaimResult.DEFERRED_CHANGED;
            }
            // A cached empty observation never authorizes unlink: read the live table under lock.
            if (store.fileWasPresent() && !McaRegionFileInspector.hasEmptyLocationTable(store.file())) {
                return RegionReclaimResult.NOT_EMPTY;
            }
        }
        for (Inspection store : stores) {
            if (!store.directoryUnchanged() || !store.fileUnchanged()) {
                return RegionReclaimResult.DEFERRED_CHANGED;
            }
        }
        boolean deletedAny = false;
        for (Inspection store : stores) {
            if (store.fileWasPresent()) {
                Files.delete(store.file());
                deletedAny = true;
            }
        }
        return deletedAny ? RegionReclaimResult.RECLAIMED : RegionReclaimResult.ABSENT;
    }

    private static Map<RegionKey, Inspection> deferred(Path folder, List<RegionKey> candidates) {
        Map<RegionKey, Inspection> result = new HashMap<>();
        for (RegionKey candidate : candidates) {
            result.put(candidate, new Inspection(folder,
                    folder.resolve(McaRegionFileInspector.regionName(candidate.x(), candidate.z())),
                    null, null, RegionReclaimResult.DEFERRED_CHANGED));
        }
        return Map.copyOf(result);
    }

    private static Stamp stamp(Path path, boolean directory) throws IOException {
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                Map<String, Object> attributes = Files.readAttributes(path,
                        "unix:isDirectory,isRegularFile,fileKey,creationTime,lastModifiedTime,ctime,size",
                        LinkOption.NOFOLLOW_LINKS);
                return checkedStamp(path, Boolean.TRUE.equals(
                                attributes.get(directory ? "isDirectory" : "isRegularFile")),
                        attributes.get("fileKey"), (FileTime) attributes.get("creationTime"),
                        (FileTime) attributes.get("lastModifiedTime"), (FileTime) attributes.get("ctime"),
                        (long) attributes.get("size"));
            }
            BasicFileAttributes attributes = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return checkedStamp(path, directory ? attributes.isDirectory() : attributes.isRegularFile(),
                    attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(),
                    null, attributes.size());
        } catch (NoSuchFileException exception) {
            return null;
        }
    }

    private static Stamp checkedStamp(
            Path path, boolean expectedKind, Object key, FileTime created, FileTime modified, FileTime changed, long size)
            throws IOException {
        if (!expectedKind) {
            throw new IOException("unexpected region storage entry type: " + path.getFileName());
        }
        if (key == null) {
            throw new IOException("region storage filesystem does not expose stable file identity");
        }
        return new Stamp(key, created, modified, changed, size);
    }

    record Inspection(Path folder, Path file, Stamp directory, Stamp entry, RegionReclaimResult blocker) {
        boolean directoryUnchanged() throws IOException {
            return Objects.equals(directory, stamp(folder, true));
        }

        boolean fileUnchanged() throws IOException {
            return Objects.equals(entry, stamp(file, false));
        }

        boolean fileWasPresent() {
            return entry != null;
        }
    }

    record Stamp(Object key, FileTime created, FileTime modified, FileTime changed, long size) {
        boolean settledBy(Instant cutoff) {
            return modified.toInstant().isBefore(cutoff)
                    && created.toInstant().isBefore(cutoff)
                    && (changed == null || changed.toInstant().isBefore(cutoff));
        }
    }

    private record Coordinates(int x, int z) {
    }
}
