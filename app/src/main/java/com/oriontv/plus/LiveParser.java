package com.oriontv.plus;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 直播源解析：自动识别 M3U / M3U8 播放列表与 TXT 频道列表。
 * <p>
 * M3U：
 * #EXTINF:-1 tvg-logo="..." group-title="央视",CCTV1综合
 * http://xxx.m3u8
 * <p>
 * TXT：
 * 央视,#genre#
 * CCTV1综合,http://xxx.m3u8
 * <p>
 * 解析采用单次扫描 + 手工属性解析（不使用正则、不全文转大写、不 split 出行数组），
 * 解码先直接按 UTF-8 解，只有出现非法字节时才回退 GBK，尽量做到无损快速解析。
 */
public class LiveParser {

    private static final String DEFAULT_GROUP = "未分组";
    /** 频道列表缓存有效期：10 分钟内直接复用，避免每次进直播都等 1905 这类慢源 */
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final Charset GBK = Charset.forName("GBK");

    private static OkHttpClient http;

    private static synchronized OkHttpClient http() {
        if (http == null) {
            http = new OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .build();
        }
        return http;
    }

    public interface Cb {
        void done(List<LiveChannel> list, String err);
    }

    /** 后台线程拉取并解析，回调在主线程；成功后写入本地缓存 */
    public static void load(final String sourceName, final String url, final Cb cb) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<LiveChannel> list = new ArrayList<>();
                String err = null;
                try {
                    String body = fetch(url);
                    list = parse(body);
                    for (LiveChannel c : list) {
                        c.sourceName = sourceName == null ? "" : sourceName;
                    }
                    if (list.isEmpty()) {
                        err = "订阅源里没有解析到频道";
                    } else {
                        writeCache(url, body);
                    }
                } catch (Exception e) {
                    err = "加载失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
                final List<LiveChannel> result = list;
                final String error = err;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        cb.done(result, error);
                    }
                });
            }
        }).start();
    }

    /** 读取上次缓存的频道列表；没有缓存或已损坏时返回 null */
    public static List<LiveChannel> cached(String url) {
        try {
            java.io.File f = cacheFile(url);
            if (f == null || !f.exists() || f.length() <= 0) {
                return null;
            }
            byte[] bytes = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < bytes.length) {
                int n = in.read(bytes, off, bytes.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            in.close();
            List<LiveChannel> list = parse(decode(bytes, off));
            return list.isEmpty() ? null : list;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 缓存是否过期，过期时可在后台静默刷新，不阻塞界面 */
    public static boolean cacheStale(String url) {
        try {
            java.io.File f = cacheFile(url);
            return f == null || !f.exists()
                    || System.currentTimeMillis() - f.lastModified() > CACHE_TTL_MS;
        } catch (Throwable e) {
            return true;
        }
    }

    /** 后台刷新缓存，只写文件不回调，供下次进入直播时秒开 */
    public static void refreshCache(final String url) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String body = fetch(url);
                    if (body != null && !body.trim().isEmpty()) {
                        writeCache(url, body);
                    }
                } catch (Throwable ignored) {
                }
            }
        }).start();
    }

    private static java.io.File cacheFile(String url) {
        try {
            java.io.File dir = App.get().getCacheDir();
            String key = Integer.toHexString(url.hashCode()) + "_" + url.length();
            return new java.io.File(dir, "live_" + key + ".txt");
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writeCache(String url, String body) {
        try {
            java.io.File f = cacheFile(url);
            if (f == null || body == null || body.isEmpty() || body.length() > 4 * 1024 * 1024) {
                return;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(body.getBytes(UTF_8));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    private static String fetch(String url) throws IOException {
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        Request req = new Request.Builder()
                .url(u)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
                .build();
        Response r = http().newCall(req).execute();
        try {
            if (!r.isSuccessful()) {
                throw new IOException("HTTP " + r.code());
            }
            byte[] bytes = r.body() == null ? new byte[0] : r.body().bytes();
            return decode(bytes, bytes.length);
        } finally {
            r.close();
        }
    }

    /**
     * 无损快速解码：直接按 UTF-8 解，不做严格逐字节校验；
     * 只有解出替换符（说明不是合法 UTF-8，常见于老 GBK 的 TXT 源）才回退按 GBK 再解一次。
     */
    private static String decode(byte[] bytes, int len) {
        if (bytes == null || len <= 0) {
            return "";
        }
        String s = new String(bytes, 0, len, UTF_8);
        if (s.indexOf('\uFFFD') >= 0) {
            try {
                return new String(bytes, 0, len, GBK);
            } catch (Throwable ignored) {
                return s;
            }
        }
        return s;
    }

    /** 自动识别格式并解析（单次扫描，无正则、无 split） */
    public static List<LiveChannel> parse(String body) {
        List<LiveChannel> out = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return out;
        }
        if (body.charAt(0) == '\uFEFF') {
            body = body.substring(1);
        }
        if (isM3u(body)) {
            parseM3u(body, out);
        } else {
            parseTxt(body, out);
        }
        return out;
    }

    /** 是否 M3U：不区分大小写查找 #EXTM3U / #EXTINF，不生成大写副本 */
    private static boolean isM3u(String text) {
        int len = text.length();
        for (int i = text.indexOf('#', 0); i >= 0; i = text.indexOf('#', i + 1)) {
            if (text.regionMatches(true, i, "#EXTM3U", 0, 7)
                    || text.regionMatches(true, i, "#EXTINF", 0, 7)) {
                return true;
            }
            if (i + 1 >= len) {
                break;
            }
        }
        return false;
    }

    private static void parseM3u(String text, List<LiveChannel> out) {
        String pendingName = null;
        String pendingGroup = DEFAULT_GROUP;
        String pendingLogo = "";
        String pendingExtraGroup = null;
        // 每次解析独立的属性容器，避免并发解析（后台刷新 + 缓存读取）互相干扰
        ExtinfAttrs attrs = new ExtinfAttrs();
        int len = text.length();
        int pos = 0;
        while (pos <= len) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? len : nl;
            int s = pos;
            int e = end;
            // 等价于 String.trim()：去掉行首尾空白/回车
            while (s < e && text.charAt(s) <= ' ') {
                s++;
            }
            while (e > s && text.charAt(e - 1) <= ' ') {
                e--;
            }
            if (e > s) {
                if (text.regionMatches(true, s, "#EXTINF", 0, 7)) {
                    pendingGroup = DEFAULT_GROUP;
                    pendingLogo = "";
                    pendingExtraGroup = null;
                    parseExtinfAttrs(text, s + 7, e, attrs);
                    if (attrs.group != null && !attrs.group.isEmpty()) {
                        pendingGroup = attrs.group;
                    }
                    pendingLogo = attrs.logo == null ? "" : attrs.logo;
                    int comma = text.lastIndexOf(',', e - 1);
                    pendingName = comma >= s && comma + 1 < e
                            ? text.substring(comma + 1, e).trim() : "";
                } else if (text.regionMatches(true, s, "#EXTGRP:", 0, 8)) {
                    pendingExtraGroup = text.substring(s + 8, e).trim();
                } else if (text.charAt(s) == '#') {
                    // 其它注释行忽略
                } else if (pendingName != null || pendingExtraGroup != null) {
                    String name = pendingName == null || pendingName.isEmpty()
                            ? "频道" + (out.size() + 1) : pendingName;
                    LiveChannel c = new LiveChannel();
                    c.name = name;
                    c.group = pendingExtraGroup != null && !pendingExtraGroup.isEmpty()
                            ? pendingExtraGroup : pendingGroup;
                    if (c.group == null || c.group.isEmpty()) {
                        c.group = DEFAULT_GROUP;
                    }
                    c.logo = pendingLogo == null ? "" : pendingLogo;
                    c.url = text.substring(s, e);
                    out.add(c);
                    pendingName = null;
                    pendingExtraGroup = null;
                }
            }
            if (nl < 0) {
                break;
            }
            pos = nl + 1;
        }
    }

    /** 属性结果容器，每次 parse 复用一个实例，避免每行创建对象 */
    private static final class ExtinfAttrs {
        String group;
        String logo;
    }

    /**
     * 手工解析 #EXTINF 行里的 key="value" 属性，只关心 group-title 与 tvg-logo。
     * 语义与原正则 ([A-Za-z0-9_-]+)="([^"]*)" 保持一致，但不走正则引擎、不产生 Matcher 开销。
     */
    private static void parseExtinfAttrs(String text, int from, int end, ExtinfAttrs out) {
        out.group = null;
        out.logo = null;
        int i = from;
        while (i < end) {
            int eq = text.indexOf('=', i);
            if (eq < 0 || eq >= end) {
                break;
            }
            if (eq + 1 >= end || text.charAt(eq + 1) != '"') {
                i = eq + 1;
                continue;
            }
            int close = text.indexOf('"', eq + 2);
            if (close < 0 || close > end) {
                break;
            }
            int ks = eq - 1;
            while (ks >= i) {
                char ch = text.charAt(ks);
                boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                        || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
                if (!ok) {
                    break;
                }
                ks--;
            }
            int kStart = ks + 1;
            int kLen = eq - kStart;
            if (kLen == 11 && text.regionMatches(true, kStart, "group-title", 0, 11)) {
                String v = text.substring(eq + 2, close).trim();
                if (!v.isEmpty()) {
                    out.group = v;
                }
            } else if (kLen == 8 && text.regionMatches(true, kStart, "tvg-logo", 0, 8)) {
                out.logo = text.substring(eq + 2, close).trim();
            }
            i = close + 1;
        }
    }

    private static void parseTxt(String text, List<LiveChannel> out) {
        String group = DEFAULT_GROUP;
        int len = text.length();
        int pos = 0;
        while (pos <= len) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? len : nl;
            int s = pos;
            int e = end;
            while (s < e && text.charAt(s) <= ' ') {
                s++;
            }
            while (e > s && text.charAt(e - 1) <= ' ') {
                e--;
            }
            if (e > s) {
                boolean slashSlash = e - s >= 2 && text.charAt(s) == '/' && text.charAt(s + 1) == '/';
                if (!slashSlash) {
                    int comma = text.indexOf(',', s);
                    boolean hasComma = comma >= 0 && comma < e;
                    if (!(text.charAt(s) == '#' && !hasComma) && hasComma) {
                        String left = text.substring(s, comma).trim();
                        String right = text.substring(comma + 1, e).trim();
                        if (right.regionMatches(true, 0, "#GENRE#", 0, 7)) {
                            group = left.isEmpty() ? DEFAULT_GROUP : left;
                        } else if (right.startsWith("http://") || right.startsWith("https://")
                                || right.startsWith("rtmp") || right.startsWith("rtsp")
                                || right.startsWith("udp") || right.startsWith("rtp")) {
                            LiveChannel c = new LiveChannel();
                            c.name = left.isEmpty() ? "频道" + (out.size() + 1) : left;
                            c.group = group;
                            c.url = right;
                            out.add(c);
                        }
                    }
                }
            }
            if (nl < 0) {
                break;
            }
            pos = nl + 1;
        }
    }
}
