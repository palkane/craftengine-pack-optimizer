package io.github.palkane.cepackoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import net.momirealms.craftengine.core.pack.AbstractPackManager;
import net.momirealms.craftengine.core.pack.workflow.*;
import net.momirealms.craftengine.core.pack.workflow.impl.UploadPackWorkflow;
import net.momirealms.craftengine.core.pack.workflow.impl.ZipPackWorkflow;
import net.momirealms.craftengine.core.plugin.CraftEngine;

/** Replaces CE's parsed zip steps in memory, so the CraftEngine config needs no edits. */
final class WorkflowTakeover {
    interface Steps { PackWorkflow create(String path, boolean protection, boolean storePng, boolean storeOgg); }

    private WorkflowTakeover() {}

    /** Returns the names of workflows that now merge the pack; empty when none uploads a zip step to it. */
    static List<String> apply(String pack, Steps steps) throws ReflectiveOperationException {
        Field field = AbstractPackManager.class.getDeclaredField("workflows");
        field.setAccessible(true);
        Object manager = CraftEngine.instance().packManager();
        @SuppressWarnings("unchecked")
        var current = (Map<String, PackWorkflowSequence>)field.get(manager);
        List<String> changed = new ArrayList<>();
        var updated = replace(current, pack, steps, changed);
        if (!changed.isEmpty()) field.set(manager, updated);
        return changed;
    }

    static Map<String, PackWorkflowSequence> replace(Map<String, PackWorkflowSequence> workflows, String pack,
                                                     Steps steps, List<String> changed) {
        Set<String> paths = new HashSet<>(), foreign = new HashSet<>();
        for (PackWorkflowSequence workflow : workflows.values())
            for (PackWorkflow step : workflow.workflows())
                if (step instanceof UploadPackWorkflow upload)
                    (upload.pack().equals(pack) ? paths : foreign).add(normalized(upload.path()));
        // A ZIP that another pack ID also serves must keep the IDs that pack's players receive.
        paths.removeAll(foreign);
        Map<String, PackWorkflowSequence> result = new LinkedHashMap<>();
        for (var entry : workflows.entrySet()) {
            PackWorkflowSequence workflow = entry.getValue();
            List<PackWorkflow> updated = new ArrayList<>();
            boolean replaced = false;
            for (PackWorkflow step : workflow.workflows()) {
                if (step instanceof ZipPackWorkflow zip && paths.contains(normalized(zip.path()))) {
                    step = steps.create(zip.path(), zip.protection(), option(zip, "storePng"), option(zip, "storeOgg"));
                    replaced = true;
                }
                updated.add(step);
            }
            if (replaced) changed.add(entry.getKey());
            result.put(entry.getKey(), !replaced ? workflow : new PackWorkflowSequence(workflow.name(),
                    workflow.triggers(), updated, workflow.protection() && CraftEngineCompatibility.obfuscates()));
        }
        return Collections.unmodifiableMap(result);
    }

    private static String normalized(String path) {
        return java.nio.file.Path.of(path).normalize().toString();
    }

    private static boolean option(ZipPackWorkflow zip, String name) {
        try {
            Method getter = ZipPackWorkflow.class.getMethod(name);
            return (boolean)getter.invoke(zip);
        } catch (NoSuchMethodException ignored) {
            return false;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read CE zip option " + name, e);
        }
    }
}
