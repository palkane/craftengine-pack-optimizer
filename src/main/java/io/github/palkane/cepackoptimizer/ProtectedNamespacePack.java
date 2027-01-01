package io.github.palkane.cepackoptimizer;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Changes the generated tree before CE writes its final, protected archive. */
final class ProtectedNamespacePack {
    record Prepared(NamespaceMerger.Result merge, int directorySprites, Set<String> keptNamespaces) {}

    static Prepared prepare(Path root) throws IOException {
        return prepare(root, List.of());
    }

    static Prepared prepare(Path root, List<PathMatcher> keep) throws IOException {
        var kept = NamespaceMerger.kept(root, keep);
        Map<String, String> spriteIds = new TreeMap<>(), tooltipStyles = new TreeMap<>();
        int sprites = StrictNamespacePack.rewriteDirectories(root, spriteIds, tooltipStyles, kept.files());
        var merge = NamespaceMerger.optimize(root, "minecraft", kept);
        Set<String> allowed = new TreeSet<>(kept.namespaces());
        allowed.add("minecraft");
        if (!merge.namespacesAfter().contains("minecraft") || !allowed.containsAll(merge.namespacesAfter()))
            throw new IOException("Prepared pack must contain only minecraft and kept namespaces: "
                    + merge.namespacesAfter());
        Map<String, Map<String, String>> mappings = new TreeMap<>(merge.runtimeIds());
        var allSprites = new TreeMap<>(mappings.getOrDefault("sprites", Map.of()));
        allSprites.putAll(spriteIds);
        mappings.put("sprites", Map.copyOf(allSprites));
        if (!tooltipStyles.isEmpty()) mappings.put("tooltip_styles", Map.copyOf(tooltipStyles));
        merge = new NamespaceMerger.Result(merge.files(), merge.moved(), merge.rewritten(),
                merge.namespacesBefore(), merge.namespacesAfter(), Map.copyOf(mappings));
        Set<String> keptNamespaces = new TreeSet<>(merge.namespacesAfter());
        keptNamespaces.remove("minecraft");
        return new Prepared(merge, sprites, Set.copyOf(keptNamespaces));
    }

    static StrictNamespacePack.Result seal(Path protectedZip, Prepared prepared) throws Exception {
        String hash = Hashes.sha1(protectedZip);
        var result = new StrictNamespacePack.Result(prepared.merge(), prepared.directorySprites(), hash, hash);
        StrictNamespaceHost.validateContents(protectedZip, result);
        return result;
    }

    static void requirePrefixed(StrictNamespacePack.Result result) throws IOException {
        if (!result.merge().namespacesAfter().contains("minecraft"))
            throw new IOException("Run the protected-prefix workflow before publishing");
    }

    static void saveBinding(Path binding, StrictNamespacePack.Result result) throws IOException {
        Files.createDirectories(binding.toAbsolutePath().getParent());
        Path temporary = Files.createTempFile(binding.toAbsolutePath().getParent(), "binding-", ".tmp");
        try {
            Files.writeString(temporary, new Gson().toJson(result));
            Files.move(temporary, binding, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
