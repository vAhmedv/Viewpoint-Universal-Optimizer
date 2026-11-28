package pz.viewpoint.optimizer;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Locale;
import viewpoint.platform.GpuParts;
import viewpoint.platform.Profile;

/**
 * Zero-allocation frame-time, 1% low (p99), bottleneck diagnosis (GPU|RCPU|MAIN|BALANCED),
 * per-pass ms, and GpuParts sub-pass telemetry collector feeding both the 5s forensic log
 * and the 2s BottleneckGovernor control loop.
 */
public final class FrameTimeTelemetry {

    private static final int MAX_SAMPLES = 2048;
    private static final int PASS_COUNT = 12;

    private static final String[] FALLBACK_PASS_NAMES = {
        "floors", "shadow", "gbuffer", "occlusion", "sky+light", "far",
        "outlines", "glass", "weather", "air", "bloom", "post+taa"
    };

    private static final Object LOCK = new Object();

    private static volatile boolean reflectionReady = false;
    private static Field fLastMainMs, fLastMainOursMs, fCacheNanos, fFarNanos, fSnapshotNanos;
    private static String[] passNames = FALLBACK_PASS_NAMES;
    private static String[] gpuPartNames = new String[0];
    private static double[] gpuPartEma = new double[0];
    private static long lastGpuPartsRead = -1L;

    // 1-second drain accumulators
    private static final double[] renderSamples = new double[MAX_SAMPLES];
    private static final double[] sortScratch = new double[MAX_SAMPLES];
    private static int renderCount = 0;
    private static double renderSumMs = 0.0;
    private static double renderMaxMs = 0.0;
    private static int renderHitches20 = 0;
    private static int renderHitches50 = 0;
    private static long renderDrawSum = 0L;
    private static long renderMeshDrawSum = 0L;
    private static long renderLastNanos = 0L;
    private static int pendingDraws = 0;
    private static int pendingMeshDraws = 0;

    // Upload & Compute culling CPU micro-timings
    private static double vpakUploadSumMs = 0.0;
    private static double vpakUploadMaxMs = 0.0;
    private static int vpakUploadFrames = 0;
    private static double cullCpuSumMs = 0.0;
    private static int cullPasses = 0;

    // Main-thread accumulators
    private static int mainCount = 0;
    private static double mainSumMs = 0.0;
    private static double mainMaxMs = 0.0;
    private static int mainHitches50 = 0;
    private static double mainOursSumMs = 0.0;
    private static double mainCacheSumMs = 0.0;
    private static double mainFarSumMs = 0.0;
    private static double mainSnapSumMs = 0.0;

    // Lightweight 2-second rolling mini-window for BottleneckGovernor (lock-free read via volatiles)
    private static final int GOV_MAX_SAMPLES = 512;
    private static final double[] govSamples = new double[GOV_MAX_SAMPLES];
    private static final double[] govSortScratch = new double[GOV_MAX_SAMPLES];
    private static int govCount = 0;
    private static double govSumMs = 0.0;
    private static int govH20 = 0;
    private static int govH50 = 0;
    private static volatile double latestAvgFps = 60.0;
    private static volatile double latestP99Ms = 16.6;
    private static volatile int latestHitches20 = 0;
    private static volatile int latestHitches50 = 0;
    private static volatile String latestBound = "BALANCED";
    private static volatile long lastStutterObservedNanos = 0L;

    // Session-wide aggregates (updated strictly inside 1s drainAndFormatLines -> 0 ns per-frame cost)
    private static final Object SESSION_LOCK = new Object();
    private static int sessSamples = 0;
    private static double sessFpsSum = 0.0;
    private static double sessFpsMin = Double.MAX_VALUE;
    private static double sessFpsMax = 0.0;
    private static double sessLow1Sum = 0.0;
    private static double sessLow1Min = Double.MAX_VALUE;
    private static double sessMainMsSum = 0.0;
    private static double sessMainMaxMs = 0.0;
    private static double sessRcpuMsSum = 0.0;
    private static double sessGpuMsSum = 0.0;
    private static double sessFrameMaxMs = 0.0;
    private static int sessHitch20Total = 0;
    private static int sessHitch50Total = 0;
    private static long sessMaxDraws = 0L;
    private static long sessMaxMeshDraws = 0L;
    private static int sessBoundMain = 0;
    private static int sessBoundRcpu = 0;
    private static int sessBoundGpu = 0;
    private static int sessBoundBalanced = 0;

    public static final class GovWindow {
        public final double avgFps;
        public final double p99Ms;
        public final double avgGpuMs;
        public final int hitches20;
        public final int hitches50;
        public final String bound;
        public final double medianMs;
        public final double p90Ms;

        public GovWindow(double avgFps, double p99Ms, double avgGpuMs, int hitches20, int hitches50, String bound) {
            this(avgFps, p99Ms, avgGpuMs, hitches20, hitches50, bound,
                (avgFps > 0.001) ? (1000.0 / avgFps) : p99Ms, p99Ms);
        }

        public GovWindow(
            double avgFps, double p99Ms, double avgGpuMs, int hitches20, int hitches50,
            String bound, double medianMs, double p90Ms
        ) {
            this.avgFps = avgFps;
            this.p99Ms = p99Ms;
            this.avgGpuMs = avgGpuMs;
            this.hitches20 = hitches20;
            this.hitches50 = hitches50;
            this.bound = bound;
            this.medianMs = medianMs;
            this.p90Ms = p90Ms;
        }
    }

    private static void ensureReflection() {
        if (reflectionReady) return;
        synchronized (FrameTimeTelemetry.class) {
            if (reflectionReady) return;
            try {
                Class<?> profCls = Profile.class;
                fLastMainMs = profCls.getDeclaredField("lastMainMs");
                fLastMainMs.setAccessible(true);
                fLastMainOursMs = profCls.getDeclaredField("lastMainOursMs");
                fLastMainOursMs.setAccessible(true);
                fCacheNanos = profCls.getDeclaredField("cacheNanos");
                fCacheNanos.setAccessible(true);
                fFarNanos = profCls.getDeclaredField("farNanos");
                fFarNanos.setAccessible(true);
                fSnapshotNanos = profCls.getDeclaredField("snapshotNanos");
                fSnapshotNanos.setAccessible(true);

                try {
                    Field fPassNames = profCls.getDeclaredField("NAMES");
                    fPassNames.setAccessible(true);
                    String[] pn = (String[]) fPassNames.get(null);
                    if (pn != null && pn.length == PASS_COUNT) passNames = pn;
                } catch (Throwable ignored) {}

                try {
                    Field fGpuNames = GpuParts.class.getDeclaredField("NAMES");
                    fGpuNames.setAccessible(true);
                    String[] gn = (String[]) fGpuNames.get(null);
                    if (gn != null && gn.length > 0) {
                        gpuPartNames = new String[gn.length];
                        for (int i = 0; i < gn.length; i++) gpuPartNames[i] = gn[i].replace(' ', '_');
                        gpuPartEma = new double[gn.length];
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            reflectionReady = true;
        }
    }

    public static void onRenderFrameBeginEnd() {
        pendingDraws = Profile.draws;
        pendingMeshDraws = Profile.meshDraws;
    }

    public static void onRenderFrameEnd() {
        ensureReflection();
        long now = System.nanoTime();
        long prev = renderLastNanos;
        renderLastNanos = now;

        int draws = pendingDraws;
        int meshDraws = pendingMeshDraws;
        if (prev == 0L) return;

        double dtMs = (now - prev) * 1.0e-6;
        if (dtMs <= 0.0 || dtMs >= 1000.0) return;

        long curRead = 0L;
        try { curRead = GpuParts.framesRead(); } catch (Throwable ignored) {}

        double targetFrameMs = 1000.0 / Math.max(30, OptimizerConfig.targetFps);
        if (dtMs >= Math.max(20.0, targetFrameMs * 1.45)) {
            lastStutterObservedNanos = now;
        }

        synchronized (LOCK) {
            if (renderCount < MAX_SAMPLES) renderSamples[renderCount] = dtMs;
            renderCount++;
            renderSumMs += dtMs;
            if (dtMs > renderMaxMs) renderMaxMs = dtMs;
            if (dtMs >= 20.0) renderHitches20++;
            if (dtMs >= 50.0) renderHitches50++;
            renderDrawSum += draws;
            renderMeshDrawSum += meshDraws;

            if (govCount < GOV_MAX_SAMPLES) govSamples[govCount] = dtMs;
            govCount++;
            govSumMs += dtMs;
            if (dtMs >= 20.0) govH20++;
            if (dtMs >= 50.0) govH50++;

            if (curRead != lastGpuPartsRead && gpuPartNames.length > 0) {
                lastGpuPartsRead = curRead;
                for (int i = 0; i < gpuPartNames.length; i++) {
                    double v = GpuParts.newest(i);
                    if (Double.isFinite(v) && v >= 0.0) {
                        gpuPartEma[i] = (gpuPartEma[i] == 0.0) ? v : (gpuPartEma[i] * 0.92 + v * 0.08);
                    } else if (gpuPartEma[i] > 0.0) {
                        gpuPartEma[i] *= 0.95;
                        if (gpuPartEma[i] < 0.005) gpuPartEma[i] = 0.0;
                    }
                }
            }
        }
    }

    public static void onMainFrameEnd() {
        ensureReflection();
        if (fLastMainMs == null) return;
        try {
            double dtMs = fLastMainMs.getDouble(null);
            if (!Double.isFinite(dtMs) || dtMs <= 0.0 || dtMs >= 1000.0) return;
            double oursMs = fLastMainOursMs.getDouble(null);
            double cacheMs = fCacheNanos.getLong(null) * 1.0e-6;
            double farMs = fFarNanos.getLong(null) * 1.0e-6;
            double snapMs = fSnapshotNanos.getLong(null) * 1.0e-6;

            synchronized (LOCK) {
                mainCount++;
                mainSumMs += dtMs;
                if (dtMs > mainMaxMs) mainMaxMs = dtMs;
                if (dtMs >= 50.0) mainHitches50++;
                if (Double.isFinite(oursMs) && oursMs >= 0.0) mainOursSumMs += oursMs;
                if (Double.isFinite(cacheMs) && cacheMs >= 0.0) mainCacheSumMs += cacheMs;
                if (Double.isFinite(farMs) && farMs >= 0.0) mainFarSumMs += farMs;
                if (Double.isFinite(snapMs) && snapMs >= 0.0) mainSnapSumMs += snapMs;
            }
        } catch (Throwable ignored) {}
    }

    public static void recordUploadNanos(long elapsedNanos) {
        if (elapsedNanos <= 0L) return;
        double ms = elapsedNanos * 1.0e-6;
        synchronized (LOCK) {
            vpakUploadSumMs += ms;
            if (ms > vpakUploadMaxMs) vpakUploadMaxMs = ms;
            vpakUploadFrames++;
        }
    }

    public static void recordCullCpuNanos(long elapsedNanos) {
        if (elapsedNanos <= 0L) return;
        double ms = elapsedNanos * 1.0e-6;
        synchronized (LOCK) {
            cullCpuSumMs += ms;
            cullPasses++;
        }
    }

    /**
     * Drains the 2-second governor mini-window cleanly without disturbing the 5s forensic log.
     */
    public static GovWindow drainGovernorWindow(float fallbackLuaFps) {
        int gCount, sampleLen, h20, h50;
        double gSum;
        synchronized (LOCK) {
            gCount = govCount;
            sampleLen = Math.min(govCount, GOV_MAX_SAMPLES);
            if (sampleLen > 0) System.arraycopy(govSamples, 0, govSortScratch, 0, sampleLen);
            gSum = govSumMs;
            h20 = govH20;
            h50 = govH50;
            govCount = 0;
            govSumMs = 0.0;
            govH20 = 0;
            govH50 = 0;
        }

        double avgMs = (gCount > 0 && gSum > 0.001) ? (gSum / gCount) : (fallbackLuaFps > 1f ? 1000.0 / fallbackLuaFps : 16.67);
        double avgFps = (avgMs > 0.001) ? (1000.0 / avgMs) : fallbackLuaFps;
        double medianMs = avgMs;
        double p90Ms = avgMs;
        double p99Ms = avgMs;
        if (sampleLen > 0) {
            Arrays.sort(govSortScratch, 0, sampleLen);
            medianMs = govSortScratch[sampleLen / 2];
            int idx90 = Math.max(0, Math.min(sampleLen - 1, (int) Math.ceil(0.90 * sampleLen) - 1));
            int idx99 = Math.max(0, Math.min(sampleLen - 1, (int) Math.ceil(0.99 * sampleLen) - 1));
            p90Ms = govSortScratch[idx90];
            p99Ms = govSortScratch[idx99];
        }

        // Read Viewpoint's current recent pass GPU vs CPU ms
        double gpuTot = 0.0, rcpuTot = 0.0;
        for (int i = 0; i < PASS_COUNT; i++) {
            try {
                double g = Profile.recentGpuMs(i + 1);
                double c = Profile.recentCpuMs(i + 1);
                if (Double.isFinite(g) && g > 0.0) gpuTot += g;
                if (Double.isFinite(c) && c > 0.0) rcpuTot += c;
            } catch (Throwable ignored) {}
        }
        double mainMs = 0.0;
        try {
            ensureReflection();
            if (fLastMainMs != null) {
                double m = fLastMainMs.getDouble(null);
                if (Double.isFinite(m) && m > 0.0) mainMs = m;
            }
        } catch (Throwable ignored) {}

        String bound = classifyBound(gCount, 1, avgMs, mainMs, gpuTot, rcpuTot);
        latestAvgFps = avgFps;
        latestP99Ms = p99Ms;
        latestHitches20 = h20;
        latestHitches50 = h50;
        latestBound = bound;
        return new GovWindow(avgFps, p99Ms, gpuTot, h20, h50, bound, medianMs, p90Ms);
    }

    public static String classifyBound(
        int rCount, int mCount, double avgMs, double mainAvgMs, double gpuTotMs, double rcpuTotMs
    ) {
        boolean decoupled = (rCount > 0 && mCount > 0 && avgMs > 0.001 && mainAvgMs > avgMs * 1.45);
        if (rCount == 0 && mCount > 0) {
            return "MAIN";
        }
        if (decoupled) {
            if (mainAvgMs >= 42.0) return "MAIN";
            if (gpuTotMs > 0.01 && gpuTotMs >= rcpuTotMs * 1.15) return "GPU";
            if (rcpuTotMs > 0.01 && rcpuTotMs >= gpuTotMs * 1.15) return "RCPU";
            return "BALANCED";
        }
        if (gpuTotMs > 0.01 && gpuTotMs >= rcpuTotMs * 1.15 && gpuTotMs >= mainAvgMs * 0.75) {
            return "GPU";
        }
        if (mainAvgMs > 0.01 && mainAvgMs >= gpuTotMs * 1.15 && mainAvgMs >= rcpuTotMs * 1.15) {
            return "MAIN";
        }
        if (rcpuTotMs > 0.01 && rcpuTotMs >= gpuTotMs * 1.15) {
            return "RCPU";
        }
        return "BALANCED";
    }

    public static double getLatestAvgFps() { return latestAvgFps; }
    public static double getLatestP99Ms() { return latestP99Ms; }
    public static int getLatestHitches20() { return latestHitches20; }
    public static int getLatestHitches50() { return latestHitches50; }
    public static String getLatestBound() { return latestBound; }

    public static boolean isRecentStutterActive() {
        long elapsed = System.nanoTime() - lastStutterObservedNanos;
        double targetFrameMs = 1000.0 / Math.max(30, OptimizerConfig.targetFps);
        return (lastStutterObservedNanos != 0L && elapsed < 2_500_000_000L)
            || latestP99Ms > targetFrameMs * 1.35
            || latestHitches20 > 0;
    }

    public static String[] drainAndFormatLines(String timeStr, String tag) {
        ensureReflection();

        int rCount, sampleLen, rH20, rH50, upFrames, cullN, mCount, mH50;
        double rSum, rMax, upSum, upMax, cullSum, mSum, mMax, mOursSum, mCacheSum, mFarSum, mSnapSum;
        long rDraws, rMeshDraws;
        double[] partSnapshot;

        synchronized (LOCK) {
            if (renderCount == 0 && mainCount == 0) return null;

            rCount = renderCount;
            sampleLen = Math.min(renderCount, MAX_SAMPLES);
            if (sampleLen > 0) System.arraycopy(renderSamples, 0, sortScratch, 0, sampleLen);
            rSum = renderSumMs; rMax = renderMaxMs;
            rH20 = renderHitches20; rH50 = renderHitches50;
            rDraws = renderDrawSum; rMeshDraws = renderMeshDrawSum;

            upSum = vpakUploadSumMs; upMax = vpakUploadMaxMs; upFrames = vpakUploadFrames;
            cullSum = cullCpuSumMs; cullN = cullPasses;

            mCount = mainCount; mSum = mainSumMs; mMax = mainMaxMs; mH50 = mainHitches50;
            mOursSum = mainOursSumMs; mCacheSum = mainCacheSumMs; mFarSum = mainFarSumMs; mSnapSum = mainSnapSumMs;
            partSnapshot = (gpuPartEma.length > 0) ? gpuPartEma.clone() : new double[0];

            renderCount = 0; renderSumMs = 0.0; renderMaxMs = 0.0;
            renderHitches20 = 0; renderHitches50 = 0;
            renderDrawSum = 0L; renderMeshDrawSum = 0L;
            vpakUploadSumMs = 0.0; vpakUploadMaxMs = 0.0; vpakUploadFrames = 0;
            cullCpuSumMs = 0.0; cullPasses = 0;

            mainCount = 0; mainSumMs = 0.0; mainMaxMs = 0.0; mainHitches50 = 0;
            mainOursSumMs = 0.0; mainCacheSumMs = 0.0; mainFarSumMs = 0.0; mainSnapSumMs = 0.0;
        }

        double avgMs = (rCount > 0) ? (rSum / rCount) : 0.0;
        double avgFps = (avgMs > 0.001) ? (1000.0 / avgMs) : 0.0;
        double p95Ms = avgMs, p99Ms = avgMs;
        if (sampleLen > 0) {
            Arrays.sort(sortScratch, 0, sampleLen);
            p95Ms = sortScratch[Math.max(0, Math.min(sampleLen - 1, (int) Math.ceil(0.95 * sampleLen) - 1))];
            p99Ms = sortScratch[Math.max(0, Math.min(sampleLen - 1, (int) Math.ceil(0.99 * sampleLen) - 1))];
        }
        double low1Fps = (p99Ms > 0.001) ? (1000.0 / p99Ms) : avgFps;

        double mainAvgMs = (mCount > 0) ? (mSum / mCount) : 0.0;
        double mainOursAvg = (mCount > 0) ? (mOursSum / mCount) : 0.0;
        double mainCacheAvg = (mCount > 0) ? (mCacheSum / mCount) : 0.0;
        double mainFarAvg = (mCount > 0) ? (mFarSum / mCount) : 0.0;
        double mainSnapAvg = (mCount > 0) ? (mSnapSum / mCount) : 0.0;

        double[] passGpu = new double[PASS_COUNT];
        double[] passRcpu = new double[PASS_COUNT];
        double gpuTotMs = 0.0, rcpuTotMs = 0.0;
        for (int i = 0; i < PASS_COUNT; i++) {
            double g = 0.0, c = 0.0;
            try {
                g = Profile.recentGpuMs(i + 1);
                c = Profile.recentCpuMs(i + 1);
            } catch (Throwable ignored) {}
            if (!Double.isFinite(g) || g < 0.0) g = 0.0;
            if (!Double.isFinite(c) || c < 0.0) c = 0.0;
            passGpu[i] = g; passRcpu[i] = c;
            gpuTotMs += g; rcpuTotMs += c;
        }

        String bound = classifyBound(rCount, mCount, avgMs, mainAvgMs, gpuTotMs, rcpuTotMs);
        latestAvgFps = avgFps;
        latestP99Ms = p99Ms;
        latestHitches20 = rH20;
        latestHitches50 = rH50;
        latestBound = bound;

        long avgDraws = (rCount > 0) ? Math.round((double) rDraws / rCount) : 0L;
        long avgMeshDraws = (rCount > 0) ? Math.round((double) rMeshDraws / rCount) : 0L;
        double upAvgMs = (upFrames > 0) ? (upSum / upFrames) : 0.0;
        double cullAvgFrameMs = (rCount > 0) ? (cullSum / rCount) : ((cullN > 0) ? (cullSum / cullN) : 0.0);

        if ("1s".equals(tag) && rCount > 0) {
            synchronized (SESSION_LOCK) {
                sessSamples++;
                sessFpsSum += avgFps;
                if (avgFps > 0.0 && avgFps < sessFpsMin) sessFpsMin = avgFps;
                if (avgFps > sessFpsMax) sessFpsMax = avgFps;
                sessLow1Sum += low1Fps;
                if (low1Fps > 0.0 && low1Fps < sessLow1Min) sessLow1Min = low1Fps;
                sessMainMsSum += mainAvgMs;
                if (mMax > sessMainMaxMs) sessMainMaxMs = mMax;
                sessRcpuMsSum += rcpuTotMs;
                sessGpuMsSum += gpuTotMs;
                if (rMax > sessFrameMaxMs) sessFrameMaxMs = rMax;
                sessHitch20Total += rH20;
                sessHitch50Total += rH50;
                if (avgDraws > sessMaxDraws) sessMaxDraws = avgDraws;
                if (avgMeshDraws > sessMaxMeshDraws) sessMaxMeshDraws = avgMeshDraws;
                switch (bound) {
                    case "MAIN" -> sessBoundMain++;
                    case "RCPU" -> sessBoundRcpu++;
                    case "GPU" -> sessBoundGpu++;
                    default -> sessBoundBalanced++;
                }
            }
        }

        String lineA = String.format(
            Locale.ROOT,
            "[PZViewpointOptimizer][PERF][%s][%s] fps=%.1f(1%%low=%.1f) frameMs=%.2f(p95=%.2f,p99=%.2f,max=%.1f,h20=%d,h50=%d) | bound=%s | mainMs=%.2f(max=%.1f,h50=%d,vp=%.2f:cache=%.2f,far=%.2f,snap=%.2f) | rcpuMs=%.2f gpuMs=%.2f | draws=%d(mesh=%d,cook=%d) | vpoMs(upMax=%.2f,upAvg=%.2f,cull=%.2f)",
            timeStr, tag,
            avgFps, low1Fps,
            avgMs, p95Ms, p99Ms, rMax, rH20, rH50,
            bound,
            mainAvgMs, mMax, mH50, mainOursAvg, mainCacheAvg, mainFarAvg, mainSnapAvg,
            rcpuTotMs, gpuTotMs,
            avgDraws, avgMeshDraws, Profile.cooking,
            upMax, upAvgMs, cullAvgFrameMs
        );

        if (!OptimizerConfig.detailedTelemetryEnabled) {
            return new String[] { lineA };
        }

        String lineB = String.format(
            Locale.ROOT,
            "[PZViewpointOptimizer][PERF][%s][%s] gpuPass:[%s] | rcpuPass:[%s] | gpuPart:[%s]",
            timeStr, tag,
            formatTopEntries(passNames, passGpu, 6, 0.05),
            formatTopEntries(passNames, passRcpu, 5, 0.05),
            formatTopEntries(gpuPartNames, partSnapshot, 6, 0.05)
        );
        return new String[] { lineA, lineB };
    }

    private static String formatTopEntries(String[] names, double[] values, int maxItems, double minMs) {
        int len = Math.min(names.length, values.length);
        if (len == 0) return "none";
        int[] order = new int[len];
        int count = 0;
        for (int i = 0; i < len; i++) {
            if (values[i] >= minMs) order[count++] = i;
        }
        if (count == 0) return "none";
        for (int i = 0; i < count && i < maxItems; i++) {
            int best = i;
            for (int j = i + 1; j < count; j++) {
                if (values[order[j]] > values[order[best]]) best = j;
            }
            int tmp = order[i]; order[i] = order[best]; order[best] = tmp;
        }
        StringBuilder sb = new StringBuilder(96);
        int limit = Math.min(count, maxItems);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(' ');
            int idx = order[i];
            sb.append(names[idx]).append('=').append(String.format(Locale.ROOT, "%.2f", values[idx]));
        }
        return sb.toString();
    }

    /** Formats running session FPS, hitch, frame/pass ms, and bottleneck totals in O(1). */
    public static String formatSessionPerfSummary() {
        synchronized (SESSION_LOCK) {
            if (sessSamples <= 0) {
                return "secs=0(booting)";
            }
            double n = sessSamples;
            double fMin = (sessFpsMin == Double.MAX_VALUE) ? 0.0 : sessFpsMin;
            double lMin = (sessLow1Min == Double.MAX_VALUE) ? 0.0 : sessLow1Min;
            return String.format(
                Locale.ROOT,
                "secs=%d fps(avg=%.1f,min=%.1f,max=%.1f) 1%%low(avg=%.1f,min=%.1f) | mainMs(avg=%.1f,max=%.1f) rcpuMs(avg=%.2f) gpuMs(avg=%.2f) | hitches(h20=%d,h50=%d) frameMax=%.1fms drawsMax=%d(mesh=%d) | bound(MAIN=%d,RCPU=%d,GPU=%d,BAL=%d)",
                sessSamples,
                sessFpsSum / n, fMin, sessFpsMax,
                sessLow1Sum / n, lMin,
                sessMainMsSum / n, sessMainMaxMs,
                sessRcpuMsSum / n, sessGpuMsSum / n,
                sessHitch20Total, sessHitch50Total, sessFrameMaxMs,
                sessMaxDraws, sessMaxMeshDraws,
                sessBoundMain, sessBoundRcpu, sessBoundGpu, sessBoundBalanced
            );
        }
    }

    private FrameTimeTelemetry() {}
}
