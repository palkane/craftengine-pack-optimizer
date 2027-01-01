package io.github.palkane.cepackoptimizer;

import com.google.gson.GsonBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import net.momirealms.craftengine.core.pack.workflow.*;
import net.momirealms.craftengine.core.pack.host.*;
import net.momirealms.craftengine.core.item.network.ItemModelMappings;
import net.momirealms.craftengine.core.plugin.CraftEngine;
import net.momirealms.craftengine.core.util.Key;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;

public final class CraftEnginePackOptimizer extends JavaPlugin implements Listener {
    private static final String REPLACEMENT = "; use cepackoptimizer:protected_prefix_zip";
    private static final List<String> RETIRED_WORKFLOWS = List.of(
            "slim", "namespace_candidate", "namespace_merge", "namespace_bind", "namespace_strict");
    private static final List<String> COMMANDS = List.of("status", "verify", "verify-host", "start", "stop");
    private PackWorkflowType<FontWorkflow> fontWorkflowType;
    private PackWorkflowType<ProtectedWorkflow> protectedWorkflowType;
    private ResourcePackHostType<StrictNamespaceHost> strictType;
    private StrictNamespaceHost strictHost;
    private ClientResourceBridge bridge;
    private NativeItemResourceBridge nativeItems;
    private RuntimeHostBridge runtimeHost;
    private volatile Map<String, Map<String, String>> strictMappings = Map.of();
    private boolean started;

    @Override
    public void onLoad() {
        saveDefaultConfig();
        fontWorkflowType = PackWorkflows.register(Key.of("cepackoptimizer:font_merge"),
                section -> new FontWorkflow(section.getStringList("fonts", List.of())));
        protectedWorkflowType = PackWorkflows.register(Key.of("cepackoptimizer:protected_prefix_zip"),
                section -> new ProtectedWorkflow(section.getString("path", "./generated/resource_pack.zip"),
                        true, section.getBoolean("store-png", false), false,
                        section.getStringList("keep-namespace", List.of())));
        for (String id : RETIRED_WORKFLOWS)
            PackWorkflows.<PackWorkflow>register(Key.of("cepackoptimizer:" + id), section -> {
                throw new IllegalArgumentException("cepackoptimizer:" + id + " is retired" + REPLACEMENT);
            });
        ResourcePackHosts.<ResourcePackHost>register(Key.of("cepackoptimizer:shards"), (id, section) -> {
            throw new IllegalArgumentException("cepackoptimizer:shards is retired; keep the original CE host"
                    + REPLACEMENT);
        });
        strictType = new ResourcePackHostType<>(Key.of("cepackoptimizer:translated"), null);
    }

    ResourcePackHostType<StrictNamespaceHost> strictType() { return strictType; }
    void strictHost(StrictNamespaceHost host) { strictHost = host; }

    void installStrictMappings(Map<String, Map<String, String>> mappings) {
        if (bridge != null) bridge.install(mappings);
        else new ClientResourceMappings(mappings);
        strictMappings = mappings;
        if (!mappings.isEmpty()) CraftEngineCompatibility.disableItemModelObfuscation();
    }

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        bridge = new ClientResourceBridge(getLogger());
        com.github.retrooper.packetevents.PacketEvents.getAPI().getEventManager().registerListener(bridge);
        try {
            if (net.momirealms.craftengine.core.util.VersionHelper.isOrAbove1_21_5)
                nativeItems = NativeItemResourceBridge.attach(bridge);
            runtimeHost = new RuntimeHostBridge(this);
            runtimeHost.attach();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot attach transparent resource translation", e);
        }
        var command = getCommand("cepackpreview");
        command.setExecutor((sender, ignored, label, args) -> {
            handleCommand(sender, args);
            return true;
        });
        command.setTabCompleter((sender, ignored, label, args) -> {
            if (args.length == 1)
                return COMMANDS.stream().filter(value -> value.startsWith(args[0])).toList();
            if (args.length == 2 && (args[0].equals("start") || args[0].equals("stop")))
                return getServer().getOnlinePlayers().stream().map(org.bukkit.entity.Player::getName)
                        .filter(name -> name.regionMatches(true, 0, args[1], 0, args[1].length())).toList();
            return List.of();
        });
    }

    private void handleCommand(CommandSender sender, String[] args) {
        if (sender instanceof org.bukkit.entity.Player) {
            sender.sendMessage("Console only.");
            return;
        }
        if (args.length == 1 && args[0].equals("status")) {
            sender.sendMessage(bridge.status());
            return;
        }
        if (args.length == 1 && args[0].equals("verify-host")) {
            try {
                runtimeHost.verify();
                sender.sendMessage("PASS native CE upload/download and grouped translation routing; " + bridge.status());
            } catch (Exception e) {
                sender.sendMessage("FAIL strict host routing: " + e.getMessage());
            }
            return;
        }
        if (args.length == 1 && args[0].equals("verify")) {
            verifyNativeItems(sender);
            return;
        }
        if (args.length != 2 || !(args[0].equals("start") || args[0].equals("stop"))) {
            sender.sendMessage("cepackpreview start|stop <online-player>, or status|verify|verify-host");
            return;
        }
        var player = getServer().getPlayerExact(args[1]);
        if (player == null) {
            sender.sendMessage("Player is not online.");
            return;
        }
        if (args[0].equals("stop")) {
            bridge.stopPreview(player.getUniqueId());
            sender.sendMessage("Preview mappings removed; reconnect before using the normal pack.");
            return;
        }
        try {
            var result = new com.google.gson.Gson().fromJson(
                    Files.readString(getDataFolder().toPath().resolve("strict-preview.json")),
                    StrictNamespacePack.Result.class);
            StrictNamespaceHost.validate(getDataFolder().toPath().resolve("strict-preview.zip"), result);
            bridge.preview(player.getUniqueId(), result.merge().runtimeIds());
            sender.sendMessage("Preview mappings enabled for " + player.getName()
                    + " only; no pack upload or global item-model mapping changed.");
        } catch (Exception e) {
            sender.sendMessage("Preview rejected: " + e.getMessage());
        }
    }

    private void verifyNativeItems(CommandSender sender) {
        if (!net.momirealms.craftengine.core.util.VersionHelper.isOrAbove1_21_5) {
            sender.sendMessage("Native hashed-item checks apply to Minecraft 1.21.5+; this version uses packet roundtrips.");
            return;
        }
        var mapping = strictMappings.getOrDefault("items", Map.of()).entrySet().stream()
                .filter(e -> !e.getKey().equals(e.getValue())).findFirst();
        if (mapping.isEmpty()) {
            sender.sendMessage("FAIL native resource check: no published item-model mapping is installed");
            return;
        }
        try {
            var manager = net.momirealms.craftengine.bukkit.item.BukkitItemManager.instance();
            var sample = manager.wrap(new org.bukkit.inventory.ItemStack(org.bukkit.Material.PAPER, 3));
            sample.itemModel(mapping.get().getKey());
            var original = sample.toNBT();
            var sent = sample.copy().toClientSide(null);
            if (!sent.itemModel().orElseThrow().equals(mapping.get().getValue()) || !sample.toNBT().equals(original))
                throw new IllegalStateException("Native outgoing mapping/source isolation failed");
            var restored = sent.copy().toServerSide();
            if (!restored.toNBT().equals(original))
                throw new IllegalStateException("Native item roundtrip changed components");
            sender.sendMessage("PASS native CE item s2c/c2s, count/components and source isolation; " + bridge.status());
        } catch (Exception e) {
            sender.sendMessage("FAIL native resource check: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @EventHandler public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        if (bridge != null) bridge.stopPreview(event.getPlayer().getUniqueId());
    }

    // Install inside the normal-priority upload notification proxy, not around it.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onCraftEngineReload(CraftEngineReloadEvent event) {
        try {
            if (runtimeHost != null && !runtimeHost.attach() && strictHost != null) strictHost.restoreMappings();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot reattach transparent resource translation", e);
        }
        if (getConfig().getBoolean("auto", true)) takeOver();
    }

    private void takeOver() {
        List<String> workflows;
        try {
            workflows = WorkflowTakeover.apply(getConfig().getString("pack", "default"),
                    (path, protection, storePng, storeOgg) ->
                            new ProtectedWorkflow(path, protection, storePng, storeOgg, getConfig().getStringList("keep-namespace")));
        } catch (ReflectiveOperationException | RuntimeException e) {
            getLogger().log(java.util.logging.Level.WARNING,
                    "Cannot use the CraftEngine zip step automatically; add cepackoptimizer:protected_prefix_zip yourself", e);
            return;
        }
        boolean first = !started;
        started = true;
        if (!first || workflows.isEmpty() || strictHost == null || strictHost.published()) return;
        getLogger().info("First run: generating the merged resource pack now.");
        CraftEngine.instance().scheduler().executeAsync(() -> {
            try {
                CraftEngine.instance().packManager().triggerWorkflows(PackWorkflowSequence.RELOAD_PACK);
                if (strictHost.published()) getLogger().info("Merged resource pack is ready.");
                else getLogger().warning("No merged pack was uploaded; run: ce reload all");
            } catch (Exception e) {
                getLogger().log(java.util.logging.Level.WARNING, "First generation failed; run: ce reload all", e);
            }
        });
    }

    @Override public void onDisable() {
        if (bridge != null)
            com.github.retrooper.packetevents.PacketEvents.getAPI().getEventManager().unregisterListener(bridge);
        try {
            if (runtimeHost != null) runtimeHost.detach();
            if (nativeItems != null) nativeItems.detach();
        } catch (Exception e) {
            getLogger().warning("Resource translation detach failed: " + e);
        }
    }

    private final class ProtectedWorkflow implements PackWorkflow {
        private final String path;
        private final boolean protection;
        private final boolean storePng;
        private final boolean storeOgg;
        private final List<java.nio.file.PathMatcher> keep;

        private ProtectedWorkflow(String path, boolean protection, boolean storePng, boolean storeOgg, List<String> keep) {
            this.path = path;
            this.protection = protection;
            this.storePng = storePng;
            this.storeOgg = storeOgg;
            this.keep = NamespaceMerger.keepMatchers(keep);
        }

        @Override public PackWorkflowType<ProtectedWorkflow> type() { return protectedWorkflowType; }
        @Override public void validate(PackWorkflowValidation validation) {
            CraftEngineCompatibility.requireStorePng(storePng);
            validation.requireGeneratedPack();
            // CE skips its atlas repair for obfuscated packs, so only declare protection that will really obfuscate.
            validation.zip(path, protection && CraftEngineCompatibility.obfuscates());
        }
        @Override public void execute(PackWorkflowContext context) throws Exception {
            if (strictHost == null) throw new IllegalStateException("Protected-prefix host is not installed");
            var prepared = ProtectedNamespacePack.prepare(context.generatedPackPath(), keep);
            // CE commits these with the ZIP it writes next; its Bedrock generator resolves models through them.
            Map<Key, Key> items = new HashMap<>();
            prepared.merge().runtimeIds().getOrDefault("items", Map.of())
                    .forEach((from, to) -> items.put(Key.of(from), Key.of(to)));
            ItemModelMappings.setMappings(items);
            int namespaceAmount = CraftEngineCompatibility.disableRenaming();
            try {
                CraftEngineCompatibility.zip(context, path, protection, storePng, storeOgg);
            } finally {
                CraftEngineCompatibility.restoreNamespaceAmount(namespaceAmount);
            }
            var result = ProtectedNamespacePack.seal(context.resolvePath(path), prepared);
            strictHost.stage(context.resolvePath(path), result);
            getLogger().info("Merged pack namespaces into minecraft"
                    + (prepared.keptNamespaces().isEmpty() ? ""
                    : "; keep-namespace retained " + prepared.keptNamespaces())
                    + "; ZIP written by CraftEngine and bound to its mappings.");
        }
    }

    private final class FontWorkflow implements PackWorkflow {
        private final List<String> fonts;

        private FontWorkflow(List<String> fonts) {
            this.fonts = List.copyOf(fonts);
            FontProviderOptimizer.matchers(this.fonts);
        }

        @Override
        public PackWorkflowType<FontWorkflow> type() { return fontWorkflowType; }

        @Override
        public void validate(PackWorkflowValidation validation) { validation.requireGeneratedPack(); }

        @Override
        public void execute(PackWorkflowContext context) throws Exception {
            FontProviderOptimizer.Result result = FontProviderOptimizer.optimize(context.generatedPackPath(), fonts);
            Path report = getDataFolder().toPath().resolve("last-font-report.json");
            Files.createDirectories(report.getParent());
            Files.writeString(report, new GsonBuilder().setPrettyPrinting().create().toJson(result));
            getLogger().info(result.summary());
        }
    }
}
