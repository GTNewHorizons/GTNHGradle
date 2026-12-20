package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Unit tests for {@link BaseClassesJarTask} */
class BaseClassesJarTaskTest {

    @TempDir
    File dir;

    @Test
    void keepsOnlyWhatTheCompilersWrote() throws IOException {
        final File input = new File(dir, "input.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(input.toPath()))) {
            for (final String name : List.of(
                "META-INF/MANIFEST.MF",
                "META-INF/mod.kotlin_module",
                "META-INF/versions/17/pkg/Mod.class",
                "assets/mod/lang/en_US.lang",
                "mcmod.info",
                "pkg/Mod.class",
                "pkg/Mod$Inner.class",
                "pkg/Mod$jvmdg$Helper.class",
                "pkg/Other.class",
                "dependency/Library.class",
                "dependency/Library$Inner.class")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(name.getBytes());
            }
        }
        final File classes = new File(dir, "classes");
        final File kotlinModule = new File(classes, "META-INF/mod.kotlin_module");
        Files.createDirectories(
            kotlinModule.getParentFile()
                .toPath());
        Files.writeString(kotlinModule.toPath(), "module");
        for (final String compiled : List.of("pkg/Mod.class", "pkg/Mod$Inner.class", "pkg/Other.class")) {
            final File classFile = new File(classes, compiled);
            Files.createDirectories(
                classFile.getParentFile()
                    .toPath());
            Files.writeString(classFile.toPath(), compiled);
        }

        final BaseClassesJarTask task = ProjectBuilder.builder()
            .withProjectDir(dir)
            .build()
            .getTasks()
            .create("testJar", BaseClassesJarTask.class);
        final File output = new File(dir, "output.jar");
        task.getInputJar()
            .set(input);
        task.getCompiledFiles()
            .from(classes);
        task.getOutputJar()
            .set(output);
        task.copyBaseClasses();

        try (ZipFile zip = new ZipFile(output)) {
            assertEquals(
                Set.of(

                    "META-INF/mod.kotlin_module",

                    "pkg/Mod.class",
                    "pkg/Mod$Inner.class",
                    "pkg/Mod$jvmdg$Helper.class",
                    "pkg/Other.class"),
                zip.stream()
                    .map(ZipEntry::getName)
                    .collect(Collectors.toSet()));
        }
    }
}
