package edu.harvard.dbmi.avillach.secretscanning.tokens;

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

    @Test
    void apiKeyDisplaysItsPrefixAndPsamasDisplayPrefix() {
        var token = new LeakedToken(USER_KEY, USER_KEY_TYPE);

        assertThat(token.display()).isEqualTo("picsure_u_3tr27SAb");
        assertThat(token.sha256()).isEqualTo("bc948dba33d524f780d844defd7e71e71c4e55038a5159b774c253cc2b6cd50a");
    }

    @Test
    void jwtDisplaysItsPrefixAndTheEndOfItsSignature() {
        var token = new LeakedToken(jwt("picsure_l_"), LONG_TERM_TYPE);

        assertThat(token.display()).isEqualTo("picsure_l_1ieXRlcw");
        assertThat(token.sha256()).isEqualTo("acae9811dd093c5dfb3c65127e7ac14257f931cc678594cf53c1f5bd00bc0146");
    }

    @Test
    void jwtWithAShortSignatureDisplaysAllOfIt() {
        assertThat(new LeakedToken("picsure_l_eyJ.e30.abc", LONG_TERM_TYPE).display()).isEqualTo("picsure_l_abc");
    }

    @Test
    void tokenThatIsNotOursDisplaysAtMostItsFirstTwelveCharacters() {
        var notOurs = new NotOurs(Reason.UNKNOWN_PREFIX);

        assertThat(new LeakedToken("other_0123456789abcdef", notOurs).display()).isEqualTo("other_012345");
        assertThat(new LeakedToken("short", notOurs).display()).isEqualTo("short");
    }

    @Test
    void toStringDoesNotContainTheToken() {
        assertThat(new LeakedToken(USER_KEY, USER_KEY_TYPE).toString()).doesNotContain(USER_KEY).doesNotContain(USER_KEY.substring(10));
        String jwt = jwt("picsure_l_");
        assertThat(new LeakedToken(jwt, LONG_TERM_TYPE).toString()).doesNotContain(jwt).doesNotContain(jwt.substring(10));
    }
}
