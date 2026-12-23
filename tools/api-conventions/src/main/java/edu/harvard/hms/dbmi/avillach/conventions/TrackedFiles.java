package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Lists the files git tracks under a repository root. Rules that read files rather than compiled classes use it,
 * because reading the index skips build output and anything ignored, and makes an untracked scratch file
 * irrelevant.
 */
public final class TrackedFiles {

    private TrackedFiles() {}

    /**
     * Runs {@code git ls-files} in {@code root}.
     *
     * @param root the repository root
     * @return slash-separated paths relative to {@code root}, in the order git lists them
     * @throws IllegalStateException if git cannot be run or exits with an error, so a missing checkout fails the
     *     calling rule instead of passing it with nothing to check
     */
    public static List<String> list(Path root) {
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
                if (!path.isEmpty()) {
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
}
