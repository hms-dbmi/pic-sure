package edu.harvard.hms.dbmi.avillach.ai.mcp.gateway;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Turning HPDS's table of variants by patients into one row for each variant a patient carries. */
class VcfRowsTest {

    private static final String HEADER = "CHROM\tPOSITION\tREF\tALT\tGene_with_variant\tVariant_severity"
        + "\tPatients with this variant in subset\tPatients with this variant NOT in subset\t1001\t1002\t1003\n";

    private static String reshape(String vcf) throws IOException {
        try (VcfRows rows = new VcfRows(new ByteArrayInputStream(vcf.getBytes(StandardCharsets.UTF_8)))) {
            return new String(rows.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void eachVariantAPatientCarriesIsOneRowAndNonCarriersHaveNone() throws IOException {
        String rows = reshape(
            HEADER + "16\t53767042\tT\tC\tFTO\tHIGH\t2/3\t0/0\t0/1\t0/0\t1/1\n"
                + "18\t60217517\tG\tA\tMC4R\tMODERATE\t1/3\t0/0\t0/1\t0/0\t0/0\n"
        );

        assertEquals("""
            Patient ID,CHROM,POSITION,REF,ALT,Gene_with_variant,Variant_severity,genotype
            1001,16,53767042,T,C,FTO,HIGH,0/1
            1003,16,53767042,T,C,FTO,HIGH,1/1
            1001,18,60217517,G,A,MC4R,MODERATE,0/1
            """, rows);
    }

    @Test
    void aValueWithACommaOrQuoteIsQuotedAndAMissingOneIsBlank() throws IOException {
        assertEquals(
            """
                Patient ID,CHROM,POSITION,REF,ALT,Gene_with_variant,Variant_severity,genotype
                1002,16,1,T,C,"FTO,RPGRIP1L",,0/1
                1002,16,2,T,C,"a""b",HIGH,0/1
                """,
            reshape(HEADER + "16\t1\tT\tC\tFTO,RPGRIP1L\tnull\t1/3\t0/0\t0/0\t0/1\t0/0\n16\t2\tT\tC\ta\"b\tHIGH\t1/3\t0/0\t0/0\t0/1\t0/0\n")
        );
    }

    @Test
    void readingOneByteAtATimeGivesTheSameRows() throws IOException {
        String vcf = HEADER + "16\t1\tT\tC\tFTO\tHIGH\t1/3\t0/0\t0/1\t0/0\t0/0\n";
        StringBuilder text = new StringBuilder();
        try (VcfRows rows = new VcfRows(new ByteArrayInputStream(vcf.getBytes(StandardCharsets.UTF_8)))) {
            for (int b = rows.read(); b != -1; b = rows.read()) {
                text.append((char) b);
            }
        }
        assertEquals(reshape(vcf), text.toString());
    }

    @Test
    void anAnswerThatIsNotATableIsRefusedWithItsFirstLine() {
        VcfRows.NotATableException none = assertThrows(VcfRows.NotATableException.class, () -> reshape("No Variants Found\n"));
        assertEquals("No Variants Found", none.firstLine());
        assertThrows(VcfRows.NotATableException.class, () -> reshape(""));
        assertThrows(VcfRows.NotATableException.class, () -> reshape("CHROM\tPOSITION\n"));
    }

    @Test
    void aLineCutShortFailsRatherThanLosingPatients() {
        assertThrows(IOException.class, () -> reshape(HEADER + "16\t1\tT\tC\tFTO\tHIGH\t1/3\t0/0\t0/1\n"));
    }
}
