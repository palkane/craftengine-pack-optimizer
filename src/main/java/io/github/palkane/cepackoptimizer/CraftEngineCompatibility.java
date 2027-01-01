package io.github.palkane.cepackoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import net.momirealms.craftengine.core.pack.workflow.PackWorkflowContext;
import net.momirealms.craftengine.core.plugin.config.Config;

final class CraftEngineCompatibility {
    private static final Method ZIP_WITH_PNG = zip(String.class, boolean.class, boolean.class);
    private static final Method ZIP_WITH_OGG = zip(String.class, boolean.class, boolean.class, boolean.class);

    private static Method zip(Class<?>... parameters) {
        try {
            return PackWorkflowContext.class.getMethod("zip", parameters);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    static void requireStorePng(boolean storePng) {
        if (storePng && ZIP_WITH_PNG == null)
            throw new IllegalArgumentException("This CraftEngine version requires store-png: false");
    }

    static void zip(PackWorkflowContext context, String path, boolean protection, boolean storePng, boolean storeOgg)
            throws Exception {
        requireStorePng(storePng);
        try {
            if (storeOgg && ZIP_WITH_OGG != null) ZIP_WITH_OGG.invoke(context, path, protection, storePng, true);
            else if (storePng) ZIP_WITH_PNG.invoke(context, path, protection, true);
            else context.zip(path, protection);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        }
    }

    static boolean obfuscates() { return Config.enableObfuscation(); }

    /** Renamed namespaces or item models would not match the published mappings; returns the previous amount. */
    static int disableRenaming() {
        if (!obfuscates()) return 0;
        int amount = Config.namespaceAmount();
        set("namespace$amount", 0);
        disableItemModelObfuscation();
        return amount;
    }

    static void restoreNamespaceAmount(int amount) {
        if (amount != 0) set("namespace$amount", amount);
    }

    static void disableItemModelObfuscation() {
        if (Config.obfuscateItemModel()) set("item_model$enable", false);
    }

    private static void set(String option, Object value) {
        try {
            Field field = Config.class.getDeclaredField("resource_pack$protection$obfuscation$" + option);
            field.setAccessible(true);
            field.set(Config.instance(), value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Set namespace.amount: 0 and item-model.enable: false under"
                    + " resource-pack.protection.obfuscation in the CraftEngine config", e);
        }
    }
}
