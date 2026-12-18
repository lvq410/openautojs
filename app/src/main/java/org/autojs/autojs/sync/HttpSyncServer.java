package org.autojs.autojs.sync;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.util.Log;

import com.stardust.autojs.ScriptEngineService;
import com.stardust.autojs.engine.ScriptEngine;
import com.stardust.autojs.execution.ExecutionConfig;
import com.stardust.autojs.execution.ScriptExecution;
import com.stardust.autojs.script.AutoFileSource;
import com.stardust.autojs.script.JavaScriptFileSource;
import com.stardust.autojs.script.ScriptSource;

import org.autojs.autojs.Pref;
import org.autojs.autojs.autojs.AutoJs;
import org.autojs.autojs.model.script.ScriptFile;
import org.autojs.autojs.tool.WifiTool;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 轻量内置 HTTP/1.1 同步与远程控制服务器（零第三方网络框架依赖）。
 *
 * 采用纯 {@link ServerSocket} 而非 Ktor Netty 的原因：
 *   1. {@code start()} 同步绑定端口，若端口被占用可立即返回 false，让 Service 与侧边栏开关准确回弹；
 *   2. 协议面极窄（仅局域网/内网穿透下的 PC Debugger 调用），流式 PUT/GET 文件直接走原生流拷贝，内存开销极小。
 *
 * 支持的接口：
 *   - {@code GET  /info}
 *       返回设备信息（deviceType = Brand_Model、brand、model、scriptDir、ips、runningScripts）
 *   - {@code GET  /list?dir=/脚本/AntForest/Redmi_25053RT47C}
 *       列出指定目录下的文件（含 name、isDir、size、mtime、md5）
 *   - {@code GET  /file?path=/脚本/...}
 *       下载指定文件二进制内容
 *   - {@code PUT  /file?path=/脚本/...[&mtime=1700000000000]}
 *       上传并原子覆盖指定文件（先写同目录隐藏临时文件再 rename，防止脚本读到半截文件）
 *   - {@code DELETE /file?path=/脚本/...}
 *       删除指定文件
 *   - {@code GET  /debug-server} & {@code POST /debug-server}
 *       读取或更新 {@code <scriptDir>/debug_server_conf.json}
 *   - {@code POST /script/run?path=/脚本/xxx.js[&restart=true]}
 *       远程启动（或重启）手机上的脚本
 *   - {@code POST /script/stop[?path=/脚本/xxx.js]}
 *       按路径停止指定脚本；未传 path 时停止所有运行中脚本
 */
public class HttpSyncServer {

    private static final String TAG = "HttpSyncServer";
    private static final int SOCKET_TIMEOUT_MS = 30_000;
    private static final int MAX_HEADER_BYTES = 32 * 1024;

    private final Context mContext;
    private final int mPort;

    private volatile boolean mRunning = false;
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;
    private ExecutorService mWorkerPool;

    public HttpSyncServer(Context context, int port) {
        mContext = context.getApplicationContext();
        mPort = port;
    }

    public boolean isRunning() {
        return mRunning;
    }

    public synchronized boolean start() {
        if (mRunning) {
            return true;
        }
        try {
            mServerSocket = new ServerSocket();
            mServerSocket.setReuseAddress(true);
            mServerSocket.bind(new InetSocketAddress(mPort));
        } catch (IOException e) {
            Log.e(TAG, "绑定端口 " + mPort + " 失败: " + e);
            closeServerSocket();
            return false;
        }

        mRunning = true;
        mWorkerPool = Executors.newCachedThreadPool();
        mAcceptThread = new Thread(this::acceptLoop, "http-sync-accept");
        mAcceptThread.setDaemon(true);
        mAcceptThread.start();
        Log.i(TAG, "HTTP 同步服务已启动，监听端口 " + mPort);
        return true;
    }

    public synchronized void stop() {
        mRunning = false;
        closeServerSocket();
        if (mWorkerPool != null) {
            mWorkerPool.shutdownNow();
            mWorkerPool = null;
        }
        mAcceptThread = null;
        Log.i(TAG, "HTTP 同步服务已停止");
    }

    private void closeServerSocket() {
        if (mServerSocket != null) {
            try {
                mServerSocket.close();
            } catch (IOException ignored) {
            }
            mServerSocket = null;
        }
    }

    private void acceptLoop() {
        while (mRunning) {
            try {
                final Socket socket = mServerSocket.accept();
                if (!mRunning) {
                    closeQuietly(socket);
                    break;
                }
                ExecutorService pool = mWorkerPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleConnection(socket));
                } else {
                    closeQuietly(socket);
                }
            } catch (IOException e) {
                if (!mRunning) {
                    break;
                }
                Log.w(TAG, "accept 异常: " + e);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /**
     * 处理单个 TCP 连接（支持 HTTP/1.1 Keep-Alive 复用，也兼容短连接）。
     */
    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // 支持同一 TCP 连接上连续处理多个请求（reqwest 默认连接池复用）
            while (mRunning && !socket.isClosed()) {
                HttpRequest req = readRequestHeaders(in);
                if (req == null) {
                    break; // 客户端正常关闭连接
                }
                boolean keepAlive = !"close".equalsIgnoreCase(req.headers.get("connection"));
                try {
                    dispatch(req, in, out, keepAlive);
                } catch (Exception e) {
                    Log.w(TAG, "处理请求异常 " + req.method + " " + req.rawTarget, e);
                    sendJsonError(out, 500, String.valueOf(e.getMessage()), false);
                    break;
                }
                if (!keepAlive) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // Keep-Alive 空闲超时或对端断开，属正常现象
        } finally {
            closeQuietly(socket);
        }
    }

    private void dispatch(HttpRequest req, InputStream in, OutputStream out, boolean keepAlive) throws Exception {
        String path = req.path;
        String method = req.method;

        if ("GET".equals(method) && "/info".equals(path)) {
            drainBody(in, req);
            handleInfo(out, keepAlive);
            return;
        }
        if ("GET".equals(method) && "/list".equals(path)) {
            drainBody(in, req);
            handleList(req, out, keepAlive);
            return;
        }
        if ("GET".equals(method) && "/file".equals(path)) {
            drainBody(in, req);
            handleGetFile(req, out, keepAlive);
            return;
        }
        if ("PUT".equals(method) && "/file".equals(path)) {
            handlePutFile(req, in, out, keepAlive);
            return;
        }
        if ("DELETE".equals(method) && "/file".equals(path)) {
            drainBody(in, req);
            handleDeleteFile(req, out, keepAlive);
            return;
        }
        if ("/debug-server".equals(path)) {
            if ("GET".equals(method)) {
                drainBody(in, req);
                handleGetDebugServer(out, keepAlive);
                return;
            }
            if ("POST".equals(method) || "PUT".equals(method)) {
                handleSetDebugServer(req, in, out, keepAlive);
                return;
            }
        }
        if ("POST".equals(method) && "/script/run".equals(path)) {
            byte[] body = readBodyBytes(in, req);
            handleScriptRun(req, body, out, keepAlive);
            return;
        }
        if ("POST".equals(method) && "/script/stop".equals(path)) {
            byte[] body = readBodyBytes(in, req);
            handleScriptStop(req, body, out, keepAlive);
            return;
        }

        drainBody(in, req);
        sendJsonError(out, 404, "Not Found: " + method + " " + path, keepAlive);
    }

    // ==================== 具体接口实现 ====================

    private void handleInfo(OutputStream out, boolean keepAlive) throws Exception {
        JSONObject obj = new JSONObject();
        // 与 common.js 中 `device.brand + '_' + device.model` 完全一致
        String deviceType = Build.BRAND + "_" + Build.MODEL;
        obj.put("deviceType", deviceType);
        obj.put("brand", Build.BRAND);
        obj.put("model", Build.MODEL);
        obj.put("sdkInt", Build.VERSION.SDK_INT);

        File extRoot = Environment.getExternalStorageDirectory();
        String scriptDirFull = Pref.getScriptDirPath();
        String scriptDirRel = toStorageRelativePath(extRoot, new File(scriptDirFull));
        obj.put("scriptDir", scriptDirRel);
        obj.put("scriptDirFull", scriptDirFull);
        obj.put("port", mPort);

        JSONArray ipArr = new JSONArray();
        for (WifiTool.IpItem item : WifiTool.getAllIpv4Addresses()) {
            JSONObject ipObj = new JSONObject();
            ipObj.put("iface", item.iface);
            ipObj.put("label", item.label);
            ipObj.put("ip", item.ip);
            ipArr.put(ipObj);
        }
        obj.put("ips", ipArr);
        obj.put("runningScripts", listRunningScriptsJson(extRoot));

        sendJson(out, 200, obj.toString(), keepAlive);
    }

    private void handleList(HttpRequest req, OutputStream out, boolean keepAlive) throws Exception {
        String dirParam = req.query.get("dir");
        if (dirParam == null || dirParam.trim().isEmpty()) {
            sendJsonError(out, 400, "missing query param: dir", keepAlive);
            return;
        }
        boolean includeMd5 = !"false".equalsIgnoreCase(req.query.get("md5"));
        File dir = resolveSafeFile(dirParam);
        if (dir == null) {
            sendJsonError(out, 403, "path out of external storage: " + dirParam, keepAlive);
            return;
        }
        if (!dir.exists()) {
            // 目录尚不存在时返回空数组而非报错，方便新机型首次同步图片素材
            JSONObject resp = new JSONObject();
            resp.put("exists", false);
            resp.put("files", new JSONArray());
            sendJson(out, 200, resp.toString(), keepAlive);
            return;
        }
        if (!dir.isDirectory()) {
            sendJsonError(out, 400, "not a directory: " + dirParam, keepAlive);
            return;
        }

        File[] listing = dir.listFiles();
        JSONArray arr = new JSONArray();
        if (listing != null) {
            for (File f : listing) {
                JSONObject item = new JSONObject();
                item.put("name", f.getName());
                item.put("isDir", f.isDirectory());
                item.put("size", f.isFile() ? f.length() : 0L);
                item.put("mtime", f.lastModified());
                if (includeMd5 && f.isFile()) {
                    String md5 = md5OfFile(f);
                    if (md5 != null) {
                        item.put("md5", md5);
                    }
                }
                arr.put(item);
            }
        }
        JSONObject resp = new JSONObject();
        resp.put("exists", true);
        resp.put("files", arr);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    private void handleGetFile(HttpRequest req, OutputStream out, boolean keepAlive) throws Exception {
        String pathParam = req.query.get("path");
        if (pathParam == null || pathParam.trim().isEmpty()) {
            sendJsonError(out, 400, "missing query param: path", keepAlive);
            return;
        }
        File file = resolveSafeFile(pathParam);
        if (file == null) {
            sendJsonError(out, 403, "path out of external storage: " + pathParam, keepAlive);
            return;
        }
        if (!file.exists() || !file.isFile()) {
            sendJsonError(out, 404, "file not found: " + pathParam, keepAlive);
            return;
        }

        long len = file.length();
        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + len + "\r\n"
                + "X-File-Mtime: " + file.lastModified() + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16 * 1024];
            long sent = 0;
            int n;
            while (sent < len && (n = fis.read(buf, 0, (int) Math.min(buf.length, len - sent))) != -1) {
                out.write(buf, 0, n);
                sent += n;
            }
        }
        out.flush();
    }

    private void handlePutFile(HttpRequest req, InputStream in, OutputStream out, boolean keepAlive) throws Exception {
        String pathParam = req.query.get("path");
        if (pathParam == null || pathParam.trim().isEmpty()) {
            drainBody(in, req);
            sendJsonError(out, 400, "missing query param: path", keepAlive);
            return;
        }
        File target = resolveSafeFile(pathParam);
        if (target == null) {
            drainBody(in, req);
            sendJsonError(out, 403, "path out of external storage: " + pathParam, keepAlive);
            return;
        }

        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            drainBody(in, req);
            sendJsonError(out, 500, "failed to mkdirs: " + parent.getAbsolutePath(), keepAlive);
            return;
        }

        // 先写同目录下的临时文件，写完再原子覆盖，避免脚本读到写了一半的 js / json
        File tmp = new File(parent, "." + target.getName() + "." + System.nanoTime() + ".tmp");
        long written = 0;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                written = copyRequestBodyToStream(in, req, fos);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                // 某些文件系统上目标已存在时 renameTo 可能失败，先删再移或直接流拷贝兜底
                if (target.exists() && !target.delete()) {
                    copyFileFallback(tmp, target);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                } else if (!tmp.renameTo(target)) {
                    copyFileFallback(tmp, target);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }

        String mtimeStr = req.query.get("mtime");
        if (mtimeStr != null) {
            try {
                long mtime = Long.parseLong(mtimeStr);
                if (mtime > 0) {
                    //noinspection ResultOfMethodCallIgnored
                    target.setLastModified(mtime);
                }
            } catch (NumberFormatException ignored) {
            }
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("size", written);
        resp.put("path", pathParam);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    private void handleDeleteFile(HttpRequest req, OutputStream out, boolean keepAlive) throws Exception {
        String pathParam = req.query.get("path");
        if (pathParam == null || pathParam.trim().isEmpty()) {
            sendJsonError(out, 400, "missing query param: path", keepAlive);
            return;
        }
        File target = resolveSafeFile(pathParam);
        if (target == null) {
            sendJsonError(out, 403, "path out of external storage: " + pathParam, keepAlive);
            return;
        }
        boolean deleted = !target.exists() || (target.isFile() && target.delete());
        JSONObject resp = new JSONObject();
        resp.put("ok", deleted);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    private void handleGetDebugServer(OutputStream out, boolean keepAlive) throws Exception {
        File confFile = new File(Pref.getScriptDirPath(), "debug_server_conf.json");
        if (!confFile.exists() || !confFile.isFile()) {
            JSONObject defObj = new JSONObject();
            defObj.put("enable", false);
            defObj.put("server", "");
            sendJson(out, 200, defObj.toString(), keepAlive);
            return;
        }
        String text = readFileText(confFile);
        sendJson(out, 200, text, keepAlive);
    }

    private void handleSetDebugServer(HttpRequest req, InputStream in, OutputStream out, boolean keepAlive) throws Exception {
        byte[] bodyBytes = readBodyBytes(in, req);
        String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
        JSONObject incoming = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);

        boolean enable = incoming.optBoolean("enable", false);
        String server = incoming.optString("server", "");

        JSONObject toSave = new JSONObject();
        toSave.put("enable", enable);
        toSave.put("server", server);

        // 允许调用方指定目标手机路径（如多工作区），默认写到配置的脚本根目录
        String dirParam = req.query.get("dir");
        File dir = (dirParam != null && !dirParam.trim().isEmpty())
                ? resolveSafeFile(dirParam)
                : new File(Pref.getScriptDirPath());
        if (dir == null) {
            sendJsonError(out, 403, "invalid dir", keepAlive);
            return;
        }
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File confFile = new File(dir, "debug_server_conf.json");
        writeAtomicText(confFile, toSave.toString());

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("enable", enable);
        resp.put("server", server);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    private void handleScriptRun(HttpRequest req, byte[] body, OutputStream out, boolean keepAlive) throws Exception {
        String pathParam = req.query.get("path");
        boolean restart = !"false".equalsIgnoreCase(req.query.get("restart"));
        if ((pathParam == null || pathParam.isEmpty()) && body.length > 0) {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            pathParam = obj.optString("path", "");
            if (obj.has("restart")) {
                restart = obj.optBoolean("restart", true);
            }
        }
        if (pathParam == null || pathParam.trim().isEmpty()) {
            sendJsonError(out, 400, "missing script path", keepAlive);
            return;
        }
        File scriptFile = resolveSafeFile(pathParam);
        if (scriptFile == null) {
            sendJsonError(out, 403, "path out of external storage: " + pathParam, keepAlive);
            return;
        }
        if (!scriptFile.exists() || !scriptFile.isFile()) {
            sendJsonError(out, 404, "script not found: " + pathParam, keepAlive);
            return;
        }

        int stopped = 0;
        if (restart) {
            stopped = stopScriptsByFile(scriptFile);
        }

        // 注意：不能在后台 HTTP 线程调 Scripts.run()，其 catch 分支直接调 Toast.makeText 会因无 Looper 崩溃；
        // 直接走 ScriptEngineService.execute 线程安全。
        ScriptFile sf = new ScriptFile(scriptFile);
        ExecutionConfig config = new ExecutionConfig();
        config.setWorkingDirectory(scriptFile.getParent());
        ScriptExecution execution = AutoJs.getInstance().getScriptEngineService().execute(sf.toSource(), config);

        JSONObject resp = new JSONObject();
        resp.put("ok", execution != null);
        resp.put("executionId", execution != null ? execution.getId() : -1);
        resp.put("stoppedPrevious", stopped);
        resp.put("path", pathParam);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    private void handleScriptStop(HttpRequest req, byte[] body, OutputStream out, boolean keepAlive) throws Exception {
        String pathParam = req.query.get("path");
        if ((pathParam == null || pathParam.isEmpty()) && body.length > 0) {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            pathParam = obj.optString("path", "");
        }

        int stopped;
        if (pathParam == null || pathParam.trim().isEmpty()) {
            stopped = AutoJs.getInstance().getScriptEngineService().stopAll();
        } else {
            File scriptFile = resolveSafeFile(pathParam);
            if (scriptFile == null) {
                sendJsonError(out, 403, "path out of external storage: " + pathParam, keepAlive);
                return;
            }
            stopped = stopScriptsByFile(scriptFile);
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("stopped", stopped);
        sendJson(out, 200, resp.toString(), keepAlive);
    }

    // ==================== 脚本引擎辅助 ====================

    private int stopScriptsByFile(File targetFile) {
        String targetCanonical;
        try {
            targetCanonical = targetFile.getCanonicalPath();
        } catch (IOException e) {
            targetCanonical = targetFile.getAbsolutePath();
        }
        int count = 0;
        ScriptEngineService service = AutoJs.getInstance().getScriptEngineService();
        Set<ScriptEngine> engines = service.getEngines();
        List<ScriptEngine> snapshot;
        // ScriptEngineManager.getEngines() 返回内部 HashSet 视图，在其上同步拷贝一份再操作，避免并发修改异常
        synchronized (engines) {
            snapshot = new ArrayList<>(engines);
        }
        for (ScriptEngine engine : snapshot) {
            File srcFile = extractEngineFile(engine);
            if (srcFile == null) {
                continue;
            }
            String engineCanonical;
            try {
                engineCanonical = srcFile.getCanonicalPath();
            } catch (IOException e) {
                engineCanonical = srcFile.getAbsolutePath();
            }
            if (targetCanonical.equals(engineCanonical)) {
                try {
                    engine.forceStop();
                    count++;
                } catch (Exception ignored) {
                }
            }
        }
        return count;
    }

    private JSONArray listRunningScriptsJson(File extRoot) {
        JSONArray arr = new JSONArray();
        try {
            ScriptEngineService service = AutoJs.getInstance().getScriptEngineService();
            Collection<ScriptExecution> execs = service.getScriptExecutions();
            List<ScriptExecution> snapshot = new ArrayList<>(execs);
            for (ScriptExecution exec : snapshot) {
                if (exec == null) continue;
                ScriptSource source = exec.getSource();
                JSONObject item = new JSONObject();
                item.put("id", exec.getId());
                item.put("name", source != null ? source.getName() : "");
                File f = extractSourceFile(source);
                if (f != null) {
                    item.put("path", toStorageRelativePath(extRoot, f));
                }
                arr.put(item);
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private static File extractEngineFile(ScriptEngine engine) {
        if (engine == null) return null;
        Object tag = engine.getTag(ScriptEngine.TAG_SOURCE);
        if (tag instanceof ScriptSource) {
            return extractSourceFile((ScriptSource) tag);
        }
        return null;
    }

    private static File extractSourceFile(ScriptSource source) {
        if (source instanceof JavaScriptFileSource) {
            return ((JavaScriptFileSource) source).getFile();
        }
        if (source instanceof AutoFileSource) {
            return ((AutoFileSource) source).getFile();
        }
        return null;
    }

    // ==================== 路径与文件辅助 ====================

    /**
     * 将客户端传来的路径（如 {@code /脚本/common.js} 或 {@code 脚本/common.js}，兼容传入 {@code /sdcard/脚本/...}）
     * 解析为外部存储根目录下的安全 {@link File}，拒绝任何 {@code ..} 越界访问。
     */
    private static File resolveSafeFile(String rawPath) {
        try {
            File extRoot = Environment.getExternalStorageDirectory();
            String rootCanonical = extRoot.getCanonicalPath();

            String p = rawPath.replace('\\', '/').trim();
            File candidate;
            if (p.startsWith("/sdcard/")) {
                candidate = new File(extRoot, p.substring("/sdcard/".length()));
            } else if (p.equals("/sdcard")) {
                candidate = extRoot;
            } else if (p.startsWith(extRoot.getPath() + "/") || p.equals(extRoot.getPath())) {
                candidate = new File(p);
            } else {
                while (p.startsWith("/")) {
                    p = p.substring(1);
                }
                candidate = new File(extRoot, p);
            }

            String candCanonical = candidate.getCanonicalPath();
            if (!candCanonical.equals(rootCanonical)
                    && !candCanonical.startsWith(rootCanonical + File.separator)) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    private static String toStorageRelativePath(File extRoot, File target) {
        try {
            String rootPath = extRoot.getCanonicalPath();
            String targetPath = target.getCanonicalPath();
            if (targetPath.equals(rootPath)) {
                return "/";
            }
            if (targetPath.startsWith(rootPath + File.separator)) {
                return "/" + targetPath.substring(rootPath.length() + 1).replace('\\', '/');
            }
        } catch (IOException ignored) {
        }
        return target.getAbsolutePath();
    }

    private static String md5OfFile(File file) {
        try (InputStream fis = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = fis.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            char[] hexChars = new char[digest.length * 2];
            final char[] HEX = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                hexChars[i * 2] = HEX[v >>> 4];
                hexChars[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(hexChars);
        } catch (Exception e) {
            return null;
        }
    }

    private static void copyFileFallback(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        }
    }

    private static String readFileText(File f) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeAtomicText(File target, String content) throws IOException {
        File parent = target.getParentFile();
        File tmp = new File(parent, "." + target.getName() + "." + System.nanoTime() + ".tmp");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                if (!tmp.renameTo(target)) {
                    copyFileFallback(tmp, target);
                }
            }
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    // ==================== HTTP 协议解析与响应辅助 ====================

    private static class HttpRequest {
        String method;
        String rawTarget;
        String path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        long contentLength = 0;
        boolean chunked = false;
    }

    private static HttpRequest readRequestHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(512);
        int state = 0; // 匹配 \r\n\r\n
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) {
                if (headerBuf.size() == 0) {
                    return null;
                }
                throw new EOFException("unexpected EOF in HTTP headers");
            }
            headerBuf.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    break;
                }
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        if (state != 4) {
            throw new IOException("HTTP header too large");
        }

        String raw = new String(headerBuf.toByteArray(), StandardCharsets.UTF_8);
        String[] lines = raw.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) {
            return null;
        }
        String[] firstParts = lines[0].split(" ");
        if (firstParts.length < 2) {
            throw new IOException("Malformed request line: " + lines[0]);
        }

        HttpRequest req = new HttpRequest();
        req.method = firstParts[0].trim().toUpperCase(Locale.ROOT);
        req.rawTarget = firstParts[1].trim();

        int qIdx = req.rawTarget.indexOf('?');
        if (qIdx >= 0) {
            req.path = urlDecode(req.rawTarget.substring(0, qIdx));
            parseQuery(req.rawTarget.substring(qIdx + 1), req.query);
        } else {
            req.path = urlDecode(req.rawTarget);
        }

        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String v = line.substring(colon + 1).trim();
                req.headers.put(k, v);
            }
        }

        String te = req.headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            req.chunked = true;
        } else {
            String cl = req.headers.get("content-length");
            if (cl != null) {
                try {
                    req.contentLength = Long.parseLong(cl.trim());
                } catch (NumberFormatException e) {
                    req.contentLength = 0;
                }
            }
        }
        return req;
    }

    private static void parseQuery(String queryStr, Map<String, String> out) {
        if (queryStr == null || queryStr.isEmpty()) return;
        String[] pairs = queryStr.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                out.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            } else {
                out.put(urlDecode(pair), "");
            }
        }
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static long copyRequestBodyToStream(InputStream in, HttpRequest req, OutputStream dst) throws IOException {
        if (req.chunked) {
            return copyChunkedBody(in, dst);
        }
        long remaining = req.contentLength;
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n == -1) {
                throw new EOFException("unexpected EOF in HTTP body");
            }
            if (dst != null) {
                dst.write(buf, 0, n);
            }
            remaining -= n;
            total += n;
        }
        return total;
    }

    private static long copyChunkedBody(InputStream in, OutputStream dst) throws IOException {
        long total = 0;
        byte[] buf = new byte[16 * 1024];
        while (true) {
            String sizeLine = readCrLfLine(in);
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) {
                sizeLine = sizeLine.substring(0, semi);
            }
            int chunkSize = Integer.parseInt(sizeLine.trim(), 16);
            if (chunkSize == 0) {
                // 读取尾部空行（及可能的 trailer headers）
                while (true) {
                    String trailer = readCrLfLine(in);
                    if (trailer.isEmpty()) break;
                }
                break;
            }
            int remaining = chunkSize;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n == -1) throw new EOFException("unexpected EOF in chunked body");
                if (dst != null) {
                    dst.write(buf, 0, n);
                }
                remaining -= n;
                total += n;
            }
            // 消费每个 chunk 末尾的 \r\n
            readCrLfLine(in);
        }
        return total;
    }

    private static String readCrLfLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        while (baos.size() < 4096) {
            int b = in.read();
            if (b == -1) throw new EOFException("unexpected EOF reading chunk line");
            if (b == '\r') {
                int next = in.read();
                if (next == '\n') {
                    return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
                }
                baos.write(b);
                if (next != -1) baos.write(next);
            } else {
                baos.write(b);
            }
        }
        throw new IOException("chunk line too long");
    }

    private static void drainBody(InputStream in, HttpRequest req) throws IOException {
        if (req.chunked || req.contentLength > 0) {
            copyRequestBodyToStream(in, req, null);
        }
    }

    private static byte[] readBodyBytes(InputStream in, HttpRequest req) throws IOException {
        if (!req.chunked && req.contentLength <= 0) {
            return new byte[0];
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        copyRequestBodyToStream(in, req, baos);
        return baos.toByteArray();
    }

    private static void sendJson(OutputStream out, int status, String jsonText, boolean keepAlive) throws IOException {
        byte[] body = jsonText.getBytes(StandardCharsets.UTF_8);
        String reason = statusText(status);
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static void sendJsonError(OutputStream out, int status, String message, boolean keepAlive) throws IOException {
        String safeMsg = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        sendJson(out, status, "{\"ok\":false,\"error\":\"" + safeMsg + "\"}", keepAlive);
    }

    private static String statusText(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            default:  return "Internal Server Error";
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
