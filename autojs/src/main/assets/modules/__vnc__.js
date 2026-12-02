
/**
 * VNC 远程控制模块（脚本侧接口）。
 *
 * 场景：挂机手机需要长期开着 VNC 供远程查看，脚本定时做保活检查——
 * 发现 VNC 没跑（或跑着但投影已失效）就重新拉起。
 *
 * 实现说明：VNC 服务由 app 模块的 org.autojs.autojs.vnc.VncService 提供，
 * 而 autojs 模块无法在编译期反向依赖 app 模块。但 Rhino 运行时是单一 classloader，
 * 故这里按全限定类名在运行时解析该类（与 __floaty__.js 控制悬浮小球的做法一致）。
 * 类缺失时（如精简构建）所有接口降级为安全默认值，不会抛错打断脚本。
 */
module.exports = function(runtime, global) {
    var vnc = {};

    var _resolved = false, _service = null;

    /**
     * 运行时解析 VncService。用 isRunning() 做探测调用：
     * 类缺失时会抛错，据此判断当前构建是否包含 VNC 功能。
     */
    function vncService() {
        if (_resolved) return _service;
        _resolved = true;
        try {
            var clazz = Packages.org.autojs.autojs.vnc.VncService;
            clazz.isRunning();
            _service = clazz;
        } catch (e) {
            _service = null;
        }
        return _service;
    }

    /** 本构建是否包含 VNC 功能 */
    vnc.isSupported = function() {
        return vncService() != null;
    };

    /**
     * 服务是否在运行（进程活着）。
     *
     * 注意：这不代表能正常出画面——投影可能已被其他应用抢走，
     * 此时服务还在但取不到帧。判断"是否真能用"请用 isHealthy()。
     */
    vnc.isRunning = function() {
        var svc = vncService();
        return svc ? svc.isRunning() : false;
    };

    /**
     * 服务是否健康：进程活着且截屏投影仍可用。
     * 脚本保活应以这个为准——只看 isRunning 会把"黑屏的僵尸服务"当成正常。
     */
    vnc.isHealthy = function() {
        var svc = vncService();
        return svc ? svc.isHealthy() : false;
    };

    /** 当前是否持有可用的截屏权限（按投影是否可用来判断，不只看对象存在） */
    vnc.hasScreenCapture = function() {
        var svc = vncService();
        return svc ? svc.hasScreenCapture() : false;
    };

    /**
     * 启动 VNC 服务。
     *
     * 需要调用方已持有截屏权限——脚本通常启动时就调过 requestScreenCapture，
     * 此处可直接复用同一个投影。**若没有权限，本方法会返回 false 而不是弹窗**：
     * 后台无法拉起系统的授权 Activity，必须由脚本自己在前台调用
     * requestScreenCapture() 申请。
     *
     * 服务若已存在但投影失效，内部会先停掉再重启，无需调用方处理。
     *
     * @return true 表示已发起启动；false 表示无可用截屏权限或当前构建不支持
     */
    vnc.start = function() {
        var svc = vncService();
        if (!svc) return false;
        try {
            return svc.start(global.context);
        } catch (e) {
            return false;
        }
    };

    /** 停止 VNC 服务 */
    vnc.stop = function() {
        var svc = vncService();
        if (!svc) return;
        try {
            svc.stop(global.context);
        } catch (e) {
            //忽略：停止失败不影响脚本继续
        }
    };

    /** 当前连着的客户端数量，可用于判断有没有人在远程看 */
    vnc.getClientCount = function() {
        var svc = vncService();
        return svc ? svc.getClientCount() : 0;
    };

    return vnc;
}
