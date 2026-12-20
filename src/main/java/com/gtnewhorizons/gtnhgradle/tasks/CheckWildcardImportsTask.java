package com.gtnewhorizons.gtnhgradle.tasks;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileType;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.ChangeType;
import org.gradle.work.DisableCachingByDefault;
import org.gradle.work.FileChange;
import org.gradle.work.InputChanges;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fails on non-static wildcard imports like {@code import java.util.*;}, skipping imports between
 * {@code CHECKSTYLE:OFF} and {@code CHECKSTYLE:ON} comments. Only reads the files changed since the last run.
 */
@DisableCachingByDefault(because = "Only reads the start of the changed source files, cheaper than a cache lookup")
public abstract class CheckWildcardImportsTask extends DefaultTask {

    private static final Pattern WILDCARD_IMPORT = Pattern.compile(
        // Not \b, which only counts ASCII as word characters since Java 19
        "(?<!\\p{javaJavaIdentifierPart})import\\s+(?!static(?!\\p{javaJavaIdentifierPart}))(\\p{javaJavaIdentifierPart}+(?:\\s*\\.\\s*\\p{javaJavaIdentifierPart}+)*)\\s*\\.\\s*\\*\\s*;");
    private static final String TEXT_BLOCK = "\"\"\"";
    /** What isn't code: the start of a comment or text block, or a whole string or character */
    private static final Pattern COMMENT_OR_LITERAL = Pattern.compile(
        "//|/\\*|" + TEXT_BLOCK + "|\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"?|'[^'\\\\]*+(?:\\\\.[^'\\\\]*+)*+'?");
    private static final String SUPPRESSION_OFF = "CHECKSTYLE:OFF";
    private static final String SUPPRESSION_ON = "CHECKSTYLE:ON";

    /** @return The Java source files to check */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getSource();

    /** @return The wildcard imports found per source file, kept for the files not read again */
    @OutputFile
    public abstract RegularFileProperty getResultsFile();

    /**
     * Checks the changed source files, then fails if any source file has a wildcard import.
     *
     * @param inputChanges The changed source files
     * @throws IOException If a source file or the results file can't be read or written
     */
    @TaskAction
    public void checkImports(InputChanges inputChanges) throws IOException {
        final Path resultsFile = getResultsFile().get()
            .getAsFile()
            .toPath();
        final Map<String, List<String>> results = inputChanges.isIncremental() ? readResults(resultsFile)
            : new TreeMap<>();
        for (final FileChange change : inputChanges.getFileChanges(getSource())) {
            if (change.getFileType() == FileType.DIRECTORY) {
                continue;
            }
            results.remove(change.getNormalizedPath());
            if (change.getChangeType() != ChangeType.REMOVED) {
                final List<String> found = findWildcardImports(change.getFile());
                if (!found.isEmpty()) {
                    results.put(change.getNormalizedPath(), found);
                }
            }
        }
        writeResults(resultsFile, results);

        if (!results.isEmpty()) {
            final StringBuilder message = new StringBuilder(
                "Wildcard imports found. Replace them with explicit imports, or put them between"
                    + " // CHECKSTYLE:OFF and // CHECKSTYLE:ON comments (static wildcard imports are allowed):");
            for (final List<String> found : results.values()) {
                for (final String wildcardImport : found) {
                    message.append("\n  ")
                        .append(wildcardImport);
                }
            }
            throw new GradleException(message.toString());
        }
    }

    /**
     * Reads package and import statements up to the first type declaration.
     *
     * @param file The Java source file
     * @return One "file:line: import" entry per non-static wildcard import
     * @throws IOException If the file can't be read
     */
    static List<String> findWildcardImports(File file) throws IOException {
        final HeaderScanner scanner = new HeaderScanner(file);
        // Unlike Files.newBufferedReader, replaces malformed input instead of failing
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            while (line != null && scanner.scanLine(line)) {
                line = reader.readLine();
            }
        }
        return scanner.found;
    }

    private static final class HeaderScanner {

        private final File file;
        private final List<String> found = new ArrayList<>();
        private final StringBuilder statement = new StringBuilder();
        /** The end of the block comment or text block being read */
        private @Nullable String blockEnd;
        private boolean suppressed;
        private boolean seenPackageOrImport;
        /** An annotation name ended a line, its arguments may follow */
        private boolean afterAnnotationName;
        private int annotationParens;
        private int statementLine;
        private int lineNumber;

        private HeaderScanner(File file) {
            this.file = file;
        }

        /** @return false once the header is over */
        private boolean scanLine(String line) {
            lineNumber++;
            final Matcher skipped = COMMENT_OR_LITERAL.matcher(line);
            int i = 0;
            while (true) {
                if (blockEnd != null) {
                    final int end = line.indexOf(blockEnd, i);
                    if (!blockEnd.equals(TEXT_BLOCK)) {
                        readComment(line.substring(i, end < 0 ? line.length() : end));
                    }
                    if (end < 0) {
                        return true;
                    }
                    i = end + blockEnd.length();
                    blockEnd = null;
                }
                final boolean hasNext = skipped.find(i);
                if (!scanCode(line.substring(i, hasNext ? skipped.start() : line.length()))) {
                    return false;
                }
                if (!hasNext) {
                    return true;
                }
                i = skipped.end();
                final String token = skipped.group();
                if (token.equals("//")) {
                    readComment(line.substring(i));
                    return true;
                } else if (token.equals("/*")) {
                    blockEnd = "*/";
                } else if (token.equals(TEXT_BLOCK)) {
                    blockEnd = TEXT_BLOCK;
                }
            }
        }

        /** Like Checkstyle's SuppressionCommentFilter, a suppression comment applies from its position onwards */
        private void readComment(String comment) {
            final int off = comment.lastIndexOf(SUPPRESSION_OFF);
            final int on = comment.lastIndexOf(SUPPRESSION_ON);
            if (off > on) {
                suppressed = true;
            } else if (on > off) {
                suppressed = false;
            }
        }

        /** @return false once the header is over */
        private boolean scanCode(String text) {
            String code = text.trim();
            while (!code.isEmpty()) {
                if (statement.isEmpty()) {
                    if (code.charAt(0) == ';') {
                        code = code.substring(1)
                            .trim();
                        continue;
                    }
                    final boolean annotationArguments = afterAnnotationName && code.charAt(0) == '(';
                    afterAnnotationName = false;
                    if (!seenPackageOrImport
                        && (annotationParens > 0 || code.charAt(0) == '@' || annotationArguments)) {
                        code = skipAnnotation(code);
                        continue;
                    }
                    if (!startsWithKeyword(code, "package") && !startsWithKeyword(code, "import")) {
                        return false;
                    }
                    seenPackageOrImport = true;
                    statementLine = lineNumber;
                }
                final int end = code.indexOf(';');
                if (end < 0) {
                    statement.append(code)
                        .append(' ');
                    return true;
                }
                statement.append(code, 0, end + 1);
                final Matcher matcher = WILDCARD_IMPORT.matcher(statement);
                while (!suppressed && matcher.find()) {
                    final String name = matcher.group(1)
                        .replaceAll("\\s+", "");
                    found.add(file + ":" + statementLine + ": import " + name + ".*;");
                }
                statement.setLength(0);
                code = code.substring(end + 1)
                    .trim();
            }
            return true;
        }

        /** @return What follows the annotation on this line, annotationParens carries the rest to the next ones */
        private String skipAnnotation(String code) {
            String rest = code;
            if (annotationParens == 0) {
                if (rest.charAt(0) == '@') {
                    rest = rest.substring(1)
                        .trim();
                    int nameEnd = 0;
                    while (nameEnd < rest.length()
                        && (Character.isJavaIdentifierPart(rest.charAt(nameEnd)) || rest.charAt(nameEnd) == '.')) {
                        nameEnd++;
                    }
                    rest = rest.substring(nameEnd)
                        .trim();
                    afterAnnotationName = rest.isEmpty();
                }
                if (!rest.startsWith("(")) {
                    return rest;
                }
            }
            for (int i = 0; i < rest.length(); i++) {
                final char c = rest.charAt(i);
                if (c == '(') {
                    annotationParens++;
                } else if (c == ')' && --annotationParens == 0) {
                    return rest.substring(i + 1)
                        .trim();
                }
            }
            return "";
        }
    }

    private static boolean startsWithKeyword(String code, String keyword) {
        return code.startsWith(keyword)
            && (code.length() == keyword.length() || !Character.isJavaIdentifierPart(code.charAt(keyword.length())));
    }

    private static Map<String, List<String>> readResults(Path resultsFile) throws IOException {
        final Map<String, List<String>> results = new TreeMap<>();
        if (Files.isRegularFile(resultsFile)) {
            for (final String line : Files.readAllLines(resultsFile, StandardCharsets.UTF_8)) {
                final int tab = line.indexOf('\t');
                if (tab > 0) {
                    results.computeIfAbsent(line.substring(0, tab), k -> new ArrayList<>())
                        .add(line.substring(tab + 1));
                }
            }
        }
        return results;
    }

    private static void writeResults(Path resultsFile, Map<String, List<String>> results) throws IOException {
        final List<String> lines = new ArrayList<>();
        results.forEach((path, found) -> found.forEach(wildcardImport -> lines.add(path + "\t" + wildcardImport)));
        Files.createDirectories(resultsFile.getParent());
        Files.write(resultsFile, lines, StandardCharsets.UTF_8);
    }
}
