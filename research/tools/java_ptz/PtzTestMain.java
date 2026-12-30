import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;

public class PtzTestMain {
    static final String CAM_IP = "10.136.48.203";
    static final int CAM_PORT = 8000;
    static final int PTZ_CMD = 0x030203;

    static class Session {
        byte[] sessionId;
        int authSeed;
        byte[] challenge;
        String serial;
    }

    static class Hdr {
        int total, f4, f8, f12;
        Hdr(int t, int a, int b, int c) { total = t; f4 = a; f8 = b; f12 = c; }
        public String toString() { return String.format("(%d,0x%x,0x%x,0x%x)", total, f4, f8, f12); }
    }

    static byte[] u32be(long v) {
        return new byte[] { (byte)(v >>> 24), (byte)(v >>> 16), (byte)(v >>> 8), (byte)v };
    }
    static long readU32be(byte[] b, int o) {
        return ((b[o] & 255L) << 24) | ((b[o+1] & 255L) << 16) | ((b[o+2] & 255L) << 8) | (b[o+3] & 255L);
    }
    static byte[] ipWord(String ip) {
        String[] p = ip.split("\\.");
        return new byte[] { (byte)Integer.parseInt(p[3]), (byte)Integer.parseInt(p[2]), (byte)Integer.parseInt(p[1]), (byte)Integer.parseInt(p[0]) };
    }
    static byte[] buildFrame(byte[] body, int family, int f8, int f12) {
        byte[] out = new byte[16 + body.length];
        System.arraycopy(u32be(16 + body.length), 0, out, 0, 4);
        System.arraycopy(u32be(family & 0xffffffffL), 0, out, 4, 4);
        System.arraycopy(u32be(f8 & 0xffffffffL), 0, out, 8, 4);
        System.arraycopy(u32be(f12 & 0xffffffffL), 0, out, 12, 4);
        System.arraycopy(body, 0, out, 16, body.length);
        return out;
    }
    static void writeFully(DataOutputStream out, byte[] b) throws IOException { out.write(b); out.flush(); }
    static byte[] readN(DataInputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("EOF after " + off + "/" + n);
            off += r;
        }
        return b;
    }
    static Object[] readFrame(DataInputStream in) throws IOException {
        byte[] h = readN(in, 16);
        int total = (int) readU32be(h, 0);
        if (total < 16 || total > 8 * 1024 * 1024) throw new IOException("bad frame total " + total);
        byte[] body = readN(in, total - 16);
        return new Object[] { new Hdr(total, (int) readU32be(h, 4), (int) readU32be(h, 8), (int) readU32be(h, 12)), body };
    }

    static byte[] hmacMd5(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacMD5");
        m.init(new SecretKeySpec(key, "HmacMD5"));
        return m.doFinal(data);
    }

    static byte[] derLen(int n) {
        if (n < 128) return new byte[] { (byte) n };
        if (n < 256) return new byte[] { (byte) 0x81, (byte) n };
        return new byte[] { (byte) 0x82, (byte) (n >> 8), (byte) n };
    }
    static byte[] concat(byte[]... parts) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.write(p);
        return b.toByteArray();
    }
    static byte[] derInt(BigInteger v) throws IOException {
        byte[] r = v.toByteArray();
        return concat(new byte[] { 0x02 }, derLen(r.length), r);
    }
    static byte[] pkcs1Der(RSAPublicKey pub) throws IOException {
        byte[] body = concat(derInt(pub.getModulus()), derInt(pub.getPublicExponent()));
        return concat(new byte[] { 0x30 }, derLen(body.length), body);
    }

    // ---- 4-round AES-128 (exact port of Kotlin) ----
    static final int[] SBOX = new int[256];
    static final int[] RCON = { 0x01, 0x02, 0x04, 0x08 };
    static final int[] SHIFT_ROWS = { 0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11 };
    static int rotl8(int x, int s) { return ((x << s) | (x >>> (8 - s))) & 0xFF; }
    static {
        int p = 1, q = 1;
        while (true) {
            p = (p ^ ((p << 1) & 0xFF) ^ ((p & 0x80) != 0 ? 0x1B : 0)) & 0xFF;
            q = q ^ (q << 1); q = q ^ (q << 2); q = q ^ (q << 4); q &= 0xFF;
            if ((q & 0x80) != 0) q = q ^ 0x09;
            SBOX[p] = (q ^ rotl8(q, 1) ^ rotl8(q, 2) ^ rotl8(q, 3) ^ rotl8(q, 4) ^ 0x63) & 0xFF;
            if (p == 1) break;
        }
        SBOX[0] = 0x63;
    }
    static int xtime(int v) { return ((v << 1) ^ ((v & 0x80) != 0 ? 0x1B : 0)) & 0xFF; }
    static byte[] fourRoundAes(byte[] block, byte[] key) {
        ArrayList<int[]> words = new ArrayList<>();
        for (int i = 0; i < 16; i += 4) words.add(new int[] { key[i] & 255, key[i+1] & 255, key[i+2] & 255, key[i+3] & 255 });
        while (words.size() < 20) {
            int[] w = words.get(words.size() - 1).clone();
            if (words.size() % 4 == 0) {
                w = new int[] { SBOX[w[1]], SBOX[w[2]], SBOX[w[3]], SBOX[w[0]] };
                w[0] ^= RCON[words.size() / 4 - 1];
            }
            int[] prev = words.get(words.size() - 4);
            words.add(new int[] { prev[0] ^ w[0], prev[1] ^ w[1], prev[2] ^ w[2], prev[3] ^ w[3] });
        }
        byte[][] rk = new byte[5][16];
        for (int r = 0; r < 5; r++) for (int i = 0; i < 16; i++) rk[r][i] = (byte) words.get(r * 4 + i / 4)[i % 4];
        byte[] st = new byte[16];
        for (int i = 0; i < 16; i++) st[i] = (byte) (block[i] ^ rk[0][i]);
        for (int r = 1; r <= 3; r++) {
            byte[] s2 = new byte[16];
            for (int i = 0; i < 16; i++) s2[i] = (byte) SBOX[st[i] & 255];
            byte[] sr = new byte[16];
            for (int i = 0; i < 16; i++) sr[i] = s2[SHIFT_ROWS[i]];
            byte[] mix = new byte[16];
            for (int c = 0; c < 16; c += 4) {
                int a0 = sr[c] & 255, a1 = sr[c+1] & 255, a2 = sr[c+2] & 255, a3 = sr[c+3] & 255;
                int d0 = xtime(a0), d1 = xtime(a1), d2 = xtime(a2), d3 = xtime(a3);
                mix[c]   = (byte) (d0 ^ a3 ^ a2 ^ d1 ^ a1);
                mix[c+1] = (byte) (d1 ^ a0 ^ a3 ^ d2 ^ a2);
                mix[c+2] = (byte) (d2 ^ a1 ^ a0 ^ d3 ^ a3);
                mix[c+3] = (byte) (d3 ^ a2 ^ a1 ^ d0 ^ a0);
            }
            st = new byte[16];
            for (int i = 0; i < 16; i++) st[i] = (byte) (mix[i] ^ rk[r][i]);
        }
        byte[] fin = new byte[16];
        for (int i = 0; i < 16; i++) fin[i] = (byte) (SBOX[st[i] & 255] ^ rk[4][i]);
        return fin;
    }

    static int authWord(byte[] sessionId, int authSeed, int commandId, byte[] challenge, int addendDelta, byte[] maskSeed) throws Exception {
        long sessionWord = ((sessionId[0] & 255L) << 24) | ((sessionId[1] & 255L) << 16) | ((sessionId[2] & 255L) << 8) | (sessionId[3] & 255L);
        long mask = 0;
        for (int i = 0; i < 6; i++) mask += (maskSeed[i] & 255L) & ((sessionWord >>> (5 * i)) & 255L);
        long inputWord = ((authSeed & 0xffffffffL) + 2L * (commandId & 0xffffffffL) + mask) & 0xffffffffL;
        byte[] block = new byte[16];
        byte[] le = new byte[] { (byte) inputWord, (byte) (inputWord >> 8), (byte) (inputWord >> 16), (byte) (inputWord >> 24) };
        System.arraycopy(le, 0, block, 0, 4);
        byte[] t = fourRoundAes(block, Arrays.copyOfRange(challenge, 0, 16));
        long folded = 0;
        for (int i = 0; i < 4; i++) {
            int v = (t[i] ^ t[i+4] ^ t[i+8] ^ t[i+12]) & 255;
            folded |= (long) v << (8 * i);
        }
        return (int) ((folded + sessionWord + addendDelta) & 0xffffffffL);
    }

    static String localIpOf(Socket s) throws IOException {
        Socket tmp = new Socket();
        try {
            tmp.connect(new InetSocketAddress(CAM_IP, CAM_PORT), 4000);
            String ip = tmp.getLocalAddress().getHostAddress();
            s = null;
            return ip;
        } finally {
            tmp.close();
        }
    }

    static Session login(String localIp, String code) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(1024);
        KeyPair kp = g.generateKeyPair();
        byte[] prefix = concat(hex("05013d4b00000001"), ipWord(localIp), hex("183d2dd1cc020f00"));
        byte[] user = new byte[48];
        byte[] ub = "admin".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ub, 0, user, 0, ub.length);
        byte[] f1 = buildFrame(concat(prefix, user, pkcs1Der((RSAPublicKey) kp.getPublic())), 0x5A000000, 0, 0x00010000);
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(CAM_IP, CAM_PORT), 6000);
            s.setSoTimeout(6000);
            s.setTcpNoDelay(true);
            writeFully(new DataOutputStream(s.getOutputStream()), f1);
            Object[] r1 = readFrame(new DataInputStream(s.getInputStream()));
            byte[] b1 = (byte[]) r1[1];
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.DECRYPT_MODE, kp.getPrivate());
            byte[] dec = c.doFinal(b1);
            int end = dec.length;
            while (end > 0 && dec[end - 1] == 0) end--;
            byte[] challenge = Arrays.copyOf(dec, end);
            byte[] primary = Arrays.copyOf(hmacMd5(challenge, "admin".getBytes(StandardCharsets.US_ASCII)), 32);
            byte[] secondary = Arrays.copyOf(hmacMd5(challenge, code.getBytes(StandardCharsets.US_ASCII)), 16);
            byte[] f2 = buildFrame(concat(prefix, primary, secondary), 0x5A000000, 0, 0x00010000);
            writeFully(new DataOutputStream(s.getOutputStream()), f2);
            Object[] r2 = readFrame(new DataInputStream(s.getInputStream()));
            Hdr h2 = (Hdr) r2[0];
            byte[] b2 = (byte[]) r2[1];
            if (b2.length < 4 || (b2[0] == 0 && b2[1] == 0 && b2[2] == 0 && b2[3] == 0)) throw new IOException("login rejected");
            Session sess = new Session();
            sess.sessionId = Arrays.copyOfRange(b2, 0, 4);
            sess.authSeed = h2.f4;
            sess.challenge = challenge;
            int se = 4;
            while (se < Math.min(48, b2.length) && b2[se] != 0) se++;
            sess.serial = new String(b2, 4, se - 4, StandardCharsets.US_ASCII);
            return sess;
        }
    }

    static Object[] rawSend(byte[] frame, int timeoutMs) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(CAM_IP, CAM_PORT), timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            writeFully(new DataOutputStream(s.getOutputStream()), frame);
            return readFrame(new DataInputStream(s.getInputStream()));
        }
    }

    // Exact format: family 0x63000000, body = ipWord + sessionId + 8 zeros + u32 channel + i32 signedCmd + u32 speed,
    // auth maskSeed = 6 zeros, addendDelta = 0.
    static Object[] ptz(Session sess, String localIp, int channel, int cmd, boolean stop, int speed) throws Exception {
        int signed = stop ? -(cmd + 1) : cmd;
        byte[] tail = concat(u32be(channel), u32be(signed), u32be(speed));
        byte[] body = concat(ipWord(localIp), sess.sessionId, new byte[8], tail);
        int auth = authWord(sess.sessionId, sess.authSeed, PTZ_CMD, sess.challenge, 0, new byte[6]);
        byte[] frame = buildFrame(body, 0x63000000, auth, PTZ_CMD);
        return rawSend(frame, 5000);
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
    static String hexOf(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte v : b) sb.append(String.format("%02x", v & 255));
        return sb.toString();
    }

    static void shot(String tag) throws Exception {
        long t0 = System.nanoTime();
        Process p = Runtime.getRuntime().exec(new String[] { "/system/bin/sh", "-c", "screencap -p /sdcard/jptz_" + tag + ".png" });
        int rc = p.waitFor();
        System.out.println("shot " + tag + " rc=" + rc + " in " + String.format("%.2f", (System.nanoTime() - t0) / 1e9) + "s");
    }

    static void safeStopAll(Session s, String ip) {
        for (int c = 21; c <= 24; c++) {
            try { ptz(s, ip, 1, c, true, 4); } catch (Exception ignored) {}
        }
    }

    static void doMove(Session sess, String ip, String tag, int cmd, double secs) throws Exception {
        Object[] r0 = ptz(sess, ip, 1, cmd, false, 4);
        long tStart = System.nanoTime();
        System.out.println(tag + " START cmd=" + cmd + " hdr=" + r0[0]);
        double remain = secs - (System.nanoTime() - tStart) / 1e9;
        if (remain > 0) Thread.sleep((long) (remain * 1000));
        shot(tag + "_moving");
        Object[] r1 = ptz(sess, ip, 1, cmd, true, 4);
        System.out.println(tag + " STOP hdr=" + r1[0] + " moveDuration=" + String.format("%.2f", (System.nanoTime() - tStart) / 1e9));
    }

    public static void main(String[] args) throws Exception {
        // Self-test AES/auth vector from EzvizLegacyProtocolTest
        byte[] ch = "f6c009b06b38493d109433c3c3fc15ef".getBytes(StandardCharsets.US_ASCII);
        int w = authWord(hex("78a30033"), 0x6d0caf70, 0x111096, ch, -0x4CE, hex("183d2dd1cc02"));
        System.out.printf("selftest authWord=%08x (expected f9bdf25b)%n", w);

        String code = System.getenv("EZVIZ_VERIFY_CODE");
        if (code == null || code.isEmpty()) throw new RuntimeException("missing EZVIZ_VERIFY_CODE");
        String localIp = localIpOf(null);
        if (args.length >= 3 && "nudge".equals(args[0])) {
            int ncmd = Integer.parseInt(args[1]);
            long nms = Long.parseLong(args[2]);
            Session ns = null;
            for (int i = 0; i < 3; i++) {
                try { ns = login(localIp, code); break; } catch (Exception e) { Thread.sleep(1000); }
            }
            Object[] r1 = ptz(ns, localIp, 1, ncmd, false, 4);
            long ts = System.nanoTime();
            Thread.sleep(nms);
            Object[] r2 = ptz(ns, localIp, 1, ncmd, true, 4);
            System.out.println("NUDGE cmd=" + ncmd + " startHdr=" + r1[0] + " stopHdr=" + r2[0] + " durMs=" + ((System.nanoTime()-ts)/1000000));
            return;
        }
        System.out.println("localIp=" + localIp);

        Session sess = null;
        for (int i = 0; i < 4; i++) {
            try { sess = login(localIp, code); break; }
            catch (Exception e) { System.out.println("login retry " + (i + 1) + ": " + e); Thread.sleep(1200); }
        }
        if (sess == null) throw new RuntimeException("login failed");
        System.out.println("login ok serial=" + sess.serial + " sessionId=" + hexOf(sess.sessionId));

        try {
            shot("base");
            doMove(sess, localIp, "left", 23, 1.5);
            Thread.sleep(600);
            shot("left_stopped");
            Thread.sleep(400);
            doMove(sess, localIp, "right", 24, 1.5);
            Thread.sleep(600);
            shot("right_stopped");
            Thread.sleep(400);
            doMove(sess, localIp, "up", 21, 1.5);
            Thread.sleep(600);
            shot("up_stopped");
            Thread.sleep(400);
            doMove(sess, localIp, "down", 22, 1.5);
            Thread.sleep(600);
            shot("down_stopped");
        } finally {
            safeStopAll(sess, localIp);
        }
        System.out.println("JAVA PTZ TEST DONE");
    }
}
