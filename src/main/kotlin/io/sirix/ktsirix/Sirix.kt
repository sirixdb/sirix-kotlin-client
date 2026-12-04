package io.sirix.ktsirix

import com.fasterxml.jackson.databind.JsonNode
import io.sirix.ktsirix.util.DefaultObjectMapper
import okhttp3.OkHttpClient

/**
 * Entry point: one SirixDB server.
 *
 * ```kotlin
 * val sirix = Sirix.connect("http://localhost:9443", "admin", "admin")
 * val resource = sirix.database("mydb", DbType.JSON).getResource("myresource")
 * ```
 *
 * For a development server started with `auth.mode=none`, use
 * [connectAnonymously] — that mode wants no `Authorization` header at all.
 */
public class Sirix(
    private val client: ApiClient,
    private val authManager: AuthenticationManager,
) {
    private val mapper = DefaultObjectMapper.instance

    /** A handle on one database. Nothing is sent until an operation is called. */
    public fun database(
        name: String,
        type: DbType,
    ): Database = Database(name, type, client, authManager)

    /** `GET /` — the databases this caller may see (KC-SRV-01, KC-SRV-02). */
    public fun getInfo(withResources: Boolean = true): List<DatabaseInfo> =
        client.listDatabases(withResources, authManager.getAccessToken())

    /**
     * `POST /` — a store-wide JSONiq/XQuery query, returned as the raw response
     * body (KC-SRV-03).
     *
     * An updating query commits a new revision; pass [commitMessage] and
     * [commitTimestamp] to record them with it.
     */
    public fun query(
        query: String,
        startResultSeqIndex: Long? = null,
        endResultSeqIndex: Long? = null,
        commitMessage: String? = null,
        commitTimestamp: java.time.Instant? = null,
    ): String? =
        client.executeQuery(
            QueryRequest(
                query = query,
                startResultSeqIndex = startResultSeqIndex,
                endResultSeqIndex = endResultSeqIndex,
                commitMessage = commitMessage,
                commitTimestamp = commitTimestamp,
            ),
            authManager.getAccessToken(),
        )

    /** `POST /` — a query whose `{"rest":[…]}` result is decoded (KC-SRV-04). */
    public fun queryResult(
        query: String,
        startResultSeqIndex: Long? = null,
        endResultSeqIndex: Long? = null,
    ): List<JsonNode> {
        val body =
            query(query, startResultSeqIndex, endResultSeqIndex)
                ?: return emptyList()
        return mapper.readValue(body, QueryResult::class.java).rest
    }

    /**
     * `POST /` with `plan=true` — the result plus the compiled query plan
     * (EXPERIMENTAL; the plan's shape is an internal compiler structure, not a
     * stable contract).
     */
    public fun queryWithPlan(
        query: String,
        planStage: PlanStage = PlanStage.OPTIMIZED,
    ): QueryResultWithPlan {
        val body =
            client.executeQuery(
                QueryRequest(query = query, plan = true, planStage = planStage),
                authManager.getAccessToken(),
            ) ?: throw SirixResponseDecodingException("The SirixDB query returned an empty body", null, null)
        return mapper.readValue(body, QueryResultWithPlan::class.java)
    }

    /** `DELETE /` — removes **every** database on the server (KC-SRV-05). */
    public fun deleteAll() {
        client.deleteAllDatabases(authManager.getAccessToken())
    }

    /** `GET /health` — unauthenticated (KC-SRV-06). */
    public fun health(): String = client.health()

    /** `GET /metrics` in Prometheus text format — unauthenticated (KC-SRV-06). */
    public fun metrics(): String = client.metrics()

    /** `GET /openapi.yaml` — the server's own contract, unauthenticated (KC-SRV-06). */
    public fun openApiSpecification(): String = client.openApiSpecification()

    /** `POST /logout` — revokes the current token (KC-AUTH-08). */
    public fun logout() {
        authManager.logout()
    }

    public companion object {
        /** Connects with Keycloak credentials. */
        @JvmStatic
        @JvmOverloads
        public fun connect(
            host: String,
            username: String,
            password: String,
            httpClient: OkHttpClient = OkHttpClient(),
        ): Sirix {
            val client = SyncClient(host, httpClient)
            return Sirix(client, AuthenticationManager(username, password, client))
        }

        /** Connects without credentials, for a server started with `auth.mode=none`. */
        @JvmStatic
        @JvmOverloads
        public fun connectAnonymously(
            host: String,
            httpClient: OkHttpClient = OkHttpClient(),
        ): Sirix = Sirix(SyncClient(host, httpClient), AuthenticationManager.anonymous())
    }
}
