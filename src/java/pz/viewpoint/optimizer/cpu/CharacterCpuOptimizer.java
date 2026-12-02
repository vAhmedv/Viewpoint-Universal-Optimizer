package pz.viewpoint.optimizer.cpu;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;

/**
 * Viewpoint 0.1.7-native CPU optimizer for crowded zombies & fast driving:
 * 1) Staggered animation pose reuse (ModelCapture.Pose.LAST) beyond minDist for safe background zombies.
 * 2) Speed- and CPU-adaptive ModelCull.range scaling with smooth lerp and 55-tile floor.
 */
public final class CharacterCpuOptimizer {

    private static volatile boolean refReady = false;
    private static Field fModelCullRange;
    private static Object POSE_PLAYER;
    private static Object POSE_LAST;

    private static long frameCounter = 0L;
    private static long lastSpeedNanos = 0L;
    private static float lastPlayerX = 0.0f;
    private static float lastPlayerY = 0.0f;
    private static boolean hasPlayerPos = false;
    private static float smoothedSpeed = 0.0f;
    private static float appliedCullRange = 80.0f;
    private static float userBaseCullRange = -1.0f;
    private static float lastWrittenCullRange = -1.0f;

    private static final AtomicLong posesThinned = new AtomicLong();

    private static void ensureReflection() {
        if (refReady) {
            return;
        }
        synchronized (CharacterCpuOptimizer.class) {
            if (refReady) {
                return;
            }
            try {
                Class<?> mcCls = Class.forName("viewpoint.models.ModelCull");
                fModelCullRange = mcCls.getDeclaredField("range");
                fModelCullRange.setAccessible(true);
            } catch (Throwable t) {
                System.err.println("[PZViewpointOptimizer][CharCPU] Failed reflecting ModelCull.range: " + t.getMessage());
            }
            try {
                Class<?> poseCls = Class.forName("viewpoint.models.ModelCapture$Pose");
                Object[] constants = poseCls.getEnumConstants();
                if (constants != null) {
                    for (Object c : constants) {
                        String n = ((Enum<?>) c).name();
                        if ("PLAYER".equals(n)) POSE_PLAYER = c;
                        else if ("LAST".equals(n)) POSE_LAST = c;
                    }
                }
            } catch (Throwable t) {
                System.err.println("[PZViewpointOptimizer][CharCPU] Failed reflecting ModelCapture$Pose: " + t.getMessage());
            }
            refReady = true;
        }
    }

    /**
     * Pure deterministic target cull range calculation (tested directly by VerifyAllV4).
     */
    public static float computeTargetCullRange(
        float baseRange,
        float speedTilesPerSec,
        float rcpuScale,
        int mainThrottle,
        boolean speedEnabled
    ) {
        if (baseRange <= 0.0f) {
            return baseRange;
        }
        float speedFactor = 1.0f;
        if (speedEnabled && speedTilesPerSec > 5.5f) {
            float t = Math.min(1.0f, (speedTilesPerSec - 5.5f) / 16.5f);
            speedFactor = 1.0f - (0.42f * t);
        }
        float cpuFactor = 1.0f;
        if (mainThrottle >= 2) {
            cpuFactor = 0.68f;
        } else if (mainThrottle == 1) {
            cpuFactor = 0.82f;
        } else if (rcpuScale < 0.75f) {
            cpuFactor = Math.max(0.72f, 0.72f + (Math.max(0.0f, rcpuScale) / 0.75f) * 0.28f);
        }
        float desired = baseRange * Math.min(speedFactor, cpuFactor);
        float floor = Math.min(baseRange, 55.0f);
        return Math.min(baseRange, Math.max(floor, desired));
    }

    /**
     * Pure deterministic zombie pose thinning predicate (tested directly by VerifyAllV4).
     */
    public static boolean shouldThinPose(
        float dist,
        float minDistBase,
        boolean cpuBusy,
        long frameIdx,
        int idHash
    ) {
        float minDist = Math.max(18.0f, cpuBusy ? (minDistBase - 6.0f) : minDistBase);
        if (dist < minDist) {
            return false;
        }
        int stride = (dist >= minDist + 16.0f) ? (cpuBusy ? 12 : 8) : (cpuBusy ? 6 : 4);
        int bucket = (int) (Math.abs(frameIdx + (idHash & 0xFFL)) % stride);
        return bucket != 0;
    }

    public static synchronized void resetCullRangeTrackingForTest() {
        userBaseCullRange = -1.0f;
        lastWrittenCullRange = -1.0f;
        appliedCullRange = 80.0f;
    }

    /**
     * Pure-testable ratchet-safe ModelCull.range step: captures external baseline edits, applies
     * adaptive narrowing during speed/CPU spikes, and cleanly restores back to userBaseCullRange.
     */
    public static float stepAdaptiveCullRangeValue(
        float currentFieldRange,
        float speedTilesPerSec,
        float rcpuScale,
        int mainThrottle,
        boolean speedEnabled
    ) {
        if (currentFieldRange <= 0.0f) {
            return currentFieldRange;
        }
        if (userBaseCullRange <= 0.0f
            || (lastWrittenCullRange > 0.0f && Math.abs(currentFieldRange - lastWrittenCullRange) > 0.05f)) {
            userBaseCullRange = currentFieldRange;
            appliedCullRange = currentFieldRange;
        }

        boolean idleAndEnabled = !speedEnabled && mainThrottle == 0 && rcpuScale >= 0.75f;
        float target = idleAndEnabled
            ? userBaseCullRange
            : computeTargetCullRange(userBaseCullRange, speedTilesPerSec, rcpuScale, mainThrottle, speedEnabled);

        if (appliedCullRange <= 0.0f || appliedCullRange > userBaseCullRange) {
            appliedCullRange = userBaseCullRange;
        }
        if (idleAndEnabled) {
            appliedCullRange = userBaseCullRange;
        } else {
            appliedCullRange = appliedCullRange + (target - appliedCullRange) * 0.15f;
        }
        if (Math.abs(appliedCullRange - currentFieldRange) >= 0.25f
            || (idleAndEnabled && Math.abs(currentFieldRange - userBaseCullRange) >= 0.05f)) {
            lastWrittenCullRange = appliedCullRange;
            return appliedCullRange;
        }
        return currentFieldRange;
    }

    public static void onCharacterFrameBegin(long simNanos) {
        frameCounter++;
        ensureReflection();
        if (fModelCullRange == null) {
            return;
        }
        try {
            float currentField = fModelCullRange.getFloat(null);
            updatePlayerSpeed(simNanos);
            float nextVal = stepAdaptiveCullRangeValue(
                currentField,
                smoothedSpeed,
                BottleneckGovernor.getRcpuScale(),
                BottleneckGovernor.getMainThrottleLevel(),
                OptimizerConfig.speedCharCullEnabled
            );
            if (Math.abs(nextVal - currentField) >= 0.05f) {
                fModelCullRange.setFloat(null, nextVal);
            }
        } catch (Throwable ignored) {}
    }

    private static void updatePlayerSpeed(long nowNanos) {
        IsoPlayer player = IsoPlayer.hasInstance() ? IsoPlayer.getInstance() : null;
        if (player == null && IsoPlayer.players != null && IsoPlayer.players.length > 0) {
            player = IsoPlayer.players[0];
        }
        if (player == null) {
            hasPlayerPos = false;
            smoothedSpeed = 0.0f;
            return;
        }
        float px = player.getX();
        float py = player.getY();
        long tNow = (nowNanos > 0L) ? nowNanos : System.nanoTime();
        if (!hasPlayerPos || lastSpeedNanos <= 0L) {
            lastPlayerX = px;
            lastPlayerY = py;
            lastSpeedNanos = tNow;
            hasPlayerPos = true;
            return;
        }
        double dt = (tNow - lastSpeedNanos) * 1.0e-9;
        if (dt <= 0.005) {
            return;
        }
        if (dt > 0.25) {
            dt = 0.25;
        }
        float dx = px - lastPlayerX;
        float dy = py - lastPlayerY;
        lastPlayerX = px;
        lastPlayerY = py;
        lastSpeedNanos = tNow;

        float distMoved = (float) Math.sqrt(dx * dx + dy * dy);
        if (distMoved > 15.0f) {
            smoothedSpeed = 0.0f;
            return;
        }
        float instantSpeed = (float) (distMoved / dt);
        smoothedSpeed = smoothedSpeed * 0.80f + instantSpeed * 0.20f;
    }

    public static Object filterPose(Object chrObj, float dist, boolean isSelf, Object vanillaPose) {
        if (!OptimizerConfig.characterPoseThinningEnabled || isSelf || vanillaPose == null) {
            return vanillaPose;
        }
        ensureReflection();
        if (POSE_PLAYER == null || POSE_LAST == null || vanillaPose != POSE_PLAYER) {
            return vanillaPose;
        }
        if (!(chrObj instanceof IsoZombie z)) {
            return vanillaPose;
        }
        if (z.isSeatedInVehicle() || z.isRagdollSimulationActive() || z.isOutlineHighlight(0) || z.isAttacking() || z.hasHitReaction()) {
            return vanillaPose;
        }
        boolean cpuBusy = BottleneckGovernor.getMainThrottleLevel() > 0 || BottleneckGovernor.getRcpuScale() < 0.75f;
        if (shouldThinPose(dist, OptimizerConfig.characterPoseMinDist, cpuBusy, frameCounter, System.identityHashCode(z))) {
            posesThinned.incrementAndGet();
            return POSE_LAST;
        }
        return vanillaPose;
    }

    public static long getPosesThinned() {
        return posesThinned.get();
    }

    public static float getAppliedCullRange() {
        return appliedCullRange;
    }

    private CharacterCpuOptimizer() {}
}
