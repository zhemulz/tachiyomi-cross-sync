package eu.kanade.tachiyomi.data.sync.github;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A bounded delta against the previous committed Git blob. */
final class GitHubSnapshotDelta {
    static final int CHECKPOINT = 0x4d485332;
    static final int DELTA = 0x4d484432;
    static final int MAX_DEPTH = 4;
    private static final int SHA_LENGTH = 40;

    record Patch(String parentSha, int prefix, int suffix, byte[] middle) {
        byte[] apply(byte[] parent, int limit) throws IOException {
            if (prefix < 0 || suffix < 0 || (long) prefix + suffix > parent.length
                    || (long) prefix + suffix + middle.length > limit) {
                throw new IOException("Invalid GitHub snapshot delta ranges");
            }
            byte[] result = Arrays.copyOf(parent, prefix + middle.length + suffix);
            System.arraycopy(middle, 0, result, prefix, middle.length);
            System.arraycopy(parent, parent.length - suffix, result, prefix + middle.length, suffix);
            return result;
        }
    }

    static byte[] create(String sha, byte[] before, byte[] after) throws IOException {
        if (!validSha(sha)) throw new IOException("Invalid GitHub delta parent");
        int shared = Math.min(before.length, after.length);
        int prefix = 0;
        while (prefix < shared && before[prefix] == after[prefix]) prefix++;
        int suffix = 0;
        while (suffix < shared - prefix
                && before[before.length - suffix - 1] == after[after.length - suffix - 1]) suffix++;
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(encoded)) {
            output.write(sha.getBytes(StandardCharsets.US_ASCII));
            output.writeInt(prefix);
            output.writeInt(suffix);
            output.write(after, prefix, after.length - prefix - suffix);
        }
        return encoded.toByteArray();
    }

    static Patch decode(byte[] bytes) throws IOException {
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            byte[] sha = new byte[SHA_LENGTH];
            input.readFully(sha);
            String parent = new String(sha, StandardCharsets.US_ASCII);
            if (!validSha(parent)) throw new IOException("Invalid GitHub delta parent");
            int prefix = input.readInt();
            int suffix = input.readInt();
            byte[] middle = new byte[input.available()];
            input.readFully(middle);
            return new Patch(parent, prefix, suffix, middle);
        }
    }

    static boolean validSha(String sha) {
        return sha != null && sha.matches("[0-9a-f]{40}");
    }
}
