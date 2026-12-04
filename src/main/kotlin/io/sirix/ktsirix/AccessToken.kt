package io.sirix.ktsirix

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant

/**
 * The body of `POST /token`.
 *
 * SirixDB passes the OAuth2 provider's response through verbatim, so the field
 * names are Keycloak's **snake_case** ones (KC-AUTH-02). Only `access_token` is
 * guaranteed: a server started with `auth.mode=none` answers with
 * `{"access_token","token_type","sub","preferred_username"}` and no
 * `expires_in` or `refresh_token` at all (KC-AUTH-03).
 */
public data class TokenResponse(
    @JsonProperty("access_token") val accessToken: String,
    @JsonProperty("expires_in") val expiresIn: Long? = null,
    @JsonProperty("refresh_token") val refreshToken: String? = null,
) {
    /**
     * The body `POST /logout` accepts (KC-AUTH-08).
     *
     * `openapi.yaml` says to post "the JSON object previously returned by
     * `POST /token`", and a current server answers that with
     * `400 "Invalid logout payload."`: the handler decodes the body as a
     * Vert.x `User`, so it has to be wrapped in `principal`, and the revoke
     * call then reads the tokens under the **hyphenated** names `access-token`
     * and `refresh-token`. Measured, not inferred — see the divergence table in
     * `docs/CONTRACT.md`.
     */
    @JsonIgnore
    public fun logoutPayload(): Map<String, Any?> =
        mapOf(
            "principal" to
                buildMap {
                    put("access-token", accessToken)
                    refreshToken?.let { put("refresh-token", it) }
                },
        )

    internal fun toAccessToken(now: Instant = Instant.now()): AccessToken =
        AccessToken(
            value = accessToken,
            // No `expires_in` means the server never told us it expires — an
            // `auth.mode=none` token does not. Guessing a lifetime here would
            // produce a refresh loop against a server that has no refresh
            // endpoint state to refresh.
            expirationTime = expiresIn?.let { now.plusSeconds(it) },
            refreshToken = refreshToken,
            logoutPayload = logoutPayload(),
        )
}

/** A token held by [AuthenticationManager], with the moment it stops being usable. */
internal data class AccessToken(
    val value: String,
    val expirationTime: Instant?,
    val refreshToken: String?,
    val logoutPayload: Map<String, Any?>,
) {
    /**
     * Whether the token is still safe to send.
     *
     * A leeway shorter than one round trip would hand out a token that expires
     * in flight, so the check retires it [LEEWAY_SECONDS] early.
     */
    fun isUsableAt(now: Instant = Instant.now()): Boolean =
        expirationTime == null || now.plusSeconds(LEEWAY_SECONDS) < expirationTime

    private companion object {
        const val LEEWAY_SECONDS = 5L
    }
}
