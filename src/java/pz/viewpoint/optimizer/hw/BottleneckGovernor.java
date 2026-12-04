package pz.viewpoint.optimizer.hw;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Field;
import java.util.Locale;
import pz.viewpoint.optimizer.FrameTimeTelemetry;
import pz.viewpoint.optimizer.FrameTimeTelemetry.GovWindow;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.OptimizerLiveSettings;
import pz.viewpoint.optimizer.cache.UniversalStagingCache;
import pz.viewpoint.optimizer.gpu.DrsController;
import pz.viewpoint.optimizer.gpu.DrsTargetPool;
import viewpoint.core.View;
import viewpoint.game.FrameCaps;
import viewpoint.platform.LiveSettings;
import viewpoint.platform.Pool;
import zombie.core.PerformanceSettings;

/**
 * Bottleneck-Aware Closed-Loop Governor & Live-Delta Shenandoah Memory Watchdog.
 * Independently mitigates VRAM, GPU, RCPU (draw-call), and MAIN-thread bottlenecks with
 * asymmetric hysteresis (fast down-step, 3-clean-window patient ramp-up) + per-frame smooth
 * uniform lerping + combat/driving GC stutter deferral.
 */
public final class BottleneckGovernor {

    private static final long MIB = 1048576L;
    private static final long MIN_WATCHDOG_COOLDOWN_MS = 25_000L;
    private static final long MAX_WATCHDOG_COOLDOWN_MS = 120_000L;
    private static final long MAX_INEFFECTIVE_WATCHDOG_COOLDOWN_MS = 600_000L;
    private static final long MAX_GC_DEFERRAL_MS = 15_000L;

    public static final class GovernorInput {
        public final double emaFps;
        public final double p99Ms;
        public final int hitches20;
        public final String bound; // GPU, RCPU, MAIN, BALANCED
        public final int targetFps;
        public final int vramFreeMiB;
        public final int vramFloorMiB;
        public final int vramEvictionDelta;
        public final boolean vramProtection;
        public final float curGpuScale;
        public final float curRcpuScale;
        public final int curMainThrottle;
        public final int curCleanStreak;
        public final boolean curVramEmergency;

        public GovernorInput(
            double emaFps, double p99Ms, int hitches20, String bound, int targetFps,
            int vramFreeMiB, int vramFloorMiB, int vramEvictionDelta, boolean vramProtection,
            float curGpuScale, float curRcpuScale, int curMainThrottle,
            int curCleanStreak, boolean curVramEmergency
        ) {
            this.emaFps = emaFps;
            this.p99Ms = p99Ms;
            this.hitches20 = hitches20;
            this.bound = bound;
            this.targetFps = targetFps;
            this.vramFreeMiB = vramFreeMiB;
            this.vramFloorMiB = vramFloorMiB;
            this.vramEvictionDelta = vramEvictionDelta;
            this.vramProtection = vramProtection;
            this.curGpuScale = curGpuScale;
            this.curRcpuScale = curRcpuScale;
            this.curMainThrottle = curMainThrottle;
            this.curCleanStreak = curCleanStreak;
            this.curVramEmergency = curVramEmergency;
        }
    }

    public static final class StepResult {
        public final float gpuScale;
        public final float rcpuScale;
        public final int mainThrottle;
        public final int cleanStreak;
        public final boolean vramEmergency;
        public final String ladder; // NONE, VRAM, GPU, RCPU, MAIN, BALANCED, RECOVER

        StepResult(float gpuScale, float rcpuScale, int mainThrottle, int cleanStreak, boolean vramEmergency, String ladder) {
            this.gpuScale = gpuScale;
            this.rcpuScale = rcpuScale;
            this.mainThrottle = mainThrottle;
            this.cleanStreak = cleanStreak;
            this.vramEmergency = vramEmergency;
            this.ladder = ladder;
        }
    }

    private static volatile float gpuScale = 1.0f;
    private static volatile float rcpuScale = 1.0f;
    private static volatile int mainThrottleLevel = 0;
    private static volatile boolean vramEmergency = false;
    private static volatile int cleanStreak = 0;
    private static volatile int lowGpuStreak = 0;
    private static volatile String activeLadder = "NONE";
    private static volatile double emaFps = 60.0;

    // Extended opt-in grass/corpse saving
    private static int savedGrassIdx = -1;
    private static float savedCorpseMost = -1f;
    private static int savedPresetIdx = -1;
    private static boolean extendedEngaged = false;

    // Watchdog state
    private static volatile long lastWatchdogGcMs = 0L;
    private static volatile int watchdogGcCount = 0;
    private static volatile int watchdogDeferredCount = 0;
    private static volatile long firstDeferralMs = 0L;
    private static volatile long postGcLiveHeapMiB = 0L;
    private static volatile long currentWatchdogCooldownMs = MIN_WATCHDOG_COOLDOWN_MS;
    private static volatile int consecutiveLowReclaimGcs = 0;
    private static volatile long lastPoolCapBytes = -1L;
    private static int lastVideoEvictionCount = -1;

    // VideoMemory cached reflection (zero GL calls!)
    private static boolean vmChecked = false;
    private static Field fVmAvail, fVmFreeKib, fVmCount;

    // Do-No-Harm safeguards & CPU streaming baseline
    private static volatile long worldEnteredMs = 0L;
    private static final long PARK_FIRST_MS = 30_000L;
    private static final long PARK_EXTENDED_MS = 120_000L;
    private static final long[] parkedUntilMs = new long[4]; // 0=GPU, 1=RCPU, 2=MAIN, 3=BALANCED
    private static final int[] consecFails = new int[4];
    private static PendingEval pendingEval = null;

    private static boolean streamingThrottled = false;
    private static float savedBuildMax = -1f;
    private static float savedBuildBudget = -1f;
    private static float savedCookingMax = -1f;
    private static float savedFarBudget = -1f;
    private static float savedFarJobs = -1f;

    private static final class PendingEval {
        final String ladder;
        final float prevGpuScale;
        final float prevRcpuScale;
        final int prevMainThrottle;
        final double beforeMedianMs;
        final double beforeP90Ms;

        PendingEval(
            String ladder, float prevGpuScale, float prevRcpuScale, int prevMainThrottle,
            double beforeMedianMs, double beforeP90Ms
        ) {
            this.ladder = ladder;
            this.prevGpuScale = prevGpuScale;
            this.prevRcpuScale = prevRcpuScale;
            this.prevMainThrottle = prevMainThrottle;
            this.beforeMedianMs = beforeMedianMs;
            this.beforeP90Ms = beforeP90Ms;
        }
    }

    public static synchronized void onWorldEntered() {
        worldEnteredMs = System.currentTimeMillis();
        clearDoNoHarmState();
    }

    public static synchronized void clearDoNoHarmState() {
        pendingEval = null;
        for (int i = 0; i < 4; i++) {
            parkedUntilMs[i] = 0L;
            consecFails[i] = 0;
        }
    }

    public static void setWorldEnteredMsForTest(long tsMs) {
        worldEnteredMs = tsMs;
    }

    public static void resetToProfileBaseline() {
        gpuScale = 1.0f;
        rcpuScale = 1.0f;
        mainThrottleLevel = 0;
        vramEmergency = false;
        cleanStreak = 0;
        lowGpuStreak = 0;
        activeLadder = "NONE";
        clearDoNoHarmState();
        restoreExtendedIfNeeded();
        applyMainStreamingThrottle(0);
    }

    public static synchronized void restoreMainStreamingIfDisabled() {
        if (!OptimizerConfig.cpuStreamingGovernorEnabled) {
            mainThrottleLevel = 0;
            applyMainStreamingThrottle(0);
        }
    }

    public static int computeEffectiveTargetFps(int userTargetFps, int displayHz, int gameLockFps) {
        int cap = Math.max(30, userTargetFps);
        if (displayHz >= 30 && displayHz <= 360) {
            cap = Math.min(cap, displayHz);
        }
        if (gameLockFps >= 30 && gameLockFps <= 360) {
            cap = Math.min(cap, gameLockFps);
        }
        return Math.max(30, cap);
    }

    public static int resolveEffectiveTargetFps() {
        int hz = 0;
        int lock = 0;
        boolean vpUncappedKnown = false;
        try { hz = FrameCaps.refreshRate(); } catch (Throwable ignored) {}
        try {
            int fc = FrameCaps.gameCap();
            if (fc > 0) {
                lock = fc;
            } else {
                // Viewpoint explicitly manages game cap via viewpoint-frame-caps.properties (0 = uncapped).
                // Do not let stale PerformanceSettings default (e.g. 30) clamp Governor/DRS when Viewpoint is uncapped.
                vpUncappedKnown = true;
            }
        } catch (Throwable ignored) {}
        if (!vpUncappedKnown && lock <= 0) {
            try {
                boolean uncapped = PerformanceSettings.instance != null && PerformanceSettings.instance.isFramerateUncapped();
                if (!uncapped) {
                    int pf = PerformanceSettings.getLockFPS();
                    if (pf > 0) lock = pf;
                }
            } catch (Throwable ignored) {}
        }
        return computeEffectiveTargetFps(OptimizerConfig.targetFps, hz, lock);
    }

    public static boolean isDecisionWindowAllowed(boolean viewEnabled, long nowMs, long enteredMs) {
        if (!viewEnabled) {
            return false;
        }
        return enteredMs <= 0L || (nowMs - enteredMs) >= 3_000L;
    }

    public static boolean didStepImprove(
        double beforeMedianMs, double beforeP90Ms, double afterMedianMs, double afterP90Ms
    ) {
        boolean medGain = beforeMedianMs > 0.01 && afterMedianMs > 0.01 && afterMedianMs <= beforeMedianMs * 0.95;
        boolean p90Gain = beforeP90Ms > 0.01 && afterP90Ms > 0.01 && afterP90Ms <= beforeP90Ms * 0.90;
        return medGain || p90Gain;
    }

    private static int ladderIndex(String ladder) {
        if ("GPU".equals(ladder)) return 0;
        if ("RCPU".equals(ladder)) return 1;
        if ("MAIN".equals(ladder)) return 2;
        if ("BALANCED".equals(ladder)) return 3;
        return -1;
    }

    private static boolean isLadderParked(String ladder, long nowMs) {
        int idx = ladderIndex(ladder);
        if (idx < 0) return false;
        if (nowMs < parkedUntilMs[idx]) return true;
        return idx == 3 && nowMs < parkedUntilMs[0] && nowMs < parkedUntilMs[1];
    }

    public static synchronized void recordPendingForTest(
        String ladder, float prevG, float prevR, int prevM, double beforeMedMs, double beforeP90Ms
    ) {
        pendingEval = new PendingEval(ladder, prevG, prevR, prevM, beforeMedMs, beforeP90Ms);
    }

    public static synchronized boolean verifyPendingStep(double afterMedMs, double afterP90Ms, long nowMs) {
        if (pendingEval == null) {
            return false;
        }
        PendingEval eval = pendingEval;
        pendingEval = null;
        int idx = ladderIndex(eval.ladder);
        if (didStepImprove(eval.beforeMedianMs, eval.beforeP90Ms, afterMedMs, afterP90Ms)) {
            if (idx >= 0) {
                consecFails[idx] = 0;
            }
            return false;
        }

        // Revert unproductive step immediately
        gpuScale = eval.prevGpuScale;
        rcpuScale = eval.prevRcpuScale;
        mainThrottleLevel = eval.prevMainThrottle;
        applyTargetLevers("REVERT");
        applyMainStreamingThrottle(mainThrottleLevel);

        if (idx >= 0) {
            consecFails[idx]++;
            long parkMs = (consecFails[idx] >= 2) ? PARK_EXTENDED_MS : PARK_FIRST_MS;
            parkedUntilMs[idx] = nowMs + parkMs;
            if (consecFails[idx] >= 2) {
                System.out.println("[Governor] Reverted & parked " + eval.ladder + " (no median/p90 gain; bottleneck outside Viewpoint)");
            } else {
                System.out.println(String.format(
                    Locale.ROOT,
                    "[PZViewpointOptimizer][Governor][DoNoHarm] Reverted %s & parked 30s (med %.2f->%.2f, p90 %.2f->%.2f)",
                    eval.ladder, eval.beforeMedianMs, afterMedMs, eval.beforeP90Ms, afterP90Ms
                ));
            }
        }
        return true;
    }

    public static synchronized boolean isLadderParkedNow(String ladder, long nowMs) {
        return isLadderParked(ladder, nowMs);
    }

    public static boolean isVramEmergency() {
        return vramEmergency;
    }

    public static int getMainThrottleLevel() {
        return mainThrottleLevel;
    }

    /**
     * Pure deterministic governor decision function (tested directly by VerifyAllV3).
     */
    public static StepResult evaluateTick(GovernorInput in) {
        double targetFps = Math.max(30.0, in.targetFps);
        double targetFrameMs = 1000.0 / targetFps;

        float g = in.curGpuScale;
        float r = in.curRcpuScale;
        int m = in.curMainThrottle;
        int streak = in.curCleanStreak;
        boolean vEmerg = in.curVramEmergency;

        boolean vramTriggered = in.vramProtection
            && ((in.vramFreeMiB > 0 && in.vramFreeMiB < in.vramFloorMiB) || in.vramEvictionDelta > 0);
        if (vramTriggered) {
            vEmerg = true;
            g = Math.max(0.0f, g - 0.15f);
            r = Math.max(0.0f, r - 0.10f);
            streak = 0;
            return new StepResult(g, r, m, streak, true, "VRAM");
        }
        if (vEmerg && (in.vramFreeMiB <= 0 || in.vramFreeMiB > in.vramFloorMiB + 300)) {
            vEmerg = false;
        }

        boolean belowFps = in.emaFps < targetFps * 0.95;
        boolean highP99 = in.p99Ms > targetFrameMs * 1.45;
        if (belowFps || highP99) {
            streak = 0;
            boolean severe = in.emaFps < targetFps * 0.72 || in.p99Ms > targetFrameMs * 1.90;
            float gStep = severe ? 0.22f : 0.12f;
            float rStep = severe ? 0.22f : 0.15f;
            String b = (in.bound != null) ? in.bound : "BALANCED";

            if ("GPU".equals(b)) {
                g = Math.max(0.0f, g - gStep);
                return new StepResult(g, r, m, streak, vEmerg, "GPU");
            } else if ("RCPU".equals(b)) {
                r = Math.max(0.0f, r - rStep);
                // RCPU keeps LOD0 higher and targets draw-call levers (subpixel, shadow caster dist/size, ring)
                return new StepResult(g, r, m, streak, vEmerg, "RCPU");
            } else if ("MAIN".equals(b)) {
                m = Math.min(2, m + 1);
                return new StepResult(g, r, m, streak, vEmerg, "MAIN");
            } else {
                g = Math.max(0.0f, g - gStep * 0.7f);
                r = Math.max(0.0f, r - rStep * 0.7f);
                return new StepResult(g, r, m, streak, vEmerg, "BALANCED");
            }
        }

        // Recovery path with strict 3-clean-window hysteresis (prevents visual pumping/oscillation)
        if (in.emaFps > targetFps * 1.12 && in.hitches20 == 0 && !vEmerg) {
            streak++;
            if (streak >= 3) {
                streak = 0;
                boolean changed = false;
                if (g < 1.0f) { g = Math.min(1.0f, g + 0.08f); changed = true; }
                if (r < 1.0f) { r = Math.min(1.0f, r + 0.08f); changed = true; }
                if (m > 0)    { m = Math.max(0, m - 1); changed = true; }
                return new StepResult(g, r, m, streak, vEmerg, changed ? "RECOVER" : "NONE");
            }
        } else {
            streak = 0;
        }
        return new StepResult(g, r, m, streak, vEmerg, "NONE");
    }

    /**
     * Called every ~2s from Lua OnTick with PZ getAverageFPS().
     */
    public static synchronized void onFpsSample(float luaFps) {
        pz.viewpoint.optimizer.UniversalHooks.markLuaGovernorTick();
        onFpsSampleInternal(luaFps, true);
    }

    /**
     * Core 2s Governor + DRS tick, callable either from Lua OnTick or the Java-native fallback.
     */
    public static synchronized void onFpsSampleInternal(float luaFps, boolean fromLua) {
        OptimizerLiveSettings.syncFromUi();
        GovWindow win = FrameTimeTelemetry.drainGovernorWindow(luaFps);
        double sampleFps = Double.isFinite(win.avgFps) && win.avgFps >= 5.0 && win.avgFps <= 500.0 ? win.avgFps : luaFps;
        if (Double.isFinite(sampleFps) && sampleFps >= 5.0 && sampleFps <= 500.0) {
            emaFps = (emaFps * 0.55) + (sampleFps * 0.45);
        }

        boolean vpOn = false;
        try { vpOn = View.enabled; } catch (Throwable ignored) {}
        long nowMs = System.currentTimeMillis();
        if (!isDecisionWindowAllowed(vpOn, nowMs, worldEnteredMs)) {
            return;
        }

        int effTargetFps = resolveEffectiveTargetFps();
        if (Double.isFinite(sampleFps) && sampleFps >= 5.0 && sampleFps <= 500.0) {
            DrsController.onWindowSample(emaFps, win.avgGpuMs, win.medianMs, win.p90Ms, win.hitches20, win.bound, effTargetFps);
        }
        if (!OptimizerConfig.dynamicFpsGovernorEnabled) {
            return;
        }
        if (!Double.isFinite(sampleFps) || sampleFps < 5.0 || sampleFps > 500.0) {
            return;
        }

        if (OptimizerConfig.governorVerifyStepsEnabled && verifyPendingStep(win.medianMs, win.p90Ms, nowMs)) {
            return;
        }

        int[] vramInfo = readCachedVramStats();
        int freeMiB = vramInfo[0];
        int evictDelta = vramInfo[1];

        GovernorInput in = new GovernorInput(
            emaFps, win.p99Ms, win.hitches20, win.bound, effTargetFps,
            freeMiB, OptimizerConfig.vramFreeFloorMiB, evictDelta, OptimizerConfig.vramProtectionEnabled,
            gpuScale, rcpuScale, mainThrottleLevel, cleanStreak, vramEmergency
        );

        float prevG = gpuScale, prevR = rcpuScale;
        int prevM = mainThrottleLevel;

        StepResult res = evaluateTick(in);
        boolean isCutLadder = "GPU".equals(res.ladder) || "RCPU".equals(res.ladder)
            || "MAIN".equals(res.ladder) || "BALANCED".equals(res.ladder);
        if (OptimizerConfig.governorVerifyStepsEnabled && isCutLadder && isLadderParked(res.ladder, nowMs)) {
            cleanStreak = 0;
            return;
        }

        gpuScale = res.gpuScale;
        rcpuScale = res.rcpuScale;
        mainThrottleLevel = res.mainThrottle;
        cleanStreak = res.cleanStreak;
        vramEmergency = res.vramEmergency;
        if (vramEmergency) {
            DrsTargetPool.requestEvictInactiveTiers();
        }
        if (!"NONE".equals(res.ladder)) {
            activeLadder = res.ladder;
        }

        boolean changed = Math.abs(gpuScale - prevG) >= 0.01f
            || Math.abs(rcpuScale - prevR) >= 0.01f
            || mainThrottleLevel != prevM
            || vramEmergency;

        if (changed) {
            if (OptimizerConfig.governorVerifyStepsEnabled && isCutLadder
                && (gpuScale < prevG - 0.005f || rcpuScale < prevR - 0.005f || mainThrottleLevel > prevM)) {
                pendingEval = new PendingEval(res.ladder, prevG, prevR, prevM, win.medianMs, win.p90Ms);
            }
            applyTargetLevers(res.ladder);
            if ("MAIN".equals(res.ladder) || (mainThrottleLevel != prevM)) {
                applyMainStreamingThrottle(mainThrottleLevel);
            }
            System.out.println(String.format(
                Locale.ROOT,
                "[PZViewpointOptimizer][Governor][%s] fps=%.1f/%d(med=%.1f,p90=%.1f,p99=%.1f,h20=%d) bound=%s -> gpu=%.2f rcpu=%.2f main=%d vEmerg=%s | tLOD=%.1f/%.1f shDist=%.1f ring=%d",
                res.ladder, emaFps, effTargetFps, win.medianMs, win.p90Ms, win.p99Ms, win.hitches20, win.bound,
                gpuScale, rcpuScale, mainThrottleLevel, vramEmergency,
                OptimizerConfig.targetLod0Distance, OptimizerConfig.targetLod1Distance,
                OptimizerConfig.targetShadowMaxDistance, OptimizerConfig.minPackRing
            ));
        }

        // Extended Opt-In Governor Mode (never touches Viewpoint quality sliders unless user opted in)
        if (OptimizerConfig.extendedGovernorEnabled && gpuScale <= 0.05f && "GPU".equals(res.ladder)) {
            if (++lowGpuStreak >= 2 && !extendedEngaged) {
                engageExtendedAssist();
            }
        } else if (gpuScale >= 0.65f && extendedEngaged) {
            lowGpuStreak = 0;
            restoreExtendedIfNeeded();
        } else {
            lowGpuStreak = 0;
        }
    }

    private static void applyTargetLevers(String ladder) {
        // GPU affects pixel/detail distances & shadows; RCPU spares close LOD0 and hits draw-calls aggressively
        float lod0Factor = Math.min(gpuScale, 0.70f + 0.30f * rcpuScale);
        float lod1Factor = Math.min(gpuScale, 0.35f + 0.65f * rcpuScale);
        float drawCallFactor = Math.min(gpuScale, rcpuScale);

        if (OptimizerConfig.lockLodDistances) {
            OptimizerConfig.targetLod0Distance = OptimizerConfig.baseLod0Distance;
            OptimizerConfig.targetLod1Distance = OptimizerConfig.baseLod1Distance;
        } else {
            OptimizerConfig.targetLod0Distance = lerp(OptimizerConfig.minLod0Distance, OptimizerConfig.baseLod0Distance, lod0Factor);
            OptimizerConfig.targetLod1Distance = lerp(OptimizerConfig.minLod1Distance, OptimizerConfig.baseLod1Distance, lod1Factor);
        }
        OptimizerConfig.targetShadowMaxDistance = lerp(OptimizerConfig.minShadowMaxDistance, OptimizerConfig.baseShadowMaxDistance, drawCallFactor);
        OptimizerConfig.targetShadowMinPropSize = lerp(OptimizerConfig.maxShadowMinPropSize, OptimizerConfig.baseShadowMinPropSize, drawCallFactor);
        OptimizerConfig.targetSubPixelCullRatio = lerp(OptimizerConfig.maxSubPixelCullRatio, OptimizerConfig.baseSubPixelCullRatio, drawCallFactor);

        if (vramEmergency || rcpuScale <= 0.35f || gpuScale <= 0.25f) {
            OptimizerConfig.minPackRing = Math.max(2, OptimizerConfig.baseMinPackRing - 1);
        } else if (rcpuScale >= 0.65f && gpuScale >= 0.60f && !vramEmergency) {
            OptimizerConfig.minPackRing = OptimizerConfig.baseMinPackRing;
        }
    }

    /**
     * Smoothly glides active uniform values towards target values (prevents visual popping).
     */
    public static void stepSmoothUniforms() {
        final float a = 0.08f;
        OptimizerConfig.lod0Distance = lerp(OptimizerConfig.lod0Distance, OptimizerConfig.targetLod0Distance, a);
        OptimizerConfig.lod1Distance = lerp(OptimizerConfig.lod1Distance, OptimizerConfig.targetLod1Distance, a);
        OptimizerConfig.lodDistance = OptimizerConfig.lod1Distance;
        OptimizerConfig.shadowMaxDistance = lerp(OptimizerConfig.shadowMaxDistance, OptimizerConfig.targetShadowMaxDistance, a);
        OptimizerConfig.shadowMinPropSize = lerp(OptimizerConfig.shadowMinPropSize, OptimizerConfig.targetShadowMinPropSize, a);
        OptimizerConfig.subPixelCullRatio = lerp(OptimizerConfig.subPixelCullRatio, OptimizerConfig.targetSubPixelCullRatio, a);
    }

    private static Object findLiveSetting(String key) {
        try {
            var m = LiveSettings.class.getDeclaredMethod("find", String.class);
            m.setAccessible(true);
            return m.invoke(null, key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void applyMainStreamingThrottle(int level) {
        try {
            if (!OptimizerConfig.cpuStreamingGovernorEnabled || level <= 0) {
                if (!streamingThrottled) return;
                streamingThrottled = false;
                setNumberIfSaved("chunks.buildMaxMs", savedBuildMax);
                setNumberIfSaved("chunks.buildBudgetMs", savedBuildBudget);
                setNumberIfSaved("chunks.cookingMax", savedCookingMax);
                setNumberIfSaved("far.budgetMs", savedFarBudget);
                setNumberIfSaved("far.cellJobs", savedFarJobs);
                savedBuildMax = savedBuildBudget = savedCookingMax = savedFarBudget = savedFarJobs = -1f;
                return;
            }
            if (!streamingThrottled) {
                savedBuildMax = getNumberOrNeg("chunks.buildMaxMs");
                savedBuildBudget = getNumberOrNeg("chunks.buildBudgetMs");
                savedCookingMax = getNumberOrNeg("chunks.cookingMax");
                savedFarBudget = getNumberOrNeg("far.budgetMs");
                savedFarJobs = getNumberOrNeg("far.cellJobs");
                streamingThrottled = true;
            }
            if (level == 1) {
                if (savedBuildMax > 0f) setNumberClamped("chunks.buildMaxMs", Math.max(3.5f, savedBuildMax * 0.60f));
                if (savedBuildBudget > 0f) setNumberClamped("chunks.buildBudgetMs", Math.max(1.5f, savedBuildBudget * 0.70f));
                if (savedCookingMax > 0f) setNumberClamped("chunks.cookingMax", savedCookingMax);
                if (savedFarBudget > 0f) setNumberClamped("far.budgetMs", Math.max(0.50f, savedFarBudget * 0.60f));
                if (savedFarJobs > 0f) setNumberClamped("far.cellJobs", savedFarJobs);
            } else {
                if (savedBuildMax > 0f) setNumberClamped("chunks.buildMaxMs", Math.max(2.0f, savedBuildMax * 0.40f));
                if (savedBuildBudget > 0f) setNumberClamped("chunks.buildBudgetMs", Math.max(1.0f, savedBuildBudget * 0.50f));
                if (savedCookingMax > 0f) setNumberClamped("chunks.cookingMax", Math.max(48.0f, savedCookingMax * 0.40f));
                if (savedFarBudget > 0f) setNumberClamped("far.budgetMs", Math.max(0.25f, savedFarBudget * 0.35f));
                if (savedFarJobs > 0f) setNumberClamped("far.cellJobs", Math.max(1.0f, savedFarJobs * 0.50f));
            }
        } catch (Throwable ignored) {}
    }

    private static float getNumberOrNeg(String key) {
        return (findLiveSetting(key) instanceof LiveSettings.Number n) ? n.get() : -1f;
    }

    private static void setNumberIfSaved(String key, float val) {
        if (val > 0f && findLiveSetting(key) instanceof LiveSettings.Number n) {
            n.set(val);
        }
    }

    private static void setNumberClamped(String key, float val) {
        if (findLiveSetting(key) instanceof LiveSettings.Number n) {
            n.set(val);
        }
    }

    private static void engageExtendedAssist() {
        try {
            if (findLiveSetting("graphics.preset") instanceof LiveSettings.Choice pc) {
                savedPresetIdx = pc.get();
            }
            if (findLiveSetting("grass.quality") instanceof LiveSettings.Choice gc) {
                savedGrassIdx = gc.get();
                if (savedGrassIdx > 1) gc.set(1); // Medium
            }
            if (findLiveSetting("corpses.most") instanceof LiveSettings.Number cn) {
                savedCorpseMost = cn.get();
                if (savedCorpseMost > 128f) cn.set(128f);
            }
            extendedEngaged = true;
            System.out.println("[PZViewpointOptimizer][Governor] Extended assist engaged (temporary Medium grass / 128 corpses)");
        } catch (Throwable ignored) {}
    }

    private static void restoreExtendedIfNeeded() {
        if (!extendedEngaged) return;
        extendedEngaged = false;
        try {
            if (savedGrassIdx >= 0 && findLiveSetting("grass.quality") instanceof LiveSettings.Choice gc) {
                gc.set(savedGrassIdx);
            }
            if (savedCorpseMost >= 0f && findLiveSetting("corpses.most") instanceof LiveSettings.Number cn) {
                cn.set(savedCorpseMost);
            }
            if (savedPresetIdx >= 0 && savedPresetIdx != 5 && findLiveSetting("graphics.preset") instanceof LiveSettings.Choice pc) {
                pc.set(savedPresetIdx);
            }
            savedGrassIdx = -1;
            savedCorpseMost = -1f;
            savedPresetIdx = -1;
        } catch (Throwable ignored) {}
    }

    public static int computeNextLowReclaimStreak(long reclaimedMiB, int prevStreak) {
        if (reclaimedMiB >= 256L) {
            return 0;
        }
        if (reclaimedMiB < 128L) {
            return Math.min(10, Math.max(0, prevStreak) + 1);
        }
        return Math.max(0, prevStreak);
    }

    public static boolean shouldAllowWatchdogGcNow(
        int lowReclaimStreak, boolean poolShrunk, long freePhysMiB, long liveDeltaMiB, long deltaThresholdMiB
    ) {
        if (lowReclaimStreak < 2) {
            return true;
        }
        boolean criticalPhysRam = freePhysMiB > 0L && freePhysMiB < 512L;
        boolean severeLiveDelta = liveDeltaMiB >= Math.max(1536L, Math.round(deltaThresholdMiB * 1.5));
        return poolShrunk || criticalPhysRam || severeLiveDelta;
    }

    public static void onGcCompleted(String reason, long beforeCommitMiB, long afterCommitMiB, long afterUsedMiB) {
        postGcLiveHeapMiB = Math.max(256L, afterUsedMiB);
        if ("PostWorldLoad".equals(reason)) {
            AdaptiveSoftHeap.onWorldLoadGcDone(postGcLiveHeapMiB);
        }
        firstDeferralMs = 0L;
        if (reason != null && reason.startsWith("Watchdog")) {
            long reclaimed = beforeCommitMiB - afterCommitMiB;
            int nextStreak = computeNextLowReclaimStreak(reclaimed, consecutiveLowReclaimGcs);
            consecutiveLowReclaimGcs = nextStreak;
            if (reclaimed >= 512L) {
                currentWatchdogCooldownMs = MIN_WATCHDOG_COOLDOWN_MS;
            } else if (nextStreak >= 2) {
                currentWatchdogCooldownMs = MAX_INEFFECTIVE_WATCHDOG_COOLDOWN_MS;
            } else {
                currentWatchdogCooldownMs = Math.min(MAX_WATCHDOG_COOLDOWN_MS, currentWatchdogCooldownMs * 2L);
            }
        }
    }

    /**
     * Pure testable decision check for Combat/Driving GC Stutter Deferral.
     */
    public static boolean shouldDeferWatchdogGc(
        boolean combatDeferralEnabled, boolean lowPhysRam, boolean poolShrunk,
        boolean recentStutterActive, long firstDeferElapsedMs
    ) {
        if (!combatDeferralEnabled || lowPhysRam || poolShrunk) {
            return false;
        }
        return recentStutterActive && firstDeferElapsedMs < MAX_GC_DEFERRAL_MS;
    }

    public static void checkRamPressure() {
        OptimizerLiveSettings.syncFromUi();
        if (!OptimizerConfig.ramWatchdogEnabled) {
            return;
        }
        try {
            MemoryUsage hu = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long usedMiB = hu.getUsed() / MIB;
            long committedMiB = hu.getCommitted() / MIB;
            long deadMiB = Math.max(0L, committedMiB - usedMiB);

            if (postGcLiveHeapMiB == 0L || usedMiB < postGcLiveHeapMiB) {
                postGcLiveHeapMiB = Math.max(256L, usedMiB);
            }

            long freePhysMiB = -1L;
            try {
                com.sun.management.OperatingSystemMXBean osBean =
                    (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
                freePhysMiB = osBean.getFreeMemorySize() / MIB;
            } catch (Throwable ignored) {}

            AdaptiveSoftHeap.onPeriodicCheck(usedMiB, committedMiB, postGcLiveHeapMiB, freePhysMiB);

            long curPoolCap = Pool.SHELL.cap() + Pool.FLOORS.cap();
            boolean poolShrunk = lastPoolCapBytes > 0L && (lastPoolCapBytes - curPoolCap) >= (64L << 20);
            lastPoolCapBytes = curPoolCap;

            long now = System.currentTimeMillis();
            long cooldown = poolShrunk ? 5_000L : currentWatchdogCooldownMs;
            if (now - lastWatchdogGcMs < cooldown) {
                return;
            }

            long liveDeltaMiB = Math.max(0L, usedMiB - postGcLiveHeapMiB);
            boolean overDeadHeap = committedMiB >= OptimizerConfig.watchdogHeapThresholdMiB && deadMiB >= 1024L;
            boolean overLiveDelta = committedMiB >= OptimizerConfig.watchdogHeapThresholdMiB && liveDeltaMiB >= OptimizerConfig.watchdogDeltaMiB;
            boolean lowPhysRam = freePhysMiB > 0L && freePhysMiB < OptimizerConfig.watchdogFreePhysFloorMiB && (deadMiB >= 512L || liveDeltaMiB >= 1024L);
            if (lowPhysRam) {
                DrsTargetPool.requestEvictInactiveTiers();
                UniversalStagingCache.sweepExpiredAggressive(System.nanoTime());
            }
            boolean shrinkTrigger = poolShrunk && committedMiB >= 3000L;

            if (overDeadHeap || overLiveDelta || lowPhysRam || shrinkTrigger) {
                if (!shouldAllowWatchdogGcNow(
                    consecutiveLowReclaimGcs, shrinkTrigger, freePhysMiB, liveDeltaMiB, OptimizerConfig.watchdogDeltaMiB
                )) {
                    firstDeferralMs = 0L;
                    return;
                }
                if (firstDeferralMs == 0L) {
                    firstDeferralMs = now;
                }
                if (shouldDeferWatchdogGc(
                    OptimizerConfig.combatGcDeferralEnabled, lowPhysRam, shrinkTrigger,
                    FrameTimeTelemetry.isRecentStutterActive(), now - firstDeferralMs
                )) {
                    watchdogDeferredCount++;
                    return;
                }

                lastWatchdogGcMs = now;
                firstDeferralMs = 0L;
                if (poolShrunk) {
                    currentWatchdogCooldownMs = MIN_WATCHDOG_COOLDOWN_MS;
                }
                watchdogGcCount++;
                String cause = shrinkTrigger ? "poolShrink"
                    : lowPhysRam ? "lowPhys"
                    : overLiveDelta ? "liveDelta"
                    : "dead";
                System.out.println(String.format(
                    "[PZViewpointOptimizer][Watchdog] RAM pressure [%s] (%s): heap=%d/%dM (dead=%dM, liveBase=%dM, delta=+%dM), freePhys=%dM -> triggering Shenandoah uncommit",
                    cause, OptimizerConfig.getShortProfileName(), usedMiB, committedMiB, deadMiB,
                    postGcLiveHeapMiB, liveDeltaMiB, freePhysMiB
                ));
                OptimizerConfig.triggerUncommitGcAsync("Watchdog" + watchdogGcCount);
            } else {
                firstDeferralMs = 0L;
            }
        } catch (Throwable ignored) {}
    }

    private static int[] readCachedVramStats() {
        try {
            if (!vmChecked) {
                vmChecked = true;
                Class<?> vidCls = Class.forName("viewpoint.platform.VideoMemory");
                fVmAvail = vidCls.getDeclaredField("available");
                fVmAvail.setAccessible(true);
                fVmFreeKib = vidCls.getDeclaredField("freeKib");
                fVmFreeKib.setAccessible(true);
                fVmCount = vidCls.getDeclaredField("count");
                fVmCount.setAccessible(true);
            }
            if (fVmAvail != null && Boolean.TRUE.equals(fVmAvail.get(null))) {
                int freeMiB = fVmFreeKib.getInt(null) / 1024;
                int evCount = fVmCount.getInt(null);
                int delta = (lastVideoEvictionCount >= 0 && evCount > lastVideoEvictionCount)
                    ? (evCount - lastVideoEvictionCount) : 0;
                lastVideoEvictionCount = evCount;
                return new int[] { freeMiB, delta };
            }
        } catch (Throwable ignored) {}
        return new int[] { 0, 0 };
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    public static float getGpuScale() { return gpuScale; }
    public static float getRcpuScale() { return rcpuScale; }
    public static double getEmaFps() { return emaFps; }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "prof=%s gov(g=%.2f,r=%.2f,m=%d,v=%s,lad=%s,fps=%.0f,lod=%.0f/%.0f,ring=%d) wdGc=%d(def=%d,base=%dM)",
            OptimizerConfig.getShortProfileName(),
            gpuScale, rcpuScale, mainThrottleLevel, vramEmergency ? "Y" : "N", activeLadder,
            emaFps,
            OptimizerConfig.lod0Distance, OptimizerConfig.lod1Distance, OptimizerConfig.minPackRing,
            watchdogGcCount, watchdogDeferredCount, postGcLiveHeapMiB
        );
    }

    private BottleneckGovernor() {}
}
