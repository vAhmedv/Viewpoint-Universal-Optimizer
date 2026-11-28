package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import viewpoint.render.FrameContext;
import viewpoint.render.ModelDraws;

/**
 * Far & micro-prop outline culling for Viewpoint's ModelPass.outlines pass.
 * Suppresses silhouette FBO clears/draws/Gaussian blurs for distant small props and
 * non-targeted background models while always preserving close objects, SELF (player),
 * and TARGET (hovered/aimed zombie or interactable) outlines. Restores ModelDraws
 * outline alpha cleanly in @OnExit so downstream passes stay untouched.
 */
public final class OutlineOptimizer {

    private static final int DRAW_STRIDE = 68;
    private static final int SPHERE_OFF = 24;
    private static final int OUTLINE_OFF = 32;
    private static final float CLOSE_PROTECT_DIST = 14.0f;

    private static final AtomicLong prunedOutlines = new AtomicLong();
    private static final AtomicLong checkedOutlines = new AtomicLong();

    private static volatile boolean refReady = false;
    private static Field fDraws, fCount, fValues, fFlags, fOutlined;

    // Reusable render-thread scratch to restore suppressed alphas in O(k) with zero allocation
    private static int[] suppressedIdx = new int[256];
    private static float[] suppressedAlpha = new float[256];
    private static int suppressedCount = 0;

    private static void ensureReflection() {
        if (refReady) {
            return;
        }
        synchronized (OutlineOptimizer.class) {
            if (refReady) {
                return;
            }
            try {
                Class<?> mpCls = Class.forName("viewpoint.render.ModelPass");
                fDraws = mpCls.getDeclaredField("draws");
                fDraws.setAccessible(true);

                fCount = ModelDraws.class.getDeclaredField("count");
                fCount.setAccessible(true);
                fValues = ModelDraws.class.getDeclaredField("values");
                fValues.setAccessible(true);
                fFlags = ModelDraws.class.getDeclaredField("flags");
                fFlags.setAccessible(true);
                fOutlined = ModelDraws.class.getDeclaredField("outlined");
                fOutlined.setAccessible(true);
            } catch (Throwable ignored) {}
            refReady = true;
        }
    }

    /**
     * Pure deterministic predicate deciding whether an outlined model draw should skip the
     * silhouette pass given its flags, bounding sphere radius, squared distance to camera, and rcpu scale.
     */
    public static boolean shouldPruneOutline(int flags, float radius, float distSq, float rcpuScale) {
        if ((flags & (ModelDraws.TARGET | ModelDraws.SELF)) != 0) {
            return false;
        }
        if (distSq <= CLOSE_PROTECT_DIST * CLOSE_PROTECT_DIST) {
            return false;
        }
        float scale = Math.max(0.0f, Math.min(1.0f, rcpuScale));
        float r = Math.max(0.05f, radius);
        float maxDist;
        if (r < 0.55f) {
            maxDist = 14.0f + 6.0f * scale; // Micro-props: 14..20 tiles
        } else if (r < 1.15f) {
            maxDist = 22.0f + 12.0f * scale; // Standard characters / furniture: 22..34 tiles
        } else {
            maxDist = 36.0f + 16.0f * scale; // Large vehicles / structures: 36..52 tiles
        }
        return distSq > (maxDist * maxDist);
    }

    public static void beforeOutlines(Object modelPassObj, Object frameObj) {
        suppressedCount = 0;
        if (!OptimizerConfig.outlineOptEnabled || !OptimizerConfig.farOutlineCullingEnabled
            || modelPassObj == null || !(frameObj instanceof FrameContext frame)) {
            return;
        }
        try {
            ensureReflection();
            if (fDraws == null || fCount == null || fValues == null || fFlags == null || fOutlined == null) {
                return;
            }
            Object draws = fDraws.get(modelPassObj);
            if (draws == null || !fOutlined.getBoolean(draws)) {
                return;
            }
            int count = fCount.getInt(draws);
            if (count <= 0) {
                return;
            }
            float[] values = (float[]) fValues.get(draws);
            int[] flags = (int[]) fFlags.get(draws);
            if (values == null || flags == null) {
                return;
            }

            float eyeX = frame.eyeX;
            float eyeY = frame.eyeY;
            float eyeZ = frame.eyeZ;
            float rcpuScale = BottleneckGovernor.getRcpuScale();

            for (int i = 0; i < count; i++) {
                int base = i * DRAW_STRIDE;
                int aIdx = base + OUTLINE_OFF + 3;
                if (aIdx >= values.length) break;
                float alpha = values[aIdx];
                if (alpha <= 0.0f) {
                    continue;
                }
                checkedOutlines.incrementAndGet();

                int sIdx = base + SPHERE_OFF;
                float dx = values[sIdx] - eyeX;
                float dy = values[sIdx + 1] - eyeY;
                float dz = values[sIdx + 2] - eyeZ;
                float radius = values[sIdx + 3];
                float distSq = dx * dx + dy * dy + dz * dz;

                if (shouldPruneOutline(flags[i], radius, distSq, rcpuScale)) {
                    if (suppressedCount == suppressedIdx.length) {
                        int newLen = suppressedIdx.length * 2;
                        suppressedIdx = Arrays.copyOf(suppressedIdx, newLen);
                        suppressedAlpha = Arrays.copyOf(suppressedAlpha, newLen);
                    }
                    suppressedIdx[suppressedCount] = aIdx;
                    suppressedAlpha[suppressedCount] = alpha;
                    suppressedCount++;
                    values[aIdx] = -alpha;
                    prunedOutlines.incrementAndGet();
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void afterOutlines(Object modelPassObj) {
        if (suppressedCount <= 0 || modelPassObj == null) {
            suppressedCount = 0;
            return;
        }
        try {
            Object draws = fDraws.get(modelPassObj);
            if (draws != null) {
                float[] values = (float[]) fValues.get(draws);
                if (values != null) {
                    for (int k = 0; k < suppressedCount; k++) {
                        int aIdx = suppressedIdx[k];
                        if (aIdx < values.length) {
                            values[aIdx] = suppressedAlpha[k];
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            suppressedCount = 0;
        }
    }

    public static long getPrunedOutlines() { return prunedOutlines.get(); }
    public static long getCheckedOutlines() { return checkedOutlines.get(); }

    public static String telemetrySummary() {
        return String.format(Locale.ROOT, "outCull=%d/%d", prunedOutlines.get(), checkedOutlines.get());
    }

    private OutlineOptimizer() {}
}
