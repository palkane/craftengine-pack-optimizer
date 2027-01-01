package io.github.palkane.cepackoptimizer;

import com.github.retrooper.packetevents.event.*;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.consumables.ConsumeEffect;
import com.github.retrooper.packetevents.protocol.item.consumables.builtin.PlaySoundConsumeEffect;
import com.github.retrooper.packetevents.protocol.nbt.NBT;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.component.*;
import com.github.retrooper.packetevents.protocol.component.builtin.item.*;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.particle.data.ParticleItemStackData;
import com.github.retrooper.packetevents.protocol.recipe.data.*;
import com.github.retrooper.packetevents.protocol.score.*;
import com.github.retrooper.packetevents.protocol.sound.*;
import com.github.retrooper.packetevents.resources.ResourceLocation;
import com.github.retrooper.packetevents.util.adventure.AdventureSerializer;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCreativeInventoryAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.protocol.chat.ChatType;
import com.github.retrooper.packetevents.protocol.chat.message.ChatMessage_v1_19_3;
import com.github.retrooper.packetevents.util.Filterable;
import com.github.retrooper.packetevents.wrapper.configuration.server.WrapperConfigServerRegistryData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChatMessage;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerParticle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;

/** Decodes supported packet presentation fields; never performs byte/string substitutions. */
final class ClientResourceBridge extends PacketListenerAbstract {
    private final Logger logger;
    private volatile ClientResourceMappings mappings = new ClientResourceMappings(Map.of());
    private volatile boolean active;
    private final Map<UUID, ClientResourceMappings> previews = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong mappedPackets = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong failedPackets = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, Constructor<?>> constructors = new HashMap<>();
    private final Map<Class<?>, List<Property>> properties = new ConcurrentHashMap<>();
    private final Set<String> reportedFailures = ConcurrentHashMap.newKeySet();
    private record Property(Method get, Method set) {}
    private static final Method[] SHEARING = shearingMethods();
    private static final String WRAPPERS = "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServer";
    private static final String ADVANCEMENTS = WRAPPERS + "UpdateAdvancements";
    private static final String WAYPOINT = WRAPPERS + "Waypoint";
    private static final Constructor<?> CONFIGURATION_DIALOG = constructor(ShowDialogPacket.Configuration.class);
    private static final Constructor<?> CONFIGURATION_REGISTRY = constructor(WrapperConfigServerRegistryData.class);

    private static Constructor<?> constructor(Class<?> type) {
        try {
            return type.getConstructor(PacketSendEvent.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }
    private static final Set<String> RESOURCE_COMPONENTS = Set.of("minecraft:item_model", "minecraft:custom_name",
            "minecraft:item_name", "minecraft:lore", "minecraft:equippable", "minecraft:camera_overlay",
            "minecraft:container", "minecraft:bundle_contents", "minecraft:charged_projectiles",
            "minecraft:written_book_content", "minecraft:tooltip_style", "minecraft:consumable");

    private static Method[] shearingMethods() {
        try {
            return new Method[]{ItemEquippable.class.getMethod("isCanBeSheared"),
                    ItemEquippable.class.getMethod("setCanBeSheared", boolean.class),
                    ItemEquippable.class.getMethod("getShearingSound"),
                    ItemEquippable.class.getMethod("setShearingSound", Sound.class)};
        } catch (NoSuchMethodException ignored) {
            return new Method[0];
        }
    }

    ClientResourceBridge(Logger logger) {
        super(PacketListenerPriority.HIGHEST);
        this.logger = logger;
        String[][] types = {
                {"SYSTEM_CHAT_MESSAGE", "SystemChatMessage"}, {"ACTION_BAR", "ActionBar"},
                {"SET_TITLE_TEXT", "SetTitleText"}, {"SET_TITLE_SUBTITLE", "SetTitleSubtitle"},
                {"BOSS_BAR", "BossBar"}, {"OPEN_WINDOW", "OpenWindow"},
                {"PLAYER_LIST_HEADER_AND_FOOTER", "PlayerListHeaderAndFooter"},
                {"SCOREBOARD_OBJECTIVE", "ScoreboardObjective"},
                {"ENTITY_METADATA", "EntityMetadata"}, {"ENTITY_EQUIPMENT", "EntityEquipment"},
                {"WINDOW_ITEMS", "WindowItems"}, {"SET_SLOT", "SetSlot"},
                {"SET_CURSOR_ITEM", "SetCursorItem"}, {"SET_PLAYER_INVENTORY", "SetPlayerInventory"},
                {"SOUND_EFFECT", "SoundEffect"}, {"ENTITY_SOUND_EFFECT", "EntitySoundEffect"},
                {"MERCHANT_OFFERS", "MerchantOffers"}, {"TEAMS", "Teams"},
                {"RECIPE_BOOK_ADD", "RecipeBookAdd"}, {"DECLARE_RECIPES", "DeclareRecipes"},
                {"PLAYER_INFO_UPDATE", "PlayerInfoUpdate"}, {"UPDATE_SCORE", "UpdateScore"},
                {"DISGUISED_CHAT", "DisguisedChat"}, {"CHAT_MESSAGE", "ChatMessage"},
                {"BLOCK_ENTITY_DATA", "BlockEntityData"}, {"JOIN_GAME", "JoinGame"},
                {"DEATH_COMBAT_EVENT", "DeathCombatEvent"}, {"CRAFT_RECIPE_RESPONSE", "CraftRecipeResponse"},
                {"PARTICLE", "Particle"}
        };
        try {
            for (String[] type : types)
                constructors.put(type[0], Class.forName(WRAPPERS + type[1]).getConstructor(PacketSendEvent.class));
            constructors.put("CHUNK_DATA", ChunkBlockEntitiesPacket.class.getConstructor(PacketSendEvent.class));
            constructors.put("STOP_SOUND", StopSoundPacket.class.getConstructor(PacketSendEvent.class));
            constructors.put("SHOW_DIALOG", ShowDialogPacket.class.getConstructor(PacketSendEvent.class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Installed PacketEvents cannot provide the required resource adapters", e);
        }
        for (var type : Map.of("UPDATE_ADVANCEMENTS", ADVANCEMENTS, "WAYPOINT", WAYPOINT).entrySet()) {
            try {
                constructors.put(type.getKey(), Class.forName(type.getValue()).getConstructor(PacketSendEvent.class));
            } catch (ReflectiveOperationException ignored) {
                // Added after the minimum supported PacketEvents; these packets then stay untranslated.
            }
        }
    }

    void install(Map<String, Map<String, String>> values) {
        mappings = new ClientResourceMappings(values);
        active = !values.isEmpty();
    }
    void preview(UUID player, Map<String, Map<String, String>> values) {
        previews.put(player, new ClientResourceMappings(values));
    }
    void stopPreview(UUID player) { previews.remove(player); }
    ClientResourceMappings globalMappings() { return active ? mappings : null; }

    /**
     * CE's c2s hook has no player. Client IDs are restored with the global inverse first; IDs that only
     * a preview mapping produced fall back to that preview's inverse. On conflicts the global map wins.
     */
    ClientResourceMappings c2sMappings() {
        ClientResourceMappings global = active ? mappings : null;
        if (previews.isEmpty()) return global == null ? null : global.inverse();
        Map<String, Map<String, String>> combined = new HashMap<>();
        if (global != null)
            global.inverse().values().forEach((type, ids) -> combined.put(type, new HashMap<>(ids)));
        for (ClientResourceMappings preview : previews.values())
            preview.inverse().values().forEach((type, ids) ->
                    ids.forEach((client, server) -> combined.computeIfAbsent(type, ignored -> new HashMap<>())
                            .putIfAbsent(client, server)));
        return ClientResourceMappings.lookup(combined);
    }
    String status() { return "mapped packets=" + mappedPackets.get() + ", failed packets=" + failedPackets.get(); }

    ClientResourceMappings selectMappings(UUID player) {
        if (player == null) return null;
        ClientResourceMappings selected = previews.get(player);
        return selected != null ? selected : active ? mappings : null;
    }

    void failed(String direction, Object type, Exception e) {
        failedPackets.incrementAndGet();
        if (reportedFailures.add(direction + "/" + type))
            logger.log(java.util.logging.Level.WARNING, direction + " resource mapping failed for " + type
                    + "; later failures of this packet type are only counted", e);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!active && previews.isEmpty()) return;
        if (event.getConnectionState() != ConnectionState.PLAY) return;
        ClientResourceMappings selected = selectMappings(event.getUser().getUUID());
        if (selected == null) return;
        try {
            PacketWrapper<?> wrapper = switch (event.getPacketType().toString()) {
                case "CREATIVE_INVENTORY_ACTION" -> new WrapperPlayClientCreativeInventoryAction(event);
                case "CLICK_WINDOW" -> event.getUser().getClientVersion().isOlderThan(
                        com.github.retrooper.packetevents.protocol.player.ClientVersion.V_1_21_5)
                        ? new WrapperPlayClientClickWindow(event) : null;
                default -> null;
            };
            // Modern click packets contain hashes, not item components. CE compares them through
            // NativeItemResourceBridge.s2c; never turn those hashes into fabricated item stacks.
            if (wrapper != null && rewritePacket(wrapper, selected.inverse())) event.markForReEncode(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            event.setCancelled(true);
            failed("Rejected inbound", event.getPacketType(), e);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!active && previews.isEmpty()) return;
        ConnectionState state = event.getConnectionState();
        if (state != ConnectionState.PLAY && state != ConnectionState.CONFIGURATION) return;
        String name = event.getPacketType().toString();
        Constructor<?> constructor = state == ConnectionState.PLAY ? constructors.get(name)
                : name.equals("SHOW_DIALOG") ? CONFIGURATION_DIALOG
                : name.equals("REGISTRY_DATA") ? CONFIGURATION_REGISTRY : null;
        if (constructor == null) return;
        ClientResourceMappings selected = selectMappings(event.getUser().getUUID());
        if (selected == null) return;
        try {
            if (constructor.getDeclaringClass() == ChunkBlockEntitiesPacket.class
                    && !ChunkBlockEntitiesPacket.mayContainResources(event.getByteBuf())) return;
            PacketWrapper<?> wrapper = (PacketWrapper<?>)constructor.newInstance(event);
            if (rewritePacket(wrapper, selected)) {
                event.markForReEncode(true);
                mappedPackets.incrementAndGet();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed("Outbound", event.getPacketType(), e);
        }
    }

    boolean rewritePacket(PacketWrapper<?> wrapper, ClientResourceMappings map) throws ReflectiveOperationException {
        if (wrapper instanceof StopSoundPacket stop) return stop.translate(map);
        if (wrapper instanceof ShowDialogPacket dialog) return dialog.translate(map);
        if (wrapper instanceof ChunkBlockEntitiesPacket chunk) return chunk.translate(map);
        if (wrapper instanceof WrapperConfigServerRegistryData registry) return translateRegistry(registry, map);
        if (wrapper instanceof WrapperPlayServerJoinGame join) {
            NBTCompound codec = join.getDimensionCodec();
            NBTCompound after = codec == null ? null : map.rewriteRegistryCodec(codec);
            if (after == codec) return false;
            join.setDimensionCodec(after);
            return true;
        }
        if (wrapper instanceof WrapperPlayServerBlockEntityData block) {
            NBTCompound before = block.getNBT();
            NBTCompound after = before == null ? null : map.rewriteBlockEntity(before);
            if (after == before) return false;
            block.setNBT(after);
            return true;
        }
        if (wrapper instanceof WrapperPlayServerChatMessage chat) {
            // Only unsigned presentation changes; the signed body, salt and signature stay byte-identical.
            if (!(chat.getMessage() instanceof ChatMessage_v1_19_3 message)) return false;
            boolean changed = false;
            var unsigned = message.getUnsignedChatContent();
            if (unsigned.isPresent()) {
                Component after = (Component)rewrite(unsigned.get(), wrapper, map);
                if (after != unsigned.get()) {
                    message.setUnsignedChatContent(after);
                    changed = true;
                }
            }
            ChatType.Bound bound = message.getChatFormatting();
            Object after = rewrite(bound, wrapper, map);
            if (after != bound) {
                message.setChatFormatting((ChatType.Bound)after);
                changed = true;
            }
            return changed;
        }
        if (wrapper instanceof WrapperPlayServerParticle particle) {
            if (!(particle.getParticle().getData() instanceof ParticleItemStackData data)) return false;
            ItemStack before = data.getItemStack(), after = (ItemStack)rewrite(before, wrapper, map);
            if (after == before) return false;
            data.setItemStack(after);
            return true;
        }
        if (wrapper.getClass().getName().equals(ADVANCEMENTS)) return rewriteAdvancements(wrapper, map);
        if (wrapper.getClass().getName().equals(WAYPOINT)) return rewriteWaypoint(wrapper, map);
        if (wrapper instanceof com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerRecipeBookAdd
                || wrapper instanceof com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDeclareRecipes
                || wrapper instanceof com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCraftRecipeResponse)
            return RecipeResourceBridge.translate(wrapper, item -> (ItemStack)rewrite(item, wrapper, map));
        boolean changed = false;
        if (wrapper instanceof WrapperPlayServerWindowItems inventory && inventory.getCarriedItem().isPresent()) {
            ItemStack before = inventory.getCarriedItem().get();
            ItemStack after = (ItemStack)rewrite(before, wrapper, map);
            if (!before.equals(after)) {
                inventory.setCarriedItem(after);
                changed = true;
            }
        }
        if (wrapper instanceof WrapperPlayServerPlayerInfoUpdate info
                && info.getActions().contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME)) {
            for (var entry : info.getEntries()) {
                Component before = entry.getDisplayName();
                Component after = (Component)rewrite(before, wrapper, map);
                if (before != after) {
                    entry.setDisplayName(after);
                    changed = true;
                }
            }
        }
        if (wrapper instanceof WrapperPlayServerTeams teams && teams.getTeamInfo().isPresent()) {
            var before = teams.getTeamInfo().get();
            Component display = (Component)rewrite(before.getDisplayName(), wrapper, map);
            Component prefix = (Component)rewrite(before.getPrefix(), wrapper, map);
            Component suffix = (Component)rewrite(before.getSuffix(), wrapper, map);
            if (!display.equals(before.getDisplayName()) || !prefix.equals(before.getPrefix())
                    || !suffix.equals(before.getSuffix())) {
                teams.setTeamInfo(new WrapperPlayServerTeams.ScoreBoardTeamInfo(display, prefix, suffix,
                        before.getTagVisibility(), before.getCollisionRule(), before.getColor(), before.getOptionData()));
                changed = true;
            }
        }
        return rewriteProperties(wrapper, wrapper, map) || changed;
    }

    /** Titles, descriptions, icons and tab backgrounds; criteria, parents and progress are never touched. */
    private boolean rewriteAdvancements(PacketWrapper<?> wrapper, ClientResourceMappings map)
            throws ReflectiveOperationException {
        boolean changed = false;
        for (Object holder : (List<?>)call(wrapper, "getAddedAdvancements")) {
            Object display = call(call(holder, "getAdvancement"), "getDisplay");
            if (display == null) continue;
            changed |= rewriteProperties(display, wrapper, map);
            ResourceLocation before = (ResourceLocation)call(display, "getBackground");
            if (before == null) continue;
            ResourceLocation after = new ResourceLocation(map.textureFile(before.toString()));
            if (after.equals(before)) continue;
            display.getClass().getMethod("setBackground", ResourceLocation.class).invoke(display, after);
            changed = true;
        }
        return changed;
    }

    private static boolean rewriteWaypoint(PacketWrapper<?> wrapper, ClientResourceMappings map)
            throws ReflectiveOperationException {
        Object waypoint = call(wrapper, "getWaypoint"), icon = call(waypoint, "getIcon");
        ResourceLocation before = (ResourceLocation)call(icon, "getStyle");
        ResourceLocation after = new ResourceLocation(map.id("waypoint_style", before.toString()));
        if (after.equals(before)) return false;
        Object mapped = icon.getClass().getConstructors()[0].newInstance(after, call(icon, "getColor"));
        wrapper.getClass().getMethod("setWaypoint", waypoint.getClass()).invoke(wrapper,
                waypoint.getClass().getConstructors()[0].newInstance(
                        call(waypoint, "getIdentifier"), mapped, call(waypoint, "getInfo")));
        return true;
    }

    private static Object call(Object target, String getter) throws ReflectiveOperationException {
        return target.getClass().getMethod(getter).invoke(target);
    }

    private boolean rewriteProperties(Object target, PacketWrapper<?> wrapper, ClientResourceMappings map)
            throws ReflectiveOperationException {
        boolean changed = false;
        for (Property property : properties.computeIfAbsent(target.getClass(), ClientResourceBridge::properties)) {
            Object before = property.get.invoke(target);
            Object after = rewrite(before, wrapper, map);
            if (!Objects.equals(before, after)) {
                property.set.invoke(target, after);
                changed = true;
            }
        }
        return changed;
    }

    /** Entry IDs are registry keys and stay unchanged; only resource references inside entry data move. */
    private static boolean translateRegistry(WrapperConfigServerRegistryData registry, ClientResourceMappings map) {
        if (registry.getRegistryKey() != null && registry.getElements() != null) {
            String key = registry.getRegistryKey().toString();
            List<WrapperConfigServerRegistryData.RegistryElement> elements = null;
            List<WrapperConfigServerRegistryData.RegistryElement> source = registry.getElements();
            for (int index = 0; index < source.size(); index++) {
                var element = source.get(index);
                NBT after = map.rewriteRegistryEntry(key, element.getData());
                if (after != element.getData() && elements == null) elements = new ArrayList<>(source.subList(0, index));
                if (elements != null) elements.add(after == element.getData() ? element
                        : new WrapperConfigServerRegistryData.RegistryElement(element.getId(), after));
            }
            if (elements == null) return false;
            registry.setElements(elements);
            return true;
        }
        NBTCompound codec = registry.getRegistryData();
        NBTCompound after = codec == null ? null : map.rewriteRegistryCodec(codec);
        if (after == codec) return false;
        registry.setRegistryData(after);
        return true;
    }

    private static List<Property> properties(Class<?> type) {
        List<Property> result = new ArrayList<>();
        for (Method getter : type.getMethods()) {
            Class<?> returns = getter.getReturnType();
            if (getter.getParameterCount() != 0 || !getter.getName().startsWith("get")
                    || !(Component.class.isAssignableFrom(returns) || returns == ItemStack.class
                    || Sound.class.isAssignableFrom(returns) || returns == ChatType.Bound.class
                    || returns == ScoreFormat.class
                    || List.class.isAssignableFrom(returns) || Map.class.isAssignableFrom(returns)
                    || returns == Optional.class)) continue;
            try {
                Method setter = type.getMethod("set" + getter.getName().substring(3), returns);
                result.add(new Property(getter, setter));
            } catch (NoSuchMethodException ignored) {}
        }
        return List.copyOf(result);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private Object rewrite(Object value, PacketWrapper<?> wrapper, ClientResourceMappings map) {
        if (value instanceof Component component) {
            NBT before = AdventureSerializer.toNbt(component), after = map.rewrite(before);
            return before == after ? value : AdventureSerializer.fromNbt(after);
        }
        if (value instanceof ItemStack item && !item.isEmpty()) {
            ItemStack result = null;
            if (item.getVersion().isOlderThan(
                    com.github.retrooper.packetevents.protocol.player.ClientVersion.V_1_20_5)
                    && item.getNBT() != null) {
                NBTCompound before = item.getNBT(), after = map.rewriteLegacyItem(before);
                if (before.equals(after)) return value;
                result = item.copy();
                result.setNBT(after);
                return result;
            }
            for (var entry : item.getComponents().getPatches().entrySet()) {
                if (entry.getValue().isEmpty()) continue;
                ComponentValue<?> before = new ComponentValue(entry.getKey(), entry.getValue().get());
                ComponentValue<?> after = rewriteComponent(before, wrapper, map);
                if (!before.equals(after)) {
                    if (result == null) result = item.copy();
                    setComponent(result, after);
                }
            }
            return result == null ? value : result;
        }
        if (value instanceof Sound sound) {
            String before = sound.getSoundId().toString(), after = map.id("sound", before);
            return before.equals(after) ? value : new StaticSound(new ResourceLocation(after), sound.getRange());
        }
        if (value instanceof FixedScoreFormat format) {
            Component after = (Component)rewrite(format.getValue(), wrapper, map);
            return after == format.getValue() ? value : ScoreFormat.fixedScore(after);
        }
        if (value instanceof StyledScoreFormat format) {
            Component before = Component.text("", format.getStyle());
            Component after = (Component)rewrite(before, wrapper, map);
            return after == before ? value : ScoreFormat.styledScore(after.style());
        }
        if (value instanceof PlaySoundConsumeEffect effect) {
            Sound after = (Sound)rewrite(effect.getSound(), wrapper, map);
            return after == effect.getSound() ? value : new PlaySoundConsumeEffect(after);
        }
        if (value instanceof EntityData<?> data) {
            Object after = rewrite(data.getValue(), wrapper, map);
            return Objects.equals(data.getValue(), after) ? value : new EntityData(data.getIndex(), data.getType(), after);
        }
        if (value instanceof Equipment equipment) {
            ItemStack after = (ItemStack)rewrite(equipment.getItem(), wrapper, map);
            return Objects.equals(equipment.getItem(), after) ? value : new Equipment(equipment.getSlot(), after);
        }
        if (value instanceof MerchantOffer offer) {
            // Item accessors retain legacy NBT and avoid older PE's second-cost accessor bug.
            var beforeFirst = offer.getFirstInputItem();
            var beforeSecond = offer.getSecondInputItem();
            var first = (ItemStack)rewrite(beforeFirst, wrapper, map);
            var second = (ItemStack)rewrite(beforeSecond, wrapper, map);
            var output = (ItemStack)rewrite(offer.getOutputItem(), wrapper, map);
            return first == beforeFirst && second == beforeSecond
                    && output == offer.getOutputItem() ? value
                    : MerchantOffer.of(first, second, output, offer.getUses(), offer.getMaxUses(), offer.getXp(),
                            offer.getSpecialPrice(), offer.getPriceMultiplier(), offer.getDemand());
        }
        if (value instanceof ChatType.Bound bound) {
            Component name = (Component)rewrite(bound.getName(), wrapper, map);
            Component target = (Component)rewrite(bound.getTargetName(), wrapper, map);
            return name == bound.getName() && target == bound.getTargetName() ? value
                    : new ChatType.Bound(bound.getType(), name, target);
        }
        if (value instanceof Filterable<?> filterable) {
            Object raw = rewrite(filterable.getRaw(), wrapper, map);
            Object filtered = rewrite(filterable.getFiltered(), wrapper, map);
            return raw == filterable.getRaw() && filtered == filterable.getFiltered() ? value
                    : new Filterable<>(raw, filtered);
        }
        if (value instanceof List<?> list) {
            List<Object> after = new ArrayList<>(list.size());
            for (Object child : list) after.add(rewrite(child, wrapper, map));
            return list.equals(after) ? value : after;
        }
        if (value instanceof Optional<?> optional)
            return optional.map(child -> rewrite(child, wrapper, map));
        if (value instanceof Map<?, ?> entries) {
            Map<Object, Object> after = new LinkedHashMap<>();
            entries.forEach((key, child) -> after.put(key, rewrite(child, wrapper, map)));
            return entries.equals(after) ? value : after;
        }
        return value;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private <T> ComponentValue<T> rewriteComponent(ComponentValue<T> component, PacketWrapper<?> wrapper,
                                                   ClientResourceMappings map) {
        String key = component.getType().getName().toString();
        if (!RESOURCE_COMPONENTS.contains(key)) return component;
        Object nested = component.getValue();
        if (nested instanceof ItemModel model) {
            ResourceLocation target = resource(map, "items", model.getModelLocation());
            return target.equals(model.getModelLocation()) ? component
                    : new ComponentValue(component.getType(), new ItemModel(target));
        }
        if (nested instanceof Component text) {
            var after = (Component)rewrite(text, wrapper, map);
            return text.equals(after) ? component : new ComponentValue(component.getType(), after);
        }
        if (nested instanceof ItemLore lore) {
            var after = new ItemLore((List<Component>)rewrite(lore.getLines(), wrapper, map));
            return lore.equals(after) ? component : new ComponentValue(component.getType(), after);
        }
        if (nested instanceof ItemEquippable equip) {
            var after = new ItemEquippable(equip.getSlot(), (Sound)rewrite(equip.getEquipSound(), wrapper, map),
                    resource(map, "equipment", equip.getAssetId()), resource(map, "textures", equip.getCameraOverlay()),
                    equip.getAllowedEntities(), equip.isDispensable(), equip.isSwappable(), equip.isDamageOnHurt(),
                    equip.isEquipOnInteract());
            if (SHEARING.length != 0) {
                try {
                    SHEARING[1].invoke(after, SHEARING[0].invoke(equip));
                    SHEARING[3].invoke(after, rewrite(SHEARING[2].invoke(equip), wrapper, map));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Cannot preserve equipment shearing settings", e);
                }
            }
            return equip.equals(after) ? component : new ComponentValue(component.getType(), after);
        }
        if (nested instanceof ItemConsumable food) {
            Sound sound = (Sound)rewrite(food.getSound(), wrapper, map);
            var effects = (List<ConsumeEffect<?>>)rewrite(food.getEffects(), wrapper, map);
            return sound == food.getSound() && effects == food.getEffects() ? component
                    : new ComponentValue(component.getType(), new ItemConsumable(food.getConsumeSeconds(),
                            food.getAnimation(), sound, food.isConsumeParticles(), effects));
        }
        if (nested instanceof ItemContainerContents contents) {
            var result = new ItemContainerContents((List<ItemStack>)rewrite(contents.getItems(), wrapper, map));
            return result.equals(contents) ? component : new ComponentValue(component.getType(), result);
        }
        if (nested instanceof BundleContents contents) {
            var result = new BundleContents((List<ItemStack>)rewrite(contents.getItems(), wrapper, map));
            return result.equals(contents) ? component : new ComponentValue(component.getType(), result);
        }
        if (nested instanceof WrittenBookContent book) {
            var pages = (List<Filterable<Component>>)rewrite(book.getPages(), wrapper, map);
            return pages == book.getPages() ? component : new ComponentValue(component.getType(),
                    new WrittenBookContent(book.getTitle(), book.getAuthor(), book.getGeneration(), pages,
                            book.isResolved()));
        }
        if (nested instanceof ItemTooltipStyle style) {
            ResourceLocation target = resource(map, "tooltip_styles", style.getTooltipLoc());
            return Objects.equals(target, style.getTooltipLoc()) ? component
                    : new ComponentValue(component.getType(), new ItemTooltipStyle(target));
        }
        if (nested instanceof ChargedProjectiles contents) {
            var result = new ChargedProjectiles((List<ItemStack>)rewrite(contents.getItems(), wrapper, map));
            return result.equals(contents) ? component : new ComponentValue(component.getType(), result);
        }
        return component;
    }

    private ResourceLocation resource(ClientResourceMappings map, String type, ResourceLocation id) {
        return id == null ? null : new ResourceLocation(map.id(type, id.toString()));
    }
    private <T> void setComponent(ItemStack item, ComponentValue<T> value) {
        item.setComponent(value.getType(), value.getValue());
    }
}
