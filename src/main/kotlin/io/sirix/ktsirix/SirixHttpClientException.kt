package io.sirix.ktsirix

import java.io.IOException

/**
 * A failed SirixDB call.
 *
 * SirixDB answers every failure with `{"statusCode": <int>, "message":
 * "<reason>"}` (KC-ERR-01), so the status, the server's own message and the raw
 * body are carried as fields instead of being folded into one string a caller
 * would have to parse back out. Some 404s arrive with an empty body
 * (KC-ERR-03), so [serverMessage] is optional.
 */
public open class SirixHttpClientException internal constructor(
    message: String,
    /** The HTTP status, or `null` when the call failed before a response arrived. */
    public val statusCode: Int? = null,
    /** The `message` field of the server's error envelope, when it sent one. */
    public val serverMessage: String? = null,
    /** The response body as received, for diagnostics. */
    public val responseBody: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause) {
    public companion object {
        /**
         * Builds the exception matching [statusCode], so callers can branch on a
         * type instead of matching on message text (KC-ERR-02).
         */
        internal fun of(
            operation: String,
            statusCode: Int,
            body: String?,
            serverMessage: String?,
        ): SirixHttpClientException {
            val detail = serverMessage ?: body?.takeIf { it.isNotBlank() } ?: "no response body"
            val message = "The SirixDB $operation failed with status $statusCode: $detail"
            return when (statusCode) {
                BAD_REQUEST -> SirixBadRequestException(message, statusCode, serverMessage, body)
                UNAUTHORIZED -> SirixUnauthorizedException(message, statusCode, serverMessage, body)
                FORBIDDEN -> SirixForbiddenException(message, statusCode, serverMessage, body)
                NOT_FOUND -> SirixNotFoundException(message, statusCode, serverMessage, body)
                else ->
                    if (statusCode >= SERVER_ERROR) {
                        SirixServerException(message, statusCode, serverMessage, body)
                    } else {
                        SirixHttpClientException(message, statusCode, serverMessage, body)
                    }
            }
        }

        private const val BAD_REQUEST = 400
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val NOT_FOUND = 404
        private const val SERVER_ERROR = 500
    }
}

/**
 * 400 — a malformed parameter, an invalid query expression, or a failed
 * `If-Match` precondition. SirixDB reports a lost optimistic-concurrency race
 * as 400 rather than 412.
 */
public class SirixBadRequestException internal constructor(
    message: String,
    statusCode: Int,
    serverMessage: String?,
    responseBody: String?,
) : SirixHttpClientException(message, statusCode, serverMessage, responseBody)

/** 401 — the bearer token is missing, invalid or expired. */
public class SirixUnauthorizedException internal constructor(
    message: String,
    statusCode: Int,
    serverMessage: String?,
    responseBody: String?,
) : SirixHttpClientException(message, statusCode, serverMessage, responseBody)

/** 403 — authenticated, but without the realm or per-database role the operation needs. */
public class SirixForbiddenException internal constructor(
    message: String,
    statusCode: Int,
    serverMessage: String?,
    responseBody: String?,
) : SirixHttpClientException(message, statusCode, serverMessage, responseBody)

/** 404 — unknown database, resource or node. */
public class SirixNotFoundException internal constructor(
    message: String,
    statusCode: Int,
    serverMessage: String?,
    responseBody: String?,
) : SirixHttpClientException(message, statusCode, serverMessage, responseBody)

/** 5xx — the server failed and logged the detail rather than returning it. */
public class SirixServerException internal constructor(
    message: String,
    statusCode: Int,
    serverMessage: String?,
    responseBody: String?,
) : SirixHttpClientException(message, statusCode, serverMessage, responseBody)

/** The response arrived but could not be decoded into the documented shape. */
public class SirixResponseDecodingException internal constructor(
    message: String,
    responseBody: String?,
    cause: Throwable?,
) : SirixHttpClientException(message, responseBody = responseBody, cause = cause)
