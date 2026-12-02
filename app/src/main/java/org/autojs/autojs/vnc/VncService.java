package org.autojs.autojs.vnc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.stardust.autojs.core.image.capture.ScreenCapturer;

import org.autojs.autojs.Pref;
import org.autojs.autojs.autojs.AutoJs;
import org.autojs.autojs.ui.main.MainActivity;
import org.autojs.autojs.tool.WifiTool;
//R 类的包名是 manifest package（org.openautojs.autojs），与 applicationId 无关，
//详见 app/build.gradle.kts 中 resourcePackageName 的说明
import org.openautojs.autojs.R;

/**
 * VNC 服务器前台服务。
 *
 * 用前台服务有两个原因：
 *   1. 扫描端口、编码 JPEG 都是持续的后台工作，普通后台服务容易被系统回收
 *   2. 前台通知让用户随时知道"手机的屏幕正在被远程访问"，这既是 Android 的要求，
 *      也是必要的安全提示
 *
 * 服务本身很薄，真正的工作在 {@link VncServer} 里。
 */
public class VncService extends Service {

    private static final String TAG = "VncService";

    //通知 ID 与渠道必须与 ForegroundService 区分开，否则两个服务的通知会互相覆盖
    private static final int NOTIFICATION_ID = 2;
    private static final String CHANNEL_ID = VncService.class.getName() + ".foreground";

    /** 当前运行中的服务实例，供 UI 查询状态 */
    private static volatile VncService sInstance;

    private VncServer mServer;

    /**
     * 启动 VNC 服务。
     *
     * 调用前必须确保已有截屏权限：{@link ScreenCapturer} 为空时无从取帧，
     * 直接返回 false 让调用方提示用户。权限申请应放在 UI 层（App 在前台时），
     * 不能在 Service 里申请——后台启动授权 Activity 会被系统拦截。
     *
     * @return true 表示已发起启动；false 表示缺少截屏权限
     */
    public static boolean start(Context context) {
        if (!hasScreenCapture()) {
            Log.w(TAG, "未持有截屏权限，无法启动 VNC");
            return false;
        }
        //服务已存在但投影已失效时，直接 startForegroundService 不会重建服务
        //（onCreate 不会再次执行），必须先把旧实例停掉，让下次启动走完整流程重新建投影。
        //这正是脚本定时保活要处理的场景：进程还在但画面已经取不到了。
        if (sInstance != null && !isHealthy()) {
            Log.i(TAG, "检测到 VNC 服务存活但投影已失效，重启服务");
            stop(context);
            try {
                //给 stopService 一点时间完成 onDestroy（它要关 ServerSocket 并释放端口），
                //否则紧接着的 start 可能因端口仍被占用而失败
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Intent intent = new Intent(context, VncService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
        return true;
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, VncService.class));
    }

    /**
     * 当前是否持有可用的截屏权限。
     * UI 用它来判断"打开开关前要不要先申请权限"。
     */
    /**
     * 当前是否持有**可用**的截屏权限。
     *
     * 不只看对象是否存在：MediaProjection 被抢走后 ScreenCapturer 对象还在，
     * 但它已经取不到画面了（isAvailable() 为 false）。此时必须让调用方重新申请，
     * 否则新建的 VncServer 会拿着一个死投影，远端永远黑屏。
     */
    public static boolean hasScreenCapture() {
        try {
            ScreenCapturer capturer = AutoJs.getInstance().getScreenCaptureRequester().getScreenCapturer();
            return capturer != null && capturer.isAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    /** 服务是否正在运行（供 UI 查询） */
    public static boolean isRunning() {
        return sInstance != null;
    }

    /**
     * 服务是否"健康"：进程活着，且它持有的截屏投影仍可用。
     *
     * 为什么要区分 isRunning 和健康：
     * MediaProjection 可能被其他应用抢走或被用户释放，此时 Service 进程还在、
     * isRunning() 仍返回 true，但它已经取不到任何画面了（ScreenCapturer 的
     * onStop 回调把 mAvailable 置了 false）。脚本做定时保活时若只看 isRunning，
     * 会误以为一切正常，实际上远端看到的是黑屏。
     *
     * @return true 表示可以正常提供画面
     */
    public static boolean isHealthy() {
        VncService s = sInstance;
        if (s == null || s.mServer == null) {
            return false;
        }
        ScreenCapturer capturer = s.mServer.getCapturer();
        return capturer != null && capturer.isAvailable();
    }

    /** 当前连了多少个客户端（供 UI 显示） */
    public static int getClientCount() {
        VncService s = sInstance;
        return s == null || s.mServer == null ? 0 : s.mServer.getClientCount();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        startForeground(NOTIFICATION_ID, buildNotification());

        ScreenCapturer capturer = AutoJs.getInstance().getScreenCaptureRequester().getScreenCapturer();
        if (capturer == null || !capturer.isAvailable()) {
            //理论上 start() 已拦截过，这里是双保险：
            //从 start() 到 onCreate 之间权限仍可能被抢走，拿死投影建服务没有意义
            Log.e(TAG, "服务启动时截屏权限已丢失或投影已失效，停止服务");
            stopSelf();
            return;
        }

        mServer = new VncServer(
                this,
                capturer,
                Pref.getVncPassword(),
                Pref.getVncPort(),
                Pref.getVncJpegQuality(),
                Pref.getVncSliceCount());
        if (!mServer.start()) {
            Log.e(TAG, "VNC 服务启动失败（端口可能被占用）");
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        //进程被杀后不要自动重启：截屏权限随进程消失，重启也没有帧可用
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (mServer != null) {
            mServer.stop();
            mServer = null;
        }
        sInstance = null;
        stopForeground(true);
        super.onDestroy();
    }

    // ==================== 通知 ====================

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel();
        }
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE : 0);

        //展示"哪个地址可以连"，用户一眼就能填到客户端里
        String ip = WifiTool.getWifiAddress(this);
        String text = getString(R.string.vnc_notification_text,
                (ip == null ? "?" : ip) + ":" + Pref.getVncPort());

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.vnc_notification_title))
                .setContentText(text)
                .setSmallIcon(R.drawable.autojs_logo)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setVibrate(new long[0])
                .build();
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vnc_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.vnc_notification_channel_name));
        channel.enableLights(false);
        channel.enableVibration(false);
        nm.createNotificationChannel(channel);
    }
}
