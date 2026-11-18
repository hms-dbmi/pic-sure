package edu.harvard.hms.dbmi.avillach.query.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.ResultType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;

class SampleRulesTest {

    private static final String AUTH = "auth";
    private static final String OPEN = "open";

    private static final SampleRules RULES = new SampleRules();

    private static Query query(ResultType type, boolean sample) {
        return new Query(List.of(), List.of(), null, List.of(), type, null, null, sample);
    }

    private static void assertRefused(Runnable check, String errorType) {
        assertThatThrownBy(check::run).isInstanceOfSatisfying(PicsureException.class, refused -> {
            assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getErrorType()).isEqualTo(errorType);
        });
    }

    @Test
    void sampleFromACallerWithNoOwnerIs400SampleRequiresOwner() {
        assertThatThrownBy(() -> RULES.check(AUTH, query(ResultType.DATAFRAME, true), false))
            .isInstanceOfSatisfying(PicsureException.class, refused -> {
                assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(refused.getErrorType()).isEqualTo("sample_requires_owner");
                assertThat(refused.getMessage()).isEqualTo("Sample datasets are only available to a signed-in user");
            });
    }

    @Test
    void ownerRuleIsReportedAfterTheOtherRules() {
        assertRefused(() -> RULES.check(OPEN, query(ResultType.DATAFRAME, true), false), "bad_request");
        assertRefused(() -> RULES.check(AUTH, query(ResultType.COUNT, true), false), "bad_request");
    }

    @Test
    void ownerRulePassesASampleFromAnOwnerAndAnyQueryThatIsNotASample() {
        assertThatCode(() -> RULES.check(AUTH, query(ResultType.DATAFRAME, true), true)).doesNotThrowAnyException();
        assertThatCode(() -> RULES.check(AUTH, query(ResultType.DATAFRAME, false), false)).doesNotThrowAnyException();
        assertThatCode(() -> RULES.check(OPEN, Map.of("expectedResultType", "COUNT"), false)).doesNotThrowAnyException();
        assertThatCode(() -> RULES.check(AUTH, null, false)).doesNotThrowAnyException();
    }

    @Test
    void backendIsReportedBeforeResultType() {
        assertThatThrownBy(() -> RULES.check(OPEN, query(ResultType.COUNT, true)))
            .isInstanceOfSatisfying(PicsureException.class, refused -> {
                assertThat(refused.getErrorType()).isEqualTo("bad_request");
                assertThat(refused.getMessage()).isEqualTo("Sample datasets are only available for authorized access queries");
            });
    }

    @ParameterizedTest
    @EnumSource(value = ResultType.class, mode = EnumSource.Mode.EXCLUDE, names = {"DATAFRAME", "DATAFRAME_PFB", "DATAFRAME_TIMESERIES"})
    void sampleOnEachNonExportResultTypeIs400(ResultType type) {
        assertThatThrownBy(() -> RULES.check(AUTH, query(type, true))).isInstanceOfSatisfying(PicsureException.class, refused -> {
            assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getErrorType()).isEqualTo("bad_request");
            assertThat(refused.getMessage()).isEqualTo(
                "Sample datasets are not available for the result type " + type.name()
                    + ". They are only available for the result types DATAFRAME, DATAFRAME_PFB and DATAFRAME_TIMESERIES."
            );
        });
    }

    @Test
    void sampleWithNoResultTypeIs400() {
        assertThatThrownBy(() -> RULES.check(AUTH, query(null, true))).isInstanceOfSatisfying(PicsureException.class, refused -> {
            assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.getErrorType()).isEqualTo("bad_request");
            assertThat(refused.getMessage())
                .isEqualTo("Sample datasets are only available for the result types DATAFRAME, DATAFRAME_PFB and DATAFRAME_TIMESERIES");
        });
    }

    @ParameterizedTest
    @EnumSource(value = ResultType.class, names = {"DATAFRAME", "DATAFRAME_PFB", "DATAFRAME_TIMESERIES"})
    void sampleOnEachDataframeTypePasses(ResultType type) {
        assertThatCode(() -> RULES.check(AUTH, query(type, true))).doesNotThrowAnyException();
    }

    @Test
    void sampleOnOpenBackendIs400() {
        assertThatThrownBy(() -> RULES.check(OPEN, query(ResultType.DATAFRAME, true)))
            .isInstanceOfSatisfying(PicsureException.class, refused -> {
                assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(refused.getErrorType()).isEqualTo("bad_request");
                assertThat(refused.getMessage()).doesNotContain("DATAFRAME_PFB");
            });
    }

    @ParameterizedTest
    @EnumSource(ResultType.class)
    void nonSampleQueryIsNeverChecked(ResultType type) {
        assertThatCode(() -> RULES.check(OPEN, query(type, false))).doesNotThrowAnyException();
    }

    @Test
    void bodyThatIsNotAQueryIsNeverChecked() {
        assertThatCode(() -> RULES.check(AUTH, null)).doesNotThrowAnyException();
        assertThatCode(() -> RULES.check(AUTH, "q")).doesNotThrowAnyException();
    }

    @Test
    void untypedBodyCarryingSampleIsChecked() {
        Map<String, Object> untypedExport = Map.of("expectedResultType", "DATAFRAME", "sample", true);
        Map<String, Object> untypedCount = Map.of("expectedResultType", "COUNT", "sample", true);

        assertThatCode(() -> RULES.check(AUTH, untypedExport)).doesNotThrowAnyException();
        assertRefused(() -> RULES.check(OPEN, untypedExport), "bad_request");
        assertRefused(() -> RULES.check(AUTH, untypedCount), "bad_request");
    }

    @Test
    void untypedBodyThatIsNotAQueryAndAsksForSampleIs400() {
        Map<String, Object> unreadable = Map.of("expectedResultType", "DATAFRAME", "sample", true, "notAQueryMember", 1);

        assertRefused(() -> RULES.check(AUTH, unreadable), "bad_request");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "\"true\"", "\"false\"", "1", "0", "null", "{}", "[]"})
    void untypedBodyThatIsNotAQueryIsRefusedForAnySampleValueButLiteralFalse(String sampleJson) throws Exception {
        Object unreadable = new ObjectMapper().readValue("{\"notAQueryMember\":1,\"sample\":" + sampleJson + "}", Object.class);

        assertRefused(() -> RULES.check(AUTH, unreadable), "bad_request");
    }

    @Test
    void untypedTreeThatIsNotAQueryAndAsksForSampleIs400() throws Exception {
        Object tree = new ObjectMapper().readTree("{\"notAQueryMember\":1,\"sample\":true}");

        assertRefused(() -> RULES.check(AUTH, tree), "bad_request");
    }

    @Test
    void untypedBodyThatCannotBeReadAsJsonIs400() {
        Object unserializable = new Object();

        assertRefused(() -> RULES.check(AUTH, unserializable), "bad_request");
    }

    @Test
    void untypedBodyThatIsNotAQueryAndDoesNotAskForSamplePasses() throws Exception {
        Object sampleFalse = new ObjectMapper().readValue("{\"notAQueryMember\":1,\"sample\":false}", Object.class);
        Object sampleAbsent = Map.of("notAQueryMember", 1);

        assertThatCode(() -> RULES.check(AUTH, sampleFalse)).doesNotThrowAnyException();
        assertThatCode(() -> RULES.check(AUTH, sampleAbsent)).doesNotThrowAnyException();
    }
}
