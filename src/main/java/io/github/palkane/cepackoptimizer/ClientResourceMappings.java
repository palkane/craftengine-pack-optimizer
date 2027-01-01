package io.github.palkane.cepackoptimizer;

import com.google.gson.*;
import com.github.retrooper.packetevents.protocol.nbt.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only presentation fields are translated. Text, commands, gameplay IDs and custom data stay intact. */
public final class ClientResourceMappings {
    private final Map<String, Map<String, String>> mappings;
    private final ClientResourceMappings inverse;
    private static final Pattern JSON_STRING = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"");
    private static final Set<String> OPAQUE = Set.of("minecraft:custom_data", "custom_data", "click_event",
            "clickEvent", "action", "command", "custom_click_action");
    private record TextEdit(int start, int end, String value) {}

    public ClientResourceMappings(Map<String, Map<String, String>> mappings) {
        this.mappings = freeze(mappings);
        Map<String, Map<String, String>> reverse = new HashMap<>();
        this.mappings.forEach((type, values) -> {
            Map<String, String> ids = new HashMap<>();
            values.forEach((from, to) -> {
                String previous = ids.put(to, from);
                if (previous != null && !previous.equals(from))
                    throw new IllegalArgumentException("Ambiguous reverse resource mapping: " + type + "/" + to);
                if (!from.equals(to) && values.containsKey(to))
                    throw new IllegalArgumentException("Resource mapping is not idempotent: " + type + "/" + to);
            });
            reverse.put(type, ids);
        });
        inverse = new ClientResourceMappings(freeze(reverse), this);
    }

    private ClientResourceMappings(Map<String, Map<String, String>> values, ClientResourceMappings inverse) {
        this.mappings = values;
        this.inverse = inverse;
    }

    private static Map<String, Map<String, String>> freeze(Map<String, Map<String, String>> values) {
        Map<String, Map<String, String>> result = new HashMap<>();
        values.forEach((type, ids) -> result.put(type, Map.copyOf(ids)));
        return Map.copyOf(result);
    }

    public ClientResourceMappings inverse() { return inverse; }

    /** Translation-only view without reverse validation, for combining several inverse maps. */
    static ClientResourceMappings lookup(Map<String, Map<String, String>> values) {
        return new ClientResourceMappings(freeze(values), null);
    }

    Map<String, Map<String, String>> values() { return mappings; }

    public String id(String type, String value) {
        String target = mappings.getOrDefault(type, Map.of()).get(value);
        // 1.21.2-1.21.3 item_model IDs resolve models, before the separate items definitions.
        if (target == null && type.equals("items"))
            target = mappings.getOrDefault("models", Map.of()).get(value);
        return target == null ? value : target;
    }

    /** Texture IDs, plus the {@code textures/<path>.png} file form used before 1.21.5. */
    String textureFile(String value) {
        int path = value.indexOf(':') + 1;
        if (!value.startsWith("textures/", path) || !value.endsWith(".png")) return id("textures", value);
        String before = value.substring(0, path) + value.substring(path + "textures/".length(), value.length() - 4);
        String after = id("textures", before);
        if (after.equals(before)) return value;
        int target = after.indexOf(':') + 1;
        return after.substring(0, target) + "textures/" + after.substring(target) + ".png";
    }

    public NBT rewrite(NBT source) {
        return rewrite(source, "");
    }

    NBTCompound rewriteLegacyItem(NBTCompound source) {
        if (mappings.getOrDefault("font", Map.of()).isEmpty()) return source;
        NBTCompound result = source.copy();
        if (result.getTags().get("display") instanceof NBTCompound display) {
            if (display.getTags().get("Name") instanceof NBTString name)
                display.setTag("Name", new NBTString(rewriteLegacyText(name.getValue())));
            if (display.getTags().get("Lore") instanceof NBTList<?> lore) {
                NBTList<NBTString> lines = NBTList.createStringList();
                for (NBT value : lore.getTags()) {
                    if (!(value instanceof NBTString text)) return source;
                    lines.addTag(new NBTString(rewriteLegacyText(text.getValue())));
                }
                display.setTag("Lore", lines);
            }
        }
        // Written books before 1.20.5 store each page as text JSON; filtered pages are keyed by index.
        if (result.getTags().get("pages") instanceof NBTList<?> pages) {
            NBTList<NBTString> lines = NBTList.createStringList();
            for (NBT value : pages.getTags()) {
                if (!(value instanceof NBTString text)) return source;
                lines.addTag(new NBTString(rewriteLegacyText(text.getValue())));
            }
            result.setTag("pages", lines);
        }
        if (result.getTags().get("filtered_pages") instanceof NBTCompound filtered)
            for (var page : new ArrayList<>(filtered.getTags().entrySet()))
                if (page.getValue() instanceof NBTString text)
                    filtered.setTag(page.getKey(), new NBTString(rewriteLegacyText(text.getValue())));
        rewriteLegacyContents(result, "Items");
        rewriteLegacyContents(result, "ChargedProjectiles");
        if (result.getTags().get("BlockEntityTag") instanceof NBTCompound block)
            rewriteLegacyContents(block, "Items");
        return result.equals(source) ? source : result;
    }

    /** Registries whose asset_id is resolved below a fixed texture directory (see NamespaceMerger.registryDirectory). */
    private static final Set<String> DIRECTORY_ASSETS = Set.of(
            "painting_variant", "banner_pattern", "decorated_pot_pattern", "trim_pattern");

    /**
     * One synchronized registry entry. Text components are handled like any other text; asset IDs,
     * mob variant textures and every sound field are mapped by the registry they belong to. Entry
     * names are registry keys, not resources, and are never passed here.
     */
    NBT rewriteRegistryEntry(String registry, NBT data) {
        if (data == null) return null;
        String name = registry.startsWith("minecraft:") ? registry.substring("minecraft:".length()) : registry;
        return registryValue(rewrite(data, ""), name, null, true);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private NBT registryValue(NBT source, String registry, String mode, boolean top) {
        if (source instanceof NBTString string) {
            if (mode == null) return source;
            String updated = id(mode, string.getValue());
            return updated.equals(string.getValue()) ? source : new NBTString(updated);
        }
        if (source instanceof NBTCompound compound) {
            Map<String, NBT> changes = null;
            for (var entry : compound.getTags().entrySet()) {
                String key = entry.getKey();
                if (opaque(key)) continue;
                NBT after = registryValue(entry.getValue(), registry, registryMode(registry, key, mode, top), false);
                if (after != entry.getValue()) {
                    if (changes == null) changes = new HashMap<>();
                    changes.put(key, after);
                }
            }
            if (changes == null) return source;
            NBTCompound result = new NBTCompound();
            for (var entry : compound.getTags().entrySet())
                result.setTag(entry.getKey(), changes.getOrDefault(entry.getKey(), entry.getValue()));
            return result;
        }
        if (source instanceof NBTList<?> list) {
            List<NBT> children = null;
            List<? extends NBT> tags = list.getTags();
            for (int index = 0; index < tags.size(); index++) {
                NBT child = tags.get(index), after = registryValue(child, registry, mode, top);
                if (after != child && children == null) children = new ArrayList<>(tags.subList(0, index));
                if (children != null) children.add(after);
            }
            if (children == null) return source;
            NBTList result = new NBTList(list.getTagsType());
            for (NBT child : children) result.addTag(child);
            return result;
        }
        return source;
    }

    private static String registryMode(String registry, String key, String inherited, boolean top) {
        if (key.contains("sound")) return "sound";
        if (top && (key.equals("asset_id") || key.equals("baby_asset_id")))
            return DIRECTORY_ASSETS.contains(registry) ? "registry_assets"
                    : registry.endsWith("_variant") ? "textures" : inherited;
        // wolf_variant: assets/baby_assets {wild,tame,angry} (1.21.5+) or *_texture fields (1.20.5-1.21.4).
        if (top && registry.equals("wolf_variant")
                && (key.equals("assets") || key.equals("baby_assets") || key.endsWith("_texture")))
            return "textures";
        return inherited;
    }

    /** 1.20.1 join codec and 1.20.2-1.20.4 registry data: {registry: {type, value: [{name, id, element}]}}. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    NBTCompound rewriteRegistryCodec(NBTCompound codec) {
        Map<String, NBT> registries = null;
        for (var registry : codec.getTags().entrySet()) {
            if (!(registry.getValue() instanceof NBTCompound holder)
                    || !(holder.getTagOrNull("value") instanceof NBTList<?> entries)) continue;
            List<NBT> updated = null;
            List<? extends NBT> tags = entries.getTags();
            for (int index = 0; index < tags.size(); index++) {
                NBT entry = tags.get(index), after = entry;
                if (entry instanceof NBTCompound compound && compound.getTagOrNull("element") != null) {
                    NBT element = compound.getTagOrNull("element");
                    NBT mapped = rewriteRegistryEntry(registry.getKey(), element);
                    if (mapped != element) {
                        NBTCompound copy = new NBTCompound();
                        for (var field : compound.getTags().entrySet())
                            copy.setTag(field.getKey(), field.getKey().equals("element") ? mapped : field.getValue());
                        after = copy;
                    }
                }
                if (after != entry && updated == null) updated = new ArrayList<>(tags.subList(0, index));
                if (updated != null) updated.add(after);
            }
            if (updated == null) continue;
            NBTList list = new NBTList(entries.getTagsType());
            for (NBT entry : updated) list.addTag(entry);
            NBTCompound copy = new NBTCompound();
            for (var field : holder.getTags().entrySet())
                copy.setTag(field.getKey(), field.getKey().equals("value") ? list : field.getValue());
            if (registries == null) registries = new HashMap<>();
            registries.put(registry.getKey(), copy);
        }
        if (registries == null) return codec;
        NBTCompound result = new NBTCompound();
        for (var registry : codec.getTags().entrySet())
            result.setTag(registry.getKey(), registries.getOrDefault(registry.getKey(), registry.getValue()));
        return result;
    }

    private static final Set<String> LEGACY_TEXT = Set.of("messages", "filtered_messages", "CustomName",
            "custom_name", "Text1", "Text2", "Text3", "Text4");

    /**
     * Block entity data: component NBT (1.21.5+) is handled like any other text; earlier versions store
     * sign lines and custom names as JSON strings, and items keep their legacy {@code tag} compound.
     */
    NBTCompound rewriteBlockEntity(NBTCompound source) {
        NBT modern = rewrite(source, "");
        return (NBTCompound)legacyBlockEntity(modern, "");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private NBT legacyBlockEntity(NBT source, String key) {
        if (source instanceof NBTString string && LEGACY_TEXT.contains(key)) {
            String updated = rewriteLegacyText(string.getValue());
            return updated.equals(string.getValue()) ? source : new NBTString(updated);
        }
        if (source instanceof NBTCompound compound) {
            if (key.equals("tag") && !mappings.getOrDefault("font", Map.of()).isEmpty()) {
                NBTCompound item = rewriteLegacyItem(compound);
                if (item != compound) return item;
            }
            Map<String, NBT> changes = null;
            for (var entry : compound.getTags().entrySet()) {
                if (opaque(entry.getKey())) continue;
                NBT after = legacyBlockEntity(entry.getValue(), entry.getKey());
                if (after != entry.getValue()) {
                    if (changes == null) changes = new HashMap<>();
                    changes.put(entry.getKey(), after);
                }
            }
            if (changes == null) return source;
            NBTCompound result = new NBTCompound();
            for (var entry : compound.getTags().entrySet())
                result.setTag(entry.getKey(), changes.getOrDefault(entry.getKey(), entry.getValue()));
            return result;
        }
        if (source instanceof NBTList<?> list) {
            List<NBT> children = null;
            List<? extends NBT> tags = list.getTags();
            for (int index = 0; index < tags.size(); index++) {
                NBT child = tags.get(index), after = legacyBlockEntity(child, key);
                if (after != child && children == null) children = new ArrayList<>(tags.subList(0, index));
                if (children != null) children.add(after);
            }
            if (children == null) return source;
            NBTList result = new NBTList(list.getTagsType());
            for (NBT child : children) result.addTag(child);
            return result;
        }
        return source;
    }

    private void rewriteLegacyContents(NBTCompound tag, String key) {
        if (!(tag.getTags().get(key) instanceof NBTList<?> contents)) return;
        for (NBT child : contents.getTags()) {
            if (child instanceof NBTCompound item && item.getTags().get("tag") instanceof NBTCompound data)
                item.setTag("tag", rewriteLegacyItem(data));
        }
    }

    private String rewriteLegacyText(String source) {
        try {
            JsonElement parsed = JsonParser.parseString(source);
            Matcher strings = JSON_STRING.matcher(source);
            List<TextEdit> edits = new ArrayList<>();
            legacyTextEdits(parsed, "", true, strings, edits);
            if (edits.isEmpty() || strings.find()) return source;
            StringBuilder result = new StringBuilder(source.length());
            int start = 0;
            for (TextEdit edit : edits) {
                result.append(source, start, edit.start).append(edit.value);
                start = edit.end;
            }
            return result.append(source, start, source.length()).toString();
        } catch (JsonParseException | IllegalArgumentException e) {
            return source;
        }
    }

    private void legacyTextEdits(JsonElement source, String field, boolean allowed,
                                 Matcher strings, List<TextEdit> edits) {
        if (source.isJsonArray()) {
            for (JsonElement value : source.getAsJsonArray()) legacyTextEdits(value, field, allowed, strings, edits);
        } else if (source.isJsonObject()) {
            for (var entry : source.getAsJsonObject().entrySet()) {
                nextJsonString(strings, entry.getKey());
                legacyTextEdits(entry.getValue(), entry.getKey(), allowed && !opaque(entry.getKey()), strings, edits);
            }
        } else if (source.isJsonPrimitive() && source.getAsJsonPrimitive().isString()) {
            String value = source.getAsString();
            nextJsonString(strings, value);
            String target = allowed && field.equals("font") ? id("font", value) : value;
            if (!value.equals(target))
                edits.add(new TextEdit(strings.start(), strings.end(), new JsonPrimitive(target).toString()));
        }
    }

    private static void nextJsonString(Matcher strings, String expected) {
        if (!strings.find() || !JsonParser.parseString(strings.group()).getAsString().equals(expected))
            throw new IllegalArgumentException("Ambiguous legacy text JSON");
    }

    private static boolean opaque(String key) {
        return OPAQUE.contains(key);
    }

    private static String context(String field, String key) {
        return field.equals("font") && key.equals("id") ? "font"
                : field.contains("sound") && key.equals("sound_id") ? "sound"
                : (field.equals("minecraft:equippable") || field.equals("equippable")) && key.equals("asset_id")
                ? "equipment" : key;
    }

    private String translate(String field, String value) {
        return switch (field) {
            case "font" -> id("font", value);
            case "minecraft:item_model" -> id("items", value);
            case "equipment" -> id("equipment", value);
            case "sprite" -> id("sprites", value);
            case "camera_overlay", "minecraft:camera_overlay" -> id("textures", value);
            case "tooltip_style", "minecraft:tooltip_style" -> id("tooltip_styles", value);
            case "atlas" -> id("atlases", value);
            default -> field.contains("sound") ? id("sound", value) : value;
        };
    }

    public net.momirealms.craftengine.libraries.nbt.Tag rewriteNative(
            net.momirealms.craftengine.libraries.nbt.Tag source) {
        return rewriteNative(source, "");
    }

    /** Returns {@code source} itself when nothing is mapped; changed trees share untouched children. */
    private net.momirealms.craftengine.libraries.nbt.Tag rewriteNative(
            net.momirealms.craftengine.libraries.nbt.Tag source, String field) {
        if (source instanceof net.momirealms.craftengine.libraries.nbt.CompoundTag compound) {
            Map<String, net.momirealms.craftengine.libraries.nbt.Tag> changes = null;
            for (var entry : compound.entrySet()) {
                if (opaque(entry.getKey())) continue;
                var after = rewriteNative(entry.getValue(), context(field, entry.getKey()));
                if (after != entry.getValue()) {
                    if (changes == null) changes = new HashMap<>();
                    changes.put(entry.getKey(), after);
                }
            }
            if (changes == null) return source;
            var result = new net.momirealms.craftengine.libraries.nbt.CompoundTag();
            for (var entry : compound.entrySet())
                result.put(entry.getKey(), changes.getOrDefault(entry.getKey(), entry.getValue()));
            return result;
        }
        if (source instanceof net.momirealms.craftengine.libraries.nbt.ListTag list) {
            List<net.momirealms.craftengine.libraries.nbt.Tag> children = null;
            int index = 0;
            for (var child : list) {
                var after = rewriteNative(child, field);
                if (after != child && children == null) {
                    children = new ArrayList<>(list.size());
                    for (int i = 0; i < index; i++) children.add(list.get(i));
                }
                if (children != null) children.add(after);
                index++;
            }
            if (children == null) return source;
            var result = new net.momirealms.craftengine.libraries.nbt.ListTag();
            for (var child : children) result.add(child);
            return result;
        }
        if (source instanceof net.momirealms.craftengine.libraries.nbt.StringTag string) {
            String updated = translate(field, string.value());
            return updated.equals(string.value()) ? source : new net.momirealms.craftengine.libraries.nbt.StringTag(updated);
        }
        return source;
    }

    /** Returns {@code source} itself when nothing is mapped; changed trees share untouched children. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private NBT rewrite(NBT source, String field) {
        if (source instanceof NBTCompound compound) {
            Map<String, NBT> changes = null;
            for (var entry : compound.getTags().entrySet()) {
                String key = entry.getKey();
                if (opaque(key)) continue;
                NBT after = rewrite(entry.getValue(), context(field, key));
                if (after != entry.getValue()) {
                    if (changes == null) changes = new HashMap<>();
                    changes.put(key, after);
                }
            }
            if (changes == null) return source;
            NBTCompound result = new NBTCompound();
            for (var entry : compound.getTags().entrySet())
                result.setTag(entry.getKey(), changes.getOrDefault(entry.getKey(), entry.getValue()));
            return result;
        }
        if (source instanceof NBTList<?> list) {
            List<NBT> children = null;
            List<? extends NBT> tags = list.getTags();
            for (int index = 0; index < tags.size(); index++) {
                NBT child = tags.get(index), after = rewrite(child, field);
                if (after != child && children == null) children = new ArrayList<>(tags.subList(0, index));
                if (children != null) children.add(after);
            }
            if (children == null) return source;
            NBTList result = new NBTList(list.getTagsType());
            for (NBT child : children) result.addTag(child);
            return result;
        }
        if (source instanceof NBTString string) {
            String value = string.getValue();
            String updated = translate(field, value);
            return updated.equals(value) ? source : new NBTString(updated);
        }
        return source;
    }
}
