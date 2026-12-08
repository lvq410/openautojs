package org.autojs.autojs.vnc;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.PowerManager;
import android.util.Log;

import com.stardust.autojs.core.image.capture.ScreenCapturer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * 处理单个 VNC 客户端连接：握手 → 认证 → 消息循环 → 按需推帧。
 *
 * 每条连接独占一个线程，读客户端消息与编码推帧都在这个线程里串行完成。
 * 这样最省事，也天然避免了同一连接的并发写问题。
 *
 * ============================ 帧推送模型 ============================
 * RFB 是客户端驱动的：客户端发 FramebufferUpdateRequest，服务器才回一帧。
 * 本项目不做"服务器主动推"，因为客户端在等待响应期间不会发下一个请求，
 * 主动推反而会破坏这个节拍。
 *
 * 关键取舍——**画面无变化时不响应**：
 * VirtualDisplay 只在屏幕重新合成时才产帧，画面静止时 captureBitmapCopy() 持续返回 null。
 * 此时不回 FramebufferUpdate 是标准行为：客户端会一直挂着等待，
 * 一旦画面有变化，下一个（或当前挂起的）请求就会得到响应。
 * 如果无变化也回一个空更新，客户端会立刻发新请求，形成忙循环把 CPU 打满。
 * ==================================================================
 */
public class RfbConnection implements Runnable {

    private static final String TAG = "VncConnection";

    /**
     * 消息循环的读超时（毫秒）。
     * 既不能太长（画面静止时会延迟响应更新请求），也不能太短（频繁空转耗电）。
     * 250ms 在"静止时最多延迟 1/4 秒出帧"和"每秒醒 4 次"之间取得平衡。
     */
    private static final int READ_TIMEOUT_MS = 250;

    /**
     * 读取一条消息内部字段时的超时（毫秒）。
     * 比 READ_TIMEOUT_MS 宽松得多：一旦确认有消息在传输，就必须读完整，
     * 否则流会错位、后续所有解析都失效。
     */
    private static final int MESSAGE_TIMEOUT_MS = 30_000;

    private final Context mContext;
    private final Socket mSocket;
    private final ScreenCapturer mCapturer;
    private final String mPassword;
    private final int mDeviceWidth;
    private final int mDeviceHeight;
    private final int mJpegQuality;
    private final int mSliceCount;

    private volatile boolean mRunning = true;

    /**
     * 客户端是否声明支持 Tight 编码。
     * 默认 false：在收到 SetEncodings 之前，任何编码假设都可能导致客户端解析失败。
     * 主流客户端连上后都会立刻发 SetEncodings 声明 Tight，走不到降级路径。
     */
    private boolean mSupportsTight = false;

    /**
     * 客户端是否声明支持 Hextile 编码。
     * Hextile 是不支持 Tight 的客户端（如 RealVNC Viewer）的最佳选择：
     * 16x16 分块 + 纯色块压缩，对手机 UI 效果很好。
     */
    private boolean mSupportsHextile = false;

    /** Hextile 编码器，首次用到时按当前像素格式创建；像素格式变更时置空重建 */
    private HextileEncoder mHextileEncoder;

    /**
     * 上一帧的像素快照，用于差分传输。
     *
     * 为什么要做差分：客户端（尤其是不支持 Tight 的 RealVNC Viewer）每次都请求整屏，
     * 而手机画面通常只有小部分在变（状态栏时间、刚点击的按钮）。
     * 实测整屏 32bpp Hextile 仍要 2.4MB/帧，而"只有状态栏变化"时差分后仅几十 KB。
     */
    private int[] mPrevPixels;
    private int mPrevWidth, mPrevHeight;
    /**
     * 复用的"当前帧"像素缓冲，见 {@link #computeChangedBands}。
     *
     * 独立于 mPrevPixels 保留：比较完成后 cur 要成为下一轮的基准，
     * 但基准不能直接指向下一轮的 cur 缓冲（否则会被覆盖）。所以这里持有
     * 一块可复用的 scratch，每帧把像素读进来比较，比较完把引用交给 mPrevPixels，
     * 下一帧再分配/复用另一块。两块交替使用即可避免每帧一次 8.9MB 的分配
     * （1080x2160 的 int[] = 8.9MB，10fps 下是 89MB/s 的分配速率）。
     */
    private int[] mCurPixels;

    /**
     * 当前使用的像素格式。默认与服务端在 ServerInit 中宣告的一致（32bpp 真彩色），
     * 客户端可通过 SetPixelFormat 覆盖。
     *
     * 必须真正遵守客户端的选择：实测 RealVNC Viewer 会请求 8bpp，
     * 若服务端仍按 32bpp 发送，客户端按 8bpp 解析会得到完全错乱的数据，
     * 表现为"连上后立刻断开重连"。
     */
    private PixelFormat mPixelFormat = new PixelFormat(
            RfbConstants.PIXEL_BPP, RfbConstants.PIXEL_DEPTH,
            RfbConstants.PIXEL_BIG_ENDIAN, RfbConstants.PIXEL_TRUE_COLOR,
            RfbConstants.PIXEL_RED_MAX, RfbConstants.PIXEL_GREEN_MAX, RfbConstants.PIXEL_BLUE_MAX,
            RfbConstants.PIXEL_RED_SHIFT, RfbConstants.PIXEL_GREEN_SHIFT, RfbConstants.PIXEL_BLUE_SHIFT);

    /** RFB 的 PIXEL_FORMAT 结构（16 字节） */
    private static class PixelFormat {
        final int bitsPerPixel;
        final int depth;
        final boolean bigEndian;
        final boolean trueColor;
        final int redMax, greenMax, blueMax;
        final int redShift, greenShift, blueShift;

        PixelFormat(int bpp, int depth, boolean bigEndian, boolean trueColor,
                    int redMax, int greenMax, int blueMax,
                    int redShift, int greenShift, int blueShift) {
            this.bitsPerPixel = bpp;
            this.depth = depth;
            this.bigEndian = bigEndian;
            this.trueColor = trueColor;
            this.redMax = redMax;
            this.greenMax = greenMax;
            this.blueMax = blueMax;
            this.redShift = redShift;
            this.greenShift = greenShift;
            this.blueShift = blueShift;
        }

        int bytesPerPixel() {
            return Math.max(1, bitsPerPixel / 8);
        }
    }

    /** 上一帧的缓存，用于首帧未就绪时兜底 */
    private Bitmap mLastFrame;

    /** 连接期间持有，用于保持屏幕常亮。客户端断开时释放。 */
    private PowerManager.WakeLock mWakeLock;

    public RfbConnection(Context context, Socket socket, ScreenCapturer capturer, String password,
                         int deviceWidth, int deviceHeight, int jpegQuality, int sliceCount) {
        mContext = context;
        mSocket = socket;
        mCapturer = capturer;
        mPassword = password;
        mDeviceWidth = deviceWidth;
        mDeviceHeight = deviceHeight;
        mJpegQuality = jpegQuality;
        mSliceCount = sliceCount;
    }

    public void stop() {
        mRunning = false;
        try {
            mSocket.close();
        } catch (IOException ignored) {
            //关闭时的异常无需处理
        }
    }

    @Override
    public void run() {
        DataInputStream in = null;
        DataOutputStream out = null;
        try {
            mSocket.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(mSocket.getInputStream(), 16 * 1024));
            out = new DataOutputStream(new BufferedOutputStream(mSocket.getOutputStream(), 64 * 1024));

            if (!handshake(in, out)) {
                Log.w(TAG, "握手或认证失败，断开 " + mSocket.getRemoteSocketAddress());
                return;
            }
            Log.i(TAG, "客户端已连接: " + mSocket.getRemoteSocketAddress());

            //有客户端连上时点亮屏幕。
            //
            //原因：VirtualDisplay 只在屏幕点亮、有内容合成时才产帧，
            //熄屏状态下 captureBitmapCopy() 一直返回 null，远端就是一片黑，
            //用户根本看不到手机当前是什么状态（哪怕只是锁屏界面）。
            //
            //只亮屏、不解锁——解锁需要密码，App 无从得知。锁屏界面本身也是有效画面，
            //用户看到之后可以用 VNC 的按键注入（我们的 KeyEvent 映射里有 back/home）
            //或直接在锁屏上操作。真要解锁得由用户在手机端或脚本里处理。
            wakeUpScreen();

            //握手完成后切到 250ms 读超时。
            //这不是"连接超时"，而是让 read() 周期性返回，好让消息循环有机会
            //去响应挂起的画面更新请求（画面静止时不会有新消息，只能靠超时唤醒）。
            //详见 servePendingRequest 的注释。
            mSocket.setSoTimeout(READ_TIMEOUT_MS);

            messageLoop(in, out);
        } catch (EOFException e) {
            Log.i(TAG, "客户端断开: " + mSocket.getRemoteSocketAddress());
        } catch (IOException e) {
            if (mRunning) {
                Log.w(TAG, "连接异常: " + e);
            }
        } finally {
            releaseWakeLock();   //客户端断开后不再需要保持屏幕常亮
            releaseLastFrame();
            closeQuietly(in, out, mSocket);
        }
    }

    // ==================== 握手与认证 ====================

    /**
     * 完成版本协商、认证、ClientInit/ServerInit。
     *
     * 流程（RFC 6143 §7.1）：
     *   S→C 版本 → C→S 版本 → S→C 安全类型列表 → C→S 选择 →
     *   （VNC Auth 时）S→C challenge → C→S response → S→C 认证结果 →
     *   C→S ClientInit → S→C ServerInit
     *
     * @return 认证是否通过
     */
    private boolean handshake(DataInputStream in, DataOutputStream out) throws IOException {
        //1. 版本协商。客户端可能回更低的版本，本项目按 3.8 流程处理
        out.write(RfbConstants.VERSION_3_8.getBytes("US-ASCII"));
        out.flush();
        byte[] clientVersion = new byte[12];
        in.readFully(clientVersion);
        String ver = new String(clientVersion, "US-ASCII").trim();
        Log.i(TAG, "客户端协议版本: " + ver);

        //2. 只提供一个安全类型：VNC Authentication
        out.writeByte(1);
        out.writeByte(RfbConstants.SEC_VNC_AUTH);
        out.flush();

        int chosen = in.readUnsignedByte();
        Log.i(TAG, "客户端选择的安全类型: " + chosen);
        if (chosen != RfbConstants.SEC_VNC_AUTH) {
            Log.w(TAG, "客户端选择了不支持的安全类型: " + chosen);
            return false;
        }

        //3. challenge / response
        byte[] challenge = RfbDes.newChallenge();
        Log.i(TAG, "发送 challenge: " + toHex(challenge));
        out.write(challenge);
        out.flush();

        byte[] response = new byte[16];
        in.readFully(response);
        Log.i(TAG, "收到 response: " + toHex(response));

        boolean ok = RfbDes.verify(mPassword, challenge, response);
        Log.i(TAG, "认证结果: " + ok + "（期望 response=" + toHex(RfbDes.encrypt(mPassword, challenge)) + "）");
        out.writeInt(ok ? RfbConstants.SEC_RESULT_OK : RfbConstants.SEC_RESULT_FAILED);
        if (!ok) {
            //失败时按 3.8 约定还要跟一个原因字符串
            String reason = "Authentication failed";
            byte[] rb = reason.getBytes("US-ASCII");
            out.writeInt(rb.length);
            out.write(rb);
            out.flush();
            return false;
        }
        out.flush();

        //4. ClientInit：shared-flag 表示是否与其他客户端共享桌面，本项目不做互斥，直接忽略语义
        in.readUnsignedByte();

        //5. ServerInit
        out.writeShort(mDeviceWidth);
        out.writeShort(mDeviceHeight);
        writePixelFormat(out);
        byte[] name = RfbConstants.DESKTOP_NAME.getBytes("UTF-8");
        out.writeInt(name.length);
        out.write(name);
        out.flush();
        return true;
    }

    /**
     * 写 16 字节 PIXEL_FORMAT 结构。
     * 字段顺序固定，少写或多写一个字节都会让客户端把后续数据全部解析错位。
     */
    private void writePixelFormat(DataOutputStream out) throws IOException {
        out.writeByte(RfbConstants.PIXEL_BPP);                        //bits-per-pixel
        out.writeByte(RfbConstants.PIXEL_DEPTH);                      //depth
        out.writeByte(RfbConstants.PIXEL_BIG_ENDIAN ? 1 : 0);         //big-endian-flag
        out.writeByte(RfbConstants.PIXEL_TRUE_COLOR ? 1 : 0);         //true-colour-flag
        out.writeShort(RfbConstants.PIXEL_RED_MAX);                   //red-max
        out.writeShort(RfbConstants.PIXEL_GREEN_MAX);                 //green-max
        out.writeShort(RfbConstants.PIXEL_BLUE_MAX);                  //blue-max
        out.writeByte(RfbConstants.PIXEL_RED_SHIFT);                  //red-shift
        out.writeByte(RfbConstants.PIXEL_GREEN_SHIFT);                //green-shift
        out.writeByte(RfbConstants.PIXEL_BLUE_SHIFT);                 //blue-shift
        out.writeByte(0);                                             //padding
        out.writeByte(0);                                             //padding
        out.writeByte(0);                                             //padding
    }

    // ==================== 消息循环 ====================

    private void messageLoop(DataInputStream in, DataOutputStream out) throws IOException {
        RemoteInputInjector injector =
                new RemoteInputInjector(mDeviceWidth, mDeviceHeight, mDeviceWidth, mDeviceHeight);
        TightEncoder encoder = new TightEncoder(mJpegQuality, mSliceCount);

        while (mRunning) {
            //只在"等消息类型"这一步用短超时。一旦确定有消息要读，
            //就把超时放宽，避免读到一半超时导致字节流错位
            //（错位后整个连接的数据都会被当成垃圾解析）。
            int msgType;
            try {
                msgType = in.readUnsignedByte();
            } catch (java.net.SocketTimeoutException timeout) {
                //客户端暂时没发消息，趁间隙处理挂起的更新请求
                Log.v(TAG, "读超时，检查挂起请求 pending=" + mPendingUpdate
                        + " since=" + (mPendingUpdate ? (System.currentTimeMillis() - mPendingSince) : -1) + "ms");
                servePendingRequest(out, encoder);
                continue;
            }
            mSocket.setSoTimeout(MESSAGE_TIMEOUT_MS);
            try {
                Log.v(TAG, "收到客户端消息 type=" + msgType);
                switch (msgType) {
                case RfbConstants.MSG_SET_PIXEL_FORMAT: {
                    //客户端可覆盖像素格式，必须真正支持——不同客户端偏好差异很大：
                    //RealVNC/RVNC 会要求 8bpp（256 色调色板）或 16bpp，若服务端无视该请求
                    //仍按 32bpp 发送，客户端按自己的格式解析就会得到错乱数据并断开。
                    in.skipBytes(3);
                    byte[] pf = new byte[16];
                    in.readFully(pf);
                    applyPixelFormat(pf);
                    break;
                }

                case RfbConstants.MSG_SET_ENCODINGS: {
                    //记录客户端支持哪些编码，便于排查
                    in.skipBytes(1);
                    int count = in.readUnsignedShort();
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < count; i++) {
                        int encoding = in.readInt();
                        sb.append(encoding).append(' ');
                        if (encoding == RfbConstants.ENCODING_TIGHT) {
                            mSupportsTight = true;
                        } else if (encoding == RfbConstants.ENCODING_HEXTILE) {
                            mSupportsHextile = true;
                        }
                    }
                    Log.v(TAG, "SetEncodings count=" + count + " -> " + sb);
                    break;
                }

                case RfbConstants.MSG_FRAMEBUFFER_UPDATE_REQUEST: {
                    int incremental = in.readUnsignedByte();
                    int rx = in.readUnsignedShort();
                    int ry = in.readUnsignedShort();
                    int rw = in.readUnsignedShort();
                    int rh = in.readUnsignedShort();
                    Log.v(TAG, "FramebufferUpdateRequest incremental=" + incremental
                            + " rect=(" + rx + "," + ry + "," + rw + "," + rh + ")");
                    //只登记挂起，不在这里同步响应：
                    //立即响应会把消息循环堵在编码上（一次 JPEG 编码几十毫秒），
                    //期间无法接收客户端的输入事件。改为在循环末尾统一尝试。
                    mPendingUpdate = true;
                    mPendingSince = System.currentTimeMillis();
                    mPendingX = rx;
                    mPendingY = ry;
                    mPendingW = rw;
                    mPendingH = rh;
                    break;
                }

                case RfbConstants.MSG_KEY_EVENT: {
                    int downFlag = in.readUnsignedByte();
                    in.skipBytes(2);
                    int keysym = in.readInt();
                    injector.onKey(keysym, downFlag != 0);
                    break;
                }

                case RfbConstants.MSG_POINTER_EVENT: {
                    int buttonMask = in.readUnsignedByte();
                    int x = in.readUnsignedShort();
                    int y = in.readUnsignedShort();
                    injector.onPointer(buttonMask, x, y);
                    break;
                }

                case RfbConstants.MSG_CLIENT_CUT_TEXT: {
                    //不支持剪贴板，读完丢弃，避免流错位
                    in.skipBytes(3);
                    int len = in.readInt();
                    skipFully(in, len);
                    break;
                }

                default:
                    //未知消息类型无法安全跳过（长度未知），只能断开
                    Log.w(TAG, "未知客户端消息类型: " + msgType);
                    return;
                }
            } finally {
                //读完这条消息，恢复短超时以便及时响应画面更新
                if (mRunning) {
                    mSocket.setSoTimeout(READ_TIMEOUT_MS);
                }
            }
            servePendingRequest(out, encoder);
        }
    }

    /** 是否有客户端请求尚未被响应 */
    private boolean mPendingUpdate = false;
    /** 挂起请求的登记时间，用于超时后主动回一个空更新 */
    private long mPendingSince = 0;
    /** 挂起请求覆盖的区域，本项目总是整屏，保留字段便于将来做局部更新 */
    private int mPendingX, mPendingY, mPendingW, mPendingH;

    /**
     * 挂起请求最长等待时间（毫秒）。超过后主动回一个空更新。
     * 取值要小于客户端自身的重连超时——实测 RealVNC Viewer 约 2.4 秒就放弃重连。
     */
    private static final long PENDING_ACK_TIMEOUT_MS = 800;

    /**
     * 两帧之间的最小间隔（毫秒）。约 10fps。
     *
     * 不限流时，屏幕有动画（如列表滚动）会让客户端连续请求，服务端每帧都发整屏，
     * 数据量瞬间堆满 socket 发送缓冲，表现为"越动越卡"。
     * 实测不限流时 socket 发送队列积压可达 450KB 以上，限流后明显顺畅。
     */
    private static final long MIN_FRAME_INTERVAL_MS = 100;

    /** 上一次成功发送帧的时间，用于帧率限制 */
    private long mLastFrameSentTime = 0;

    /**
     * 尝试响应挂起的 FramebufferUpdateRequest。
     *
     * ============================ 为什么需要这套机制 ============================
     * RFB 是严格的请求-响应模型：客户端发一个 FramebufferUpdateRequest 后，
     * 会一直等服务器的 FramebufferUpdate，期间**不会再发新请求**。
     *
     * 而本项目的帧源有个特点：VirtualDisplay 只在屏幕重新合成时才产帧，
     * 画面静止期间 captureBitmapCopy() 持续返回 null。
     *
     * 最初的实现是"无新帧就直接 return 不响应"，结果是：
     * 客户端发出请求 → 服务端静默丢弃 → 客户端永远等不到 → 超时重连。
     * 实测 RealVNC Viewer 表现为 "preparing desktop" 后变成
     * "attempting to reconnect to vnc server"，连接在 2.4 秒后被客户端重置。
     *
     * 只把请求挂起也不够（同样等不到帧），必须有兜底：挂起超过
     * PENDING_ACK_TIMEOUT_MS 就回一个"零矩形"的空更新。这是 RFB 允许的合法响应，
     * 语义是"当前没有变化"，客户端收到后会继续发下一个请求，连接得以维持。
     *
     * 为什么要限时而不是每次都回空更新：
     * 客户端收到响应会立刻再发请求，如果每次都要回点什么，静止画面下会形成
     * 高频往返（空转）。限时 800ms 把静止场景的往返压到约 1.2 次/秒。
     * =====================================================================
     */
    private void servePendingRequest(DataOutputStream out, TightEncoder encoder) throws IOException {
        if (!mPendingUpdate) {
            return;
        }
        //帧率限制：屏幕有动画时客户端会不停地请求，若不限流会连续发送整屏数据，
        //把带宽彻底占满，反而让每次传输都变得极慢（积压）。
        //跳过本轮即可——请求保持挂起，下一个超时周期会再试，天然形成平滑的帧率。
        long sinceLastFrame = System.currentTimeMillis() - mLastFrameSentTime;
        if (sinceLastFrame < MIN_FRAME_INTERVAL_MS) {
            return;
        }
        Bitmap frame = mCapturer.captureBitmapCopy();
        if (frame != null) {
            //有变化，正常发帧
            mPendingUpdate = false;
            releaseLastFrame();
            mLastFrame = frame;
            writeFrame(out, encoder, frame);
            mLastFrameSentTime = System.currentTimeMillis();
            return;
        }
        //无新帧。分两种情况处理：
        //  a) 还没发过任何一帧——客户端会一直黑屏。空更新解决不了这个问题，
        //     必须想办法拿到一帧。VirtualDisplay 静止时不产帧，故用 BlinkProbe
        //     轻推一下屏幕触发重新合成（1px 悬浮窗位移，几乎无感）。
        //  b) 已经发过帧——回空更新告诉客户端"没变化"，维持连接。
        boolean waitedLongEnough =
                System.currentTimeMillis() - mPendingSince > PENDING_ACK_TIMEOUT_MS;
        if (!waitedLongEnough) {
            return;
        }
        if (mLastFrame == null) {
            //首帧兜底：主动触发一次屏幕重合成
            Bitmap forced = mCapturer.captureBitmapCopyForcingComposition();
            if (forced != null) {
                mPendingUpdate = false;
                mLastFrame = forced;
                writeFrame(out, encoder, forced);
                mLastFrameSentTime = System.currentTimeMillis();
                return;
            }
        }
        mPendingUpdate = false;
        writeEmptyUpdate(out);
    }

    /**
     * 发送一个不含任何矩形的 FramebufferUpdate。
     *
     * 结构：type=0, padding, number-of-rectangles=0。共 4 字节。
     * 这是 RFB 规范允许的，含义是"本轮没有需要更新的区域"。
     */
    private void writeEmptyUpdate(DataOutputStream out) throws IOException {
        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);
        out.writeShort(0);
        out.flush();
        Log.v(TAG, "回空更新（画面无变化，维持连接）");
    }

    /**
     * Tight 编码的差分发送：只编码与上一帧不同的行条带，用 JPEG 压缩。
     *
     * 这是带宽最优的路径：手机 UI 大面积不变，只有局部变化时，
     * 发一条 402px 高的 JPEG（约 15~30KB）就够了，而不是整屏 114KB。
     */
    private void writeTightWithDiff(DataOutputStream out, TightEncoder encoder, Bitmap frame)
            throws IOException {
        List<int[]> bands = computeChangedBands(frame);
        if (bands == null) {
            //首帧或无基准，整屏发送
            List<TightEncoder.Slice> slices = encoder.encode(frame);
            if (!slices.isEmpty()) {
                encoder.writeUpdate(out, slices);
                out.flush();
            }
            return;
        }
        if (bands.isEmpty()) {
            writeEmptyUpdate(out);
            return;
        }
        //逐条带编码后一次性发出（一个 FramebufferUpdate 含多个矩形）
        List<TightEncoder.Slice> slices = new ArrayList<>(bands.size());
        for (int[] band : bands) {
            TightEncoder.Slice slice = encoder.encodeBand(frame, 0, band[0], frame.getWidth(), band[1]);
            if (slice != null) {
                slices.add(slice);
            }
        }
        if (slices.isEmpty()) {
            return;
        }
        encoder.writeRegionUpdate(out, slices);
        out.flush();
        Log.v(TAG, "Tight 差分发送 " + slices.size() + " 个条带");
    }

    /** Hextile 编码的差分发送：只发与上一帧不同的行条带 */
    private void writeHextileWithDiff(DataOutputStream out, Bitmap frame) throws IOException {
        int w = frame.getWidth();
        int h = frame.getHeight();
        List<int[]> bands = computeChangedBands(frame);

        if (bands == null) {
            //首帧或无基准，整屏发送
            mHextileEncoder.writeUpdate(out, frame);
            return;
        }
        if (bands.isEmpty()) {
            //内容与上一帧完全一致（可能只是 VirtualDisplay 重复合成），回空更新
            writeEmptyUpdate(out);
            return;
        }

        out.writeByte(RfbConstants.SERVER_MSG_FRAMEBUFFER_UPDATE);
        out.writeByte(0);
        out.writeShort(bands.size());
        for (int[] band : bands) {
            out.writeShort(0);              //x
            out.writeShort(band[0]);        //y
            out.writeShort(w);              //w
            out.writeShort(band[1]);        //h
            out.writeInt(RfbConstants.ENCODING_HEXTILE);
            mHextileEncoder.encodeRegion(out, frame, 0, band[0], w, band[1]);
        }
        Log.v(TAG, "差分发送 " + bands.size() + " 个条带");
    }

    /**
     * 与上一帧比较，算出一组"变化的行条带"（每条为 {起始y, 高度}）。
     *
     * 同时把基准帧更新为当前帧，供下次比较使用。
     *
     * @return null 表示没有可比对的基准（首帧或分辨率变化），调用方应整屏发送；
     *         空列表表示画面与上一帧完全相同
     */
    private List<int[]> computeChangedBands(Bitmap frame) {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int size = w * h;

        //首帧或尺寸变化（转屏/投影重建）时没有可比对的基准，
        //此时重建两块缓冲：prev 存本帧作为下轮基准，cur 留给下轮当 scratch。
        if (mPrevPixels == null || mPrevWidth != w || mPrevHeight != h) {
            mPrevPixels = new int[size];
            mCurPixels = new int[size];
            frame.getPixels(mPrevPixels, 0, w, 0, 0, w, h);
            mPrevWidth = w;
            mPrevHeight = h;
            return null;
        }

        //双缓冲：本帧像素写进 cur，与 prev 比较完两者交换引用。
        //稳态下两块数组都在复用，每帧零分配——
        //否则 1080x2160 的 int[] 是 8.9MB，10fps 下等于 89MB/s 的分配速率，
        //持续把 GC 逼到频繁回收。
        if (mCurPixels == null || mCurPixels.length != size) {
            mCurPixels = new int[size];
        }
        int[] cur = mCurPixels;
        frame.getPixels(cur, 0, w, 0, 0, w, h);

        //按条带比较，找出变化的行区间。
        //条带高度取 16 的整数倍（BAND_HEIGHT），保证矩形边界落在 Hextile 的 tile 网格上，
        //不会出现"半个 tile"导致编码错位。取值大一些可减少矩形数量。
        List<int[]> bands = new ArrayList<>();
        int bandStart = -1;
        for (int y = 0; y < h; y += BAND_HEIGHT) {
            int bandH = Math.min(BAND_HEIGHT, h - y);
            boolean changed = false;
            for (int row = y; row < y + bandH && !changed; row++) {
                int base = row * w;
                for (int x = 0; x < w; x++) {
                    if (cur[base + x] != mPrevPixels[base + x]) {
                        changed = true;
                        break;
                    }
                }
            }
            if (changed) {
                if (bandStart < 0) {
                    bandStart = y;
                }
            } else if (bandStart >= 0) {
                bands.add(new int[]{bandStart, y - bandStart});
                bandStart = -1;
            }
        }
        if (bandStart >= 0) {
            bands.add(new int[]{bandStart, h - bandStart});
        }

        //交换：cur 成为下一轮的基准；旧基准那块数组留给下一轮当 scratch 复用。
        //必须整帧更新基准，否则下次比较会错位。
        mCurPixels = mPrevPixels;
        mPrevPixels = cur;
        return bands;
    }

    /** 差分比较的条带高度，与 Hextile 的 tile 尺寸一致 */
    private static final int BAND_HEIGHT = 64;

    /**
     * 按协商好的编码把一帧发给客户端。
     *
     * 编码优先级：Tight > Hextile > Raw。
     *   - Tight（JPEG）：压缩最好，但要求 32bpp（JPEG 子类型的协议限制）
     *   - Hextile：不支持 Tight 的客户端的首选，16x16 分块 + 纯色压缩
     *   - Raw：最后兜底，数据量大但任何客户端都支持
     *
     * 实测 RealVNC Viewer 不支持 Tight、支持 Hextile，若退到 Raw 每帧约 10MB，
     * 表现为"一帧一帧地跳"；改用 Hextile 后数据量降一个数量级，操作才跟得上。
     */
    private void writeFrame(DataOutputStream out, TightEncoder encoder, Bitmap frame) throws IOException {
        if (mSupportsTight && mPixelFormat.bitsPerPixel == 32) {
            writeTightWithDiff(out, encoder, frame);
            return;
        }
        if (mSupportsHextile) {
            if (mHextileEncoder == null) {
                mHextileEncoder = new HextileEncoder(
                        mPixelFormat.bitsPerPixel,
                        mPixelFormat.redMax, mPixelFormat.greenMax, mPixelFormat.blueMax,
                        mPixelFormat.redShift, mPixelFormat.greenShift, mPixelFormat.blueShift,
                        mPixelFormat.bigEndian);
            }
            writeHextileWithDiff(out, frame);
            out.flush();
            return;
        }
        //兜底：Raw，按客户端指定格式逐像素转换
        encoder.writeRawUpdate(out, frame,
                mPixelFormat.bitsPerPixel,
                mPixelFormat.redMax, mPixelFormat.greenMax, mPixelFormat.blueMax,
                mPixelFormat.redShift, mPixelFormat.greenShift, mPixelFormat.blueShift,
                mPixelFormat.bigEndian);
        out.flush();
    }

    private void releaseLastFrame() {
        if (mLastFrame != null) {
            try {
                if (!mLastFrame.isRecycled()) {
                    mLastFrame.recycle();
                }
            } catch (Exception ignored) {
                //已回收，忽略
            }
            mLastFrame = null;
        }
    }

    /** skipBytes 对超过单次缓冲区的大块不可靠，自己循环读完 */
    private void skipFully(DataInputStream in, int len) throws IOException {
        int remaining = len;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                //skip 返回 0 时改为读一个字节推进，避免死循环
                in.readByte();
                remaining--;
            } else {
                remaining -= (int) skipped;
            }
        }
    }

    /**
     * 解析并应用客户端的 SetPixelFormat。
     *
     * 支持 32bpp（Tight/JPEG 路径）以及 8/16/32bpp（Raw 路径）。
     * Tight 的 JPEG 子类型按协议要求 bpp 必须是 16 或 32；客户端要求 8bpp 时
     * 自动降级到 Raw——这是 RVNC 能连上的关键组合（它请求 8bpp 且不支持 Tight）。
     */
    private void applyPixelFormat(byte[] pf) {
        int bpp = pf[0] & 0xFF;
        int depth = pf[1] & 0xFF;
        boolean bigEndian = (pf[2] & 0xFF) != 0;
        boolean trueColor = (pf[3] & 0xFF) != 0;
        int redMax = ((pf[4] & 0xFF) << 8) | (pf[5] & 0xFF);
        int greenMax = ((pf[6] & 0xFF) << 8) | (pf[7] & 0xFF);
        int blueMax = ((pf[8] & 0xFF) << 8) | (pf[9] & 0xFF);
        int redShift = pf[10] & 0xFF;
        int greenShift = pf[11] & 0xFF;
        int blueShift = pf[12] & 0xFF;

        mPixelFormat = new PixelFormat(bpp, depth, bigEndian, trueColor,
                redMax, greenMax, blueMax, redShift, greenShift, blueShift);
        //像素格式变了，编码器必须重建，否则会按旧格式写像素
        mHextileEncoder = null;

        //8bpp 无法使用 Tight 的 JPEG 子类型（协议要求 16 或 32），强制走 Raw
        if (bpp != 32) {
            mSupportsTight = false;
        }
        Log.i(TAG, "应用客户端像素格式: bpp=" + bpp + " depth=" + depth
                + " bigEndian=" + bigEndian + " trueColor=" + trueColor
                + " max=(" + redMax + "," + greenMax + "," + blueMax + ")"
                + " shift=(" + redShift + "," + greenShift + "," + blueShift + ")"
                + " -> " + (mSupportsTight ? "Tight/JPEG" : "Raw"));
    }

    /** 字节数组转十六进制，仅用于日志 */
    private static String toHex(byte[] data) {
        if (data == null) return "null";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format("%02X", b));
        }
        return sb.toString();
    }

    /**
     * 点亮屏幕（不解锁）。
     *
     * 用 SCREEN_BRIGHT_WAKE_LOCK + ACQUIRE_CAUSES_WAKEUP：只保持屏幕常亮并强制唤醒，
     * 不会解除密钥锁屏——解锁需要密码，App 无从得知。
     *
     * 与脚本侧的 device.keepScreenOn() 互不影响：
     * 两者是不同的 WakeLock 实例（tag 不同：这里是 "autojs:vnc-<客户端地址>"，
     * 脚本侧是 com.stardust.autojs.runtime.api.Device），
     * PowerManager 按 tag 分别计数，本连接释放不会动到脚本持有的那份。
     */
    private void wakeUpScreen() {
        try {
            PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return;
            }
            if (pm.isInteractive()) {
                Log.d(TAG, "屏幕已亮，无需唤醒");
            } else {
                Log.i(TAG, "屏幕熄灭，唤醒以供远程查看");
            }
            //每个连接各自的 WakeLock，tag 里带上客户端标识，避免多客户端时互相覆盖。
            //如果用同一个 tag + setReferenceCounted(false)，多个连接会共用一个计数，
            //任一连接断开就把别人的亮屏也释放了。
            //
            //注意必须用 getRemoteSocketAddress() 而不是 getPort()：
            //这里的 socket 是 ServerSocket.accept() 得到的服务端侧连接，
            //getPort() 返回的是**本地端口**（固定 5900），所有连接的 tag 都会一样，
            //多客户端时 A 断开会把 B 的亮屏一起释放掉。getRemoteSocketAddress()
            //取的是客户端地址，同一客户端重连会得到相同 tag 也没关系——
            //旧连接已释放，新连接重新 acquire 即可。
            String client = String.valueOf(mSocket.getRemoteSocketAddress());
            mWakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "autojs:vnc-" + client);
            mWakeLock.setReferenceCounted(false);
            mWakeLock.acquire();
            //亮屏后系统需要一点时间完成合成，之后 VirtualDisplay 才开始产帧。
            //这里短暂等待，避免客户端刚连上时拿不到首帧而误以为黑屏。
            Thread.sleep(500);
        } catch (Exception e) {
            Log.w(TAG, "唤醒屏幕失败: " + e);
        }
    }

    /** 释放亮屏用的 WakeLock */
    private void releaseWakeLock() {
        try {
            if (mWakeLock != null && mWakeLock.isHeld()) {
                mWakeLock.release();
            }
        } catch (Exception ignored) {
            //已经释放过
        }
        mWakeLock = null;
    }

    private void closeQuietly(DataInputStream in, DataOutputStream out, Socket socket) {        try {
            if (out != null) out.flush();
        } catch (IOException ignored) {
        }
        try {
            if (in != null) in.close();
        } catch (IOException ignored) {
        }
        try {
            if (out != null) out.close();
        } catch (IOException ignored) {
        }
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }
}
