package com.gtnewhorizons.gtnhgradle.tasks;

import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.compress.archivers.zip.ZipFile;
import org.gradle.api.Action;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.internal.TaskInternal;
import org.gradle.api.internal.file.copy.CopySpecInternal;
import org.gradle.api.specs.CompositeSpec;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;
import org.gradle.jvm.tasks.Jar;
import org.gradle.util.GradleVersion;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Lets an archive task write its archive itself instead of packaging it entry by entry, and other tasks reuse it. */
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
     * @param task            A jar task
     * @param allowedExcludes Exclude patterns that don't count
     * @return Whether the jar is always built, with every file unchanged and at its own path, by its own action only
     */
    public static boolean packsEverything(Jar task, Set<String> allowedExcludes) {
        final CopySpecInternal rootSpec = task.getRootSpec();
        // A doFirst or doLast action can change the rules or the written jar
        final boolean[] packsEverything = { !canBeSkipped(task) && task.getActions()
            .size() == 1
            && !rootSpec.hasCustomActions()
            && rootSpec.buildRootResolver()
                .getDestPath()
                .getPathString()
                .isEmpty() };
        rootSpec.walk(
            spec -> packsEverything[0] &= spec.getAllIncludes()
                .isEmpty() && allowedExcludes.containsAll(spec.getAllExcludes())
                && spec.getAllIncludeSpecs()
                    .isEmpty()
                && spec.getAllExcludeSpecs()
                    .isEmpty());
        return packsEverything[0];
    }

    /**
     * @param tasks Tasks of one project
     * @return Whether the command line may leave one of them out
     */
    public static boolean isExcluded(Task... tasks) {
        final Project project = tasks[0].getProject();
        final Set<String> names = project.getTasks()
            .getNames();
        for (final String excluded : project.getGradle()
            .getStartParameter()
            .getExcludedTaskNames()) {
            for (final Task task : tasks) {
                if (excluded.equals(task.getName()) || excluded.equals(task.getPath())) {
                    return true;
                }
            }
            // Gradle also takes abbreviations, which may stand for one of them
            if (!names.contains(excluded.substring(excluded.lastIndexOf(':') + 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Only for use while the task graph is built, running tasks can't read task dependencies.
     *
     * @param task   A task
     * @param others Other tasks of the same project, whose dependencies are never read
     * @return Whether the first task has to run after one of the others, which makes depending on it circular
     */
    public static boolean runsAfter(Task task, Task... others) {
        final Set<Task> seen = new HashSet<>();
        final Deque<Task> pending = new ArrayDeque<>(List.of(task));
        final List<Task> targets = List.of(others);
        while (!pending.isEmpty()) {
            final Task next = pending.remove();
            if (targets.contains(next)) {
                return true;
            }
            if (next.getProject()
                .equals(task.getProject()) && seen.add(next)) {
                pending.addAll(
                    next.getTaskDependencies()
                        .getDependencies(next));
                pending.addAll(
                    next.getMustRunAfter()
                        .getDependencies(next));
            }
        }
        return false;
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

    /**
     * @param entries The entry names to add to
     * @param name    The name of a file entry, added with its parent directories
     */
    public static void addWithParents(Set<String> entries, String name) {
        entries.add(name);
        for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1)) {
            entries.add(name.substring(0, slash + 1));
        }
    }

    /**
     * Copies some entries of a jar, keeping their compressed data as it is.
     *
     * @param source  The jar to copy from
     * @param target  The jar to write
     * @param entries The names of the entries to keep
     * @throws IOException If a jar can't be read or written
     */
    public static void copyEntries(Path source, Path target, Set<String> entries) throws IOException {
        Files.createDirectories(target.getParent());
        try (ZipFile in = new ZipFile(source)) {
            final boolean keepsEverything = Collections.list(in.getEntries())
                .stream()
                .map(ZipArchiveEntry::getName)
                .allMatch(entries::contains);
            if (keepsEverything) {
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            try (ZipArchiveOutputStream out = new ZipArchiveOutputStream(target)) {
                in.copyRawEntries(out, entry -> entries.contains(entry.getName()));
            }
        }
    }
}
