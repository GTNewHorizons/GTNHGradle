package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Copies the base classes of a multi-release jar, so a JVM loads those from it while multi-release stays on for every
 * other jar. Only what the compilers wrote is kept: resources would come before the ones further down the classpath,
 * and classes that other sources added to the jar stay out, as when tests read the class directories.
 */
@DisableCachingByDefault(because = "Copies compressed entries as they are, cheaper than a cache lookup")
public abstract class BaseClassesJarTask extends DefaultTask {

    private static final String VERSIONS_DIR = "META-INF/versions/";

    /** @return The multi-release jar */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getInputJar();

    /** @return The directories the compilers wrote to, only their files are kept */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getCompiledFiles();

    /** @return The jar to write */
    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    /**
     * Writes the output jar.
     *
     * @throws IOException If a jar can't be read or written
     */
    @TaskAction
    public void copyBaseClasses() throws IOException {
        final File jar = getInputJar().get()
            .getAsFile();
        final Set<String> compiled = new HashSet<>();
        getCompiledFiles().getAsFileTree()
            .visit(file -> compiled.add(file.getPath()));
        final Set<String> entries = new HashSet<>();
        try (ZipFile zip = new ZipFile(jar)) {
            zip.stream()
                .map(ZipEntry::getName)
                .filter(
                    name -> !name.startsWith(VERSIONS_DIR) && (compiled.contains(name) || isNestedIn(compiled, name)))
                .forEach(name -> ArchiveFastPath.addWithParents(entries, name));
        }
        ArchiveFastPath.copyEntries(
            jar.toPath(),
            getOutputJar().get()
                .getAsFile()
                .toPath(),
            entries);
    }

    /** @return Whether it is a class nested in a compiled one, which the downgrader may have added */
    private static boolean isNestedIn(Set<String> compiled, String name) {
        final int nested = name.indexOf('$', name.lastIndexOf('/') + 1);
        return nested > 0 && name.endsWith(".class") && compiled.contains(name.substring(0, nested) + ".class");
    }
}
