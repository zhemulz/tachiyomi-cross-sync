package eu.kanade.tachiyomi.data.sync;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** SyncYomi v2 transport. The caller owns the backup codec and commits the cursor after applying it. */
public final class SyncYomiTransport {
    private static final int TIMEOUT_MILLIS = 30_000;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024 * 1024;

    private final URI endpoint;
    private final String token;
    private final String deviceId;

    public SyncYomiTransport(URI server, String token, String deviceId) {
        String host = server.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "[::1]".equals(host);
        boolean validScheme = "https".equalsIgnoreCase(server.getScheme())
                || (loopback && "http".equalsIgnoreCase(server.getScheme()));
        if (!validScheme || host == null || server.getUserInfo() != null
                || server.getRawQuery() != null || server.getRawFragment() != null) {
            throw new IllegalArgumentException("Use an HTTPS SyncYomi server URL");
        }
        this.endpoint = URI.create(server.toASCIIString().replaceFirst("/*$", "") + "/");
        this.token = requireHeader(token);
        this.deviceId = requireHeader(deviceId);
    }

    /** The protobuf request may be empty for a device with no local records. */
    public MergeResult merge(byte[] backup, long cursor, boolean full, List<String> deletedCategories)
            throws IOException {
        if (cursor < 0) throw new IllegalArgumentException("Negative sync cursor");
        for (String uid : deletedCategories) {
            if (requireHeader(uid).contains(",")) throw new IllegalArgumentException("Invalid category UID");
        }
        HttpURLConnection connection = (HttpURLConnection) endpoint.resolve("api/sync/v2/merge")
                .toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("X-API-Token", token);
            connection.setRequestProperty("X-Device-ID", deviceId);
            connection.setRequestProperty("X-Sync-Cursor", Long.toString(cursor));
            connection.setRequestProperty("X-Sync-Full", Boolean.toString(full));
            if (!deletedCategories.isEmpty()) {
                connection.setRequestProperty("X-Sync-Deleted-Categories", String.join(",", deletedCategories));
            }
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            connection.setRequestProperty("Content-Encoding", "gzip");
            connection.setRequestProperty("Accept-Encoding", "gzip");
            connection.setDoOutput(true);
            connection.setChunkedStreamingMode(8192);
            try (GZIPOutputStream body = new GZIPOutputStream(connection.getOutputStream())) {
                body.write(backup);
            }

            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("SyncYomi HTTP " + status);
            long nextCursor = parseCursor(connection.getHeaderField("X-Sync-Cursor"));
            boolean fullRequested = "true".equalsIgnoreCase(connection.getHeaderField("X-Sync-Full-Requested"));
            boolean changed = !"false".equalsIgnoreCase(connection.getHeaderField("X-Sync-Changed"));
            try (InputStream raw = connection.getInputStream();
                    InputStream decoded = "gzip".equalsIgnoreCase(connection.getContentEncoding())
                            ? new GZIPInputStream(raw) : raw) {
                return new MergeResult(readBackup(decoded), nextCursor, changed, fullRequested);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readBackup(InputStream input) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (count > MAX_RESPONSE_BYTES - result.size()) throw new IOException("Sync backup is too large");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }

    private static long parseCursor(String header) throws IOException {
        try {
            long cursor = Long.parseLong(header);
            if (cursor >= 0) return cursor;
        } catch (NumberFormatException ignored) {
            // A successful HTTP response still needs a valid cursor to be usable.
        }
        throw new IOException("SyncYomi returned an invalid cursor");
    }

    private static String requireHeader(String value) {
        if (value == null || value.isEmpty() || value.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException("Invalid SyncYomi credential or device identifier");
        }
        return value;
    }

    public record MergeResult(byte[] backup, long cursor, boolean changed, boolean fullRequested) {}
}
