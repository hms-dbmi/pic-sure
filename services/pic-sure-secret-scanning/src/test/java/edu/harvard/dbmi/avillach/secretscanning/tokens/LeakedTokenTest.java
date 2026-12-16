package edu.harvard.dbmi.avillach.secretscanning.tokens;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties.Format;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.NotOurs;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Reason;
import edu.harvard.dbmi.avillach.secretscanning.tokens.Classification.Recognised;
import org.junit.jupiter.api.Test;

import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.USER_KEY;
import static edu.harvard.dbmi.avillach.secretscanning.tokens.SyntheticTokens.jwt;
import static org.assertj.core.api.Assertions.assertThat;

class LeakedTokenTest {

    private static final Recognised USER_KEY_TYPE =
        new Recognised("api-key-user", "picsure_u_", Format.API_KEY_CHECKSUM, "api-key", true, true);
    private static final Recognised LONG_TERM_TYPE = new Recognised("long-term", "picsure_l_", Format.JWT, "long-term-token", true, true);
    private static final NotOurs NOT_OURS = new NotOurs(Reason.UNKNOWN_PREFIX);

    @Test
    void apiKeyDisplaysItsPrefixAndPsamasDisplayPrefix() {
        assertThat(new LeakedToken(USER_KEY, USER_KEY_TYPE).display()).isEqualTo("picsure_u_3tr27SAb");
    }

    @Test
    void jwtDisplaysItsPrefixAndTheEndOfItsSignature() {
        assertThat(new LeakedToken(jwt("picsure_l_"), LONG_TERM_TYPE).display()).isEqualTo("picsure_l_1ieXRlcw");
    }

    @Test
    void jwtWithAShortSignatureDisplaysAllOfIt() {
        assertThat(new LeakedToken("picsure_l_eyJ0.e30.abc", LONG_TERM_TYPE).display()).isEqualTo("picsure_l_abc");
    }

    @Test
    void tokenThatIsNotOursDisplaysAtMostTwelveCharactersAndNeverMoreThanHalf() {
        assertThat(new LeakedToken("other_0123456789abcdefghij", NOT_OURS).display()).isEqualTo("other_012345");
        assertThat(new LeakedToken("short-value", NOT_OURS).display()).isEqualTo("short");
    }

    @Test
    void sha256IsTheLowerCaseHexDigestOfTheToken() {
        assertThat(new LeakedToken(USER_KEY, USER_KEY_TYPE).sha256())
            .isEqualTo("bc948dba33d524f780d844defd7e71e71c4e55038a5159b774c253cc2b6cd50a");
        assertThat(new LeakedToken(jwt("picsure_l_"), LONG_TERM_TYPE).sha256())
            .isEqualTo("acae9811dd093c5dfb3c65127e7ac14257f931cc678594cf53c1f5bd00bc0146");
    }

    @Test
    void toStringDoesNotContainTheToken() {
        assertThat(new LeakedToken(USER_KEY, USER_KEY_TYPE).toString()).doesNotContain(USER_KEY.substring(10));
        String jwt = jwt("picsure_l_");
        assertThat(new LeakedToken(jwt, LONG_TERM_TYPE).toString()).doesNotContain(jwt.substring(10));
        assertThat(new LeakedToken("short-value", NOT_OURS).toString()).doesNotContain("short-value");
    }

    @Test
    void jsonDoesNotContainTheToken() throws Exception {
        String json = new ObjectMapper().writeValueAsString(new LeakedToken(USER_KEY, USER_KEY_TYPE));

        assertThat(json).doesNotContain(USER_KEY.substring(10)).contains("picsure_u_3tr27SAb");
    }
}
