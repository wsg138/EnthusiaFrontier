package net.enthusia.frontier.adapter.paper;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.enthusia.frontier.application.RegionReclaimResult;
import net.enthusia.frontier.application.StorageReclaimPort;
import net.enthusia.frontier.domain.ChunkKey;
import net.enthusia.frontier.domain.RegionKey;
import org.bukkit.Bukkit;
import org.bukkit.World;

/**
 * Paper Moonrise MCA storage adapter.
 *
 * <p>Logical deletion uses Moonrise's synchronized RegionDataController DELETE path.
 * Physical reclamation is deliberately narrower: only a fully empty MCA container is
 * unlinked, and only while holding the corresponding RegionFileStorage monitor after
 * proving the region is not in the live cache. Unknown formats and sidecars fail closed.
 */
public final class MoonriseStorageReclaimAdapter implements StorageReclaimPort {
    private static final String MOONRISE_IO =
            "ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO";
    private static final String REGION_FILE_TYPE = MOONRISE_IO + "$RegionFileType";
    private static final String CONTROLLER = MOONRISE_IO + "$RegionDataController";
    private static final String WRITE_DATA = CONTROLLER + "$WriteData";
    private static final String SERVER_LEVEL = "net.minecraft.server.level.ServerLevel";
    private static final String COMPOUND_TAG = "net.minecraft.nbt.CompoundTag";

    private final Method flushStorages;
    private final Method getControllerFor;
    private final Method startWrite;
    private final Method finishWrite;
    private final Method getCache;
    private final Method getRegionFileIfLoaded;
    private final StorageType[] storageTypes;

    private MoonriseStorageReclaimAdapter(
            Method flushStorages,
            Method getControllerFor,
            Method startWrite,
            Method finishWrite,
            Method getCache,
            Method getRegionFileIfLoaded,
            StorageType[] storageTypes) {
        this.flushStorages = flushStorages;
        this.getControllerFor = getControllerFor;
        this.startWrite = startWrite;
        this.finishWrite = finishWrite;
        this.getCache = getCache;
        this.getRegionFileIfLoaded = getRegionFileIfLoaded;
        this.storageTypes = storageTypes.clone();
    }

    public static MoonriseStorageReclaimAdapter create() throws ReflectiveOperationException {
        Class<?> moonriseIo = Class.forName(MOONRISE_IO);
        Class<?> regionFileType = Class.forName(REGION_FILE_TYPE);
        Class<?> controller = Class.forName(CONTROLLER);
        Class<?> writeData = Class.forName(WRITE_DATA);
        Class<?> serverLevel = Class.forName(SERVER_LEVEL);
        Class<?> compoundTag = Class.forName(COMPOUND_TAG);

        Method flushStorages = moonriseIo.getMethod("flushRegionStorages", serverLevel);
        Method getControllerFor = moonriseIo.getMethod("getControllerFor", serverLevel, regionFileType);
        Method startWrite = controller.getMethod("startWrite", int.class, int.class, compoundTag);
        Method finishWrite = controller.getMethod("finishWrite", int.class, int.class, writeData);
        Method getCache = controller.getMethod("getCache");
        Class<?> cacheType = getCache.getReturnType();
        Method getRegionFileIfLoaded = cacheType.getMethod(
                "moonrise$getRegionFileIfLoaded", int.class, int.class);

        StorageType[] types = {
            new StorageType(regionFileType.getField("CHUNK_DATA").get(null), "region"),
            new StorageType(regionFileType.getField("ENTITY_DATA").get(null), "entities"),
            new StorageType(regionFileType.getField("POI_DATA").get(null), "poi")
        };
        return new MoonriseStorageReclaimAdapter(
                flushStorages, getControllerFor, startWrite, finishWrite, getCache, getRegionFileIfLoaded, types);
    }

    @Override
    public String adapterName() {
        return "moonrise-mca-paper";
    }

    @Override
    public boolean supportsPhysicalReclaim() {
        return true;
    }

    @Override
    public void clearChunk(String worldName, ChunkKey key) throws Exception {
        World world = requireWorld(worldName, key.worldUuid());
        Object level = getHandle(world);
        Exception failure = null;
        for (StorageType type : storageTypes) {
            try {
                Object controller = getControllerFor.invoke(null, level, type.token());
                Object writeData = startWrite.invoke(controller, new Object[]{key.x(), key.z(), null});
                finishWrite.invoke(controller, key.x(), key.z(), writeData);
            } catch (Exception exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public void flushWorld(String worldName, String expectedWorldUuid) throws Exception {
        World world = requireWorld(worldName, expectedWorldUuid);
        flushStorages.invoke(null, getHandle(world));
    }

    @Override
    public RegionReclaimResult reclaimEmptyRegion(String worldName, RegionKey region) {
        // Do not let callers fall back to a synchronous directory scan.
        return RegionReclaimResult.DEFERRED_CHANGED;
    }

    @Override
    public PreparedRegionReclaim prepareRegionReclaims(Path worldFolder, List<RegionKey> candidates) throws Exception {
        Path worldPath = worldFolder.toAbsolutePath().normalize();
        List<Map<RegionKey, RegionDirectorySnapshot.Inspection>> inspected = new ArrayList<>(storageTypes.length);
        for (StorageType type : storageTypes) {
            inspected.add(RegionDirectorySnapshot.inspect(worldPath.resolve(type.directory()), candidates));
        }
        List<Map<RegionKey, RegionDirectorySnapshot.Inspection>> snapshots = List.copyOf(inspected);
        return (worldName, region) -> reclaimPrepared(worldName, region, worldPath, snapshots);
    }

    private RegionReclaimResult reclaimPrepared(
            String worldName, RegionKey region, Path expectedPath,
            List<Map<RegionKey, RegionDirectorySnapshot.Inspection>> snapshots) throws Exception {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("physical reclaim must commit on the server thread");
        }
        World world = requireWorld(worldName, region.worldUuid());
        if (!expectedPath.equals(world.getWorldFolder().toPath().toAbsolutePath().normalize())) {
            return RegionReclaimResult.DEFERRED_CHANGED;
        }
        List<RegionDirectorySnapshot.Inspection> stores = new ArrayList<>(storageTypes.length);
        for (Map<RegionKey, RegionDirectorySnapshot.Inspection> snapshot : snapshots) {
            RegionDirectorySnapshot.Inspection store = snapshot.get(region);
            if (store == null || store.blocker() == RegionReclaimResult.DEFERRED_CHANGED
                    || !store.directoryUnchanged()) {
                return RegionReclaimResult.DEFERRED_CHANGED;
            }
            if (store.blocker() != null) {
                return store.blocker();
            }
            stores.add(store);
        }
        int firstChunkX = region.x() << 5;
        int firstChunkZ = region.z() << 5;
        if (stores.stream().anyMatch(RegionDirectorySnapshot.Inspection::fileWasPresent)) {
            for (int dx = 0; dx < 32; dx++) {
                for (int dz = 0; dz < 32; dz++) {
                    if (world.isChunkLoaded(firstChunkX + dx, firstChunkZ + dz)) {
                        return RegionReclaimResult.DEFERRED_OPEN;
                    }
                }
            }
        }
        Object level = getHandle(world);
        Object[] caches = new Object[storageTypes.length];
        for (int i = 0; i < storageTypes.length; i++) {
            Object controller = getControllerFor.invoke(null, level, storageTypes[i].token());
            caches[i] = getCache.invoke(controller);
        }
        return lockAndReclaim(caches, 0, stores, firstChunkX, firstChunkZ);
    }

    private RegionReclaimResult lockAndReclaim(
            Object[] caches, int depth, List<RegionDirectorySnapshot.Inspection> stores,
            int firstChunkX, int firstChunkZ) throws Exception {
        if (depth < caches.length) {
            synchronized (caches[depth]) {
                return lockAndReclaim(caches, depth + 1, stores, firstChunkX, firstChunkZ);
            }
        }

        // Moonrise acquires one storage monitor for its cache operations. Hold all three in a
        // fixed order so that a blocked later store cannot leave an earlier store unlinked.
        for (Object cache : caches) {
            if (getRegionFileIfLoaded.invoke(cache, firstChunkX, firstChunkZ) != null) {
                return RegionReclaimResult.DEFERRED_OPEN;
            }
        }
        return RegionDirectorySnapshot.reclaimUnderStorageLocks(stores);
    }

    @Override
    public boolean primaryChunkDataPresent(String worldName, ChunkKey key) throws Exception {
        World world = requireWorld(worldName, key.worldUuid());
        Path folder = world.getWorldFolder().toPath().resolve("region");
        RegionKey region = RegionKey.fromChunk(key);
        if (McaRegionFileInspector.hasAlternativeContainer(folder, region.x(), region.z())) {
            throw new IllegalStateException("unsupported alternative region container detected");
        }
        Path regionFile = folder.resolve(McaRegionFileInspector.regionName(region.x(), region.z()));
        return McaRegionFileInspector.containsChunk(regionFile, key.x(), key.z());
    }

    @Override
    public List<ChunkKey> occupiedChunks(String worldName, RegionKey region) throws Exception {
        World world = requireWorld(worldName, region.worldUuid());
        flushWorld(worldName, region.worldUuid());
        Set<ChunkKey> occupied = new LinkedHashSet<>();
        for (StorageType type : storageTypes) {
            Path folder = world.getWorldFolder().toPath().resolve(type.directory());
            if (McaRegionFileInspector.hasAlternativeContainer(folder, region.x(), region.z())) {
                throw new IllegalStateException("unsupported alternative region container detected");
            }
            Path regionFile = folder.resolve(McaRegionFileInspector.regionName(region.x(), region.z()));
            for (McaRegionFileInspector.Coordinate coordinate : McaRegionFileInspector.occupiedChunks(
                    folder, regionFile, region.x(), region.z())) {
                occupied.add(new ChunkKey(region.worldUuid(), coordinate.x(), coordinate.z()));
            }
        }
        return List.copyOf(occupied);
    }

    private static Object getHandle(World world) throws ReflectiveOperationException {
        Method getHandle = world.getClass().getMethod("getHandle");
        return getHandle.invoke(world);
    }

    private static World requireWorld(String worldName, String expectedUuid) {
        Objects.requireNonNull(worldName, "worldName");
        Objects.requireNonNull(expectedUuid, "expectedUuid");
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            throw new IllegalStateException("managed world is not loaded: " + worldName);
        }
        UUID expected;
        try {
            expected = UUID.fromString(expectedUuid);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("invalid expected world UUID", exception);
        }
        if (!world.getUID().equals(expected)) {
            throw new IllegalStateException("managed world UUID changed for " + worldName);
        }
        return world;
    }

    private record StorageType(Object token, String directory) {
        private StorageType {
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(directory, "directory");
        }
    }
}
