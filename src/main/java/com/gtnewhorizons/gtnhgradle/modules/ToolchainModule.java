package com.gtnewhorizons.gtnhgradle.modules;

import com.gtnewhorizons.gtnhgradle.GTNHConstants;
import com.gtnewhorizons.gtnhgradle.GTNHGradlePlugin;
import com.gtnewhorizons.gtnhgradle.GTNHModule;
import com.gtnewhorizons.gtnhgradle.ModernJavaSyntaxMode;
import com.gtnewhorizons.gtnhgradle.PropertiesConfiguration;
import com.gtnewhorizons.gtnhgradle.UpdateableConstants;
import com.gtnewhorizons.gtnhgradle.tasks.ArchiveFastPath;
import com.gtnewhorizons.retrofuturagradle.MinecraftExtension;
import com.gtnewhorizons.retrofuturagradle.ObfuscationAttribute;
import com.gtnewhorizons.retrofuturagradle.mcp.InjectTagsTask;
import com.gtnewhorizons.retrofuturagradle.mcp.MCPTasks;
import com.gtnewhorizons.retrofuturagradle.mcp.ReobfuscatedJar;
import com.gtnewhorizons.retrofuturagradle.minecraft.RunMinecraftTask;
import com.gtnewhorizons.retrofuturagradle.modutils.ModUtils;
import com.gtnewhorizons.retrofuturagradle.shadow.com.google.common.collect.ImmutableMap;
import com.gtnewhorizons.retrofuturagradle.shadow.com.google.common.collect.ImmutableSet;
import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.lang3.SystemUtils;
import com.gtnewhorizons.retrofuturagradle.util.ProviderToStringWrapper;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.DependencySubstitutions;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ModuleVersionSelector;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.dsl.RepositoryHandler;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.file.FileTree;
import org.gradle.api.file.RegularFile;
import org.gradle.api.internal.file.copy.CopySpecInternal;
import org.gradle.api.internal.file.copy.CopySpecResolver;
import org.gradle.api.internal.file.copy.DefaultCopySpec;
import org.gradle.api.internal.provider.ProviderInternal;
import org.gradle.api.java.archives.Manifest;
import org.gradle.api.plugins.BasePluginExtension;
import org.gradle.api.plugins.ExtraPropertiesExtension;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Copy;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.tasks.Jar;
import org.gradle.jvm.toolchain.JavaCompiler;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.jvm.toolchain.JvmVendorSpec;
import org.gradle.language.jvm.tasks.ProcessResources;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension;

import javax.inject.Inject;
import java.io.File;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;

/** Configures the Java/Scala/Kotlin toolchain settings */
public abstract class ToolchainModule implements GTNHModule {

    private static final String MCMOD_INFO = "mcmod.info";
    private static final String SPOTLESS_SCRIPT = "spotless.gradle";

    /** @return Gradle-provided */
    @Inject
    public abstract JavaToolchainService getToolchainService();

    /** @return mcmod.info properties expanded by the Groovy template engine */
    public abstract MapProperty<String, String> getMcmodInfoProperties();

    /** For dependency injection */
    @Inject
    public ToolchainModule() {}

    @Override
    public boolean isEnabled(@NotNull PropertiesConfiguration configuration) {
        return configuration.moduleToolchain;
    }

    @Override
    public void apply(GTNHGradlePlugin.@NotNull GTNHExtension gtnh, @NotNull Project project) throws Throwable {
        gtnh.getExtensions()
            .add(ToolchainModule.class, "toolchainModule", this);
        final TaskContainer tasks = project.getTasks();
        final JavaPluginExtension java = project.getExtensions()
            .getByType(JavaPluginExtension.class);

        // Set up required repositories
        final RepositoryHandler repos = project.getRepositories();
        // A 429 from Maven Central stops Gradle before it can try GTNH Maven.
        final URI mavenCentral = URI.create(RepositoryHandler.MAVEN_CENTRAL_URL);
        repos.withType(MavenArtifactRepository.class)
            .configureEach(mvn -> {
                if (mavenCentral.equals(mvn.getUrl())) {
                    mvn.mavenContent(content -> content.excludeGroup("com.github.GTNewHorizons"));
                }
            });
        repos.maven(mvn -> {
            mvn.setName("GTNH Maven");
            mvn.setUrl("https://nexus.gtnewhorizons.com/repository/public/");
            // Links for convenience:
            // Simple HTML browsing: https://nexus.gtnewhorizons.com/service/rest/repository/browse/releases/
            // Rich web UI browsing: https://nexus.gtnewhorizons.com/#browse/browse:releases
        });
        repos.maven(mvn -> {
            mvn.setName("OvermindDL1 Forge repo mirror");
            mvn.setUrl("https://gregtech.overminddl1.com/");
        });
        repos.maven(mvn -> {
            mvn.setName("GTNH LWJGL Snapshots");
            mvn.setUrl("https://nexus.gtnewhorizons.com/repository/central-sonatype-snapshots/");
            mvn.mavenContent(c -> { c.includeGroup("org.lwjgl"); });
        });

        // Provide a runtimeOnlyNonPublishable configuration
        final ConfigurationContainer cfg = project.getConfigurations();
        final Configuration runtimeOnlyNonPublishable = cfg.create("runtimeOnlyNonPublishable", c -> {
            c.setDescription("Runtime only dependencies that are not published alongside the jar");
            c.setCanBeConsumed(false);
            c.setCanBeResolved(false);
        });
        final Configuration devOnlyNonPublishable = cfg.create("devOnlyNonPublishable", c -> {
            c.setDescription(
                "Runtime and compiletime dependencies that are not published alongside the jar (compileOnly + runtimeOnlyNonPublishable)");
            c.setCanBeConsumed(false);
            c.setCanBeResolved(false);
        });
        cfg.getByName("compileOnly")
            .extendsFrom(devOnlyNonPublishable);
        runtimeOnlyNonPublishable.extendsFrom(devOnlyNonPublishable);
        cfg.getByName("runtimeClasspath")
            .extendsFrom(runtimeOnlyNonPublishable);
        cfg.getByName("testRuntimeClasspath")
            .extendsFrom(runtimeOnlyNonPublishable);

        // Set up Java
        final ModernJavaSyntaxMode mode = ModernJavaSyntaxMode.fromString(gtnh.configuration.enableModernJavaSyntax);
        final boolean forcedToolchain = gtnh.configuration.forceToolchainVersion != -1;
        final int javaVersion = computeToolchainVersion(mode, gtnh.configuration.forceToolchainVersion);
        final boolean useJabel = mode == ModernJavaSyntaxMode.JABEL && !forcedToolchain;
        // foojay-resolver fails to properly select the right JDK but only specifically on MacOS arm64 when trying to
        // fetch Java 8 due to the lack of arm support with openjdk and adoptium, other platforms
        // aren't affected by this.
        if (javaVersion == 8 && SystemUtils.IS_OS_MAC) {
            java.getToolchain()
                .getVendor()
                .set(JvmVendorSpec.AZUL);
        }
        java.getToolchain()
            .getLanguageVersion()
            .set(JavaLanguageVersion.of(javaVersion));
        if (!gtnh.configuration.noPublishedSources) {
            java.withSourcesJar();
        }
        tasks.withType(JavaCompile.class)
            .configureEach(
                jc -> jc.getOptions()
                    .setEncoding(StandardCharsets.UTF_8.name()));
        if (javaVersion > 8) {
            repos.exclusiveContent(ecr -> {
                ecr.forRepositories(
                    project.getRepositories()
                        .mavenCentral(mar -> mar.setName("mavenCentral_java8Unsupported")));
                ecr.filter(f -> f.includeGroup("me.eigenraven.java8unsupported"));
            });

            final DependencyHandler deps = project.getDependencies();
            // Allow using jdk.unsupported classes like sun.misc.Unsafe in the compiled code, working around
            // JDK-8206937.
            deps.add(
                MCPTasks.PATCHED_MINECRAFT_CONFIGURATION_NAME,
                "me.eigenraven.java8unsupported:java-8-unsupported-shim:1.0.0");

            final Set<String> doNotUpgrade = ImmutableSet.of("compileMcLauncherJava", "compilePatchedMcJava");
            final Provider<JvmVendorSpec> vendor = java.getToolchain()
                .getVendor();
            final Provider<JavaCompiler> compiler = getToolchainService().compilerFor(jts -> {
                jts.getLanguageVersion()
                    .set(JavaLanguageVersion.of(javaVersion));
                jts.getVendor()
                    .set(vendor);
            });
            tasks.withType(JavaCompile.class)
                .configureEach(jc -> {
                    if (doNotUpgrade.contains(jc.getName())) {
                        return;
                    }

                    jc.setSourceCompatibility(String.valueOf(javaVersion));
                    // For JABEL mode: set --release 8 to restrict to J8 APIs
                    // For JVMDG/MODERN: leave release unset (null) to allow modern stdlib APIs
                    if (mode == ModernJavaSyntaxMode.JABEL) {
                        jc.getOptions()
                            .getRelease()
                            .set(8);
                    } else if (mode.requiresModernStdlib()) {
                        jc.getOptions()
                            .getRelease()
                            .set((Integer) null);
                    }
                    jc.getJavaCompiler()
                        .set(compiler);
                });

            if (useJabel) {
                deps.add(JavaPlugin.ANNOTATION_PROCESSOR_CONFIGURATION_NAME, UpdateableConstants.NEWEST_JABEL);
                deps.add(JavaPlugin.TEST_ANNOTATION_PROCESSOR_CONFIGURATION_NAME, UpdateableConstants.NEWEST_JABEL);
                ((ModuleDependency) deps
                    .add(JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME, UpdateableConstants.NEWEST_JABEL))
                    .setTransitive(false);
                // Workaround for https://github.com/bsideup/jabel/issues/174
                deps.add(JavaPlugin.ANNOTATION_PROCESSOR_CONFIGURATION_NAME, "net.java.dev.jna:jna-platform:5.19.1");
                deps.add(
                    JavaPlugin.TEST_ANNOTATION_PROCESSOR_CONFIGURATION_NAME,
                    "net.java.dev.jna:jna-platform:5.19.1");
            }
        }

        // Set up Kotlin if enabled
        project.getPlugins()
            .withId("org.jetbrains.kotlin.jvm", plugin -> {
                final KotlinBaseExtension kotlin = (KotlinBaseExtension) project.getExtensions()
                    .getByName("kotlin");
                kotlin.jvmToolchain(8);
                final Set<String> disabledKotlinTasks = ImmutableSet.of(
                    "kaptGenerateStubsMcLauncherKotlin",
                    "kaptGenerateStubsPatchedMcKotlin",
                    "kaptGenerateStubsInjectedTagsKotlin",
                    "compileMcLauncherKotlin",
                    "compilePatchedMcKotlin",
                    "compileInjectedTagsKotlin",
                    "kaptMcLauncherKotlin",
                    "kaptPatchedMcKotlin",
                    "kaptInjectedTagsKotlin",
                    "kspMcLauncherKotlin",
                    "kspPatchedMcKotlin",
                    "kspInjectedTagsKotlin");
                tasks.configureEach(t -> {
                    if (disabledKotlinTasks.contains(t.getName())) {
                        t.setEnabled(false);
                    }
                });
            });

        // Set up basic project settings
        project.setGroup(
            gtnh.configuration.useModGroupForPublishing ? gtnh.configuration.modGroup : "com.github.GTNewHorizons");
        // Default project.version to modVersion if no version has been set manually
        if (project.getVersion() == Project.DEFAULT_VERSION) {
            var ext = project.getExtensions()
                .getExtraProperties();
            project
                .setVersion(
                    new ProviderToStringWrapper(
                        project.provider(
                            () -> ext.has(GTNHConstants.MOD_VERSION_PROPERTY)
                                ? ext.get(GTNHConstants.MOD_VERSION_PROPERTY)
                                    .toString()
                                : Project.DEFAULT_VERSION)));
        }
        final BasePluginExtension base = project.getExtensions()
            .getByType(BasePluginExtension.class);
        if (!gtnh.configuration.customArchiveBaseName.isEmpty()) {
            base.getArchivesName()
                .set(gtnh.configuration.customArchiveBaseName);
        } else {
            base.getArchivesName()
                .set(gtnh.configuration.modId);
        }

        final MinecraftExtension minecraft = project.getExtensions()
            .getByType(MinecraftExtension.class);
        final MCPTasks mcpTasks = project.getExtensions()
            .getByType(MCPTasks.class);
        final ModUtils modUtils = project.getExtensions()
            .getByType(ModUtils.class);

        // Tag injection
        if (!gtnh.configuration.replaceGradleTokenInFile.isEmpty()) {
            for (final String f : gtnh.configuration.replaceGradleTokenInFile.split(",")) {
                minecraft.getTagReplacementFiles()
                    .add(f.trim());
            }
            gtnh.logger.warn("replaceGradleTokenInFile is deprecated! Consider using generateGradleTokenClass");
        }
        if (!gtnh.configuration.generateGradleTokenClass.isEmpty()) {
            final String klass = gtnh.configuration.generateGradleTokenClass;
            tasks.named("injectTags", InjectTagsTask.class)
                .configure(
                    t -> {
                        t.getOutputClassName()
                            .set(klass);
                    });
        }
        if (!gtnh.configuration.deprecatedGradleTokenModId.isEmpty()) {
            minecraft.getInjectedTags()
                .put(gtnh.configuration.deprecatedGradleTokenModId, gtnh.configuration.modId);
        }
        if (!gtnh.configuration.deprecatedGradleTokenGroupName.isEmpty()) {
            minecraft.getInjectedTags()
                .put(gtnh.configuration.deprecatedGradleTokenGroupName, gtnh.configuration.modGroup);
        }
        if (!gtnh.configuration.deprecatedGradleTokenModName.isEmpty()) {
            minecraft.getInjectedTags()
                .put(gtnh.configuration.deprecatedGradleTokenModName, gtnh.configuration.modName);
        }
        if (gtnh.configuration.replaceGradleTokenInFile.isEmpty()) {
            if (!gtnh.configuration.deprecatedGradleTokenModId.isEmpty()) {
                gtnh.logger.error("gradleTokenModId is deprecated! The field will no longer be generated.");
            }
            if (!gtnh.configuration.deprecatedGradleTokenGroupName.isEmpty()) {
                gtnh.logger.error("gradleTokenModGroup is deprecated! The field will no longer be generated.");
            }
            if (!gtnh.configuration.deprecatedGradleTokenModName.isEmpty()) {
                gtnh.logger.error("gradleTokenModName is deprecated! The field will no longer be generated.");
            }
        }
        if (!gtnh.configuration.gradleTokenVersion.isEmpty()) {
            ExtraPropertiesExtension extraProps = project.getExtensions()
                .getExtraProperties();
            minecraft.getInjectedTags()
                .put(
                    gtnh.configuration.gradleTokenVersion,
                    project.getProviders()
                        .provider(
                            () -> Objects.requireNonNull(extraProps.get(GTNHConstants.MOD_VERSION_PROPERTY))
                                .toString()));
        }

        // Other assorted settings
        if (gtnh.configuration.enableGenericInjection) {
            minecraft.getInjectMissingGenerics()
                .set(true);
        }
        minecraft.getUsername()
            .set(gtnh.configuration.developmentEnvironmentUserName);
        minecraft.getLwjgl3Version()
            .set(UpdateableConstants.NEWEST_LWJGL3);
        minecraft.getExtraRunJvmArguments()
            .add("-ea:" + gtnh.configuration.modGroup);
        minecraft.getLwjgl3BindingsWithoutNatives()
            .set(List.of("harfbuzz"));
        minecraft.getLwjgl3Bindings()
            .set(
                List.of("freetype", "jemalloc", "nuklear", "openal", "opengl", "sdl", "spng", "stb", "tinyfd", "zstd"));

        // Blowdryer is present in some old mod builds, do not propagate it further as a dependency
        // IC2 has no reobf jars in its Maven
        minecraft.getGroupsToExcludeFromAutoReobfMapping()
            .addAll("com.diffplug", "com.diffplug.durian", "net.industrial-craft");

        // Ensure IC2 gets deobfed by RFG
        if (gtnh.configuration.useIC2FromCurseforge) {
            modUtils.deobfuscate(UpdateableConstants.NEWEST_IC2_SPEC);
        }

        // Custom reobfuscation auto-mappings
        project.getConfigurations()
            .configureEach(c -> {
                if (gtnh.configuration.useIC2FromCurseforge) {
                    final DependencySubstitutions ds = c.getResolutionStrategy()
                        .getDependencySubstitution();
                    ds.substitute(ds.module("net.industrial-craft:industrialcraft-2:2.2.828-experimental"))
                        .using(ds.module(UpdateableConstants.NEWEST_IC2_SPEC))
                        .withoutClassifier()
                        .because("Use a much more reliable Maven repository for IC2");
                } else {
                    c.getDependencies()
                        .configureEach(dep -> {
                            if (dep instanceof ExternalModuleDependency mdep) {
                                if ("net.industrial-craft".equals(mdep.getGroup())
                                    && "industrialcraft-2".equals(mdep.getName())) {
                                    // https://www.curseforge.com/minecraft/mc-mods/industrial-craft/files/2353971
                                    project.getDependencies()
                                        .add(
                                            mcpTasks.getReobfJarConfiguration()
                                                .getName(),
                                            UpdateableConstants.NEWEST_IC2_SPEC);
                                }
                            }
                        });
                }
                final ObfuscationAttribute obfuscationAttr = c.getAttributes()
                    .getAttribute(ObfuscationAttribute.OBFUSCATION_ATTRIBUTE);
                if (obfuscationAttr == null || !obfuscationAttr.getName()
                    .equals(ObfuscationAttribute.SRG)) {
                    return;
                }
                c.getResolutionStrategy()
                    .eachDependency(details -> {
                        final ModuleVersionSelector requested = details.getRequested();
                        // Remap CoFH core cursemaven dev jar to the obfuscated version for runObfClient/Server
                        if ("curse.maven".equals(requested.getGroup()) && requested.getName()
                            .endsWith("-69162")
                            && requested.getVersion()
                                .equals("2388751")) {
                            details.useVersion("2388750");
                            details.because("Pick obfuscated jar");
                        }
                    });
            });

        // mcmod.info processing
        {
            final MapProperty<String, String> props = getMcmodInfoProperties();
            final Provider<String> modVersion = gtnh.getProviderFactory()
                .provider(
                    () -> Objects.requireNonNull(project.getVersion())
                        .toString());
            props.put("minecraftVersion", minecraft.getMcVersion());
            props.put("modId", gtnh.configuration.modId);
            props.put("modName", gtnh.configuration.modName);
            props.put("modVersion", modVersion);
        }

        // In its own task, as the version would make processResources copy every resource again on each commit. Unless
        // build scripts change processResources, as their rules may be about this file or use the version too.
        final SourceSet mainSourceSet = java.getSourceSets()
            .getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        final FileTree mcmodInfo = mainSourceSet.getResources()
            .matching(files -> files.include(MCMOD_INFO));
        final Provider<Directory> mcmodInfoDir = project.getLayout()
            .getBuildDirectory()
            .dir("generated/resources/mcmodInfo");
        final TaskProvider<ProcessResources> processResources = tasks.named("processResources", ProcessResources.class);
        final Provider<Boolean> separateMcmodInfo = project.provider(() -> !hasCustomRules(processResources.get()));
        final TaskProvider<Copy> processMcmodInfo = tasks.register("processMcmodInfo", Copy.class, t -> {
            t.setDescription("Expands the mod properties in mcmod.info");
            t.from((Callable<Object>) () -> separateMcmodInfo.get() ? mcmodInfo : List.of());
            t.into(mcmodInfoDir);
            // These may write to the resource folders
            t.dependsOn(
                (Callable<Object>) () -> processResources.get()
                    .getDependsOn());
        });
        mainSourceSet.getOutput()
            .dir(ImmutableMap.of("builtBy", processMcmodInfo), mcmodInfoDir);
        processResources.configure(t -> { t.exclude(SPOTLESS_SCRIPT); });
        project.afterEvaluate(p -> {
            processMcmodInfo.configure(t -> {
                final Map<String, String> expandedProperties = getMcmodInfoProperties().get();
                t.getInputs()
                    .properties(expandedProperties);
                t.filesMatching(MCMOD_INFO, fcd -> { fcd.expand(expandedProperties); });
            });
            processResources.configure(t -> {
                final Map<String, String> expandedProperties = getMcmodInfoProperties().get();
                final Object mainResources = mainSourceSet.getResources();
                final File projectDir = project.getProjectDir();
                final Provider<Boolean> onlyMainMcmodInfo = project
                    .provider(() -> addsOnlyOtherFiles(t, mainResources, projectDir));
                // Without one in the main resources, or with other sources build scripts added, one may come from them
                t.getInputs()
                    .property(
                        "mcmodInfoProperties",
                        separateMcmodInfo.zip(onlyMainMcmodInfo, (separate, only) -> separate && only)
                            .zip(
                                mcmodInfo.getElements(),
                                (separate, files) -> separate && !files.isEmpty() ? Map.<String, String>of()
                                    : expandedProperties));
                // Unlike filesMatching, this doesn't count as a custom action
                for (final CopySpecInternal spec : t.getRootSpec()
                    .getChildren()) {
                    spec.appendCachingSafeCopyAction(fcd -> {
                        if (!MCMOD_INFO.equals(fcd.getSourcePath())) {
                            return;
                        }
                        // processMcmodInfo only writes the one at the root, other copies stay here
                        if (separateMcmodInfo.get() && MCMOD_INFO.equals(fcd.getPath())
                            && mcmodInfo.contains(fcd.getFile())) {
                            fcd.exclude();
                        } else {
                            fcd.expand(expandedProperties);
                        }
                    });
                }
            });
        });
        // Configure the output manifest
        final TaskProvider<Jar> devJar = tasks.named("jar", Jar.class);
        final TaskProvider<ReobfuscatedJar> obfJar = tasks.named("reobfJar", ReobfuscatedJar.class);
        devJar.configure(t -> {
            final Manifest manifest = t.getManifest();
            final PropertiesConfiguration props = gtnh.configuration;
            if (!props.containsMixinsAndOrCoreModOnly && (props.usesMixins || !props.coreModClass.isEmpty())) {
                manifest.attributes(ImmutableMap.of("FMLCorePluginContainsFMLMod", true));
            }
            if (!props.accessTransformersFile.isEmpty()) {
                manifest.attributes(ImmutableMap.of("FMLAT", props.accessTransformersFile));
            }
            if (!props.coreModClass.isEmpty()) {
                manifest.attributes(ImmutableMap.of("FMLCorePlugin", props.modGroup + "." + props.coreModClass));
            }
            if (props.usesMixins) {
                manifest.attributes(
                    ImmutableMap.of(
                        "TweakClass",
                        "org.spongepowered.asm.launch.MixinTweaker",
                        "MixinConfigs",
                        "mixins." + props.modId + ".json",
                        "ForceLoadAsMod",
                        !props.containsMixinsAndOrCoreModOnly));
            }
        });
        project.getExtensions()
            .getExtraProperties()
            .set("publishableDevJar", devJar);
        project.getExtensions()
            .getExtraProperties()
            .set("publishableObfJar", obfJar);

        // API Jar
        final String modGroupPath = gtnh.configuration.modGroup.replace('.', '/');
        final String apiPackagePath = gtnh.configuration.apiPackage.replace('.', '/');
        final SourceSetContainer sourceSets = project.getExtensions()
            .getByType(JavaPluginExtension.class)
            .getSourceSets();
        final TaskProvider<Jar> apiJar = tasks.register("apiJar", Jar.class, t -> {
            final SourceSet main = sourceSets.getByName("main");
            t.from(main.getOutput(), cs -> { cs.include(modGroupPath + "/" + apiPackagePath + "/**"); });
            t.from(main.getAllSource(), cs -> {
                cs.include(modGroupPath + "/" + apiPackagePath + "/**");
                // The output already has the processed resources
                cs.setDuplicatesStrategy(DuplicatesStrategy.EXCLUDE);
            });
            t.from(
                main.getResources()
                    .getSrcDirs(),
                cs -> { cs.include("LICENSE"); });
            t.getArchiveClassifier()
                .set("api");
        });

        if (!gtnh.configuration.apiPackage.isEmpty()) {
            project.getExtensions()
                .getExtraProperties()
                .set("publishableApiJar", apiJar);
        }

        // Artifacts
        if (!gtnh.configuration.noPublishedSources) {
            tasks.named("assemble")
                .configure(t -> t.dependsOn(tasks.named("sourcesJar")));
        }
        if (!gtnh.configuration.apiPackage.isEmpty()) {
            tasks.named("assemble")
                .configure(t -> t.dependsOn(tasks.named("apiJar")));
        }

        // run dir config for RFG run tasks
        for (String clientTaskName : ImmutableSet.of("runClient", "runVanillaClient", "runObfClient")) {
            tasks.named(clientTaskName, RunMinecraftTask.class)
                .configure(t -> t.setWorkingDir(gtnh.configuration.runClientDirectory));
        }
        for (String serverTaskName : ImmutableSet.of("runServer", "runVanillaServer", "runObfServer")) {
            tasks.named(serverTaskName, RunMinecraftTask.class)
                .configure(t -> t.setWorkingDir(gtnh.configuration.runServerDirectory));
        }
    }

    /** @return Whether it only adds single files other than mcmod.info to the main resources, like RFG's refmap */
    private static boolean addsOnlyOtherFiles(ProcessResources task, Object mainResources, File projectDir) {
        // The Java plugin adds them to the main spec, a child of the root. Build scripts' from() goes below it.
        for (final CopySpecInternal mainSpec : task.getRootSpec()
            .getChildren()) {
            if (!addsOnlyOtherFiles(mainSpec, mainResources, projectDir)) {
                return false;
            }
        }
        return true;
    }

    /** @param mainResources The main resources, if this spec may hold them without copying mcmod.info elsewhere */
    private static boolean addsOnlyOtherFiles(CopySpecInternal spec, @Nullable Object mainResources, File projectDir) {
        if (spec instanceof DefaultCopySpec copySpec) {
            for (final Object source : copySpec.getSourcePaths()) {
                if (source != mainResources && !isFileNotNamedMcmodInfo(source, projectDir)) {
                    return false;
                }
            }
        }
        for (final CopySpecInternal child : spec.getChildren()) {
            if (!addsOnlyOtherFiles(child, null, projectDir)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isFileNotNamedMcmodInfo(Object source, File projectDir) {
        final File file = asFile(source, projectDir);
        return file != null && !file.getName()
            .equals(MCMOD_INFO);
    }

    /** Doesn't read task outputs, as they may not exist yet: whether those are files is unknown. */
    private static @Nullable File asFile(Object source, File projectDir) {
        Object value = source;
        if (value instanceof ProviderInternal<?> provider) {
            final boolean[] produced = { false };
            provider.getProducer()
                .visitProducerTasks(task -> produced[0] = true);
            if (produced[0]) {
                return null;
            }
            value = provider.getOrNull();
        }
        if (value instanceof RegularFile regularFile) {
            return regularFile.getAsFile();
        }
        File file = value instanceof File plainFile ? plainFile : null;
        if (value instanceof CharSequence path) {
            try {
                file = projectDir.toPath()
                    .resolve(path.toString())
                    .toFile();
            } catch (InvalidPathException e) {
                // Like a URI, which Gradle reads too
                return null;
            }
        }
        return file != null && file.isFile() ? file : null;
    }

    /**
     * Only looks at the settings, not the files: those may not exist yet.
     *
     * @return Whether build scripts changed how processResources copies the main resources
     */
    private static boolean hasCustomRules(ProcessResources task) {
        final CopySpecInternal rootSpec = task.getRootSpec();
        if (ArchiveFastPath.canBeSkipped(task) || task.getActions()
            .size() > 1 || rootSpec.hasCustomActions()) {
            return true;
        }
        for (final CopySpecInternal mainSpec : rootSpec.getChildren()) {
            final CopySpecResolver rules = mainSpec.buildResolverRelativeToParent(rootSpec.buildRootResolver());
            if (!rules.getAllIncludes()
                .isEmpty()
                || !List.of(SPOTLESS_SCRIPT)
                    .equals(rules.getAllExcludes())
                || !rules.getAllIncludeSpecs()
                    .isEmpty()
                || !rules.getAllExcludeSpecs()
                    .isEmpty()
                || !rules.isDefaultDuplicateStrategy()
                || !Charset.defaultCharset()
                    .name()
                    .equals(rules.getFilteringCharset())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes the toolchain version based on the mode and optional forced version. Note: For JVM_DOWNGRADER mode,
     * JVMDowngraderModule handles the full computation including multi-release version considerations.
     * This method provides a simpler computation for ToolchainModule's needs.
     */
    private static int computeToolchainVersion(ModernJavaSyntaxMode mode, int forcedVersion) {
        if (forcedVersion != -1) {
            return forcedVersion;
        }
        return switch (mode) {
            case FALSE -> 8;
            case JABEL -> 17;
            case JVM_DOWNGRADER, MODERN -> 25;
        };
    }
}
