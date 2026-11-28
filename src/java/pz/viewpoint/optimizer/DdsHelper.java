package pz.viewpoint.optimizer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class DdsHelper {
    public static final int DDS_MAGIC = 0x20534444; // "DDS "
    public static final int DX10_MAGIC = 0x30315844; // "DX10"
    public static final int GL_COMPRESSED_RGBA_BPTC_UNORM = 0x8E8C;
    public static final int BLOCK_SIZE_BC7 = 16; // 16 bytes per 4x4 block

    public record DdsData(int width, int height, int paddedWidth, int paddedHeight, byte[][] levels) {
    }

    public static boolean isDds(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        String name = file.getName().toLowerCase();
        if (name.endsWith(".dds")) {
            return true;
        }
        File ddsFile = getDdsCompanion(file);
        return ddsFile != null && ddsFile.exists();
    }

    public static File getDdsCompanion(File file) {
        if (file == null) return null;
        String path = file.getAbsolutePath();
        if (path.toLowerCase().endsWith(".png")) {
            File dds = new File(path.substring(0, path.length() - 4) + ".dds");
            if (dds.exists()) return dds;
        }
        return null;
    }

    public static int[] readSize(File file) throws IOException {
        File target = file;
        if (!target.getName().toLowerCase().endsWith(".dds")) {
            File companion = getDdsCompanion(file);
            if (companion != null) target = companion;
        }

        try (FileInputStream fis = new FileInputStream(target)) {
            byte[] headerBytes = new byte[32];
            int read = fis.read(headerBytes);
            if (read < 32) throw new IOException("DDS header too short: " + target);

            ByteBuffer bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN);
            int magic = bb.getInt();
            if (magic != DDS_MAGIC) {
                throw new IOException("Not a DDS file: " + target);
            }
            int size = bb.getInt();
            int flags = bb.getInt();
            int height = bb.getInt();
            int width = bb.getInt();
            return new int[]{width, height};
        }
    }

    public static DdsData read(File file) throws IOException {
        File target = file;
        if (!target.getName().toLowerCase().endsWith(".dds")) {
            File companion = getDdsCompanion(file);
            if (companion != null) target = companion;
        }

        byte[] allBytes;
        try (FileInputStream fis = new FileInputStream(target)) {
            allBytes = fis.readAllBytes();
        }

        if (allBytes.length < 128) {
            throw new IOException("DDS file too small: " + target);
        }

        ByteBuffer bb = ByteBuffer.wrap(allBytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt();
        if (magic != DDS_MAGIC) {
            throw new IOException("Invalid DDS magic: " + target);
        }

        bb.getInt(); // dwSize (124)
        bb.getInt(); // dwFlags
        int height = bb.getInt();
        int width = bb.getInt();
        bb.getInt(); // dwPitchOrLinearSize
        bb.getInt(); // dwDepth
        int mipCount = bb.getInt();
        if (mipCount <= 0) mipCount = 1;

        // PixelFormat is at offset 76..108. FourCC is at offset 84
        bb.position(84);
        int fourCC = bb.getInt();

        int dataOffset = 128;
        if (fourCC == DX10_MAGIC) {
            dataOffset = 148; // 128 + 20 byte DXT10 header
        }

        // We target 4 levels of mipmaps for Viewpoint atlas
        int levelsToLoad = Math.min(4, mipCount);
        byte[][] levels = new byte[4][];

        int currentW = width;
        int currentH = height;
        int currentOffset = dataOffset;

        for (int i = 0; i < levelsToLoad; i++) {
            int blockW = Math.max(1, (currentW + 3) / 4);
            int blockH = Math.max(1, (currentH + 3) / 4);
            int levelSize = blockW * blockH * BLOCK_SIZE_BC7;

            if (currentOffset + levelSize > allBytes.length) {
                throw new IOException("DDS truncated at mip level " + i + ": " + target);
            }

            byte[] levelData = new byte[levelSize];
            System.arraycopy(allBytes, currentOffset, levelData, 0, levelSize);
            levels[i] = levelData;

            currentOffset += levelSize;
            currentW = Math.max(1, currentW / 2);
            currentH = Math.max(1, currentH / 2);
        }

        // If DDS has fewer than 4 mip levels, duplicate or generate minimal blocks
        for (int i = levelsToLoad; i < 4; i++) {
            int blockW = Math.max(1, (currentW + 3) / 4);
            int blockH = Math.max(1, (currentH + 3) / 4);
            int levelSize = blockW * blockH * BLOCK_SIZE_BC7;
            levels[i] = new byte[levelSize];
            currentW = Math.max(1, currentW / 2);
            currentH = Math.max(1, currentH / 2);
        }

        int paddedW = padded(width);
        int paddedH = padded(height);
        return new DdsData(width, height, paddedW, paddedH, levels);
    }

    public static int padded(int dim) {
        // Enforce 32-pixel padding alignment for BC7 mipmaps and atlas shelves
        return (Math.max(dim, 1) + 32 - 1) / 32 * 32;
    }
}
