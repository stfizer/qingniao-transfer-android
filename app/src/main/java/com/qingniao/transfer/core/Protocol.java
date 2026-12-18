package com.qingniao.transfer.core;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

/** 协议常量与文件名/地址工具，PC 与 Android 共用同一套规则。 */
public final class Protocol {
    private Protocol() {}

    public static final String APP_ID = "qingniao";
    public static final String APP_NAME = "青鸟快传";
    public static final String APP_VERSION = "1.0.0";
    public static final int PROTOCOL_VERSION = 1;

    public static final int UDP_PORT = 45789;
    public static final int TCP_PORT = 45790;
    public static final int CHUNK_SIZE = 256 * 1024;
    public static final int MAX_FRAME_PAYLOAD = 4 * 1024 * 1024;
    public static final int MAX_HEADER_BYTES = 64 * 1024;
    public static final int REQUEST_TIMEOUT_MS = 45000;
    public static final int ACK_TIMEOUT_MS = 30000;
    public static final int HEARTBEAT_MS = 8000;
    public static final int DEAD_TIMEOUT_MS = 25000;
    public static final int DEVICE_TTL_MS = 8000;
    public static final int DISCOVERY_INTERVAL_MS = 2000;

    private static final SecureRandom RANDOM = new SecureRandom();

    public static String normalizeIp(String ip) {
        if (ip == null) return "";
        String value = ip.trim();
        int zone = value.indexOf('%');
        if (zone >= 0) value = value.substring(0, zone);
        if (value.startsWith("::ffff:")) value = value.substring(7);
        if (value.equals("::1")) value = "127.0.0.1";
        return value;
    }

    public static boolean isPrivateIPv4(String ip) {
        String value = normalizeIp(ip);
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] nums = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return false;
            for (int j = 0; j < p.length(); j++) {
                if (!Character.isDigit(p.charAt(j))) return false;
            }
            nums[i] = Integer.parseInt(p);
            if (nums[i] > 255) return false;
        }
        int a = nums[0];
        int b = nums[1];
        if (a == 10 || a == 127) return true;
        if (a == 172 && b >= 16 && b <= 31) return true;
        if (a == 192 && b == 168) return true;
        return a == 169 && b == 254;
    }

    public static String sanitizeFilename(String input) {
        String name = input == null ? "" : input;
        name = name.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || "<>:\"|?*".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        name = sb.toString().trim();
        int end = name.length();
        while (end > 0 && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) end--;
        name = name.substring(0, end);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "未命名文件";
        if (name.matches("(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$")) name = "_" + name;
        return truncateName(name, 180, 100);
    }

    public static String candidateName(String sanitized, int index) {
        if (index <= 0) return sanitized;
        String[] se = splitExt(sanitized);
        String base = se[0];
        String ext = truncateExt(se[1], 60, 24);
        String suffix = " (" + index + ")";
        int budgetBytes = 180 - utf8Length(ext) - utf8Length(suffix);
        int budgetChars = 100 - codePointCount(ext) - codePointCount(suffix);
        String basePart = truncateByCodePoints(base, Math.max(1, budgetBytes), Math.max(1, budgetChars));
        return basePart + suffix + ext;
    }

    public static String truncateName(String name, int maxBytes, int maxChars) {
        if (utf8Length(name) <= maxBytes && codePointCount(name) <= maxChars) return name;
        String[] se = splitExt(name);
        String ext = truncateExt(se[1], 60, 24);
        int budgetBytes = maxBytes - utf8Length(ext);
        int budgetChars = maxChars - codePointCount(ext);
        String base = truncateByCodePoints(se[0], Math.max(1, budgetBytes), Math.max(1, budgetChars));
        return base + ext;
    }

    private static String truncateExt(String ext, int maxBytes, int maxChars) {
        if (ext == null || ext.isEmpty()) return "";
        return truncateByCodePoints(ext, maxBytes, maxChars);
    }

    private static String[] splitExt(String name) {
        int idx = name.lastIndexOf('.');
        if (idx <= 0) return new String[]{name, ""};
        return new String[]{name.substring(0, idx), name.substring(idx)};
    }

    private static String truncateByCodePoints(String s, int maxBytes, int maxChars) {
        if (s == null || s.isEmpty()) return "";
        if (utf8Length(s) <= maxBytes && codePointCount(s) <= maxChars) return s;
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        int count = 0;
        int i = 0;
        while (i < s.length() && count < maxChars) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            int cpBytes = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + cpBytes > maxBytes) break;
            sb.appendCodePoint(cp);
            bytes += cpBytes;
            count++;
            i += charCount;
        }
        return sb.toString();
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int codePointCount(String s) {
        return s.codePointCount(0, s.length());
    }

    public static String randomHex(int byteCount) {
        byte[] buf = new byte[byteCount];
        RANDOM.nextBytes(buf);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : buf) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    public static String makeDeviceId() {
        return randomHex(12);
    }

    public static String makeId(String prefix) {
        return prefix + "_" + Long.toString(System.currentTimeMillis(), 36) + "_" + randomHex(6);
    }
}
