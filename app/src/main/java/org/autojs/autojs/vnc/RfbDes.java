package org.autojs.autojs.vnc;

import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * VNC Authentication（RFB 安全类型 2）的 DES 实现。
 *
 * ============================ 排错第一现场 ============================
 * 这是整个 VNC 实现里最容易写错、且错了之后症状最迷惑的一步：
 * 密码明明输对了，客户端却一直提示认证失败。
 *
 * 坑在于 VNC 对密钥的位序约定与常规 DES 相反——
 * RFC 6143 原文："the order of the bits in each byte of the password is reversed"。
 * 也就是说每个字节要先把 8 个 bit 镜像翻转，才能作为 DES 密钥使用，
 * 否则同样的密码算出来的密文完全不同。
 *
 * 参考 TigerVNC 的 vncEncryptBytes()：
 *   for (i = 0; i < 8; i++) key[i] = mirror[key[i]];
 *   deskey(key, EN0);
 *   for (i = 0; i < 16; i += 8) des(bytes + i, bytes + i);
 * =====================================================================
 *
 * 流程（RFC 6143 §7.2.2）：
 *   1. 服务端发送 16 字节随机 challenge
 *   2. 客户端用 DES 以密码为密钥加密该 challenge（ECB，两个 8 字节块各自加密），回传 16 字节
 *   3. 服务端用同样方式加密，比对结果
 */
public final class RfbDes {

    private RfbDes() {
        //工具类，禁止实例化
    }

    /** 字节位序镜像表，静态初始化生成，避免手写 256 个常量出错 */
    private static final int[] MIRROR = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int v = i;
            int r = 0;
            //逐位从低位取出并压入结果的低位，等价于整体镜像
            for (int b = 0; b < 8; b++) {
                r = (r << 1) | (v & 1);
                v >>= 1;
            }
            MIRROR[i] = r;
        }
    }

    /**
     * 用 VNC 约定的方式把密码转成 DES 密钥。
     *
     * 规则：不足 8 字节补 0，超过 8 字节截断，然后每个字节镜像位序。
     *
     * 注意：全 0 密码会成为 DES 的弱密钥，部分 JCE 实现会直接抛
     * InvalidKeyException。因此调用方必须保证密码非空（见 {@link #encrypt}）。
     */
    private static byte[] toDesKey(String password) {
        byte[] pw = password.getBytes();
        byte[] key = new byte[8];
        for (int i = 0; i < 8; i++) {
            //默认 0，即"补 0"；超出 8 字节的部分自然被截断
            key[i] = (byte) MIRROR[i < pw.length ? (pw[i] & 0xff) : 0];
        }
        return key;
    }

    /**
     * 按 VNC 的 DES 规则加密 16 字节 challenge。
     *
     * @param password  连接密码，非空
     * @param challenge 16 字节随机数
     * @return 16 字节密文；参数非法或运行环境不支持 DES 时返回 null
     */
    public static byte[] encrypt(String password, byte[] challenge) {
        if (password == null || password.isEmpty() || challenge == null || challenge.length != 16) {
            return null;
        }
        try {
            byte[] key = toDesKey(password);
            Cipher cipher = Cipher.getInstance("DES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
            //16 字节正好两个 DES 块，ECB 模式各自独立加密，与协议要求一致
            return cipher.doFinal(challenge);
        } catch (GeneralSecurityException e) {
            //密码全 0 导致的弱密钥、或运行环境缺少 DES 实现
            return null;
        }
    }

    /**
     * 校验客户端回传的响应是否正确。
     *
     * 用定长比较而非 Arrays.equals，避免通过响应时间差推测出正确密文
     * （虽然 DES challenge 每次随机、实际风险极低，但成本几乎为零）。
     */
    public static boolean verify(String password, byte[] challenge, byte[] response) {
        byte[] expected = encrypt(password, challenge);
        if (expected == null || response == null || response.length != expected.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < expected.length; i++) {
            diff |= expected[i] ^ response[i];
        }
        return diff == 0;
    }

    /**
     * 生成 16 字节随机 challenge。
     * challenge 每次连接独立生成，即使被嗅探也无法复用到下一次连接。
     */
    public static byte[] newChallenge() {
        byte[] c = new byte[16];
        Arrays.fill(c, (byte) 0);
        //用 java.security.SecureRandom 而非 Random，避免 challenge 可预测
        java.security.SecureRandom sr = new java.security.SecureRandom();
        sr.nextBytes(c);
        return c;
    }
}
