package io.github.palkane.cepackoptimizer;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Published resource map and the atlas migration that must run before CE protection. */
public final class StrictNamespacePack {
    public record Result(NamespaceMerger.Result merge, int directorySprites, String sourceSha1,
                         String outputSha1) {}

    private record Texture(String layer, String namespace, String path) {}
    private record Source(String source, String prefix, int minFormat, int maxFormat) {
        boolean applies(int format) { return format >= minFormat && format <= maxFormat; }
    }

    /** Resource-pack format that moved {@code item/} from the blocks atlas into the items atlas (1.21.11). */
    static final int ITEMS_ATLAS_FORMAT = 75;
    private static final int ANY = Integer.MAX_VALUE;
    private static final String TOOLTIP = "tooltip/";

    /**
     * Directory sources that vanilla 1.20.1-26.3 clients define themselves. A merged namespace leaves
     * these directories, so the migrated copy needs its own source even when the pack has no atlas file.
     */
    private static final Map<String, List<Source>> VANILLA_DIRECTORIES = Map.ofEntries(
            Map.entry("blocks", List.of(new Source("block", "block/", 0, ANY),
                    new Source("entity/conduit", "entity/conduit/", 0, ANY),
                    new Source("item", "item/", 0, ITEMS_ATLAS_FORMAT - 1))),
            Map.entry("items", List.of(new Source("item", "item/", ITEMS_ATLAS_FORMAT, ANY))),
            Map.entry("gui", List.of(new Source("gui/sprites", "", 18, ANY),
                    new Source("mob_effect", "mob_effect/", 56, ANY))),
            Map.entry("mob_effects", List.of(new Source("mob_effect", "", 0, 55))),
            Map.entry("particles", List.of(new Source("particle", "", 0, ANY))),
            Map.entry("paintings", List.of(new Source("painting", "", 0, ANY))),
            Map.entry("map_decorations", List.of(new Source("map/decorations", "", 32, ANY))),
            Map.entry("celestials", List.of(new Source("environment/celestial", "", ITEMS_ATLAS_FORMAT, ANY))),
            Map.entry("banner_patterns", List.of(new Source("entity/banner", "entity/banner/", 0, ANY))),
            Map.entry("shield_patterns", List.of(new Source("entity/shield", "entity/shield/", 0, ANY))),
            Map.entry("beds", List.of(new Source("entity/bed", "entity/bed/", 0, 84))),
            Map.entry("chests", List.of(new Source("entity/chest", "entity/chest/", 0, ANY))),
            Map.entry("decorated_pot", List.of(new Source("entity/decorated_pot", "entity/decorated_pot/", 0, ANY))),
            Map.entry("shulker_boxes", List.of(new Source("entity/shulker", "entity/shulker/", 0, ANY))),
            Map.entry("signs", List.of(new Source("entity/signs", "entity/signs/", 0, 84))));

    /** Highest resource-pack major format declared by pack.mcmeta; unknown means newest. */
    static int targetFormat(JsonObject metadata) {
        if (!metadata.has("pack") || !metadata.get("pack").isJsonObject()) return ANY;
        JsonObject pack = metadata.getAsJsonObject("pack");
        int result = -1;
        for (String key : List.of("pack_format", "max_format", "supported_formats"))
            if (pack.has(key)) result = Math.max(result, highestFormat(pack.get(key)));
        return result < 0 ? ANY : result;
    }

    private static int highestFormat(JsonElement value) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) return value.getAsInt();
        if (value.isJsonArray() && !value.getAsJsonArray().isEmpty()) {
            JsonArray array = value.getAsJsonArray();
            // [major, minor] for max_format, [min, max] for supported_formats; both read correctly as below.
            return array.size() == 2 && array.get(1).getAsInt() < array.get(0).getAsInt()
                    ? array.get(0).getAsInt() : array.get(array.size() - 1).getAsInt();
        }
        if (value.isJsonObject() && value.getAsJsonObject().has("max_inclusive"))
            return value.getAsJsonObject().get("max_inclusive").getAsInt();
        return -1;
    }

    private static Set<String> declaredLayers(JsonObject metadata) {
        Set<String> layers = new HashSet<>();
        if (metadata.has("overlays") && metadata.getAsJsonObject("overlays").has("entries"))
            for (JsonElement entry : metadata.getAsJsonObject("overlays").getAsJsonArray("entries"))
                layers.add(entry.getAsJsonObject().get("directory").getAsString() + "/");
        return layers;
    }

    /** Directory sources are paths, not resource IDs. Add a prefixed source for every migrated namespace. */
    static int rewriteDirectories(Path root, Map<String, String> prefixSprites) throws IOException {
        return rewriteDirectories(root, prefixSprites, new TreeMap<>());
    }

    static int rewriteDirectories(Path root, Map<String, String> prefixSprites,
                                  Map<String, String> tooltipStyles) throws IOException {
        return rewriteDirectories(root, prefixSprites, tooltipStyles, Set.of());
    }

    /** Textures in {@code kept} stay in their namespace, where vanilla directory sources still find them. */
    static int rewriteDirectories(Path root, Map<String, String> prefixSprites,
                                  Map<String, String> tooltipStyles, Set<String> kept) throws IOException {
        JsonObject metadata = Files.exists(root.resolve("pack.mcmeta"))
                ? JsonParser.parseString(Files.readString(root.resolve("pack.mcmeta"))).getAsJsonObject()
                : new JsonObject();
        int format = targetFormat(metadata);
        Set<String> declared = declaredLayers(metadata);
        List<Path> files;
        try (var paths = Files.walk(root)) { files = paths.filter(Files::isRegularFile).toList(); }
        List<Texture> textures = new ArrayList<>();
        Map<String, JsonObject> atlases = new TreeMap<>();
        for (Path file : files) {
            String name = root.relativize(file).toString().replace('\\', '/');
            int assets = name.startsWith("assets/") ? 0 : name.indexOf("/assets/") + 1;
            if (assets < 0 || !name.substring(assets).startsWith("assets/")) continue;
            String[] parts = name.substring(assets).split("/", 4);
            if (parts.length == 4 && parts[2].equals("atlases") && name.endsWith(".json")) {
                JsonElement atlas = JsonParser.parseString(Files.readString(file));
                if (atlas.isJsonObject() && atlas.getAsJsonObject().has("sources"))
                    atlases.put(name, atlas.getAsJsonObject());
                continue;
            }
            if (parts.length != 4 || parts[1].equals("minecraft") || kept.contains(name)
                    || !parts[2].equals("textures") || !parts[3].endsWith(".png")) continue;
            textures.add(new Texture(name.substring(0, assets), parts[1], parts[3]));
        }
        // Registry-directory textures stay listable by vanilla sources even without an atlas file in the pack.
        for (var vanilla : VANILLA_DIRECTORIES.values())
            for (Source source : vanilla) {
                if (!source.applies(format)) continue;
                String directory = source.source() + "/";
                for (Texture texture : textures) {
                    if (!texture.path().startsWith(directory)
                            || NamespaceMerger.registryDirectory(texture.path()) == null) continue;
                    String moved = NamespaceMerger.movedPath(texture.namespace(), texture.path());
                    String rest = texture.path().substring(directory.length(), texture.path().length() - 4);
                    prefixSprites.put(texture.namespace() + ":" + source.prefix() + rest, "minecraft:" + source.prefix()
                            + moved.substring(directory.length(), moved.length() - 4));
                }
            }
        Set<String> created = new HashSet<>();
        for (var vanilla : VANILLA_DIRECTORIES.entrySet()) {
            String path = "assets/minecraft/atlases/" + vanilla.getKey() + ".json";
            if (atlases.containsKey(path)) continue;
            boolean used = vanilla.getValue().stream().filter(source -> source.applies(format)).anyMatch(source ->
                    textures.stream().anyMatch(texture -> visible(texture, "", declared)
                            && NamespaceMerger.registryDirectory(texture.path()) == null
                            && texture.path().startsWith(source.source() + "/")));
            if (!used) continue;
            JsonObject atlas = new JsonObject();
            atlas.add("sources", new JsonArray());
            atlases.put(path, atlas);
            created.add(path);
        }
        int added = 0;
        for (var file : atlases.entrySet()) {
            String relative = file.getKey();
            String atlasLayer = relative.substring(0, relative.indexOf("assets/"));
            JsonObject atlas = file.getValue();
            JsonArray sources = atlas.getAsJsonArray("sources"), expanded = new JsonArray();
            JsonArray inputs = new JsonArray();
            boolean vanillaAtlas = relative.startsWith(atlasLayer + "assets/minecraft/atlases/");
            String atlasName = relative.substring(relative.lastIndexOf('/') + 1, relative.length() - 5);
            // This source lives in the vanilla pack, not in the CE atlas JSON.
            if (relative.endsWith("assets/minecraft/atlases/items.json")
                    && sources.asList().stream().map(JsonElement::getAsJsonObject).noneMatch(e ->
                    e.has("source") && e.get("source").getAsString().equals("item"))) {
                JsonObject implicit = new JsonObject();
                implicit.addProperty("type", "directory");
                implicit.addProperty("source", "item");
                implicit.addProperty("prefix", "item/");
                inputs.add(implicit);
            }
            inputs.addAll(sources.deepCopy());
            List<JsonObject> directories = new ArrayList<>();
            for (JsonElement value : inputs) {
                JsonObject entry = value.getAsJsonObject();
                String type = entry.has("type") ? entry.get("type").getAsString() : "";
                if (type.equals("directory") || type.equals("minecraft:directory")) directories.add(entry);
            }
            List<JsonObject> implicitDirectories = new ArrayList<>();
            if (vanillaAtlas) for (Source source : VANILLA_DIRECTORIES.getOrDefault(atlasName, List.of())) {
                if (!source.applies(format)) continue;
                boolean present = directories.stream().anyMatch(entry -> normalized(entry).equals(source.source() + "/")
                        && entry.get("prefix").getAsString().equals(source.prefix()));
                if (present) continue;
                JsonObject implicit = new JsonObject();
                implicit.addProperty("type", "directory");
                implicit.addProperty("source", source.source());
                implicit.addProperty("prefix", source.prefix());
                implicitDirectories.add(implicit);
            }
            Set<String> emitted = new HashSet<>();
            for (JsonElement value : inputs) {
                expanded.add(value);
                JsonObject entry = value.getAsJsonObject();
                if (directories.contains(entry))
                    added += expand(entry, atlasLayer, declared, textures, prefixSprites, tooltipStyles, emitted, expanded);
            }
            for (JsonObject implicit : implicitDirectories)
                added += expand(implicit, atlasLayer, declared, textures, prefixSprites, tooltipStyles, emitted, expanded);
            // MaterialBaker prefers the item atlas even for world block geometry.
            // CE's item previews can register vanilla block sprites there too.
            if (relative.endsWith("assets/minecraft/atlases/items.json")) {
                JsonObject filter = new JsonObject(), pattern = new JsonObject();
                filter.addProperty("type", "filter");
                pattern.addProperty("namespace", "^minecraft$");
                pattern.addProperty("path", "^block/.*");
                filter.add("pattern", pattern);
                expanded.add(filter);
            }
            if (!expanded.equals(sources) || (created.contains(relative) && !expanded.isEmpty())) {
                if (created.contains(relative) && expanded.isEmpty()) continue;
                atlas.add("sources", expanded);
                Path target = root.resolve(relative);
                Files.createDirectories(target.getParent());
                Files.writeString(target, new Gson().toJson(atlas), StandardCharsets.UTF_8);
            }
        }
        return added;
    }

    private static String normalized(JsonObject directory) {
        return directory.get("source").getAsString().replaceFirst("/+$", "") + "/";
    }

    /** Base-layer atlases see base and declared overlay textures; overlay atlases see base and their own layer. */
    private static boolean visible(Texture texture, String atlasLayer, Set<String> declared) {
        if (texture.layer().isEmpty() || texture.layer().equals(atlasLayer)) return true;
        return atlasLayer.isEmpty() && declared.contains(texture.layer());
    }

    private static int expand(JsonObject entry, String atlasLayer, Set<String> declared, List<Texture> textures,
                              Map<String, String> prefixSprites, Map<String, String> tooltipStyles,
                              Set<String> emitted, JsonArray expanded) {
        String prefix = entry.get("prefix").getAsString();
        String source = normalized(entry);
        boolean gui = source.equals("gui/sprites/") && prefix.isEmpty();
        int added = 0;
        for (Texture texture : textures) {
            if (!visible(texture, atlasLayer, declared) || !texture.path().startsWith(source)) continue;
            String rest = texture.path().substring(source.length(), texture.path().length() - 4);
            String sprite = texture.namespace() + ":" + prefix + rest;
            if (NamespaceMerger.registryDirectory(texture.path()) != null) {
                // Moved below the same directory inside minecraft, so this source already lists it.
                String moved = NamespaceMerger.movedPath(texture.namespace(), texture.path());
                if (moved.startsWith(source)) {
                    prefixSprites.put(sprite, "minecraft:" + prefix
                            + moved.substring(source.length(), moved.length() - 4));
                    added++;
                }
                continue;
            }
            prefixSprites.put(sprite, "minecraft:" + sprite.replace(':', '/'));
            add(expanded, emitted, texture.namespace() + "/" + source.substring(0, source.length() - 1),
                    texture.namespace() + "/" + prefix);
            // Clients derive tooltip_style sprites as <ns>:tooltip/<path>_background|_frame.
            if (gui && rest.startsWith(TOOLTIP)) {
                String style = rest.substring(TOOLTIP.length());
                for (String suffix : List.of("_background", "_frame")) {
                    if (!style.endsWith(suffix)) continue;
                    String id = style.substring(0, style.length() - suffix.length());
                    tooltipStyles.put(texture.namespace() + ":" + id, "minecraft:" + texture.namespace() + "/" + id);
                    add(expanded, emitted, texture.namespace() + "/" + source + "tooltip",
                            TOOLTIP + texture.namespace() + "/");
                }
            }
            added++;
        }
        return added;
    }

    private static void add(JsonArray expanded, Set<String> emitted, String source, String prefix) {
        if (!emitted.add(source + "\n" + prefix)) return;
        JsonObject directory = new JsonObject();
        directory.addProperty("type", "directory");
        directory.addProperty("source", source);
        directory.addProperty("prefix", prefix);
        expanded.add(directory);
    }
}
