package io.github.palkane.cepackoptimizer;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Moves every non-vanilla namespace under a path prefix and records the client-side ID changes. */
public final class NamespaceMerger {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Pattern IMPORT = Pattern.compile(
            "(#(?:moj_import|include)\\s+[<\"])([a-z0-9_.-]+:[a-z0-9/._-]+)([>\"])");
    private static final Set<String> LITERAL_FIELDS = Set.of(
            "type", "property", "component", "text", "translate", "description", "subtitle");

    public record Result(int files, int moved, int rewritten, Set<String> namespacesBefore,
                         Set<String> namespacesAfter, Map<String, Map<String, String>> runtimeIds) {}
    private record Asset(String layer, String namespace, String path) {}

    private static Asset asset(String path, Set<String> layers) {
        for (String layer : layers) {
            String prefix = layer + "assets/";
            if (!path.startsWith(prefix)) continue;
            String rest = path.substring(prefix.length());
            int slash = rest.indexOf('/');
            if (slash < 1) return null;
            String namespace = rest.substring(0, slash);
            if (!namespace.matches("[a-z0-9_.-]+"))
                throw new IllegalArgumentException("Invalid namespace: " + namespace);
            return new Asset(layer, namespace, rest.substring(slash + 1));
        }
        return null;
    }

    private static final Pattern TRIM_LAYER = Pattern.compile("trims/entity/[^/]+/");
    private static final List<String> REGISTRY_DIRECTORIES = List.of(
            "painting/", "entity/banner/", "entity/shield/", "entity/decorated_pot/", "trims/models/armor/",
            "effect/", "gui/sprites/hud/locator_bar_dot/");

    /**
     * Directory that clients prepend to an ID (paintings, banner/shield and pot patterns, armor trims,
     * post-effect textures, waypoint icons). The namespace is inserted after it so {@code minecraft:<ns>/<id>} resolves.
     */
    static String registryDirectory(String path) {
        for (String directory : REGISTRY_DIRECTORIES) if (path.startsWith(directory)) return directory;
        var trim = TRIM_LAYER.matcher(path);
        return trim.lookingAt() ? trim.group() : null;
    }

    /** Path below the type directory after the namespace moves into the target namespace. */
    static String movedPath(String namespace, String path) {
        String directory = registryDirectory(path);
        return directory == null ? namespace + "/" + path
                : directory + namespace + "/" + path.substring(directory.length());
    }

    private static String remapId(String value, Set<String> namespaces, String targetNamespace, Set<String> kept) {
        if (!ID.matcher(value).matches() || kept.contains(value)) return value;
        int colon = value.indexOf(':');
        String namespace = value.substring(0, colon);
        if (namespace.equals("minecraft") || !namespaces.contains(namespace)) return value;
        return targetNamespace + ":" + movedPath(namespace, value.substring(colon + 1));
    }

    private static JsonElement rewrite(JsonElement value, String field, Set<String> namespaces, String targetNamespace,
                                       Set<String> kept) {
        if (value.isJsonObject()) {
            JsonObject result = new JsonObject();
            for (var entry : value.getAsJsonObject().entrySet())
                result.add(entry.getKey(), rewrite(entry.getValue(), entry.getKey(), namespaces, targetNamespace, kept));
            return result;
        }
        if (value.isJsonArray()) {
            JsonArray result = new JsonArray();
            for (JsonElement child : value.getAsJsonArray()) result.add(rewrite(child, field, namespaces, targetNamespace, kept));
            return result;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && !LITERAL_FIELDS.contains(field))
            return new JsonPrimitive(remapId(value.getAsString(), namespaces, targetNamespace, kept));
        return value.deepCopy();
    }

    private static String destination(Asset asset, String targetNamespace) {
        String base = asset.layer + "assets/";
        if (asset.namespace.equals("minecraft")) return base + "minecraft/" + asset.path;
        String target = base + targetNamespace + "/";
        if (asset.path.startsWith("textures/entity/equipment/")) {
            String rest = asset.path.substring("textures/entity/equipment/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) return target + "textures/entity/equipment/"
                    + rest.substring(0, slash + 1) + asset.namespace + "/" + rest.substring(slash + 1);
        }
        if (asset.path.equals("sounds.json")) return target + "sounds.json";
        if (asset.path.startsWith("lang/")) return target + asset.path;
        if (asset.path.startsWith("shaders/include/"))
            return target + "shaders/include/" + asset.namespace + "/"
                    + asset.path.substring("shaders/include/".length());
        int slash = asset.path.indexOf('/');
        if (slash < 0) return target + asset.namespace + "/" + asset.path;
        return target + asset.path.substring(0, slash + 1)
                + movedPath(asset.namespace, asset.path.substring(slash + 1));
    }

    private static void mergeJson(Map<String, byte[]> plan, String target, JsonObject value) {
        JsonObject combined = plan.containsKey(target)
                ? JsonParser.parseString(new String(plan.get(target), StandardCharsets.UTF_8)).getAsJsonObject()
                : new JsonObject();
        for (var entry : value.entrySet()) {
            if (combined.has(entry.getKey()) && !combined.get(entry.getKey()).equals(entry.getValue()))
                throw new IllegalArgumentException("Conflicting merged JSON: " + target + "/" + entry.getKey());
            combined.add(entry.getKey(), entry.getValue());
        }
        plan.put(target, JSON.toJson(combined).getBytes(StandardCharsets.UTF_8));
    }

    private static void runtime(Map<String, Map<String, String>> mappings,
                                String type, String oldId, String newId) {
        if (oldId.equals(newId)) return;
        String previous = mappings.computeIfAbsent(type, ignored -> new TreeMap<>()).put(oldId, newId);
        if (previous != null && !previous.equals(newId))
            throw new IllegalArgumentException("Inconsistent runtime ID: " + oldId);
    }

    /** Kept file paths (relative to the pack root) and the resource IDs that must not be remapped. */
    record Kept(Set<String> files, Set<String> ids) {
        static final Kept NONE = new Kept(Set.of(), Set.of());
        Set<String> namespaces() {
            Set<String> result = new TreeSet<>();
            for (String file : files) {
                int start = file.startsWith("assets/") ? 0 : file.indexOf("/assets/") + 1;
                result.add(file.substring(start).split("/", 3)[1]);
            }
            return result;
        }
    }

    static List<PathMatcher> keepMatchers(List<String> globs) {
        return globs.stream().map(glob -> {
            if (glob == null || glob.isBlank() || !glob.startsWith("assets/"))
                throw new IllegalArgumentException("keep-namespace entries must be globs starting with assets/: " + glob);
            return FileSystems.getDefault().getPathMatcher("glob:" + glob);
        }).toList();
    }

    /** Type-agnostic resource ID of a file: {@code ns:<path below the type directory>} without extension. */
    private static String resourceId(Asset asset) {
        int slash = asset.path.indexOf('/');
        if (slash <= 0) return null;
        String path = asset.path.substring(slash + 1);
        if (path.endsWith(".mcmeta")) path = path.substring(0, path.length() - 7);
        for (String extension : List.of(".json", ".png", ".ogg"))
            if (path.endsWith(extension)) return asset.namespace + ":" + path.substring(0, path.length() - extension.length());
        return asset.namespace + ":" + path;
    }

    private static Set<String> layers(Path root, JsonObject metadata) throws IOException {
        Set<String> layers = new LinkedHashSet<>();
        layers.add("");
        if (metadata.has("overlays")) {
            for (JsonElement entry : metadata.getAsJsonObject("overlays").getAsJsonArray("entries")) {
                String layer = entry.getAsJsonObject().get("directory").getAsString();
                if (!layer.matches("[a-zA-Z0-9_.-]+") || layer.equals(".") || layer.equals(".."))
                    throw new IllegalArgumentException("Invalid overlay directory: " + layer);
                layers.add(layer + "/");
            }
        }
        // Preserve inactive resource layers without adding them to pack.mcmeta.
        try (var children = Files.list(root)) {
            for (Path child : children.toList())
                if (Files.isDirectory(child.resolve("assets")))
                    layers.add(child.getFileName().toString() + "/");
        }
        return layers;
    }

    /** Files matching the globs, plus every same-ID file and every event of a kept sounds.json. */
    static Kept kept(Path root, List<PathMatcher> matchers) throws IOException {
        if (matchers.isEmpty()) return Kept.NONE;
        JsonObject metadata = JsonParser.parseString(Files.readString(root.resolve("pack.mcmeta"))).getAsJsonObject();
        Set<String> layers = layers(root, metadata);
        Map<String, Asset> assets = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(path).toString().replace('\\', '/');
                Asset asset = asset(relative, layers);
                if (asset != null && !asset.namespace.equals("minecraft")) assets.put(relative, asset);
            }
        }
        Set<String> files = new TreeSet<>(), ids = new HashSet<>();
        for (var entry : assets.entrySet()) {
            Asset asset = entry.getValue();
            Path local = Path.of("assets", asset.namespace, asset.path);
            if (matchers.stream().noneMatch(matcher -> matcher.matches(local))) continue;
            files.add(entry.getKey());
            String id = resourceId(asset);
            if (id != null) ids.add(id);
            if (asset.path.equals("sounds.json")) {
                JsonElement sounds = JsonParser.parseString(Files.readString(root.resolve(entry.getKey())));
                if (sounds.isJsonObject())
                    for (String event : sounds.getAsJsonObject().keySet()) ids.add(asset.namespace + ":" + event);
            }
        }
        // A reference cannot tell a texture from a same-named model, so keep every file behind a kept ID.
        for (var entry : assets.entrySet())
            if (ids.contains(resourceId(entry.getValue()))) files.add(entry.getKey());
        return files.isEmpty() ? Kept.NONE : new Kept(Set.copyOf(files), Set.copyOf(ids));
    }

    public static Result optimize(Path root, String targetNamespace) throws IOException {
        return optimize(root, targetNamespace, Kept.NONE);
    }

    static Result optimize(Path root, String targetNamespace, Kept kept) throws IOException {
        if (!Set.of("minecraft", "custom").contains(targetNamespace))
            throw new IllegalArgumentException("Unsupported target namespace");
        Path metadataFile = root.resolve("pack.mcmeta");
        JsonObject metadata = JsonParser.parseString(Files.readString(metadataFile)).getAsJsonObject();
        if (metadata.has("filter"))
            throw new IllegalArgumentException("Resource filters need explicit migration; candidate refused");
        Set<String> layers = layers(root, metadata);
        Map<String, byte[]> source = new TreeMap<>();
        Set<String> namespaces = new TreeSet<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted().toList()) {
                if (Files.isSymbolicLink(path)) throw new IllegalArgumentException("Symlink in pack: " + path);
                if (!Files.isRegularFile(path)) continue;
                String relative = root.relativize(path).toString().replace('\\', '/');
                source.put(relative, Files.readAllBytes(path));
                Asset asset = asset(relative, layers);
                if (asset != null) namespaces.add(asset.namespace);
            }
        }
        Set<String> keptNamespaces = kept.namespaces();
        if (namespaces.stream().allMatch(n -> n.equals("minecraft") || n.equals(targetNamespace)))
            return new Result(source.size(), 0, 0, namespaces, namespaces, Map.of());
        Map<String, byte[]> plan = new TreeMap<>();
        Map<String, Map<String, String>> runtime = new TreeMap<>();
        int moved = 0, rewritten = 0;
        for (var entry : source.entrySet()) {
            String path = entry.getKey();
            byte[] bytes = entry.getValue();
            Asset asset = asset(path, layers);
            if (asset == null) {
                if (path.contains("/assets/") || path.startsWith("assets/"))
                    throw new IllegalArgumentException("Undeclared asset layer: " + path);
                plan.put(path, bytes);
                continue;
            }
            boolean keep = kept.files().contains(path);
            String target = keep ? path : destination(asset, targetNamespace);
            if (!path.equals(target)) moved++;
            if (path.endsWith(".json") || path.endsWith(".mcmeta")) {
                JsonElement original = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
                if (asset.path.startsWith("atlases/") && original.isJsonObject()) {
                    JsonArray sources = original.getAsJsonObject().getAsJsonArray("sources");
                    if (sources != null) for (JsonElement value : sources) {
                        JsonObject atlasSource = value.getAsJsonObject();
                        if (atlasSource.has("sprite")) {
                            String sprite = atlasSource.get("sprite").getAsString();
                            runtime(runtime, "sprites", sprite, remapId(sprite, namespaces, targetNamespace, kept.ids()));
                        } else if (atlasSource.has("resource") && atlasSource.get("type").getAsString()
                                .replace("minecraft:", "").equals("single")) {
                            String sprite = atlasSource.get("resource").getAsString();
                            runtime(runtime, "sprites", sprite, remapId(sprite, namespaces, targetNamespace, kept.ids()));
                        }
                        if (atlasSource.has("regions")) for (JsonElement region : atlasSource.getAsJsonArray("regions")) {
                            String sprite = region.getAsJsonObject().get("sprite").getAsString();
                            runtime(runtime, "sprites", sprite, remapId(sprite, namespaces, targetNamespace, kept.ids()));
                        }
                    }
                }
                // Translation values are display text; an "ns:path"-shaped sentence is not a resource ID.
                JsonElement updated = asset.path.startsWith("lang/") ? original
                        : rewrite(original, "", namespaces, targetNamespace, kept.ids());
                if (!original.equals(updated)) {
                    bytes = JSON.toJson(updated).getBytes(StandardCharsets.UTF_8);
                    rewritten++;
                }
                if (asset.path.equals("sounds.json") && !keep) {
                    JsonObject sounds = new JsonObject();
                    for (var sound : updated.getAsJsonObject().entrySet()) {
                        String key = asset.namespace.equals("minecraft") ? sound.getKey()
                                : movedPath(asset.namespace, sound.getKey());
                        if (targetNamespace.equals("minecraft") && plan.containsKey(target)
                                && JsonParser.parseString(new String(plan.get(target), StandardCharsets.UTF_8))
                                .getAsJsonObject().has(key))
                            throw new IllegalArgumentException("Sound event collision: " + target + "/" + key);
                        sounds.add(key, sound.getValue());
                        runtime(runtime, "sound", asset.namespace + ":" + sound.getKey(),
                                (asset.namespace.equals("minecraft") ? "minecraft" : targetNamespace) + ":" + key);
                    }
                    mergeJson(plan, target, sounds);
                    continue;
                }
                if (asset.path.startsWith("lang/") && !keep) {
                    mergeJson(plan, target, updated.getAsJsonObject());
                    continue;
                }
            } else if (path.endsWith(".glsl") || path.endsWith(".vsh") || path.endsWith(".fsh")) {
                String original = new String(bytes, StandardCharsets.UTF_8);
                String updated = IMPORT.matcher(original).replaceAll(match ->
                        match.group(1) + remapId(match.group(2), namespaces, targetNamespace, kept.ids()) + match.group(3));
                if (!original.equals(updated)) {
                    bytes = updated.getBytes(StandardCharsets.UTF_8);
                    rewritten++;
                }
            }
            if (plan.putIfAbsent(target, bytes) != null)
                throw new IllegalArgumentException("Resource collision: " + target);
            int slash = asset.path.indexOf('/');
            if (slash > 0 && !asset.namespace.equals("minecraft") && !keep) {
                String type = asset.path.substring(0, slash);
                String idPath = asset.path.substring(slash + 1);
                if (idPath.endsWith(".json")) idPath = idPath.substring(0, idPath.length() - 5);
                else if (type.equals("textures") && idPath.endsWith(".png"))
                    idPath = idPath.substring(0, idPath.length() - 4);
                runtime(runtime, type, asset.namespace + ":" + idPath,
                        targetNamespace + ":" + movedPath(asset.namespace, idPath));
                String directory = registryDirectory(idPath);
                // Registry entries name these textures relative to the fixed directory.
                if (directory != null && type.equals("textures") && path.endsWith(".png")) {
                    String assetId = idPath.substring(directory.length());
                    runtime(runtime, "registry_assets", asset.namespace + ":" + assetId,
                            targetNamespace + ":" + asset.namespace + "/" + assetId);
                }
            }
        }
        // Finish all parsing/collision checks before mutating the isolated staging tree.
        for (var entry : plan.entrySet()) {
            Path target = root.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.write(target, entry.getValue());
        }
        for (String path : source.keySet()) if (!plan.containsKey(path)) Files.delete(root.resolve(path));
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (path.equals(root) || !Files.isDirectory(path)) continue;
                try (var children = Files.list(path)) {
                    if (children.findAny().isEmpty()) Files.delete(path);
                }
            }
        }
        Set<String> after = new TreeSet<>();
        for (String path : plan.keySet()) {
            Asset asset = asset(path, layers);
            if (asset != null) after.add(asset.namespace);
        }
        if (!after.stream().allMatch(n -> n.equals("minecraft") || n.equals(targetNamespace)
                || keptNamespaces.contains(n)))
            throw new AssertionError("Candidate still has old namespaces");
        return new Result(plan.size(), moved, rewritten, namespaces, after, runtime);
    }
}
