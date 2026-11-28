package pz.viewpoint.optimizer.gpu;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * Automatic AMD/Radeon compatibility guard:
 * - Zero overhead on NVIDIA/Intel GPUs (fast volatile check).
 * - Adds SSBO memory barrier between BakedPoseGpu.blendFar and LivePoseGpu.blend to prevent zombie pose flicker on AMD.
 * - Rewrites any non-constant sampler array indexing (uAtlases[expr] / uTextures[expr]) into safe switch(clamp(...)) helpers.
 */
public final class AmdGpuGuard {

    private static final AtomicBoolean LOGGED_POSE_BARRIER = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_SHADER_FIX = new AtomicBoolean(false);

    private static final Pattern DYNAMIC_SAMPLER = Pattern.compile(
        "(sampleSprite|crownShadow|texture(?:Grad)?)\\s*\\(\\s*(uAtlases|uTextures)\\s*\\[\\s*([^0-9\\]]+[^\\]]*)\\]"
    );

    public static void onAfterBakedBlendFar() {
        if (!OptimizerConfig.amdGpuProtectionEnabled || !GlBackend.isAmdGpu()) {
            return;
        }
        GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
        if (LOGGED_POSE_BARRIER.compareAndSet(false, true)) {
            System.out.println("[PZViewpointOptimizer][AMD] Pose compute barrier active (BakedPoseGpu.blendFar)");
        }
    }

    public static String patchDynamicSamplersIfAmd(String name, String src) {
        if (!OptimizerConfig.amdGpuProtectionEnabled || !GlBackend.isAmdGpu()) {
            return src;
        }
        return rewriteDynamicSamplers(name, src, false);
    }

    /**
     * Pure testable dynamic-sampler-to-switch rewriter for AMD drivers (tested by VerifyAllV4).
     */
    public static String rewriteDynamicSamplers(String name, String src, boolean forceForTest) {
        if (src == null || src.isEmpty()) {
            return src;
        }
        if (!forceForTest && (!OptimizerConfig.amdGpuProtectionEnabled || !GlBackend.isAmdGpu())) {
            return src;
        }
        Matcher m = DYNAMIC_SAMPLER.matcher(src);
        if (!m.find()) {
            return src;
        }
        // Check if src has any non-constant index call outside already-built switch helpers
        m.reset();
        boolean needsRewrite = false;
        StringBuilder bodySb = new StringBuilder(src.length() + 1024);
        boolean needAtlasHelper = false;
        boolean needTexHelper = false;
        boolean needTexGradHelper = false;
        int atlasSlots = src.contains("MODEL_TEXTURES") ? 16 : 8;
        int lastEnd = 0;

        while (m.find()) {
            String fn = m.group(1);
            String arr = m.group(2);
            String idxExpr = m.group(3).trim();
            if (isSimpleConstantOrSwitchArm(src, m.start(), idxExpr)) {
                continue;
            }
            if ("uAtlases".equals(arr) && "sampleSprite".equals(fn)) {
                needAtlasHelper = true;
                needsRewrite = true;
                bodySb.append(src, lastEnd, m.start());
                bodySb.append("vpoSampleAtlasSwitch(").append(idxExpr);
                lastEnd = m.end();
                // Replace opening call prefix; rest of arguments remain valid up to closing ')'
                // Since sampleSprite(uAtlases[expr], uv, rect, flags) -> vpoSampleAtlasSwitch(idxExpr, uv, rect, flags)
            } else if ("uTextures".equals(arr) && "texture".equals(fn)) {
                needTexHelper = true;
                needsRewrite = true;
                bodySb.append(src, lastEnd, m.start());
                bodySb.append("vpoSampleTexSwitch(").append(idxExpr);
                lastEnd = m.end();
            } else if ("uTextures".equals(arr) && "textureGrad".equals(fn)) {
                needTexGradHelper = true;
                needsRewrite = true;
                bodySb.append(src, lastEnd, m.start());
                bodySb.append("vpoSampleTexGradSwitch(").append(idxExpr);
                lastEnd = m.end();
            }
        }
        if (!needsRewrite) {
            return src;
        }
        bodySb.append(src, lastEnd, src.length());
        String rewrittenBody = bodySb.toString();

        StringBuilder helpers = new StringBuilder(1024);
        if (needAtlasHelper) {
            helpers.append("\nvec4 vpoSampleAtlasSwitch(int idx, vec2 uv, vec4 rect, int flags) {\n  switch (clamp(idx, 0, ").append(atlasSlots - 1).append(")) {\n");
            for (int i = 0; i < atlasSlots; i++) {
                helpers.append("    case ").append(i).append(": return sampleSprite(uAtlases[").append(i).append("], uv, rect, flags);\n");
            }
            helpers.append("    default: return sampleSprite(uAtlases[0], uv, rect, flags);\n  }\n}\n");
        }
        if (needTexHelper) {
            helpers.append("\nvec4 vpoSampleTexSwitch(int idx, vec2 uv) {\n  switch (clamp(idx, 0, 15)) {\n");
            for (int i = 0; i < 16; i++) {
                helpers.append("    case ").append(i).append(": return texture(uTextures[").append(i).append("], uv);\n");
            }
            helpers.append("    default: return texture(uTextures[0], uv);\n  }\n}\n");
        }
        if (needTexGradHelper) {
            helpers.append("\nvec4 vpoSampleTexGradSwitch(int idx, vec2 uv, vec2 dx, vec2 dy) {\n  switch (clamp(idx, 0, 15)) {\n");
            for (int i = 0; i < 16; i++) {
                helpers.append("    case ").append(i).append(": return textureGrad(uTextures[").append(i).append("], uv, dx, dy);\n");
            }
            helpers.append("    default: return textureGrad(uTextures[0], uv, dx, dy);\n  }\n}\n");
        }

        int insertAt = findHelperInsertPoint(rewrittenBody);
        String out = (insertAt >= 0)
            ? (rewrittenBody.substring(0, insertAt) + helpers + rewrittenBody.substring(insertAt))
            : (rewrittenBody + helpers);

        if (!isBalanced(src, out)) {
            return src;
        }
        if (LOGGED_SHADER_FIX.compareAndSet(false, true)) {
            System.out.println("[PZViewpointOptimizer][AMD] Applied switch-clamp sampler rewrite to " + name);
        }
        return out;
    }

    private static boolean isSimpleConstantOrSwitchArm(String src, int matchStart, String idxExpr) {
        if (idxExpr.matches("[0-9]+")) {
            return true;
        }
        int lineStart = Math.max(0, src.lastIndexOf('\n', matchStart));
        String linePrefix = src.substring(lineStart, matchStart).toLowerCase(Locale.ROOT);
        return linePrefix.contains("case ") || linePrefix.contains("default:");
    }

    private static int findHelperInsertPoint(String s) {
        int pos = -1;
        int p1 = s.indexOf("uniform sampler2D uAtlases");
        int p2 = s.indexOf("uniform sampler2D uTextures");
        int anchor = Math.max(p1, p2);
        if (anchor >= 0) {
            int semi = s.indexOf(';', anchor);
            if (semi >= 0) {
                pos = semi + 1;
            }
        }
        return pos;
    }

    private static boolean isBalanced(String before, String after) {
        return countChar(before, '{') - countChar(before, '}') == countChar(after, '{') - countChar(after, '}')
            && countWord(before, "#if") - countWord(before, "#endif") == countWord(after, "#if") - countWord(after, "#endif");
    }

    private static int countChar(String s, char ch) {
        int c = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ch) c++;
        return c;
    }

    private static int countWord(String s, String w) {
        int c = 0, idx = 0;
        while ((idx = s.indexOf(w, idx)) >= 0) {
            c++;
            idx += w.length();
        }
        return c;
    }

    private AmdGpuGuard() {}
}
