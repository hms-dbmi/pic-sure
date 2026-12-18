package edu.harvard.hms.dbmi.avillach.conventions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Rules over git-tracked configuration files: {@code *.properties}, {@code *.yml} and {@code *.yaml}. They read
 * text, not compiled classes, and each works one line at a time.
 *
 * <p>{@code secretsmanager-urls-have-no-autoreconnect}: a line that holds a {@code jdbc-secretsmanager:} URL
 * must not set {@code autoReconnect}. The AWS Secrets Manager JDBC wrapper fetches the database password again
 * only when a connection attempt fails with an authentication error. With {@code autoReconnect} the MySQL
 * connector retries on its own and hides that error, so after the secret rotates the wrapper keeps offering the
 * cached, stale password until its cache expires, up to an hour. {@code autoReconnectForPools} is caught too.
 * The rule applies to every URL that goes through the wrapper, whatever the database behind it.
 */
public final class ConfigFileRules {

    private static final String SECRETS_MANAGER_URL = "jdbc-secretsmanager:";
    private static final String AUTO_RECONNECT = "autoreconnect";

    private ConfigFileRules() {}

    /**
     * Says whether a repository path names a configuration file these rules cover.
     *
     * @param path a slash-separated path relative to the repository root
     * @return true when the file name ends in {@code .properties}, {@code .yml} or {@code .yaml}
     */
    public static boolean isConfigFile(String path) {
        String name = TrackedFiles.fileName(path).toLowerCase(Locale.ROOT);
        return name.endsWith(".properties") || name.endsWith(".yml") || name.endsWith(".yaml");
    }

    /**
     * {@code secretsmanager-urls-have-no-autoreconnect}: no line holding a {@code jdbc-secretsmanager:} URL also
     * mentions {@code autoReconnect}. Both are matched without regard to case.
     *
     * @param path the file's path, used in the violation text
     * @param contents the file's full text
     * @return one violation per offending line, naming the path and the line
     */
    public static List<String> secretsManagerUrlsHaveNoAutoReconnect(String path, String contents) {
        List<String> violations = new ArrayList<>();
        String[] lines = contents.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index].toLowerCase(Locale.ROOT);
            if (line.contains(SECRETS_MANAGER_URL) && line.contains(AUTO_RECONNECT)) {
                violations.add(
                    path + ":" + (index + 1)
                        + " sets autoReconnect on a jdbc-secretsmanager URL, which hides the authentication error that makes"
                        + " the wrapper fetch a rotated password (remove autoReconnect and autoReconnectForPools)"
                );
            }
        }
        return violations;
    }
}
