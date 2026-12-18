package org.autojs.autojs.sync;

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

import org.autojs.autojs.Pref;
import org.autojs.autojs.tool.WifiTool;
import org.autojs.autojs.ui.main.MainActivity;
import org.openautojs.autojs.R;

import java.util.List;

/**
 * 远程同步与调试 HTTP 前台服务。
 *
 * 背景：
 *   过去 PC 端 Debugger 必须依赖手机上手动打开 ES 文件浏览器并启动 FTP 服务，
 *   才能把修改后的脚本/配置推到手机或拉取图片素材。
 *   将文件读写与脚本启停直接做成内置前台 HTTP 服务后：
 *     1. 彻底告别 ES 文件浏览器，Lvt4AJs 启动即可自动恢复监听；
 *     2. HTTP 无状态短连接天然免疫手机锁屏、切网导致的 FTP 控制连接僵死；
 *     3. 服务端直接计算并返回文件 MD5，避免拉取图片比对时双倍下载。
 */
public class HttpSyncService extends Service {

    private static final String TAG = "HttpSyncService";

    // 通知 ID 与渠道必须与 ForegroundService(1)、VncService(2) 区分开，避免通知互相覆盖
    private static final int NOTIFICATION_ID = 3;
    private static final String CHANNEL_ID = HttpSyncService.class.getName() + ".foreground";

    private static volatile HttpSyncService sInstance;

    private HttpSyncServer mServer;

    /**
     * 启动 HTTP 同步服务。
     */
    public static boolean start(Context context) {
        if (sInstance != null && isRunning()) {
            return true;
        }
        Intent intent = new Intent(context, HttpSyncService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
        return true;
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, HttpSyncService.class));
    }

    public static boolean isRunning() {
        HttpSyncService s = sInstance;
        return s != null && s.mServer != null && s.mServer.isRunning();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        int port = Pref.getHttpSyncPort();
        startForeground(NOTIFICATION_ID, buildNotification(port));

        mServer = new HttpSyncServer(this, port);
        if (!mServer.start()) {
            Log.e(TAG, "HTTP 同步服务启动失败（端口 " + port + " 可能被占用）");
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 本服务不依赖 MediaProjection 等临时会话权限，进程若被系统回收重建后可直接恢复监听
        return START_STICKY;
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
        if (sInstance == this) {
            sInstance = null;
        }
        stopForeground(true);
        super.onDestroy();
    }

    private Notification buildNotification(int port) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel();
        }
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE : 0);

        List<WifiTool.IpItem> ips = WifiTool.getAllIpv4Addresses();
        String summary;
        if (!ips.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ips.size(); i++) {
                if (i > 0) sb.append(" | ");
                sb.append(ips.get(i).formatWithPort(port));
            }
            summary = sb.toString();
        } else {
            summary = WifiTool.formatAllAddressesWithPort(this, port);
        }
        String text = getString(R.string.http_sync_notification_text, summary);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.http_sync_notification_title))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.http_sync_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.http_sync_notification_channel_name));
            channel.enableLights(false);
            channel.enableVibration(false);
            nm.createNotificationChannel(channel);
        }
    }
}
