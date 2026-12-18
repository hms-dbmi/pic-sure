package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Lists and checks the files git tracks under a repository root, for the rules that read source files instead
 * of compiled classes. Reading the index rather than walking the tree skips build output and anything ignored,
 * and makes an untracked scratch file irrelevant.
 */
public final class TrackedFiles {

    private TrackedFiles() {}

    /**
     * Lists the tracked files whose path the filter accepts.
     *
     * @param root the repository root
     * @param filter tests a slash-separated path relative to {@code root}
     * @return the accepted paths, slash-separated and relative to {@code root}, in the order git lists them
     * @throws IllegalStateException if git cannot be run or exits with an error, so a missing checkout fails
     *     the rule instead of passing it with nothing to check
     */
    public static List<String> list(Path root, Predicate<String> filter) {
        ProcessBuilder command = new ProcessBuilder("git", "ls-files", "-z").directory(root.toFile()).redirectErrorStream(true);
        try {
            Process process = command.start();
            String output;
            try (InputStream stdout = process.getInputStream()) {
                output = new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("git ls-files failed in " + root + " (exit " + exit + "): " + output.strip());
            }
            List<String> paths = new ArrayList<>();
            for (String path : output.split("\0")) {
                if (!path.isEmpty() && filter.test(path)) {
                    paths.add(path);
                }
            }
            return paths;
        } catch (IOException e) {
            throw new IllegalStateException("could not run git ls-files in " + root, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while running git ls-files in " + root, e);
        }
    }

    /**
     * Applies a file rule to every listed path that exists as a regular file. A path git tracks but the working
     * tree has deleted is skipped.
     *
     * @param root the repository root
     * @param paths slash-separated paths relative to {@code root}, as {@link #list} returns them
     * @param rule takes a path and the file's full text and returns its violations
     * @return every violation, in path order
     * @throws UncheckedIOException if a listed file cannot be read
     */
    public static List<String> check(Path root, List<String> paths, BiFunction<String, String, List<String>> rule) {
        List<String> violations = new ArrayList<>();
        for (String path : paths) {
            Path file = root.resolve(path);
            if (Files.isRegularFile(file)) {
                try {
                    violations.addAll(rule.apply(path, Files.readString(file)));
                } catch (IOException e) {
                    throw new UncheckedIOException("could not read " + file, e);
                }
            }
        }
        return violations;
    }

    /**
     * Returns the file name, the part of a slash-separated path after its last slash.
     *
     * @param path a slash-separated path
     * @return the final segment, or {@code path} itself when it has no slash
     */
    public static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
