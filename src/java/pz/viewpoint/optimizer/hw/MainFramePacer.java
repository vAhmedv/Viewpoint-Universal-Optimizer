package pz.viewpoint.optimizer.hw;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import pz.viewpoint.optimizer.FrameTimeTelemetry;
import pz.viewpoint.optimizer.OptimizerConfig;
import viewpoint.platform.LiveSettings;

/**
 * MAIN-thread intra-frame spike pacer (1% low smoother).
 * Prevents bursty ChunkBuilds rebuilds, COOKED worker-install bursts, and FarWorld maintenance
 * from stacking into 100-340ms single-tick main-thread stalls by time-slicing work dynamically
 * within a per-tick frame budget derived from targetFps and live main-thread pressure.
 */
public final class MainFramePacer {

    private static final long MIN_BUDGET_NS = 3_500_000L;
    private static final long MAX_BUDGET_NS = 12_000_000L;
    private static final long SAME_TICK_WINDOW_NS = 2_000_000L;

    private static final AtomicLong clampedBuildCount = new AtomicLong();
    private static final AtomicLong deferredCookedCount = new AtomicLong();
    private static final AtomicLong clampedFarCount = new AtomicLong();

    private static long tickStartNanos = 0L;
    private static long tickSoftBudgetNs = 9_500_000L;
    private static long tickCounter = 0L;

    // Reflection handles cached once
    private static volatile boolean refReady = false;
    private static Field fChunkCooked;
    private static LiveSettings.Number farBudgetSetting;

    private static final ThreadLocal<List<Object>> TLS_DEFERRED_COOKED = ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<Float> TLS_SAVED_FAR_BUDGET = new ThreadLocal<>();

    private static void ensureReflection() {
        if (refReady) {
            return;
        }
        synchronized (MainFramePacer.class) {
            if (refReady) {
                return;
            }
            try {
                Class<?> cbCls = Class.forName("viewpoint.world.ChunkBuilds");
                fChunkCooked = cbCls.getDeclaredField("COOKED");
                fChunkCooked.setAccessible(true);
            } catch (Throwable ignored) {}
            try {
                Class<?> fwCls = Class.forName("viewpoint.far.FarWorld");
                Field fBudget = fwCls.getDeclaredField("BUDGET");
                fBudget.setAccessible(true);
                farBudgetSetting = (LiveSettings.Number) fBudget.get(null);
            } catch (Throwable ignored) {}
            refReady = true;
        }
    }

    /**
     * Marks start of a Main-Thread Viewpoint streaming frame if enough time has passed since
     * the previous entry point (update/keep share the same tick budget window).
     */
    public static void markTickWorkStart() {
        long now = System.nanoTime();
        if (tickStartNanos == 0L || (now - tickStartNanos) > SAME_TICK_WINDOW_NS) {
            tickStartNanos = now;
            tickSoftBudgetNs = computeSoftTickBudgetNs(
                OptimizerConfig.targetFps,
                FrameTimeTelemetry.isRecentStutterActive(),
                BottleneckGovernor.getMainThrottleLevel()
            );
            if ((++tickCounter & 63L) == 0L) {
                OptimizerConfig.maybeGrowWallPoolDynamically();
            }
        }
    }

    /**
     * Pure deterministic soft-budget calculator used both at runtime and in unit tests.
     */
    public static long computeSoftTickBudgetNs(int targetFps, boolean recentStutter, int mainThrottleLevel) {
        double targetPeriodMs = 1000.0 / Math.max(30, targetFps);
        double share = 0.62;
        if (mainThrottleLevel >= 2) {
            share = 0.36;
        } else if (mainThrottleLevel == 1 || recentStutter) {
            share = 0.48;
        }
        long ns = (long) (targetPeriodMs * share * 1_000_000.0);
        return Math.max(MIN_BUDGET_NS, Math.min(MAX_BUDGET_NS, ns));
    }

    /**
     * Clamps ChunkBuilds.buildBudget(waiting, behind) against remaining intra-frame main budget.
     */
    public static long clampChunkBuildBudgetNs(long vanillaBudgetNs, int waiting, boolean behind) {
        if (!OptimizerConfig.mainFramePacingEnabled || vanillaBudgetNs <= 0L) {
            return vanillaBudgetNs;
        }
        long now = System.nanoTime();
        if (tickStartNanos == 0L) {
            tickStartNanos = now;
            tickSoftBudgetNs = computeSoftTickBudgetNs(
                OptimizerConfig.targetFps,
                FrameTimeTelemetry.isRecentStutterActive(),
                BottleneckGovernor.getMainThrottleLevel()
            );
        }
        long elapsed = Math.max(0L, now - tickStartNanos);
        long remaining = Math.max(0L, tickSoftBudgetNs - elapsed);
        if (remaining <= 1_200_000L) {
            clampedBuildCount.incrementAndGet();
            return 0L; // ChunkBuilds.buildQueued still executes index 0 then stops cleanly
        }
        long maxAllowed = (remaining * 2L) / 3L;
        if (behind && waiting <= 2) {
            maxAllowed = Math.min(maxAllowed, 3_500_000L);
        }
        if (vanillaBudgetNs > maxAllowed) {
            clampedBuildCount.incrementAndGet();
            return Math.max(500_000L, maxAllowed);
        }
        return vanillaBudgetNs;
    }

    /**
     * Computes how many already-cooked worker results installCooked() should drain this tick
     * without creating a main-thread install spike. Always returns >= 1 so queues never stall.
     */
    public static int computeMaxInstallCount(int queueSize, long remainingBudgetNs, boolean stutterActive) {
        if (queueSize <= 1) {
            return queueSize;
        }
        if (remainingBudgetNs <= 1_500_000L) {
            return 1;
        }
        if (remainingBudgetNs <= 4_500_000L || stutterActive) {
            return Math.min(queueSize, 2);
        }
        return Math.min(queueSize, 6);
    }

    @SuppressWarnings("unchecked")
    public static void beforeInstallCooked() {
        if (!OptimizerConfig.mainFramePacingEnabled) {
            return;
        }
        try {
            ensureReflection();
            if (fChunkCooked == null) {
                return;
            }
            ConcurrentLinkedQueue<Object> cooked = (ConcurrentLinkedQueue<Object>) fChunkCooked.get(null);
            if (cooked == null) {
                return;
            }
            int size = cooked.size();
            if (size <= 1) {
                return;
            }
            long now = System.nanoTime();
            long remaining = (tickStartNanos > 0L) ? Math.max(0L, tickSoftBudgetNs - (now - tickStartNanos)) : tickSoftBudgetNs;
            int maxKeep = computeMaxInstallCount(size, remaining, FrameTimeTelemetry.isRecentStutterActive());
            if (size <= maxKeep) {
                return;
            }

            List<Object> deferred = TLS_DEFERRED_COOKED.get();
            deferred.clear();
            List<Object> keep = new ArrayList<>(maxKeep);
            Object item;
            while ((item = cooked.poll()) != null) {
                if (keep.size() < maxKeep) {
                    keep.add(item);
                } else {
                    deferred.add(item);
                }
            }
            if (!keep.isEmpty()) {
                cooked.addAll(keep);
            }
            if (!deferred.isEmpty()) {
                deferredCookedCount.addAndGet(deferred.size());
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    public static void afterInstallCooked() {
        List<Object> deferred = TLS_DEFERRED_COOKED.get();
        if (deferred.isEmpty()) {
            return;
        }
        try {
            ensureReflection();
            if (fChunkCooked != null) {
                ConcurrentLinkedQueue<Object> cooked = (ConcurrentLinkedQueue<Object>) fChunkCooked.get(null);
                if (cooked != null) {
                    cooked.addAll(deferred);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            deferred.clear();
        }
    }

    public static void beforeFarWorldUpdate() {
        if (!OptimizerConfig.mainFramePacingEnabled) {
            return;
        }
        try {
            ensureReflection();
            if (farBudgetSetting == null) {
                return;
            }
            long now = System.nanoTime();
            long elapsed = (tickStartNanos > 0L) ? Math.max(0L, now - tickStartNanos) : 0L;
            if (elapsed > tickSoftBudgetNs || FrameTimeTelemetry.isRecentStutterActive()) {
                float cur = farBudgetSetting.get();
                if (cur > 0.30f) {
                    TLS_SAVED_FAR_BUDGET.set(cur);
                    farBudgetSetting.set(0.25f);
                    clampedFarCount.incrementAndGet();
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void afterFarWorldUpdate() {
        Float saved = TLS_SAVED_FAR_BUDGET.get();
        if (saved == null) {
            return;
        }
        TLS_SAVED_FAR_BUDGET.remove();
        try {
            if (farBudgetSetting != null) {
                farBudgetSetting.set(saved);
            }
        } catch (Throwable ignored) {}
    }

    public static long getClampedBuildCount() { return clampedBuildCount.get(); }
    public static long getDeferredCookedCount() { return deferredCookedCount.get(); }
    public static long getClampedFarCount() { return clampedFarCount.get(); }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "pace(bld=%d,cookDef=%d,far=%d)",
            clampedBuildCount.get(), deferredCookedCount.get(), clampedFarCount.get()
        );
    }

    private MainFramePacer() {}
}
