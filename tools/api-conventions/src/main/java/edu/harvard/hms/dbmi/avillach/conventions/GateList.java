package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * One CI gate's committed list of the paths it covers, read by the workflow that runs the gate and by
 * {@code service-module-in-every-gate}. Keeping the list in a plain file rather than inside the workflow YAML is
 * what lets a rule check it without parsing YAML.
 *
 * <p>Each line that is neither blank nor a {@code #} comment is a path, optionally followed by whitespace and one
 * of:
 *
 * <ul>
 *   <li>{@code exempt: <reason>}: the gate skips the path on purpose. The reason is required, because an
 *       unexplained exclusion outlives the person who added it.
 *   <li>{@code baseline}: the gate does not cover the path yet. The workflow fails once the path would pass the
 *       gate, so the baseline only shrinks.
 *   <li>anything else: the gate covers the path, and the text is an argument the workflow passes along, such as an
 *       image's build context.
 * </ul>
 */
public final class GateList {

    /** How a gate treats one listed path. */
    public enum Status {
        /** The gate runs on the path. */
        COVERED,
        /** The gate does not run on the path yet, and the workflow fails once it would pass. */
        BASELINE,
        /** The gate skips the path for a stated reason. */
        EXEMPT
    }

    /**
     * One listed path.
     *
     * @param path the slash-separated path relative to the repository root
     * @param status how the gate treats it
     * @param detail the argument of a covered entry, or the reason of an exempt one; empty otherwise
     */
    public record Entry(String path, Status status, String detail) {}

    private static final String EXEMPT_PREFIX = "exempt:";
    private static final String BASELINE_KEYWORD = "baseline";

    private final String name;
    private final Map<String, Entry> entries;

    private GateList(String name, Map<String, Entry> entries) {
        this.name = name;
        this.entries = entries;
    }

    /**
     * Reads a gate list from disk.
     *
     * @param root the repository root
     * @param relativePath the list's path relative to {@code root}, also used as its name in violation text
     * @return the parsed list
     * @throws IllegalStateException if the file does not exist, so a moved list fails the rule instead of passing
     *     it with nothing to compare
     */
    public static GateList load(Path root, String relativePath) {
        try (Reader reader = Files.newBufferedReader(root.resolve(relativePath), StandardCharsets.UTF_8)) {
            return parse(relativePath, reader);
        } catch (NoSuchFileException e) {
            throw new IllegalStateException(relativePath + " does not exist under " + root.toAbsolutePath().normalize(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Parses gate list text.
     *
     * @param name the list's name, used in violation and error text
     * @param source the list's text
     * @return the parsed list
     * @throws IllegalArgumentException on an exempt entry with no reason, or a path listed twice
     */
    public static GateList parse(String name, Reader source) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(source)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                String path = parts[0];
                String rest = parts.length > 1 ? parts[1].strip() : "";
                if (entries.containsKey(path)) {
                    throw new IllegalArgumentException(name + " lists " + path + " twice");
                }
                entries.put(path, entry(name, path, rest));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new GateList(name, Collections.unmodifiableMap(entries));
    }

    private static Entry entry(String name, String path, String rest) {
        if (rest.startsWith(EXEMPT_PREFIX)) {
            String reason = rest.substring(EXEMPT_PREFIX.length()).strip();
            if (reason.isEmpty()) {
                throw new IllegalArgumentException(name + " exempts " + path + " without a reason after 'exempt:'");
            }
            return new Entry(path, Status.EXEMPT, reason);
        }
        if (rest.equals(BASELINE_KEYWORD)) {
            return new Entry(path, Status.BASELINE, "");
        }
        return new Entry(path, Status.COVERED, rest);
    }

    /** @return the list's name, as given to {@link #parse} or {@link #load} */
    public String name() {
        return name;
    }

    /**
     * @param path a slash-separated path relative to the repository root
     * @return that path's entry, empty when the list does not name it
     */
    public Optional<Entry> entry(String path) {
        return Optional.ofNullable(entries.get(path));
    }

    /** @return every entry, in file order */
    public Collection<Entry> entries() {
        return entries.values();
    }
}
