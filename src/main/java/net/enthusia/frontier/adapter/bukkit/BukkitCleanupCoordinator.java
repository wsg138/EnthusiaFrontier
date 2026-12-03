package net.enthusia.frontier.adapter.bukkit;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import net.enthusia.frontier.application.CleanupCandidate;
import net.enthusia.frontier.application.CleanupResult;
import net.enthusia.frontier.application.CleanupService;
import net.enthusia.frontier.application.FrontierRepository;
import net.enthusia.frontier.application.RegionReclaimResult;
import net.enthusia.frontier.application.SafetyLatch;
import net.enthusia.frontier.application.StorageReclaimPort.PreparedRegionReclaim;
import net.enthusia.frontier.config.CleanupSettings;
import net.enthusia.frontier.domain.ChunkKey;
import net.enthusia.frontier.domain.RegionKey;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** Bounded scheduler adapter: async SQLite scans, sync world/storage mutations. */
public final class BukkitCleanupCoordinator implements AutoCloseable {
    // Let the storage metadata settle after our own unlink before refreshing its old snapshots.
    private static final long RECLAIM_REFRESH_TICKS = 60L;
    private final JavaPlugin plugin;
    private final CleanupSettings settings;
    private final Set<String> managedWorldNames;
    private final FrontierRepository repository;
    private final CleanupService service;
    private final SafetyLatch safetyLatch;
    private final ConcurrentLinkedQueue<CandidateWork> candidates = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<RegionWork> regions = new ConcurrentLinkedQueue<>();
    private final Set<ChunkKey> queuedChunks = ConcurrentHashMap.newKeySet();
    private final Set<RegionKey> queuedRegions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanRunning = new AtomicBoolean();
    private final AtomicLong dryRunEligible = new AtomicLong();
    private final AtomicLong logicallyCleared = new AtomicLong();
    private final AtomicLong physicallyReclaimed = new AtomicLong();
    private final AtomicLong deferred = new AtomicLong();
    private BukkitTask scanTask;
    private BukkitTask workerTask;
    private BukkitTask reclaimRefreshTask;

    public BukkitCleanupCoordinator(
            JavaPlugin plugin,
            CleanupSettings settings,
            Set<String> managedWorldNames,
            FrontierRepository repository,
            CleanupService service,
            SafetyLatch safetyLatch) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.managedWorldNames = Set.copyOf(Objects.requireNonNull(managedWorldNames, "managedWorldNames"));
        this.repository = Objects.requireNonNull(repository, "repository");
        this.service = Objects.requireNonNull(service, "service");
        this.safetyLatch = Objects.requireNonNull(safetyLatch, "safetyLatch");
    }

    public void start() {
        if (!settings.enabled()) {
            return;
        }
        if (scanTask != null || workerTask != null) {
            throw new IllegalStateException("cleanup coordinator already started");
        }
        scanTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin, this::scheduleScan, 20L, settings.scanPeriodTicks());
        workerTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::processTick, 1L, 1L);
    }

    public String status() {
        String mode = !settings.enabled() ? "disabled" : settings.dryRun() ? "dry-run" : "active";
        return mode
                + " queued=" + candidates.size()
                + " dryEligible=" + dryRunEligible.get()
                + " cleared=" + logicallyCleared.get()
                + " regionsReclaimed=" + physicallyReclaimed.get()
                + " deferred=" + deferred.get();
    }

    @Override
    public void close() {
        if (scanTask != null) {
            scanTask.cancel();
            scanTask = null;
        }
        if (workerTask != null) {
            workerTask.cancel();
            workerTask = null;
        }
        if (reclaimRefreshTask != null) {
            reclaimRefreshTask.cancel();
            reclaimRefreshTask = null;
        }
        candidates.clear();
        regions.clear();
        queuedChunks.clear();
        queuedRegions.clear();
    }

    private void scheduleScan() {
        scheduleScan(false);
    }

    private void scheduleScan(boolean reclaimOnly) {
        if (safetyLatch.isTripped() || !scanRunning.compareAndSet(false, true)) {
            return;
        }
        Map<String, WorldSnapshot> worlds = snapshotWorlds();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> scan(worlds, reclaimOnly));
    }

    private Map<String, WorldSnapshot> snapshotWorlds() {
        Map<String, WorldSnapshot> worlds = new HashMap<>();
        for (String worldName : managedWorldNames) {
            World world = plugin.getServer().getWorld(worldName);
            if (world != null) {
                worlds.put(worldName, new WorldSnapshot(world.getUID().toString(),
                        world.getWorldFolder().toPath().toAbsolutePath().normalize()));
            }
        }
        return Map.copyOf(worlds);
    }

    private void scan(Map<String, WorldSnapshot> worlds, boolean reclaimOnly) {
        List<CandidateWork> discoveredCandidates = new ArrayList<>();
        List<RegionWork> discoveredRegions = new ArrayList<>();
        try {
            Instant observedAt = Instant.now();
            Instant cutoff = observedAt.minus(Duration.ofDays(settings.untouchedRetentionDays()));
            for (Map.Entry<String, WorldSnapshot> world : worlds.entrySet()) {
                WorldSnapshot snapshot = world.getValue();
                if (!reclaimOnly) {
                    List<CleanupCandidate> found = settings.dryRun()
                            ? repository.findCleanupCandidates(snapshot.uuid(), cutoff, settings.candidateBatchSize())
                            : repository.reserveCleanupCandidates(
                                    snapshot.uuid(), cutoff, settings.candidateBatchSize(), observedAt);
                    for (CleanupCandidate candidate : found) {
                        discoveredCandidates.add(new CandidateWork(world.getKey(), candidate));
                    }
                }
                if (settings.physicalReclaim() && !settings.dryRun()) {
                    List<RegionKey> regionKeys = repository.findDeletedRegions(
                            snapshot.uuid(), settings.candidateBatchSize()).stream()
                            .filter(region -> !queuedRegions.contains(region))
                            .toList();
                    if (!regionKeys.isEmpty()) {
                        PreparedRegionReclaim prepared = service.prepareRegionReclaims(snapshot.folder(), regionKeys);
                        for (RegionKey region : regionKeys) {
                            discoveredRegions.add(new RegionWork(world.getKey(), region, prepared));
                        }
                    }
                }
            }
        } catch (Exception exception) {
            safetyLatch.trip("frontier cleanup candidate scan failed: " + exception.getClass().getSimpleName());
            plugin.getLogger().log(Level.SEVERE, "Frontier cleanup scan failed closed", exception);
        } finally {
            for (CandidateWork work : discoveredCandidates) {
                if (queuedChunks.add(work.candidate().key())) {
                    candidates.offer(work);
                }
            }
            for (RegionWork work : discoveredRegions) {
                if (queuedRegions.add(work.region())) {
                    regions.offer(work);
                }
            }
            scanRunning.set(false);
        }
    }

    private void processTick() {
        if (safetyLatch.isTripped()) {
            return;
        }
        int budget = settings.maxChunksPerTick();
        while (budget-- > 0) {
            CandidateWork work = candidates.poll();
            if (work == null) {
                break;
            }
            queuedChunks.remove(work.candidate().key());
            try {
                record(service.process(work.worldName(), work.candidate()));
            } catch (Exception exception) {
                safetyLatch.trip("frontier destructive cleanup failed: " + exception.getClass().getSimpleName());
                plugin.getLogger().log(Level.SEVERE, "Frontier cleanup failed closed", exception);
                return;
            }
        }

        RegionWork region = regions.poll();
        if (region != null) {
            queuedRegions.remove(region.region());
            try {
                RegionReclaimResult result = service.reclaim(region.worldName(), region.region(), region.prepared());
                if (result == RegionReclaimResult.RECLAIMED) {
                    physicallyReclaimed.incrementAndGet();
                    if (!regions.isEmpty()) {
                        scheduleReclaimRefresh();
                    }
                } else if (result == RegionReclaimResult.DEFERRED_OPEN
                        || result == RegionReclaimResult.DEFERRED_CHANGED
                        || result == RegionReclaimResult.NOT_EMPTY) {
                    deferred.incrementAndGet();
                } else if (result == RegionReclaimResult.UNSUPPORTED && settings.requireSupportedAdapter()) {
                    safetyLatch.trip("physical region reclamation became unsupported");
                }
            } catch (Exception exception) {
                safetyLatch.trip("frontier physical reclamation failed: " + exception.getClass().getSimpleName());
                plugin.getLogger().log(Level.SEVERE, "Frontier physical reclamation failed closed", exception);
            }
        }
    }

    private void scheduleReclaimRefresh() {
        if (reclaimRefreshTask != null || safetyLatch.isTripped()) {
            return;
        }
        reclaimRefreshTask = plugin.getServer().getScheduler().runTaskLater(plugin, this::refreshReclaimBacklog,
                RECLAIM_REFRESH_TICKS);
    }

    private void refreshReclaimBacklog() {
        reclaimRefreshTask = null;
        if (safetyLatch.isTripped()) {
            return;
        }
        if (!regions.isEmpty() || scanRunning.get()) {
            // Drain old snapshots first; otherwise their keys would hide candidates from the refresh.
            scheduleReclaimRefresh();
        } else {
            scheduleScan(true);
        }
    }

    private void record(CleanupResult result) {
        switch (result) {
            case DRY_RUN -> dryRunEligible.incrementAndGet();
            case CLEARED -> logicallyCleared.incrementAndGet();
            case DEFERRED -> deferred.incrementAndGet();
            case PROTECTED, LATCHED -> { }
        }
    }

    private record CandidateWork(String worldName, CleanupCandidate candidate) {
        private CandidateWork {
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(candidate, "candidate");
        }
    }

    private record WorldSnapshot(String uuid, Path folder) {
    }

    private record RegionWork(String worldName, RegionKey region, PreparedRegionReclaim prepared) {
        private RegionWork {
            Objects.requireNonNull(worldName, "worldName");
            Objects.requireNonNull(region, "region");
        }
    }
}
