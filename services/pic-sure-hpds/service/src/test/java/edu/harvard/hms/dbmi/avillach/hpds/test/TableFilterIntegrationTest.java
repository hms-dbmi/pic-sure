package edu.harvard.hms.dbmi.avillach.hpds.test;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.*;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.QueryExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.processing.v3.QueryValidator;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

/** TABLE_FILTER over the parquet tables in {@code src/test/resources/tables}, alone and combined with key/value concepts. */
@ExtendWith(SpringExtension.class)
@EnableAutoConfiguration
@SpringBootTest(classes = edu.harvard.hms.dbmi.avillach.hpds.service.HpdsApplication.class)
@ActiveProfiles("integration-test")
public class TableFilterIntegrationTest {

    private static final String MEDICATIONS = "\\open_access-1000Genomes\\data\\MEDICATIONS\\";
    private static final String LAB_RESULTS = "\\open_access-1000Genomes\\data\\LAB_RESULTS\\";
    private static final String DIAGNOSES = "\\open_access-1000Genomes\\data\\DIAGNOSES\\";
    private static final String SEX = "\\open_access-1000Genomes\\data\\SEX\\";
    private static final String AGE = "\\open_access-1000Genomes\\data\\SYNTHETIC_AGE\\";

    @Autowired
    private QueryExecutor queryExecutor;

    @Autowired
    private QueryValidator queryValidator;

    @BeforeAll
    public static void beforeAll() {
        BuildIntegrationTestEnvironment instance = BuildIntegrationTestEnvironment.INSTANCE;
    }

    @Test
    public void clausesMustMatchTheSameRow() {
        assertEquals(
            Set.of(197506, 197509, 197510, 197512, 198004),
            patients(table(MEDICATIONS, Operator.AND, values("drug", "metformin"), values("active", "true")))
        );
    }

    @Test
    public void separateTableFiltersCanMatchDifferentRows() {
        // 197508 and 199000 have metformin in one row and an active prescription in another.
        PhenotypicClause clause =
            and(table(MEDICATIONS, Operator.AND, values("drug", "metformin")), table(MEDICATIONS, Operator.AND, values("active", "true")));
        assertEquals(Set.of(197506, 197508, 197509, 197510, 197512, 198004, 199000), patients(clause));
    }

    @Test
    public void clausesCanBeCombinedWithOr() {
        assertEquals(
            Set.of(197506, 197509, 197510, 199000),
            patients(table(MEDICATIONS, Operator.OR, values("drug", "lisinopril"), range("dose_mg", 1000.0, null)))
        );
    }

    @Test
    public void numericEqualityUsesValues() {
        assertEquals(Set.of(197506, 197512, 199000), patients(table(MEDICATIONS, Operator.AND, values("dose_mg", "500"))));
    }

    @Test
    public void booleanColumnsUseTrueOrFalseValues() {
        assertEquals(Set.of(197508, 199000), patients(table(MEDICATIONS, Operator.AND, values("active", "false"))));
    }

    @Test
    public void nullChecks() {
        assertEquals(Set.of(197510), patients(table(MEDICATIONS, Operator.AND, isNull("dose_mg", true))));
        assertEquals(Set.of(197511), patients(table(MEDICATIONS, Operator.AND, isNull("active", true))));
        assertEquals(
            Set.of(197506, 197508, 197509, 197513, 198001),
            patients(table(LAB_RESULTS, Operator.AND, values("test_name", "HbA1c"), isNull("result", false)))
        );
    }

    @Test
    public void anEmptyWhereMatchesEveryPatientWithARow() {
        Set<Integer> everyPatient = Set.of(197506, 197508, 197509, 197510, 197511, 197512, 198004, 199000, 200002);
        assertEquals(
            everyPatient, patients(new PhenotypicFilter(PhenotypicFilterType.TABLE_FILTER, MEDICATIONS, null, null, null, null, null))
        );
        assertEquals(everyPatient, patients(table(MEDICATIONS, Operator.AND)));
    }

    @Test
    public void onlyRowsInTheCallersConsentsMatch() {
        PhenotypicFilter activeMetformin = table(MEDICATIONS, Operator.AND, values("drug", "metformin"), values("active", "true"));
        assertEquals(Set.of(198004), patients(activeMetformin, "partition2", "partition3"));
        assertEquals(Set.of(197506, 197509, 197510, 197512), patients(activeMetformin, "partition1"));
        assertEquals(Set.of(), patients(activeMetformin, "partition4"));
    }

    @Test
    public void bigintPatientIds() {
        assertEquals(
            Set.of(197506, 197509, 198001),
            patients(table(LAB_RESULTS, Operator.AND, values("test_name", "HbA1c"), range("result", 7.0, null)))
        );
    }

    @Test
    public void tableFilterAndCategoricalFilter() {
        PhenotypicClause clause = and(
            table(MEDICATIONS, Operator.AND, values("drug", "metformin"), values("active", "true")),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, SEX, Set.of("female"), null, null, null)
        );
        assertEquals(Set.of(197510, 197512, 198004), patients(clause));
    }

    @Test
    public void tableFilterAndContinuousFilter() {
        PhenotypicClause clause = and(
            table(MEDICATIONS, Operator.AND, values("drug", "metformin"), values("active", "true")),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, AGE, null, 40.0, 45.0, null)
        );
        assertEquals(Set.of(197506, 197510, 197512), patients(clause));
    }

    @Test
    public void tableFilterOrKeyValueFilter() {
        PhenotypicFilter age = new PhenotypicFilter(PhenotypicFilterType.FILTER, AGE, null, 52.0, 52.0, null);
        Set<Integer> expected = new HashSet<>(patients(age));
        expected.addAll(Set.of(197506, 197509, 198004));

        assertEquals(expected, patients(or(table(DIAGNOSES, Operator.AND, values("code", "E11")), age)));
    }

    @Test
    public void twoTablesAndAKeyValueFilter() {
        PhenotypicClause clause = and(
            table(MEDICATIONS, Operator.AND, values("drug", "metformin"), values("active", "true")),
            table(LAB_RESULTS, Operator.AND, values("test_name", "HbA1c"), range("result", 7.0, null)),
            new PhenotypicFilter(PhenotypicFilterType.FILTER, SEX, Set.of("male"), null, null, null)
        );
        assertEquals(Set.of(197506, 197509), patients(clause));
    }

    @Test
    public void nestedSubqueries() {
        PhenotypicClause clause = and(
            new PhenotypicFilter(PhenotypicFilterType.FILTER, SEX, Set.of("male"), null, null, null),
            or(
                table(LAB_RESULTS, Operator.AND, values("test_name", "HbA1c"), range("result", 7.0, null)),
                table(MEDICATIONS, Operator.AND, values("drug", "lisinopril"))
            )
        );
        assertEquals(Set.of(197506, 197509, 198001), patients(clause));
    }

    @Test
    public void rangeOnAnIntegerColumn() {
        assertEquals(
            Set.of(197506), patients(table(DIAGNOSES, Operator.AND, values("code", "E11"), range("age_at_diagnosis", null, 40.0)))
        );
    }

    @Test
    public void invalidTableFiltersAreRejected() {
        List<PhenotypicFilter> invalid = List.of(
            table("\\open_access-1000Genomes\\data\\NOT_A_TABLE\\", Operator.AND),
            table(MEDICATIONS, Operator.AND, values("not_a_column", "x")), table(MEDICATIONS, Operator.AND, range("drug", 1.0, null)),
            table(MEDICATIONS, Operator.AND, values("active", "yes")), table(MEDICATIONS, Operator.AND, values("dose_mg", "lots")),
            table(MEDICATIONS, Operator.AND, new TableClause("dose_mg", Set.of("500"), 1.0, null, null)),
            table(MEDICATIONS, Operator.AND, new TableClause("dose_mg", null, null, null, null)),
            table(MEDICATIONS, Operator.AND, new TableClause(null, Set.of("x"), null, null, null)),
            new PhenotypicFilter(PhenotypicFilterType.TABLE_FILTER, MEDICATIONS, Set.of("metformin"), null, null, null, null)
        );
        for (PhenotypicFilter filter : invalid) {
            assertThrows(IllegalArgumentException.class, () -> queryValidator.validate(query(filter)), filter.toString());
        }
    }

    @Test
    public void aValidTableFilterPassesValidation() {
        queryValidator.validate(
            query(table(MEDICATIONS, Operator.OR, values("drug", "metformin"), range("dose_mg", 1.0, 2.0), isNull("active", true)))
        );
    }

    private Set<Integer> patients(PhenotypicClause clause, String... consents) {
        Query query = query(clause);
        if (consents.length > 0) {
            query = query.setUserConsents(Arrays.stream(consents).map(UserConsent::new).collect(Collectors.toSet()));
        }
        return new HashSet<>(queryExecutor.getPatientSubsetForQuery(query));
    }

    private static Query query(PhenotypicClause clause) {
        return new Query(List.of(), List.of(), Set.of(), clause, List.of(), ResultType.COUNT, null, null);
    }

    private static PhenotypicFilter table(String conceptPath, Operator operator, TableClause... clauses) {
        return new PhenotypicFilter(
            PhenotypicFilterType.TABLE_FILTER, conceptPath, null, null, null, null, new TableWhere(operator, List.of(clauses))
        );
    }

    private static TableClause values(String column, String... values) {
        return new TableClause(column, Set.of(values), null, null, null);
    }

    private static TableClause range(String column, Double min, Double max) {
        return new TableClause(column, null, min, max, null);
    }

    private static TableClause isNull(String column, boolean isNull) {
        return new TableClause(column, null, null, null, isNull);
    }

    private static PhenotypicSubquery and(PhenotypicClause... clauses) {
        return new PhenotypicSubquery(null, List.of(clauses), Operator.AND);
    }

    private static PhenotypicSubquery or(PhenotypicClause... clauses) {
        return new PhenotypicSubquery(null, List.of(clauses), Operator.OR);
    }
}
