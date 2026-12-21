package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.internal.TaskInternal;
import org.gradle.api.specs.CompositeSpec;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;
import org.gradle.jvm.tasks.Jar;
import org.gradle.util.GradleVersion;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Lets an archive task write its archive itself instead of packaging it entry by entry. */
public final class ArchiveFastPath {

    private ArchiveFastPath() {}

    /**
     * Puts a shortcut in front of a task's own actions, which only run when it declines. The doFirst and doLast actions
     * of the build scripts always run, whether they were added before or after this call.
     *
     * @param task     The archive task
     * @param shortcut Writes the archive and returns true, or returns false to let the task package it as usual
     */
    public static void replacePackaging(Task task, Predicate<Task> shortcut) {
        final List<Action<? super Task>> packaging = new ArrayList<>();
        final List<Action<? super Task>> others = new ArrayList<>();
        int position = 0;
        for (final Action<? super Task> action : task.getActions()) {
            // Scripts can already have added doFirst and doLast actions, only the @TaskAction methods are replaced
            if (action.getClass()
                .getName()
                .startsWith("org.gradle.api.internal.project.taskfactory.")) {
                if (packaging.isEmpty()) {
                    position = others.size();
                }
                packaging.add(action);
            } else {
                others.add(action);
            }
        }
        final Action<Task> replacement = t -> {
            if (shortcut.test(t)) {
                return;
            }
            for (final Action<? super Task> action : packaging) {
                action.execute(t);
            }
        };
        others.add(position, replacement);
        task.setActions(others);
    }

    /**
     * @param task A jar task
     * @return The class names of its copy actions, empty if it has custom ones
     */
    public static Set<String> copyActions(Jar task) {
        final Set<String> copyActions = new HashSet<>();
        if (!task.getRootSpec()
            .hasCustomActions()) {
            task.getRootSpec()
                .walk(
                    spec -> spec.getAllCopyActions()
                        .forEach(
                            action -> copyActions.add(
                                action.getClass()
                                    .getName())));
        }
        return copyActions;
    }

    /**
     * @param task A task
     * @return Whether it is disabled or has an onlyIf condition
     */
    public static boolean canBeSkipped(Task task) {
        // The enabled flag has a condition of its own
        return !task.getEnabled()
            || ((TaskInternal) task).getOnlyIf() instanceof CompositeSpec<?> conditions && conditions.getSpecs()
                .size() > 1;
    }

    /**
     * @param task An archive task
     * @return The timestamp it gives every entry, or null if it has none or Gradle is older than 9.7
     */
    public static @Nullable Long entryTimestamp(AbstractArchiveTask task) {
        return GradleVersion.current()
            .getBaseVersion()
            .compareTo(GradleVersion.version("9.7")) < 0 ? null
                : task.getReproducibleFileTimestamp()
                    .getOrNull();
    }
}
