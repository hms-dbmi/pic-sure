package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.ColumnMeta;
import edu.harvard.hms.dbmi.avillach.hpds.data.phenotype.SummaryColumnMeta;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PhenotypicFilterValidatorTest {

    private PhenotypicFilterValidator phenotypicFilterValidator;

    private Map<String, SummaryColumnMeta> metaStore;

    @BeforeEach
    public void setup() {
        phenotypicFilterValidator = new PhenotypicFilterValidator(new TableStore("", false));
        metaStore = Map.of(
            "\\study123\\demographics\\sex\\", new SummaryColumnMeta().setCategorical(true), "\\study123\\demographics\\age\\",
            new SummaryColumnMeta().setCategorical(false).setMin(0.0).setMax(130.0)
        );
    }

    @Test
    public void validate_validCategoricalFilter_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\sex\\", Set.of("male"), null, null, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_nonExistingCategoricalFilter_isValid() {
        PhenotypicFilter phenotypicFilter = new PhenotypicFilter(
            PhenotypicFilterType.FILTER, "\\study123\\demographics\\not_a_real_concept\\", Set.of("male"), null, null, null
        );

        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_invalidCategoricalFilter_throwsException() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\age\\", Set.of("male"), null, null, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter, metaStore));
    }

    @Test
    public void validate_validNumericFilter_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\age\\", null, 20.0, 25.0, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_validNumericFilterMinOnly_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\age\\", null, 20.0, null, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_validNumericFilterMaxOnly_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\age\\", null, null, 45.0, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_nonExistingNumericFilter_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\not_a_real_concept\\", null, 20.0, null, null);

        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_invalidNumericFilter_throwsException() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\sex\\", null, null, 20.0, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter, metaStore));
    }

    @Test
    public void validate_invalidFilterValuesAndMinMax_throwsException() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.FILTER, "\\study123\\demographics\\sex\\", Set.of("male"), null, 20.0, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter, metaStore));
    }

    @Test
    public void validate_anyRecordOfFilter_isValid() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.ANY_RECORD_OF, "\\study123\\", null, null, null, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_anyRecordOfFilterWithValues_throwsException() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.ANY_RECORD_OF, "\\study123\\", Set.of("purple"), null, null, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter, metaStore));
        PhenotypicFilter phenotypicFilter2 =
            new PhenotypicFilter(PhenotypicFilterType.ANY_RECORD_OF, "\\study123\\", null, 42.0, null, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter2, metaStore));
    }


    @Test
    public void validate_requiredFilter_isValid() {
        PhenotypicFilter phenotypicFilter = new PhenotypicFilter(PhenotypicFilterType.REQUIRED, "\\study123\\", null, null, null, null);
        phenotypicFilterValidator.validate(phenotypicFilter, metaStore);
    }

    @Test
    public void validate_requiredFilterWithValues_throwsException() {
        PhenotypicFilter phenotypicFilter =
            new PhenotypicFilter(PhenotypicFilterType.REQUIRED, "\\study123\\", Set.of("purple"), null, null, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter, metaStore));
        PhenotypicFilter phenotypicFilter2 = new PhenotypicFilter(PhenotypicFilterType.REQUIRED, "\\study123\\", null, 42.0, null, null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(phenotypicFilter2, metaStore));
    }

    @Test
    public void validate_validAuthorizationFilter_isValid() {
        AuthorizationFilter authorizationFilter = new AuthorizationFilter("\\study123\\demographics\\sex\\", Set.of("male"));
        phenotypicFilterValidator.validate(authorizationFilter, metaStore);
    }

    @Test
    public void validate_emptyValuesAuthorizationFilter_throwsException() {
        // Authorization filters cannot be empty
        AuthorizationFilter authorizationFilter = new AuthorizationFilter("\\study123\\demographics\\sex\\", Set.of());
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(authorizationFilter, metaStore));
        AuthorizationFilter nullAuthorizationFilter = new AuthorizationFilter("\\study123\\demographics\\sex\\", null);
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(nullAuthorizationFilter, metaStore));
    }

    @Test
    public void validate_continuousAuthorizationFilter_throwsException() {
        AuthorizationFilter authorizationFilter = new AuthorizationFilter("\\study123\\demographics\\age\\", Set.of("male"));
        assertThrows(IllegalArgumentException.class, () -> phenotypicFilterValidator.validate(authorizationFilter, metaStore));
    }


}
