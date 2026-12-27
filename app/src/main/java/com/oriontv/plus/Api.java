package com.oriontv.plus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * TV PLUS (LibreTV/MoonTV 兼容) 服务端接口封装。
 */
public class Api {

    public interface Cb<T> {
        void done(T data, String err);
    }

    private static final String TAG = "Api";
    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient http;
    private final Prefs prefs;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** 自动续期登录状态：并发 401 只发起一次登录，失败后暂停自动重试，避免触发服务端登录限流（HTTP 429） */
    private final Object loginLock = new Object();
    private boolean reloginRunning;
    private boolean reloginResult;
    private boolean autoReloginDisabled;
    private long reloginCooldownUntil;
    private volatile String banServer = "";
    private volatile long banUntil;
    private volatile String lastLoginError;

    public Api(Context c) {
        prefs = App.get().prefs();
        http = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
    }

    /* ------------------------------------------------------------------ */
    /* 基础请求                                                            */
    /* ------------------------------------------------------------------ */

    private <T> void postUi(final Cb<T> cb, final T data, final String err) {
        if (cb == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                cb.done(data, err);
            }
        });
    }

    private static String cookieFrom(Response r) {
        List<String> headers = r.headers("Set-Cookie");
        for (String h : headers) {
            String s = h.trim();
            if (s.startsWith("auth=")) {
                int i = s.indexOf(';');
                return i > 0 ? s.substring(0, i) : s;
            }
        }
        return null;
    }

    /** 服务器地址是否是可用的 http(s) 地址，避免账号被停用/未配置时 OkHttp 抛异常崩溃 */
    private static boolean validServer(String s) {
        if (s == null) {
            return false;
        }
        String u = s.trim().toLowerCase(Locale.US);
        return u.startsWith("http://") || u.startsWith("https://");
    }

    private static String parseServerError(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            String e = new JSONObject(text).optString("error", "").trim();
            return e.isEmpty() ? null : e;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long parseRetryAfterSeconds(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String formatWait(long ms) {
        long sec = Math.max(1, (ms + 999) / 1000);
        if (sec < 60) {
            return sec + " 秒";
        }
        long min = (sec + 59) / 60;
        if (min < 60) {
            return min + " 分钟";
        }
        return ((min + 59) / 60) + " 小时";
    }

    /** 服务端 fail2ban 返回的 429 文案统一整理成带等待时间的提示 */
    private static String banMessage(String serverMsg, long ms) {
        String msg = serverMsg == null ? "" : serverMsg.trim();
        if (msg.endsWith("请稍后再试")) {
            msg = msg.substring(0, msg.length() - "请稍后再试".length()).trim();
        }
        if (msg.endsWith("，") || msg.endsWith(",")) {
            msg = msg.substring(0, msg.length() - 1).trim();
        }
        if (msg.isEmpty()) {
            msg = "登录失败次数过多";
        }
        return msg + "，请约 " + formatWait(ms) + "后再试";
    }

    private boolean isBannedNow(String server) {
        return banUntil > System.currentTimeMillis() && server != null && server.equals(banServer);
    }

    private void markBannedLocked(String server, long ms) {
        if (server == null) {
            return;
        }
        banServer = server;
        banUntil = System.currentTimeMillis() + Math.max(1000L, ms);
    }

    private void resetLoginStateLocked() {
        autoReloginDisabled = false;
        reloginCooldownUntil = 0;
        banServer = "";
        banUntil = 0;
        lastLoginError = null;
    }

    /** 自动重登是否已暂停（密码错误或登录被限流），用于避免后台反复尝试把当前 IP 刷进服务端 fail2ban */
    public boolean autoLoginBlocked() {
        synchronized (loginLock) {
            return autoReloginDisabled || System.currentTimeMillis() < reloginCooldownUntil
                    || isBannedNow(prefs.server());
        }
    }

    /** 最近一次登录失败原因（用于界面提示） */
    public String lastLoginMessage() {
        String s = lastLoginError;
        if (s != null && !s.isEmpty()) {
            return s;
        }
        if (isBannedNow(prefs.server())) {
            return "登录失败次数过多，请约 " + formatWait(banUntil - System.currentTimeMillis()) + "后再试";
        }
        return "登录已失效，请重新登录";
    }

    public void login(final String server, final String user, final String pass, final Cb<Boolean> cb) {
        prefs.setServer(server);
        prefs.setAccount(user, pass);
        if (!validServer(prefs.server())) {
            postUi(cb, false, "请先填写正确的服务器地址");
            return;
        }
        final String base = prefs.server();
        JSONObject body = new JSONObject();
        try {
            body.put("username", user);
            body.put("password", pass);
        } catch (Exception ignored) {
        }
        Request req = new Request.Builder()
                .url(base + "/api/login")
                .post(RequestBody.create(JSON_TYPE, body.toString()))
                .build();
        http.newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                postUi(cb, false, "连接失败：" + e.getMessage());
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                int code = response.code();
                String retryAfter = response.header("Retry-After");
                String text = response.body() != null ? response.body().string() : "";
                if (code == 429) {
                    long sec = parseRetryAfterSeconds(retryAfter);
                    long ms = sec > 0 ? sec * 1000L : 60_000L;
                    lastLoginError = banMessage(parseServerError(text), ms);
                    synchronized (loginLock) {
                        markBannedLocked(base, ms);
                    }
                    postUi(cb, false, lastLoginError);
                    return;
                }
                if (!response.isSuccessful()) {
                    String msg = parseServerError(text);
                    lastLoginError = msg != null ? msg : "登录失败：HTTP " + code;
                    synchronized (loginLock) {
                        // 账号或密码被服务端拒绝时暂停后台自动重登，避免继续累计失败次数
                        if (code == 400 || code == 401 || code == 403) {
                            autoReloginDisabled = true;
                        }
                    }
                    postUi(cb, false, lastLoginError);
                    return;
                }
                boolean ok = text.contains("\"ok\":true") || text.contains("\"ok\": true");
                String cookie = cookieFrom(response);
                if (cookie != null && !cookie.isEmpty()) {
                    prefs.setCookie(cookie);
                }
                prefs.setConfigured(ok && !prefs.cookie().isEmpty());
                if (ok && !prefs.cookie().isEmpty()) {
                    synchronized (loginLock) {
                        resetLoginStateLocked();
                    }
                    postUi(cb, true, null);
                } else {
                    String msg = parseServerError(text);
                    lastLoginError = msg != null ? msg : "账号或密码错误";
                    postUi(cb, false, lastLoginError);
                }
            }
        });
    }

    /** 同步登录，供 401 自动续期使用（单飞 + 失败退避，防止并发重登触发 /api/login 的 429 封禁） */
    private boolean loginBlocking() {
        if (!validServer(prefs.server())) {
            return false;
        }
        final String server = prefs.server();
        synchronized (loginLock) {
            if (autoReloginDisabled || System.currentTimeMillis() < reloginCooldownUntil
                    || isBannedNow(server)) {
                return false;
            }
            if (reloginRunning) {
                try {
                    loginLock.wait(30000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return reloginResult;
            }
            reloginRunning = true;
        }
        boolean ok = false;
        boolean rejected = false;
        try {
            JSONObject body = new JSONObject();
            try {
                body.put("username", prefs.user());
                body.put("password", prefs.pass());
            } catch (Exception ignored) {
            }
            Request req = new Request.Builder()
                    .url(server + "/api/login")
                    .post(RequestBody.create(JSON_TYPE, body.toString()))
                    .build();
            Response r = http.newCall(req).execute();
            int code = r.code();
            String retryAfter = r.header("Retry-After");
            String txt = r.body() != null ? r.body().string() : "";
            if (code == 429) {
                long sec = parseRetryAfterSeconds(retryAfter);
                long ms = sec > 0 ? sec * 1000L : 60_000L;
                lastLoginError = banMessage(parseServerError(txt), ms);
                synchronized (loginLock) {
                    markBannedLocked(server, ms);
                }
                return false;
            }
            if (code == 400 || code == 401 || code == 403) {
                rejected = true;
                String msg = parseServerError(txt);
                if (msg != null) {
                    lastLoginError = msg;
                }
            }
            String cookie = cookieFrom(r);
            if (cookie != null && !cookie.isEmpty()) {
                prefs.setCookie(cookie);
            }
            ok = r.isSuccessful() && (txt.contains("\"ok\":true") || txt.contains("\"ok\": true"))
                    && !prefs.cookie().isEmpty();
        } catch (Exception e) {
            Log.w(TAG, "relogin failed", e);
            ok = false;
        } finally {
            synchronized (loginLock) {
                reloginRunning = false;
                reloginResult = ok;
                if (ok) {
                    resetLoginStateLocked();
                } else if (rejected) {
                    autoReloginDisabled = true;
                } else if (!isBannedNow(server)) {
                    reloginCooldownUntil = System.currentTimeMillis() + 15000L;
                }
                loginLock.notifyAll();
            }
        }
        return ok;
    }

    public interface RawCb {
        void done(String body, String err);
    }

    /** 是否已有登录态（cookie） */
    public boolean authed() {
        return prefs != null && !prefs.cookie().isEmpty();
    }

    private void authed(final String path, final String method, final JSONObject body,
                        final RawCb cb, final boolean retried) {
        if (!validServer(prefs.server())) {
            if (cb != null) {
                cb.done(null, "当前没有可用的服务器，请先在设置中启用或添加服务器");
            }
            return;
        }
        Request.Builder b = new Request.Builder()
                .url(prefs.server() + path)
                .header("Cookie", prefs.cookie())
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", "OrionTVPlus/1.0 (Android TV)");
        if ("POST".equals(method)) {
            b.post(RequestBody.create(JSON_TYPE, body == null ? "{}" : body.toString()));
        } else if ("DELETE".equals(method)) {
            b.delete();
        }
        http.newCall(b.build()).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (cb != null) {
                    cb.done(null, "网络错误：" + e.getMessage());
                }
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                String text = response.body() != null ? response.body().string() : "";
                if (response.code() == 401 && !retried) {
                    if (loginBlocking()) {
                        authed(path, method, body, cb, true);
                        return;
                    }
                    if (cb != null) {
                        String last = lastLoginError;
                        String msg;
                        if (isBannedNow(prefs.server())) {
                            msg = lastLoginMessage();
                        } else if (last != null && !last.isEmpty()) {
                            msg = last + "，请到「设置」重新登录";
                        } else {
                            msg = "登录已失效，请到「设置」重新登录";
                        }
                        cb.done(null, msg);
                    }
                    return;
                }
                if (!response.isSuccessful()) {
                    // 精简版服务端转发豆瓣时偶发 5xx，GET 请求自动重试一次
                    if (!retried && response.code() >= 500 && "GET".equals(method)) {
                        try {
                            Thread.sleep(700);
                        } catch (InterruptedException ignored) {
                        }
                        authed(path, method, body, cb, true);
                        return;
                    }
                    if (cb != null) {
                        cb.done(null, "请求失败：HTTP " + response.code());
                    }
                    return;
                }
                String cookie = cookieFrom(response);
                if (cookie != null) {
                    prefs.setCookie(cookie);
                }
                if (cb != null) {
                    cb.done(text, null);
                }
            }
        });
    }

    public static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /* ------------------------------------------------------------------ */
    /* 业务接口                                                            */
    /* ------------------------------------------------------------------ */

    public void ping(final Cb<String> cb) {
        authed("/api/search?q=" + enc("测试"), "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                postUi(cb, err == null ? "连接正常" : null, err);
            }
        }, false);
    }

    public void search(String q, final Cb<List<VideoItem>> cb) {
        authed("/api/search?q=" + enc(q), "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    JSONObject o = new JSONObject(body);
                    postUi(cb, VideoItem.listFrom(o.optJSONArray("results")), null);
                } catch (Exception e) {
                    postUi(cb, null, "数据解析失败");
                }
            }
        }, false);
    }

    public void douban(String type, String tag, final Cb<List<VideoItem>> cb) {
        douban(type, tag, 0, cb);
    }

    public void douban(String type, String tag, int start, final Cb<List<VideoItem>> cb) {
        String path = "/api/douban?type=" + enc(fallbackType(type)) + "&tag=" + enc(fallbackTag(tag))
                + "&pageSize=25&pageStart=" + start;
        authed(path, "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                postUi(cb, parseSimpleList(body), null);
            }
        }, false);
    }

    /** 带筛选的电影榜单：热门/最新/豆瓣高分/冷门佳片 + 类型/地区/年代 */
    public void douban(String type, String tag, String genre, String region, String year,
                       int start, final Cb<List<VideoItem>> cb) {
        douban(type, tag, genre, region, year, "", start, cb);
    }

    public void douban(String type, String tag, String genre, String region, String year,
                       String sort, int start, final Cb<List<VideoItem>> cb) {
        if (!has(genre) && !has(region) && !has(year) && !hasSort(sort)) {
            douban(type, tag, start, cb);
            return;
        }
        compatList("movie", tag, genre, region, year, sort, start, cb);
    }

    /** 服务端后台配置的直播源（/api/live/sources），用于自动同步到直播栏目 */
    public void liveSources(final Cb<List<LiveSource>> cb) {
        authed("/api/live/sources", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                List<LiveSource> out = new ArrayList<>();
                try {
                    JSONObject root = new JSONObject(body);
                    JSONArray arr = root.optJSONArray("data");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o == null || o.optBoolean("disabled", false)) {
                                continue;
                            }
                            String url = o.optString("url", "").trim();
                            if (url.isEmpty()) {
                                continue;
                            }
                            LiveSource s = new LiveSource(o.optString("name", ""), url);
                            s.backend = true;
                            out.add(s);
                        }
                    }
                } catch (Exception ignored) {
                }
                postUi(cb, out, null);
            }
        }, false);
    }

    /**
     * 服务端信息（DecoTV 等增强版服务端提供）。
     * 普通 MoonTV / MoonTVPlus 返回 404，调用方据此隐藏对应入口。
     */
    public void serverConfig(final Cb<JSONObject> cb) {
        authed("/api/server-config", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, new JSONObject(body), null);
                } catch (Exception e) {
                    postUi(cb, null, "数据解析失败");
                }
            }
        }, false);
    }

    /** 服务端配置的资源站列表（DecoTV 的 /api/search/resources） */
    public void resources(final Cb<JSONArray> cb) {
        authed("/api/search/resources", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, new JSONArray(body), null);
                } catch (Exception e) {
                    postUi(cb, null, "数据解析失败");
                }
            }
        }, false);
    }

    /**
     * 豆瓣推荐（网页版「分类 + 筛选」使用的同源接口）。
     * 参数为空字符串表示不限；sort: T 综合 / U 近期热度 / S 高分优先。
     */
    public void recommends(String kind, String category, String format, String region,
                           String year, String platform, String sort, String label,
                           int start, final Cb<List<VideoItem>> cb) {
        String path = "/api/douban/recommends?kind=" + enc(kind)
                + "&limit=25&start=" + start
                + "&category=" + enc(category)
                + "&format=" + enc(format)
                + "&region=" + enc(region)
                + "&year=" + enc(year)
                + "&platform=" + enc(platform)
                + "&sort=" + enc(sort)
                + "&label=" + enc(label);
        authed(path, "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err == null) {
                    postUi(cb, parseSimpleList(body), null);
                    return;
                }
                // 精简版服务端没有 /api/douban/recommends，回退到网页版同源接口
                if (err.contains("404") || err.contains("400")) {
                    fallbackList(kind, category, format, region, year, sort, start, cb);
                    return;
                }
                postUi(cb, null, err);
            }
        }, false);
    }

    /** 精简版服务端兼容入口：按区块把筛选条件转成服务端支持的形式 */
    private void fallbackList(String kind, String category, String format, String region,
                              String year, String sort, int start,
                              final Cb<List<VideoItem>> cb) {
        String f = format == null ? "" : format;
        String c = category == null ? "" : category;
        if (c.contains("动画")) {
            postUi(cb, new ArrayList<VideoItem>(), "该服务端未提供动漫榜单，请使用搜索查找");
            return;
        }
        if ("tv".equals(fallbackType(kind))) {
            compatList(f.contains("综艺") ? "show" : "tv", "", c, region, year, sort, start, cb);
            return;
        }
        compatList("movie", "热门", c, region, year, sort, start, cb);
    }

    /**
     * 精简版服务端没有 /api/douban/recommends：
     * 地区筛选走 /api/douban/categories，类型/年代筛选走 /api/douban 的标签搜索。
     */
    private void compatList(String section, String primary, String genre, String region,
                            String year, String sort, int start,
                            final Cb<List<VideoItem>> cb) {
        if ("movie".equals(section)) {
            if (has(genre) || has(year)) {
                // 只有年代时给豆瓣标签补一个「热门/豆瓣高分」前缀，避免返回寥寥几条待映数据
                String hint = has(genre) ? null : ("S".equals(sort) ? "豆瓣高分" : "热门");
                tagSearch(hint, genre, year, region, start, sort, cb);
                return;
            }
            String bucket = movieRegion(region);
            String cat = "S".equals(sort) ? "豆瓣高分" : movieCategory(primary);
            if (!bucket.isEmpty()) {
                categories("movie", cat, bucket, start, sort, cb);
            } else if (has(region)) {
                tagSearch(null, "", "", region, start, sort, cb);
            } else {
                categories("movie", cat, "全部", start, sort, cb);
            }
            return;
        }
        if ("tv".equals(section) && has(genre)
                && (genre.contains("纪录片") || genre.contains("动画"))) {
            categories("tv", "tv",
                    genre.contains("纪录片") ? "tv_documentary" : "tv_animation",
                    start, sort, cb);
            return;
        }
        // 精简版服务端的标签搜索混有电影，剧集/综艺加上区块标签限定内容类型
        String hint = "show".equals(section) ? "综艺" : "电视剧";
        if (has(genre) || has(year)) {
            tagSearch(hint, genre, year, region, start, sort, cb);
            return;
        }
        String sub = "show".equals(section) ? showRegionType(region) : tvRegionType(region);
        if (!sub.isEmpty()) {
            categories("tv", "show".equals(section) ? "show" : "tv", sub, start, sort, cb);
        } else if (has(region)) {
            tagSearch(hint, "", "", region, start, sort, cb);
        } else {
            categories("tv", "show".equals(section) ? "show" : "tv",
                    "show".equals(section) ? "show" : "tv", start, sort, cb);
        }
    }

    /** 网页版同源的分类列表：kind=tv 时 category 取 tv/show，type 为地区或分类值 */
    private void categories(String kind, String category, String type, int start, String sort,
                            final Cb<List<VideoItem>> cb) {
        String path = "/api/douban/categories?kind=" + enc(kind) + "&category=" + enc(category)
                + "&type=" + enc(type) + "&limit=25&start=" + start;
        authed(path, "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                List<VideoItem> list = sortByRate(parseSimpleList(body), sort);
                if (list.isEmpty() && start == 0) {
                    postUi(cb, new ArrayList<VideoItem>(), "该筛选条件下暂无内容，换个条件试试");
                    return;
                }
                postUi(cb, list, null);
            }
        }, false);
    }

    /** 标签搜索：多个条件用空格组合，组合为空时逐个条件回退 */
    private void tagSearch(String hint, String genre, String year, String region, int start,
                           String sort, final Cb<List<VideoItem>> cb) {
        final List<String> candidates = new ArrayList<>();
        addTag(candidates, joinTags(hint, genre, year, region));
        if (start == 0) {
            addTag(candidates, joinTags(hint, genre, year));
            addTag(candidates, joinTags(hint, genre));
            addTag(candidates, joinTags(hint, year));
            addTag(candidates, joinTags(hint, region));
            addTag(candidates, hint);
        }
        tagTry(candidates, 0, start, sort, cb);
    }

    private void tagTry(final List<String> candidates, final int index, final int start,
                        final String sort, final Cb<List<VideoItem>> cb) {
        if (index >= candidates.size()) {
            if (start == 0) {
                postUi(cb, new ArrayList<VideoItem>(), "该筛选条件下暂无内容，换个条件试试");
            } else {
                postUi(cb, new ArrayList<VideoItem>(), null);
            }
            return;
        }
        String path = "/api/douban?type=movie&tag=" + enc(candidates.get(index))
                + "&pageSize=25&pageStart=" + start;
        authed(path, "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                List<VideoItem> list = parseSimpleList(body);
                if (!list.isEmpty()) {
                    postUi(cb, sortByRate(list, sort), null);
                    return;
                }
                tagTry(candidates, index + 1, start, sort, cb);
            }
        }, false);
    }

    private static void addTag(List<String> out, String tag) {
        if (has(tag) && !out.contains(tag)) {
            out.add(tag);
        }
    }

    private static String joinTags(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!has(p)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p.trim());
        }
        return sb.toString();
    }

    private static boolean has(String v) {
        return v != null && v.length() > 0 && !"全部".equals(v);
    }

    private static boolean hasSort(String sort) {
        return sort != null && sort.length() > 0 && !"T".equals(sort);
    }

    /** 精简版服务端不支持排序参数，高分优先在本地按评分重排 */
    private static List<VideoItem> sortByRate(List<VideoItem> list, String sort) {
        if (list == null || list.size() < 2 || !"S".equals(sort)) {
            return list;
        }
        try {
            java.util.Collections.sort(list, new java.util.Comparator<VideoItem>() {
                @Override
                public int compare(VideoItem a, VideoItem b) {
                    return Float.compare(rate(b.rate), rate(a.rate));
                }
            });
        } catch (Exception ignored) {
        }
        return list;
    }

    private static float rate(String v) {
        try {
            return Float.parseFloat(v);
        } catch (Exception e) {
            return 0f;
        }
    }

    private static String movieCategory(String primary) {
        String p = primary == null ? "" : primary;
        if (p.contains("最新")) {
            return "最新";
        }
        if (p.contains("高分")) {
            return "豆瓣高分";
        }
        if (p.contains("冷门")) {
            return "冷门佳片";
        }
        return "热门";
    }

    private static String movieRegion(String region) {
        String r = region == null ? "" : region;
        if (!has(r)) {
            return "";
        }
        if (r.contains("华语") || r.contains("中国") || r.contains("香港") || r.contains("台湾")) {
            return "华语";
        }
        if (r.contains("日本")) {
            return "日本";
        }
        if (r.contains("韩国")) {
            return "韩国";
        }
        if (r.contains("欧美") || r.contains("美国") || r.contains("英国") || r.contains("法国")
                || r.contains("德国") || r.contains("意大利") || r.contains("西班牙")
                || r.contains("加拿大") || r.contains("澳大利亚") || r.contains("爱尔兰")
                || r.contains("瑞典") || r.contains("巴西") || r.contains("丹麦")) {
            return "欧美";
        }
        return "";
    }

    private static String tvRegionType(String region) {
        String b = movieRegion(region);
        if ("华语".equals(b)) {
            return "tv_domestic";
        }
        if ("日本".equals(b)) {
            return "tv_japanese";
        }
        if ("韩国".equals(b)) {
            return "tv_korean";
        }
        if ("欧美".equals(b)) {
            return "tv_american";
        }
        return "";
    }

    private static String showRegionType(String region) {
        String b = movieRegion(region);
        if ("华语".equals(b)) {
            return "show_domestic";
        }
        if (b.isEmpty()) {
            return "";
        }
        return "show_foreign";
    }

    private static String fallbackType(String kind) {
        return kind != null && kind.toLowerCase().contains("tv") ? "tv" : "movie";
    }

    private static String fallbackTag(String tag) {
        String t = tag == null ? "" : tag;
        if (t.contains("最新")) {
            return "new";
        }
        if (t.contains("高分") || t.contains("评分")) {
            return "top";
        }
        if (t.contains("冷门") || t.contains("经典")) {
            return "classic";
        }
        return "hot";
    }
    public void bangumiCalendar(String weekdayEn, final Cb<List<VideoItem>> cb) {
        authed("/api/bangumi/calendar", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    // 精简版服务端没有每日放送接口，返回空列表而不是报错
                    if (err.contains("404")) {
                        postUi(cb, new ArrayList<VideoItem>(), null);
                        return;
                    }
                    postUi(cb, null, err);
                    return;
                }
                List<VideoItem> list = new ArrayList<>();
                try {
                    JSONArray days = new JSONArray(body);
                    for (int i = 0; i < days.length(); i++) {
                        JSONObject day = days.optJSONObject(i);
                        if (day == null) {
                            continue;
                        }
                        JSONObject wd = day.optJSONObject("weekday");
                        String en = wd == null ? "" : wd.optString("en", "");
                        if (!weekdayEn.equalsIgnoreCase(en)) {
                            continue;
                        }
                        JSONArray items = day.optJSONArray("items");
                        if (items == null) {
                            break;
                        }
                        for (int k = 0; k < items.length(); k++) {
                            JSONObject it = items.optJSONObject(k);
                            if (it == null) {
                                continue;
                            }
                            JSONObject images = it.optJSONObject("images");
                            if (images == null) {
                                continue;
                            }
                            VideoItem v = new VideoItem();
                            v.id = it.optString("id", "");
                            v.doubanId = it.optLong("id", 0);
                            v.title = it.optString("name_cn", "");
                            if (v.title.isEmpty()) {
                                v.title = it.optString("name", "");
                            }
                            v.poster = images.optString("large", images.optString("common", ""));
                            JSONObject rating = it.optJSONObject("rating");
                            double score = rating == null ? 0 : rating.optDouble("score", 0);
                            if (score > 0) {
                                v.rate = String.format(Locale.US, "%.1f", score);
                            }
                            String air = it.optString("air_date", "");
                            if (air.length() >= 4) {
                                v.year = air.substring(0, 4);
                            }
                            list.add(v);
                        }
                        break;
                    }
                } catch (Exception ignored) {
                }
                postUi(cb, list, null);
            }
        }, false);
    }

    private static List<VideoItem> parseSimpleList(String body) {
        List<VideoItem> list = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(body);
            JSONArray arr = o.optJSONArray("list");
            if (arr == null) {
                return list;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) {
                    continue;
                }
                VideoItem v = new VideoItem();
                v.id = it.optString("id", "");
                v.doubanId = it.optLong("id", 0);
                v.title = it.optString("title", "");
                v.poster = it.optString("poster", "");
                v.rate = it.optString("rate", "");
                v.year = it.optString("year", "");
                list.add(v);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public void detail(String source, String id, final Cb<VideoItem> cb) {
        String path = "/api/detail?source=" + enc(source) + "&id=" + enc(id);
        authed(path, "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, VideoItem.from(new JSONObject(body)), null);
                } catch (Exception e) {
                    postUi(cb, null, "数据解析失败");
                }
            }
        }, false);
    }

    public void playRecords(final Cb<JSONObject> cb) {
        authed("/api/playrecords", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, new JSONObject(body), null);
                } catch (Exception e) {
                    postUi(cb, new JSONObject(), null);
                }
            }
        }, false);
    }

    public void savePlayRecord(String key, JSONObject record) {
        JSONObject body = new JSONObject();
        try {
            body.put("key", key);
            body.put("record", record);
        } catch (Exception ignored) {
        }
        authed("/api/playrecords", "POST", body, null, false);
    }

    public void clearPlayRecords() {
        authed("/api/playrecords", "DELETE", new JSONObject(), null, false);
    }

    public void skipConfigs(final Cb<JSONObject> cb) {
        authed("/api/skipconfigs", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, new JSONObject(body), null);
                } catch (Exception e) {
                    postUi(cb, new JSONObject(), null);
                }
            }
        }, false);
    }

    public void saveSkipConfig(String key, JSONObject config) {
        JSONObject body = new JSONObject();
        try {
            body.put("key", key);
            body.put("config", config);
        } catch (Exception ignored) {
        }
        authed("/api/skipconfigs", "POST", body, null, false);
    }

    public void favorites(final Cb<JSONObject> cb) {
        authed("/api/favorites", "GET", null, new RawCb() {
            @Override
            public void done(String body, String err) {
                if (err != null) {
                    postUi(cb, null, err);
                    return;
                }
                try {
                    postUi(cb, new JSONObject(body), null);
                } catch (Exception e) {
                    postUi(cb, new JSONObject(), null);
                }
            }
        }, false);
    }

    public void addFavorite(String key, JSONObject favorite) {
        JSONObject body = new JSONObject();
        try {
            body.put("key", key);
            body.put("favorite", favorite);
        } catch (Exception ignored) {
        }
        authed("/api/favorites", "POST", body, null, false);
    }

    public void removeFavorite(String key) {
        authed("/api/favorites?key=" + enc(key), "DELETE", new JSONObject(), null, false);
    }
}
