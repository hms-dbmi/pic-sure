package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.List;

import edu.harvard.hms.dbmi.avillach.ai.workbench.ScratchStorage;

/**
 * The note at the top of a downloaded file. It comes from the service's own records of the cohort files the session loaded, never from the
 * model's text, so a file name is checked against the plain scratch-file rule and anything else is left out.
 */
final class DownloadHeader {

    static final String TITLE = "Analysis code from PIC-SURE";
    static final String NO_OUTPUTS = "This file holds the code only. Outputs are not included: no tables, figures or printed text.";
    static final String REPRODUCED = "Reproduced: the assistant ran this code again in a clean session and got the same results.";
    static final String NOT_REPRODUCED =
        "Not reproduced: this code was not checked by running it again from scratch, so it may not give the same results when you run it.";
    static final String RUN_IT = "To run it, export the same cohort from PIC-SURE and save it beside this file as:";
    static final String VARIANTS =
        "PIC-SURE cannot export these files in this shape. Each is a VCF excerpt of the same cohort and genes, turned into one row for each "
            + "variant a patient carries, leaving out patients whose genotype is 0/0. To run the code, make one that way and save it as:";
    static final String NO_FILE = "No cohort file was recorded for this analysis.";

    private DownloadHeader() {}

    /** @return whether the file holds variants load_variants reshaped, rather than a cohort as PIC-SURE exports it */
    static boolean isVariants(String file) {
        return file.startsWith("variants-");
    }

    /** @return the names that are plain scratch-file names, in the order given */
    static List<String> usableFiles(List<String> names) {
        List<String> usable = new ArrayList<>();
        for (String name : names) {
            if (ScratchStorage.isValidFileName(name) && !usable.contains(name)) {
                usable.add(name);
            }
        }
        return usable;
    }
}
