package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.api.Action;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.jvm.tasks.Jar;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the checks of {@link ArchiveFastPath} */
class ArchiveFastPathTest {

    @TempDir
    File dir;

    private Project newProject() {
        return ProjectBuilder.builder()
            .withProjectDir(dir)
            .build();
    }

    private boolean packsEverything(Action<Jar> configuration) {
        return ArchiveFastPath.packsEverything(
            newProject().getTasks()
                .create("jar", Jar.class, configuration),
            Set.of("META-INF/INDEX.LIST"));
    }

    @Test
    void jarsWithTheDefaultRulesPackEverything() {
        assertTrue(packsEverything(jar -> {}));
        assertTrue(packsEverything(jar -> jar.from("src")));
        assertTrue(packsEverything(jar -> jar.exclude("META-INF/INDEX.LIST")));
    }

    @Test
    void jarsWithCustomRulesMayLackFiles() {
        assertFalse(packsEverything(jar -> jar.include("**/*.class")), "include");
        assertFalse(packsEverything(jar -> jar.exclude("**/*.class")), "exclude");
        assertFalse(packsEverything(jar -> jar.exclude(file -> file.isDirectory())), "exclude spec");
        assertFalse(packsEverything(jar -> jar.rename(name -> name + ".txt")), "rename");
        assertFalse(packsEverything(jar -> jar.into("nested")), "into");
        assertFalse(packsEverything(jar -> jar.from("src", spec -> spec.exclude("a"))), "nested exclude");
        assertFalse(packsEverything(jar -> jar.doFirst(task -> {})), "doFirst");
        assertFalse(packsEverything(jar -> jar.doLast(task -> {})), "doLast");
    }

    @Test
    void jarsThatMayNotBeBuiltAreNotReused() {
        assertFalse(packsEverything(jar -> jar.setEnabled(false)), "enabled");
        assertFalse(packsEverything(jar -> jar.onlyIf(task -> false)), "onlyIf");
        assertFalse(packsEverything(jar -> jar.onlyIf("a reason", task -> false)), "onlyIf with a reason");
    }

    @Test
    void findsTheTasksATaskRunsAfter() {
        final Project project = newProject();
        final Task test = project.task("test");
        final Task check = project.task("check")
            .dependsOn(test);
        final Task reports = project.task("reports")
            .mustRunAfter(check);
        final Task jar = project.task("jar")
            .dependsOn("reports");
        final Task compile = project.task("compile");
        test.dependsOn(compile);

        for (final Task later : List.of(check, reports, jar)) {
            assertTrue(ArchiveFastPath.runsAfter(later, test), later.getName());
        }
        assertTrue(ArchiveFastPath.runsAfter(jar, compile));
        assertFalse(ArchiveFastPath.runsAfter(test, jar));
        assertFalse(ArchiveFastPath.runsAfter(compile, test));

        // Gradle drops this kind of order when tasks would depend on each other otherwise
        compile.shouldRunAfter(jar);
        assertFalse(ArchiveFastPath.runsAfter(test, jar));
    }

    @Test
    void neverReadsTheDependenciesOfTheTasksItLooksFor() {
        final Project project = newProject();
        final Task test = project.task("test");
        final Task shadowJar = project.task("shadowJar")
            .dependsOn(project.provider(() -> {
                throw new AssertionError("read the dependencies of shadowJar");
            }));
        final Task jar = project.task("jar")
            .dependsOn(shadowJar);

        assertTrue(ArchiveFastPath.runsAfter(jar, test, shadowJar));
        assertFalse(ArchiveFastPath.runsAfter(test, jar, shadowJar));
    }

    @Test
    void takesAbbreviatedExclusionsForAnyTask() {
        final Project project = newProject();
        final Task jar = project.task("jar");
        final Task downgradeJar = project.task("downgradeJar");
        project.task("checkWildcardImports");

        for (final String excluded : List.of("jar", ":jar", "downJ", ":downJ")) {
            project.getGradle()
                .getStartParameter()
                .setExcludedTaskNames(List.of(excluded));
            assertTrue(ArchiveFastPath.isExcluded(jar, downgradeJar), excluded);
        }
        for (final String excluded : List.of("checkWildcardImports", ":checkWildcardImports")) {
            project.getGradle()
                .getStartParameter()
                .setExcludedTaskNames(List.of(excluded));
            assertFalse(ArchiveFastPath.isExcluded(jar, downgradeJar), excluded);
        }
    }

    @Test
    void readsTheTimestampForAllEntries() {
        final Jar jar = newProject().getTasks()
            .create("jar", Jar.class);
        assertNull(ArchiveFastPath.entryTimestamp(jar));
        jar.getReproducibleFileTimestamp()
            .set(1234567890000L);
        assertEquals(1234567890000L, ArchiveFastPath.entryTimestamp(jar));
    }
}
