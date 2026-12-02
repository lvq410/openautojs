package org.autojs.autojs.vnc;

import android.content.Context;
import android.content.res.Configuration;
import android.util.Log;

import com.stardust.autojs.core.image.capture.ScreenCapturer;
import com.stardust.util.ScreenMetrics;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * VNC 服务器：监听端口，为每个客户端开一条连接线程。
 *
 * 关键设计：**不自己创建 MediaProjection**，而是接收外部传入的 {@link ScreenCapturer}。
 * 因为 Android 14+ 限制一个 MediaProjection 只能创建一次 VirtualDisplay，
 * 而本机的 ScreenCapturer 是全局共享的（脚本截图也用它）。
 * 复用同一个实例，VNC 与脚本就从根上不可能再抢截屏权限——
 * 这正是本项目相对 droidVNC-NG 的核心改进。
 */
public class VncServer {

    private static final String TAG = "VncServer";

    private final Context mContext;
    private final ScreenCapturer mCapturer;
    private final String mPassword;
    private final int mPort;
    private final int mJpegQuality;
    private final int mSliceCount;

    private volatile boolean mRunning = false;
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;

    /** 所有活动连接，stop() 时统一关闭。用 CopyOnWriteArrayList 避免 accept 与 stop 并发问题 */
    private final List<RfbConnection> mConnections = new CopyOnWriteArrayList<>();

    public VncServer(Context context, ScreenCapturer capturer, String password,
                     int port, int jpegQuality, int sliceCount) {
        mContext = context.getApplicationContext();
        mCapturer = capturer;
        mPassword = password;
        mPort = port;
        mJpegQuality = jpegQuality;
        mSliceCount = sliceCount;
    }

    /**
     * 启动监听。
     *
     * @return true 表示端口已成功监听；false 表示端口被占用等错误
     */
    public synchronized boolean start() {
        if (mRunning) {
            return true;
        }
        try {
            mServerSocket = new ServerSocket();
            //允许快速重启：进程退出后端口立即释放，避免"刚关掉就开不起来"
            mServerSocket.setReuseAddress(true);
            //监听所有网卡，局域网内任意设备可连（配合密码认证）
            mServerSocket.bind(new InetSocketAddress(mPort));
        } catch (IOException e) {
            Log.e(TAG, "监听端口 " + mPort + " 失败: " + e);
            closeServerSocket();
            return false;
        }

        mRunning = true;
        mAcceptThread = new Thread(this::acceptLoop, "vnc-accept");
        mAcceptThread.setDaemon(true);
        mAcceptThread.start();
        Log.i(TAG, "VNC 服务已启动，端口 " + mPort);
        return true;
    }

    private void acceptLoop() {
        while (mRunning) {
            try {
                Socket socket = mServerSocket.accept();
                if (!mRunning) {
                    //停止过程中接受的连接直接丢弃
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                    break;
                }
                RfbConnection conn = new RfbConnection(
                        mContext, socket, mCapturer, mPassword,
                        getFrameWidth(), getFrameHeight(),
                        mJpegQuality, mSliceCount);
                mConnections.add(conn);
                Thread t = new Thread(() -> {
                    try {
                        conn.run();
                    } finally {
                        mConnections.remove(conn);
                    }
                }, "vnc-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (mRunning) {
                    Log.w(TAG, "accept 异常: " + e);
                    //端口可能被临时占用/网络抖动，稍等再试，避免空转
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    //stop() 时 close ServerSocket 会走这里，属正常
                    break;
                }
            }
        }
    }

    /** 按当前屏幕方向取宽度，与 ScreenCapturer 建 VirtualDisplay 时的取值方式保持一致 */
    private int getFrameWidth() {
        return ScreenMetrics.getOrientationAwareScreenWidth(currentOrientation());
    }

    private int getFrameHeight() {
        return ScreenMetrics.getOrientationAwareScreenHeight(currentOrientation());
    }

    private int currentOrientation() {
        return mContext.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                ? Configuration.ORIENTATION_LANDSCAPE
                : Configuration.ORIENTATION_PORTRAIT;
    }

    public synchronized void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;

        //先断连接，再关监听端口，最后等 accept 线程退出
        for (RfbConnection conn : mConnections) {
            conn.stop();
        }
        mConnections.clear();

        closeServerSocket();

        if (mAcceptThread != null) {
            try {
                mAcceptThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mAcceptThread = null;
        }
        Log.i(TAG, "VNC 服务已停止");
    }

    private void closeServerSocket() {
        if (mServerSocket != null) {
            try {
                mServerSocket.close();
            } catch (IOException ignored) {
                //已关闭
            }
            mServerSocket = null;
        }
    }

    public boolean isRunning() {
        return mRunning;
    }

    /**
     * 当前使用的截屏器。
     * 供 VncService 做健康检查（判断投影是否被释放/抢占），不供外部持有。
     */
    public ScreenCapturer getCapturer() {
        return mCapturer;
    }

    public int getPort() {
        return mPort;
    }

    public int getClientCount() {
        return mConnections.size();
    }
}
