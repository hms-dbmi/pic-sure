package edu.harvard.hms.dbmi.avillach.auth.utils;

import static org.assertj.core.api.Assertions.assertThat;

import edu.harvard.hms.dbmi.avillach.auth.model.ras.Passport;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class JWTUtilPassportDecodingTest {

    private static final String PAYLOAD = "{\"txn\":\"~~~~~~.fabd97d17d4c88ab\"}";

    @Test
    void passportPayloadIsReadAsUnpaddedBase64Url() {
        String segment = Base64.getUrlEncoder().withoutPadding().encodeToString(PAYLOAD.getBytes(StandardCharsets.UTF_8));
        assertThat(segment).containsAnyOf("-", "_");

        Optional<Passport> passport = JWTUtil.parsePassportJWTV11("header." + segment + ".signature");

        assertThat(passport).map(Passport::getTxn).contains("~~~~~~.fabd97d17d4c88ab");
        assertThat(JWTUtil.decodePassport("header." + segment + ".signature")).contains(PAYLOAD);
    }

    @Test
    void passportPayloadThatIsNotBase64UrlGivesNoPassport() {
        assertThat(JWTUtil.parsePassportJWTV11("header.not+base64/url.signature")).isEmpty();
        assertThat(JWTUtil.parseGa4ghPassportV1("header.not+base64/url.signature")).isEmpty();
        assertThat(JWTUtil.decodePassport("header.not+base64/url.signature")).isEmpty();
    }
}
