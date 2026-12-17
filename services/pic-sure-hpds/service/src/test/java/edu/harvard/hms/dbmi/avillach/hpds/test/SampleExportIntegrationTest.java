package edu.harvard.hms.dbmi.avillach.hpds.test;

import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.PhenoCube;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.AuthorizationFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilterType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.UserConsent;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.CsvWriter;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.AsyncResult;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.CountV3Processor;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.MultiValueQueryV3Processor;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.PatientV3Processor;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.PartitionedPhenotypicObservationStore;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.QueryExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.SampleProperties;
import edu.harvard.hms.dbmi.avillach.hpds.test.util.BuildIntegrationTestEnvironment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;

/**
 * Runs sample exports through the real {@link MultiValueQueryV3Processor}, {@link QueryExecutor}, phenotypic executor and sampler against
 * the integration dataset, and reads the exported patient ids back from the CSV the export wrote.
 *
 * <p>The integration dataset has no consents concept, so the partitioned observation store is a spy that serves one in-memory consents
 * cube listing each partition's real patients under the partition's name. Every other concept, and every lookup the executor and the
 * sampler make, goes to the real store. A query's consents name the partitions it reads, so the cohort always lies inside them.
 */
@ExtendWith(SpringExtension.class)
@EnableAutoConfiguration
@SpringBootTest(classes = edu.harvard.hms.dbmi.avillach.hpds.service.HpdsApplication.class)
@ActiveProfiles("integration-test")
public class SampleExportIntegrationTest {

    private static final String CONSENTS = AuthorizationFilter.CONSENTS_CONCEPT_PATH;
    private static final String SEX = "\\open_access-1000Genomes\\data\\SEX\\";
    private static final String POPULATION = "\\open_access-1000Genomes\\data\\POPULATION CODE\\";
    private static final List<String> PARTITIONS = List.of("partition1", "partition2", "partition3", "partition4");
    private static final String STUDY_ONE = "partition1";
    private static final String STUDY_TWO = "partition2";

    @Autowired
    private MultiValueQueryV3Processor processor;

    @Autowired
    private PatientV3Processor patientProcessor;

    @Autowired
    private CountV3Processor countProcessor;

    @Autowired
    private QueryExecutor queryExecutor;

    @Autowired
    private SampleProperties sampleProperties;

    @MockitoSpyBean
    private PartitionedPhenotypicObservationStore phenotypicObservationStore;

    private TreeSet<Integer> studyOne;
    private TreeSet<Integer> studyTwo;

    @BeforeAll
    public static void beforeAll() {
        BuildIntegrationTestEnvironment instance = BuildIntegrationTestEnvironment.INSTANCE;
    }

    @BeforeEach
    void serveConsents() {
        TreeMap<String, TreeSet<Integer>> membersByConsent = new TreeMap<>();
        for (String partition : PARTITIONS) {
            membersByConsent.put(partition, new TreeSet<>(phenotypicObservationStore.getPatientIds(Set.of(partition))));
        }
        studyOne = membersByConsent.get(STUDY_ONE);
        studyTwo = membersByConsent.get(STUDY_TWO);
        PhenoCube<String> consents = new PhenoCube<>(CONSENTS, String.class);
        consents.setCategoryMap(membersByConsent);
        doReturn(Optional.of(consents)).when(phenotypicObservationStore).getCube(eq(CONSENTS), any());
    }

    @Test
    void sampleExportForOneConsentIsASmallerSubsetOfTheFullExport() throws IOException {
        int minSize = sampleProperties.getMinSize();
        Set<Integer> cohort = queryExecutor.getPatientSubsetForQuery(femaleParticipants(false, STUDY_ONE));

        Set<Integer> fullExport = exportedPatientIds(femaleParticipants(false, STUDY_ONE));
        Set<Integer> sampleExport = exportedPatientIds(femaleParticipants(true, STUDY_ONE));

        assertEquals(cohort, fullExport);
        assertTrue(fullExport.size() > minSize, "the cohort must be above sample.min-size for this test to mean anything");
        assertTrue(studyOne.containsAll(fullExport));
        assertFalse(studyOne.equals(fullExport), "the phenotypic filter must narrow the consent group");
        assertEquals(minSize, sampleExport.size());
        assertTrue(sampleExport.size() < fullExport.size());
        assertTrue(fullExport.containsAll(sampleExport));
        assertTrue(studyOne.containsAll(sampleExport));
        assertEquals(sampleExport, exportedPatientIds(femaleParticipants(true, STUDY_ONE)));
    }

    @Test
    void sampleExportForTwoConsentsStaysInsideThemAndDrawsFromBoth() throws IOException {
        Set<Integer> fullExport = exportedPatientIds(femaleParticipants(false, STUDY_ONE, STUDY_TWO));
        Set<Integer> sampleExport = exportedPatientIds(femaleParticipants(true, STUDY_ONE, STUDY_TWO));

        assertEquals(sampleProperties.getMinSize(), sampleExport.size());
        assertTrue(fullExport.containsAll(sampleExport));
        assertTrue(sampleExport.stream().allMatch(id -> studyOne.contains(id) || studyTwo.contains(id)));
        assertTrue(sampleExport.stream().anyMatch(studyOne::contains));
        assertTrue(sampleExport.stream().anyMatch(studyTwo::contains));
    }

    @Test
    void sampleExportOfACohortAtOrBelowMinSizeIsTheFullExport() throws IOException {
        Set<Integer> fullExport = exportedPatientIds(smallCohort(false));
        Set<Integer> sampleExport = exportedPatientIds(smallCohort(true));

        assertFalse(fullExport.isEmpty());
        assertTrue(fullExport.size() <= sampleProperties.getMinSize());
        assertTrue(studyOne.containsAll(fullExport));
        assertEquals(fullExport, sampleExport);
    }

    /**
     * HPDS samples only the dataframe exports. A patient list that asks for a sample lists the whole cohort, because the refusal of that
     * request is made by the query service before the query reaches HPDS.
     */
    @Test
    void sampleFlagOnAPatientListIsIgnoredAndTheWholeCohortIsListed() throws IOException {
        Set<Integer> cohort = queryExecutor.getPatientSubsetForQuery(femaleParticipants(ResultType.PATIENTS, false, STUDY_ONE));

        Set<Integer> listed = listedPatientIds(femaleParticipants(ResultType.PATIENTS, true, STUDY_ONE));

        assertTrue(
            cohort.size() > sampleProperties.getMinSize(), "the cohort must be above sample.min-size for this test to mean anything"
        );
        assertEquals(cohort, listed);
        assertEquals(listedPatientIds(femaleParticipants(ResultType.PATIENTS, false, STUDY_ONE)), listed);
    }

    /** A count that asks for a sample counts the whole cohort, for the same reason as the patient list. */
    @Test
    void sampleFlagOnACountIsIgnoredAndTheWholeCohortIsCounted() {
        int cohortSize = queryExecutor.getPatientSubsetForQuery(femaleParticipants(ResultType.COUNT, false, STUDY_ONE)).size();

        int counted = countProcessor.runCounts(femaleParticipants(ResultType.COUNT, true, STUDY_ONE));

        assertTrue(cohortSize > sampleProperties.getMinSize(), "the cohort must be above sample.min-size for this test to mean anything");
        assertEquals(cohortSize, counted);
        assertEquals(countProcessor.runCounts(femaleParticipants(ResultType.COUNT, false, STUDY_ONE)), counted);
    }

    private static Query femaleParticipants(boolean sample, String... consents) {
        return femaleParticipants(ResultType.DATAFRAME, sample, consents);
    }

    private static Query femaleParticipants(ResultType resultType, boolean sample, String... consents) {
        return query(SEX, "female", resultType, sample, consents);
    }

    private static Query smallCohort(boolean sample) {
        return query(POPULATION, "KHV", ResultType.DATAFRAME, sample, STUDY_ONE);
    }

    private static Query query(String conceptPath, String value, ResultType resultType, boolean sample, String... consents) {
        Set<UserConsent> userConsents = Set.of(consents).stream().map(UserConsent::new).collect(Collectors.toSet());
        return new Query(
            List.of(SEX), List.of(), userConsents,
            new PhenotypicFilter(PhenotypicFilterType.FILTER, conceptPath, Set.of(value), null, null, null), List.of(), resultType, null, null,
            sample
        ).generateId();
    }

    private Set<Integer> listedPatientIds(Query query) throws IOException {
        File csv = File.createTempFile("patient-list-" + System.nanoTime(), ".csv");
        csv.deleteOnExit();
        AsyncResult result = new AsyncResult(query, patientProcessor, new CsvWriter(csv));
        result.setId(query.id().toString());
        result.run();
        assertEquals(AsyncResult.Status.SUCCESS, result.getStatus());
        List<String> rows = Files.readAllLines(csv.toPath());
        assertEquals("PATIENT_NUM", rows.get(0));
        Set<Integer> ids = rows.stream().skip(1).map(Integer::valueOf).collect(Collectors.toSet());
        assertEquals(rows.size() - 1, ids.size(), "the list holds each participant once");
        return ids;
    }

    private Set<Integer> exportedPatientIds(Query query) throws IOException {
        File csv = File.createTempFile("sample-export-" + System.nanoTime(), ".csv");
        csv.deleteOnExit();
        AsyncResult result = new AsyncResult(query, processor, new CsvWriter(csv));
        result.setId(query.id().toString());
        result.run();
        assertEquals(AsyncResult.Status.SUCCESS, result.getStatus());
        List<String> rows = Files.readAllLines(csv.toPath());
        assertEquals(MultiValueQueryV3Processor.PATIENT_ID_FIELD_NAME, rows.get(0).split(",", -1)[0]);
        Set<Integer> ids = rows.stream().skip(1).map(row -> Integer.valueOf(row.split(",", -1)[0])).collect(Collectors.toSet());
        assertEquals(rows.size() - 1, ids.size(), "the export holds one row per participant");
        return ids;
    }
}
