package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.api.Action;
import org.gradle.api.Project;
import org.gradle.jvm.tasks.Jar;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;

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

    private boolean canBeSkipped(Action<Jar> configuration) {
        return ArchiveFastPath.canBeSkipped(
            newProject().getTasks()
                .create("jar", Jar.class, configuration));
    }

    @Test
    void findsTasksThatMayBeSkipped() {
        assertFalse(canBeSkipped(jar -> {}));
        assertTrue(canBeSkipped(jar -> jar.setEnabled(false)), "enabled");
        assertTrue(canBeSkipped(jar -> jar.onlyIf(task -> false)), "onlyIf");
        assertTrue(canBeSkipped(jar -> jar.onlyIf("a reason", task -> false)), "onlyIf with a reason");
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
