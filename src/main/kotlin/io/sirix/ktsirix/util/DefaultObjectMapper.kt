package io.sirix.ktsirix.util

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule

/**
 * The mapper the client uses for every request and response.
 *
 * `FAIL_ON_UNKNOWN_PROPERTIES` stays disabled deliberately: SirixDB adds
 * response fields between releases (the `path` key on diff entries is one), and
 * a client that refuses an unknown field breaks on a server upgrade. Timestamps
 * are written as ISO-8601 strings rather than epoch numbers, because that is
 * what the `*-timestamp` parameters and `commitTimestamp` accept.
 *
 * Request bodies that must omit their absent fields say so themselves with
 * `@JsonInclude`, rather than this mapper changing inclusion globally and
 * reshaping every payload that passes through it.
 */
public object DefaultObjectMapper {
    public val instance: ObjectMapper =
        JsonMapper
            .builder()
            .addModule(JavaTimeModule())
            .addModule(KotlinModule.Builder().build())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build()
}
