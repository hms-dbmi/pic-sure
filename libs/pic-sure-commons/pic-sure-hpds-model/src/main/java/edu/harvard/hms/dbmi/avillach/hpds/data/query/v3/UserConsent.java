package edu.harvard.hms.dbmi.avillach.hpds.data.query.v3;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "A consent the caller holds, which names a data partition HPDS may read.")
public record UserConsent(@Schema(description = "The consent identifier.", example = "phs000007.c1") String value) {
}
