package eu.kanade.tachiyomi.data.sync.github;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

public record GitHubExtensionInventory(List<String> repositories, List<String> packages,
                                       List<String> excludedPackages) {
    private static final String LEGACY = "mihon-extension-inventory-v1";
    private static final String CURRENT = "mihon-extension-inventory-v2";

    public GitHubExtensionInventory(List<String> repositories, List<String> packages) {
        this(repositories, packages, List.of());
    }
    public GitHubExtensionInventory {
        repositories = repositories.stream().filter(GitHubExtensionInventory::publicRepositoryUrl)
                .distinct().sorted().collect(Collectors.toList());
        excludedPackages = validPackages(excludedPackages);
        var exclusions = new TreeSet<>(excludedPackages);
        packages = validPackages(packages).stream().filter(name -> !exclusions.contains(name)).collect(Collectors.toList());
    }

    private static List<String> validPackages(List<String> packages) {
        return packages.stream()
                .filter(name -> !name.equals("eu.kanade.tachiyomi.source.local"))
                .filter(name -> name.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+"))
                .distinct().sorted().collect(Collectors.toList());
    }

    public GitHubExtensionInventory setExcluded(List<String> names, boolean excluded) {
        List<String> valid = validPackages(names);
        var exclusions = new TreeSet<>(excludedPackages);
        if (excluded) {
            exclusions.addAll(valid);
        } else {
            exclusions.removeAll(valid);
        }
        return new GitHubExtensionInventory(
                repositories, excluded ? packages : union(packages, valid), new ArrayList<>(exclusions));
    }


    static GitHubExtensionInventory empty() {
        return new GitHubExtensionInventory(List.of(), List.of());
    }

    public GitHubExtensionInventory merge(GitHubExtensionInventory other) {
        return new GitHubExtensionInventory(
                union(repositories, other.repositories), union(packages, other.packages),
                union(excludedPackages, other.excludedPackages));
    }

    private static List<String> union(Collection<String> first, Collection<String> second) {
        TreeSet<String> values = new TreeSet<>(first);
        values.addAll(second);
        return new ArrayList<>(values);
    }

    public byte[] encode() {
        StringBuilder content = new StringBuilder(excludedPackages.isEmpty() ? LEGACY : CURRENT).append('\n');
        for (String url : repositories) content.append("repo\t").append(url).append('\n');
        for (String name : packages) content.append("package\t").append(name).append('\n');
        for (String name : excludedPackages) content.append("exclude\t").append(name).append('\n');
        return content.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static GitHubExtensionInventory decode(byte[] bytes) throws IOException {
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n");
        if (lines.length == 0 || !(lines[0].equals(LEGACY) || lines[0].equals(CURRENT))) {
            throw new IOException("Unsupported GitHub extension inventory format");
        }
        List<String> repositories = new ArrayList<>();
        List<String> packages = new ArrayList<>();
        List<String> exclusions = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].startsWith("repo\t")) repositories.add(lines[i].substring(5));
            if (lines[i].startsWith("package\t")) packages.add(lines[i].substring(8));
            if (lines[i].startsWith("exclude\t")) exclusions.add(lines[i].substring(8));
        }
        return new GitHubExtensionInventory(repositories, packages, exclusions);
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
