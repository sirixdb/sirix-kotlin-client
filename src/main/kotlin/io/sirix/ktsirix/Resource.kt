package io.sirix.ktsirix

import com.fasterxml.jackson.databind.JsonNode
import io.sirix.ktsirix.util.DefaultObjectMapper
import java.time.Instant

/**
 * One resource — a versioned JSON or XML document — inside a [Database].
 *
 * Node keys are `int64` on the wire, so they are `Long` here (KC-TYP-01).
 */
public class Resource(
    public val dbName: String,
    public val dbType: DbType,
    public val resourceName: String,
    private val client: ApiClient,
    private val authManager: AuthenticationManager,
) {
    private val mapper = DefaultObjectMapper.instance

    private fun token(): String? = authManager.getAccessToken()

    // ----------------------------------------------------------- create ---

    /**
     * `PUT /{database}/{resource}` — stores [data] as revision 1 (KC-RES-01).
     *
     * An existing resource of the same name is removed and re-created, so its
     * revision history is discarded.
     *
     * @param hashType node-hash kind. Left unset, the server's default
     *   [HashType.NONE] applies, and the resource then serves no `ETag` and
     *   enforces no `If-Match` precondition. [HashType.ROLLING] is what turns
     *   optimistic concurrency on.
     */
    public fun create(
        data: String,
        hashType: HashType? = null,
        useDeweyIDs: Boolean? = null,
        commitMessage: String? = null,
        commitTimestamp: Instant? = null,
    ): String? =
        client.createResource(
            dbName,
            dbType,
            resourceName,
            data,
            CreateOptions(hashType, useDeweyIDs, commitMessage, commitTimestamp),
            token(),
        )

    // ------------------------------------------------------------- read ---

    /**
     * `GET /{database}/{resource}` — the serialized resource, as the raw
     * response body (KC-RES-04).
     *
     * Revision selection is mutually exclusive: give [revision] for one
     * revision, or [revisionRange] for a range (KC-RES-10).
     *
     * @param nextTopLevelNodes page size for the paginated top-level-record
     *   serialization.
     * @param startNodeKey pagination cursor: continue after this node key. This
     *   is the `startNodeKey` parameter; the pre-1.0 `lastTopLevelNodeKey` is
     *   rejected with 400 by a current server (KC-RES-05).
     */
    public fun read(
        nodeId: Long? = null,
        revision: Revision? = null,
        revisionRange: Pair<Revision, Revision>? = null,
        maxLevel: Long? = null,
        maxChildren: Long? = null,
        numberOfNodes: Long? = null,
        nextTopLevelNodes: Int? = null,
        startNodeKey: Long? = null,
        metadataType: MetadataType? = null,
        prettyPrint: Boolean? = null,
    ): String? =
        client.readResource(
            dbName,
            dbType,
            resourceName,
            ReadOptions(
                nodeId = nodeId,
                revision = revision,
                revisionRange = revisionRange,
                maxLevel = maxLevel,
                maxChildren = maxChildren,
                numberOfNodes = numberOfNodes,
                nextTopLevelNodes = nextTopLevelNodes,
                startNodeKey = startNodeKey,
                metadataType = metadataType,
                prettyPrint = prettyPrint,
            ),
            token(),
        )

    /** The same read as [read], parsed into a Jackson tree. */
    public fun readTree(
        nodeId: Long? = null,
        revision: Revision? = null,
        maxLevel: Long? = null,
        maxChildren: Long? = null,
    ): JsonNode {
        val body =
            read(nodeId = nodeId, revision = revision, maxLevel = maxLevel, maxChildren = maxChildren)
                ?: throw SirixResponseDecodingException("The SirixDB read of '$dbName/$resourceName' returned an empty body", null, null)
        return mapper.readTree(body)
    }

    /**
     * One page of top-level records (KC-RES-11).
     *
     * The first page comes back as a bare array and later pages as
     * `{"value":[…]}`; both are returned here as the list of records, so a
     * caller can page without reshaping. Pass the last record's node key as
     * [startNodeKey] to get the next page.
     */
    public fun readRecords(
        nextTopLevelNodes: Int,
        startNodeKey: Long? = null,
        revision: Revision? = null,
        metadataType: MetadataType? = null,
    ): List<JsonNode> {
        val body =
            read(
                revision = revision,
                nextTopLevelNodes = nextTopLevelNodes,
                startNodeKey = startNodeKey,
                metadataType = metadataType,
            ) ?: return emptyList()
        val tree = mapper.readTree(body)
        val records = if (tree.isObject && tree.has("value")) tree.get("value") else tree
        return if (records.isArray) records.toList() else listOf(records)
    }

    /**
     * One page of top-level records together with the cursor for the next page
     * (KC-RES-11).
     *
     * The cursor the server wants is the node key of the last record on the
     * page, and a plain record carries no node key — so paging means asking for
     * the keys as well, which is what this does. [RecordPage.nextStartNodeKey]
     * is `null` on the last page, which is the loop's termination condition:
     *
     * ```kotlin
     * var cursor: Long? = null
     * do {
     *     val page = resource.readRecordPage(nextTopLevelNodes = 100, startNodeKey = cursor)
     *     page.records.forEach { handle(it.value) }
     *     cursor = page.nextStartNodeKey
     * } while (cursor != null)
     * ```
     */
    public fun readRecordPage(
        nextTopLevelNodes: Int,
        startNodeKey: Long? = null,
        revision: Revision? = null,
    ): RecordPage {
        require(nextTopLevelNodes > 0) { "nextTopLevelNodes must be positive, not $nextTopLevelNodes" }
        val records =
            readRecords(
                nextTopLevelNodes = nextTopLevelNodes,
                startNodeKey = startNodeKey,
                revision = revision,
                metadataType = MetadataType.ALL,
            ).map { mapper.treeToValue(it, MetadataNode::class.java) }

        // A short page is the last one. A full page may or may not be, and the
        // server says nothing either way, so the next call decides: it comes
        // back empty and the loop ends one request later.
        val cursor = if (records.size < nextTopLevelNodes) null else records.last().metadata.nodeKey
        return RecordPage(records, cursor)
    }

    /** A read with [MetadataType.ALL], decoded into the metadata-wrapped node tree. */
    public fun readMetadata(
        nodeId: Long? = null,
        revision: Revision? = null,
        maxLevel: Long? = null,
        metadataType: MetadataType = MetadataType.ALL,
    ): MetadataNode {
        val body =
            read(nodeId = nodeId, revision = revision, maxLevel = maxLevel, metadataType = metadataType)
                ?: throw SirixResponseDecodingException("The SirixDB read of '$dbName/$resourceName' returned an empty body", null, null)
        return mapper.readValue(body, MetadataNode::class.java)
    }

    /** A multi-revision read, decoded from the `{"sirix":[…]}` envelope (KC-RES-10). */
    public fun readRevisions(
        from: Revision,
        to: Revision,
    ): List<RevisionData> {
        val firstRevision = resolveRevision(from)
        val lastRevision = if (from == to) firstRevision else resolveRevision(to)
        require(firstRevision >= 1 && lastRevision >= firstRevision) { "Expected 1 <= first revision <= last revision" }
        val body =
            read(revisionRange = Revision.of(firstRevision) to Revision.of(lastRevision))
                ?: throw SirixResponseDecodingException("The SirixDB read of '$dbName/$resourceName' returned an empty body", null, null)
        return if (firstRevision == lastRevision) {
            listOf(RevisionData(firstRevision, revision = mapper.readTree(body)))
        } else {
            mapper.readValue(body, MultiRevisionEnvelope::class.java).revisions
        }
    }

    private fun resolveRevision(revision: Revision): Int {
        require((revision.revisionNumber != null) != (revision.revisionTimestamp != null)) {
            "A revision selector must contain exactly one number or timestamp"
        }
        revision.revisionNumber?.let { return it }
        val body =
            query("sdb:revision(${'$'}${'$'})", revision = revision)
                ?: throw SirixResponseDecodingException("The SirixDB revision query returned an empty body", null, null)
        return mapper.readValue(body, QueryResult::class.java).rest.single().intValue()
    }

    /**
     * `GET /{database}/{resource}?query=…` — a query with this resource as the
     * context item (KC-RES-12).
     */
    public fun query(
        query: String,
        startResultSeqIndex: Long? = null,
        endResultSeqIndex: Long? = null,
        revision: Revision? = null,
        nodeId: Long? = null,
    ): String? =
        client.readResource(
            dbName,
            dbType,
            resourceName,
            ReadOptions(
                nodeId = nodeId,
                revision = revision,
                query = query,
                startResultSeqIndex = startResultSeqIndex,
                endResultSeqIndex = endResultSeqIndex,
            ),
            token(),
        )

    /** `HEAD /{database}/{resource}` — whether the resource exists (KC-RES-02). */
    public fun exists(): Boolean = client.resourceExists(dbName, dbType, resourceName, token())

    /**
     * `HEAD /{database}/{resource}` — the target node's hash, as the `Long` an
     * `If-Match` precondition takes (KC-RES-02, KC-RES-03).
     *
     * Returns `null` when the resource stores no hashes, which is not the same
     * as the resource being absent: that is a [SirixNotFoundException].
     *
     * The value may be negative. It is the decimal form of the hash that
     * [MetadataNode] reports as unsigned hex; convert between them with
     * [NodeHash] rather than passing the hex form as a precondition
     * (KC-TYP-03).
     */
    public fun nodeHash(
        nodeId: Long? = null,
        revision: Revision? = null,
    ): Long? = client.nodeHash(dbName, dbType, resourceName, nodeId, revision, token())

    // ----------------------------------------------------------- modify ---

    /**
     * `POST /{database}/{resource}` — inserts [data] relative to the node
     * [nodeId] addresses, or to the document root's first child when it is
     * omitted (KC-RES-07).
     *
     * @param insert required by the server for a JSON update.
     *   [InsertPosition.REPLACE] exists only on the XML pipeline; replacing a
     *   JSON value is a JSONiq `replace json value of …` query via
     *   [Sirix.query].
     * @param ifMatch the target node's current hash. Left unset, it is fetched
     *   with one `HEAD` first, so an update to a hash-storing resource carries
     *   its precondition without the caller tracking it (KC-RES-08).
     */
    public fun update(
        nodeId: Long?,
        data: String,
        insert: InsertPosition,
        ifMatch: Long? = null,
        commitMessage: String? = null,
        commitTimestamp: Instant? = null,
    ): String? {
        require(dbType != DbType.JSON || insert.supportedForJson) {
            "The JSON pipeline has no '${insert.wireValue}' insertion mode; " +
                "replace a JSON value with a JSONiq 'replace json value of …' query instead"
        }
        val precondition = ifMatch ?: nodeHash(nodeId)
        return client.updateResource(
            dbName,
            dbType,
            resourceName,
            nodeId,
            data,
            insert,
            precondition,
            UpdateOptions(commitMessage, commitTimestamp),
            token(),
        )
    }

    /**
     * `DELETE /{database}/{resource}` — removes the whole resource, or the
     * [nodeId] subtree (KC-RES-09).
     *
     * A subtree delete is subject to the same `If-Match` precondition as an
     * update, and fetches it when [ifMatch] is unset. Removing the whole
     * resource takes no precondition.
     */
    public fun delete(
        nodeId: Long? = null,
        ifMatch: Long? = null,
    ) {
        val precondition = if (nodeId == null) null else ifMatch ?: nodeHash(nodeId)
        client.deleteResource(dbName, dbType, resourceName, nodeId, precondition, token())
    }

    // ------------------------------------------------------- versioning ---

    public fun revert(
        targetRevision: Int,
        expectedHead: Int? = null,
        message: String? = null,
    ): RevertResult = client.revert(dbName, resourceName, targetRevision, expectedHead, message, token())

    /**
     * `GET /{database}/{resource}/history` — newest revision first (KC-HIS-01).
     *
     * Pagination is either [revisions] or [startRevision] together with
     * [endRevision] (KC-HIS-03).
     */
    public fun history(
        revisions: Int? = null,
        startRevision: Int? = null,
        endRevision: Int? = null,
    ): List<Commit> = client.history(dbName, resourceName, HistoryOptions(revisions, startRevision, endRevision), token())

    /**
     * `GET /{database}/{resource}/diff` — the update operations turning
     * [firstRevision] into [secondRevision] (KC-DIF-01).
     *
     * Both revisions are **integers** and must satisfy
     * `1 ≤ firstRevision < secondRevision`; the endpoint has no timestamp form.
     * Resolve a timestamp to a revision number with [history] first.
     *
     * @param includeData embed the serialized subtree of `jsonFragment`
     *   inserts and replaces.
     */
    public fun diff(
        firstRevision: Int,
        secondRevision: Int,
        startNodeKey: Long? = null,
        maxDepth: Long? = null,
        includeData: Boolean? = null,
    ): Diff =
        client.diff(
            dbName,
            resourceName,
            firstRevision,
            secondRevision,
            DiffOptions(startNodeKey, maxDepth, includeData),
            token(),
        )

    /**
     * `GET /{database}/{resource}/pathSummary` — the distinct paths in the
     * resource (KC-PS-01).
     *
     * EXPERIMENTAL on the server; a resource built without a path summary
     * answers with an empty list.
     */
    public fun pathSummary(revision: Int? = null): List<PathSummaryEntry> =
        client.pathSummary(dbName, resourceName, revision, token())
}
