package edu.harvard.hms.dbmi.avillach.hpds.test;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.*;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.QueryExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.test.util.BuildIntegrationTestEnvironment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TABLE_FILTER over the Synthea FHIR Conditions in {@code src/test/resources/tables/condition.parquet}, alone and joined with key/value
 * concepts. The table's rows are under the {@code fhir} consent; its patient ids are spread over the four phenotypic test partitions.
 */
@ExtendWith(SpringExtension.class)
@EnableAutoConfiguration
@SpringBootTest(classes = edu.harvard.hms.dbmi.avillach.hpds.service.HpdsApplication.class)
@ActiveProfiles("integration-test")
public class FhirTableFilterIntegrationTest {

    private static final String SEX = "\\open_access-1000Genomes\\data\\SEX\\";
    private static final String AGE = "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\";
    private static final String FHIR_CONDITION = "\\fhir\\condition\\";
    private static final String CKD_STAGE_2 = "431856006";
    private static final String CKD_STAGE_3 = "433144002";
    private static final String[] ALL_CONSENTS = {"fhir", "partition1", "partition2", "partition3", "partition4"};

    @Autowired
    private QueryExecutor queryExecutor;

    @BeforeAll
    public static void beforeAll() {
        BuildIntegrationTestEnvironment instance = BuildIntegrationTestEnvironment.INSTANCE;
    }

    @Test
    public void fhirConditionsByCode() {
        assertEquals(
            Set.of(198959, 200105, 200854, 201250, 201779, 202131),
            patients(table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_3)))
        );
    }

    @Test
    public void fhirConditionColumnsMustMatchTheSameRow() {
        assertEquals(
            Set.of(200105, 201250, 201779),
            patients(table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_3), values("clinicalStatusCode", "active")))
        );
    }

    @Test
    public void fhirConditionWithAnyOfSeveralCodes() {
        assertEquals(
            Set.of(197770, 198959, 200105, 200854, 201250, 201779, 201867, 202131),
            patients(table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3)))
        );
    }

    @Test
    public void fhirConditionsByOnsetDate() {
        assertEquals(
            Set.of(197770, 200105, 201779, 201867),
            patients(table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3), onset("2010-01-01T00:00:00Z", null)))
        );
        assertEquals(
            Set.of(200105, 200854),
            patients(
                table(
                    FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3),
                    onset("1990-01-01T00:00:00Z", "1999-12-31T23:59:59Z")
                )
            )
        );
    }

    @Test
    public void onsetBoundsAreInclusiveAndTakeAnyOffset() {
        // 200105's stage 3 onset is 2012-11-20T04:35:01-05:00; 201779's, in 2013, is the only later one.
        assertEquals(
            Set.of(198959, 200105, 200854, 201250, 202131),
            patients(table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_3), onset(null, "2012-11-20T04:35:01-05:00")))
        );
    }

    @Test
    public void fhirConditionsInDifferentRows() {
        PhenotypicClause clause = and(
            table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2)),
            table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_3), values("clinicalStatusCode", "resolved"))
        );
        assertEquals(Set.of(198959, 200854, 202131), patients(clause));
    }

    @Test
    public void fhirConditionsNeedTheFhirConsent() {
        PhenotypicFilter ckdStage3 = table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_3));
        assertEquals(Set.of(198959, 200105, 200854, 201250, 201779, 202131), patients(ckdStage3, "fhir"));
        assertEquals(Set.of(), patients(ckdStage3, "partition2", "partition4"));
    }

    @Test
    public void fhirConditionAndCategoricalFilter() {
        PhenotypicClause clause = and(
            table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3)),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, SEX, Set.of("female"), null, null, null)
        );
        assertEquals(Set.of(197770, 200105, 200854, 201250), patients(clause, ALL_CONSENTS));
    }

    @Test
    public void fhirConditionAndContinuousFilter() {
        PhenotypicClause clause = and(
            table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3)),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, AGE, null, 50.0, null, null)
        );
        assertEquals(Set.of(197770), patients(clause, ALL_CONSENTS));
    }

    @Test
    public void fhirConditionJoinsOnlyTheConsentedPartitions() {
        // 197770, the female in partition1, drops out without the partition1 consent.
        PhenotypicClause clause = and(
            table(FHIR_CONDITION, Operator.AND, values("codeCode", CKD_STAGE_2, CKD_STAGE_3)),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, SEX, Set.of("female"), null, null, null)
        );
        assertEquals(Set.of(200105, 200854, 201250), patients(clause, "fhir", "partition4"));
    }

    private Set<Integer> patients(PhenotypicClause clause, String... consents) {
        Query query = new Query(List.of(), List.of(), Set.of(), clause, List.of(), ResultType.COUNT, null, null);
        if (consents.length > 0) {
            query = query.setUserConsents(Arrays.stream(consents).map(UserConsent::new).collect(Collectors.toSet()));
        }
        return new HashSet<>(queryExecutor.getPatientSubsetForQuery(query));
    }

    private static PhenotypicFilter table(String conceptPath, Operator operator, TableClause... clauses) {
        return new PhenotypicFilter(
            PhenotypicFilterType.TABLE_FILTER, conceptPath, null, null, null, null, new TableWhere(operator, List.of(clauses))
        );
    }

    private static TableClause values(String column, String... values) {
        return new TableClause(column, Set.of(values), null, null, null);
    }

    private static TableClause onset(String minDate, String maxDate) {
        return new TableClause("onsetDateTime", null, null, null, null, minDate, maxDate);
    }

    private static PhenotypicSubquery and(PhenotypicClause... clauses) {
        return new PhenotypicSubquery(null, List.of(clauses), Operator.AND);
    }
}
