package org.autojs.autojs.vnc;

import android.graphics.Path;

import androidx.annotation.Nullable;

import com.stardust.view.accessibility.AccessibilityService;

/**
 * 把 VNC 客户端发来的输入事件转成 Android 手势 / 全局动作。
 *
 * ============================ 为什么自己实现而不复用 GlobalActionAutomator ============================
 * automator 模块里的 {@code GlobalActionAutomator} 已经把 click/swipe 封装好了，但它的同步版本
 * 用 VolatileDispose 阻塞等待手势回调，且无 Handler 时会自己 Looper.prepare()+looper()。
 * VNC 每条连接跑在专属线程上，且**完全不需要阻塞等待结果**——客户端发出点击后
 * 我们只要把它转成手势提交即可，成功与否对协议流程没有影响。
 * 直接调 dispatchGesture(desc, null, null) 是 fire-and-forget，没有线程模型约束，最省事也最稳。
 * ==========================================================================================
 *
 * 已知取舍（用户已确认）：无障碍只能"一次性提交整段手势"，无法流式拖拽。
 * 所以远端拖动的体验是"松手后一次性滑动"，而不是实时跟随。
 */
public class RemoteInputInjector {

    /**
     * 判定"点击"还是"滑动"的位移阈值（像素）。
     * 小于它就当作点击——手指按下时的轻微抖动不应被识别成滑动。
     */
    private static final int TAP_SLOP = 20;

    /** 点击的按压时长，取系统默认 tap 时长量级 */
    private static final long TAP_DURATION = 100;

    /** 滑动时长，太长会显得粘滞，太短可能被识别成甩动 */
    private static final long SWIPE_DURATION = 250;

    /** 滚轮一格对应的滑动距离（像素） */
    private static final int WHEEL_STEP = 300;

    /** VNC 帧与设备屏幕的坐标比例，1f 表示两者尺寸一致 */
    private final float mScaleX;
    private final float mScaleY;

    /** 记录按下的位置，用于在松开时判断是点击还是滑动 */
    private int mPressX = -1;
    private int mPressY = -1;
    private boolean mPressed = false;

    public RemoteInputInjector(int frameWidth, int frameHeight, int deviceWidth, int deviceHeight) {
        //正常情况下两者一致（ServerInit 宣告的就是设备屏幕尺寸），这里只是防御性换算
        mScaleX = frameWidth > 0 ? (float) deviceWidth / frameWidth : 1f;
        mScaleY = frameHeight > 0 ? (float) deviceHeight / frameHeight : 1f;
    }

    /**
     * 无障碍服务当前是否可用。
     * 不可用时输入会被静默忽略——VNC 仍能看画面，只是不能操作。
     */
    public boolean isAvailable() {
        return AccessibilityService.Companion.getInstance() != null;
    }

    @Nullable
    private AccessibilityService service() {
        AccessibilityService svc = AccessibilityService.Companion.getInstance();
        if (svc == null && !mWarnedNoService) {
            //只提示一次，避免每次触摸都刷屏
            mWarnedNoService = true;
            android.util.Log.w("VncInput", "无障碍服务不可用，远端输入将被忽略（画面仍可正常查看）");
        }
        return svc;
    }

    /** 是否已经提示过"无障碍服务不可用"，避免日志刷屏 */
    private boolean mWarnedNoService = false;

    /**
     * 处理 PointerEvent（RFB 消息类型 5）。
     *
     * @param buttonMask 按键掩码，bit0=左键（触摸按下）
     * @param x          VNC 帧内的横坐标
     * @param y          VNC 帧内的纵坐标
     */
    public void onPointer(int buttonMask, int x, int y) {
        int dx = scaleX(x);
        int dy = scaleY(y);
        android.util.Log.d("VncInput", "PointerEvent mask=" + buttonMask
                + " 原始=(" + x + "," + y + ") 转换后=(" + dx + "," + dy + ")"
                + " scale=(" + mScaleX + "," + mScaleY + ")");

        //滚轮：协议里是"按下即滚动"，没有对应的抬起事件
        if ((buttonMask & RfbConstants.BTN_WHEEL_UP) != 0) {
            swipe(dx, dy, dx, dy - WHEEL_STEP);
            return;
        }
        if ((buttonMask & RfbConstants.BTN_WHEEL_DOWN) != 0) {
            swipe(dx, dy, dx, dy + WHEEL_STEP);
            return;
        }

        boolean leftDown = (buttonMask & RfbConstants.BTN_LEFT) != 0;
        if (leftDown && !mPressed) {
            //按下：只记录起点，不立即动作——因为不知道用户是要点击还是要拖
            mPressX = dx;
            mPressY = dy;
            mPressed = true;
        } else if (!leftDown && mPressed) {
            //松开：根据位移决定是点击还是滑动
            mPressed = false;
            int fromX = mPressX;
            int fromY = mPressY;
            mPressX = -1;
            mPressY = -1;
            int ddx = Math.abs(dx - fromX);
            int ddy = Math.abs(dy - fromY);
            if (ddx < TAP_SLOP && ddy < TAP_SLOP) {
                click(dx, dy);
            } else {
                swipe(fromX, fromY, dx, dy);
            }
        }
        //按住状态下移动（buttonMask 仍带 bit0）：忽略。
        //无障碍无法实现流式拖拽，最终滑动会在松开时一次性完成
    }

    /**
     * 处理 KeyEvent（RFB 消息类型 4）。
     *
     * keysym 是 X11 的键码，不是 Android 的 keycode。
     * 本项目只支持能映射到全局动作的几个键——任意按键注入需要 root，已确认不做。
     *
     * @param keysym X11 keysym
     * @param down   true 为按下，false 为抬起；只在按下时响应，避免一次按键触发两次
     */
    public void onKey(int keysym, boolean down) {
        if (!down) {
            return;
        }
        AccessibilityService svc = service();
        if (svc == null) {
            return;
        }
        switch (keysym) {
            case RfbConstants.XK_Escape:
            case RfbConstants.XK_BackSpace:
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                break;
            case RfbConstants.XK_Home:
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
                break;
            case RfbConstants.XK_End:
            case RfbConstants.XK_Page_Down:
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS);
                break;
            default:
                //其余按键不支持：无 root 时无法注入任意 keyevent
                break;
        }
    }

    /**
     * 提交一次点击。
     *
     * 路径只做 moveTo 不做 lineTo：GestureDescription 接受"单点无位移"的路径，
     * 系统会把它解释为在一点上按下并保持到 duration 结束，即标准的 tap。
     * 若画一条 1px 的 lineTo，部分系统会判定为极短滑动，导致点击不生效
     * （实测：同样的坐标，加 1px 位移拉不下通知栏，纯单点可以）。
     */
    public boolean click(int x, int y) {
        Path path = new Path();
        path.moveTo(x, y);
        return dispatch(path, TAP_DURATION);
    }

    /** 提交一次直线滑动 */
    public boolean swipe(int x1, int y1, int x2, int y2) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return dispatch(path, SWIPE_DURATION);
    }

    /**
     * 把手势提交给无障碍服务。
     *
     * 回调传 null、handler 传 null：我们对结果不感兴趣，
     * 也不需要回调在特定线程执行，fire-and-forget 即可。
     */
    private boolean dispatch(Path path, long duration) {
        AccessibilityService svc = service();
        if (svc == null) {
            return false;
        }
        try {
            android.accessibilityservice.GestureDescription.StrokeDescription stroke =
                    new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, duration);
            android.accessibilityservice.GestureDescription desc =
                    new android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build();
            //必须传回调才能知道手势是否真的被执行：
            //dispatchGesture 返回 true 只表示"已受理"，系统可能随后取消它
            //（例如被后续手势打断、坐标越界、屏幕锁定等）。
            android.accessibilityservice.AccessibilityService.GestureResultCallback callback =
                    new android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                        @Override
                        public void onCompleted(android.accessibilityservice.GestureDescription gd) {
                            android.util.Log.d("VncInput", "手势执行完成");
                        }

                        @Override
                        public void onCancelled(android.accessibilityservice.GestureDescription gd) {
                            android.util.Log.w("VncInput", "手势被取消");
                        }
                    };
            boolean ok = svc.dispatchGesture(desc, callback, null);
            android.util.Log.d("VncInput", "dispatchGesture 受理=" + ok + " duration=" + duration);
            return ok;
        } catch (Exception e) {
            //手势被拒绝（例如服务已断开、坐标越界）
            android.util.Log.w("VncInput", "dispatchGesture 异常", e);
            return false;
        }
    }

    private int scaleX(int x) {
        return Math.round(x * mScaleX);
    }

    private int scaleY(int y) {
        return Math.round(y * mScaleY);
    }
}
