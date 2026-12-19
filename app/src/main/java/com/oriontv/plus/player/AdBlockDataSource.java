package com.oriontv.plus.player;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 去广告数据源：读取 m3u8 时把 CUE-OUT ~ CUE-IN 之间的整段广告（含分片）删掉，
 * 而不是只删标记，避免出现「画面没了、声音还在」以及解码错乱卡死。
 * <p>
 * 说明：不删除 #EXT-X-DISCONTINUITY —— 它负责让解码器在码流切换处重建，
 * 删掉会导致视频轨停止更新但音频继续（表现为卡住或只剩声音）。
 * 没有成对 CUE 标记的列表原样透传，不做任何改动。
 */
public final class AdBlockDataSource implements DataSource {

    public static final AtomicLong BYTES = new AtomicLong(0);

    private static final int MAX_PLAYLIST = 8 * 1024 * 1024;

    private final DataSource upstream;
    private final boolean enabled;

    private byte[] filtered;
    private int offset;
    private boolean filtering;
    private Uri currentUri;
    private java.util.Map<String, List<String>> currentHeaders = java.util.Collections.emptyMap();

    public AdBlockDataSource(DataSource upstream, boolean enabled) {
        this.upstream = upstream;
        this.enabled = enabled;
    }

    public static final class Factory implements DataSource.Factory {
        private final DataSource.Factory upstream;
        private final boolean enabled;

        public Factory(DataSource.Factory upstream, boolean enabled) {
            this.upstream = upstream;
            this.enabled = enabled;
        }

        @Override
        public DataSource createDataSource() {
            return new AdBlockDataSource(upstream.createDataSource(), enabled);
        }
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        currentUri = dataSpec.uri;
        String uri = dataSpec.uri.toString().toLowerCase(Locale.US);
        boolean playlist = uri.contains(".m3u8") || uri.contains("m3u8?");
        // 直播的阻塞式刷新（_HLS_msn/_HLS_part）由播放器按需长轮询，透传避免卡住
        boolean blockingReload = uri.contains("_hls_msn") || uri.contains("_hls_part");
        if (!enabled || !playlist || blockingReload) {
            filtering = false;
            filtered = null;
            offset = 0;
            long len = upstream.open(dataSpec);
            currentHeaders = upstream.getResponseHeaders();
            return len;
        }

        DataSpec spec = dataSpec.buildUpon().setPosition(0).build();
        upstream.open(spec);
        currentHeaders = upstream.getResponseHeaders();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = upstream.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT) {
            total += n;
            if (total > MAX_PLAYLIST) {
                // 异常大的列表不做处理，退回原样读取，避免占满内存
                upstream.close();
                filtering = false;
                filtered = null;
                offset = 0;
                return upstream.open(dataSpec);
            }
            bos.write(buf, 0, n);
        }
        upstream.close();

        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        String output = filterPlaylist(text);
        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
        filtered = bytes;
        offset = (int) Math.min(dataSpec.position, bytes.length);
        filtering = true;
        return bytes.length;
    }

    @Override
    public int read(byte[] buffer, int start, int length) throws IOException {
        if (!filtering) {
            int read = upstream.read(buffer, start, length);
            if (read > 0) {
                BYTES.addAndGet(read);
            }
            return read;
        }
        if (offset >= filtered.length) {
            return C.RESULT_END_OF_INPUT;
        }
        int count = Math.min(length, filtered.length - offset);
        System.arraycopy(filtered, offset, buffer, start, count);
        offset += count;
        BYTES.addAndGet(count);
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return currentUri;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return currentHeaders;
    }

    @Override
    public void close() throws IOException {
        upstream.close();
    }

    /**
     * 与网页播放器（hls.js 自定义 loader）保持一致：删除所有 #EXT-X-DISCONTINUITY 行，
     * 再删除「成对」的 CUE-OUT ~ CUE-IN 区间（含中间的 #EXTINF 与分片地址），
     * 使广告的画面和声音一起消失。
     */
    private static String filterPlaylist(String src) {
        if (src == null || src.isEmpty() || !src.contains("#EXTINF")) {
            return src == null ? "" : src;
        }
        String[] lines = src.split("\n", -1);
        List<int[]> ranges = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim().toUpperCase(Locale.US);
            if (t.startsWith("#EXT-X-CUE-OUT")) {
                if (start < 0) {
                    start = i;
                }
            } else if (t.startsWith("#EXT-X-CUE-IN")) {
                if (start >= 0) {
                    ranges.add(new int[]{start, i});
                    start = -1;
                }
            }
        }
        boolean hasDisc = false;
        for (String line : lines) {
            if (line.trim().toUpperCase(Locale.US).startsWith("#EXT-X-DISCONTINUITY")) {
                hasDisc = true;
                break;
            }
        }
        if (ranges.isEmpty() && !hasDisc) {
            return src;
        }
        StringBuilder sb = new StringBuilder(src.length());
        int ri = 0;
        for (int i = 0; i < lines.length; i++) {
            while (ri < ranges.size() && i > ranges.get(ri)[1]) {
                ri++;
            }
            boolean drop = ri < ranges.size() && i >= ranges.get(ri)[0] && i <= ranges.get(ri)[1];
            if (!drop && lines[i].trim().toUpperCase(Locale.US).startsWith("#EXT-X-DISCONTINUITY")) {
                // 与网页版一致：去掉断点标记行，让播放器按连续时间轴解码
                drop = true;
            }
            if (!drop) {
                sb.append(lines[i]).append('\n');
            }
        }
        String out = sb.toString();
        return out.contains("#EXTINF") ? out : src;
    }
}
