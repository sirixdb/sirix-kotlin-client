package io.sirix.ktsirix

/**
 * Holds the bearer token for a [Sirix] session and renews it when it runs out.
 *
 * Two modes:
 *
 *  * **credentials** — authenticate with a username and password, then reuse
 *    the token until it expires, renewing it with its refresh token when the
 *    server issued one and by re-authenticating when it did not (KC-AUTH-07).
 *  * **[anonymous]** — a server started with `auth.mode=none` wants no
 *    `Authorization` header at all, so [getAccessToken] answers `null` and no
 *    `/token` call is ever made (KC-AUTH-06).
 *
 * Instances are safe to share between threads; token renewal is serialized.
 */
public class AuthenticationManager private constructor(
    private val credentials: Credentials?,
) {
    private val lock = Any()

    private var accessToken: AccessToken? = null

    /** Authenticates with a username and a password. */
    public constructor(
        username: String,
        password: String,
        client: ApiClient,
    ) : this(Credentials(username, password, client))

    /** Whether this session authenticates at all. */
    public val isAnonymous: Boolean
        get() = credentials == null

    /**
     * The token to put in `Authorization: Bearer …`, or `null` for an anonymous
     * session.
     */
    public fun getAccessToken(): String? {
        val credentials = this.credentials ?: return null
        synchronized(lock) {
            val cached = accessToken
            if (cached != null && cached.isUsableAt()) {
                return cached.value
            }
            // A token with no refresh token cannot be refreshed — an
            // `auth.mode=none` server issues exactly that — so fall back to
            // authenticating again rather than posting a null refresh token.
            val renewed =
                cached?.refreshToken?.let { credentials.client.refreshToken(it) }
                    ?: credentials.client.authenticate(credentials.username, credentials.password)
            return renewed.toAccessToken().also { accessToken = it }.value
        }
    }

    /**
     * `POST /logout` — revokes the current token, if there is one, and forgets
     * it.
     *
     * A token with no refresh token is not revocable: the server revokes both
     * tokens and fails the request when the refresh token is missing, which is
     * exactly the token an `auth.mode=none` server issues. There is no session
     * to end in that mode, so the token is forgotten locally and no request is
     * sent.
     */
    public fun logout() {
        synchronized(lock) {
            val current = accessToken ?: return
            accessToken = null
            if (current.refreshToken == null) return
            credentials?.client?.logout(current.logoutPayload)
        }
    }

    internal data class Credentials(
        val username: String,
        val password: String,
        val client: ApiClient,
    )

    public companion object {
        /** A session that sends no credentials, for a server in `auth.mode=none`. */
        @JvmStatic
        public fun anonymous(): AuthenticationManager = AuthenticationManager(null)
    }
}
