package eu.kanade.tachiyomi.data.sync.github;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 生产 GitHub transport —— 用私有仓库做同步后端。
 *
 * 设计要点（用户硬性要求）：
 *   1. **条件写入**：每次 PUT 带上次读到的 blob sha。sha 不匹配 → 409/422 → 绝不覆盖。
 *   2. **sha 只作版本前置条件**，绝不当作时间戳。时间戳一律来自数据本身。
 *   3. **冲突时重读重试**，base 保持不变（由上层保证）。
 *   4. 纯 Java（无 Android/okhttp 依赖），Android 与 Suwayomi 共用同一份源码。
 *
 * 存储布局（私有仓库内）：
 *   mihon-sync/state.pb holds the format marker, cursor, and compressed snapshot in one commit.
 */
public final class GitHubSyncTransport {

    private static final int TIMEOUT_MILLIS = 30_000;
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final String STATE_PATH = "mihon-sync/state.pb";
    private static final String EXTENSIONS_PATH = "mihon-sync/extensions.txt";
    private static final int STATE_FORMAT = 0x4d485331;
    private static final String API_ROOT = "https://api.github.com";

    private final String owner;
    private final String repo;
    private final String branch;
    private final String token;
    private final String deviceId;
    private final String apiRoot;
    private RemoteState previousState;
    private int previousDepth;

    public GitHubSyncTransport(String owner, String repo, String branch, String token, String deviceId) {
        this(owner, repo, branch, token, deviceId, API_ROOT);
    }

    /** 测试用构造器：可指向本地 API 替身。 */
    public GitHubSyncTransport(String owner, String repo, String branch, String token,
                               String deviceId, String apiRoot) {
        if (isBlank(owner) || isBlank(repo)) throw new IllegalArgumentException("owner/repo required");
        if (isBlank(token)) throw new IllegalArgumentException("token required");
        if (isBlank(deviceId)) throw new IllegalArgumentException("deviceId required");
        this.owner = owner;
        this.repo = repo;
        this.branch = isBlank(branch) ? "main" : branch;
        this.token = token;
        this.deviceId = requireHeader(deviceId);
        this.apiRoot = apiRoot == null ? API_ROOT : apiRoot.replaceAll("/+$", "");
    }

    // ---------- 数据模型 ----------

    /** 仓库当前状态。sha 只用于后续条件写入，不参与合并决策。 */
    public record RemoteState(byte[] backup, long cursor, String stateSha, boolean exists) {}

    /** 一次 merge 的结果。 */
    public record MergeResult(byte[] backup, long cursor, boolean changed, int attempts, boolean conflictExhausted) {
        /** 本次确认落地的快照 —— 上层保存为下次的 base。 */
        public byte[] landedSnapshot() { return backup; }
    }

    /** 冲突耗尽：多次重试仍被别人抢先。上层应保持 base 不变并稍后重试。 */
    public static final class SyncConflictException extends IOException {
        public SyncConflictException(String message) { super(message); }
    }

    // ---------- 读 ----------

    /**
     * 读取仓库当前状态。文件不存在时返回空快照（exists=false）。
     * 注意：不修改任何状态。
     */
    public RemoteState readRemote() throws IOException {
        requirePrivateRepository();
        Content state = getContent(STATE_PATH);
        if (state == null) {
            previousState = null;
            return new RemoteState(new byte[0], 0, null, false);
        }
        if (!GitHubSnapshotDelta.validSha(state.sha)) throw new IOException("Invalid snapshot SHA");
        Decoded decoded = decodeState(state.bytes, 0);
        previousDepth = decoded.depth();
        previousState = new RemoteState(decoded.backup(), decoded.cursor(), state.sha, true);
        return previousState;
    }

    private record Decoded(byte[] backup, long cursor, int depth) {}

    private Decoded decodeState(byte[] bytes, int depth) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = input.readInt();
            long cursor = input.readLong();
            if (cursor < 1) throw new IOException("Invalid GitHub sync cursor");
            if (format == STATE_FORMAT || format == GitHubSnapshotDelta.CHECKPOINT) {
                return new Decoded(gunzip(readBytes(input)), cursor, 0);
            }
            if (format != GitHubSnapshotDelta.DELTA || depth >= GitHubSnapshotDelta.MAX_DEPTH) {
                throw new IOException("Unsupported GitHub sync snapshot format or delta depth");
            }
            GitHubSnapshotDelta.Patch patch = GitHubSnapshotDelta.decode(gunzip(readBytes(input)));
            byte[] parentBytes = getBlob(patch.parentSha());
            verifyGitBlob(patch.parentSha(), parentBytes);
            Decoded parent = decodeState(parentBytes, depth + 1);
            if (parent.cursor() != cursor - 1) throw new IOException("Invalid GitHub sync delta cursor");
            return new Decoded(patch.apply(parent.backup(), MAX_BYTES), cursor, parent.depth() + 1);
        }
    }

    private static void verifyGitBlob(String sha, byte[] bytes) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            byte[] hash = digest.digest(bytes);
            StringBuilder actual = new StringBuilder();
            for (byte b : hash) actual.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            if (!sha.equals(actual.toString())) throw new IOException("GitHub delta parent failed integrity check");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Git blob hash unavailable", e);
        }
    }

    public GitHubExtensionInventory syncExtensions(GitHubExtensionInventory local) throws IOException {
        return updateExtensions(previous -> previous.merge(local));
    }

    public GitHubExtensionInventory setExtensionExclusions(java.util.List<String> names, boolean excluded)
            throws IOException {
        return updateExtensions(previous -> previous.setExcluded(names, excluded));
    }

    private GitHubExtensionInventory updateExtensions(
            java.util.function.UnaryOperator<GitHubExtensionInventory> change) throws IOException {
        requirePrivateRepository();
        for (int attempt = 0; attempt < 3; attempt++) {
            Content current = getContent(EXTENSIONS_PATH);
            GitHubExtensionInventory previous = current == null
                    ? GitHubExtensionInventory.empty()
                    : GitHubExtensionInventory.decode(current.bytes);
            GitHubExtensionInventory combined = change.apply(previous);
            if (combined.equals(previous)) return combined;
            try {
                requirePrivateRepository();
                putContent(EXTENSIONS_PATH, combined.encode(), "Update manga extension inventory",
                        current == null ? null : current.sha);
                return combined;
            } catch (SyncConflictException conflict) {
                if (attempt == 2) throw conflict;
            }
        }
        throw new IOException("Extension inventory sync did not complete");
    }

    // ---------- 写（条件写入） ----------

    /**
     * 把给定快照写入仓库，带 sha 前置条件。
     *
     * @param expectedStateSha 期望的当前 blob sha；null 表示"要求文件不存在"
     * @return 新 sha
     * @throws SyncConflictException sha 不匹配（有人抢先改了）
     */
    public String writeState(byte[] backup, long nextCursor, String expectedStateSha) throws IOException {
        if (nextCursor < 1 || backup.length > MAX_BYTES) throw new IOException("Invalid snapshot size or cursor");
        requirePrivateRepository();
        int format = GitHubSnapshotDelta.CHECKPOINT;
        byte[] encoded = gzip(backup);
        if (previousState != null && previousState.stateSha().equals(expectedStateSha)
                && previousState.cursor() == nextCursor - 1 && previousDepth < GitHubSnapshotDelta.MAX_DEPTH) {
            byte[] delta = gzip(GitHubSnapshotDelta.create(expectedStateSha, previousState.backup(), backup));
            if (delta.length < encoded.length) {
                format = GitHubSnapshotDelta.DELTA;
                encoded = delta;
            }
        }
        ByteArrayOutputStream contents = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(contents)) {
            output.writeInt(format);
            output.writeLong(nextCursor);
            output.write(encoded);
        }
        return putContent(STATE_PATH, contents.toByteArray(), "Update manga sync snapshot", expectedStateSha);
    }

    private record Content(byte[] bytes, String sha) {}

    private void requirePrivateRepository() throws IOException {
        HttpURLConnection connection = open("GET", repositoryUrl());
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("GitHub repository access -> HTTP " + status);
            try (InputStream input = connection.getInputStream()) {
                if (!"true".equals(extractJsonString(readAll(input), "private"))) {
                    throw new IllegalArgumentException("GitHub sync requires a private repository");
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private Content getContent(String path) throws IOException {
        HttpURLConnection c = open("GET", contentUrl(path));
        c.setRequestProperty("Accept", "application/vnd.github.object+json");
        try {
            int status = c.getResponseCode();
            if (status == 404) return null;
            if (status != 200) throw new IOException("GitHub GET " + path + " -> HTTP " + status);
            String body;
            try (InputStream input = c.getInputStream()) {
                body = readAll(input);
            }
            String sha = extractJsonString(body, "sha");
            String contentB64 = extractJsonString(body, "content");
            if ("none".equals(extractJsonString(body, "encoding"))) {
                if (sha == null || !sha.matches("[a-f0-9]{40}")) {
                    throw new IOException("GitHub response is missing a valid blob sha");
                }
                return new Content(getBlob(sha), sha);
            }
            if (contentB64 == null || contentB64.isEmpty()) {
                throw new IOException("GitHub did not return encoded snapshot contents");
            }
            try {
                return new Content(Base64.getDecoder().decode(contentB64.replaceAll("\\s+", "")), sha);
            } catch (IllegalArgumentException e) {
                throw new IOException("GitHub returned invalid base64 snapshot contents", e);
            }
        } finally {
            c.disconnect();
        }
    }

    private byte[] getBlob(String sha) throws IOException {
        try {
            return fetchBlob(sha, false);
        } catch (IOException metadataError) {
            try {
                return fetchBlob(sha, true);
            } catch (IOException rawError) {
                rawError.addSuppressed(metadataError);
                throw rawError;
            }
        }
    }

    private byte[] fetchBlob(String sha, boolean raw) throws IOException {
        HttpURLConnection connection = open("GET", repositoryUrl() + "/git/blobs/" + sha);
        connection.setRequestProperty("Accept", raw ? "application/vnd.github.raw+json" : "application/vnd.github+json");
        connection.setRequestProperty("Accept-Encoding", raw ? "identity" : "gzip");
        connection.setReadTimeout(60_000);
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("GitHub snapshot blob read -> HTTP " + status);
            try (InputStream input = connection.getInputStream();
                 InputStream body = "gzip".equalsIgnoreCase(connection.getContentEncoding())
                         ? new GZIPInputStream(input) : input) {
                byte[] bytes = raw ? readBytes(body) : decodeBlobResponse(readAll(body));
                if (!gitBlobSha(bytes).equals(sha)) {
                    throw new IOException("GitHub snapshot blob was incomplete or did not match its sha");
                }
                return bytes;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] decodeBlobResponse(String response) throws IOException {
        String content = extractJsonString(response, "content");
        if (!"base64".equals(extractJsonString(response, "encoding")) || content == null) {
            throw new IOException("GitHub snapshot blob did not contain base64 data");
        }
        try {
            return Base64.getDecoder().decode(content.replaceAll("\\s+", ""));
        } catch (IllegalArgumentException e) {
            throw new IOException("GitHub snapshot blob returned invalid base64 data", e);
        }
    }

    private static String gitBlobSha(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            StringBuilder hex = new StringBuilder(40);
            for (byte value : digest.digest(bytes)) {
                hex.append(Character.forDigit((value >>> 4) & 15, 16));
                hex.append(Character.forDigit(value & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is unavailable", e);
        }
    }

    private String putContent(String path, byte[] bytes, String message, String expectedSha) throws IOException {
        String body = "{\"message\":\"" + escapeJson(message) + "\","
                + "\"content\":\"" + Base64.getEncoder().encodeToString(bytes) + "\","
                + "\"branch\":\"" + escapeJson(branch) + "\""
                + (expectedSha == null ? "" : ",\"sha\":\"" + escapeJson(expectedSha) + "\"")
                + "}";

        HttpURLConnection c = open("PUT", contentUrl(path));
        try {
            c.setDoOutput(true);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(payload.length);
            try (java.io.OutputStream output = c.getOutputStream()) {
                output.write(payload);
            }

            int status = c.getResponseCode();
            // 409 = sha 不匹配（并发）；422 = 缺 sha 或校验失败
            if (status == 409 || status == 412) {
                throw new SyncConflictException("GitHub CAS conflict on " + path + " (HTTP " + status + ")");
            }
            if (status == 422) {
                // 422 在 GitHub 上通常意味着"文件已存在但没给 sha"，同样按冲突处理
                throw new SyncConflictException("GitHub rejected write on " + path + " (HTTP 422; sha precondition)");
            }
            if (status != 200 && status != 201) {
                throw new IOException("GitHub PUT " + path + " -> HTTP " + status);
            }
            String resp = readAll(c.getInputStream());
            return extractJsonString(resp, "sha");
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String method, String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(TIMEOUT_MILLIS);
        c.setReadTimeout(TIMEOUT_MILLIS);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        c.setRequestProperty("User-Agent", "tachiyomi-sync/" + deviceId);
        return c;
    }

    private String repositoryUrl() {
        return apiRoot + "/repos/" + owner + "/" + repo;
    }

    private String contentUrl(String path) {
        return repositoryUrl() + "/contents/" + path
                + "?ref=" + urlEncode(branch);
    }

    // ---------- 工具 ----------

    private static String readAll(InputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) != -1; ) {
            if (n > MAX_BYTES - out.size()) throw new IOException("response too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * 极简 JSON 取值 —— 只用 kotlinx/org.json 已有的太绕，这里只取顶层字符串字段。
     * 限制：只处理 "key":"value" 与 "key": 123 两种形状，够用于 GitHub 响应。
     */
    static String extractJsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return null;
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) return null;
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        if (p >= json.length()) return null;
        if (json.charAt(p) == '"') {
            StringBuilder sb = new StringBuilder();
            p++;
            while (p < json.length() && json.charAt(p) != '"') {
                char ch = json.charAt(p);
                if (ch == '\\' && p + 1 < json.length()) {
                    ch = switch (json.charAt(++p)) {
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        default -> json.charAt(p);
                    };
                }
                sb.append(ch);
                p++;
            }
            return sb.toString();
        }
        // 数字/布尔
        int start = p;
        while (p < json.length() && ",}] \n\r\t".indexOf(json.charAt(p)) < 0) p++;
        return json.substring(start, p);
    }

    static long parseCursor(String metaJson) {
        String v = extractJsonString(metaJson, "cursor");
        if (v == null) return 0L;
        try { return Math.max(0L, Long.parseLong(v.trim())); } catch (NumberFormatException e) { return 0L; }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String urlEncode(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) { gz.write(data); }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPInputStream gz = new GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
            byte[] buf = new byte[8192];
            for (int n; (n = gz.read(buf)) != -1; ) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    private static String requireHeader(String v) {
        if (v == null || v.isEmpty() || v.chars().anyMatch(ch -> ch < 33 || ch > 126)) {
            throw new IllegalArgumentException("invalid device identifier");
        }
        return v;
    }
}
