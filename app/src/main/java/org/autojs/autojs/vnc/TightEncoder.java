package org.autojs.autojs.vnc;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Tight 编码器（只实现 Fill 与 JPEG 两个子类型）。
 *
 * ============================ 为什么不用 zlib ============================
 * Tight 编码的 BasicCompression 子类型需要维护 4 条独立 zlib 流，跨矩形持续复用，
 * 复位位还要精确管理，实现复杂且容易在"某帧异常后流状态错乱"上翻车。
 *
 * 但本项目并不需要它：
 *   - 手机 UI 的大部分区域是渐变/图片，JPEG 有损压缩比 zlib 无损压缩效果好得多
 *   - 纯色区域（状态栏、空白背景）用 FillCompression 一条 3 字节搞定
 * 所以只实现这两个子类型，控制字节的低 4 位（zlib 复位标志）永远填 0。
 * 客户端不会因此出问题——协议允许服务器只用其中一个子类型。
 * =====================================================================
 *
 * 编码策略：
 *   1. 把整帧按高度切成若干横向长条（受 Tight 单矩形宽度 ≤ 2048 限制，本项目屏幕宽 1280 满足）
 *   2. 每条先判断是否为纯色，是则用 FillCompression
 *   3. 否则用 Bitmap.compress 出 JPEG，走 JpegCompression
 *
 * 切条的另一个好处：单次 JPEG 编码的耗时可控，避免整屏 1280x2772 一次性压缩卡顿。
 */
public class TightEncoder {

    /** 一个待发送的矩形，编码结果暂存在这里，等所有条都编码完再统一写 FramebufferUpdate 头 */
    public static class Slice {
        public int x;
        public int y;
        public int width;
        public int height;
        /** true 表示纯色，用 FillCompression；false 用 JpegCompression */
        public boolean isFill;
        /** Fill 时的颜色（0xRRGGBB），仅 isFill 为 true 时有效 */
        public int fillRgb;
        /** JPEG 数据，仅 isFill 为 false 时有效；可能为 null（表示该条编码失败，跳过） */
        public byte[] jpegData;
    }

    private final int mQuality;
    private final int mSliceCount;

    /** 复用的压缩缓冲区，避免每条都重新分配几十 KB */
    private final ByteArrayOutputStream mJpegBuffer = new ByteArrayOutputStream(128 * 1024);

    public TightEncoder(int jpegQuality, int sliceCount) {
        //JPEG 质量的合理区间；过低画面发糊，过高带宽暴涨
        mQuality = Math.max(10, Math.min(95, jpegQuality));
        mSliceCount = Math.max(1, sliceCount);
    }

    /**
     * 把一帧编码成若干 Tight 矩形。
     *
     * 编码失败（例如 Bitmap 已被回收、内存不足）的条会被跳过而不是抛异常，
     * 让调用方能继续发送其余部分，避免一次意外就断连。
     *
     * @param frame 当前屏幕画面，ARGB_8888
     * @return 已编码的矩形列表，可能为空（全部失败时）
     */
    public List<Slice> encode(Bitmap frame) {
        List<Slice> slices = new ArrayList<>(mSliceCount);
        if (frame == null || frame.isRecycled()) {
            return slices;
        }
        int w = frame.getWidth();
        int h = frame.getHeight();
        if (w <= 0 || h <= 0) {
            return slices;
        }

        //按高度均分；最后一条吃掉除不尽的余数
        int sliceHeight = (h + mSliceCount - 1) / mSliceCount;
        for (int i = 0; i < mSliceCount; i++) {
            int y = i * sliceHeight;
            if (y >= h) {
                break;
            }
            int sh = Math.min(sliceHeight, h - y);

            Slice slice = new Slice();
            slice.x = 0;
            slice.y = y;
            slice.width = w;
            slice.height = sh;

            Integer uniformColor = detectUniformColor(frame, y, sh);
            if (uniformColor != null) {
                slice.isFill = true;
                slice.fillRgb = uniformColor;
            } else {
                slice.isFill = false;
                slice.jpegData = compressJpeg(frame, y, sh);
                if (slice.jpegData == null) {
                    //这一条压不出来就跳过，其余条照常发
                    continue;
                }
            }
            slices.add(slice);
        }
        return slices;
    }

    /**
     * 判断从 y 开始、高度 h 的横条是否为纯色。
     *
     * 两段式实现：先采样四角与中心（多数非纯色块能在这一步排除，代价极低），
     * 采样全同才做完整遍历确认——纯色判断必须保守，
     * 把渐变块误判成纯色会让远端画面出现明显的色块。
     *
     * @return 纯色则返回 0xRRGGBB；非纯色返回 null
     */
    private Integer detectUniformColor(Bitmap frame, int y, int h) {
        int w = frame.getWidth();
        int midY = y + h / 2;
        int firstColor = frame.getPixel(0, y);

        //快速排除：四角 + 中心只要有一个不同就不是纯色
        if (frame.getPixel(w - 1, y) != firstColor
                || frame.getPixel(0, y + h - 1) != firstColor
                || frame.getPixel(w - 1, y + h - 1) != firstColor
                || frame.getPixel(w / 2, midY) != firstColor) {
            return null;
        }

        //采样都相同，再逐像素确认；遇到第一个不同立刻返回
        int[] row = new int[w];
        for (int yy = y; yy < y + h; yy++) {
            frame.getPixels(row, 0, w, 0, yy, w, 1);
            for (int c : row) {
                if (c != firstColor) {
                    return null;
                }
            }
        }
        //去掉 alpha，只留 RGB
        return firstColor & 0x00FFFFFF;
    }

    /**
     * 把横条压成 JPEG 字节。
     *
     * Bitmap.compress 始终压缩整张 Bitmap，所以必须先截出子图。
     * 用 createBitmap(src, x, y, w, h) 截取：它在不同 Android 版本上可能返回
     * "共享底层像素的视图"也可能返回"拷贝"，两种都正确，但**不能对这个子图调 recycle**——
     * 若是视图，recycle 会把原 frame 的像素一起释放掉。交给 GC 回收即可。
     */
    private byte[] compressJpeg(Bitmap frame, int y, int h) {
        try {
            int w = frame.getWidth();
            Bitmap region = Bitmap.createBitmap(frame, 0, y, w, h);
            mJpegBuffer.reset();
            if (!region.compress(Bitmap.CompressFormat.JPEG, mQuality, mJpegBuffer)) {
                return null;
            }
            return mJpegBuffer.toByteArray();
        } catch (Exception e) {
            //内存不足或 Bitmap 状态异常
            return null;
        }
    }

    /**
     * 写一个 Raw 编码的整屏更新，用于客户端不支持 Tight 时的降级。
     *
     * Raw 没有任何压缩：1280x2772x4 约 14MB/帧，局域网下也就 1~2 帧/秒。
     * 但它的价值在于"客户端不支持 Tight 时至少还能看到画面"，而不是追求性能。
     * 主流客户端（TightVNC/RealVNC/TigerVNC）都支持 Tight，这条路径基本用不到。
     *
     * 字节序说明：ServerInit 声明的像素格式是 32bpp、小端、redShift=16/greenShift=8/blueShift=0，
     * 即一个像素的值是 0x00RRGGBB，按小端写出就是 B,G,R,0 四个字节。
     * 而 Android Bitmap.getPixels 返回的 int 是 0xAARRGGBB，必须重排，
     * 不能直接 copyPixelsToBuffer（那是 R,G,B,A 的内存序，与协议不符）。
     */
    public void writeRawUpdate(DataOutputStream out, Bitmap frame) throws IOException {
        writeRawUpdate(out, frame, 32, 255, 255, 255, 16, 8, 0, false);
    }

    /**
     * 按客户端要求的像素格式写 Raw 编码的整屏更新。
     *
     * ============================ 为什么必须支持多种格式 ============================
     * 不同 VNC 客户端偏好的像素格式差异很大：
     *   - TightVNC / TigerVNC 通常用 32bpp
     *   - RealVNC Viewer(RVNC) 会请求 8bpp（256 色），且**不支持 Tight 编码**
     * 若服务端无视 SetPixelFormat 一律按 32bpp 发送，客户端会按自己的 bpp 解析，
     * 得到的是完全错乱的数据，表现为"认证通过、画面出不来、随即断开重连"。
     *
     * Raw 本身没有任何压缩，所以正确性完全取决于这里的像素排布：
     * 必须按客户端给的 red/green/blue-max 与 shift 把 8 位分量映射到对应位段。
     * =====================================================================
     *
     * @param bpp       每像素位数（8 / 16 / 32）
     * @param redMax    红色分量的最大值（如 8bpp 的 7、32bpp 的 255）
     * @param greenMax  绿色分量的最大值
     * @param blueMax   蓝色分量的最大值
     * @param redShift  红色分量在像素值中的起始位
     * @param greenShift 绿色分量的起始位
     * @param blueShift 蓝色分量的起始位
     * @param bigEndian 像素值在字节流中是否按大端排列
     */
    public void writeRawUpdate(DataOutputStream out, Bitmap frame,
                               int bpp, int redMax, int greenMax, int blueMax,
                               int redShift, int greenShift, int blueShift,
                               boolean bigEndian) throws IOException {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int bytesPerPixel = Math.max(1, bpp / 8);

        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);
        out.writeShort(1);                  //只有一个矩形，覆盖整屏
        out.writeShort(0);                  //x
        out.writeShort(0);                  //y
        out.writeShort(w);
        out.writeShort(h);
        out.writeInt(RfbConstants.ENCODING_RAW);

        int[] pixels = new int[w];
        byte[] row = new byte[w * bytesPerPixel];
        for (int y = 0; y < h; y++) {
            frame.getPixels(pixels, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int p = pixels[x];
                //取 8 位的 RGB 分量，按客户端的 max 缩放到位段上。
                //
                //必须四舍五入而不是直接整除：低 bpp 下（如 8bpp 的 max=3，每色仅 4 级）
                //截断会让浅色分量集体偏小。实测某界面主色 250 截断成 2 级、
                //而 R=255 仍是 3 级，结果整屏变成 RGB(255,170,170) 的淡红色。
                //加半个步长再除即可正确舍入。
                int r = (((p >> 16) & 0xFF) * redMax + 127) / 255;
                int g = (((p >> 8) & 0xFF) * greenMax + 127) / 255;
                int b = ((p & 0xFF) * blueMax + 127) / 255;
                int pixel = (r << redShift) | (g << greenShift) | (b << blueShift);

                int o = x * bytesPerPixel;
                if (bytesPerPixel == 1) {
                    row[o] = (byte) pixel;
                } else if (bytesPerPixel == 2) {
                    if (bigEndian) {
                        row[o] = (byte) ((pixel >> 8) & 0xFF);
                        row[o + 1] = (byte) (pixel & 0xFF);
                    } else {
                        row[o] = (byte) (pixel & 0xFF);
                        row[o + 1] = (byte) ((pixel >> 8) & 0xFF);
                    }
                } else {
                    if (bigEndian) {
                        row[o] = (byte) ((pixel >> 24) & 0xFF);
                        row[o + 1] = (byte) ((pixel >> 16) & 0xFF);
                        row[o + 2] = (byte) ((pixel >> 8) & 0xFF);
                        row[o + 3] = (byte) (pixel & 0xFF);
                    } else {
                        row[o] = (byte) (pixel & 0xFF);
                        row[o + 1] = (byte) ((pixel >> 8) & 0xFF);
                        row[o + 2] = (byte) ((pixel >> 16) & 0xFF);
                        row[o + 3] = (byte) ((pixel >> 24) & 0xFF);
                    }
                }
            }
            out.write(row);
        }
    }

    /**
     * 只编码指定区域内的一条横条（不写 FramebufferUpdate 头和矩形头）。
     *
     * 供差分传输使用：调用方已按变化区域写好矩形头，这里只产出 Tight 数据。
     * 与 {@link #encode} 的区别是不做切分——调用方给的区域本身就是一条横条。
     *
     * @return 编码结果；整块纯色时 isFill=true 且 fillRgb 有效，
     *         否则 jpegData 有效；编码失败返回 null
     */
    public Slice encodeBand(Bitmap frame, int x, int y, int w, int h) {
        if (frame == null || frame.isRecycled() || w <= 0 || h <= 0) {
            return null;
        }
        Slice slice = new Slice();
        slice.x = x;
        slice.y = y;
        slice.width = w;
        slice.height = h;

        Integer uniform = detectUniformColor(frame, y, h);
        if (uniform != null) {
            slice.isFill = true;
            slice.fillRgb = uniform;
            return slice;
        }
        slice.isFill = false;
        slice.jpegData = compressJpeg(frame, y, h);
        return slice.jpegData == null ? null : slice;
    }

    /**
     * 写出一个含指定矩形的 FramebufferUpdate（供差分使用）。
     *
     * 一次发送可有多个矩形，客户端按顺序解码。这样差分时只需一个消息头。
     */
    public void writeRegionUpdate(DataOutputStream out, List<Slice> slices) throws IOException {
        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);
        out.writeShort(slices.size());
        for (Slice slice : slices) {
            out.writeShort(slice.x);
            out.writeShort(slice.y);
            out.writeShort(slice.width);
            out.writeShort(slice.height);
            out.writeInt(RfbConstants.ENCODING_TIGHT);

            if (slice.isFill) {
                out.writeByte(RfbConstants.TIGHT_FILL);
                out.writeByte((slice.fillRgb >> 16) & 0xFF);
                out.writeByte((slice.fillRgb >> 8) & 0xFF);
                out.writeByte(slice.fillRgb & 0xFF);
            } else {
                out.writeByte(RfbConstants.TIGHT_JPEG);
                writeCompactLength(out, slice.jpegData.length);
                out.write(slice.jpegData);
            }
        }
    }

    /**
     * 按 Tight 协议写出一个 FramebufferUpdate 消息。
     *
     * 消息结构：
     *   U8  message-type = 0
     *   U8  padding
     *   U16 number-of-rectangles
     *   然后每个矩形：
     *     U16 x, U16 y, U16 w, U16 h, S32 encoding-type(=7)
     *     + Tight 数据
     *
     * Tight 数据的子类型：
     *   Fill：控制字节 0x08，后随 3 字节 TPIXEL（R, G, B）
     *   JPEG：控制字节 0x90，后随 compact length（1~3 字节），再跟 JPEG 数据
     *
     * 所有多字节整数按网络序（大端）写，DataOutputStream 默认就是大端，无需手动转换。
     */
    public void writeUpdate(DataOutputStream out, List<Slice> slices) throws IOException {
        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);                       //padding
        out.writeShort(slices.size());
        for (Slice s : slices) {
            out.writeShort(s.x);
            out.writeShort(s.y);
            out.writeShort(s.width);
            out.writeShort(s.height);
            out.writeInt(RfbConstants.ENCODING_TIGHT);

            if (s.isFill) {
                //高半字节 8 = FillCompression；低半字节 0 = 不复位 zlib 流（本项目不用 zlib）
                out.writeByte(RfbConstants.TIGHT_FILL);
                //TPIXEL：在 32bpp/24depth/RGB 各 8 位的协商下压成 3 字节 R,G,B
                out.writeByte((s.fillRgb >> 16) & 0xFF);
                out.writeByte((s.fillRgb >> 8) & 0xFF);
                out.writeByte(s.fillRgb & 0xFF);
            } else {
                //高半字节 9 = JpegCompression
                out.writeByte(RfbConstants.TIGHT_JPEG);
                writeCompactLength(out, s.jpegData.length);
                out.write(s.jpegData);
            }
        }
    }

    /**
     * 写 Tight 的 compact length（不是普通的 int32）。
     *
     * 格式（每字节最高位表示"后面还有"）：
     *   0xxxxxxx                 0 ~ 127
     *   1xxxxxxx 0yyyyyyy        128 ~ 16383
     *   1xxxxxxx 1yyyyyyy zzzzzzzz  16384 ~ 4194303
     *
     * 其中 x 是低 7 位，y 是 bit7~13，z 是 bit14~21。
     * 写错会导致客户端把 JPEG 数据当成长度字段解析，表现为画面花屏或直接断连。
     */
    private void writeCompactLength(DataOutputStream out, int len) throws IOException {
        if (len <= 0x7F) {
            out.writeByte(len & 0x7F);
        } else if (len <= 0x3FFF) {
            out.writeByte(0x80 | (len & 0x7F));
            out.writeByte((len >> 7) & 0x7F);
        } else {
            out.writeByte(0x80 | (len & 0x7F));
            out.writeByte(0x80 | ((len >> 7) & 0x7F));
            out.writeByte((len >> 14) & 0xFF);
        }
    }
}
