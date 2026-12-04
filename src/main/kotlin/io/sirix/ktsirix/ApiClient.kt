package io.sirix.ktsirix

/**
 * The SirixDB REST API, one method per documented operation.
 *
 * Each method states the endpoint it calls and the requirement IDs from
 * `docs/CONTRACT.md` it has to satisfy. `accessToken` is nullable throughout:
 * a server started with `auth.mode=none` wants **no** `Authorization` header at
 * all, and sending an invented one is not equivalent (KC-AUTH-06).
 */
public interface ApiClient {
    // ------------------------------------------------------------- auth ---

    /** `POST /token` with username and password (KC-AUTH-01, KC-AUTH-02). */
    public fun authenticate(
        username: String,
        password: String,
    ): TokenResponse

    /** `POST /token` with `{"refresh_token": …}` (KC-AUTH-04). */
    public fun refreshToken(refreshToken: String): TokenResponse

    /** `POST /logout` with the body built by `TokenResponse.logoutPayload()` (KC-AUTH-08). */
    public fun logout(payload: Map<String, Any?>)

    // ---------------------------------------------------- observability ---

    /** `GET /health`, unauthenticated (KC-SRV-06). */
    public fun health(): String

    /** `GET /metrics` in Prometheus text format, unauthenticated (KC-SRV-06). */
    public fun metrics(): String

    /** `GET /openapi.yaml`, unauthenticated (KC-SRV-06). */
    public fun openApiSpecification(): String

    // ----------------------------------------------------------- server ---

    /** `GET /`, optionally with each database's resource names (KC-SRV-01, KC-SRV-02). */
    public fun listDatabases(
        withResources: Boolean,
        accessToken: String?,
    ): List<DatabaseInfo>

    /** `POST /` — a store-wide query; returns the raw response body (KC-SRV-03). */
    public fun executeQuery(
        request: QueryRequest,
        accessToken: String?,
    ): String?

    /** `DELETE /` — every database (KC-SRV-05). */
    public fun deleteAllDatabases(accessToken: String?)

    // --------------------------------------------------------- database ---

    /** `PUT /{database}` (KC-DB-01). */
    public fun createDatabase(
        name: String,
        type: DbType,
        accessToken: String?,
    )

    /** `GET /{database}` — the resource names of one database (KC-DB-02). */
    public fun listResources(
        name: String,
        accessToken: String?,
    ): List<String>

    /** `DELETE /{database}` (KC-DB-03). */
    public fun deleteDatabase(
        name: String,
        accessToken: String?,
    )

    /**
     * `POST /{database}` — bulk create from a multipart upload, one resource per
     * entry of [parts], named after its key (KC-DB-04).
     */
    public fun createResources(
        dbName: String,
        dbType: DbType,
        parts: Map<String, String>,
        options: CreateOptions,
        accessToken: String?,
    )

    // --------------------------------------------------------- resource ---

    /** `PUT /{database}/{resource}` (KC-RES-01). */
    public fun createResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        data: String,
        options: CreateOptions,
        accessToken: String?,
    ): String?

    /** `HEAD /{database}/{resource}` — whether the resource exists (KC-RES-02). */
    public fun resourceExists(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        accessToken: String?,
    ): Boolean

    /**
     * `HEAD /{database}/{resource}` — the target node's hash from the `ETag`
     * header, or `null` when the resource stores no hashes (KC-RES-02,
     * KC-RES-03).
     */
    public fun nodeHash(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        revision: Revision?,
        accessToken: String?,
    ): Long?

    /** `GET /{database}/{resource}` — the raw response body (KC-RES-04). */
    public fun readResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        options: ReadOptions,
        accessToken: String?,
    ): String?

    /** `POST /{database}/{resource}` — an insert relative to a node (KC-RES-07, KC-RES-08). */
    public fun updateResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        data: String,
        insert: InsertPosition?,
        ifMatch: Long?,
        options: UpdateOptions,
        accessToken: String?,
    ): String?

    /** `DELETE /{database}/{resource}` — the resource, or the [nodeId] subtree (KC-RES-09). */
    public fun deleteResource(
        dbName: String,
        dbType: DbType,
        resourceName: String,
        nodeId: Long?,
        ifMatch: Long?,
        accessToken: String?,
    )

    // ------------------------------------------------------- versioning ---

    public fun revert(
        dbName: String,
        resourceName: String,
        targetRevision: Int,
        expectedHead: Int?,
        message: String?,
        accessToken: String?,
    ): RevertResult

    /** `GET /{database}/{resource}/history` (KC-HIS-01, KC-HIS-03). */
    public fun history(
        dbName: String,
        resourceName: String,
        options: HistoryOptions,
        accessToken: String?,
    ): List<Commit>

    /** `GET /{database}/{resource}/diff` (KC-DIF-01, KC-DIF-02, KC-DIF-03). */
    public fun diff(
        dbName: String,
        resourceName: String,
        firstRevision: Int,
        secondRevision: Int,
        options: DiffOptions,
        accessToken: String?,
    ): Diff

    /** `GET /{database}/{resource}/pathSummary` (KC-PS-01). */
    public fun pathSummary(
        dbName: String,
        resourceName: String,
        revision: Int?,
        accessToken: String?,
    ): List<PathSummaryEntry>
}
