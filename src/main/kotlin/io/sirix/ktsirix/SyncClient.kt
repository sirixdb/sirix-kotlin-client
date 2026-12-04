package io.sirix.ktsirix

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.type.TypeReference
import io.sirix.ktsirix.util.DefaultObjectMapper
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.net.ProtocolException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The blocking [ApiClient], built on OkHttp.
 *
 * It owns the wire details the contract suite pins down: which HTTP method and
 * path an operation uses, which query parameter names carry its arguments,
 * which headers it needs, and how a failure is turned into an exception.
 *
 * @param host base URL of the server, e.g. `http://localhost:9443`.
 * @param httpClient the OkHttp client to use; supply your own to configure
 *   timeouts, TLS, proxies or interceptors.
 */
public class SyncClient(
    host: String,
    private val httpClient: OkHttpClient = OkHttpClient(),
) : ApiClient {
    private val base: HttpUrl = normalize(host)
    private val mapper = DefaultObjectMapper.instance

    // ------------------------------------------------------------- auth ---

    override fun authenticate(
        username: String,
        password: String,
    ): TokenResponse =
        // `grant_type` is not part of the documented TokenRequest: the server
        // builds the OAuth2 credentials from the configured flow itself.
        postToken(mapOf("username" to username, "password" to password))

    override fun refreshToken(refreshToken: String): TokenResponse = postToken(mapOf("refresh_token" to refreshToken))

    private fun postToken(body: Map<String, String>): TokenResponse {
        val request =
            Request
                .Builder()
                .url(base.newBuilder().addPathSegment(TOKEN_ENDPOINT).build())
                .post(jsonBody(body))
                .header(ACCEPT, JSON_MEDIA_TYPE)
                .build()
        return decode(execute(request, "authentication"), "authentication", jacksonType())
    }

    override fun logout(payload: Map<String, Any?>) {
        val request =
            Request
                .Builder()
                .url(base.newBuilder().addPathSegment(LOGOUT_ENDPOINT).build())
                .post(jsonBody(payload))
                .build()
        execute(request, "logout")
    }

    // ---------------------------------------------------- observability ---

    override fun health(): String = requireBody(get(base.newBuilder().addPathSegment("health").build(), null), "health check")

    override fun metrics(): String = requireBody(get(base.newBuilder().addPathSegment("metrics").build(), null), "metrics read")

    override fun openApiSpecification(): String =
        requireBody(get(base.newBuilder().addPathSegment("openapi.yaml").build(), null), "specification read")

    // ----------------------------------------------------------- server ---

    override fun listDatabases(
        withResources: Boolean,
        accessToken: String?,
    ): List<DatabaseInfo> {
        val url =
            base
                .newBuilder()
                .apply { if (withResources) addQueryParameter("withResources", "true") }
                .build()
        val body = get(url, accessToken, accept = JSON_MEDIA_TYPE)
        return decode<DatabaseList>(body, "database listing", jacksonType()).databases
    }

    override fun executeQuery(
        request: QueryRequest,
        accessToken: String?,
    ): String? {
        val httpRequest =
            Request
                .Builder()
                .url(base)
                .post(jsonBody(request))
                .header(ACCEPT, JSON_MEDIA_TYPE)
                .authorize(accessToken)
                .build()
        return execute(httpRequest, "query")
    }

    override fun deleteAllDatabases(accessToken: String?) {
        val request =
            Request
                .Builder()
                .url(base)
                .delete()
                .authorize(accessToken)
                .build()
        execute(request, "deletion of all databases")
    }

    // --------------------------------------------------------- database ---

    override fun createDatabase(
        name: String,
        type: DbType,
        accessToken: String?,
    ) {
        // The body is ignored by the server but must exist: OkHttp refuses a
        // PUT without one, which is why `method("PUT", null)` never reached the
        // network at all.
        val request =
            Request
                .Builder()
                .url(databaseUrl(name))
                .put(EMPTY_BODY.toRequestBody(type.mediaType.toMediaType()))
                .authorize(accessToken)
                .build()
        execute(request, "creation of database '$name'")
    }

    override fun listResources(
        name: String,
        accessToken: String?,
    ): List<String> {
        val body = get(databaseUrl(name), accessToken, accept = JSON_MEDIA_TYPE)
        return decode<ResourceList>(body, "resource listing of '$name'", jacksonType()).resources
    }

    override fun deleteDatabase(
        name: String,
        accessToken: String?,
    ) {
        val request =
            Request
                .Builder()
                .url(databaseUrl(name))
                .delete()
                .authorize(accessToken)
                .build()
        execute(request, "deletion of database '$name'")
    }

    override fun createResources(
        dbName: String,
        dbType: DbType,
        parts: Map<String, String>,
        options: CreateOptions,
        accessToken: String?,
    ) {
        require(parts.isNotEmpty()) { "At least one resource is required" }
        val multipart =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .apply {
                    parts.forEach { (name, content) ->
                        addFormDataPart(name, name, content.toRequestBody(dbType.mediaType.toMediaType()))
                    }
                }.build()
        val request =
            Request
                .Builder()
                .url(databaseUrl(dbName).withParameters(options.toQueryParameters()))
                .post(multipart)
                .authorize(accessToken)
                .build()
        execute(request, "bulk creation of resources in '$dbName'")
    }

    // --------------------------------------------------------- resource ---

    override fun createResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        data: String,
        options: CreateOptions,
        accessToken: String?,
    ): String? {
        val request =
            Request
                .Builder()
                .url(resourceUrl(dbName, resourceName).withParameters(options.toQueryParameters()))
                .put(data.toRequestBody(dbType.mediaType.toMediaType()))
                .authorize(accessToken)
                .build()
        return execute(request, "creation of resource '$dbName/$resourceName'")
    }

    override fun resourceExists(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        accessToken: String?,
    ): Boolean {
        val request = headRequest(dbName, dbType, resourceName, nodeId = null, revision = null, accessToken = accessToken)
        return httpClient.newCall(request).execute().use { it.isSuccessful }
    }

    override fun nodeHash(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        revision: Revision?,
        accessToken: String?,
    ): Long? {
        val request = headRequest(dbName, dbType, resourceName, nodeId, revision, accessToken)
        return httpClient.newCall(request).execute().use { response ->
            failIfUnsuccessful(response, "hash read of '$dbName/$resourceName'")
            // A resource stored with hashType=NONE serves no ETag. That is "no
            // hash", which is not the same as "not found" (404) and must not be
            // reported as one.
            response
                .header(ETAG)
                ?.trim()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotEmpty() }
                ?.toLongOrNull()
        }
    }

    private fun headRequest(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        revision: Revision?,
        accessToken: String?,
    ): Request {
        val parameters =
            buildMap {
                nodeId?.let { put("nodeId", it.toString()) }
                revision?.revisionNumber?.let { put("revision", it.toString()) }
                revision?.revisionTimestamp?.let { put("revision-timestamp", it.toString()) }
            }
        return Request
            .Builder()
            .url(resourceUrl(dbName, resourceName).withParameters(parameters))
            .head()
            // The HEAD routes are registered per `produces(…)`, so a request
            // without an Accept header matches no route.
            .header(ACCEPT, dbType.mediaType)
            .authorize(accessToken)
            .build()
    }

    override fun readResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        options: ReadOptions,
        accessToken: String?,
    ): String? {
        val request =
            Request
                .Builder()
                .url(resourceUrl(dbName, resourceName).withParameters(options.toQueryParameters()))
                .header(ACCEPT, dbType.mediaType)
                .authorize(accessToken)
                .build()
        val transport =
            if (options.query == null) {
                httpClient
            } else {
                val sent = AtomicBoolean()
                httpClient
                    .newBuilder()
                    .addNetworkInterceptor { chain ->
                        if (sent.getAndSet(true)) throw ProtocolException("Refusing to replay a resource query")
                        chain.proceed(chain.request())
                    }.build()
            }
        return execute(request, "read of '$dbName/$resourceName'", transport)
    }

    override fun updateResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        data: String,
        insert: InsertPosition?,
        ifMatch: Long?,
        options: UpdateOptions,
        accessToken: String?,
    ): String? {
        val parameters =
            buildMap {
                nodeId?.let { put("nodeId", it.toString()) }
                insert?.let { put("insert", it.wireValue) }
                putAll(options.toQueryParameters())
            }
        val headers =
            Headers
                .Builder()
                .add(CONTENT_TYPE, dbType.mediaType)
                .apply {
                    // "If-Match" is the standard precondition header; a request
                    // "ETag" header is only accepted as a legacy form.
                    ifMatch?.let { add(IF_MATCH, it.toString()) }
                    accessToken?.let { add(AUTHORIZATION, "$BEARER $it") }
                }.build()
        val request =
            Request
                .Builder()
                .url(resourceUrl(dbName, resourceName).withParameters(parameters))
                .post(data.toRequestBody(dbType.mediaType.toMediaType()))
                .headers(headers)
                .build()
        return execute(request, "update of '$dbName/$resourceName'")
    }

    override fun deleteResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        ifMatch: Long?,
        accessToken: String?,
    ) {
        val parameters = nodeId?.let { mapOf("nodeId" to it.toString()) } ?: emptyMap()
        val headers =
            Headers
                .Builder()
                .add(CONTENT_TYPE, dbType.mediaType)
                .apply {
                    ifMatch?.let { add(IF_MATCH, it.toString()) }
                    accessToken?.let { add(AUTHORIZATION, "$BEARER $it") }
                }.build()
        val request =
            Request
                .Builder()
                .url(resourceUrl(dbName, resourceName).withParameters(parameters))
                .delete()
                .headers(headers)
                .build()
        execute(request, "deletion of '$dbName/$resourceName'")
    }

    // ------------------------------------------------------- versioning ---

    override fun revert(
        dbName: String,
        resourceName: String,
        targetRevision: Int,
        expectedHead: Int?,
        message: String?,
        accessToken: String?,
    ): RevertResult {
        require(targetRevision >= 1) { "targetRevision must be at least 1, was $targetRevision" }
        require(expectedHead == null || expectedHead >= 1) { "expectedHead must be at least 1, was $expectedHead" }
        val body =
            buildMap {
                put("targetRevision", targetRevision)
                expectedHead?.let { put("expectedHead", it) }
                message?.let { put("message", it) }
            }
        val request =
            Request
                .Builder()
                .url(resourceUrl(dbName, resourceName).newBuilder().addPathSegment("revert").build())
                .post(jsonBody(body))
                .header(ACCEPT, JSON_MEDIA_TYPE)
                .authorize(accessToken)
                .build()
        return decode(execute(request, "revert of '$dbName/$resourceName'"), "revert of '$dbName/$resourceName'", jacksonType())
    }

    override fun history(
        dbName: String,
        resourceName: String,
        options: HistoryOptions,
        accessToken: String?,
    ): List<Commit> {
        val body = getJsonSubroute(dbName, resourceName, "history", options.toQueryParameters(), accessToken)
        return decode<History>(body, "history of '$dbName/$resourceName'", jacksonType()).history
    }

    override fun diff(
        dbName: String,
        resourceName: String,
        firstRevision: Int,
        secondRevision: Int,
        options: DiffOptions,
        accessToken: String?,
    ): Diff {
        require(firstRevision >= 1) { "first-revision must be at least 1, was $firstRevision" }
        require(secondRevision > firstRevision) {
            "second-revision must be greater than first-revision, was $secondRevision after $firstRevision"
        }
        val parameters =
            buildMap {
                put("first-revision", firstRevision.toString())
                put("second-revision", secondRevision.toString())
                putAll(options.toQueryParameters())
            }
        val body = getJsonSubroute(dbName, resourceName, "diff", parameters, accessToken)
        return decode(body, "diff of '$dbName/$resourceName'", jacksonType())
    }

    override fun pathSummary(
        dbName: String,
        resourceName: String,
        revision: Int?,
        accessToken: String?,
    ): List<PathSummaryEntry> {
        val parameters = revision?.let { mapOf("revision" to it.toString()) } ?: emptyMap()
        val body = getJsonSubroute(dbName, resourceName, "pathSummary", parameters, accessToken)
        return decode<PathSummary>(body, "path summary of '$dbName/$resourceName'", jacksonType()).pathSummary
    }

    /**
     * The `history`, `diff` and `pathSummary` routes are registered with
     * `produces("application/json")` only, so they are requested with that
     * `Accept` header whatever the database type — an XML `Accept` matches no
     * route and answers 404.
     */
    private fun getJsonSubroute(
        dbName: String,
        resourceName: String,
        subroute: String,
        parameters: Map<String, String>,
        accessToken: String?,
    ): String? {
        val url =
            resourceUrl(dbName, resourceName)
                .newBuilder()
                .addPathSegment(subroute)
                .build()
                .withParameters(parameters)
        return get(url, accessToken, accept = JSON_MEDIA_TYPE)
    }

    // ----------------------------------------------------------- plumbing ---

    private fun databaseUrl(name: String): HttpUrl = base.newBuilder().addPathSegment(name).build()

    private fun resourceUrl(
        dbName: String,
        resourceName: String,
    ): HttpUrl =
        base
            .newBuilder()
            .addPathSegment(dbName)
            .addPathSegment(resourceName)
            .build()

    private fun HttpUrl.withParameters(parameters: Map<String, String>): HttpUrl =
        if (parameters.isEmpty()) {
            this
        } else {
            newBuilder().apply { parameters.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        }

    private fun get(
        url: HttpUrl,
        accessToken: String?,
        accept: String? = null,
    ): String? {
        val request =
            Request
                .Builder()
                .url(url)
                .apply { accept?.let { header(ACCEPT, it) } }
                .authorize(accessToken)
                .build()
        return execute(request, "read of ${url.encodedPath}")
    }

    private fun Request.Builder.authorize(accessToken: String?): Request.Builder =
        apply { accessToken?.let { header(AUTHORIZATION, "$BEARER $it") } }

    private fun jsonBody(value: Any): RequestBody = mapper.writeValueAsString(value).toRequestBody(JSON_CONTENT_TYPE)

    private fun RequestBody.oneShot(): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType? = this@oneShot.contentType()

            override fun contentLength(): Long = this@oneShot.contentLength()

            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                this@oneShot.writeTo(sink)
            }
        }

    private fun execute(
        request: Request,
        operation: String,
        transport: OkHttpClient = httpClient,
    ): String? {
        val outbound =
            request.body?.let { request.newBuilder().method(request.method, it.oneShot()).build() } ?: request
        return transport.newCall(outbound).execute().use { response ->
            val body = response.body.string()
            failIfUnsuccessful(response, operation, body)
            body.takeIf { it.isNotEmpty() }
        }
    }

    private fun failIfUnsuccessful(
        response: Response,
        operation: String,
        body: String? = null,
    ) {
        if (response.isSuccessful) {
            return
        }
        throw SirixHttpClientException.of(operation, response.code, body, serverMessage(body))
    }

    /** Reads the `message` out of the `{"statusCode","message"}` envelope, when there is one. */
    private fun serverMessage(body: String?): String? {
        if (body.isNullOrBlank()) {
            return null
        }
        return try {
            mapper
                .readTree(body)
                ?.get("message")
                ?.takeIf { it.isTextual }
                ?.asText()
        } catch (_: JacksonException) {
            null
        }
    }

    private fun requireBody(
        body: String?,
        operation: String,
    ): String = body ?: throw SirixResponseDecodingException("The SirixDB $operation returned an empty body", null, null)

    private fun <T> decode(
        body: String?,
        operation: String,
        type: TypeReference<T>,
    ): T {
        val payload = requireBody(body, operation)
        return try {
            mapper.readValue(payload, type)
        } catch (e: JacksonException) {
            throw SirixResponseDecodingException("The SirixDB $operation returned an unexpected response shape", payload, e)
        }
    }

    private inline fun <reified T> jacksonType(): TypeReference<T> = object : TypeReference<T>() {}

    private companion object {
        const val TOKEN_ENDPOINT = "token"
        const val LOGOUT_ENDPOINT = "logout"
        const val JSON_MEDIA_TYPE = "application/json"
        const val AUTHORIZATION = "Authorization"
        const val ACCEPT = "Accept"
        const val CONTENT_TYPE = "Content-Type"
        const val IF_MATCH = "If-Match"
        const val ETAG = "ETag"
        const val BEARER = "Bearer"
        const val EMPTY_BODY = ""
        val JSON_CONTENT_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Accepts a host with or without a trailing slash, so `base` can always
         * append path segments without producing `//` or dropping one.
         */
        fun normalize(host: String): HttpUrl {
            val trimmed = host.trim().removeSuffix("/")
            require(trimmed.isNotEmpty()) { "The SirixDB host must not be empty" }
            return "$trimmed/".toHttpUrl()
        }
    }
}
