package com.stardust.autojs.core.recorder;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import com.stardust.autojs.core.image.capture.ScreenCapturer;
import com.stardust.util.ScreenMetrics;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 屏幕录制：把屏幕画面编码成 MP4 并分段落盘，供脚本按需开启/关闭。
 *
 * <h3>为什么不用 MediaProjection 重建 VirtualDisplay</h3>
 * 最直观的做法是照搬示例脚本「免root屏幕录制」：自己 createScreenCaptureIntent
 * 拿一个新投影、再 createVirtualDisplay 到一个 MediaRecorder 的 Surface 上。
 * 但这会**抢占**脚本截图与 VNC 正在使用的同一个 MediaProjection
 * （droidVNC-NG 抢截屏权限正是本项目当初要解决的问题）。
 * 并且 Android 14+ 限制「一个 MediaProjection 只能建一次 VirtualDisplay」，
 * 这条路在新系统上直接走不通。
 *
 * <h3>本实现的做法</h3>
 * 复用 {@link ScreenCapturer} 已经持有的那个投影，用它的
 * {@link ScreenCapturer#captureBitmapCopy()} 定时取帧，在 CPU 侧完成
 * RGBA → NV12 转换后喂给 MediaCodec 硬件编码，再由 MediaMuxer 写入 MP4。
 *
 * 数据流：ImageReader(现有) → Bitmap 副本 → 缩放 → NV12 → MediaCodec → MediaMuxer → 文件
 *
 * <h3>内存</h3>
 * 所有工作缓冲（缩放画布、NV12 数组、argb 数组）都在录制线程内**分配一次并复用**。
 * MP4 数据每帧编码完立即写入磁盘，不在内存中累积。
 * 因此内存占用是常数（约 20~30MB），与录制时长无关——录 2 小时和录 2 分钟一样。
 *
 * <h3>分段</h3>
 * MediaMuxer 只有在 stop() 时才会写入 MP4 的索引（moov box），进程被杀时
 * 最后一段会损坏、无法播放。故按 segmentMs 分段，每段独立正常收尾，
 * 崩溃最多丢失当前这一段。
 */
public class ScreenRecorder {

    private static final String TAG = "ScreenRecorder";

    /** 编码格式。H.264 是所有设备都支持的通用选择 */
    private static final String MIME_TYPE = "video/avc";

    /** 关键帧间隔（秒）。太短会显著增加体积，1 秒是画质与体积的常见折中 */
    private static final int I_FRAME_INTERVAL_SECONDS = 1;

    /** 单次编码调用的超时。1fps 下这个值远大于实际耗时，仅作兜底 */
    private static final long CODEC_TIMEOUT_US = 10_000;

    // ==================== 配置（构造后不变） ====================

    private final ScreenCapturer mCapturer;
    /** 仅用于读取屏幕旋转角，横屏时决定画面应该往哪个方向转 */
    private final Context mContext;
    private final File mDir;
    /** 单个分段文件的最长时长，到时自动切下一个文件 */
    private final long mSegmentMs;
    /** 整次录制的最长存活时长，到时自动结束。用于防止脚本异常没执行 stop() 导致无限录制 */
    private final long mMaxDurationMs;
    private final int mWidth;
    /**
     * 编码高度，构造时按竖屏比例定死。
     *
     * 不随转屏改变：改了就得分段（编码器尺寸不可变），视频会被切碎。
     * 横屏期间由 drawFrame 把画面旋转 90 度后填入这个竖向画布，
     * 既不丢清晰度，也保持整场录制是一个连续文件。
     */
    private final int mHeight;
    private final int mFps;
    private final int mBitRate;

    // ==================== 运行时状态 ====================

    /**
     * 全进程当前正在录制的实例。
     *
     * 必须做进程级单例：JS 模块里的 current 只是"每个脚本引擎一份"，
     * 多个脚本同时运行时各有各的实例，会一起调 captureBitmapCopy 抢帧、
     * 各自写文件，产出重复又残缺的分段（实测：两个脚本并发时产生 3 秒 + 2 秒的碎片）。
     * 截屏器本身也是全进程共享的，同一时刻只该有一个消费者在编码。
     */
    private static volatile ScreenRecorder sActive;

    private volatile boolean mRecording = false;
    private volatile String mLastError;
    private Thread mThread;
    private final AtomicBoolean mStopRequested = new AtomicBoolean(false);

    /** 本次录制已产出的分段文件。CopyOnWriteArrayList：录制线程写、调用方随时读 */
    private final List<File> mFiles = new CopyOnWriteArrayList<>();

    /**
     * @param capturer      共享的截屏器，通常来自 images.getScreenCapturer()。
     *                      必须与脚本截图用的是同一个实例，否则会另起投影抢占权限
     * @param context       用于读取屏幕旋转角（横屏时把画面转向竖置，见 drawFrame）
     * @param dir           分段文件的输出目录，不存在会自动创建
     * @param segmentMs     单段时长（毫秒）；<=0 表示不分段，整场录一个文件
     * @param maxDurationMs 最长录制时长（毫秒）；<=0 表示不限
     * @param width         目标宽度，高度按屏幕比例推算
     * @param fps           目标帧率
     * @param bitRate       视频码率（bps）
     */
    public ScreenRecorder(ScreenCapturer capturer, Context context, File dir,
                          long segmentMs, long maxDurationMs,
                          int width, int fps, int bitRate) {
        mCapturer = capturer;
        mContext = context;
        mDir = dir;
        mSegmentMs = segmentMs;
        mMaxDurationMs = maxDurationMs;
        mWidth = width;
        mFps = Math.max(1, fps);
        mBitRate = bitRate;

        //高度按屏幕宽高比推算，保持画面不变形。
        //注意这里只是编码尺寸，SurfaceFlinger 侧仍是全屏合成，
        //缩放由我们在 CPU 侧用 Canvas 完成（见 recordLoop）。
        //
        //必须用 ScreenMetrics 读设备物理尺寸，**不能**靠 captureBitmapCopy() 探测：
        //后者在画面静止时返回 null（VirtualDisplay 只在源屏幕重新合成时产帧），
        //而录制通常就在画面静止时开始，探测必然失败、退回写死的默认比例，
        //结果就是视频被压扁（实测：1280x2772 的机器录成 540x960）。
        int screenW = ScreenMetrics.getDeviceScreenWidth();
        int screenH = ScreenMetrics.getDeviceScreenHeight();
        if (screenW <= 0 || screenH <= 0) {
            //ScreenMetrics 尚未初始化（极早期调用），退回常见比例并记日志
            Log.w(TAG, "无法读取屏幕尺寸，按 1080x1920 计算比例");
            screenW = 1080;
            screenH = 1920;
        }
        //固定按竖屏比例算高度。脚本挂机跑任务时几乎都是竖屏，
        //固定比例才能保证整场录制是一个连续视频（编码器尺寸不可中途改变）
        int shortSide = Math.min(screenW, screenH);
        int longSide = Math.max(screenW, screenH);
        mHeight = Math.max(2, Math.round((float) mWidth * longSide / Math.max(1, shortSide)) / 2 * 2);
        Log.d(TAG, "屏幕 " + screenW + "x" + screenH + "，编码尺寸 " + mWidth + "x" + mHeight);
    }

    /**
     * 开始录制。
     *
     * 需要调用方已持有截屏权限（脚本通常启动时已 requestScreenCapture 过）。
     * 本方法不弹授权窗口——后台无法拉起系统的授权 Activity。
     *
     * @return true 表示录制线程已启动
     */
    public synchronized boolean start() {
        if (mRecording) {
            return true;
        }
        //进程级单例：已有别的实例在录就先停掉它。
        //为什么不直接拒绝——脚本之间互相不知道对方存在，拒绝会让"先跑的那个"
        //一直霸占，后跑的脚本录不到自己的过程。停掉旧的、由新的接管，
        //更符合"我正在跑任务，我要录这一段"的直觉。
        ScreenRecorder active = sActive;
        if (active != null && active != this && active.isRecording()) {
            Log.w(TAG, "检测到另一个录屏实例在运行，先停止它（多脚本并发时只会保留最新的一段）");
            try {
                active.stop();
            } catch (Throwable t) {
                Log.w(TAG, "停止旧录屏实例失败: " + t);
            }
        }
        if (mCapturer == null || !mCapturer.isAvailable()) {
            mLastError = "无可用截屏权限，请先 requestScreenCapture()";
            Log.w(TAG, mLastError);
            return false;
        }
        if (!mDir.exists() && !mDir.mkdirs()) {
            mLastError = "无法创建目录: " + mDir.getAbsolutePath();
            Log.w(TAG, mLastError);
            return false;
        }

        mFiles.clear();
        mLastError = null;
        mStopRequested.set(false);
        mRecording = true;
        sActive = this;

        mThread = new Thread(this::recordLoop, "screen-recorder");
        mThread.setDaemon(true);
        mThread.start();
        Log.i(TAG, "开始录制 " + mWidth + "x" + mHeight + " " + mFps + "fps -> " + mDir);
        return true;
    }

    /**
     * 停止录制并等待最后一帧写完。
     *
     * @return 本次产出的分段文件路径（可能为空）
     */
    public synchronized List<String> stop() {
        if (!mRecording && mThread == null) {
            return filePaths();
        }
        mStopRequested.set(true);
        Thread t = mThread;
        if (t != null) {
            try {
                //给编码器收尾（写入 moov 索引）留出时间。1 秒足够，
                //超时也不再等，避免脚本因录制卡住而无法退出
                t.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mThread = null;
        }
        mRecording = false;
        Log.i(TAG, "录制已停止，共 " + mFiles.size() + " 段");
        return filePaths();
    }

    public boolean isRecording() {
        return mRecording;
    }

    /** 最近一次失败原因，正常时为 null */
    public String getLastError() {
        return mLastError;
    }

    /** 已产出的分段文件路径 */
    public List<String> getFiles() {
        return filePaths();
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    private List<String> filePaths() {
        List<String> paths = new ArrayList<>(mFiles.size());
        for (File f : mFiles) {
            paths.add(f.getAbsolutePath());
        }
        return paths;
    }

    // ==================== 录制主循环 ====================

    private void recordLoop() {
        final long startTime = System.currentTimeMillis();
        long segmentStart = startTime;
        Segment segment = null;

        final int frameIntervalMs = Math.max(1, 1000 / mFps);

        //诊断计数：用于排查"录制了但没画面"的情况
        int nullFrames = 0;
        long capturedFrames = 0;

        //所有工作缓冲都在循环外分配一次并复用。
        //这是内存恒定的关键：每帧只做"读入-转换-写出"，不产生新的长期对象。
        //编码尺寸整场固定（见 mHeight 的注释），故缓冲也只需分配一次
        Bitmap scaled = null;
        int[] argb = null;
        byte[] nv12 = null;
        Canvas canvas = null;
        Paint paint = null;
        //复用的绘制目标矩形，避免每帧 new
        Rect dstRect = new Rect();

        try {
            //FILTER_BITMAP_FLAG：缩放时做双线性插值。目标是低分辨率复盘，
            //这个质量足够，且由 Skia 在 native 层完成，开销很小
            paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            scaled = Bitmap.createBitmap(mWidth, mHeight, Bitmap.Config.ARGB_8888);
            canvas = new Canvas(scaled);
            argb = new int[mWidth * mHeight];
            nv12 = new byte[mWidth * mHeight * 3 / 2];

            while (!mStopRequested.get()) {
                long now = System.currentTimeMillis();

                //最长存活保护：脚本异常没执行到 stop() 时，到点自动收尾
                if (mMaxDurationMs > 0 && now - startTime >= mMaxDurationMs) {
                    Log.i(TAG, "达到最长录制时长 " + mMaxDurationMs + "ms，自动停止");
                    break;
                }

                //分段：到时间就关掉当前段、开新段
                if (segment == null || (mSegmentMs > 0 && now - segmentStart >= mSegmentMs)) {
                    if (segment != null) {
                        segment.close();
                        segment = null;
                    }
                    segment = new Segment();
                    if (!segment.open()) {
                        mLastError = "编码器初始化失败";
                        break;
                    }
                    segmentStart = now;
                }

                //取帧。画面静止时 VirtualDisplay 不产新帧，返回 null 属正常，
                //直接跳过这一轮即可——不写帧，视频里表现为定格。
                Bitmap frame = mCapturer.captureBitmapCopy();
                if (frame == null) {
                    nullFrames++;
                    if (nullFrames % 30 == 1) {
                        //每 30 次（默认 1fps 下约 30 秒）提示一次，避免刷屏。
                        //长时间全是 null 通常意味着熄屏或投影失效。
                        //用 d 级：正常静止画面也会短暂取不到帧，w 级过于扰人
                        Log.d(TAG, "连续 " + nullFrames + " 次取不到帧（熄屏或投影失效？）");
                    }
                    sleepQuietly(frameIntervalMs);
                    continue;
                }
                nullFrames = 0;
                capturedFrames++;

                //注意：这里**不**因转屏而切换分段或改变编码尺寸。
                //
                //曾经尝试过"检测到转屏就关掉当前分段、按新比例重建编码器"，
                //结果是用户每转一次手机就切出一段视频（实测 3 秒 + 2 秒的碎片），
                //复盘时得一个个文件打开，非常难用。
                //
                //改为固定竖屏比例的画布：横屏期间把画面旋转 90 度后填入
                //（见 drawFrame），既不切碎视频，也不像缩小居中那样损失清晰度。
                //代价是横屏那段画面侧置，观看时需把手机横过来。
                //要横屏也"正着"且清晰，只能让调用方在转屏前后各 stop/start 一次。

                try {
                    //每帧先把画布刷黑，再往上画。
                    //
                    //必须每帧刷，不能只在开始时刷一次：源图尺寸变化后（如转屏），
                    //新帧按新比例绘制会更小，旧帧残留在外围，表现为"黑边位置
                    //显示的是上一帧的画面"。这个 bug 在实测中出现过。
                    //540x1168 的整幅填充由 Skia 完成，1fps 下开销可忽略。
                    canvas.drawColor(android.graphics.Color.BLACK);
                    //源图朝向与画布朝向由尺寸自动判定；不一致时旋转 90 度
                    drawFrame(canvas, frame, scaled.getWidth(), scaled.getHeight(), paint, dstRect);
                } finally {
                    frame.recycle();
                }

                rgbaToNv12(scaled, argb, nv12);
                //pts 用相对本段起点的时间，单位微秒。取不到帧时 pts 会跳跃，
                //这正是我们想要表达的"这段时间没有画面"
                long ptsUs = (System.currentTimeMillis() - segmentStart) * 1000L;
                segment.encode(nv12, nv12.length, ptsUs);

                sleepQuietly(frameIntervalMs);
            }
        } catch (Throwable t) {
            //抓 Throwable：MediaCodec 在异常状态下可能抛 Error，
            //录制失败不应该把脚本带崩
            Log.e(TAG, "录制循环异常: " + t, t);
            mLastError = String.valueOf(t);
        } finally {
            if (segment != null) {
                segment.close();
            }
            if (scaled != null && !scaled.isRecycled()) {
                scaled.recycle();
            }
            mRecording = false;
            Log.i(TAG, "录制循环结束，产出 " + mFiles.size() + " 段，共取到 " + capturedFrames + " 帧");
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 把源图绘制到画布上。
     *
     * 分两种情况：
     *
     * <b>方向一致</b>（源竖屏 / 画布竖屏）：等比缩放居中，四周补黑边（letterbox）。
     * 正常情况下源图与目标比例相同（都来自设备物理分辨率），黑边为 0，
     * 效果等同整幅拉伸。
     *
     * <b>方向不一致</b>（录制中途转成横屏）：把源图**旋转 90 度**再绘制，
     * 让它以竖向姿态填满画布。
     *
     * 为什么旋转而不是像之前那样缩到画布中间：
     * 横屏源图 2772x1280 塞进 540x1168 的竖画布，按"装得下"算只能画到 540x249，
     * 面积只剩 1/5，复盘时基本看不清内容。旋转 90 度后可以画到约 540x1168，
     * 清晰度提升近 5 倍。旋转本身只是给 Skia 设个变换矩阵，与缩放由同一次
     * 矩阵运算完成，CPU 开销可忽略。
     *
     * 代价：视频里这一段画面是侧着的，观看时需要把手机横过来或歪头。
     * 相比"看得清但要歪头"和"正着但看不清"，复盘场景下前者更有用。
     *
     * 旋转方向由屏幕实际的 rotation 决定——用户可能左侧朝下也可能右侧朝下，
     * 转错方向画面会倒过来，所以不能写死 90 度。
     *
     * 复用传入的 dstRect，避免每帧 new。
     */
    private void drawFrame(Canvas canvas, Bitmap src, int dstW, int dstH, Paint paint, Rect dst) {
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return;
        }

        boolean srcLandscape = srcW > srcH;
        boolean dstLandscape = dstW > dstH;

        if (srcLandscape != dstLandscape) {
            //方向不一致 → 旋转 90 度后绘制
            float degrees = rotationDegrees();
            canvas.save();
            //绕画布中心旋转。注意：旋转之后 drawBitmap 的 dst 矩形仍然用
            //**旋转前**的坐标系表达，这点最容易写错——按"交换后的尺寸"算偏移
            //会导致画面被推到角落并大面积裁掉（实测踩过）。
            canvas.rotate(degrees, dstW / 2f, dstH / 2f);

            //缩放比：源图的长边对齐画布的长边、短边对齐短边
            int canvasLong = Math.max(dstW, dstH);
            int canvasShort = Math.min(dstW, dstH);
            int srcLong = Math.max(srcW, srcH);
            int srcShort = Math.min(srcW, srcH);
            float scale = Math.min((float) canvasLong / srcLong,
                    (float) canvasShort / srcShort);

            //关键：在旋转前的坐标系里，矩形要按"横躺"来摆——
            //源图长边(srcW)转过去后落在垂直方向，所以坐标系的宽取它的缩放值；
            //源图短边(srcH)转过去后落在水平方向，坐标系的高取它的缩放值。
            //这样旋转 90 度后正好铺满画布，且四边不越界。
            int rectW = Math.round(srcW * scale);
            int rectH = Math.round(srcH * scale);
            int left = (dstW - rectW) / 2;
            int top = (dstH - rectH) / 2;
            dst.set(left, top, left + rectW, top + rectH);
            canvas.drawBitmap(src, null, dst, paint);
            canvas.restore();
            return;
        }

        //方向一致 → 等比缩放居中，四周留黑边
        float scale = Math.min((float) dstW / srcW, (float) dstH / srcH);
        int drawW = Math.round(srcW * scale);
        int drawH = Math.round(srcH * scale);
        int left = (dstW - drawW) / 2;
        int top = (dstH - drawH) / 2;
        dst.set(left, top, left + drawW, top + drawH);
        canvas.drawBitmap(src, null, dst, paint);
    }

    /**
     * 当前应旋转的角度（顺时针为正）。
     *
     * ROTATION_90 表示屏幕内容相对自然方向顺时针转了 90 度，此时要把横屏画面
     * 转回正立需要顺时针再转 90 度；ROTATION_270 则相反。
     * 读不到时按 90 度处理——即使方向反了，画面也只是倒置，仍远好过缩小不可辨。
     */
    private float rotationDegrees() {
        try {
            if (mContext == null) {
                return 90f;
            }
            DisplayManager dm =
                    (DisplayManager) mContext.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                return 90f;
            }
            Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) {
                return 90f;
            }
            //ROTATION_270 时反向转，否则顺时针转 90 度。
            //降为 verbose：横屏期间每帧都会走到这里，info 级会把日志刷满
            int rotation = display.getRotation();
            Log.v(TAG, "屏幕旋转角 rotation=" + rotation);
            return rotation == Surface.ROTATION_270 ? -90f : 90f;
        } catch (Throwable t) {
            Log.w(TAG, "读取屏幕旋转角失败: " + t);
            return 90f;
        }
    }

    /**
     * ARGB_8888 的 Bitmap → NV12（YUV420SemiPlanar）。
     *
     * 布局：先是整幅 Y 平面（w*h），再是交错的 UV 平面（(w/2)*(h/2)*2 字节，U V U V ...）。
     *
     * 用 BT.601 整数近似公式。相对于浮点实现，整数版在移动端快数倍，
     * 而目标是低分辨率复盘，色彩精度差异不可见。
     *
     * @param src  已缩放到目标尺寸的位图，尺寸必须等于编码尺寸
     * @param argb 复用的像素缓冲，长度需 >= w*h
     * @param out  复用的 NV12 缓冲，长度需 >= w*h*3/2
     */
    private static void rgbaToNv12(Bitmap src, int[] argb, byte[] out) {
        final int w = src.getWidth();
        final int h = src.getHeight();
        final int frameSize = w * h;

        src.getPixels(argb, 0, w, 0, 0, w, h);

        // Y 平面：逐像素
        int di = 0;
        for (int i = 0; i < frameSize; i++) {
            int c = argb[i];
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            //Y = 0.299R + 0.587G + 0.114B，放大 256 倍取整后需要 +16 的偏移（有限范围 video range）
            int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            out[di++] = (byte) (y < 0 ? 0 : (y > 255 ? 255 : y));
        }

        // UV 平面：2x2 取平均后交错写入
        for (int y = 0; y < h; y += 2) {
            int row0 = y * w;
            int row1 = (y + 1 < h ? y + 1 : y) * w;
            for (int x = 0; x < w; x += 2) {
                int x1 = (x + 1 < w ? x + 1 : x);

                int c00 = argb[row0 + x];
                int c01 = argb[row0 + x1];
                int c10 = argb[row1 + x];
                int c11 = argb[row1 + x1];

                int r = (((c00 >> 16) & 0xFF) + ((c01 >> 16) & 0xFF)
                        + ((c10 >> 16) & 0xFF) + ((c11 >> 16) & 0xFF)) >> 2;
                int g = (((c00 >> 8) & 0xFF) + ((c01 >> 8) & 0xFF)
                        + ((c10 >> 8) & 0xFF) + ((c11 >> 8) & 0xFF)) >> 2;
                int b = ((c00 & 0xFF) + (c01 & 0xFF) + (c10 & 0xFF) + (c11 & 0xFF)) >> 2;

                //U = -0.169R - 0.331G + 0.5B + 128
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                //V = 0.5R - 0.419G - 0.081B + 128
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;

                out[di++] = (byte) (u < 0 ? 0 : (u > 255 ? 255 : u));
                out[di++] = (byte) (v < 0 ? 0 : (v > 255 ? 255 : v));
            }
        }
    }

    // ==================== 单个分段 ====================

    /**
     * 一个分段文件对应一套独立的 MediaCodec + MediaMuxer。
     *
     * 为什么分段时重建编码器而不是复用：
     * MP4 每段都要从关键帧开始，否则开头会花屏。复用编码器需要精确控制
     * 「请求关键帧 → 等它输出 → 挂到新 muxer」的时序，容易出错。
     * 而 10 分钟才切一次，重建编码器的几十毫秒开销完全可以忽略。
     */
    private final class Segment {

        private MediaCodec mCodec;
        private MediaMuxer mMuxer;
        private int mTrackIndex = -1;
        private boolean mMuxerStarted = false;
        /** 是否真的写入过视频帧。用于区分"正常分段"与"open() 失败产生的空文件" */
        private boolean mHasWritten = false;
        private File mFile;
        /** 本段开始时刻，关闭时用它和结束时刻一起生成「开始-结束」文件名 */
        private final long mStartMs = System.currentTimeMillis();
        private final MediaCodec.BufferInfo mBufferInfo = new MediaCodec.BufferInfo();

        /** 文件名时间戳格式：精确到秒，便于一眼看出这段录的是哪段时间 */
        private final SimpleDateFormat mNameFormat =
                new SimpleDateFormat("MMdd_HHmmss", Locale.getDefault());

        /** 打开这一段的编码器与封装器 */
        boolean open() {
            try {
                mFile = newFile();
                MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, mWidth, mHeight);
                format.setInteger(MediaFormat.KEY_BIT_RATE, mBitRate);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, mFps);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS);

                //优先用 NV12（SemiPlanar），绝大多数硬件编码器支持。
                //个别设备只认 Planar 或 Flexible，这里按顺序试，
                //configure 失败就换下一种——比在代码里硬编码某个格式更耐设备差异
                int[] candidates = new int[]{
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                };
                Exception lastError = null;
                for (int colorFormat : candidates) {
                    try {
                        MediaCodec codec = MediaCodec.createEncoderByType(MIME_TYPE);
                        boolean ok = tryConfigure(codec, format, colorFormat);
                        if (!ok) {
                            codec.release();
                            continue;
                        }
                        mCodec = codec;
                        break;
                    } catch (Exception e) {
                        lastError = e;
                    }
                }
                if (mCodec == null) {
                    throw new IllegalStateException("没有可用的 YUV420 编码格式", lastError);
                }

                mCodec.start();
                mMuxer = new MediaMuxer(mFile.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                Log.d(TAG, "新分段: " + mFile.getName());
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "分段初始化失败: " + t, t);
                close();
                return false;
            }
        }

        /**
         * 尝试用指定颜色格式配置编码器。
         * COLOR_FormatYUV420Flexible 在某些实现上是"任意布局"的语义，
         * 直接配也可能失败，所以统一用 try-catch 判定而不是查 capability 列表。
         */
        private boolean tryConfigure(MediaCodec codec, MediaFormat format, int colorFormat)
                throws Exception {
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return true;
        }

        /** 喂一帧 NV12 数据并取走已编码的输出 */
        void encode(byte[] data, int size, long ptsUs) {
            if (mCodec == null) {
                return;
            }
            try {
                int inIndex = mCodec.dequeueInputBuffer(CODEC_TIMEOUT_US);
                if (inIndex >= 0) {
                    ByteBuffer buffer = mCodec.getInputBuffer(inIndex);
                    if (buffer != null) {
                        buffer.clear();
                        int copy = Math.min(size, buffer.capacity());
                        buffer.put(data, 0, copy);
                        mCodec.queueInputBuffer(inIndex, 0, copy, ptsUs, 0);
                    }
                }
                drain(false);
            } catch (Throwable t) {
                Log.w(TAG, "编码单帧失败: " + t);
            }
        }

        /**
         * 取走编码器已产出的数据写入 muxer。
         *
         * @param endOfStream 是否处于收尾阶段。收尾时最多等 {@link #DRAIN_END_TIMEOUT_MS}，
         *                    而不是无限等待——编码器在异常状态下可能永远不吐 END_OF_STREAM，
         *                    无限等会把录制线程永久挂死，进而让 stop() 超时、
         *                    下次 start() 也起不来
         */
        private void drain(boolean endOfStream) {
            if (mCodec == null) {
                return;
            }
            final long deadline = System.currentTimeMillis() + DRAIN_END_TIMEOUT_MS;
            while (true) {
                int outIndex = mCodec.dequeueOutputBuffer(mBufferInfo, CODEC_TIMEOUT_US);
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!endOfStream) {
                        break;
                    }
                    //收尾阶段继续等一会儿，但必须有上限
                    if (System.currentTimeMillis() > deadline) {
                        Log.w(TAG, "等待编码器收尾超时，放弃剩余输出");
                        break;
                    }
                    continue;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (mMuxerStarted) {
                        throw new IllegalStateException("输出格式重复变更");
                    }
                    mTrackIndex = mMuxer.addTrack(mCodec.getOutputFormat());
                    mMuxer.start();
                    mMuxerStarted = true;
                } else if (outIndex >= 0) {
                    ByteBuffer buffer = mCodec.getOutputBuffer(outIndex);
                    if (buffer != null) {
                        //CODEC_CONFIG 是 SPS/PPS 等配置数据，MediaMuxer 已在
                        //addTrack 时从 OutputFormat 里取走，这里必须跳过，
                        //否则会被当作视频帧写进去造成花屏
                        if ((mBufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            mBufferInfo.size = 0;
                        }
                        if (mBufferInfo.size > 0 && mMuxerStarted) {
                            buffer.position(mBufferInfo.offset);
                            buffer.limit(mBufferInfo.offset + mBufferInfo.size);
                            mMuxer.writeSampleData(mTrackIndex, buffer, mBufferInfo);
                            mHasWritten = true;
                        }
                    }
                    mCodec.releaseOutputBuffer(outIndex, false);
                    if ((mBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        }

        /** 收尾阶段排空编码器的最长等待，超时即放弃剩余输出 */
        private static final long DRAIN_END_TIMEOUT_MS = 1500;

        /** 收尾：排空编码器、写 MP4 索引、释放资源 */
        void close() {
            if (mCodec != null) {
                //必须先告诉编码器「输入结束了」，否则它永远不会吐出 END_OF_STREAM，
                //drain 只能等到超时才退出。之前漏了这一步，导致线程永久卡住
                try {
                    int inIndex = mCodec.dequeueInputBuffer(CODEC_TIMEOUT_US);
                    if (inIndex >= 0) {
                        mCodec.queueInputBuffer(inIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "发送结束标志失败: " + t);
                }
                try {
                    drain(true);
                } catch (Throwable t) {
                    Log.w(TAG, "排空编码器失败: " + t);
                }
                try {
                    mCodec.stop();
                } catch (Throwable ignored) {
                    //已处于异常状态
                }
                try {
                    mCodec.release();
                } catch (Throwable ignored) {
                    //同上
                }
                mCodec = null;
            }
            if (mMuxer != null) {
                try {
                    //没写过任何帧就 stop() 会抛异常，故先判断
                    if (mMuxerStarted) {
                        mMuxer.stop();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "关闭 muxer 失败: " + t);
                }
                try {
                    mMuxer.release();
                } catch (Throwable ignored) {
                    //同上
                }
                mMuxer = null;
            }
            if (mFile != null) {
                //muxer 关闭后才重命名：文件句柄已释放，改名才安全
                File done = mFile;
                mFile = null;
                long size = done.length();
                if (mHasWritten && size > 0) {
                    File named = finalizeName(done);
                    //记录最终文件名，stop() 返回给脚本的就是它
                    mFiles.add(named);
                    Log.d(TAG, "分段完成: " + named.getName() + " (" + size + " bytes)");
                } else {
                    //一帧都没写进去（编码器初始化失败，或整段期间画面都没更新）。
                    //留着只会是一个打不开的空 mp4，删掉免得复盘时混淆。
                    //d 级：画面长时间静止时属正常现象，不算告警
                    Log.d(TAG, "分段无有效帧，删除: " + done.getName());
                    //noinspection ResultOfMethodCallIgnored
                    done.delete();
                }
            }
        }

        /** 生成本段的临时文件名。录制中用开始时间戳，关闭时会重命名为「开始-结束」 */
        private File newFile() {
            String stamp = mNameFormat.format(new Date(mStartMs));
            File f = new File(mDir, "rec_" + stamp + ".mp4.part");
            //同一秒内可能连开两段（分段极短时），加后缀避免覆盖
            int i = 1;
            while (f.exists()) {
                f = new File(mDir, "rec_" + stamp + "_" + i + ".mp4.part");
                i++;
            }
            return f;
        }

        /**
         * 把临时文件重命名成「开始-结束」，让文件名本身体现录制的起止时间。
         *
         * 结束时才改名是必然的：文件名要写结束时刻，而那时才知道。
         * 用 .part 后缀给临时文件，好处是录制中途进程被杀时，
         * 用户一眼能看出"这是没来得及收尾的残缺分段"，不会误以为是完整视频。
         *
         * @param done 已正常收尾的原始临时文件
         * @return 重命名后的文件；重命名失败则返回原文件
         */
        private File finalizeName(File done) {
            try {
                String start = mNameFormat.format(new Date(mStartMs));
                String end = mNameFormat.format(new Date(System.currentTimeMillis()));
                //时长也写进去，方便一眼判断这段录了多久
                long seconds = Math.max(0, (System.currentTimeMillis() - mStartMs) / 1000);
                String duration = String.format(Locale.getDefault(), "%02d分%02d秒",
                        seconds / 60, seconds % 60);

                File target = new File(mDir, "rec_" + start + "-" + end + "_" + duration + ".mp4");
                int i = 1;
                while (target.exists()) {
                    target = new File(mDir,
                            "rec_" + start + "-" + end + "_" + duration + "_" + i + ".mp4");
                    i++;
                }
                if (done.renameTo(target)) {
                    return target;
                }
            } catch (Throwable t) {
                Log.w(TAG, "重命名分段失败: " + t);
            }
            return done;
        }
    }
}
