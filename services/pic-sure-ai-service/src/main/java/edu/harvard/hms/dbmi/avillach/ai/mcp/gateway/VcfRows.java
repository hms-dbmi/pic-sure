package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Reads HPDS's {@code VCF_EXCERPT} table, one row per variant and one column per patient, as CSV with one row for each variant a patient
 * carries. It holds one variant's line at a time. A patient who carries none of the variants has no row, whether their genotype was read as
 * not carrying it or not read at all: the excerpt does not tell those apart.
 */
final class VcfRows extends InputStream {

    private static final List<String> VARIANT_COLUMNS = List.of("CHROM", "POSITION", "REF", "ALT");
    /** The first of the two count columns between the variant's annotations and the patients. */
    private static final String FIRST_COUNT_COLUMN = "Patients with this variant in subset";
    private static final int COUNT_COLUMNS = 2;
    private static final String NOT_CARRIED = "0/0";
    /** How HPDS writes an annotation the variant does not have. */
    private static final String MISSING = "null";

    private final BufferedReader lines;
    private final String[] header;
    private final int firstCount;
    private byte[] pending;
    private int position;

    /** The answer was not a variant table: HPDS says "no variants" and "not allowed" as plain text with a 200. */
    static final class NotATableException extends IOException {

        private final String firstLine;

        private NotATableException(String firstLine) {
            super("The answer is not a table of variants");
            this.firstLine = firstLine;
        }

        /** @return the answer's first line; it is not checked, so it must not be logged or shown */
        String firstLine() {
            return firstLine;
        }
    }

    /**
     * Reads the header line.
     *
     * @throws NotATableException if the first line is not the header of a variant table
     */
    VcfRows(InputStream vcf) throws IOException {
        lines = new BufferedReader(new InputStreamReader(vcf, StandardCharsets.UTF_8));
        String first = lines.readLine();
        header = first == null ? new String[0] : first.split("\t", -1);
        firstCount = List.of(header).indexOf(FIRST_COUNT_COLUMN);
        if (firstCount < VARIANT_COLUMNS.size() || !List.of(header).subList(0, VARIANT_COLUMNS.size()).equals(VARIANT_COLUMNS)) {
            throw new NotATableException(first == null ? "" : first);
        }
        StringBuilder row = new StringBuilder("Patient ID");
        for (int i = 0; i < firstCount; i++) {
            row.append(',').append(csv(header[i]));
        }
        pending = bytes(row.append(",genotype\n"));
    }

    @Override
    public int read() throws IOException {
        return fill() ? pending[position++] & 0xff : -1;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (!fill()) {
            return -1;
        }
        int count = Math.min(length, pending.length - position);
        System.arraycopy(pending, position, buffer, offset, count);
        position += count;
        return count;
    }

    @Override
    public void close() throws IOException {
        lines.close();
    }

    /** @return whether there is a byte to read, after moving on to the next variant somebody carries if need be */
    private boolean fill() throws IOException {
        while (position == pending.length) {
            String line = lines.readLine();
            if (line == null) {
                return false;
            }
            pending = rowsFor(line.split("\t", -1));
            position = 0;
        }
        return true;
    }

    private byte[] rowsFor(String[] cells) throws IOException {
        if (cells.length != header.length) {
            throw new IOException("A variant's line does not have one cell for each column");
        }
        StringBuilder variant = new StringBuilder(",");
        for (int i = 0; i < firstCount; i++) {
            variant.append(MISSING.equals(cells[i]) ? "" : csv(cells[i])).append(',');
        }
        StringBuilder rows = new StringBuilder();
        for (int i = firstCount + COUNT_COLUMNS; i < cells.length; i++) {
            if (!NOT_CARRIED.equals(cells[i])) {
                rows.append(csv(header[i])).append(variant).append(csv(cells[i])).append('\n');
            }
        }
        return bytes(rows);
    }

    private static String csv(String value) {
        return value.contains(",") || value.contains("\"") ? '"' + value.replace("\"", "\"\"") + '"' : value;
    }

    private static byte[] bytes(StringBuilder text) {
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
