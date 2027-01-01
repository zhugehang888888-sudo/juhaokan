package com.oriontv.plus.player;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * m3u8 去广告过滤器（纯 Java，无 Android 依赖，便于单测）。
 * <p>
 * 规则同时覆盖：
 * 1. 网页版默认规则：删除 #EXT-X-DISCONTINUITY，按广告关键字丢弃 #EXTINF + 分片地址；
 * 2. CUE 广告：整段剔除 #EXT-X-CUE-OUT ~ #EXT-X-CUE-IN（未闭合的 CUE-OUT 视为到列表末尾）；
 * 3. 插播广告块（360/非凡等资源常见）：用成对 #EXT-X-DISCONTINUITY 包起来的短广告块，
 *    例如 4~5 个分片、总时长 15~20 秒，或使用不同域名 / METHOD=NONE 未加密分片，整块剔除。
 */
public final class M3u8AdFilter {

    /** 网页版默认广告关键字（hls-ad-filter.client.ts / proxy-m3u8 route.ts） */
    private static final String[] AD_KEYWORDS = {
            "sponsor", "/ad/", "/ads/", "advert", "advertisement", "/adjump", "redtraffic"
    };

    /** 额外的广告路径词元匹配，要求前后是路径分隔符，避免误伤 download / shadow / loading */
    private static final Pattern AD_TOKEN = Pattern.compile(
            "(?:^|[/._\\-?&=])(?:ad|ads|adv|advert|advertisement|advertising|sponsor|sponsored|adjump|redtraffic|guanggao)"
                    + "(?:[/._\\-?&=]|$)",
            Pattern.CASE_INSENSITIVE);

    /** 断点包围的短块：分片数 <= 8 且总时长 <= 35 秒，视为插播广告 */
    private static final int SHORT_AD_MAX_SEGMENTS = 8;
    private static final double SHORT_AD_MAX_DURATION = 35.0;
    /** 分片域名与主体不同且总时长 <= 120 秒，视为广告 */
    private static final double HOST_AD_MAX_DURATION = 120.0;

    private M3u8AdFilter() {
    }

    public static String filter(String src, String baseHost) {
        if (src == null || src.isEmpty()) {
            return src == null ? "" : src;
        }
        if (!src.contains("#EXTINF") && !src.contains("#EXT-X-STREAM-INF")) {
            return src;
        }
        String[] rawLines = src.split("\n", -1);
        int n = rawLines.length;
        String[] lines = new String[n];
        for (int i = 0; i < n; i++) {
            String l = rawLines[i];
            if (l.endsWith("\r")) {
                l = l.substring(0, l.length() - 1);
            }
            lines[i] = l;
        }
        boolean[] drop = new boolean[n];

        // 1) CUE-OUT ~ CUE-IN 整段广告（含分片）；未闭合的 CUE-OUT 视为到列表末尾的尾部广告
        int cueStart = -1;
        for (int i = 0; i < n; i++) {
            String t = lines[i].trim().toUpperCase(Locale.US);
            if (t.startsWith("#EXT-X-CUE-OUT")) {
                if (cueStart < 0) {
                    cueStart = i;
                }
            } else if (t.startsWith("#EXT-X-CUE-IN")) {
                if (cueStart >= 0) {
                    for (int k = cueStart; k <= i; k++) {
                        drop[k] = true;
                    }
                    cueStart = -1;
                }
            }
        }
        if (cueStart >= 0) {
            for (int k = cueStart; k < n; k++) {
                if (lines[k].trim().toUpperCase(Locale.US).startsWith("#EXT-X-ENDLIST")) {
                    continue;
                }
                drop[k] = true;
            }
        }

        // 2) 与网页版一致：删除所有 #EXT-X-DISCONTINUITY 行
        List<Integer> discs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (isDiscontinuity(lines[i])) {
                discs.add(i);
                drop[i] = true;
            }
        }

        // 3) 与网页版默认规则一致：广告分片的 #EXTINF 和分片地址一起丢掉
        for (int i = 0; i < n; i++) {
            if (drop[i]) {
                continue;
            }
            if (!lines[i].trim().toUpperCase(Locale.US).startsWith("#EXTINF")) {
                continue;
            }
            int j = nextUrlIndex(lines, i + 1);
            if (j < 0) {
                continue;
            }
            if (isAdSegmentUrl(lines[j].trim())) {
                for (int k = i; k <= j; k++) {
                    drop[k] = true;
                }
                // 广告分段自带的段级标签不要留给下一个正常分段
                for (int k = i - 1; k >= 0; k--) {
                    String t = lines[k].trim().toUpperCase(Locale.US);
                    if (t.isEmpty()) {
                        continue;
                    }
                    if (t.startsWith("#EXT-X-BYTERANGE") || t.startsWith("#EXT-X-MAP")
                            || t.startsWith("#EXT-X-GAP") || t.startsWith("#EXT-X-PROGRAM-DATE-TIME")
                            || t.startsWith("#EXT-X-BITRATE")) {
                        drop[k] = true;
                        continue;
                    }
                    break;
                }
            }
        }

        // 4) 成对断点包围的插播广告块（360/非凡等资源）
        if (!discs.isEmpty()) {
            filterDiscontinuityAdBlocks(lines, discs, baseHost, drop);
        }

        StringBuilder sb = new StringBuilder(src.length());
        boolean first = true;
        for (int i = 0; i < n; i++) {
            if (drop[i]) {
                continue;
            }
            if (!first) {
                sb.append('\n');
            }
            sb.append(lines[i]);
            first = false;
        }
        String out = sb.toString();
        return out.contains("#EXTM3U") ? out : src;
    }

    private static void filterDiscontinuityAdBlocks(String[] lines, List<Integer> discs,
                                                    String baseHost, boolean[] drop) {
        int n = lines.length;
        boolean playlistHasAes = false;
        for (String l : lines) {
            String t = l.trim().toUpperCase(Locale.US);
            if (t.startsWith("#EXT-X-KEY") && t.contains("AES-128")) {
                playlistHasAes = true;
                break;
            }
        }
        String dominantHost = dominantHost(lines, baseHost);

        // 按断点切块：块 0 = 开头到第一个断点前；块 k = 第 k 个断点后到下一个断点前（或列表末尾）
        List<Block> blocks = new ArrayList<>();
        if (discs.get(0) > 0) {
            blocks.add(parseBlock(lines, 0, discs.get(0) - 1, false, true, baseHost, playlistHasAes));
        }
        for (int k = 0; k < discs.size(); k++) {
            int start = discs.get(k) + 1;
            int end = (k + 1 < discs.size()) ? discs.get(k + 1) - 1 : n - 1;
            if (start <= end) {
                blocks.add(parseBlock(lines, start, end, true, k + 1 < discs.size(), baseHost, playlistHasAes));
            }
        }

        // 统计重复的分片时长序列（同一个广告反复插播）
        Map<String, Integer> sigCount = new HashMap<>();
        for (Block b : blocks) {
            if (b.count > 0) {
                sigCount.put(b.signature, sigCount.getOrDefault(b.signature, 0) + 1);
            }
        }

        for (Block b : blocks) {
            if (b.count == 0) {
                continue;
            }
            boolean shortBlock = b.count <= SHORT_AD_MAX_SEGMENTS && b.totalDuration <= SHORT_AD_MAX_DURATION;
            boolean differentHost = dominantHost != null && !b.hosts.isEmpty() && !b.hosts.contains(dominantHost);
            boolean methodNone = b.hasMethodNone && playlistHasAes;
            boolean repeated = b.count > 0 && sigCount.getOrDefault(b.signature, 0) >= 2;

            boolean ad = false;
            if (b.boundedLeft && b.boundedRight) {
                // 两个断点之间的块：短块 / 换域名 / 未加密，任一命中即整块删除
                if (shortBlock || methodNone) {
                    ad = true;
                } else if (differentHost && b.totalDuration <= HOST_AD_MAX_DURATION) {
                    ad = true;
                }
            } else if (shortBlock) {
                // 开头或结尾的块：需要更强的信号，避免误删正片尾部
                if (differentHost || methodNone || repeated) {
                    ad = true;
                }
            }
            if (!ad) {
                continue;
            }
            // 连同它前后用于包裹广告的断点一起丢弃；块后面紧跟的 #EXT-X-KEY:AES-128 会保留
            int from = b.boundedLeft ? b.startLine - 1 : b.startLine;
            int to = b.boundedRight ? b.endLine + 1 : b.endLine;
            for (int i = Math.max(0, from); i <= Math.min(lines.length - 1, to); i++) {
                String t = lines[i].trim().toUpperCase(Locale.US);
                // 保留播放列表头与结束标记，避免开头的广告块把 #EXTM3U 等一起删掉
                if (t.startsWith("#EXTM3U") || t.startsWith("#EXT-X-VERSION")
                        || t.startsWith("#EXT-X-TARGETDURATION") || t.startsWith("#EXT-X-PLAYLIST-TYPE")
                        || t.startsWith("#EXT-X-MEDIA-SEQUENCE") || t.startsWith("#EXT-X-INDEPENDENT-SEGMENTS")
                        || t.startsWith("#EXT-X-ENDLIST")) {
                    continue;
                }
                drop[i] = true;
            }
        }
    }

    private static Block parseBlock(String[] lines, int startLine, int endLine,
                                    boolean boundedLeft, boolean boundedRight,
                                    String baseHost, boolean playlistHasAes) {
        Block b = new Block();
        b.startLine = startLine;
        b.endLine = endLine;
        b.boundedLeft = boundedLeft;
        b.boundedRight = boundedRight;
        StringBuilder sig = new StringBuilder();
        int i = startLine;
        while (i <= endLine) {
            String line = lines[i];
            String t = line.trim().toUpperCase(Locale.US);
            if (t.startsWith("#EXT-X-KEY") && t.contains("METHOD=NONE")) {
                b.hasMethodNone = true;
            }
            if (t.startsWith("#EXTINF")) {
                double dur = parseDuration(line);
                int j = nextUrlIndex(lines, i + 1);
                if (j >= 0 && j <= endLine) {
                    String url = lines[j].trim();
                    b.count++;
                    b.totalDuration += dur;
                    b.hosts.add(hostOf(url, baseHost));
                    if (sig.length() > 0) {
                        sig.append(',');
                    }
                    sig.append(Math.round(dur * 100.0) / 100.0);
                    i = j + 1;
                    continue;
                }
            }
            i++;
        }
        b.signature = sig.toString();
        return b;
    }

    private static double parseDuration(String extinfLine) {
        int c = extinfLine.indexOf(':');
        int comma = extinfLine.indexOf(',', c + 1);
        String s = extinfLine.substring(c + 1, comma > 0 ? comma : extinfLine.length()).trim();
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static int nextUrlIndex(String[] lines, int from) {
        int j = from;
        while (j < lines.length) {
            String s = lines[j].trim();
            if (s.isEmpty()) {
                j++;
                continue;
            }
            if (s.startsWith("#")) {
                return -1;
            }
            return j;
        }
        return -1;
    }

    private static String dominantHost(String[] lines, String baseHost) {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().toUpperCase(Locale.US).startsWith("#EXTINF")) {
                int j = nextUrlIndex(lines, i + 1);
                if (j >= 0) {
                    String h = hostOf(lines[j].trim(), baseHost);
                    counts.put(h, counts.getOrDefault(h, 0) + 1);
                }
            }
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    private static String hostOf(String url, String baseHost) {
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return baseHost == null ? "" : baseHost.toLowerCase(Locale.US);
        }
        try {
            String h = new URI(u).getHost();
            return h == null ? "" : h.toLowerCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isDiscontinuity(String line) {
        return line.trim().toUpperCase(Locale.US).startsWith("#EXT-X-DISCONTINUITY");
    }

    static boolean isAdSegmentUrl(String url) {
        String lower = url.toLowerCase(Locale.US);
        for (String keyword : AD_KEYWORDS) {
            if (lower.contains(keyword)) {
                return true;
            }
        }
        String path;
        try {
            path = new URI(url).getPath();
        } catch (Exception e) {
            path = url;
        }
        return path != null && AD_TOKEN.matcher(path).find();
    }

    private static final class Block {
        int startLine;
        int endLine;
        boolean boundedLeft;
        boolean boundedRight;
        int count;
        double totalDuration;
        boolean hasMethodNone;
        String signature = "";
        final Set<String> hosts = new HashSet<>();
    }
}
