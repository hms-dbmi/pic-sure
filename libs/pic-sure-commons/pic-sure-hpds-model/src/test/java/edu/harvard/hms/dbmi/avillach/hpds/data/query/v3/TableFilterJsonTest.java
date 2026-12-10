package edu.harvard.hms.dbmi.avillach.hpds.data.query.v3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

public class TableFilterJsonTest {

    private static final ObjectMapper STRICT = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Test
    public void aFilterWithoutWhereKeepsItsWireShape() throws Exception {
        String json = STRICT.writeValueAsString(new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\a\\", Set.of("x"), null, null, null));

        assertFalse(json.contains("where"), json);
    }

    @Test
    public void aTableFilterRoundTrips() throws Exception {
        String json = """
            {"phenotypicClause": {"phenotypicFilterType": "TABLE_FILTER", "conceptPath": "\\\\a\\\\MEDICATIONS\\\\",
              "where": {"operator": "OR", "clauses": [
                {"column": "drug", "values": ["metformin"]},
                {"column": "dose_mg", "min": 10, "max": 50},
                {"column": "active", "isNull": true},
                {"column": "recorded", "minDate": "2020-01-01T00:00:00Z"}]}},
             "expectedResultType": "COUNT"}""";

        Query query = STRICT.readValue(json, Query.class);

        PhenotypicFilter filter = assertInstanceOf(PhenotypicFilter.class, query.phenotypicClause());
        assertEquals(PhenotypicFilterType.TABLE_FILTER, filter.phenotypicFilterType());
        assertEquals(
            new TableWhere(
                Operator.OR,
                List.of(
                    new TableClause("drug", Set.of("metformin"), null, null, null), new TableClause("dose_mg", null, 10.0, 50.0, null),
                    new TableClause("active", null, null, null, true),
                    new TableClause("recorded", null, null, null, null, "2020-01-01T00:00:00Z", null)
                )
            ), filter.where()
        );
        assertEquals(filter, STRICT.readValue(STRICT.writeValueAsString(query), Query.class).phenotypicClause());
    }

    @Test
    public void whereDefaultsToAndWithNoClauses() {
        TableWhere where = new TableWhere(null, null);

        assertEquals(Operator.AND, where.operator());
        assertEquals(List.of(), where.clauses());
    }
}
