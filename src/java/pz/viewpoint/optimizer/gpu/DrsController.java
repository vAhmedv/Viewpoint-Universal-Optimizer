package pz.viewpoint.optimizer.gpu;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.hw.HardwareProfiler;

/**
 * Closed-loop Dynamic Resolution Scaling (DRS) controller with asymmetric hysteresis
 * and DLSS / XeSS / FrameGen Vulkan-hitch protection.
 */
public final class DrsController {

    public static final int[] SCALE_TIERS = { 100, 85, 75, 67 };

    public static final class DrsInput {
        public final boolean enabled;
        public final boolean irisActive;
        public final boolean vendorLocksScale;
        public final int curScalePct;
        public final int minScalePct;
        public final int targetFps;
        public final double emaFps;
        public final double avgGpuMs;
        public final int hitches20;
        public final String bound;
        public final int hotStreak;
        public final int coolStreak;

        public DrsInput(
            boolean enabled, boolean irisActive, boolean vendorLocksScale,
            int curScalePct, int minScalePct, int targetFps,
            double emaFps, double avgGpuMs, int hitches20, String bound,
            int hotStreak, int coolStreak
        ) {
            this.enabled = enabled;
            this.irisActive = irisActive;
            this.vendorLocksScale = vendorLocksScale;
            this.curScalePct = curScalePct;
            this.minScalePct = minScalePct;
            this.targetFps = targetFps;
            this.emaFps = emaFps;
            this.avgGpuMs = avgGpuMs;
            this.hitches20 = hitches20;
            this.bound = bound;
            this.hotStreak = hotStreak;
            this.coolStreak = coolStreak;
        }
    }

    public static final class DrsResult {
        public final int scalePct;
        public final int hotStreak;
        public final int coolStreak;
        public final String action; // NONE, HOLD, STEP_DOWN, STEP_UP, LOCKED

        DrsResult(int scalePct, int hotStreak, int coolStreak, String action) {
            this.scalePct = scalePct;
            this.hotStreak = hotStreak;
            this.coolStreak = coolStreak;
            this.action = action;
        }
    }

    private static volatile int activeScalePct = 100;
    private static int hotStreak = 0;
    private static int coolStreak = 0;
    private static boolean pendingVerify = false;
    private static int pendingPrevScale = 100;
    private static double pendingBeforeGpuMs = 0.0;
    private static double pendingBeforeMedianMs = 0.0;
    private static long drsParkedUntilMs = 0L;

    private static volatile boolean frameGenActive = false;
    private static volatile boolean irisActive = false;
    private static volatile int activeUpscalerId = 0; // 0=off, 1=fsr3, 2=xess, 3=dlss
    private static volatile int lastRenderW = 0;
    private static volatile int lastRenderH = 0;
    private static volatile int lastOutputW = 0;
    private static volatile int lastOutputH = 0;
    private static final AtomicInteger tierSwitches = new AtomicInteger();

    public static int defaultMinScaleForGpuTier(int gpuTier) {
        return (gpuTier <= HardwareProfiler.TIER_LOW) ? 67 : 75;
    }

    public static int getActiveScalePct() {
        return activeScalePct;
    }

    public static void resetTo100() {
        activeScalePct = 100;
        hotStreak = 0;
        coolStreak = 0;
        pendingVerify = false;
        drsParkedUntilMs = 0L;
    }

    public static boolean didDrsStepImprove(
        double beforeGpuMs, double beforeMedianMs, double afterGpuMs, double afterMedianMs
    ) {
        boolean gpuGain = beforeGpuMs > 0.01 && afterGpuMs > 0.01 && afterGpuMs <= beforeGpuMs * 0.94;
        boolean medGain = beforeMedianMs > 0.01 && afterMedianMs > 0.01 && afterMedianMs <= beforeMedianMs * 0.95;
        return gpuGain || medGain;
    }

    public static void setFrameGenActive(boolean active) {
        frameGenActive = active;
    }

    public static boolean isFrameGenActive() {
        return frameGenActive;
    }

    public static void recordFrameGeometry(int upscalerId, boolean irisOn, boolean fgOn, int rw, int rh, int ow, int oh) {
        activeUpscalerId = upscalerId;
        irisActive = irisOn;
        frameGenActive = fgOn;
        lastRenderW = rw;
        lastRenderH = rh;
        lastOutputW = ow;
        lastOutputH = oh;
    }

    public static int resolveEffectiveScalePct(int userRenderScale, int upscalerId, boolean irisOn, boolean fgOn) {
        return resolveEffectiveScalePct(userRenderScale, upscalerId, irisOn, fgOn, true);
    }

    public static int resolveEffectiveScalePct(
        int userRenderScale, int upscalerId, boolean irisOn, boolean fgOn, boolean vpFirstPersonEnabled
    ) {
        if (!OptimizerConfig.drsEnabled || irisOn || !vpFirstPersonEnabled) {
            // Keep native resolution in Isometric view (!View.enabled) so uOcclusion/screen-space passes stay 1:1 aligned.
            return userRenderScale;
        }
        if (OptimizerConfig.drsFrameGenSafe && (fgOn || upscalerId == 2 || upscalerId == 3 || upscalerId == 1)) {
            // DLSS / XeSS / FSR3 / FrameGen open persistent Vulkan swap images sized to userRenderScale;
            // locking DRS here guarantees zero glFinish() context rebuild stutters.
            return userRenderScale;
        }
        int clampedMin = Math.max(67, Math.min(100, OptimizerConfig.drsMinScalePct));
        int desired = Math.max(clampedMin, Math.min(100, activeScalePct));
        return Math.min(userRenderScale, desired);
    }

    /**
     * Pure deterministic DRS state machine (tested directly by VerifyAllV4).
     */
    public static DrsResult evaluate(DrsInput in) {
        if (!in.enabled || in.irisActive || in.vendorLocksScale) {
            return new DrsResult(100, 0, 0, in.enabled ? "LOCKED" : "HOLD");
        }

        double targetFps = Math.max(30.0, in.targetFps);
        double budgetMs = 1000.0 / targetFps;
        int clampedMin = Math.max(50, Math.min(100, in.minScalePct));
        int cur = snapDownToTier(Math.max(clampedMin, Math.min(100, in.curScalePct)));

        boolean isGpuPressure = in.avgGpuMs > budgetMs * 0.94;
        boolean isFpsGpuDrop = in.emaFps < targetFps * 0.92
            && ("GPU".equals(in.bound) || "BALANCED".equals(in.bound));

        if (isGpuPressure || isFpsGpuDrop) {
            int hs = in.hotStreak + 1;
            if (hs >= 2) {
                int next = stepDownTier(cur, clampedMin);
                if (next < cur) {
                    return new DrsResult(next, 0, 0, "STEP_DOWN");
                }
                return new DrsResult(cur, 2, 0, "HOLD");
            }
            return new DrsResult(cur, hs, 0, "NONE");
        }

        boolean cleanHeadroom = (in.avgGpuMs <= 0.01 || in.avgGpuMs < budgetMs * 0.72)
            && in.emaFps > targetFps * 1.08
            && in.hitches20 == 0;
        if (cleanHeadroom && cur < 100) {
            int cs = in.coolStreak + 1;
            if (cs >= 6) {
                int next = stepUpTier(cur);
                return new DrsResult(next, 0, 0, "STEP_UP");
            }
            return new DrsResult(cur, 0, cs, "NONE");
        }

        return new DrsResult(cur, 0, 0, "NONE");
    }

    public static synchronized void onWindowSample(double emaFps, double avgGpuMs, int hitches20, String bound) {
        onWindowSample(emaFps, avgGpuMs, 0.0, 0.0, hitches20, bound, OptimizerConfig.targetFps);
    }

    public static synchronized void onWindowSample(
        double emaFps, double avgGpuMs, double medianMs, double p90Ms, int hitches20, String bound, int effectiveTargetFps
    ) {
        if (!OptimizerConfig.drsEnabled) {
            resetTo100();
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (pendingVerify) {
            pendingVerify = false;
            boolean ok = didDrsStepImprove(pendingBeforeGpuMs, pendingBeforeMedianMs, avgGpuMs, medianMs);
            if (!ok && OptimizerConfig.governorVerifyStepsEnabled) {
                int revertedFrom = activeScalePct;
                activeScalePct = pendingPrevScale;
                hotStreak = 0;
                coolStreak = 0;
                drsParkedUntilMs = nowMs + 30_000L;
                System.out.println(String.format(
                    Locale.ROOT,
                    "[PZViewpointOptimizer][DRS][DoNoHarm] Reverted scale %d%% -> %d%% & parked 30s (gpu=%.2f->%.2f, med=%.2f->%.2f)",
                    revertedFrom, activeScalePct, pendingBeforeGpuMs, avgGpuMs, pendingBeforeMedianMs, medianMs
                ));
                return;
            }
        }

        int effTarget = Math.max(30, effectiveTargetFps);
        boolean locked = irisActive || (OptimizerConfig.drsFrameGenSafe && (frameGenActive || activeUpscalerId != 0));
        DrsInput in = new DrsInput(
            OptimizerConfig.drsEnabled,
            irisActive,
            locked,
            activeScalePct,
            OptimizerConfig.drsMinScalePct,
            effTarget,
            emaFps,
            avgGpuMs,
            hitches20,
            bound,
            hotStreak,
            coolStreak
        );

        int prev = activeScalePct;
        DrsResult res = evaluate(in);
        if ("STEP_DOWN".equals(res.action) && OptimizerConfig.governorVerifyStepsEnabled && nowMs < drsParkedUntilMs) {
            hotStreak = 0;
            coolStreak = 0;
            return;
        }

        activeScalePct = res.scalePct;
        hotStreak = res.hotStreak;
        coolStreak = res.coolStreak;

        if (activeScalePct != prev && !"LOCKED".equals(res.action)) {
            if ("STEP_DOWN".equals(res.action) && OptimizerConfig.governorVerifyStepsEnabled) {
                pendingVerify = true;
                pendingPrevScale = prev;
                pendingBeforeGpuMs = avgGpuMs;
                pendingBeforeMedianMs = medianMs;
            }
            tierSwitches.incrementAndGet();
            System.out.println(String.format(
                Locale.ROOT,
                "[PZViewpointOptimizer][DRS][%s] scale=%d%% -> %d%% (fps=%.1f/%d, gpuMs=%.2f, bound=%s)",
                res.action, prev, activeScalePct, emaFps, effTarget, avgGpuMs, bound
            ));
        }
    }

    private static int snapDownToTier(int scale) {
        for (int t : SCALE_TIERS) {
            if (scale >= t) {
                return t;
            }
        }
        return SCALE_TIERS[SCALE_TIERS.length - 1];
    }

    private static int stepDownTier(int cur, int minScale) {
        for (int i = 0; i < SCALE_TIERS.length - 1; i++) {
            if (SCALE_TIERS[i] == cur) {
                int cand = SCALE_TIERS[i + 1];
                return Math.max(minScale, cand);
            }
        }
        return Math.max(minScale, cur);
    }

    private static int stepUpTier(int cur) {
        for (int i = SCALE_TIERS.length - 1; i > 0; i--) {
            if (SCALE_TIERS[i] == cur) {
                return SCALE_TIERS[i - 1];
            }
        }
        return 100;
    }

    public static String upscalerName(int id) {
        return switch (id) {
            case 1 -> "FSR3";
            case 2 -> "XeSS";
            case 3 -> "DLSS";
            default -> "OFF";
        };
    }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "drs(%d%%,pool=%d,sw=%d,fg=%s,up=%s)",
            activeScalePct,
            DrsTargetPool.cachedTierCount(),
            tierSwitches.get(),
            frameGenActive ? "Y" : "N",
            upscalerName(activeUpscalerId)
        );
    }

    public static String uiStatusLine() {
        if (lastOutputW <= 0 || lastOutputH <= 0) {
            return "Active scale: " + activeScalePct + "% | Upscaler: " + upscalerName(activeUpscalerId) + " | FrameGen: " + (frameGenActive ? "ON" : "OFF");
        }
        return String.format(
            Locale.ROOT,
            "Render %dx%d -> Output %dx%d (%d%%) | Pool=%d | Upscaler=%s | FrameGen=%s",
            lastRenderW, lastRenderH, lastOutputW, lastOutputH, activeScalePct,
            DrsTargetPool.cachedTierCount(), upscalerName(activeUpscalerId), frameGenActive ? "ON" : "OFF"
        );
    }

    private DrsController() {}
}
