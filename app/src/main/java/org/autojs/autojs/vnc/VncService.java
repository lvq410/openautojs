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
    public static boolean hasScreenCapture() {
        try {
            return AutoJs.getInstance().getScreenCaptureRequester().getScreenCapturer() != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 服务是否正在运行（供 UI 查询） */
    public static boolean isRunning() {
        return sInstance != null;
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
        if (capturer == null) {
            //理论上 start() 已拦截过，这里是双保险
            Log.e(TAG, "服务启动时截屏权限已丢失，停止服务");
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
