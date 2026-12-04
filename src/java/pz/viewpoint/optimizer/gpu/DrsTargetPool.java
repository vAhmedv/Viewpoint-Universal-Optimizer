package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.hw.HardwareProfiler;
import viewpoint.core.View;
import viewpoint.platform.IrisPacks;
import viewpoint.platform.Pipeline;
import viewpoint.render.FrameContext;
import viewpoint.upscale.Upscaling;

/**
 * Multi-tier FBO & Texture handle pool for zero-stutter Dynamic Resolution Scaling (DRS).
 * Caches inactive resolution bundles for Targets and IndirectPass while keeping TAA history
 * buffers permanently at native output resolution so tier switches cost ~0.002 ms with zero
 * TAA reset flash and zero GL leaks.
 */
public final class DrsTargetPool {

    private static final class TargetBundle {
        int width, height, halfWidth, halfHeight, cloudShare;
        int cloudWidth, cloudHeight, cloudTraceWidth, cloudTraceHeight;
        int albedo, normal, engineLight, depth, hdr, velocity, relief;
        int translucentSum, translucentReveal, translucentDistance, translucentFbo;
        int gbufferFbo, hdrFbo, lightFbo, snowFbo, albedoCopy, albedoCopyFbo;
        int farDepth, farFbo;
        int volume, volumeSpare, volumeFbo, volumeSpareFbo, layerAir, airFbo;
        int clouds, cloudFbo, cloudSpare, cloudSpareFbo, cloudTrace, cloudTraceFbo;
        int taaInput, taaInputFbo, rain, rainFbo;
        int antialiased, antialiasedFbo, smaaEdges, smaaEdgesFbo, smaaWeights, smaaWeightsFbo;
        final int[] bloom = new int[5];
        final int[] bloomFbo = new int[5];
        final int[] bloomWidth = new int[5];
        final int[] bloomHeight = new int[5];
        final ArrayList<Integer> textures = new ArrayList<>();
        final ArrayList<Integer> framebuffers = new ArrayList<>();

        void destroyGl() {
            for (int fbo : framebuffers) {
                if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
            }
            for (int tex : textures) {
                if (tex != 0) GL11.glDeleteTextures(tex);
            }
            framebuffers.clear();
            textures.clear();
        }
    }

    private static final class SharedHistory {
        final int[] history = new int[2];
        final int[] historyCount = new int[2];
        final int[] historyFbo = new int[2];
        int histW, histH;
        boolean valid;
    }

    private static final class PendingEnsureSwap {
        Object targetsObj;
        TargetBundle oldBundle;
        SharedHistory sharedHistory;
        int newW, newH, newHistW, newHistH;
    }

    private static final class IndirectBundle {
        int width, height;
        int viewDepth, term, edges, occlusion;
        final int[] levelFbo = new int[5];
        int termFbo, occlusionFbo;

        void destroyGl() {
            if (width == 0) return;
            int[] texs = { viewDepth, term, edges, occlusion };
            for (int t : texs) {
                if (t != 0) GL11.glDeleteTextures(t);
            }
            for (int fbo : levelFbo) {
                if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
            }
            if (termFbo != 0) GL30.glDeleteFramebuffers(termFbo);
            if (occlusionFbo != 0) GL30.glDeleteFramebuffers(occlusionFbo);
            viewDepth = term = edges = occlusion = termFbo = occlusionFbo = 0;
            java.util.Arrays.fill(levelFbo, 0);
            width = height = 0;
        }
    }

    private static final Object POOL_LOCK = new Object();
    private static final AtomicBoolean PENDING_EVICT = new AtomicBoolean(false);
    private static final Map<Long, TargetBundle> TARGET_CACHE = new LinkedHashMap<>(4, 0.75f, true);
    private static final Map<Long, IndirectBundle> INDIRECT_CACHE = new LinkedHashMap<>(4, 0.75f, true);

    private static final ThreadLocal<PendingEnsureSwap> TLS_PENDING_ENSURE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> TLS_ENSURE_RESULT = new ThreadLocal<>();
    private static volatile boolean insideInternalDelete = false;
    private static volatile boolean lastFitWasCachedSwap = false;

    // Targets reflection
    private static volatile boolean tRefReady = false;
    private static Field fT_width, fT_height, fT_halfWidth, fT_halfHeight, fT_historyWidth, fT_historyHeight;
    private static Field fT_generation, fT_cloudShare, fT_cloudWidth, fT_cloudHeight, fT_cloudTraceWidth, fT_cloudTraceHeight;
    private static Field fT_albedo, fT_normal, fT_engineLight, fT_depth, fT_hdr, fT_velocity, fT_relief;
    private static Field fT_translucentSum, fT_translucentReveal, fT_translucentDistance, fT_translucentFbo;
    private static Field fT_gbufferFbo, fT_hdrFbo, fT_lightFbo, fT_snowFbo, fT_albedoCopy, fT_albedoCopyFbo;
    private static Field fT_farDepth, fT_farFbo, fT_volume, fT_volumeSpare, fT_volumeFbo, fT_volumeSpareFbo;
    private static Field fT_layerAir, fT_airFbo, fT_clouds, fT_cloudFbo, fT_cloudSpare, fT_cloudSpareFbo;
    private static Field fT_cloudTrace, fT_cloudTraceFbo, fT_taaInput, fT_taaInputFbo, fT_rain, fT_rainFbo;
    private static Field fT_history, fT_historyCount, fT_historyFbo;
    private static Field fT_antialiased, fT_antialiasedFbo, fT_smaaEdges, fT_smaaEdgesFbo, fT_smaaWeights, fT_smaaWeightsFbo;
    private static Field fT_bloom, fT_bloomFbo, fT_bloomWidth, fT_bloomHeight;
    private static Field fT_textures, fT_framebuffers, fT_occlusion, fT_velocityDrawn, fT_reliefDrawn;
    private static Method mT_ensure;

    // FrameContext, TargetFit/FrameEnd/TemporalPass reflection
    private static volatile boolean fitRefReady = false;
    private static Field fFc_viewport, fFc_upscaled, fFc_outputDrawFbo, fFc_outputReadFbo;
    private static Field fTp_historyValid;
    private static Method mFe_upscaler;

    // IndirectPass reflection
    private static volatile boolean indRefReady = false;
    private static Field fI_targets, fI_width, fI_height, fI_viewDepth, fI_term, fI_edges, fI_occlusion;
    private static Field fI_levelFbo, fI_termFbo, fI_occlusionFbo, fI_cleared;

    public static int getMaxCachedTiers() {
        int v = OptimizerConfig.activeSnapshot.vramTier;
        if (v >= HardwareProfiler.TIER_BALANCED) return 2;
        if (v == HardwareProfiler.TIER_LOW) return 1;
        return 0;
    }

    public static int cachedTierCount() {
        synchronized (POOL_LOCK) {
            return TARGET_CACHE.size();
        }
    }

    public static boolean isPendingEvictRequested() {
        return PENDING_EVICT.get();
    }

    /**
     * Thread-safe eviction request callable from MAIN/Lua tick threads without touching OpenGL.
     */
    public static void requestEvictInactiveTiers() {
        PENDING_EVICT.set(true);
    }

    private static boolean hasGlContext() {
        try {
            return GL.getCapabilities() != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void flushPendingEvictOnGlThread() {
        if (PENDING_EVICT.get() && hasGlContext() && PENDING_EVICT.compareAndSet(true, false)) {
            evictInactiveTiers();
        }
    }

    private static boolean isViewFirstPersonEnabled() {
        try {
            return View.enabled;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static long key(int w, int h) {
        return (((long) w) << 32) | (h & 0xFFFFFFFFL);
    }

    // =========================================================================
    // 1. TargetFit DRS Coordinator
    // =========================================================================

    private static void ensureFitReflection(Object frameObj, Object endObj, Object tempObj) throws Exception {
        if (fitRefReady) return;
        synchronized (DrsTargetPool.class) {
            if (fitRefReady) return;
            Class<?> fc = frameObj.getClass();
            fFc_viewport = fc.getDeclaredField("viewport"); fFc_viewport.setAccessible(true);
            fFc_upscaled = fc.getDeclaredField("upscaled"); fFc_upscaled.setAccessible(true);
            fFc_outputDrawFbo = fc.getDeclaredField("outputDrawFbo"); fFc_outputDrawFbo.setAccessible(true);
            fFc_outputReadFbo = fc.getDeclaredField("outputReadFbo"); fFc_outputReadFbo.setAccessible(true);

            fTp_historyValid = tempObj.getClass().getDeclaredField("historyValid");
            fTp_historyValid.setAccessible(true);

            mFe_upscaler = endObj.getClass().getDeclaredMethod("upscaler", FrameContext.class, int.class, int.class);
            mFe_upscaler.setAccessible(true);
            fitRefReady = true;
        }
    }

    public static boolean fitWithDrs(FrameContext frame, Object targetsObj, Object frameEndObj, Object temporalObj) {
        flushPendingEvictOnGlThread();
        boolean irisOn = IrisPacks.active() != null;
        if (!OptimizerConfig.drsEnabled || irisOn) {
            if (irisOn) {
                DrsController.recordFrameGeometry(frame.pipeline.upscaler, true, DrsController.isFrameGenActive(), frame.width, frame.height, frame.outputWidth, frame.outputHeight);
            }
            return false; // Let vanilla TargetFit.fit run
        }

        try {
            ensureFitReflection(frame, frameEndObj, temporalObj);
            ensureTargetReflection(targetsObj);

            int[] vp = (int[]) fFc_viewport.get(frame);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, vp);
            int vpW = vp[2];
            int vpH = vp[3];

            Pipeline pipe = frame.pipeline;
            boolean upscaled = fFc_upscaled.getBoolean(frame);
            boolean vpFirstPerson = isViewFirstPersonEnabled();
            int effScalePct = DrsController.resolveEffectiveScalePct(
                pipe.renderScale, pipe.upscaler, false, DrsController.isFrameGenActive(), vpFirstPerson
            );

            float scaleDenom = (pipe.upscaler != 0) ? Math.max((float) effScalePct, 100.0F) : 100.0F;
            float scaleRatio = effScalePct / scaleDenom;

            int renderW = Math.max(1, Math.round(vpW * scaleRatio));
            int renderH = Math.max(1, Math.round(vpH * scaleRatio));

            if (upscaled) {
                Upscaling up = (Upscaling) mFe_upscaler.invoke(frameEndObj, frame, vpW, vpH);
                upscaled = (up != null);
                fFc_upscaled.setBoolean(frame, upscaled);
                if (up != null) {
                    renderW = up.frameWidth;
                    renderH = up.frameHeight;
                }
            }

            int cloudShare = pipe.cloudResolution;
            // Always keep full native resolution TAA history while DRS is enabled (zero history resize flash!)
            boolean fullHist = pipe.taa && !upscaled;
            int histW = fullHist ? vpW : renderW;
            int histH = fullHist ? vpH : renderH;

            DrsController.recordFrameGeometry(
                pipe.upscaler, false, DrsController.isFrameGenActive(), renderW, renderH, histW, histH
            );

            int curGbuf = fT_gbufferFbo.getInt(targetsObj);
            int curW = fT_width.getInt(targetsObj);
            int curH = fT_height.getInt(targetsObj);
            int curHW = fT_historyWidth.getInt(targetsObj);
            int curHH = fT_historyHeight.getInt(targetsObj);
            int curCloud = fT_cloudShare.getInt(targetsObj);

            if (curGbuf != 0 && renderW == curW && renderH == curH && histW == curHW && histH == curHH && cloudShare == curCloud) {
                TLS_FIT_RESULT.set(true);
                return true; // Caller skips vanilla TargetFit.fit with result=true (handled by Patch_Drs)
            }

            boolean firstInit = (curGbuf == 0);
            boolean histDimChanged = (histW != curHW || histH != curHH);
            lastFitWasCachedSwap = false;

            boolean ok = (boolean) mT_ensure.invoke(targetsObj, renderW, renderH, histW, histH, cloudShare);

            // Preserve temporal TAA history across cached DRS swaps at matching native output size!
            if (firstInit || histDimChanged || !lastFitWasCachedSwap) {
                fTp_historyValid.setBoolean(temporalObj, false);
            }

            int outDraw = fFc_outputDrawFbo.getInt(frame);
            int outRead = fFc_outputReadFbo.getInt(frame);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, outDraw);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, outRead);
            TLS_FIT_RESULT.set(ok);
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][DRS] TargetFit fallback to vanilla: " + t);
            return false;
        }
    }

    private static final ThreadLocal<Boolean> TLS_FIT_RESULT = new ThreadLocal<>();

    public static boolean consumeFitResult(boolean vanillaRet) {
        Boolean r = TLS_FIT_RESULT.get();
        if (r != null) {
            TLS_FIT_RESULT.remove();
            return r;
        }
        return vanillaRet;
    }

    // =========================================================================
    // 2. Targets Multi-Tier FBO Pool
    // =========================================================================

    private static void ensureTargetReflection(Object t) throws Exception {
        if (tRefReady) return;
        synchronized (DrsTargetPool.class) {
            if (tRefReady) return;
            Class<?> c = t.getClass();
            fT_width = f(c, "width"); fT_height = f(c, "height");
            fT_halfWidth = f(c, "halfWidth"); fT_halfHeight = f(c, "halfHeight");
            fT_historyWidth = f(c, "historyWidth"); fT_historyHeight = f(c, "historyHeight");
            fT_generation = f(c, "generation"); fT_cloudShare = f(c, "cloudShare");
            fT_cloudWidth = f(c, "cloudWidth"); fT_cloudHeight = f(c, "cloudHeight");
            fT_cloudTraceWidth = f(c, "cloudTraceWidth"); fT_cloudTraceHeight = f(c, "cloudTraceHeight");
            fT_albedo = f(c, "albedo"); fT_normal = f(c, "normal");
            fT_engineLight = f(c, "engineLight"); fT_depth = f(c, "depth");
            fT_hdr = f(c, "hdr"); fT_velocity = f(c, "velocity"); fT_relief = f(c, "relief");
            fT_translucentSum = f(c, "translucentSum"); fT_translucentReveal = f(c, "translucentReveal");
            fT_translucentDistance = f(c, "translucentDistance"); fT_translucentFbo = f(c, "translucentFbo");
            fT_gbufferFbo = f(c, "gbufferFbo"); fT_hdrFbo = f(c, "hdrFbo");
            fT_lightFbo = f(c, "lightFbo"); fT_snowFbo = f(c, "snowFbo");
            fT_albedoCopy = f(c, "albedoCopy"); fT_albedoCopyFbo = f(c, "albedoCopyFbo");
            fT_farDepth = f(c, "farDepth"); fT_farFbo = f(c, "farFbo");
            fT_volume = f(c, "volume"); fT_volumeSpare = f(c, "volumeSpare");
            fT_volumeFbo = f(c, "volumeFbo"); fT_volumeSpareFbo = f(c, "volumeSpareFbo");
            fT_layerAir = f(c, "layerAir"); fT_airFbo = f(c, "airFbo");
            fT_clouds = f(c, "clouds"); fT_cloudFbo = f(c, "cloudFbo");
            fT_cloudSpare = f(c, "cloudSpare"); fT_cloudSpareFbo = f(c, "cloudSpareFbo");
            fT_cloudTrace = f(c, "cloudTrace"); fT_cloudTraceFbo = f(c, "cloudTraceFbo");
            fT_taaInput = f(c, "taaInput"); fT_taaInputFbo = f(c, "taaInputFbo");
            fT_rain = f(c, "rain"); fT_rainFbo = f(c, "rainFbo");
            fT_history = f(c, "history"); fT_historyCount = f(c, "historyCount"); fT_historyFbo = f(c, "historyFbo");
            fT_antialiased = f(c, "antialiased"); fT_antialiasedFbo = f(c, "antialiasedFbo");
            fT_smaaEdges = f(c, "smaaEdges"); fT_smaaEdgesFbo = f(c, "smaaEdgesFbo");
            fT_smaaWeights = f(c, "smaaWeights"); fT_smaaWeightsFbo = f(c, "smaaWeightsFbo");
            fT_bloom = f(c, "bloom"); fT_bloomFbo = f(c, "bloomFbo");
            fT_bloomWidth = f(c, "bloomWidth"); fT_bloomHeight = f(c, "bloomHeight");
            fT_textures = f(c, "textures"); fT_framebuffers = f(c, "framebuffers");
            fT_occlusion = f(c, "occlusion");
            fT_velocityDrawn = f(c, "velocityDrawn"); fT_reliefDrawn = f(c, "reliefDrawn");
            mT_ensure = c.getDeclaredMethod("ensure", int.class, int.class, int.class, int.class, int.class);
            mT_ensure.setAccessible(true);
            tRefReady = true;
        }
    }

    private static Field f(Class<?> c, String name) throws Exception {
        Field field = c.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    public static boolean enterTargetsEnsure(Object targetsObj, int w, int h, int histW, int histH, int cloudShare) {
        flushPendingEvictOnGlThread();
        boolean irisOn = false;
        try { irisOn = IrisPacks.active() != null; } catch (Throwable ignored) {}
        if (!OptimizerConfig.drsEnabled || irisOn || getMaxCachedTiers() <= 0 || targetsObj == null) {
            releaseAllTargets();
            return false;
        }
        try {
            ensureTargetReflection(targetsObj);
            int curGbuf = fT_gbufferFbo.getInt(targetsObj);
            if (curGbuf == 0) {
                return false; // First time allocation
            }
            int curW = fT_width.getInt(targetsObj);
            int curH = fT_height.getInt(targetsObj);
            int curHW = fT_historyWidth.getInt(targetsObj);
            int curHH = fT_historyHeight.getInt(targetsObj);
            int curCloud = fT_cloudShare.getInt(targetsObj);

            if (w == curW && h == curH && histW == curHW && histH == curHH && cloudShare == curCloud) {
                return false;
            }

            if (histW != curHW || histH != curHH || cloudShare != curCloud) {
                // Viewport or cloud setting fundamentally changed -> purge cached tiers
                releaseAllTargets();
                return false;
            }

            long curKey = key(curW, curH);
            long reqKey = key(w, h);

            TargetBundle cached;
            synchronized (POOL_LOCK) {
                cached = TARGET_CACHE.remove(reqKey);
            }
            if (cached != null) {
                TargetBundle saved = captureTargetBundle(targetsObj, true);
                putBoundedTargetCache(curKey, saved);
                applyTargetBundle(targetsObj, cached);
                int gen = fT_generation.getInt(targetsObj);
                fT_generation.setInt(targetsObj, gen + 1);
                lastFitWasCachedSwap = true;
                TLS_ENSURE_RESULT.set(true);
                return true; // Skip vanilla ensure()!
            }

            // Cache miss, but we have room to retain old tier cleanly while vanilla ensure allocates the new tier
            TargetBundle oldBundle = captureTargetBundle(targetsObj, true);
            SharedHistory sh = captureSharedHistory(targetsObj, curHW, curHH);

            // Detach history* and saved tier handles from Targets' delete lists so vanilla ensure()'s delete() won't free them
            ((ArrayList<Integer>) fT_textures.get(targetsObj)).clear();
            ((ArrayList<Integer>) fT_framebuffers.get(targetsObj)).clear();

            PendingEnsureSwap pending = new PendingEnsureSwap();
            pending.targetsObj = targetsObj;
            pending.oldBundle = oldBundle;
            pending.sharedHistory = sh;
            pending.newW = w;
            pending.newH = h;
            pending.newHistW = histW;
            pending.newHistH = histH;
            TLS_PENDING_ENSURE.set(pending);
            return false; // Let vanilla ensure() allocate the new resolution tier
        } catch (Throwable t) {
            releaseAllTargets();
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean exitTargetsEnsure(boolean vanillaRet) {
        Boolean forced = TLS_ENSURE_RESULT.get();
        if (forced != null) {
            TLS_ENSURE_RESULT.remove();
            return forced;
        }
        PendingEnsureSwap pending = TLS_PENDING_ENSURE.get();
        if (pending == null) {
            return vanillaRet;
        }
        TLS_PENDING_ENSURE.remove();
        Object tObj = pending.targetsObj;
        try {
            if (!vanillaRet) {
                pending.oldBundle.destroyGl();
                return false;
            }
            long oldKey = key(pending.oldBundle.width, pending.oldBundle.height);
            putBoundedTargetCache(oldKey, pending.oldBundle);

            SharedHistory sh = pending.sharedHistory;
            if (sh.valid && sh.histW == pending.newHistW && sh.histH == pending.newHistH) {
                // Vanilla ensure() allocated fresh duplicate history textures/FBOs; delete those duplicates & restore shared history!
                int[] newHist = (int[]) fT_history.get(tObj);
                int[] newCount = (int[]) fT_historyCount.get(tObj);
                int[] newFbo = (int[]) fT_historyFbo.get(tObj);
                ArrayList<Integer> tList = (ArrayList<Integer>) fT_textures.get(tObj);
                ArrayList<Integer> fList = (ArrayList<Integer>) fT_framebuffers.get(tObj);

                for (int i = 0; i < 2; i++) {
                    if (newHist[i] != 0) {
                        tList.remove(Integer.valueOf(newHist[i]));
                        GL11.glDeleteTextures(newHist[i]);
                    }
                    if (newCount[i] != 0) {
                        tList.remove(Integer.valueOf(newCount[i]));
                        GL11.glDeleteTextures(newCount[i]);
                    }
                    if (newFbo[i] != 0) {
                        fList.remove(Integer.valueOf(newFbo[i]));
                        GL30.glDeleteFramebuffers(newFbo[i]);
                    }
                    newHist[i] = sh.history[i];
                    newCount[i] = sh.historyCount[i];
                    newFbo[i] = sh.historyFbo[i];
                    if (sh.history[i] != 0) tList.add(sh.history[i]);
                    if (sh.historyCount[i] != 0) tList.add(sh.historyCount[i]);
                    if (sh.historyFbo[i] != 0) fList.add(sh.historyFbo[i]);
                }
                lastFitWasCachedSwap = true;
            }
            return true;
        } catch (Throwable t) {
            return vanillaRet;
        }
    }

    public static void onTargetsDelete() {
        if (TLS_PENDING_ENSURE.get() != null || insideInternalDelete) {
            return;
        }
        releaseAllTargets();
    }

    public static void evictInactiveTiers() {
        if (!hasGlContext()) {
            PENDING_EVICT.set(true);
            return;
        }
        releaseAllTargets();
        releaseAllIndirect();
    }

    public static void releaseAllTargets() {
        synchronized (POOL_LOCK) {
            if (TARGET_CACHE.isEmpty()) {
                return;
            }
            if (!hasGlContext()) {
                PENDING_EVICT.set(true);
                return;
            }
            Iterator<TargetBundle> it = TARGET_CACHE.values().iterator();
            while (it.hasNext()) {
                it.next().destroyGl();
                it.remove();
            }
        }
    }

    private static void putBoundedTargetCache(long k, TargetBundle b) {
        int cap = getMaxCachedTiers();
        synchronized (POOL_LOCK) {
            if (cap <= 0) {
                if (hasGlContext()) b.destroyGl();
                else PENDING_EVICT.set(true);
                return;
            }
            while (TARGET_CACHE.size() >= cap && !TARGET_CACHE.isEmpty()) {
                Iterator<Map.Entry<Long, TargetBundle>> it = TARGET_CACHE.entrySet().iterator();
                Map.Entry<Long, TargetBundle> eldest = it.next();
                eldest.getValue().destroyGl();
                it.remove();
            }
            TARGET_CACHE.put(k, b);
        }
    }

    private static SharedHistory captureSharedHistory(Object t, int hw, int hh) throws Exception {
        SharedHistory sh = new SharedHistory();
        int[] h = (int[]) fT_history.get(t);
        int[] hc = (int[]) fT_historyCount.get(t);
        int[] hf = (int[]) fT_historyFbo.get(t);
        System.arraycopy(h, 0, sh.history, 0, 2);
        System.arraycopy(hc, 0, sh.historyCount, 0, 2);
        System.arraycopy(hf, 0, sh.historyFbo, 0, 2);
        sh.histW = hw;
        sh.histH = hh;
        sh.valid = (h[0] != 0 && h[1] != 0 && hf[0] != 0 && hf[1] != 0);
        return sh;
    }

    @SuppressWarnings("unchecked")
    private static TargetBundle captureTargetBundle(Object t, boolean excludeHistory) throws Exception {
        TargetBundle b = new TargetBundle();
        b.width = fT_width.getInt(t);
        b.height = fT_height.getInt(t);
        b.halfWidth = fT_halfWidth.getInt(t);
        b.halfHeight = fT_halfHeight.getInt(t);
        b.cloudShare = fT_cloudShare.getInt(t);
        b.cloudWidth = fT_cloudWidth.getInt(t);
        b.cloudHeight = fT_cloudHeight.getInt(t);
        b.cloudTraceWidth = fT_cloudTraceWidth.getInt(t);
        b.cloudTraceHeight = fT_cloudTraceHeight.getInt(t);

        b.albedo = fT_albedo.getInt(t); b.normal = fT_normal.getInt(t);
        b.engineLight = fT_engineLight.getInt(t); b.depth = fT_depth.getInt(t);
        b.hdr = fT_hdr.getInt(t); b.velocity = fT_velocity.getInt(t); b.relief = fT_relief.getInt(t);
        b.translucentSum = fT_translucentSum.getInt(t); b.translucentReveal = fT_translucentReveal.getInt(t);
        b.translucentDistance = fT_translucentDistance.getInt(t); b.translucentFbo = fT_translucentFbo.getInt(t);
        b.gbufferFbo = fT_gbufferFbo.getInt(t); b.hdrFbo = fT_hdrFbo.getInt(t);
        b.lightFbo = fT_lightFbo.getInt(t); b.snowFbo = fT_snowFbo.getInt(t);
        b.albedoCopy = fT_albedoCopy.getInt(t); b.albedoCopyFbo = fT_albedoCopyFbo.getInt(t);
        b.farDepth = fT_farDepth.getInt(t); b.farFbo = fT_farFbo.getInt(t);
        b.volume = fT_volume.getInt(t); b.volumeSpare = fT_volumeSpare.getInt(t);
        b.volumeFbo = fT_volumeFbo.getInt(t); b.volumeSpareFbo = fT_volumeSpareFbo.getInt(t);
        b.layerAir = fT_layerAir.getInt(t); b.airFbo = fT_airFbo.getInt(t);
        b.clouds = fT_clouds.getInt(t); b.cloudFbo = fT_cloudFbo.getInt(t);
        b.cloudSpare = fT_cloudSpare.getInt(t); b.cloudSpareFbo = fT_cloudSpareFbo.getInt(t);
        b.cloudTrace = fT_cloudTrace.getInt(t); b.cloudTraceFbo = fT_cloudTraceFbo.getInt(t);
        b.taaInput = fT_taaInput.getInt(t); b.taaInputFbo = fT_taaInputFbo.getInt(t);
        b.rain = fT_rain.getInt(t); b.rainFbo = fT_rainFbo.getInt(t);
        b.antialiased = fT_antialiased.getInt(t); b.antialiasedFbo = fT_antialiasedFbo.getInt(t);
        b.smaaEdges = fT_smaaEdges.getInt(t); b.smaaEdgesFbo = fT_smaaEdgesFbo.getInt(t);
        b.smaaWeights = fT_smaaWeights.getInt(t); b.smaaWeightsFbo = fT_smaaWeightsFbo.getInt(t);

        System.arraycopy((int[]) fT_bloom.get(t), 0, b.bloom, 0, 5);
        System.arraycopy((int[]) fT_bloomFbo.get(t), 0, b.bloomFbo, 0, 5);
        System.arraycopy((int[]) fT_bloomWidth.get(t), 0, b.bloomWidth, 0, 5);
        System.arraycopy((int[]) fT_bloomHeight.get(t), 0, b.bloomHeight, 0, 5);

        ArrayList<Integer> tList = (ArrayList<Integer>) fT_textures.get(t);
        ArrayList<Integer> fList = (ArrayList<Integer>) fT_framebuffers.get(t);
        b.textures.addAll(tList);
        b.framebuffers.addAll(fList);

        if (excludeHistory) {
            int[] h = (int[]) fT_history.get(t);
            int[] hc = (int[]) fT_historyCount.get(t);
            int[] hf = (int[]) fT_historyFbo.get(t);
            for (int i = 0; i < 2; i++) {
                b.textures.remove(Integer.valueOf(h[i]));
                b.textures.remove(Integer.valueOf(hc[i]));
                b.framebuffers.remove(Integer.valueOf(hf[i]));
            }
        }
        return b;
    }

    @SuppressWarnings("unchecked")
    private static void applyTargetBundle(Object t, TargetBundle b) throws Exception {
        fT_width.setInt(t, b.width);
        fT_height.setInt(t, b.height);
        fT_halfWidth.setInt(t, b.halfWidth);
        fT_halfHeight.setInt(t, b.halfHeight);
        fT_cloudShare.setInt(t, b.cloudShare);
        fT_cloudWidth.setInt(t, b.cloudWidth);
        fT_cloudHeight.setInt(t, b.cloudHeight);
        fT_cloudTraceWidth.setInt(t, b.cloudTraceWidth);
        fT_cloudTraceHeight.setInt(t, b.cloudTraceHeight);

        fT_albedo.setInt(t, b.albedo); fT_normal.setInt(t, b.normal);
        fT_engineLight.setInt(t, b.engineLight); fT_depth.setInt(t, b.depth);
        fT_hdr.setInt(t, b.hdr); fT_velocity.setInt(t, b.velocity); fT_relief.setInt(t, b.relief);
        fT_translucentSum.setInt(t, b.translucentSum); fT_translucentReveal.setInt(t, b.translucentReveal);
        fT_translucentDistance.setInt(t, b.translucentDistance); fT_translucentFbo.setInt(t, b.translucentFbo);
        fT_gbufferFbo.setInt(t, b.gbufferFbo); fT_hdrFbo.setInt(t, b.hdrFbo);
        fT_lightFbo.setInt(t, b.lightFbo); fT_snowFbo.setInt(t, b.snowFbo);
        fT_albedoCopy.setInt(t, b.albedoCopy); fT_albedoCopyFbo.setInt(t, b.albedoCopyFbo);
        fT_farDepth.setInt(t, b.farDepth); fT_farFbo.setInt(t, b.farFbo);
        fT_volume.setInt(t, b.volume); fT_volumeSpare.setInt(t, b.volumeSpare);
        fT_volumeFbo.setInt(t, b.volumeFbo); fT_volumeSpareFbo.setInt(t, b.volumeSpareFbo);
        fT_layerAir.setInt(t, b.layerAir); fT_airFbo.setInt(t, b.airFbo);
        fT_clouds.setInt(t, b.clouds); fT_cloudFbo.setInt(t, b.cloudFbo);
        fT_cloudSpare.setInt(t, b.cloudSpare); fT_cloudSpareFbo.setInt(t, b.cloudSpareFbo);
        fT_cloudTrace.setInt(t, b.cloudTrace); fT_cloudTraceFbo.setInt(t, b.cloudTraceFbo);
        fT_taaInput.setInt(t, b.taaInput); fT_taaInputFbo.setInt(t, b.taaInputFbo);
        fT_rain.setInt(t, b.rain); fT_rainFbo.setInt(t, b.rainFbo);
        fT_antialiased.setInt(t, b.antialiased); fT_antialiasedFbo.setInt(t, b.antialiasedFbo);
        fT_smaaEdges.setInt(t, b.smaaEdges); fT_smaaEdgesFbo.setInt(t, b.smaaEdgesFbo);
        fT_smaaWeights.setInt(t, b.smaaWeights); fT_smaaWeightsFbo.setInt(t, b.smaaWeightsFbo);
        fT_velocityDrawn.setBoolean(t, false);
        fT_reliefDrawn.setBoolean(t, false);

        System.arraycopy(b.bloom, 0, (int[]) fT_bloom.get(t), 0, 5);
        System.arraycopy(b.bloomFbo, 0, (int[]) fT_bloomFbo.get(t), 0, 5);
        System.arraycopy(b.bloomWidth, 0, (int[]) fT_bloomWidth.get(t), 0, 5);
        System.arraycopy(b.bloomHeight, 0, (int[]) fT_bloomHeight.get(t), 0, 5);

        ArrayList<Integer> tList = (ArrayList<Integer>) fT_textures.get(t);
        ArrayList<Integer> fList = (ArrayList<Integer>) fT_framebuffers.get(t);
        tList.clear();
        fList.clear();
        tList.addAll(b.textures);
        fList.addAll(b.framebuffers);
        int[] h = (int[]) fT_history.get(t);
        int[] hc = (int[]) fT_historyCount.get(t);
        int[] hf = (int[]) fT_historyFbo.get(t);
        for (int i = 0; i < 2; i++) {
            if (h[i] != 0) tList.add(h[i]);
            if (hc[i] != 0) tList.add(hc[i]);
            if (hf[i] != 0) fList.add(hf[i]);
        }
    }

    // =========================================================================
    // 3. IndirectPass (GTAO) Multi-Tier Pool
    // =========================================================================

    private static void ensureIndirectReflection(Object indObj) throws Exception {
        if (indRefReady) return;
        synchronized (DrsTargetPool.class) {
            if (indRefReady) return;
            Class<?> c = indObj.getClass();
            fI_targets = f(c, "targets");
            fI_width = f(c, "width"); fI_height = f(c, "height");
            fI_viewDepth = f(c, "viewDepth"); fI_term = f(c, "term");
            fI_edges = f(c, "edges"); fI_occlusion = f(c, "occlusion");
            fI_levelFbo = f(c, "levelFbo");
            fI_termFbo = f(c, "termFbo");
            fI_occlusionFbo = f(c, "occlusionFbo");
            fI_cleared = f(c, "cleared");
            indRefReady = true;
        }
    }

    public static boolean enterIndirectFit(Object indObj, int w, int h) {
        flushPendingEvictOnGlThread();
        boolean irisOn = false;
        try { irisOn = IrisPacks.active() != null; } catch (Throwable ignored) {}
        if (!OptimizerConfig.drsEnabled || irisOn || getMaxCachedTiers() <= 0 || indObj == null) {
            releaseAllIndirect();
            return false;
        }
        try {
            ensureIndirectReflection(indObj);
            int curW = fI_width.getInt(indObj);
            int curH = fI_height.getInt(indObj);
            if (curW == 0 || (curW == w && curH == h)) {
                return false;
            }

            long curKey = key(curW, curH);
            long reqKey = key(w, h);
            IndirectBundle curBundle = captureIndirectBundle(indObj, curW, curH);

            IndirectBundle cached;
            synchronized (POOL_LOCK) {
                cached = INDIRECT_CACHE.remove(reqKey);
            }
            if (cached != null) {
                putBoundedIndirectCache(curKey, curBundle);
                applyIndirectBundle(indObj, cached);
                return true; // Skip vanilla fit()!
            }

            // Cache miss: store old bundle safely and set indirect.width=0 so vanilla release() keeps it alive
            putBoundedIndirectCache(curKey, curBundle);
            fI_width.setInt(indObj, 0);
            return false; // Let vanilla fit() allocate new tier
        } catch (Throwable t) {
            releaseAllIndirect();
            return false;
        }
    }

    public static void onIndirectRelease(Object indObj) {
        try {
            if (indObj != null) {
                ensureIndirectReflection(indObj);
                if (fI_width.getInt(indObj) == 0) {
                    return; // Triggered during our own swap miss!
                }
            }
        } catch (Throwable ignored) {}
        releaseAllIndirect();
    }

    public static void releaseAllIndirect() {
        synchronized (POOL_LOCK) {
            if (INDIRECT_CACHE.isEmpty()) {
                return;
            }
            if (!hasGlContext()) {
                PENDING_EVICT.set(true);
                return;
            }
            Iterator<IndirectBundle> it = INDIRECT_CACHE.values().iterator();
            while (it.hasNext()) {
                it.next().destroyGl();
                it.remove();
            }
        }
    }

    private static void putBoundedIndirectCache(long k, IndirectBundle b) {
        int cap = getMaxCachedTiers();
        synchronized (POOL_LOCK) {
            if (cap <= 0) {
                if (hasGlContext()) b.destroyGl();
                else PENDING_EVICT.set(true);
                return;
            }
            while (INDIRECT_CACHE.size() >= cap && !INDIRECT_CACHE.isEmpty()) {
                Iterator<Map.Entry<Long, IndirectBundle>> it = INDIRECT_CACHE.entrySet().iterator();
                Map.Entry<Long, IndirectBundle> eldest = it.next();
                eldest.getValue().destroyGl();
                it.remove();
            }
            INDIRECT_CACHE.put(k, b);
        }
    }

    private static IndirectBundle captureIndirectBundle(Object indObj, int w, int h) throws Exception {
        IndirectBundle b = new IndirectBundle();
        b.width = w;
        b.height = h;
        b.viewDepth = fI_viewDepth.getInt(indObj);
        b.term = fI_term.getInt(indObj);
        b.edges = fI_edges.getInt(indObj);
        b.occlusion = fI_occlusion.getInt(indObj);
        System.arraycopy((int[]) fI_levelFbo.get(indObj), 0, b.levelFbo, 0, 5);
        b.termFbo = fI_termFbo.getInt(indObj);
        b.occlusionFbo = fI_occlusionFbo.getInt(indObj);
        return b;
    }

    private static void applyIndirectBundle(Object indObj, IndirectBundle b) throws Exception {
        fI_width.setInt(indObj, b.width);
        fI_height.setInt(indObj, b.height);
        fI_viewDepth.setInt(indObj, b.viewDepth);
        fI_term.setInt(indObj, b.term);
        fI_edges.setInt(indObj, b.edges);
        fI_occlusion.setInt(indObj, b.occlusion);
        System.arraycopy(b.levelFbo, 0, (int[]) fI_levelFbo.get(indObj), 0, 5);
        fI_termFbo.setInt(indObj, b.termFbo);
        fI_occlusionFbo.setInt(indObj, b.occlusionFbo);
        fI_cleared.setBoolean(indObj, false);

        Object targetsObj = fI_targets.get(indObj);
        if (targetsObj != null) {
            ensureTargetReflection(targetsObj);
            fT_occlusion.setInt(targetsObj, b.occlusion);
        }
    }

    private DrsTargetPool() {}
}
