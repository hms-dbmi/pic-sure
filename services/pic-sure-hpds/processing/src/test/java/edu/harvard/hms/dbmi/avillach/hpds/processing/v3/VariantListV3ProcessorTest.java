package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariableVariantMasks;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariantMask;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariantMaskBitmaskImpl;
import edu.harvard.hms.dbmi.avillach.hpds.data.genotype.VariantMaskSparseImpl;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.hpds.processing.ColumnSorter;
import edu.harvard.hms.dbmi.avillach.hpds.processing.GenomicProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VariantListV3ProcessorTest {

    private static final String VARIANT = "chr1,1000,A,G,GENE1,missense_variant";
    private static final List<String> PATIENT_IDS = List.of("101", "102", "103", "104", "105", "106");
    private static final Set<Integer> ALL_PATIENTS = Set.of(101, 102, 103, 104, 105, 106);
    private static final int FIXED_COLUMNS = 4;
    private static final int PATIENT_COUNT_COLUMN = FIXED_COLUMNS;
    private static final int FIRST_PATIENT_COLUMN = FIXED_COLUMNS + 2;

    @Mock
    private QueryExecutor queryExecutor;

    @Mock
    private GenomicProcessor genomicProcessor;

    @Mock
    private PartitionedPhenotypicObservationStore phenotypicObservationStore;

    private final Query query = new Query(List.of(), List.of(), Set.of(), null, List.of(), ResultType.VCF_EXCERPT, null, null);

    private VariantListV3Processor processor;

    @BeforeEach
    void setup() {
        processor = new VariantListV3Processor(
            queryExecutor, genomicProcessor, new ColumnSorter(""), phenotypicObservationStore, true, true, "NONE"
        );
    }

    @Test
    void noCallsAreExportedInTheirOwnNotation() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.heterozygousMask = sparse(0);
        masks.homozygousMask = sparse(1);
        masks.heterozygousNoCallMask = sparse(2, 5);
        masks.homozygousNoCallMask = sparse(3);

        assertEquals(List.of("0/1", "1/1", "./1", "./.", "0/0", "./1"), genotypes(export(masks, ALL_PATIENTS)));
    }

    @Test
    void noCallsAreExportedFromBitmasks() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.heterozygousMask = bitmask(0);
        masks.homozygousMask = bitmask(1);
        masks.heterozygousNoCallMask = bitmask(2, 5);
        masks.homozygousNoCallMask = bitmask(3);

        assertEquals(List.of("0/1", "1/1", "./1", "./.", "0/0", "./1"), genotypes(export(masks, ALL_PATIENTS)));
    }

    @Test
    void heterozygousNoCallsAreNotReportedAsHeterozygousWhenNoPatientIsHeterozygous() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.heterozygousNoCallMask = sparse(0, 2);

        assertEquals(List.of("./1", "0/0", "./1", "0/0", "0/0", "0/0"), genotypes(export(masks, ALL_PATIENTS)));
    }

    @Test
    void calledGenotypeWinsWhenAPatientIsInSeveralMasks() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.heterozygousMask = sparse(0, 1);
        masks.homozygousMask = sparse(1, 2, 3);
        masks.heterozygousNoCallMask = sparse(0, 2, 4);
        masks.homozygousNoCallMask = sparse(0, 3, 4, 5);

        assertEquals(List.of("0/1", "0/1", "1/1", "1/1", "./1", "./."), genotypes(export(masks, ALL_PATIENTS)));
    }

    @Test
    void genotypesFollowThePatientColumnsOfTheSubset() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.homozygousMask = sparse(0);
        masks.heterozygousNoCallMask = sparse(3);
        masks.homozygousNoCallMask = sparse(1, 5);

        assertEquals(List.of("./.", "./1", "./."), genotypes(export(masks, Set.of(102, 104, 106))));
    }

    @Test
    void patientCountLeavesOutNoCallsWhenAPatientIsHeterozygous() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.heterozygousMask = sparse(0);
        masks.homozygousMask = sparse(1);
        masks.heterozygousNoCallMask = sparse(2);
        masks.homozygousNoCallMask = sparse(3, 4);

        assertEquals("2/6", export(masks, ALL_PATIENTS)[PATIENT_COUNT_COLUMN]);
    }

    @Test
    void patientCountIncludesHeterozygousNoCallsWhenNoPatientIsHeterozygous() {
        VariableVariantMasks masks = new VariableVariantMasks();
        masks.homozygousMask = sparse(1);
        masks.heterozygousNoCallMask = sparse(2, 3);
        masks.homozygousNoCallMask = sparse(4, 5);

        assertEquals("3/6", export(masks, ALL_PATIENTS)[PATIENT_COUNT_COLUMN]);
    }

    private String[] export(VariableVariantMasks masks, Set<Integer> patientSubset) {
        when(queryExecutor.getVariantList(query)).thenReturn(List.of(VARIANT));
        when(genomicProcessor.getVariantMetadata(any())).thenReturn(Map.of(VARIANT, Set.of()));
        when(queryExecutor.getInfoStoreColumns()).thenReturn(Set.of());
        when(queryExecutor.getPatientSubsetForQuery(query)).thenReturn(patientSubset);
        when(queryExecutor.getPatientIds()).thenReturn(PATIENT_IDS);
        when(queryExecutor.createMaskForPatientSet(patientSubset)).thenReturn(
            bitmask(patientSubset.stream().mapToInt(patientId -> PATIENT_IDS.indexOf(patientId.toString())).toArray())
        );
        when(queryExecutor.getMasks(eq(VARIANT), any())).thenReturn(Optional.of(masks));

        return processor.runVcfExcerptQuery(query, true).split("\n")[1].split("\t");
    }

    private static List<String> genotypes(String[] row) {
        return List.of(row).subList(FIRST_PATIENT_COLUMN, row.length);
    }

    private static VariantMask sparse(int... patientIndexes) {
        return new VariantMaskSparseImpl(Set.copyOf(Arrays.stream(patientIndexes).boxed().toList()));
    }

    private static VariantMask bitmask(int... patientIndexes) {
        BigInteger mask = VariableVariantMasks.emptyBitmask(PATIENT_IDS.size());
        for (int patientIndex : patientIndexes) {
            mask = mask.setBit(patientIndex + 2);
        }
        return new VariantMaskBitmaskImpl(mask);
    }
}
