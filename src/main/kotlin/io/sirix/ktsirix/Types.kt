package io.sirix.ktsirix

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import io.sirix.ktsirix.util.DefaultObjectMapper
import java.time.Instant

// ----------------------------------------------------------------- listings ---

/** One entry of `GET /` (KC-SRV-01). */
public data class DatabaseInfo(
    val name: String,
    val type: DbType,
    /** Present only when the listing was requested with `withResources=true` (KC-SRV-02). */
    val resources: List<String>? = null,
)

/** The `GET /` envelope. */
public data class DatabaseList(
    val databases: List<DatabaseInfo>,
)

/** The `GET /{database}` envelope (KC-DB-02). */
public data class ResourceList(
    val resources: List<String>,
)

// --------------------------------------------------------------- versioning ---

public data class RevertResult(
    val revision: Int,
    val previousHead: Int,
)

/**
 * One revision of a resource, as reported by `GET /{database}/{resource}/history`.
 *
 * The field is `revision`, not `revisionNumber` (KC-HIS-02).
 */
public data class Commit(
    val revision: Int,
    val revisionTimestamp: Instant,
    val author: String,
    val commitMessage: String,
)

/** The `history` envelope. */
public data class History(
    val history: List<Commit>,
)

/**
 * A revision selector: either a revision number or a point in time.
 *
 * Exactly one of the two is expected; the server rejects a request that gives
 * neither when one is required.
 */
public data class Revision(
    val revisionNumber: Int? = null,
    val revisionTimestamp: Instant? = null,
) {
    public companion object {
        public fun of(revisionNumber: Int): Revision = Revision(revisionNumber = revisionNumber)

        public fun at(revisionTimestamp: Instant): Revision = Revision(revisionTimestamp = revisionTimestamp)
    }
}

/**
 * One revision of a node or resource.
 *
 * It is the shape of a multi-revision envelope entry (KC-RES-10) and also what
 * the JSONiq time-travel functions `sdb:item-history` and `jn:all-times` yield,
 * so [JsonStore]'s history helpers return it too.
 *
 * Both optional fields really are optional: a multi-revision read omits
 * `revisionTimestamp` even though `openapi.yaml` declares it, and a query that
 * projects only the revision coordinates omits `revision`.
 */
public data class RevisionData(
    val revisionNumber: Int,
    val revisionTimestamp: Instant? = null,
    val revision: JsonNode? = null,
)

/** The `{"sirix":[…]}` wrapper a multi-revision read returns. */
public data class MultiRevisionEnvelope(
    @JsonProperty("sirix") val revisions: List<RevisionData>,
)

/** One entry of `GET /{database}/{resource}/pathSummary` (KC-PS-01). */
public data class PathSummaryEntry(
    val nodeKey: Long,
    val path: String,
    val references: Int,
    val level: Int,
)

/** The `pathSummary` envelope. */
public data class PathSummary(
    val pathSummary: List<PathSummaryEntry>,
)

// -------------------------------------------------------------------- diffs ---

/** The `diff` envelope (KC-DIF-03). */
public data class Diff(
    val database: String,
    val resource: String,
    @JsonProperty("old-revision") val oldRevision: Int,
    @JsonProperty("new-revision") val newRevision: Int,
    val diffs: List<DiffOperation>,
)

/** One diff entry: exactly one of the four operations is present. */
public data class DiffOperation(
    val insert: InsertDiff? = null,
    val delete: DeleteDiff? = null,
    val update: UpdateDiff? = null,
    val replace: ReplaceDiff? = null,
)

/** An inserted subtree or value. */
public data class InsertDiff(
    val nodeKey: Long,
    val insertPositionNodeKey: Long,
    val insertPosition: InsertPosition,
    val type: DataType,
    val deweyID: String? = null,
    val depth: Int? = null,
    /**
     * Server-side addition that `openapi.yaml`'s `DiffOperation` does not
     * declare; see the S6 note in `docs/CONTRACT.md`.
     */
    val path: String? = null,
    /** Present for `jsonFragment` only with `include-data=true`. */
    val data: JsonNode? = null,
)

/** A removed subtree. */
public data class DeleteDiff(
    val nodeKey: Long,
    val deweyID: String? = null,
    val depth: Int? = null,
)

/** A changed scalar value or object-member name. */
public data class UpdateDiff(
    val nodeKey: Long,
    val type: DataType? = null,
    val deweyID: String? = null,
    val depth: Int? = null,
    val name: String? = null,
    val value: JsonNode? = null,
)

/** A replaced node. */
public data class ReplaceDiff(
    val oldNodeKey: Long,
    val newNodeKey: Long,
    val type: DataType,
    val deweyID: String? = null,
    val depth: Int? = null,
    val data: JsonNode? = null,
)

// ----------------------------------------------------------------- metadata ---

/** Per-node metadata emitted by the `withMetaData` modes. */
public data class NodeMetadata(
    val nodeKey: Long? = null,
    /**
     * Unsigned 16-character hex — the same number the `ETag` header carries in
     * decimal. Convert with [NodeHash] rather than parsing it directly
     * (KC-TYP-03).
     */
    val hash: String? = null,
    val type: NodeType? = null,
    val descendantCount: Long? = null,
    val childCount: Long? = null,
) {
    /** This node's hash as the `Long` an `If-Match` precondition takes, if the resource stores hashes. */
    public fun hashAsLong(): Long? = hash?.takeIf { it.isNotBlank() }?.let(NodeHash::fromHex)
}

/**
 * One page of top-level records, with the cursor for the next page (KC-RES-11).
 *
 * [nextStartNodeKey] is `null` for a short page. A full final page requires one
 * more request, which returns an empty page and ends pagination.
 */
public data class RecordPage(
    val records: List<MetadataNode>,
    val nextStartNodeKey: Long?,
) {
    /** The records as plain documents, with the metadata wrapper stripped. */
    public fun values(): List<JsonNode> = records.map(MetadataNode::toDocument)
}

/**
 * A node of a `withMetaData` read.
 *
 * [value] retains the server's representation; see KC-TYP-05 in
 * `docs/CONTRACT.md` for fused members and empty-container markers.
 */
public data class MetadataNode(
    val metadata: NodeMetadata,
    val value: JsonNode,
    /** The object-member name; absent for array elements and root containers. */
    val key: String? = null,
) {
    /**
     * This node's child nodes, or an empty list for a scalar.
     *
     * This is the typed view of the child array. Empty-container markers
     * (KC-TYP-05 in `docs/CONTRACT.md`) are not child nodes.
     */
    public fun children(): List<MetadataNode> =
        if (!value.isArray || hasEmptyObjectMarker()) {
            emptyList()
        } else {
            value.map { DefaultObjectMapper.instance.treeToValue(it, MetadataNode::class.java) }
        }

    // A fused empty object member is serialized as value:[{}], rather than
    // an array of metadata-wrapped children. The bare object has no node key.
    private fun hasEmptyObjectMarker(): Boolean =
        key != null && value.isArray && value.size() == 1 && value[0].isObject && value[0].isEmpty

    /**
     * This node as the document it describes, without the metadata.
     *
     * Metadata reads expose node keys for pagination; this restores the plain
     * document for callers consuming those pages. A member with a [key] makes
     * an object field; one without makes an array element, which is how the
     * server distinguishes the two containers.
     *
     * An empty container represented as `[]` needs [NodeMetadata.type] from
     * [MetadataType.ALL] to distinguish an object from an array. Without it,
     * that representation stays `[]`. A fused member's explicit `[{}]` empty
     * object marker preserves its kind even without the type.
     */
    public fun toDocument(): JsonNode {
        val children = children()
        if (children.isEmpty()) {
            return if (metadata.type == NodeType.OBJECT || metadata.type == NodeType.OBJECT_NAMED_OBJECT || hasEmptyObjectMarker()) {
                DefaultObjectMapper.instance.createObjectNode()
            } else {
                value
            }
        }

        // Pairing the keys up front decides the container and carries the keys
        // into the object branch, so that branch never has to assert again
        // that they are there.
        val named = children.mapNotNull { child -> child.key?.let { it to child } }
        return if (named.size == children.size) {
            DefaultObjectMapper.instance.createObjectNode().apply {
                named.forEach { (key, child) -> set<JsonNode>(key, child.toDocument()) }
            }
        } else {
            DefaultObjectMapper.instance.createArrayNode().apply {
                children.forEach { add(it.toDocument()) }
            }
        }
    }
}

/**
 * Converts between the two encodings SirixDB uses for one node hash
 * (KC-TYP-03): the `ETag` header is a decimal `Long` that may be negative,
 * while `metadata.hash` is the same 64 bits as unsigned hexadecimal.
 */
public object NodeHash {
    /** Parses the unsigned hex form from `metadata.hash`. */
    public fun fromHex(hex: String): Long =
        try {
            java.lang.Long.parseUnsignedLong(hex.trim(), 16)
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("Not a SirixDB node hash: '$hex'", e)
        }

    /** Renders a hash in the zero-padded, 16-character unsigned hex form. */
    public fun toHex(hash: Long): String =
        java.lang.Long
            .toHexString(hash)
            .padStart(HEX_LENGTH, '0')

    private const val HEX_LENGTH = 16
}

// ------------------------------------------------------------------ queries ---

/**
 * A query body for `POST /` (KC-SRV-03).
 *
 * Absent fields are omitted from the body rather than sent as `null`.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class QueryRequest(
    val query: String,
    val startResultSeqIndex: Long? = null,
    val endResultSeqIndex: Long? = null,
    val commitMessage: String? = null,
    val commitTimestamp: Instant? = null,
    val plan: Boolean? = null,
    val planStage: PlanStage? = null,
)

/** The `{"rest":[…]}` envelope a read query returns (KC-SRV-04). */
public data class QueryResult(
    val rest: List<JsonNode>,
)

/** The `plan=true` envelope: the result plus the compiled plan. */
public data class QueryResultWithPlan(
    val results: QueryResult,
    /** The plan-node shape is an internal compiler structure and is not a stable contract. */
    val plan: JsonNode? = null,
)

// ------------------------------------------------------------------ options ---

/** Parameters of `PUT /{database}/{resource}` and of a multipart bulk create (KC-RES-01, KC-DB-04). */
public data class CreateOptions(
    /** Omitted by default, which leaves the server default of [HashType.NONE] in place. */
    val hashType: HashType? = null,
    val useDeweyIDs: Boolean? = null,
    val commitMessage: String? = null,
    val commitTimestamp: Instant? = null,
) {
    public fun toQueryParameters(): Map<String, String> =
        buildMap {
            hashType?.let { put("hashType", it.name) }
            useDeweyIDs?.let { put("useDeweyIDs", it.toString()) }
            commitMessage?.let { put("commitMessage", it) }
            commitTimestamp?.let { put("commitTimestamp", it.toString()) }
        }

    public companion object {
        public val NONE: CreateOptions = CreateOptions()
    }
}

/**
 * Everything `GET /{database}/{resource}` accepts (KC-RES-04).
 *
 * [toQueryParameters] is the single place the wire names live, which is what
 * the contract suite pins down.
 */
public data class ReadOptions(
    val nodeId: Long? = null,
    val revision: Revision? = null,
    val revisionRange: Pair<Revision, Revision>? = null,
    val maxLevel: Long? = null,
    val maxChildren: Long? = null,
    val numberOfNodes: Long? = null,
    /** Page size for the paginated top-level-record serialization. */
    val nextTopLevelNodes: Int? = null,
    /**
     * Pagination cursor: continue after this node key. The parameter is
     * `startNodeKey`; the pre-1.0 name `lastTopLevelNodeKey` is rejected with
     * 400 by a current server (KC-RES-05).
     */
    val startNodeKey: Long? = null,
    val metadataType: MetadataType? = null,
    val prettyPrint: Boolean? = null,
    val query: String? = null,
    val startResultSeqIndex: Long? = null,
    val endResultSeqIndex: Long? = null,
) {
    public fun toQueryParameters(): Map<String, String> =
        buildMap {
            nodeId?.let { put("nodeId", it.toString()) }
            maxLevel?.let { put("maxLevel", it.toString()) }
            maxChildren?.let { put("maxChildren", it.toString()) }
            numberOfNodes?.let { put("numberOfNodes", it.toString()) }
            nextTopLevelNodes?.let { put("nextTopLevelNodes", it.toString()) }
            startNodeKey?.let { put("startNodeKey", it.toString()) }
            metadataType?.let { put("withMetaData", it.wireValue) }
            prettyPrint?.let { put("prettyPrint", it.toString()) }
            revision?.revisionNumber?.let { put("revision", it.toString()) }
            revision?.revisionTimestamp?.let { put("revision-timestamp", it.toString()) }
            revisionRange?.first?.revisionNumber?.let { put("start-revision", it.toString()) }
            revisionRange?.second?.revisionNumber?.let { put("end-revision", it.toString()) }
            revisionRange?.first?.revisionTimestamp?.let { put("start-revision-timestamp", it.toString()) }
            revisionRange?.second?.revisionTimestamp?.let { put("end-revision-timestamp", it.toString()) }
            query?.let { put("query", it) }
            startResultSeqIndex?.let { put("startResultSeqIndex", it.toString()) }
            endResultSeqIndex?.let { put("endResultSeqIndex", it.toString()) }
        }

    public companion object {
        public val NONE: ReadOptions = ReadOptions()
    }
}

/**
 * Optional `diff` parameters (KC-DIF-02).
 *
 * The two revisions themselves are required and integer-only, so they are
 * separate arguments rather than part of this object.
 */
public data class DiffOptions(
    val startNodeKey: Long? = null,
    val maxDepth: Long? = null,
    val includeData: Boolean? = null,
) {
    public fun toQueryParameters(): Map<String, String> =
        buildMap {
            startNodeKey?.let { put("startNodeKey", it.toString()) }
            maxDepth?.let { put("maxDepth", it.toString()) }
            includeData?.let { put("include-data", it.toString()) }
        }

    public companion object {
        public val NONE: DiffOptions = DiffOptions()
    }
}

/** Range selection for `GET /{database}/{resource}/history` (KC-HIS-03). */
public data class HistoryOptions(
    /** Only the most recent N revisions. */
    val revisions: Int? = null,
    /** First revision of an explicit range; requires [endRevision]. */
    val startRevision: Int? = null,
    /** Last revision of an explicit range; requires [startRevision]. */
    val endRevision: Int? = null,
) {
    init {
        require((startRevision == null) == (endRevision == null)) {
            "startRevision and endRevision must be given together"
        }
        require(revisions == null || startRevision == null) {
            "revisions and startRevision/endRevision are mutually exclusive"
        }
    }

    public fun toQueryParameters(): Map<String, String> =
        buildMap {
            revisions?.let { put("revisions", it.toString()) }
            startRevision?.let { put("startRevision", it.toString()) }
            endRevision?.let { put("endRevision", it.toString()) }
        }

    public companion object {
        public val ALL: HistoryOptions = HistoryOptions()
    }
}

/** Parameters of an update, `POST /{database}/{resource}` (KC-RES-07). */
public data class UpdateOptions(
    val commitMessage: String? = null,
    val commitTimestamp: Instant? = null,
) {
    public fun toQueryParameters(): Map<String, String> =
        buildMap {
            commitMessage?.let { put("commitMessage", it) }
            commitTimestamp?.let { put("commitTimestamp", it.toString()) }
        }

    public companion object {
        public val NONE: UpdateOptions = UpdateOptions()
    }
}
