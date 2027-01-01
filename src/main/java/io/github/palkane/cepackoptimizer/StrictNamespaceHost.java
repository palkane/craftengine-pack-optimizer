package io.github.palkane.cepackoptimizer;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import net.momirealms.craftengine.core.pack.host.*;
import net.momirealms.craftengine.core.plugin.network.NetWorkUser;

/** One content-addressed ZIP and its matching client resource map are published together. */
final class StrictNamespaceHost implements ResourcePackHost {
    private static final Gson JSON = new Gson();
    /** Resource kinds whose file names CE protection keeps. */
    private static final List<String> INDEXED_KINDS = List.of("items", "font", "equipment");
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{40}\\.zip");
    /** Objects kept besides the published and staged ones, so a peer server can finish reading them. */
    private static final int SPARE_OBJECTS = 1;
    record Published(String file, StrictNamespacePack.Result result) {}
    private record Cached<T>(Object key, FileTime modified, long size, T value) {}
    private final Path state;
    private final ResourcePackHost original;
    private final ResourcePackHostType<?> type;
    private final Consumer<Map<String, Map<String, String>>> installer;
    private String installed;
    private Cached<Published> currentCache;
    private Cached<StrictNamespacePack.Result> bindingCache;

    Path protectedBindingPath() { return state.resolve("protected-binding.json"); }
    private Path currentPath() { return state.resolve("current.json"); }
    private Path object(String sha1) { return state.resolve("objects").resolve(sha1 + ".zip"); }

    StrictNamespaceHost(Path state, ResourcePackHost original, ResourcePackHostType<?> type,
                        Consumer<Map<String, Map<String, String>>> installer) {
        this.state = state;
        this.original = Objects.requireNonNull(original);
        this.type = type;
        this.installer = installer;
    }

    static void validate(Path source, StrictNamespacePack.Result result) throws Exception {
        if (!result.outputSha1().equals(Hashes.sha1(source)))
            throw new IOException("Strict resource map does not match this ZIP");
        validateContents(source, result);
    }

    static void validateContents(Path source, StrictNamespacePack.Result result) throws IOException {
        try (ZipFile zip = new ZipFile(source.toFile())) {
            Set<String> namespaces = new TreeSet<>(), assets = new HashSet<>();
            zip.stream().forEach(e -> {
                if (e.isDirectory() && e.getSize() == 0) return;
                String name = e.getName().replaceFirst("/+$", "");
                int start = name.startsWith("assets/") ? 0 : name.indexOf("/assets/") + 1;
                if (start < 0 || !name.startsWith("assets/", start)) return;
                String asset = name.substring(start);
                assets.add(asset);
                String[] parts = asset.split("/", 3);
                if (parts.length > 1) namespaces.add(parts[1]);
            });
            Set<String> expected = result.merge().namespacesAfter();
            if (!expected.contains("minecraft") || !namespaces.equals(expected))
                throw new IOException("Published namespaces do not match the resource map: " + namespaces);
            for (String kind : INDEXED_KINDS) {
                for (String target : result.merge().runtimeIds().getOrDefault(kind, Map.of()).values()) {
                    if (!assets.contains(assetPath(kind, target)))
                        throw new IOException("Missing strict " + kind + " target: " + target);
                }
            }
        }
    }

    void stage(Path source, StrictNamespacePack.Result result) throws Exception {
        new ClientResourceMappings(result.merge().runtimeIds());
        Files.createDirectories(state.resolve("objects"));
        Path target = object(result.outputSha1());
        Path temporary = Files.createTempFile(target.getParent(), "object-", ".tmp");
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        ProtectedNamespacePack.saveBinding(protectedBindingPath(), result);
        pruneObjects();
    }

    @Override public CompletableFuture<Void> upload(Path source) {
        if (!original.canUpload())
            return CompletableFuture.failedFuture(new IllegalStateException("This CE host requires manual upload"));
        return CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(state.resolve("objects"));
                try (var channel = java.nio.channels.FileChannel.open(state.resolve("upload.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.tryLock()) {
                    if (lock == null) throw new IOException("Another strict publication is running");
                    var result = binding();
                    if (result == null || !result.outputSha1().equals(Hashes.sha1(source))) {
                        if (result != null && containsMergedAssets(source, result))
                            throw new IOException("This ZIP was changed after protected_prefix_zip; upload that step's output as is");
                        original.upload(source).join();
                        withdraw();
                        return;
                    }
                    ProtectedNamespacePack.requirePrefixed(result);
                    new ClientResourceMappings(result.merge().runtimeIds());
                    var publication = new Published(result.outputSha1() + ".zip", result);
                    Path snapshot = state.resolve("objects").resolve(publication.file);
                    validate(snapshot, result);
                    original.upload(snapshot).join();
                    publish(publication);
                    pruneObjects();
                }
            } catch (Exception e) {
                throw new IllegalStateException("CE pack upload/publication failed; previous mappings retained", e);
            }
        });
    }

    private synchronized void publish(Published publication) throws IOException {
        Path temporary = Files.createTempFile(state, "publication-", ".tmp");
        try {
            Files.writeString(temporary, JSON.toJson(publication));
            Files.move(temporary, currentPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
        currentCache = cache(currentPath(), publication);
        install(publication);
    }

    /** An ordinary CE pack replaced the merged one, so its original IDs must reach clients again. */
    private synchronized void withdraw() throws IOException {
        Files.deleteIfExists(currentPath());
        currentCache = null;
        uninstall();
    }

    private synchronized void uninstall() {
        if (installed == null) return;
        installer.accept(Map.of());
        installed = null;
    }

    private static boolean containsMergedAssets(Path source, StrictNamespacePack.Result result) throws IOException {
        try (ZipFile zip = new ZipFile(source.toFile())) {
            Set<String> names = new HashSet<>();
            zip.stream().forEach(entry -> names.add(entry.getName().replaceFirst("/+$", "")));
            for (String kind : INDEXED_KINDS)
                for (String target : result.merge().runtimeIds().getOrDefault(kind, Map.of()).values())
                    if (names.contains(assetPath(kind, target))) return true;
            return false;
        }
    }

    private static String assetPath(String kind, String id) {
        return "assets/" + id.replace(":", "/" + kind + "/") + ".json";
    }

    private synchronized void install(Published publication) {
        if (publication.result.outputSha1().equals(installed)) return;
        installer.accept(publication.result.merge().runtimeIds());
        installed = publication.result.outputSha1();
    }

    synchronized void restoreMappings() {
        try {
            var publication = current();
            if (publication == null) return;
            validate(state.resolve("objects").resolve(publication.file), publication.result);
            installer.accept(publication.result.merge().runtimeIds());
            installed = publication.result.outputSha1();
        } catch (Exception e) { throw new IllegalStateException("Cannot restore strict resource mappings", e); }
    }

    @Override public CompletableFuture<List<ResourcePackDownloadData>> requestResourcePackDownloadLink(NetWorkUser user) {
        return original.requestResourcePackDownloadLink(user).thenApply(downloads -> {
            try {
                if (downloads.isEmpty()) return downloads;
                var publication = current();
                if (publication != null && matches(downloads, publication.result)) {
                    install(publication);
                    return downloads;
                }
                // Read-only hosts publish out of band; CE's configured SHA-1 binds their URL to the staged ZIP.
                var staged = original.canUpload() ? null : binding();
                if (staged != null) {
                    if (!matches(downloads, staged))
                        throw new IOException("CE external host SHA-1 does not match the staged protected ZIP");
                    activateStaged(staged);
                    return downloads;
                }
                if (publication != null)
                    throw new IOException("CE host SHA-1 does not match the published resource mappings;"
                            + " run the pack workflow again, or upload the pack this server generated");
                uninstall();
                return downloads;
            } catch (Exception e) { throw new CompletionException(e); }
        });
    }

    private synchronized void activateStaged(StrictNamespacePack.Result result) throws Exception {
        var publication = current();
        if (publication != null && publication.result.outputSha1().equals(result.outputSha1())) {
            install(publication);
            return;
        }
        publication = new Published(result.outputSha1() + ".zip", result);
        ProtectedNamespacePack.requirePrefixed(result);
        validate(state.resolve("objects").resolve(publication.file), result);
        new ClientResourceMappings(result.merge().runtimeIds());
        publish(publication);
        pruneObjects();
    }

    private synchronized Published current() throws IOException {
        currentCache = read(currentPath(), currentCache, Published.class);
        return currentCache == null ? null : currentCache.value;
    }

    private synchronized StrictNamespacePack.Result binding() throws IOException {
        bindingCache = read(protectedBindingPath(), bindingCache, StrictNamespacePack.Result.class);
        return bindingCache == null ? null : bindingCache.value;
    }

    /** Re-parses multi-megabyte state only after another writer replaced the file. */
    private static <T> Cached<T> read(Path file, Cached<T> cached, Class<T> type) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (cached != null && Objects.equals(cached.key, attributes.fileKey())
                && cached.modified.equals(attributes.lastModifiedTime()) && cached.size == attributes.size())
            return cached;
        T value = JSON.fromJson(Files.readString(file), type);
        if (value == null) throw new IOException("Empty publication state: " + file.getFileName());
        return new Cached<>(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size(), value);
    }

    private static <T> Cached<T> cache(Path file, T value) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class);
        return new Cached<>(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size(), value);
    }

    /** Keeps the published and staged ZIPs plus the newest spare; older generations are unreachable. */
    synchronized void pruneObjects() throws IOException {
        Path objects = state.resolve("objects");
        if (!Files.isDirectory(objects)) return;
        Set<String> keep = new HashSet<>();
        var publication = current();
        if (publication != null) keep.add(publication.file);
        var staged = binding();
        if (staged != null) keep.add(staged.outputSha1() + ".zip");
        List<Path> candidates = new ArrayList<>();
        try (var files = Files.list(objects)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (OBJECT.matcher(name).matches() && !keep.contains(name)) candidates.add(file);
            }
        }
        candidates.sort(Comparator.comparing((Path file) -> {
            try {
                return Files.getLastModifiedTime(file);
            } catch (IOException e) {
                return FileTime.fromMillis(0);
            }
        }).reversed());
        for (Path file : candidates.subList(Math.min(SPARE_OBJECTS, candidates.size()), candidates.size()))
            Files.deleteIfExists(file);
    }

    private static boolean matches(List<ResourcePackDownloadData> downloads, StrictNamespacePack.Result result) {
        return downloads.stream().anyMatch(data -> result.outputSha1().equalsIgnoreCase(data.sha1()));
    }
    boolean published() { return Files.exists(currentPath()); }
    @Override public boolean canUpload() { return original.canUpload(); }
    @Override public ResourcePackHostType<?> type() { return type; }
}
