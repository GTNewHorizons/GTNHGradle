package com.gtnewhorizons.gtnhgradle.modules;

import com.github.jengelman.gradle.plugins.shadow.ShadowExtension;
import com.github.jengelman.gradle.plugins.shadow.ShadowPlugin;
import com.github.jengelman.gradle.plugins.shadow.tasks.MinimizeTool;
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar;
import com.gtnewhorizons.retrofuturagradle.shadow.com.google.common.collect.ImmutableList;
import com.gtnewhorizons.gtnhgradle.GTNHGradlePlugin;
import com.gtnewhorizons.gtnhgradle.GTNHModule;
import com.gtnewhorizons.gtnhgradle.PropertiesConfiguration;
import com.gtnewhorizons.gtnhgradle.tasks.ArchiveFastPath;
import com.gtnewhorizons.retrofuturagradle.mcp.ReobfuscatedJar;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.execution.TaskExecutionGraph;
import org.gradle.api.file.DuplicateFileCopyingException;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.file.FileCollection;
import org.gradle.api.internal.file.copy.DefaultCopySpec;
import org.gradle.api.internal.file.copy.CopySpecInternal;
import org.gradle.api.file.FilePermissions;
import org.gradle.api.file.RegularFile;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.AbstractArchiveTask;
import org.gradle.jvm.tasks.Jar;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.function.Predicate;

/** Shadowed dependency support */
public class ShadowModule implements GTNHModule {

    private static final String MANIFEST_IN_META_INF = "MANIFEST.MF";

    /** Shadow's built-in exclusions */
    static final Set<String> DEFAULT_EXCLUDES = Set.of(
        "META-INF/INDEX.LIST",
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/versions/**/module-info.class",
        "module-info.class");

    @Override
    public boolean isEnabled(@NotNull PropertiesConfiguration configuration) {
        return configuration.usesShadowedDependencies;
    }

    @Override
    public void apply(GTNHGradlePlugin.@NotNull GTNHExtension gtnh, @NotNull Project project) throws Throwable {
        project.getPlugins()
            .apply(ShadowPlugin.class);

        final ShadowExtension shadowExt = project.getExtensions()
            .getByType(ShadowExtension.class);
        shadowExt.getAddShadowVariantIntoJavaComponent()
            .set(false);
        shadowExt.getAddTargetJvmVersionAttribute()
            .set(false);

        final ConfigurationContainer cfgs = project.getConfigurations();
        final TaskContainer tasks = project.getTasks();

        final Configuration shadowRuntimeElements = cfgs.getByName("shadowRuntimeElements");
        final Configuration shadowImplementation = cfgs.maybeCreate("shadowImplementation");
        final Configuration shadeCompile = cfgs.maybeCreate("shadeCompile");
        final Configuration shadowCompile = cfgs.maybeCreate("shadowCompile");
        for (final Configuration shadowConf : ImmutableList.of(shadowImplementation, shadeCompile, shadowCompile)) {
            shadowConf.setCanBeConsumed(false);
            shadowConf.setCanBeResolved(true);
        }

        for (final String config : ImmutableList
            .of("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath")) {
            cfgs.getByName(config)
                .extendsFrom(shadowImplementation, shadeCompile, shadowCompile);
        }

        final TaskProvider<ShadowJar> shadowJar = tasks.named("shadowJar", ShadowJar.class);
        shadowJar.configure(sj -> {
            if (gtnh.configuration.minimizeShadowedDependencies) {
                sj.minimize();
            }
            sj.getConfigurations()
                .set(ImmutableList.of(shadowImplementation, shadeCompile, shadowCompile));
            // Default classifier - JVMDowngraderModule will override to "predowngrade" if needed
            sj.getArchiveClassifier()
                .set("dev");
            if (gtnh.configuration.relocateShadowedDependencies) {
                sj.getRelocationPrefix()
                    .set(gtnh.configuration.modGroup + ".shadow");
                sj.getEnableAutoRelocation()
                    .set(true);
            }

        });
        // When nothing is shaded, copy the plain jar's entries instead of packing every class and resource again
        final TaskProvider<Jar> jarTask = tasks.named("jar", Jar.class);
        final Provider<RegularFile> plainJar = jarTask.flatMap(AbstractArchiveTask::getArchiveFile);
        // Through providers: a task held by an action can't go into the configuration cache
        final Property<Boolean> sameJarSettings = project.getObjects()
            .property(Boolean.class);
        sameJarSettings.set(
            project
                .provider(() -> isSurelyEmpty(cfgs.getByName("shadow")) && hasSettingsOf(shadowJar.get(), jarTask.get())
                // Stops at both, as the dependencies of either can depend on this decision
                    && !ArchiveFastPath
                        .runsAfter(jarTask.get(), tasks.getByName(JavaPlugin.TEST_TASK_NAME), shadowJar.get())));
        // Decided with the task graph, running tasks can't read task dependencies
        sameJarSettings.finalizeValueOnRead();
        shadowJar.configure(sj -> {
            final Set<String> defaultCopyActions = ArchiveFastPath.copyActions(sj);
            final String defaultSignature = archiveSignature(sj);
            // Resolved with the task graph, as whether copying is possible depends on the build scripts
            final Property<Boolean> copiesPlainJar = project.getObjects()
                .property(Boolean.class);
            copiesPlainJar.set(
                project.provider(
                    () -> packsLikeThePlainJar(shadowJar.get(), defaultSignature, ShadowModule::isSurelyEmpty)
                        && sameJarSettings.get()));
            copiesPlainJar.finalizeValueOnRead();
            sj.getInputs()
                .files(
                    project.files((Callable<Object>) () -> copiesPlainJar.get() ? plainJar : Collections.emptyList()))
                .withPropertyName("plainJarIfNothingShadowed")
                .withPathSensitivity(PathSensitivity.NONE);
            ArchiveFastPath.replacePackaging(sj, t -> {
                // Task actions may change it since, like a relocation in doFirst. Its inputs are built by now.
                if (!copiesPlainJar.get()
                    || !packsLikeThePlainJar((ShadowJar) t, defaultSignature, FileCollection::isEmpty)) {
                    return false;
                }
                final Path source = plainJar.get()
                    .getAsFile()
                    .toPath();
                if (!Files.isRegularFile(source)) {
                    // Not built, as the task graph ruled out copying
                    return false;
                }
                final Path target = ((ShadowJar) t).getArchiveFile()
                    .get()
                    .getAsFile()
                    .toPath();
                try {
                    final Set<String> entries = findEntriesToCopy((ShadowJar) t, source, defaultCopyActions);
                    if (entries == null) {
                        return false;
                    }
                    t.getLogger()
                        .info("Nothing to shadow, copying the plain jar to {}", target);
                    ArchiveFastPath.copyEntries(source, target, entries);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return true;
            });
        });
        // jar is intermediate when shadow is enabled - shadowJar consumes it
        // Copying can build it where nothing else needs it, and Gradle's default fails on duplicate paths shadowJar
        // may accept. So it keeps them, the same in every build as that's an input, and fails if the build needs it.
        final Property<DuplicatesStrategy> ownStrategy = project.getObjects()
            .property(DuplicatesStrategy.class);
        final Property<DuplicatesStrategy> rejectedDuplicates = project.getObjects()
            .property(DuplicatesStrategy.class);
        jarTask.configure(j -> {
            j.getArchiveClassifier()
                .set("dev-preshadow");
            // A jar built for the shortcut alone can be up to date with them
            j.getOutputs()
                .upToDateWhen(t -> !rejectedDuplicates.isPresent() || findDuplicate((Jar) t) == null);
            j.doLast("Reject duplicate paths", t -> {
                final String duplicate = rejectedDuplicates.isPresent() ? findDuplicate((Jar) t) : null;
                if (duplicate != null) {
                    // As Gradle would have with the strategy the jar had
                    throw new DuplicateFileCopyingException(
                        rejectedDuplicates.get() == DuplicatesStrategy.FAIL
                            ? "Encountered duplicate path \"" + duplicate
                                + "\" during copy operation configured with DuplicatesStrategy.FAIL"
                            : "Entry " + duplicate
                                + " is a duplicate but no duplicate handling strategy has been set.");
                }
            });
        });
        // After the build scripts, to see the strategy they set
        project.afterEvaluate(p -> jarTask.configure(j -> {
            // Gradle's default reads as INCLUDE, but fails on duplicates
            final DuplicatesStrategy strategy = j.getRootSpec()
                .buildRootResolver()
                .isDefaultDuplicateStrategy() ? DuplicatesStrategy.INHERIT : j.getDuplicatesStrategy();
            // Rules for some files are left to Gradle, which then rejects them in every build
            if ((strategy == DuplicatesStrategy.INHERIT || strategy == DuplicatesStrategy.FAIL)
                && hasOneDuplicatesStrategy(j)) {
                ownStrategy.set(strategy);
                j.setDuplicatesStrategy(DuplicatesStrategy.INCLUDE);
            }
        }));
        final String jarPath = project.absoluteProjectPath(JavaPlugin.JAR_TASK_NAME);
        project.getGradle()
            .getTaskGraph()
            .whenReady(graph -> {
                if (graph.hasTask(jarPath) && ownStrategy.isPresent()
                    && isNeededBesides(graph, jarTask.get(), shadowJar.get())) {
                    rejectedDuplicates.set(ownStrategy.get());
                }
            });

        for (final String outgoingConfig : ImmutableList.of("runtimeElements", "apiElements")) {
            final Configuration outgoing = cfgs.getByName(outgoingConfig);
            outgoing.getOutgoing()
                .getArtifacts()
                .clear();
            outgoing.getOutgoing()
                .artifact(shadowJar);
        }
        tasks.named("reobfJar", ReobfuscatedJar.class)
            .configure(j -> {
                j.getInputJar()
                    .set(shadowJar.flatMap(AbstractArchiveTask::getArchiveFile));
            });

        project.getExtensions()
            .getExtraProperties()
            .set("publishableDevJar", shadowJar);
    }

    /** @return The destinations, patterns and copy actions of the copy spec tree, as text */
    private static String archiveSignature(Jar task) {
        final StringBuilder signature = new StringBuilder();
        if (task.getRootSpec()
            .hasCustomActions()) {
            signature.append("custom actions;");
        }
        task.getRootSpec()
            .walk(spec -> {
                signature.append(
                    spec.getDestPath()
                        .getPathString())
                    .append('|')
                    .append(spec.getAllIncludes())
                    .append('|')
                    .append(spec.getAllExcludes())
                    .append('|')
                    .append(
                        spec.getAllIncludeSpecs()
                            .size())
                    .append('|')
                    .append(
                        spec.getAllExcludeSpecs()
                            .size())
                    .append('|');
                spec.getAllCopyActions()
                    .forEach(
                        action -> signature.append(
                            action.getClass()
                                .getName())
                            .append(','));
                signature.append(";;");
            });
        return signature.toString();
    }

    /** @return Whether a copy of the plain jar has what shadowJar would set on its entries */
    private static boolean hasSettingsOf(ShadowJar shadowJar, Jar plainJar) {
        // Copy actions can set permissions too
        return archiveOptions(shadowJar).equals(archiveOptions(plainJar)) && hasOneDuplicatesStrategy(plainJar);
    }

    /** @return Whether every file gets the jar's own duplicates strategy, with no copy action to change it */
    private static boolean hasOneDuplicatesStrategy(Jar jar) {
        final CopySpecInternal root = jar.getRootSpec();
        return !root.hasCustomActions() && inheritsDuplicatesStrategy(root.getChildren());
    }

    private static boolean inheritsDuplicatesStrategy(Iterable<CopySpecInternal> specs) {
        for (final CopySpecInternal spec : specs) {
            if (!(spec instanceof DefaultCopySpec copySpec)
                || copySpec.getDuplicatesStrategyForThisSpec() != DuplicatesStrategy.INHERIT
                || !inheritsDuplicatesStrategy(spec.getChildren())) {
                return false;
            }
        }
        return true;
    }

    /** @return Whether the build needs the jar for more than the copy shortcut of that task */
    private static boolean isNeededBesides(TaskExecutionGraph graph, Task jar, Task shortcut) {
        final List<String> requested = jar.getProject()
            .getGradle()
            .getStartParameter()
            .getTaskNames();
        if (requested.contains(jar.getName()) || requested.contains(jar.getPath())) {
            return true;
        }
        for (final Task task : graph.getAllTasks()) {
            if (!task.equals(shortcut) && graph.getDependencies(task)
                .contains(jar)) {
                return true;
            }
        }
        return false;
    }

    /** @return A file path that the built jar holds twice, or null */
    private static @Nullable String findDuplicate(Jar jar) {
        final File file = jar.getArchiveFile()
            .get()
            .getAsFile();
        if (!file.isFile()) {
            return null;
        }
        final Set<String> names = new HashSet<>();
        try (ZipFile zip = new ZipFile(file)) {
            for (final Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements();) {
                final String name = entries.nextElement()
                    .getName();
                if (!name.endsWith("/") && !names.add(name)) {
                    return name;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return null;
    }

    /** @return Whether it has no files, without reading task outputs, which may not exist yet */
    private static boolean isSurelyEmpty(FileCollection files) {
        return files.getBuildDependencies()
            .getDependencies(null)
            .isEmpty() && files.isEmpty();
    }

    private static List<Object> archiveOptions(Jar task) {
        return Arrays.asList(
            task.getEntryCompression(),
            task.isPreserveFileTimestamps(),
            task.isReproducibleFileOrder(),
            ArchiveFastPath.entryTimestamp(task),
            task.getFilePermissions()
                .map(FilePermissions::toUnixNumeric)
                .getOrNull(),
            task.getDirPermissions()
                .map(FilePermissions::toUnixNumeric)
                .getOrNull());
    }

    /** @return Whether shadowJar only packs the source set outputs, so no main class or R8 either */
    private static boolean packsLikeThePlainJar(ShadowJar sj, String defaultSignature,
        Predicate<FileCollection> isEmpty) {
        return shadowsNothing(sj, isEmpty) && defaultSignature.equals(archiveSignature(sj))
            && !sj.getMainClass()
                .isPresent()
            && !(sj.getMinimizeJar()
                .get()
                && sj.getMinimizeSpec()
                    .getTool()
                    .get() == MinimizeTool.R8);
    }

    /**
     * @param project A project with this module applied
     * @return Whether there is nothing to shade, relocate or transform. Only known once dependencies are declared.
     */
    public static Provider<Boolean> shadowsNothing(Project project) {
        final TaskProvider<ShadowJar> shadowJar = project.getTasks()
            .named("shadowJar", ShadowJar.class);
        return project.provider(() -> shadowsNothing(shadowJar.get(), ShadowModule::isSurelyEmpty));
    }

    /**
     * The plain jar can hold extra entries, like RFG's tags class, and other content, from jar filters or a jar task
     * that did not run. The built jar is read as a reused configuration cache entry lacks a skipped task's sources.
     *
     * @return The plain jar entries making up what shadowJar would write, or null if it can't supply them
     */
    private static @Nullable Set<String> findEntriesToCopy(ShadowJar sj, Path plainJar, Set<String> defaultCopyActions)
        throws IOException {
        final Map<String, File> packed = new LinkedHashMap<>();
        final Set<String> entries = new HashSet<>();
        final boolean[] customized = { false };
        final boolean[] duplicated = { false };
        sj.getRootSpec()
            .walk(spec -> {
                // Renames and filters run after getSource(), so the paths below don't show them
                customized[0] |= !spec.getAllIncludes()
                    .isEmpty()
                    || !spec.getAllIncludeSpecs()
                        .isEmpty()
                    || !spec.getAllExcludeSpecs()
                        .isEmpty()
                    || !DEFAULT_EXCLUDES.containsAll(spec.getAllExcludes())
                    || spec.getAllCopyActions()
                        .stream()
                        .anyMatch(
                            action -> !defaultCopyActions.contains(
                                action.getClass()
                                    .getName()));
                spec.getSource()
                    .visit(details -> {
                        final String name = spec.getDestPath()
                            .append(details.getRelativePath())
                            .getPathString();
                        if (!details.isDirectory()) {
                            // Which copies end up in the jar depends on the duplicates strategy
                            duplicated[0] |= packed.putIfAbsent(name, details.getFile()) != null;
                        } else if (sj.getIncludeEmptyDirs()) {
                            entries.add(name + "/");
                        }
                    });
            });
        if (customized[0]) {
            sj.getLogger()
                .info("Not copying the plain jar: custom copy rules, shadowing normally");
            return null;
        }
        if (duplicated[0]) {
            sj.getLogger()
                .info("Not copying the plain jar: several files have the same path, shadowing normally");
            return null;
        }

        final File shadowManifest = packed.remove("META-INF/" + MANIFEST_IN_META_INF);
        ArchiveFastPath.addWithParents(entries, JarFile.MANIFEST_NAME);
        packed.keySet()
            .forEach(name -> ArchiveFastPath.addWithParents(entries, name));
        final Map<File, JarEntry> jarEntries = new HashMap<>();
        try (JarFile jar = new JarFile(plainJar.toFile())) {
            final Set<String> seen = new HashSet<>();
            if (jar.stream()
                .map(ZipEntry::getName)
                .anyMatch(name -> entries.contains(name) && !seen.add(name))) {
                sj.getLogger()
                    .info("Not copying the plain jar: it has several entries with the same path, shadowing normally");
                return null;
            }
            for (final Map.Entry<String, File> file : packed.entrySet()) {
                final JarEntry entry = jar.getJarEntry(file.getKey());
                if (entry == null) {
                    sj.getLogger()
                        .info("Not copying the plain jar: it has no {}, shadowing normally", file.getKey());
                    return null;
                }
                jarEntries.put(file.getValue(), entry);
            }
            // Differs if a doFirst action changed the manifest, or the jar task did not run
            if (shadowManifest != null) {
                final Manifest expected;
                try (InputStream in = Files.newInputStream(shadowManifest.toPath())) {
                    expected = new Manifest(in);
                }
                if (!expected.equals(jar.getManifest())) {
                    sj.getLogger()
                        .info("Not copying the plain jar: the manifest differs, shadowing normally");
                    return null;
                }
            }
        }
        final boolean sameContent = jarEntries.entrySet()
            .parallelStream()
            .allMatch(file -> hasContentOf(file.getValue(), file.getKey()));
        if (!sameContent) {
            sj.getLogger()
                .info("Not copying the plain jar: its content differs from the sources, shadowing normally");
            return null;
        }

        return entries;
    }

    private static boolean hasContentOf(JarEntry entry, File file) {
        if (entry.getSize() != file.length()) {
            return false;
        }
        try {
            final CRC32 crc = new CRC32();
            crc.update(Files.readAllBytes(file.toPath()));
            return crc.getValue() == entry.getCrc();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean shadowsNothing(ShadowJar sj, Predicate<FileCollection> isEmpty) {
        // Not typed as Configuration: a reused configuration cache entry holds resolved file collections instead
        for (final Object shadowed : sj.getConfigurations()
            .get()) {
            if (shadowed instanceof FileCollection files && !isEmpty.test(files)) {
                return false;
            }
        }
        return isEmpty.test(sj.getIncludedDependencies()) && sj.getRelocators()
            .get()
            .isEmpty()
            && sj.getTransformers()
                .get()
                .isEmpty();
    }
}
