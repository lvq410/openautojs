/**
 * 录屏模块（脚本侧接口）。
 *
 * 用途：定时任务开始前开启、结束后停止，任务若失败，第二天可以回放录下的
 * 视频复盘——异常发生前的好几个页面都能看到，而不只是一张异常截图。
 *
 * 实现说明：真正的录制由 autojs 模块内的 com.stardust.autojs.core.recorder.ScreenRecorder
 * 完成，它复用脚本截图/VNC 共用的那个 ScreenCapturer，不新建 MediaProjection，
 * 因此不会抢占截屏权限。与 __vnc__.js 不同，本类与它同处 autojs 模块，
 * 可以直接引用，无需运行时反射。
 *
 * 典型用法：
 * <pre>
 * 录屏.start({dir: "/sdcard/录屏/蚂蚁", segmentMs: 10*60*1000});
 * try {
 *     doTask();
 * } finally {
 *     录屏.stop();   // 无论成功失败都要停，否则靠 maxDurationMs 兜底
 * }
 * </pre>
 */
module.exports = function(runtime, global) {
    var recorder = {};

    var ScreenRecorder = Packages.com.stardust.autojs.core.recorder.ScreenRecorder;

    /** 当前活动的录制器实例；null 表示未在录制 */
    var current = null;
    /** 最近一次失败的原因，正常时为 null */
    var lastError = null;
    /** 本次录制已产出的文件（跨分段累积），stop() 后仍可查 */
    var recordedFiles = [];

    //默认参数：目标分辨率低、帧率低——复盘只需要看清页面内容。
    //1fps / 540p / 200kbps 下，10 分钟一段约 15MB，2 小时约 180MB。
    var DEFAULT_SEGMENT_MS = 10 * 60 * 1000;          // 分段时长 10 分钟
    var DEFAULT_MAX_DURATION_MS = 3 * 60 * 60 * 1000; // 最长存活 3 小时
    var DEFAULT_WIDTH = 540;
    var DEFAULT_FPS = 1;
    var DEFAULT_BIT_RATE = 200 * 1000;

    /**
     * 开始录制。
     *
     * @param options {object} 可选配置，全部有默认值：
     *   <ul>
     *   <li>dir {string} 输出目录，默认 /sdcard/录屏/&lt;当天日期&gt;</li>
     *   <li>segmentMs {number} 分段时长（毫秒），默认 10 分钟；传 0 表示不分段</li>
     *   <li>maxDurationMs {number} 最长录制时长，默认 3 小时；到时自动停止，
     *       防止脚本异常没执行到 stop() 时无限录制。传 0 表示不限</li>
     *   <li>width {number} 视频宽度，默认 540，高度按屏幕比例自动推算</li>
     *   <li>fps {number} 帧率，默认 1</li>
     *   <li>bitRate {number} 码率（bps），默认 200000</li>
     *   </ul>
     * @return true 表示已开始录制；false 表示失败（原因见 lastError()）
     */
    recorder.start = function(options) {
        options = options || {};
        if (recorder.isRecording()) {
            //已在录制中，重复调用视为成功，避免脚本重复 start 导致状态错乱
            return true;
        }
        try {
            var dir = options.dir || defaultDir();
            var segmentMs = options.segmentMs === undefined ? DEFAULT_SEGMENT_MS : options.segmentMs;
            var maxDurationMs = options.maxDurationMs === undefined
                    ? DEFAULT_MAX_DURATION_MS : options.maxDurationMs;
            var width = options.width || DEFAULT_WIDTH;
            var fps = options.fps || DEFAULT_FPS;
            var bitRate = options.bitRate || DEFAULT_BIT_RATE;

            //取脚本截图在用的那个 ScreenCapturer。必须是同一个实例——
            //另建一个会申请新的 MediaProjection，把脚本和 VNC 的投影顶掉
            var capturer = runtime.images.getScreenCapturer();
            if (!capturer) {
                lastError = "无可用截屏权限，请先 requestScreenCapture()";
                return false;
            }

            //global.context 用于读屏幕旋转角（横屏时把画面转向竖置），
            //与 __vnc__.js 里调用 svc.start(global.context) 的取法一致
            var r = new ScreenRecorder(capturer, global.context, new java.io.File(dir),
                    segmentMs, maxDurationMs, width, fps, bitRate);
            if (!r.start()) {
                lastError = r.getLastError();
                return false;
            }
            current = r;
            recordedFiles = [];
            lastError = null;
            return true;
        } catch (e) {
            lastError = String(e);
            return false;
        }
    };

    /**
     * 停止录制，等待最后一段写完 MP4 索引。
     *
     * @return {string[]} 本次录制的所有分段文件路径。视频按「开始-结束」命名，
     *         文件名本身就能看出这段覆盖的时间范围
     */
    recorder.stop = function() {
        if (!current) {
            return recordedFiles;
        }
        try {
            recordedFiles = toJsArray(current.stop());
        } catch (e) {
            lastError = String(e);
        } finally {
            current = null;
        }
        return recordedFiles;
    };

    recorder.isRecording = function() {
        try {
            return current != null && current.isRecording();
        } catch (e) {
            return false;
        }
    };

    /**
     * 最近一次失败的原因；正常时为 null。
     * 最常见的失败是「无可用截屏权限」，此时应先调用 requestScreenCapture()。
     */
    recorder.lastError = function() {
        return lastError;
    };

    /** 本次录制的文件路径列表（录制中调用会返回已完成的分段） */
    recorder.getFiles = function() {
        if (current) {
            try {
                return toJsArray(current.getFiles());
            } catch (e) {
                //落到下面返回已缓存的结果
            }
        }
        return recordedFiles;
    };

    /** 视频分辨率，便于脚本日志里打印确认 */
    recorder.getSize = function() {
        if (!current) {
            return null;
        }
        try {
            return {width: current.getWidth(), height: current.getHeight()};
        } catch (e) {
            return null;
        }
    };

    /**
     * 清理录制目录，只保留最近的若干个文件。
     *
     * 长时间挂机时录屏文件会持续累积，建议每次任务结束后顺手清理一次。
     *
     * @param dir {string} 目录。若开启了 recursive，则连同其子目录一起清理
     * @param keepLast {number} 保留最近多少个文件，默认 20
     * @param pattern {string} 文件名正则，默认 /\.mp4$/，避免误删目录里的其他文件
     * @param recursive {boolean} 是否递归清理子目录，默认 false。
     *        按日期分子目录存放时传 true，否则会跨天无限累积
     * @return {number} 实际删除的文件数
     */
    recorder.cleanup = function(dir, keepLast, pattern, recursive) {
        keepLast = keepLast === undefined ? 20 : keepLast;
        var filter = pattern ? new RegExp(pattern) : /\.mp4$/;
        try {
            var files = collectFiles(new java.io.File(dir), filter, recursive);
            if (files.length <= keepLast) {
                return 0;
            }
            //按修改时间升序，删掉最旧的
            files.sort(function(a, b) {
                return a.lastModified() - b.lastModified();
            });
            var removed = 0;
            for (var j = 0; j < files.length - keepLast; j++) {
                if (files[j].delete()) {
                    removed++;
                }
            }
            return removed;
        } catch (e) {
            lastError = String(e);
            return 0;
        }
    };

    /** 收集目录下匹配的文件；recursive 时连同子目录一起收 */
    function collectFiles(dir, filter, recursive) {
        var result = [];
        if (!dir || !dir.exists() || !dir.isDirectory()) {
            return result;
        }
        var listing = dir.listFiles();
        if (!listing) {
            return result;
        }
        for (var i = 0; i < listing.length; i++) {
            var f = listing[i];
            if (f.isDirectory()) {
                if (recursive) {
                    var sub = collectFiles(f, filter, recursive);
                    for (var k = 0; k < sub.length; k++) {
                        result.push(sub[k]);
                    }
                }
            } else if (filter.test(String(f.getName()))) {
                result.push(f);
            }
        }
        return result;
    }

    /** 默认输出目录：按日期分目录，避免单个目录下文件过多 */
    function defaultDir() {
        var fmt = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault());
        return "/sdcard/录屏/" + fmt.format(new java.util.Date());
    }

    /** 把 Java List&lt;String&gt; 转成 JS 数组（Rhino 里 Java 集合不能直接用 JS 的 length/index） */
    function toJsArray(javaList) {
        var arr = [];
        if (!javaList) {
            return arr;
        }
        var it = javaList.iterator();
        while (it.hasNext()) {
            arr.push(String(it.next()));
        }
        return arr;
    }

    //中文别名：脚本里用「录屏.start(...)」更直观。
    //直接挂到 global 上——init.js 传入的 global 就是脚本作用域对象，
    //与它把自己注册成 recorder 并不冲突，两个名字指向同一个对象。
    global.录屏 = recorder;

    return recorder;
}
