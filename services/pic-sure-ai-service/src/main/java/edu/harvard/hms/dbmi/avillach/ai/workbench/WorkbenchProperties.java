package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The runner's settings, {@code picsure.ai.workbench.*}. Every limit is a default to tune once real runs and the BDC host show what fits,
 * and each has an {@code AI_WORKBENCH_*} variable in {@code application.yml}.
 *
 * @param runtime {@code docker} or {@code podman}
 * @param sandboxImage the pinned sandbox image by image ID; required when the real runner starts
 * @param sandboxUser {@code uid:gid} of the sandbox's user, which the scratch helpers run as
 * @param idleTimeout how long a session or kernel may go unused; zero means the conversation idle timeout. Never below it
 * @param seccompProfile path of a seccomp profile, or blank for the runtime's default
 * @param sweepOnStart whether the start-up sweep of leftover sandboxes and volumes runs
 */
@ConfigurationProperties("picsure.ai.workbench")
public record WorkbenchProperties(
    @DefaultValue("false") boolean enabled, @DefaultValue("docker") String runtime, @DefaultValue("") String sandboxImage,
    @DefaultValue("10001:10001") String sandboxUser, @DefaultValue("0s") Duration idleTimeout, @DefaultValue("10s") Duration readyTimeout,
    @DefaultValue("60s") Duration restartTimeout, @DefaultValue("5s") Duration killGrace, @DefaultValue("30s") Duration reapInterval,
    @DefaultValue("true") boolean sweepOnStart, @DefaultValue("256") int pidsLimit, @DefaultValue("1g") String memory,
    @DefaultValue("1.0") String cpus, @DefaultValue("") String seccompProfile, @DefaultValue("8388608") int maxLineBytes,
    @DefaultValue("16777216") long maxOutputBytes, @DefaultValue("50") int viewsPerOwner, @DefaultValue Gate gate, @DefaultValue View view,
    @DefaultValue Paper paper
) {

    /** What the browser may be shown and how much of it is kept; see {@link ViewRenderer.Limits}. */
    public record View(
        @DefaultValue("5242880") int maxImageBytes, @DefaultValue("10000") int maxTableRows, @DefaultValue("1000000") int maxTextChars,
        @DefaultValue("25000000") long maxImagePixels, @DefaultValue("134217728") long bytesPerOwner
    ) {

        public ViewRenderer.Limits limits() {
            return new ViewRenderer.Limits(maxImageBytes, maxTableRows, maxTextChars, maxImagePixels);
        }
    }

    /** What a paper the researcher attaches may be; see {@link PaperLimits}. */
    public record Paper(
        @DefaultValue("10485760") int maxBytes, @DefaultValue("50") int maxPages, @DefaultValue("100000") int maxTextChars,
        @DefaultValue("500") int minTextChars, @DefaultValue("30s") Duration parseTimeout
    ) {

        public PaperLimits limits() {
            return new PaperLimits(maxBytes, maxPages, maxTextChars, minTextChars, parseTimeout);
        }
    }

    /** What the model may see of a run; see {@link ModelViewGate.Limits}. */
    public record Gate(
        @DefaultValue("25") int tableRowLimit, @DefaultValue("5") int tableEdgeRows, @DefaultValue("100") int maxColumns,
        @DefaultValue("100") int maxCellChars, @DefaultValue("8000") int maxOutputChars, @DefaultValue("4000") int maxErrorChars,
        @DefaultValue("10") int maxResults, @DefaultValue("2000000") int maxImageBytes, @DefaultValue("false") boolean includeImages
    ) {
    }
}
