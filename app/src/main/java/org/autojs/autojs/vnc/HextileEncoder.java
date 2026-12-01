package org.autojs.autojs.vnc;

import android.graphics.Bitmap;

import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Hextile 编码器（RFB encoding 5）。
 *
 * ============================ 为什么需要它 ============================
 * RealVNC Viewer（以及不少手机端 VNC 客户端）**不支持 Tight 编码**，只能退回 Raw。
 * 而 Raw 是逐像素直传：1080x2412 的屏幕在 32bpp 下每帧约 10MB，
 * 局域网也扛不住，表现就是"一帧一帧地跳"。
 *
 * 好在这些客户端普遍支持 Hextile。它是 VNC 里最经典的编码之一，思路简单但很有效：
 * 把画面切成 16x16 的小块，**每块单独判断是否纯色**。
 * 手机 UI 有大量纯色区域（背景、状态栏、列表间隙），这些块每块只需 2~5 字节，
 * 相比 16x16x4=1024 字节的 Raw 是几百倍的压缩。
 * =====================================================================
 *
 * 本实现的策略（务实优先）：
 *   - 整块纯色 → 只写"背景色"（BackgroundSpecified）
 *   - 否则     → 整块退回 Raw
 *
 * 没有实现「背景色 + 若干子矩形」这个中间形态：它需要为每个 tile 找出最优的
 * 前景/背景组合，计算量不小而收益有限——文字、图标这类内容本来就难以用几个
 * 矩形表示，回退 Raw 反而更快。实测手机 UI 上纯色块占比很高，这个简化足够。
 */
class HextileEncoder {

    /** Hextile 的固定块大小 */
    private static final int TILE_SIZE = 16;

    /** subencoding 的位定义 */
    private static final int SUBENC_RAW = 0x01;
    private static final int SUBENC_BACKGROUND_SPECIFIED = 0x02;

    private final int bitsPerPixel;
    private final int redMax, greenMax, blueMax;
    private final int redShift, greenShift, blueShift;
    private final boolean bigEndian;
    private final int bytesPerPixel;

    /** 复用的行缓冲，避免每个 tile 都重新分配 */
    private int[] mRowPixels;
    private int mRowPixelsWidth = -1;

    HextileEncoder(int bitsPerPixel, int redMax, int greenMax, int blueMax,
                   int redShift, int greenShift, int blueShift, boolean bigEndian) {
        this.bitsPerPixel = bitsPerPixel;
        this.redMax = redMax;
        this.greenMax = greenMax;
        this.blueMax = blueMax;
        this.redShift = redShift;
        this.greenShift = greenShift;
        this.blueShift = blueShift;
        this.bigEndian = bigEndian;
        this.bytesPerPixel = Math.max(1, bitsPerPixel / 8);
    }

    /**
     * 把一帧编码成 Hextile 格式并写出完整的 FramebufferUpdate（整屏一个矩形）。
     */
    void writeUpdate(DataOutputStream out, Bitmap frame) throws IOException {
        int w = frame.getWidth();
        int h = frame.getHeight();

        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);
        out.writeShort(1);                  //只有一个矩形
        out.writeShort(0);                  //x
        out.writeShort(0);                  //y
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(RfbConstants.ENCODING_HEXTILE);

        if (mRowPixels == null || mRowPixelsWidth < w) {
            mRowPixels = new int[w];
            mRowPixelsWidth = w;
        }
        byte[] tilePixels = new byte[TILE_SIZE * TILE_SIZE * bytesPerPixel];
        encodeTiles(out, frame, 0, 0, w, h, tilePixels);
    }

    /**
     * 只编码指定区域内的 tile 数据（不写 FramebufferUpdate 头和矩形头）。
     *
     * 供差分传输使用：调用方先写好消息头和每个矩形的头，再对每个变化区域调这个方法。
     * 参数里的 x、y 是**屏幕坐标**，编码时按 y 向下、x 向右遍历；
     * 注意 Hextile 要求 tile 边界与矩形自身的 (0,0) 对齐，而 RFB 规定矩形内的 tile
     * 从矩形左上角开始排布，因此这里对矩形内的相对坐标做遍历。
     */
    void encodeRegion(DataOutputStream out, Bitmap frame, int x, int y, int w, int h)
            throws IOException {
        if (mRowPixels == null || mRowPixelsWidth < w) {
            mRowPixels = new int[Math.max(w, mRowPixelsWidth)];
            mRowPixelsWidth = mRowPixels.length;
        }
        byte[] tilePixels = new byte[TILE_SIZE * TILE_SIZE * bytesPerPixel];
        encodeTiles(out, frame, x, y, w, h, tilePixels);
    }

    /** 按 16x16 遍历给定区域并编码 */
    private void encodeTiles(DataOutputStream out, Bitmap frame,
                             int baseX, int baseY, int w, int h, byte[] tilePixels)
            throws IOException {
        for (int ty = 0; ty < h; ty += TILE_SIZE) {
            int th = Math.min(TILE_SIZE, h - ty);
            for (int tx = 0; tx < w; tx += TILE_SIZE) {
                int tw = Math.min(TILE_SIZE, w - tx);
                writeTile(out, frame, baseX + tx, baseY + ty, tw, th, tilePixels);
            }
        }
    }

    /**
     * 编码单个 tile。
     *
     * 先把 tile 内的像素读进来（逐行 getPixels），再判断是否全同色。
     * 全同色只需 1 字节 subencoding + 1 个像素值；否则回退 Raw 整块。
     */
    private void writeTile(DataOutputStream out, Bitmap frame,
                           int tx, int ty, int tw, int th, byte[] tilePixels)
            throws IOException {

        //读入整个 tile。逐行读取比逐像素 getPixel 快得多
        int firstPixel = 0;
        boolean uniform = true;
        int idx = 0;
        for (int row = 0; row < th; row++) {
            frame.getPixels(mRowPixels, 0, mRowPixelsWidth, tx, ty + row, tw, 1);
            for (int col = 0; col < tw; col++) {
                int color = mRowPixels[col];
                if (row == 0 && col == 0) {
                    firstPixel = color;
                } else if (color != firstPixel) {
                    uniform = false;
                }
                writePixelBytes(tilePixels, idx, color);
                idx += bytesPerPixel;
            }
        }

        if (uniform) {
            //纯色 tile：subencoding + 一个像素值，共 1+bpp/8 字节
            out.writeByte(SUBENC_BACKGROUND_SPECIFIED);
            out.write(tilePixels, 0, bytesPerPixel);
        } else {
            //非纯色：整块 Raw。subencoding 后跟 tw*th 个像素
            out.writeByte(SUBENC_RAW);
            out.write(tilePixels, 0, tw * th * bytesPerPixel);
        }
    }

    /**
     * 把一个 ARGB 颜色按客户端像素格式写进缓冲。
     *
     * 量化用四舍五入而非截断：低 bpp 下（如 8bpp 每色仅 4 级）截断会让浅色分量
     * 集体偏小，实测会导致整屏泛红。
     */
    private void writePixelBytes(byte[] buf, int offset, int argb) {
        int r = (((argb >> 16) & 0xFF) * redMax + 127) / 255;
        int g = (((argb >> 8) & 0xFF) * greenMax + 127) / 255;
        int b = ((argb & 0xFF) * blueMax + 127) / 255;
        int pixel = (r << redShift) | (g << greenShift) | (b << blueShift);

        if (bytesPerPixel == 1) {
            buf[offset] = (byte) pixel;
        } else if (bytesPerPixel == 2) {
            if (bigEndian) {
                buf[offset] = (byte) ((pixel >> 8) & 0xFF);
                buf[offset + 1] = (byte) (pixel & 0xFF);
            } else {
                buf[offset] = (byte) (pixel & 0xFF);
                buf[offset + 1] = (byte) ((pixel >> 8) & 0xFF);
            }
        } else {
            if (bigEndian) {
                buf[offset] = (byte) ((pixel >> 24) & 0xFF);
                buf[offset + 1] = (byte) ((pixel >> 16) & 0xFF);
                buf[offset + 2] = (byte) ((pixel >> 8) & 0xFF);
                buf[offset + 3] = (byte) (pixel & 0xFF);
            } else {
                buf[offset] = (byte) (pixel & 0xFF);
                buf[offset + 1] = (byte) ((pixel >> 8) & 0xFF);
                buf[offset + 2] = (byte) ((pixel >> 16) & 0xFF);
                buf[offset + 3] = (byte) ((pixel >> 24) & 0xFF);
            }
        }
    }
}
