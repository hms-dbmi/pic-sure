package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One container-runtime volume per session, named {@code sbx-scratch-<sid>}. The volume is the only writable area the sandbox gets, mounted
 * at {@link #SANDBOX_PATH}. Where the volume's bytes sit on the host is the runtime's storage root ({@code data-root} for Docker,
 * {@code graphroot} for Podman), which the host setup points at the dedicated encrypted volume: nothing here checks it. Encryption plus
 * deleting the volume when the session ends is the control. There are no per-session keys or quotas, and a full volume stops sandbox writes
 * without touching the host's root disk.
 *
 * <p>Everything goes through the runtime socket, so the same code serves Docker and rootless Podman. Files go in and out through short
 * helper containers that have no network and run from {@code helperImage} (the pinned sandbox image, which has {@code sh}).
 *
 * <p>Only the session id names a volume, and it must be a plain token. A volume is created once: a second create for the same id is refused
 * rather than adopting data it did not write.
 */
public class ScratchStorage {

    /** Where the volume appears inside the sandbox. The kernel's working directory is this folder. */
    public static final String SANDBOX_PATH = "/scratch";

    static final String VOLUME_PREFIX = "sbx-scratch-";

    /** What {@link #PUBLISH_SCRIPT} exits with when it was told not to replace and the name is taken. */
    static final int EXISTS_EXIT = 9;

    /** How often {@link #delete} asks the runtime to remove a volume before it gives up. */
    static final int DELETE_ATTEMPTS = 6;

    private static final long DELETE_PAUSE_MILLIS = 500;

    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    /**
     * Run as {@code sh -c SCRIPT sh <dir> <keep...>}: deletes everything directly in dir except the named regular files (a link or
     * directory with a kept name is deleted). An entry that will not delete is made owner-writable and tried again, because the helper has
     * no capability to override a tree the kernel made read-only or unsearchable. Names arrive as arguments, never spliced into the script.
     */
    static final String CLEAR_SCRIPT = """
        cd "$1" || exit 1
        shift
        failed=0
        for f in ./* ./.[!.]* ./..?*; do
          [ -e "$f" ] || [ -L "$f" ] || continue
          keep=0
          for k in "$@"; do
            if [ "$f" = "./$k" ] && [ -f "$f" ] && [ ! -L "$f" ]; then keep=1; fi
          done
          [ "$keep" = 1 ] && continue
          rm -rf -- "$f" 2>/dev/null && continue
          [ -L "$f" ] || chmod -R u+rwX -- "$f" 2>/dev/null
          rm -rf -- "$f" || failed=1
        done
        exit "$failed"
        """;

    /**
     * Run as {@code sh -c SCRIPT sh <dir> <name> <token>}: saves the piped bytes as a temp file named for the call's random token, so
     * concurrent writes never share one, never writing through a planted link, and prints its {@code sha256sum}. The final name is
     * untouched: a short copy never has it.
     */
    static final String WRITE_SCRIPT = """
        command -v sha256sum > /dev/null || exit 1
        tmp="$1/.part-$3"
        rm -rf -- "$tmp"
        set -C
        cat > "$tmp" || { rm -rf -- "$tmp"; exit 1; }
        cd "$1" && sha256sum ".part-$3"
        """;

    /**
     * Run as {@code sh -c SCRIPT sh <dir> <name> <token> [new]} once the temp file has been verified: moves it onto the final name in one
     * step. Only a link or folder that is in the way is removed first (made owner-writable and retried if the kernel left it read-only or
     * unsearchable), so a failure here leaves an earlier file of that name as it was. With {@code new} as the fourth argument, anything
     * already at the final name makes it exit {@value #EXISTS_EXIT} and change nothing.
     */
    static final String PUBLISH_SCRIPT = """
        cd "$1" || exit 1
        if [ "$4" = new ] && { [ -e "$2" ] || [ -L "$2" ]; }; then exit 9; fi
        if [ -L "$2" ] || [ -d "$2" ]; then
          if ! rm -rf -- "$2" 2>/dev/null; then
            [ -L "$2" ] || chmod -R u+rwX -- "$2" 2>/dev/null
            rm -rf -- "$2" || exit 1
          fi
        fi
        mv -f -- ".part-$3" "$2"
        """;

    /** Run as {@code sh -c SCRIPT sh <dir> <name> <token>} after a failed write: drops the temp file. */
    static final String DISCARD_SCRIPT = """
        rm -rf -- "$1/.part-$3"
        """;

    private static final Pattern HELPER_USER = Pattern.compile("[1-9][0-9]*:[1-9][0-9]*");

    private static final List<String> HELPER_FLAGS = List.of(
        "--rm", "--pull", "never", "--log-driver", "none", "--network", "none", "--read-only", "--cap-drop", "ALL", "--security-opt",
        "no-new-privileges"
    );

    private final RuntimeCommands runtime;
    private final String helperImage;
    private final String helperUser;

    /**
     * @param helperUser non-root {@code uid:gid} (neither zero; a bare uid would get gid 0) to run the helpers as: the sandbox kernel's, so
     *        the helpers own everything it made and need no capability. A new volume's top folder belongs to root unless the image's
     *        {@code /scratch} is owned by this user, and the helpers cannot write to it otherwise ({@code sandbox-image/Dockerfile}).
     */
    public ScratchStorage(RuntimeCommands runtime, String helperImage, String helperUser) {
        if (helperUser == null || !HELPER_USER.matcher(helperUser).matches()) {
            throw new IllegalArgumentException("The helper user must be a non-root numeric uid:gid.");
        }
        RunnerConfig.requireImageName(helperImage);
        this.runtime = runtime;
        this.helperImage = helperImage;
        this.helperUser = helperUser;
    }

    /** Whether {@code write} would accept the name, so a caller can refuse a bad one before starting anything. */
    public static boolean isValidFileName(String fileName) {
        return fileName != null && FILE_NAME.matcher(fileName).matches();
    }

    /** The volume name for a session. */
    public String volumeName(String sessionId) {
        if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
            throw new WorkbenchException("The session id is not valid for a scratch volume.");
        }
        return VOLUME_PREFIX + sessionId;
    }

    /** The {@code -v} argument that mounts the session's volume read-write in the sandbox. */
    public String mountSpec(String sessionId) {
        return volumeName(sessionId) + ":" + SANDBOX_PATH;
    }

    /**
     * Creates the session's volume.
     *
     * @throws WorkbenchException when the session already has one or the runtime cannot create it
     */
    public void create(String sessionId) {
        String name = volumeName(sessionId);
        if (volumeExists(name)) {
            throw new WorkbenchException("A scratch volume already exists for this session.");
        }
        succeed(List.of("volume", "create", name), null, "The scratch volume could not be created.");
    }

    /**
     * Deletes the session's volume and everything in it. A no-op when there is none ({@code --force} ignores a missing volume).
     *
     * <p>The caller stops the session's sandbox container first. Docker refuses to remove a volume a container still mounts, even with
     * {@code --force}, and a killed {@code --rm} container holds it for a moment after {@code rm --force} has returned. So a refusal is
     * tried again, up to {@value #DELETE_ATTEMPTS} times. After that this throws and the data stays until the start-up sweep.
     */
    public void delete(String sessionId) {
        List<String> remove = List.of("volume", "rm", "--force", volumeName(sessionId));
        String failure = "The scratch volume could not be deleted.";
        for (int attempt = 1; attempt < DELETE_ATTEMPTS; attempt++) {
            if (exec(remove, null, failure).exitCode() == 0) {
                return;
            }
            try {
                Thread.sleep(DELETE_PAUSE_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new WorkbenchException(failure, e);
            }
        }
        succeed(remove, null, failure);
    }

    /** The session ids that have a volume, for the start-up sweep to compare with its live sessions. */
    public Set<String> sessionIds() {
        var result = succeed(
            List.of("volume", "ls", "--filter", "name=" + VOLUME_PREFIX, "--format", "{{.Name}}"), null,
            "The scratch volumes could not be listed."
        );
        return result.stdout().lines().map(String::strip).filter(n -> n.startsWith(VOLUME_PREFIX))
            .map(n -> n.substring(VOLUME_PREFIX.length())).filter(id -> SESSION_ID.matcher(id).matches())
            .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Writes one file at the top of the session's volume, replacing any file of that name (see {@link #writeNew} to refuse that).
     *
     * <p>Two steps, so a bad copy never has the final name. A helper saves the bytes as a temp file and prints its SHA-256; when that
     * matches the bytes that were sent (a {@code content} that fails partway looks to the helper like a clean end of input), a second
     * helper moves the temp file into place. On any failure the helper container is removed, so it cannot go on after the caller was told
     * the write failed, and the temp file is dropped, both on a best-effort basis; an earlier file of that name is left as it was. The
     * helper image needs {@code sha256sum}. {@code content} is closed either way, and must release a blocked {@code read()} when closed for
     * the command timeout to bound this call.
     *
     * <p>A failure of the second helper is ambiguous: its client can die after the move has happened. The file may then already have
     * replaced an earlier one, so a caller that cannot tolerate that uses {@link #writeNew}.
     */
    public void write(String sessionId, String fileName, InputStream content) {
        write(sessionId, fileName, content, false);
    }

    /**
     * As {@link #write}, but never replaces: a name that is already taken (a file, a link or a folder) fails the call and changes nothing.
     * A failure then leaves every earlier file as it was. The one ambiguous failure, the second helper's client dying after the move, can
     * leave the new, verified file under the new name, which nothing refers to.
     *
     * @throws WorkbenchException when the name is taken or the write fails
     */
    public void writeNew(String sessionId, String fileName, InputStream content) {
        write(sessionId, fileName, content, true);
    }

    private void write(String sessionId, String fileName, InputStream content, boolean keepExisting) {
        try {
            if (!isValidFileName(fileName)) {
                throw new WorkbenchException("The file name is not valid for scratch.");
            }
            if (content == null) {
                throw new WorkbenchException("There is no content to write to scratch.");
            }
            requireVolume(sessionId);
            String failure = "The file could not be written to scratch.";
            String token = UUID.randomUUID().toString();
            var containers = List.of(helperName(), helperName(), helperName());
            var digest = sha256();
            try {
                var result = succeed(
                    helper(sessionId, true, containers.get(0), List.of("sh", "-c", WRITE_SCRIPT, "sh", SANDBOX_PATH, fileName, token)),
                    new DigestInputStream(content, digest), failure
                );
                if (!result.stdout().strip().startsWith(HexFormat.of().formatHex(digest.digest()) + " ")) {
                    throw new WorkbenchException(failure);
                }
                List<String> publish = new ArrayList<>(List.of("sh", "-c", PUBLISH_SCRIPT, "sh", SANDBOX_PATH, fileName, token));
                if (keepExisting) {
                    publish.add("new");
                }
                var published = exec(helper(sessionId, false, containers.get(1), publish), null, failure);
                if (keepExisting && published.exitCode() == EXISTS_EXIT) {
                    throw new WorkbenchException("A file with that name is already in the session, so nothing was written.");
                }
                if (published.exitCode() != 0) {
                    throw new WorkbenchException(failure + " (the runtime command exited " + published.exitCode() + ")");
                }
            } catch (RuntimeException | Error e) {
                cleanUp(() -> {
                    containers.forEach(name -> bestEffort(List.of("rm", "--force", name)));
                    bestEffort(
                        helper(
                            sessionId, false, containers.get(2), List.of("sh", "-c", DISCARD_SCRIPT, "sh", SANDBOX_PATH, fileName, token)
                        )
                    );
                    bestEffort(List.of("rm", "--force", containers.get(2)));
                });
                throw e;
            }
        } finally {
            if (content != null) {
                try {
                    content.close();
                } catch (IOException ignored) {
                    // The caller is told about the write, not about closing its stream.
                }
            }
        }
    }

    /** Runs cleanup with the interrupt flag clear, since an interrupted caller is exactly when it is needed, then restores the flag. */
    private static void cleanUp(Runnable steps) {
        boolean interrupted = Thread.interrupted();
        try {
            steps.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The operation already failed, and that is the error the caller gets. */
    private void bestEffort(List<String> args) {
        try {
            exec(args, null, "");
        } catch (RuntimeException ignored) {
            // Nothing more to do.
        }
    }

    private static String helperName() {
        return "sbx-helper-" + UUID.randomUUID();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Removes everything in the session's volume except the named top-level files, so a replay starts from the cohort data and nothing a
     * cell wrote. Directories are removed whole, whatever they are called. Not to be called while a {@link #write} to the same session is
     * running: this also removes its temp file, and that write then fails.
     */
    public void clearExcept(String sessionId, Set<String> keep) {
        if (keep == null) {
            throw new WorkbenchException("The files to keep are missing.");
        }
        List<String> kept = List.copyOf(keep.stream().map(name -> name == null ? "" : name).toList());
        for (String name : kept) {
            if (!FILE_NAME.matcher(name).matches()) {
                throw new WorkbenchException("A file name to keep is not valid for scratch.");
            }
        }
        requireVolume(sessionId);
        List<String> command = new ArrayList<>(List.of("sh", "-c", CLEAR_SCRIPT, "sh", SANDBOX_PATH));
        command.addAll(kept);
        String container = helperName();
        try {
            succeed(helper(sessionId, false, container, command), null, "The scratch volume could not be cleared.");
        } catch (RuntimeException | Error e) {
            cleanUp(() -> bestEffort(List.of("rm", "--force", container)));
            throw e;
        }
    }

    /** {@code run -v name:path} creates a missing volume, which would adopt a volume {@link #create} never made, so check first. */
    private void requireVolume(String sessionId) {
        if (!volumeExists(volumeName(sessionId))) {
            throw new WorkbenchException("There is no scratch volume for this session.");
        }
    }

    /** Lists rather than inspects, so a runtime that cannot answer is an error and not a volume that "does not exist". */
    private boolean volumeExists(String name) {
        var result =
            succeed(List.of("volume", "ls", "--quiet", "--filter", "name=" + name), null, "The scratch volume could not be checked.");
        return result.stdout().lines().map(String::strip).anyMatch(name::equals);
    }

    /** Named, so a helper whose client was killed can still be found and removed. */
    private List<String> helper(String sessionId, boolean stdin, String containerName, List<String> command) {
        List<String> args = new ArrayList<>(List.of("run", "--name", containerName));
        if (stdin) {
            args.add("-i");
        }
        args.addAll(HELPER_FLAGS);
        args.addAll(List.of("--user", helperUser));
        args.addAll(List.of("-v", mountSpec(sessionId), "--entrypoint", command.getFirst(), helperImage));
        args.addAll(command.subList(1, command.size()));
        return args;
    }

    private RuntimeCommands.Result succeed(List<String> args, InputStream stdin, String failure) {
        var result = exec(args, stdin, failure);
        if (result.exitCode() != 0) {
            throw new WorkbenchException(failure + " (the runtime command exited " + result.exitCode() + ")");
        }
        return result;
    }

    private RuntimeCommands.Result exec(List<String> args, InputStream stdin, String failure) {
        try {
            return runtime.run(args, stdin);
        } catch (IOException e) {
            throw new WorkbenchException(failure, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkbenchException(failure, e);
        }
    }
}
