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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 去广告数据源：读取 m3u8 时交给 {@link M3u8AdFilter} 过滤（对齐网页版默认规则，
 * 并补充 CUE 整段剔除、断点包围的插播广告块识别）。
 * <p>
 * 分片地址不再要求带 .m3u8 后缀：响应开头是 #EXTM3U 就按播放列表过滤，其余内容原样透传。
 */
public final class AdBlockDataSource implements DataSource {

    public static final AtomicLong BYTES = new AtomicLong(0);

    private static final int MAX_PLAYLIST = 8 * 1024 * 1024;
    private static final int SNIFF_BYTES = 16;

    private final DataSource upstream;
    private final boolean enabled;

    private byte[] filtered;
    private int offset;
    private boolean filtering;
    /** 非播放列表地址嗅探时已经读出的前缀字节，后续 read 先吐它再继续读上游 */
    private byte[] pending;
    private int pendingOffset;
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
        filtering = false;
        filtered = null;
        offset = 0;
        pending = null;
        pendingOffset = 0;

        String uri = dataSpec.uri.toString();
        String lowerUri = uri.toLowerCase(Locale.US);
        // 直播的阻塞式刷新（_HLS_msn/_HLS_part）由播放器按需长轮询，透传避免卡住
        boolean blockingReload = lowerUri.contains("_hls_msn") || lowerUri.contains("_hls_part");
        if (!enabled || blockingReload) {
            long len = upstream.open(dataSpec);
            currentHeaders = upstream.getResponseHeaders();
            return len;
        }

        if (looksLikePlaylist(lowerUri)) {
            return openAndFilter(dataSpec);
        }

        // 地址里没有 .m3u8 时先探测开头是不是 #EXTM3U（兼容无后缀/跳转后的播放列表），不是就原样透传
        long len = upstream.open(dataSpec);
        currentHeaders = upstream.getResponseHeaders();
        if (dataSpec.position != 0) {
            return len;
        }
        byte[] peek = new byte[SNIFF_BYTES];
        int peeked = 0;
        while (peeked < SNIFF_BYTES) {
            int n = upstream.read(peek, peeked, SNIFF_BYTES - peeked);
            if (n == C.RESULT_END_OF_INPUT) {
                break;
            }
            peeked += n;
        }
        if (peeked > 0 && startsWithExtM3u(peek, peeked)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            bos.write(peek, 0, peeked);
            byte[] buf = new byte[8192];
            int total = peeked;
            int n;
            while ((n = upstream.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT) {
                total += n;
                if (total > MAX_PLAYLIST) {
                    upstream.close();
                    return upstream.open(dataSpec);
                }
                bos.write(buf, 0, n);
            }
            upstream.close();
            byte[] bytes = filterPlaylist(new String(bos.toByteArray(), StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
            filtered = bytes;
            offset = 0;
            filtering = true;
            return bytes.length;
        }
        if (peeked > 0) {
            pending = new byte[peeked];
            System.arraycopy(peek, 0, pending, 0, peeked);
            pendingOffset = 0;
        }
        return len;
    }

    private long openAndFilter(DataSpec dataSpec) throws IOException {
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

    private String filterPlaylist(String text) {
        String baseHost = null;
        if (currentUri != null) {
            baseHost = currentUri.getHost();
        }
        return M3u8AdFilter.filter(text, baseHost);
    }

    private static boolean looksLikePlaylist(String lowerUri) {
        if (lowerUri.contains(".m3u8") || lowerUri.contains(".m3u?")) {
            return true;
        }
        int q = lowerUri.indexOf('?');
        String path = q >= 0 ? lowerUri.substring(0, q) : lowerUri;
        return path.endsWith(".m3u");
    }

    private static boolean startsWithExtM3u(byte[] data, int len) {
        int off = 0;
        if (len >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            off = 3;
        }
        String head = new String(data, off, len - off, StandardCharsets.UTF_8).trim();
        return head.startsWith("#EXTM3U");
    }

    @Override
    public int read(byte[] buffer, int start, int length) throws IOException {
        if (!filtering) {
            if (pending != null) {
                if (pendingOffset < pending.length) {
                    int count = Math.min(length, pending.length - pendingOffset);
                    System.arraycopy(pending, pendingOffset, buffer, start, count);
                    pendingOffset += count;
                    BYTES.addAndGet(count);
                    return count;
                }
                pending = null;
            }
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
        pending = null;
        pendingOffset = 0;
        filtered = null;
        offset = 0;
        filtering = false;
    }
}
