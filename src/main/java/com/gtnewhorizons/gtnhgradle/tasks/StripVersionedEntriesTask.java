package com.gtnewhorizons.gtnhgradle.tasks;

import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import com.gtnewhorizons.retrofuturagradle.shadow.org.apache.commons.compress.archivers.zip.ZipFile;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Copies a multi-release jar without its {@code META-INF/versions/} entries, so a JVM loads the base classes from it
 * while multi-release stays on for every other jar.
 */
@DisableCachingByDefault(because = "Copies compressed entries as they are, cheaper than a cache lookup")
public abstract class StripVersionedEntriesTask extends DefaultTask {

    private static final String VERSIONS_DIR = "META-INF/versions/";

    /** @return The multi-release jar */
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getInputJar();

    /** @return The jar to write */
    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    /**
     * Writes the output jar.
     *
     * @throws IOException If a jar can't be read or written
     */
    @TaskAction
    public void strip() throws IOException {
        final Path target = getOutputJar().get()
            .getAsFile()
            .toPath();
        Files.createDirectories(target.getParent());
        try (ZipFile in = new ZipFile(
            getInputJar().get()
                .getAsFile()
                .toPath());
            ZipArchiveOutputStream out = new ZipArchiveOutputStream(target)) {
            in.copyRawEntries(
                out,
                entry -> !entry.getName()
                    .startsWith(VERSIONS_DIR));
        }
    }
}
