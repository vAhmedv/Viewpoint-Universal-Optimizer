package pz.viewpoint.optimizer.hw;

import com.sun.management.GarbageCollectionNotificationInfo;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.openmbean.CompositeData;
import pz.viewpoint.optimizer.FrameTimeTelemetry;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * 3-phase adaptive SoftMaxHeapSize controller (BOOT -> WORLD_LOAD -> STEADY).
 * Keeps ShenandoahGC from accumulating multi-GB dead loading garbage without modifying game files.
 */
public final class AdaptiveSoftHeap {

    public static final int PHASE_BOOT = 0;
    public static final int PHASE_WORLD_LOAD = 1;
    public static final int PHASE_STEADY = 2;

    private static final long MIB = 1048576L;
    private static final long HYSTERESIS_MIB = 256L;
    private static final long WORLD_LOAD_WINDOW_MS = 15_000L;

    private static volatile int currentPhase = PHASE_BOOT;
    private static volatile long worldLoadStartMs = 0L;
    private static volatile long appliedSoftHeapMiB = 0L;
    private static volatile long cachedMaxHeapMiB = 0L;
    private static volatile long gcObservedLiveHeapMiB = 0L;
    private static volatile boolean unsupportedOption = false;
    private static final AtomicBoolean GC_LISTENER_INSTALLED = new AtomicBoolean(false);

    public static long computeTargetSoftHeapMiB(
        int phase,
        int memTier,
        long liveBaseMiB,
        long maxHeapMiB,
        boolean stutterActive,
        boolean lowPhysRam,
        long currentAppliedMiB
    ) {
        if (maxHeapMiB <= 0L) {
            return 0L;
        }
        int tier = Math.max(0, Math.min(HardwareProfiler.TIER_ULTRA, memTier));
        long hardCap = Math.max(1024L, maxHeapMiB - 256L);
        long desired;
        if (phase == PHASE_BOOT) {
            desired = Math.min(HardwareProfiler.BOOT_SOFT_HEAP_MIB[tier], hardCap);
        } else if (phase == PHASE_WORLD_LOAD) {
            desired = Math.min(HardwareProfiler.BOOT_SOFT_HEAP_MIB[tier] + 1024L, hardCap);
        } else {
            long floor = Math.min(HardwareProfiler.SOFT_HEAP_FLOOR_MIB[tier], hardCap);
            long ceil = Math.min(HardwareProfiler.SOFT_HEAP_CEIL_MIB[tier], hardCap);
            if (ceil < floor) {
                ceil = floor;
            }
            long raw = Math.round(Math.max(256L, liveBaseMiB) * 1.45) + HardwareProfiler.SOFT_HEAP_HEADROOM_MIB[tier];
            desired = Math.max(floor, Math.min(ceil, raw));
        }

        if (stutterActive && !lowPhysRam && currentAppliedMiB > 0L && desired < currentAppliedMiB) {
            return currentAppliedMiB;
        }
        if (currentAppliedMiB > 0L && Math.abs(desired - currentAppliedMiB) < HYSTERESIS_MIB) {
            return currentAppliedMiB;
        }
        return desired;
    }

    public static synchronized void applyBootCap() {
        installGcNotificationListener();
        currentPhase = PHASE_BOOT;
        applyComputedTarget(0L, false, false);
    }

    public static synchronized void applyBootCapIfBootPhase() {
        if (currentPhase == PHASE_BOOT) {
            applyBootCap();
        }
    }

    public static int getCurrentPhase() {
        return currentPhase;
    }

    public static long getGcObservedLiveHeapMiB() {
        return gcObservedLiveHeapMiB;
    }

    public static long resolveLiveEstimateMiB(long usedMiB, long watchdogBaseMiB, long gcObservedMiB) {
        long chosen = (gcObservedMiB > 0L)
            ? gcObservedMiB
            : (watchdogBaseMiB > 0L ? watchdogBaseMiB : usedMiB);
        return Math.max(256L, Math.min(usedMiB, chosen));
    }

    private static void installGcNotificationListener() {
        if (!GC_LISTENER_INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            final Set<String> heapPools = new HashSet<>();
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == MemoryType.HEAP) {
                    heapPools.add(pool.getName());
                }
            }
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (gc instanceof NotificationEmitter emitter) {
                    emitter.addNotificationListener((Notification notification, Object handback) -> {
                        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
                            return;
                        }
                        try {
                            GarbageCollectionNotificationInfo info =
                                GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
                            Map<String, MemoryUsage> afterMap = info.getGcInfo().getMemoryUsageAfterGc();
                            long afterBytes = 0L;
                            for (Map.Entry<String, MemoryUsage> entry : afterMap.entrySet()) {
                                if ((heapPools.isEmpty() || heapPools.contains(entry.getKey())) && entry.getValue() != null) {
                                    afterBytes += entry.getValue().getUsed();
                                }
                            }
                            if (afterBytes > 0L) {
                                gcObservedLiveHeapMiB = Math.max(256L, afterBytes / MIB);
                            }
                        } catch (Throwable ignored) {}
                    }, null, null);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static synchronized void onWorldLoadStart() {
        currentPhase = PHASE_WORLD_LOAD;
        worldLoadStartMs = System.currentTimeMillis();
        applyComputedTarget(0L, false, false);
    }

    public static synchronized void onWorldLoadGcDone(long liveUsedMiB) {
        currentPhase = PHASE_STEADY;
        applyComputedTarget(Math.max(256L, liveUsedMiB), false, false);
    }

    public static synchronized void onPeriodicCheck(
        long usedMiB,
        long committedMiB,
        long liveBaseMiB,
        long freePhysMiB
    ) {
        if (!OptimizerConfig.adaptiveSoftHeapEnabled) {
            restoreFullMaxHeap();
            return;
        }
        long now = System.currentTimeMillis();
        if (currentPhase == PHASE_WORLD_LOAD && (now - worldLoadStartMs) >= WORLD_LOAD_WINDOW_MS) {
            currentPhase = PHASE_STEADY;
        }
        boolean lowPhys = freePhysMiB > 0L && freePhysMiB < OptimizerConfig.watchdogFreePhysFloorMiB;
        boolean stutter = FrameTimeTelemetry.isRecentStutterActive();
        long liveEstimate = resolveLiveEstimateMiB(usedMiB, liveBaseMiB, gcObservedLiveHeapMiB);
        applyComputedTarget(liveEstimate, stutter, lowPhys);
    }

    public static synchronized void restoreFullMaxHeap() {
        long maxMiB = resolveMaxHeapMiB();
        if (maxMiB <= 0L || appliedSoftHeapMiB == maxMiB) {
            return;
        }
        applyVmOptionMiB(maxMiB, "disabled->maxHeap");
    }

    public static long getAppliedSoftHeapMiB() {
        if (appliedSoftHeapMiB > 0L) {
            return appliedSoftHeapMiB;
        }
        return resolveMaxHeapMiB();
    }

    private static void applyComputedTarget(long liveBaseMiB, boolean stutterActive, boolean lowPhysRam) {
        if (!OptimizerConfig.adaptiveSoftHeapEnabled) {
            restoreFullMaxHeap();
            return;
        }
        long maxMiB = resolveMaxHeapMiB();
        if (maxMiB <= 0L) {
            return;
        }
        int memTier = OptimizerConfig.activeSnapshot.memTier;
        long targetMiB = computeTargetSoftHeapMiB(
            currentPhase, memTier, liveBaseMiB, maxMiB, stutterActive, lowPhysRam, appliedSoftHeapMiB
        );
        if (targetMiB > 0L && targetMiB != appliedSoftHeapMiB) {
            String tag = (currentPhase == PHASE_BOOT) ? "BOOT" : (currentPhase == PHASE_WORLD_LOAD ? "WORLD_LOAD" : "STEADY");
            applyVmOptionMiB(targetMiB, tag);
        }
    }

    private static long resolveMaxHeapMiB() {
        if (cachedMaxHeapMiB <= 0L) {
            try {
                long maxB = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax();
                if (maxB > 0L) {
                    cachedMaxHeapMiB = maxB / MIB;
                }
            } catch (Throwable ignored) {}
        }
        return cachedMaxHeapMiB;
    }

    private static void applyVmOptionMiB(long targetMiB, String reason) {
        if (unsupportedOption || targetMiB <= 0L) {
            return;
        }
        try {
            com.sun.management.HotSpotDiagnosticMXBean diagnostic =
                ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            if (diagnostic == null) {
                unsupportedOption = true;
                return;
            }
            long prevMiB = appliedSoftHeapMiB;
            diagnostic.setVMOption("SoftMaxHeapSize", Long.toString(targetMiB * MIB));
            appliedSoftHeapMiB = targetMiB;
            if (prevMiB <= 0L || Math.abs(targetMiB - prevMiB) >= 256L) {
                System.out.println(String.format(
                    "[PZViewpointOptimizer][SoftHeap][%s] SoftMaxHeapSize -> %d MiB (was %d MiB)",
                    reason, targetMiB, prevMiB
                ));
            }
        } catch (Throwable t) {
            unsupportedOption = true;
            System.out.println("[PZViewpointOptimizer][SoftHeap] Dynamic SoftMaxHeapSize unsupported: " + t.getMessage());
        }
    }

    private AdaptiveSoftHeap() {}
}
