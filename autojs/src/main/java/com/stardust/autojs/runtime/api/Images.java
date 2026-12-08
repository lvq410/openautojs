package com.stardust.autojs.runtime.api;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.RequiresApi;

import android.util.Base64;
import android.view.Gravity;

import com.stardust.autojs.annotation.ScriptVariable;
import com.stardust.autojs.core.image.ColorFinder;
import com.stardust.autojs.core.image.ImageWrapper;
import com.stardust.autojs.core.image.TemplateMatching;
import com.stardust.autojs.core.image.capture.ScreenCaptureRequester;
import com.stardust.autojs.core.image.capture.ScreenCapturer;

import androidx.annotation.Nullable;
import com.stardust.autojs.runtime.exception.ScriptException;
import com.stardust.autojs.core.opencv.Mat;
import com.stardust.autojs.core.opencv.OpenCVHelper;
import com.stardust.autojs.core.ui.inflater.util.Drawables;
import com.stardust.autojs.core.util.ScriptPromiseAdapter;
import com.stardust.autojs.runtime.ScriptRuntime;
import com.stardust.concurrent.VolatileDispose;
import com.stardust.pio.UncheckedIOException;
import com.stardust.util.ScreenMetrics;

import org.opencv.core.Point;
import org.opencv.core.Rect;
import org.opencv.imgproc.Imgproc;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Created by Stardust on 2017/5/20.
 */
@RequiresApi(api = Build.VERSION_CODES.KITKAT)
public class Images {

    private ScriptRuntime mScriptRuntime;
    private ScreenCaptureRequester mScreenCaptureRequester;
    private Context mContext;
    private Image mPreCapture;
    private ImageWrapper mPreCaptureImage;
    private ScreenMetrics mScreenMetrics;
    private volatile boolean mOpenCvInitialized = false;

    //上次确认 projection 存活（取到真新帧 / blink 判活）的时刻
    private long mLastAliveTime = 0L;
    //存活信任窗口：距上次确认存活小于此值时，静止无新帧直接秒回旧帧、不 blink；超过才 blink 判活死。
    //调小→抢占恢复更快、blink 更频繁（每次 blink 给该次截图加约100ms）；不影响误判消除（重授权前必先 blink）
    private static final long ALIVE_TRUST_MS = 1000;

    @ScriptVariable
    public final ColorFinder colorFinder;

    public Images(Context context, ScriptRuntime scriptRuntime, ScreenCaptureRequester screenCaptureRequester) {
        mScriptRuntime = scriptRuntime;
        mScreenCaptureRequester = screenCaptureRequester;
        mContext = context;
        mScreenMetrics = mScriptRuntime.getScreenMetrics();
        colorFinder = new ColorFinder(mScreenMetrics);
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public Object requestScreenCapture(int orientation) {
        ScriptRuntime.requiresApi(21);
        ScreenCapturer capturer = mScreenCaptureRequester.getScreenCapturer();
        if (capturer != null) {
            //检测projection是否存活（MIUI上被其他app抢占后onStop不触发，需主动检测）
            if (capturer.checkAlive()) {
                //方向可能变化，setOrientation 会重建 ImageReader/VirtualDisplay，
                //旧帧尺寸与新方向不符，必须弃用，否则静止时会秒回一张方向相反的旧图
                capturer.setOrientation(orientation);
                discardPreCapture();
                return Boolean.TRUE;
            }
            //已失效，清理后返回false，脚本会提示"没有授予屏幕截图权限"并退出，下次启动重新申请
            releaseCapturer(capturer);
            return Boolean.FALSE;
        }
        ScriptPromiseAdapter promiseAdapter = new ScriptPromiseAdapter();
        Looper servantLooper = mScriptRuntime.loopers.getServantLooper();
        mScreenCaptureRequester.setOnActivityResultCallback((result, data) -> {
            if (result == Activity.RESULT_OK) {
                ScreenCapturer newCapturer = new ScreenCapturer(mContext, data, orientation, ScreenMetrics.getDeviceScreenDensity(),
                        new Handler(servantLooper));
                mScreenCaptureRequester.setScreenCapturer(newCapturer);
                promiseAdapter.resolve(true);
            } else {
                promiseAdapter.resolve(false);
            }
        });
        mScreenCaptureRequester.request();
        return promiseAdapter;
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public synchronized ImageWrapper captureScreen() {
        ScriptRuntime.requiresApi(21);
        ScreenCapturer capturer = mScreenCaptureRequester.getScreenCapturer();
        if (capturer == null) {
            throw new SecurityException("No screen capture permission");
        }

        //先尝试取一帧新帧（画面有变化时立即拿到）
        Image capture = capturer.capture();

        if (capture == null) {
            //没有新帧：分两种情况
            if (!hasUsablePreCapture()) {
                //还没有任何可用缓存（授权后首帧未就绪，或上一帧已被脚本回收）：短轮询等首帧，最多约2s
                for (int i = 0; i < 40 && capture == null; i++) {
                    try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                    capture = capturer.capture();
                }
                if (capture == null) {
                    releaseCapturer(capturer);
                    throw new ScriptException("Screen capture timeout");
                }
                //拿到首帧，落到下方包装返回
            } else {
                //已有缓存：画面静止（无新帧）。可能是"活着静止"，也可能是"被抢占/已死"——二者现象相同，
                //MIUI 抢占又不投任何回调，纯等待无法区分。故：信任窗口内直接秒回旧帧（静止旧帧准确）；
                //超过信任窗口才用 blink 强制产帧判活死——活着就绝不重授权（消除误判），死了才重授权（保留抢占恢复）。
                long sinceAlive = System.currentTimeMillis() - mLastAliveTime;
                if (sinceAlive < ALIVE_TRUST_MS) {
                    return mPreCaptureImage; //近期刚确认过存活 → 静止 → 秒回旧帧，无 blink、无弹窗
                }
                Image blinkImg = capturer.probeLivenessByBlink();
                if (blinkImg == null) {
                    //blink 判 DEAD：真失效/被抢占 → 清掉 capturer，脚本侧捕获后重新授权
                    releaseCapturer(capturer);
                    throw new ScriptException("Screen capture timeout");
                }
                //blink 判 ALIVE：活着（静止）→ 用 blink 强制产出的这帧作为本次结果，落到下方包装
                capture = blinkImg;
            }
        }

        //取到有效帧（正常新帧 / 首帧 / blink 帧）：刷新存活时间并包装返回
        mLastAliveTime = System.currentTimeMillis();
        //底层 Image 未换（capturer 复用了同一帧）且包装对象仍可用时，直接复用，避免重复转 Bitmap
        if (capture == mPreCapture && hasUsablePreCapture()) {
            return mPreCaptureImage;
        }
        mPreCapture = capture;
        if (mPreCaptureImage != null) {
            mPreCaptureImage.recycle();
        }
        mPreCaptureImage = ImageWrapper.ofImage(capture);
        return mPreCaptureImage;
    }

    /**
     * 上一帧的包装对象是否仍可用。
     *
     * 不能只判 null：captureScreen 返回给脚本的就是 mPreCaptureImage 本身（非副本），
     * 脚本若对它调了 recycle()（如 common.js 校验截图方向不符时会 recycle 后重取），
     * 这里的字段就成了悬垂引用——仍非 null，但内部 bitmap/mat 已释放，
     * 再返回给脚本会在其后续任意访问处抛 "image has been recycled"。
     * 故判定为不可用时按「无缓存」处理，走正常取帧流程重新包装。
     */
    private boolean hasUsablePreCapture() {
        return mPreCaptureImage != null && !mPreCaptureImage.isRecycled();
    }

    /**
     * 释放 capturer 并清空与之绑定的上一帧缓存。
     *
     * 缓存必须一并清掉：mPreCapture 持有的 Image 属于已释放的 capturer，
     * 其 ImageReader 关闭后该 Image 不再有效；若留着，下次 captureScreen 会把它
     * 当作「可秒回的旧帧」返回。
     */
    private void releaseCapturer(ScreenCapturer capturer) {
        capturer.release();
        mScreenCaptureRequester.setScreenCapturer(null);
        discardPreCapture();
    }

    /** 丢弃上一帧缓存。capturer 被释放或其方向/尺寸变更后，旧帧不再可用，必须清掉 */
    private void discardPreCapture() {
        mPreCapture = null;
        if (mPreCaptureImage != null) {
            mPreCaptureImage.recycle();
            mPreCaptureImage = null;
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
    public boolean captureScreen(String path) {
        path = mScriptRuntime.files.path(path);
        ImageWrapper image = captureScreen();
        if (image != null) {
            image.saveTo(path);
            return true;
        }
        return false;
    }

    public ImageWrapper copy(ImageWrapper image) {
        return image.clone();
    }

    public boolean save(ImageWrapper image, String path, String format, int quality) throws IOException {
        Bitmap.CompressFormat compressFormat = parseImageFormat(format);
        if (compressFormat == null)
            throw new IllegalArgumentException("unknown format " + format);
        Bitmap bitmap = image.getBitmap();
        FileOutputStream outputStream = new FileOutputStream(mScriptRuntime.files.path(path));
        return bitmap.compress(compressFormat, quality, outputStream);
    }

    public static int pixel(ImageWrapper image, int x, int y) {
        if (image == null) {
            throw new NullPointerException("image = null");
        }
        return image.pixel(x, y);
    }

    public static ImageWrapper concat(ImageWrapper img1, ImageWrapper img2, int direction) {
        if (!Arrays.asList(Gravity.LEFT, Gravity.RIGHT, Gravity.TOP, Gravity.BOTTOM).contains(direction)) {
            throw new IllegalArgumentException("unknown direction " + direction);
        }
        int width;
        int height;
        if (direction == Gravity.LEFT || direction == Gravity.TOP) {
            ImageWrapper tmp = img1;
            img1 = img2;
            img2 = tmp;
        }
        if (direction == Gravity.LEFT || direction == Gravity.RIGHT) {
            width = img1.getWidth() + img2.getWidth();
            height = Math.max(img1.getHeight(), img2.getHeight());
        } else {
            width = Math.max(img1.getWidth(), img2.getHeight());
            height = img1.getHeight() + img2.getHeight();
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        if (direction == Gravity.LEFT || direction == Gravity.RIGHT) {
            canvas.drawBitmap(img1.getBitmap(), 0, (height - img1.getHeight()) / 2, paint);
            canvas.drawBitmap(img2.getBitmap(), img1.getWidth(), (height - img2.getHeight()) / 2, paint);
        } else {
            canvas.drawBitmap(img1.getBitmap(), (width - img1.getWidth()) / 2, 0, paint);
            canvas.drawBitmap(img2.getBitmap(), (width - img2.getWidth()) / 2, img1.getHeight(), paint);
        }
        return ImageWrapper.ofBitmap(bitmap);
    }

    public ImageWrapper rotate(ImageWrapper img, float x, float y, float degree) {
        Matrix matrix = new Matrix();
        matrix.postRotate(degree, x, y);
        return ImageWrapper.ofBitmap(Bitmap.createBitmap(img.getBitmap(), 0, 0, img.getWidth(), img.getHeight(), matrix, true));
    }

    public ImageWrapper clip(ImageWrapper img, int x, int y, int w, int h) {
        return ImageWrapper.ofBitmap(Bitmap.createBitmap(img.getBitmap(), x, y, w, h));
    }

    public ImageWrapper read(String path) {
        path = mScriptRuntime.files.path(path);
        Bitmap bitmap = BitmapFactory.decodeFile(path);
        return ImageWrapper.ofBitmap(bitmap);
    }

    public ImageWrapper fromBase64(String data) {
        return ImageWrapper.ofBitmap(Drawables.loadBase64Data(data));
    }

    public String toBase64(ImageWrapper wrapper, String format, int quality) {
        return Base64.encodeToString(toBytes(wrapper, format, quality), Base64.NO_WRAP);
    }

    public byte[] toBytes(ImageWrapper wrapper, String format, int quality) {
        Bitmap.CompressFormat compressFormat = parseImageFormat(format);
        if (compressFormat == null)
            throw new IllegalArgumentException("unknown format " + format);
        Bitmap bitmap = wrapper.getBitmap();
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        bitmap.compress(compressFormat, quality, outputStream);
        return outputStream.toByteArray();
    }

    public ImageWrapper fromBytes(byte[] bytes) {
        return ImageWrapper.ofBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.length));
    }

    private Bitmap.CompressFormat parseImageFormat(String format) {
        switch (format) {
            case "png":
                return Bitmap.CompressFormat.PNG;
            case "jpeg":
            case "jpg":
                return Bitmap.CompressFormat.JPEG;
            case "webp":
                return Bitmap.CompressFormat.WEBP;
        }
        return null;
    }

    public ImageWrapper load(String src) {
        try {
            URL url = new URL(src);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setDoInput(true);
            connection.connect();
            InputStream input = connection.getInputStream();
            Bitmap bitmap = BitmapFactory.decodeStream(input);
            return ImageWrapper.ofBitmap(bitmap);
        } catch (IOException e) {
            return null;
        }
    }

    public static void saveBitmap(Bitmap bitmap, String path) {
        try {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, new FileOutputStream(path));
        } catch (FileNotFoundException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Bitmap scaleBitmap(Bitmap origin, int newWidth, int newHeight) {
        if (origin == null) {
            return null;
        }
        int height = origin.getHeight();
        int width = origin.getWidth();
        float scaleWidth = ((float) newWidth) / width;
        float scaleHeight = ((float) newHeight) / height;
        Matrix matrix = new Matrix();
        matrix.postScale(scaleWidth, scaleHeight);
        return Bitmap.createBitmap(origin, 0, 0, width, height, matrix, false);
    }

    public void releaseScreenCapturer() {
        // 不释放共享的 ScreenCapturer，因为其他引擎可能还在使用
        // 只清理本引擎的截图缓存
        discardPreCapture();
    }

    /**
     * 当前共享的截屏器，可能为 null（尚未申请过截屏权限）。
     *
     * 供录屏等需要复用同一个 MediaProjection 的模块使用。
     * 直接返回引用而不是副本：调用方只应调用其取帧方法（如 captureBitmapCopy），
     * 不要持有或释放它——它是跨引擎共享的，释放会影响所有脚本的截图。
     *
     * 之所以放在这里而不是让模块自己去拿：ScreenCaptureRequester 是 private 字段，
     * 而 AutoJs.getInstance() 位于依赖方向相反的 app 模块，autojs 模块无法引用。
     */
    @Nullable
    public ScreenCapturer getScreenCapturer() {
        return mScreenCaptureRequester.getScreenCapturer();
    }

    /**
     * 主动交还截屏权限（对应 JS 的 images.releaseScreenCapture()）。
     *
     * 与 {@link #releaseScreenCapturer()} 的区别：后者只清本引擎的帧缓存、保留共享 capturer；
     * 本方法会停止 MediaProjection，系统层面的投屏会话结束、状态栏投屏通知消失。
     *
     * 用途：部分 app 会检测「本机是否正在录屏」并据此拒绝服务，而截屏权限一旦申请过就会
     * 持续持有到进程结束。脚本在不需要截图时可调用本方法交还，之后再次 requestScreenCapture
     * 会重新弹授权（除非已通过 appops 永久授权）。
     *
     * 注意影响所有脚本：capturer 是跨引擎共享的。
     *
     * @return 调用前是否确实持有截屏权限
     */
    public boolean releaseScreenCapture() {
        //本引擎的帧缓存也要清：它引用的 Image 属于即将被释放的 capturer
        discardPreCapture();
        return mScreenCaptureRequester.releaseScreenCapture();
    }

    /** 当前是否持有截屏权限（持有期间系统显示投屏通知、可被其他 app 探测到） */
    public boolean isScreenCaptureHeld() {
        return mScreenCaptureRequester.isScreenCaptureHeld();
    }

    public Point findImage(ImageWrapper image, ImageWrapper template) {
        return findImage(image, template, 0.9f, null);
    }

    public Point findImage(ImageWrapper image, ImageWrapper template, float threshold) {
        return findImage(image, template, threshold, null);
    }

    public Point findImage(ImageWrapper image, ImageWrapper template, float threshold, Rect rect) {
        return findImage(image, template, 0.7f, threshold, rect, TemplateMatching.MAX_LEVEL_AUTO);
    }

    public Point findImage(ImageWrapper image, ImageWrapper template, float weakThreshold, float threshold, Rect rect, int maxLevel) {
        initOpenCvIfNeeded();
        if (image == null)
            throw new NullPointerException("image = null");
        if (template == null)
            throw new NullPointerException("template = null");
        Mat src = image.getMat();
        if (rect != null) {
            src = new Mat(src, rect);
        }
        org.opencv.core.Point point = TemplateMatching.fastTemplateMatching(src, template.getMat(), TemplateMatching.MATCHING_METHOD_DEFAULT,
                weakThreshold, threshold, maxLevel);
        if (point != null) {
            if (rect != null) {
                point.x += rect.x;
                point.y += rect.y;
            }
            point.x = mScreenMetrics.scaleX((int) point.x);
            point.y = mScreenMetrics.scaleX((int) point.y);
        }
        if (src != image.getMat()) {
            OpenCVHelper.release(src);
        }
        return point;
    }

    public List<TemplateMatching.Match> matchTemplate(ImageWrapper image, ImageWrapper template, float weakThreshold, float threshold, Rect rect, int maxLevel, int limit) {
        initOpenCvIfNeeded();
        if (image == null)
            throw new NullPointerException("image = null");
        if (template == null)
            throw new NullPointerException("template = null");
        Mat src = image.getMat();
        if (rect != null) {
            src = new Mat(src, rect);
        }
        List<TemplateMatching.Match> result = TemplateMatching.fastTemplateMatching(src, template.getMat(), Imgproc.TM_CCOEFF_NORMED,
                weakThreshold, threshold, maxLevel, limit);
        for (TemplateMatching.Match match : result) {
            Point point = match.point;
            if (rect != null) {
                point.x += rect.x;
                point.y += rect.y;
            }
            point.x = mScreenMetrics.scaleX((int) point.x);
            point.y = mScreenMetrics.scaleX((int) point.y);
        }
        if (src != image.getMat()) {
            OpenCVHelper.release(src);
        }
        return result;
    }

    public Mat newMat() {
        return new Mat();
    }

    public Mat newMat(Mat mat, Rect roi) {
        return new Mat(mat, roi);
    }

    public void initOpenCvIfNeeded() {
        if (mOpenCvInitialized || OpenCVHelper.isInitialized()) {
            return;
        }
        Activity currentActivity = mScriptRuntime.app.getCurrentActivity();
        Context context = currentActivity == null ? mContext : currentActivity;
        mScriptRuntime.console.info("opencv initializing");
        if (Looper.myLooper() == Looper.getMainLooper()) {
            OpenCVHelper.initIfNeeded(context, () -> {
                mOpenCvInitialized = true;
                mScriptRuntime.console.info("opencv initialized");
            });
        } else {
            VolatileDispose<Boolean> result = new VolatileDispose<>();
            OpenCVHelper.initIfNeeded(context, () -> {
                mOpenCvInitialized = true;
                result.setAndNotify(true);
                mScriptRuntime.console.info("opencv initialized");
            });
            result.blockedGet();
        }

    }
}
