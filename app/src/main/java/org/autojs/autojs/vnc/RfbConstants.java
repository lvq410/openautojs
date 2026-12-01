package org.autojs.autojs.vnc;

/**
 * RFB（VNC）协议常量。
 *
 * 协议依据：RFC 6143 "The Remote Framebuffer Protocol"
 * https://datatracker.ietf.org/doc/html/rfc6143
 * 以及社区维护的扩展版规范：https://github.com/rfbproto/rfbproto
 *
 * 本项目实现的是 3.8 版本的一个务实子集：
 *   - 认证：仅 VNC Authentication（DES challenge-response）
 *   - 编码：Tight 编码的两个子类型（Fill / JPEG），外加 Raw 作为降级
 *   - 不做：zlib 压缩流、CopyRect、多屏、剪贴板
 */
public final class RfbConstants {

    private RfbConstants() {
        //工具类，禁止实例化
    }

    // ==================== 协议版本 ====================

    /**
     * 服务端宣告的版本。3.8 是当前主流客户端（TightVNC/RealVNC/TigerVNC）都支持的最高通用版本。
     * 客户端可能回一个更低的版本号（如 3.3），本实现按 3.8 流程处理，仅记录日志。
     */
    public static final String VERSION_3_8 = "RFB 003.008\n";

    // ==================== 安全类型 ====================

    /** 无认证。仅用于开发期调试协议握手，正式版本强制使用 VNC 认证 */
    public static final int SEC_NONE = 1;

    /** VNC Authentication：DES 对 16 字节 challenge 加密后回传 */
    public static final int SEC_VNC_AUTH = 2;

    /** SecurityResult 状态码：认证通过 */
    public static final int SEC_RESULT_OK = 0;

    /** SecurityResult 状态码：认证失败 */
    public static final int SEC_RESULT_FAILED = 1;

    // ==================== 客户端消息类型 ====================

    /** 客户端请求设置像素格式 */
    public static final int MSG_SET_PIXEL_FORMAT = 0;

    /** 客户端告知支持的编码类型列表 */
    public static final int MSG_SET_ENCODINGS = 2;

    /** 客户端请求刷新某区域 */
    public static final int MSG_FRAMEBUFFER_UPDATE_REQUEST = 3;

    /** 客户端按键事件 */
    public static final int MSG_KEY_EVENT = 4;

    /** 客户端指针（鼠标/触摸）事件 */
    public static final int MSG_POINTER_EVENT = 5;

    /** 客户端发送剪贴板文本，本项目不支持，读取后丢弃 */
    public static final int MSG_CLIENT_CUT_TEXT = 6;

    // ==================== 服务端消息类型 ====================

    /** FramebufferUpdate：唯一需要主动发送的消息类型 */
    public static final int SERVER_MSG_FRAMEBUFFER_UPDATE = 0;

    // ==================== 编码类型 ====================

    /** Raw 编码：逐像素直传，无压缩。用于客户端不支持 Tight 时的降级 */
    public static final int ENCODING_RAW = 0;

    /** Tight 编码：本项目只用它的 Fill 与 JPEG 两个子类型 */
    public static final int ENCODING_TIGHT = 7;

    /**
     * Hextile 编码：16x16 分块，支持纯色块压缩。
     * 用于不支持 Tight 但支持 Hextile 的客户端（如 RealVNC Viewer），
     * 相比 Raw 能把手机 UI 的画面数据量降低一个数量级。
     */
    public static final int ENCODING_HEXTILE = 5;

    /**
     * Tight 压缩控制字节的高半字节（前已左移 4 位）。
     * 低半字节是 zlib 流复位标志，本项目不使用 zlib，固定填 0。
     */
    public static final int TIGHT_FILL = 0x80;
    public static final int TIGHT_JPEG = 0x90;

    /**
     * Tight 规定单个矩形的宽度上限。
     * 超过则必须拆成多个矩形，否则客户端会解析错位。
     */
    public static final int TIGHT_MAX_RECT_WIDTH = 2048;

    // ==================== 指针事件按键掩码 ====================

    /** button-mask 的位定义（bit0 起） */
    public static final int BTN_LEFT = 1;
    public static final int BTN_MIDDLE = 2;
    public static final int BTN_RIGHT = 4;
    /** 这些位在协议里是"滚动"语义，按下时对应的 bit 会被置位再清除 */
    public static final int BTN_WHEEL_UP = 8;
    public static final int BTN_WHEEL_DOWN = 16;

    // ==================== X11 keysym（VNC 的 KeyEvent 使用 keysym 而非 Android keycode） ====================

    public static final int XK_BackSpace = 0xff08;
    public static final int XK_Tab = 0xff09;
    public static final int XK_Return = 0xff0d;
    public static final int XK_Escape = 0xff1b;
    public static final int XK_Home = 0xff50;
    public static final int XK_Left = 0xff51;
    public static final int XK_Up = 0xff52;
    public static final int XK_Right = 0xff53;
    public static final int XK_Down = 0xff54;
    public static final int XK_Page_Up = 0xff55;
    public static final int XK_Page_Down = 0xff56;
    public static final int XK_End = 0xff57;

    // ==================== 服务端基本信息 ====================

    /** 默认监听端口。5900 是 VNC 的标准端口，6000 会与之冲突 */
    public static final int DEFAULT_PORT = 5900;

    /** ServerInit 里回给客户端的桌面名 */
    public static final String DESKTOP_NAME = "Lvt4AJs";

    /**
     * 服务端宣告的像素格式参数（ServerInit 与 SetPixelFormat 的 16 字节结构）。
     *
     * 选 32bpp + 24 位深 + 小端，是为了与 Android Bitmap.Config.ARGB_8888 的
     * 内存布局（每像素 4 字节，字节序 R,G,B,A）直接对应，编码时无需逐像素重排。
     */
    public static final int PIXEL_BPP = 32;
    public static final int PIXEL_DEPTH = 24;
    public static final boolean PIXEL_BIG_ENDIAN = false;
    public static final boolean PIXEL_TRUE_COLOR = true;
    public static final int PIXEL_RED_MAX = 255;
    public static final int PIXEL_GREEN_MAX = 255;
    public static final int PIXEL_BLUE_MAX = 255;
    public static final int PIXEL_RED_SHIFT = 16;
    public static final int PIXEL_GREEN_SHIFT = 8;
    public static final int PIXEL_BLUE_SHIFT = 0;

    /** 每像素字节数，由 PIXEL_BPP / 8 得出 */
    public static final int BYTES_PER_PIXEL = PIXEL_BPP / 8;
}
