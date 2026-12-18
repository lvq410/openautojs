package org.autojs.autojs.tool;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.text.format.Formatter;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

import static android.content.Context.WIFI_SERVICE;

/**
 * Created by Stardust on 2017/5/11.
 */

public class WifiTool {

    /**
     * 网卡 IPv4 地址条目，带有可读的网卡分类标签，方便在侧边栏直接展示给用户。
     */
    public static class IpItem {
        public final String iface;
        public final String label;
        public final String ip;
        public final int priority;

        public IpItem(String iface, String label, String ip, int priority) {
            this.iface = iface;
            this.label = label;
            this.ip = ip;
            this.priority = priority;
        }

        /** 格式化为「标签 IP:端口」，供侧边栏多行展示 */
        public String formatWithPort(int port) {
            return label + " " + ip + ":" + port;
        }
    }

    public static String getWifiAddress(Context context) {
        WifiManager wifiMgr = (WifiManager) context.getApplicationContext().getSystemService(WIFI_SERVICE);
        if(wifiMgr == null){
            return null;
        }
        WifiInfo wifiInfo = wifiMgr.getConnectionInfo();
        int ip = wifiInfo.getIpAddress();
        return Formatter.formatIpAddress(ip);
    }

    public static String getRouterIp(Context context){
        WifiManager wifiService = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if(wifiService == null){
            return null;
        }
        DhcpInfo dhcpInfo = wifiService.getDhcpInfo();
        return Formatter.formatIpAddress(dhcpInfo.gateway);
    }

    /**
     * 枚举本机所有处于启用状态、可被外部（局域网 / 热点 / USB 共享 / 内网穿透虚拟网卡）访问的 IPv4 地址。
     *
     * 为什么不能只用 {@link #getWifiAddress(Context)}：
     *   1. 手机开热点、走 USB 网络共享（rndis/ncm）、或挂了内网穿透虚拟网卡（tun/wg/tailscale/zt）时，
     *      WifiManager 拿不到这些网卡的 IP（甚至在未连 WiFi 时直接返回 "0.0.0.0"）。
     *   2. 多台手机连同一台电脑调试时，有的走局域网 WiFi、有的走内网穿透代理，
     *      把所有可用网卡的 IP 清单列出来，用户在侧边栏一眼就能看清该填哪个地址。
     *
     * 过滤策略：
     *   - 排除未启用（!isUp）、回环（127.x）、链路本地（169.254.x）
     *   - 排除蜂窝移动数据网卡（rmnet* / ccmni* / pdp* / clat*）：运营商大内网 NAT 下无法从外部直连 TCP 端口，
     *     列出来只会干扰定位。
     */
    public static List<IpItem> getAllIpv4Addresses() {
        List<IpItem> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return result;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase();
                if (isCellularInterface(name)) {
                    continue;
                }
                int priority = classifyPriority(name);
                String label = classifyLabel(name);

                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) {
                        continue;
                    }
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.isEmpty() || "0.0.0.0".equals(ip)) {
                        continue;
                    }
                    result.add(new IpItem(nif.getName(), label, ip, priority));
                }
            }
        } catch (Exception ignored) {
            // 某些 ROM 在网络切换瞬间枚举网卡可能抛 SocketException，返回已收集结果即可
        }
        Collections.sort(result, new Comparator<IpItem>() {
            @Override
            public int compare(IpItem a, IpItem b) {
                if (a.priority != b.priority) {
                    return a.priority - b.priority;
                }
                return a.iface.compareTo(b.iface);
            }
        });
        return result;
    }

    /**
     * 将本机所有可用网卡地址格式化为多行文本（每行「标签 IP:端口」）；无可用网络时返回兜底提示。
     */
    public static String formatAllAddressesWithPort(Context context, int port) {
        List<IpItem> items = getAllIpv4Addresses();
        if (!items.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(items.get(i).formatWithPort(port));
            }
            return sb.toString();
        }
        // 极端情况下 NetworkInterface 未枚举到，回退试一次 WifiManager
        String wifiIp = getWifiAddress(context);
        if (wifiIp != null && !wifiIp.isEmpty() && !"0.0.0.0".equals(wifiIp)) {
            return "WiFi " + wifiIp + ":" + port;
        }
        return "?:" + port;
    }

    private static boolean isCellularInterface(String name) {
        return name.startsWith("rmnet")
                || name.startsWith("ccmni")
                || name.startsWith("pdp")
                || name.startsWith("clat")
                || name.startsWith("v4-rmnet")
                || name.startsWith("v4-ccmni")
                || name.startsWith("dummy");
    }

    private static int classifyPriority(String name) {
        if (name.equals("wlan0") || name.startsWith("eth")) return 1;
        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("p2p")) return 2;
        if (name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm")) return 3;
        if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("wg")
                || name.startsWith("tailscale") || name.startsWith("zt") || name.startsWith("ppp")) return 4;
        return 5;
    }

    private static String classifyLabel(String name) {
        if (name.equals("wlan0")) return "WiFi";
        if (name.startsWith("eth")) return "以太网";
        if (name.startsWith("ap") || name.startsWith("swlan") || name.equals("wlan1")) return "热点(" + name + ")";
        if (name.startsWith("wlan")) return "WiFi(" + name + ")";
        if (name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm")) return "USB(" + name + ")";
        if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("wg")
                || name.startsWith("tailscale") || name.startsWith("zt") || name.startsWith("ppp")) {
            return "代理(" + name + ")";
        }
        return name;
    }
}
