package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.SummaryColumnMeta;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.*;
import edu.harvard.hms.dbmi.avillach.hpds.processing.PhenotypeMetaStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class PhenotypicQueryExecutorTest {

    @Mock
    private PartitionedPhenotypicObservationStore phenotypicObservationStore;

    @Mock
    private TableStore tableStore;

    private PhenotypicQueryExecutor phenotypicQueryExecutor;

    @BeforeEach
    public void setup() {
        phenotypicQueryExecutor = new PhenotypicQueryExecutor(phenotypicObservationStore, tableStore, 500, 0);
    }

    @Test
    public void getPatientSet_noFilters_returnAllPatients() {
        Query query = new Query(List.of(), List.of(), Set.of(), null, null, ResultType.COUNT, null, null);

        Set<Integer> patientIds = Set.of(10, 100, 1000);
        when(phenotypicObservationStore.getPatientIds(Set.of())).thenReturn(new TreeSet<>(patientIds));

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(patientIds, patientSet);
    }

    @Test
    public void getPatientSet_carriesTheQuerysConsentsToTheStore() {
        Set<UserConsent> userConsents = Set.of(new UserConsent("phs000001.c1"), new UserConsent("phs000002.c1"));
        Query query = new Query(List.of(), List.of(), userConsents, null, null, ResultType.COUNT, null, null);

        Set<Integer> patientIds = Set.of(7, 8);
        when(phenotypicObservationStore.getPatientIds(Set.of("phs000001.c1", "phs000002.c1"))).thenReturn(new TreeSet<>(patientIds));

        assertEquals(patientIds, phenotypicQueryExecutor.getPatientSet(query));
    }

    @Test
    public void getPatientSet_validNumericFilter_returnPatients() throws ExecutionException {
        String conceptPath = "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(), new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, null, 35.0, 45.0, null), null,
            ResultType.COUNT, null, null
        );

        Set<Integer> patientIds = Set.of(2, 3, 5);
        when(phenotypicObservationStore.getKeysForRange(conceptPath, 35.0, 45.0, Set.of())).thenReturn(patientIds);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(patientIds, patientSet);
    }

    @Test
    public void getPatientSet_validCategoricalFilter_returnPatients() throws ExecutionException {
        String conceptPath = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, Set.of("Finnish"), null, null, null), null, ResultType.COUNT,
            null, null
        );

        Set<Integer> patientIds = Set.of(2, 3, 5, 8, 13);
        when(phenotypicObservationStore.getKeysForValues(conceptPath, Set.of("Finnish"), Set.of())).thenReturn(patientIds);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(patientIds, patientSet);
    }

    @Test
    public void getPatientSet_nonExistentCategoricalFilter_returnNoPatients() {
        String conceptPath = "\\open_access-1000Genomes\\data\\NOT_A_CONCEPT_PATH\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, Set.of("Finnish"), null, null, null), null, ResultType.COUNT,
            null, null
        );

        when(phenotypicObservationStore.getKeysForValues(conceptPath, Set.of("Finnish"), Set.of())).thenReturn(Set.of());

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(Set.of(), patientSet);
    }

    @Test
    public void getPatientSet_nonExistentNumericFilter_returnNoPatients() {
        String conceptPath = "\\open_access-1000Genomes\\data\\NOT_A_CONCEPT_PATH\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(), new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, null, 42.0, null, null), null,
            ResultType.COUNT, null, null
        );

        when(phenotypicObservationStore.getKeysForRange(conceptPath, 42.0, null, Set.of())).thenReturn(Set.of());

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(Set.of(), patientSet);
    }


    @Test
    public void getPatientSet_complexNestedFilters_returnPatients() throws ExecutionException {
        String categoricalConcept1 = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        String categoricalConcept2 = "\\open_access-1000Genomes\\data\\SEX\\";
        String numericConcept1 = "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\";
        String numericConcept2 = "\\open_access-1000Genomes\\data\\SYNTHETIC_HEIGHT\\";

        PhenotypicFilter categoricalFilter1 =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, categoricalConcept1, Set.of("Finnish"), null, null, null);
        PhenotypicFilter numericFilter1 = new PhenotypicFilter(PhenotypicFilterType.FILTER, numericConcept1, null, 42.0, null, null);
        PhenotypicFilter categoricalFilter2 =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, categoricalConcept2, Set.of("female"), null, null, null);
        PhenotypicFilter numericFilter2 = new PhenotypicFilter(PhenotypicFilterType.FILTER, numericConcept2, null, null, 175.5, null);
        PhenotypicClause phenotypicSubquery1 = new PhenotypicSubquery(null, List.of(categoricalFilter1, numericFilter1), Operator.AND);
        PhenotypicClause phenotypicSubquery2 = new PhenotypicSubquery(null, List.of(categoricalFilter2, numericFilter2), Operator.AND);
        PhenotypicClause topSubquery = new PhenotypicSubquery(null, List.of(phenotypicSubquery1, phenotypicSubquery2), Operator.OR);

        Query query = new Query(List.of(), List.of(), Set.of(), topSubquery, List.of(), ResultType.COUNT, null, null);

        Set<Integer> catFilter1Ids = Set.of(3, 5, 8, 13, 21);
        Set<Integer> numFilter1Ids = Set.of(2, 3, 5, 8, 13);
        Set<Integer> catFilter2Ids = Set.of(10, 100, 1000);
        Set<Integer> numFilter2Ids = Set.of(999, 1000, 10001);
        // (catFilter1Ids AND numFilter1Ids) OR (catFilter2Ids AND numFilter2Ids)
        Set<Integer> expectedPatients = Set.of(3, 5, 8, 13, 1000);

        when(phenotypicObservationStore.getKeysForValues(categoricalConcept1, Set.of("Finnish"), Set.of())).thenReturn(catFilter1Ids);
        when(phenotypicObservationStore.getKeysForValues(categoricalConcept2, Set.of("female"), Set.of())).thenReturn(catFilter2Ids);
        when(phenotypicObservationStore.getKeysForRange(numericConcept1, 42.0, null, Set.of())).thenReturn(numFilter1Ids);
        when(phenotypicObservationStore.getKeysForRange(numericConcept2, null, 175.5, Set.of())).thenReturn(numFilter2Ids);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(expectedPatients, patientSet);
    }

    @Test
    public void getPatientSet_validCategoricalFilterMultipleValues_returnPatients() throws ExecutionException {
        String conceptPath = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, Set.of("Finnish", "Zapotec"), null, null, null), null,
            ResultType.COUNT, null, null
        );

        Set<Integer> patientIds = Set.of(8, 13, 21);
        when(phenotypicObservationStore.getKeysForValues(conceptPath, Set.of("Finnish", "Zapotec"), Set.of())).thenReturn(patientIds);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(patientIds, patientSet);
    }

    @Test
    public void getPatientSet_validAnyRecordOfFilter_returnPatients() {
        String categoricalConceptPath = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        String numericConceptPath = "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\";
        String nonMatchingConceptPath = "\\synthea\\data\\SYNTHETIC_AGE\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(),
            new PhenotypicFilter(PhenotypicFilterType.ANY_RECORD_OF, "\\open_access-1000Genomes\\", null, null, null, null), null,
            ResultType.COUNT, null, null
        );

        Map<String, SummaryColumnMeta> metaMap =
            Map.of(categoricalConceptPath, new SummaryColumnMeta(), numericConceptPath, new SummaryColumnMeta());
        when(phenotypicObservationStore.getMetaStore()).thenReturn(metaMap);

        Set<Integer> numericPatientIds = Set.of(2, 3, 5);
        Set<Integer> categoricalPatientIds = Set.of(10, 100, 1000, 100000);

        when(phenotypicObservationStore.getAllKeys(categoricalConceptPath, Set.of())).thenReturn(categoricalPatientIds);
        when(phenotypicObservationStore.getAllKeys(numericConceptPath, Set.of())).thenReturn(numericPatientIds);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        Set<Integer> expectedPatients = new HashSet<>();
        expectedPatients.addAll(categoricalPatientIds);
        expectedPatients.addAll(numericPatientIds);
        assertEquals(expectedPatients, patientSet);

        verify(phenotypicObservationStore, times(0)).getAllKeys(nonMatchingConceptPath, Set.of());
    }

    @Test
    public void getPatientSet_anyRecordOfFilterNoMatches_returnNoPatients() {
        String nonMatchingConceptPath = "\\synthea\\data\\SYNTHETIC_AGE\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(),
            new PhenotypicFilter(PhenotypicFilterType.ANY_RECORD_OF, "\\open_access-1000Genomes\\", null, null, null, null), null,
            ResultType.COUNT, null, null
        );

        Map<String, SummaryColumnMeta> metaMap = Map.of(
            "\\open_access-1000Genomes\\data\\POPULATION NAME\\", new SummaryColumnMeta(), "\\open_access-1000Genomes\\data\\SEX\\",
            new SummaryColumnMeta(), "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\", new SummaryColumnMeta(),
            "\\open_access-1000Genomes\\data\\SYNTHETIC_HEIGHT\\", new SummaryColumnMeta()
        );
        when(phenotypicObservationStore.getMetaStore()).thenReturn(metaMap);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(Set.of(), patientSet);
    }


    @Test
    public void getPatientSet_validRequiredFilter_returnPatients() throws ExecutionException {
        String conceptPath = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(), new PhenotypicFilter(PhenotypicFilterType.REQUIRED, conceptPath, null, null, null, null), null,
            ResultType.COUNT, null, null
        );

        Set<Integer> keys = Set.of(2, 3, 5, 8, 13);
        when(phenotypicObservationStore.getAllKeys(conceptPath, Set.of())).thenReturn(keys);

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(keys, patientSet);
    }

    @Test
    public void getPatientSet_notFoundRequiredFilter_returnNoPatients() {
        String conceptPath = "\\open_access-1000Genomes\\data\\POPULATION NAME\\";
        Query query = new Query(
            List.of(), List.of(), Set.of(), new PhenotypicFilter(PhenotypicFilterType.REQUIRED, conceptPath, null, null, null, null), null,
            ResultType.COUNT, null, null
        );

        when(phenotypicObservationStore.getAllKeys(conceptPath, Set.of())).thenReturn(Set.of());

        Set<Integer> patientSet = phenotypicQueryExecutor.getPatientSet(query);
        assertEquals(Set.of(), patientSet);
    }


    private void mockMetaStore() {
        Map<String, SummaryColumnMeta> metaStore = new TreeMap<>();
        metaStore.put("\\study1\\demographics\\age\\", new SummaryColumnMeta().setName("age"));
        metaStore.put("\\study1\\demographics\\sex\\", new SummaryColumnMeta().setName("sex"));
        metaStore.put("\\study2\\demographics\\age\\", new SummaryColumnMeta().setName("age"));
        metaStore.put("\\study2\\demographics\\sex\\", new SummaryColumnMeta().setName("sex"));
        when(phenotypicObservationStore.getMetaStore()).thenReturn(metaStore);
    }

    @Test
    public void loadChildConceptPaths_matchingConcepts_shouldReturnConcepts() {
        mockMetaStore();

        Set<String> childConceptPaths = phenotypicQueryExecutor.loadChildConceptPaths("\\study1\\demographics\\");
        assertEquals(Set.of("\\study1\\demographics\\age\\", "\\study1\\demographics\\sex\\"), childConceptPaths);
    }

    @Test
    public void loadChildConceptPaths_noMatchingConcepts_shouldReturnNoConcepts() {
        mockMetaStore();

        Set<String> childConceptPaths = phenotypicQueryExecutor.loadChildConceptPaths("\\study3\\demographics\\");
        assertEquals(Set.of(), childConceptPaths);
    }

    @Test
    public void getChildConceptPaths_multipleCalls_shouldCacheResults() {
        mockMetaStore();

        for (int k = 0; k < 5; k++) {
            Set<String> childConceptPaths = phenotypicQueryExecutor.getChildConceptPaths("\\study1\\demographics\\");
            assertEquals(Set.of("\\study1\\demographics\\age\\", "\\study1\\demographics\\sex\\"), childConceptPaths);
        }
        verify(phenotypicObservationStore, times(1)).getMetaStore();
    }

    private static final String SEX = "\\demographics\\SEX\\";
    private static final String AGE = "\\demographics\\AGE\\";
    private static final String DIAGNOSIS = "\\diagnosis\\D\\";

    private PhenotypicQueryExecutor withMinimumClauseSize(int minimum) {
        return new PhenotypicQueryExecutor(phenotypicObservationStore, tableStore, 500, minimum);
    }

    private static PhenotypicFilter valueFilter(String conceptPath, String value) {
        return new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, Set.of(value), null, null, null);
    }

    private static Query query(Set<UserConsent> userConsents, PhenotypicClause clause) {
        return new Query(List.of(), List.of(), userConsents, clause, List.of(), ResultType.COUNT, null, null);
    }

    @Test
    public void getPatientSet_minimumClauseSize_filterBelowMinimumMatchesNobody() {
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of())).thenReturn(Set.of(1, 2));

        assertEquals(Set.of(), withMinimumClauseSize(3).getPatientSet(query(Set.of(), valueFilter(SEX, "female"))));
    }

    @Test
    public void getPatientSet_minimumClauseSize_filterAtMinimumIsKept() {
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of())).thenReturn(Set.of(1, 2, 3));

        assertEquals(Set.of(1, 2, 3), withMinimumClauseSize(3).getPatientSet(query(Set.of(), valueFilter(SEX, "female"))));
    }

    @Test
    public void getPatientSet_minimumClauseSize_isolatingSubqueryIsDroppedFromAnOr() {
        // P OR (target AND X): the AND isolates patient 5, so it matches nobody and the result is P alone
        PhenotypicClause isolating =
            new PhenotypicSubquery(null, List.of(valueFilter(AGE, "47"), valueFilter(DIAGNOSIS, "yes")), Operator.AND);
        PhenotypicClause clause = new PhenotypicSubquery(null, List.of(valueFilter(SEX, "female"), isolating), Operator.OR);
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of())).thenReturn(Set.of(1, 2, 3, 4));
        when(phenotypicObservationStore.getKeysForValues(AGE, Set.of("47"), Set.of())).thenReturn(Set.of(5, 6, 7));
        when(phenotypicObservationStore.getKeysForValues(DIAGNOSIS, Set.of("yes"), Set.of())).thenReturn(Set.of(5, 20, 21));

        assertEquals(Set.of(1, 2, 3, 4), withMinimumClauseSize(3).getPatientSet(query(Set.of(), clause)));
        assertEquals(Set.of(1, 2, 3, 4, 5), withMinimumClauseSize(0).getPatientSet(query(Set.of(), clause)));
    }

    @Test
    public void getPatientSet_minimumClauseSize_smallLeafIsDroppedEvenWhenItsParentIsLarge() {
        PhenotypicClause clause = new PhenotypicSubquery(null, List.of(valueFilter(SEX, "female"), valueFilter(AGE, "47")), Operator.OR);
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of())).thenReturn(Set.of(1, 2));
        when(phenotypicObservationStore.getKeysForValues(AGE, Set.of("47"), Set.of())).thenReturn(Set.of(3, 4, 5));

        assertEquals(Set.of(3, 4, 5), withMinimumClauseSize(3).getPatientSet(query(Set.of(), clause)));
    }

    @Test
    public void getPatientSet_minimumClauseSize_wholeQueryBelowMinimumMatchesNobody() {
        PhenotypicClause clause = new PhenotypicSubquery(null, List.of(valueFilter(SEX, "female"), valueFilter(AGE, "47")), Operator.AND);
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of())).thenReturn(Set.of(1, 2, 3, 4));
        when(phenotypicObservationStore.getKeysForValues(AGE, Set.of("47"), Set.of())).thenReturn(Set.of(3, 4, 5));

        assertEquals(Set.of(), withMinimumClauseSize(3).getPatientSet(query(Set.of(), clause)));
    }

    @Test
    public void getPatientSet_minimumClauseSize_clausesAreMeasuredWithinConsentedPatients() {
        // The store reads only the caller's consent partitions, so the filter matches just the 2 consented patients
        Set<UserConsent> consents = Set.of(new UserConsent("phs1.c1"));
        when(phenotypicObservationStore.getKeysForValues(SEX, Set.of("female"), Set.of("phs1.c1"))).thenReturn(Set.of(1, 2));

        assertEquals(Set.of(), withMinimumClauseSize(3).getPatientSet(query(consents, valueFilter(SEX, "female"))));
        assertEquals(Set.of(1, 2), withMinimumClauseSize(0).getPatientSet(query(consents, valueFilter(SEX, "female"))));
    }

    @Test
    public void getPatientSet_minimumClauseSize_noClauseReturnsAllConsentedPatients() {
        when(phenotypicObservationStore.getPatientIds(Set.of("phs1.c1"))).thenReturn(new TreeSet<>(Set.of(1, 2)));

        assertEquals(Set.of(1, 2), withMinimumClauseSize(3).getPatientSet(query(Set.of(new UserConsent("phs1.c1")), null)));
    }
}
