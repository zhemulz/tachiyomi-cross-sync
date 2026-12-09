package eu.kanade.tachiyomi.data.sync.github;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

public record GitHubExtensionInventory(List<String> repositories, List<String> packages) {
    public GitHubExtensionInventory {
        repositories = repositories.stream().filter(GitHubExtensionInventory::publicRepositoryUrl)
                .distinct().sorted().collect(Collectors.toList());
        packages = packages.stream().filter(name -> name.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+"))
                .distinct().sorted().collect(Collectors.toList());
    }

    static GitHubExtensionInventory empty() {
        return new GitHubExtensionInventory(List.of(), List.of());
    }

    public GitHubExtensionInventory merge(GitHubExtensionInventory other) {
        return new GitHubExtensionInventory(union(repositories, other.repositories), union(packages, other.packages));
    }

    private static List<String> union(Collection<String> first, Collection<String> second) {
        TreeSet<String> values = new TreeSet<>(first);
        values.addAll(second);
        return new ArrayList<>(values);
    }

    public byte[] encode() {
        StringBuilder content = new StringBuilder("mihon-extension-inventory-v1\n");
        for (String url : repositories) content.append("repo\t").append(url).append('\n');
        for (String name : packages) content.append("package\t").append(name).append('\n');
        return content.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static GitHubExtensionInventory decode(byte[] bytes) throws IOException {
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n");
        if (lines.length == 0 || !lines[0].equals("mihon-extension-inventory-v1")) {
            throw new IOException("Unsupported GitHub extension inventory format");
        }
        List<String> repositories = new ArrayList<>();
        List<String> packages = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].startsWith("repo\t")) repositories.add(lines[i].substring(5));
            if (lines[i].startsWith("package\t")) packages.add(lines[i].substring(8));
        }
        return new GitHubExtensionInventory(repositories, packages);
    }

    private static boolean publicRepositoryUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }
}
