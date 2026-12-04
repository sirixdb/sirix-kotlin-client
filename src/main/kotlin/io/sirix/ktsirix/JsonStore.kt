package io.sirix.ktsirix

import com.fasterxml.jackson.databind.JsonNode
import io.sirix.ktsirix.util.DefaultObjectMapper
import java.time.Instant

/**
 * A JSON resource used as a record store, with JSONiq helpers for inserting,
 * querying, updating and deleting records.
 *
 * Every helper builds a JSONiq expression and sends it to `POST /`. Values that
 * end up inside a JSONiq **string literal** — database and resource names and
 * JSON payloads — go through [jsoniqLiteral], which escapes them the way
 * XQuery does, by doubling `'` (KC-STO-01). Without that, a payload as ordinary
 * as `{"name":"it's"}` ends the literal early and the rest of it is parsed as
 * expression text.
 *
 * [root] is the exception: it is a JSONiq **path expression** appended to the
 * document, not a literal, so it is the caller's own JSONiq. Pass only paths
 * you control.
 */
public class JsonStore(
    public val dbName: String,
    public val dbType: DbType,
    public val storeName: String,
    public val root: String,
    private val client: ApiClient,
    private val authManager: AuthenticationManager,
) {
    private val mapper = DefaultObjectMapper.instance

    private fun token(): String? = authManager.getAccessToken()

    private val document: String
        get() = "jn:doc(${jsoniqLiteral(dbName)},${jsoniqLiteral(storeName)})$root"

    // ---------------------------------------------------------- lifecycle ---

    /** `HEAD /{database}/{resource}` — whether the store exists. */
    public fun exists(): Boolean = client.resourceExists(dbName, dbType, storeName, token())

    /** `PUT /{database}/{resource}` — creates the store from [data]. */
    public fun create(
        data: String,
        hashType: HashType? = null,
        commitMessage: String? = null,
        commitTimestamp: Instant? = null,
    ): String? =
        client.createResource(
            dbName,
            dbType,
            storeName,
            data,
            CreateOptions(hashType = hashType, commitMessage = commitMessage, commitTimestamp = commitTimestamp),
            token(),
        )

    /** `GET /{database}/{resource}/history` — the store's revisions, newest first. */
    public fun resourceHistory(): List<Commit> = client.history(dbName, storeName, HistoryOptions.ALL, token())

    // ------------------------------------------------------------- insert ---

    /** Appends one record to the store. */
    public fun insertOne(record: String): String? =
        executeQuery("append json jn:parse(${jsoniqLiteral(record)}) into $document")

    /** Appends every record of [records] to the store in one updating query. */
    public fun insertMany(records: List<String>): String? {
        val array = records.joinToString(prefix = "[", separator = ", ", postfix = "]")
        return executeQuery(
            """
            let ${'$'}doc := $document
            for ${'$'}i in jn:parse(${jsoniqLiteral(array)}) return append json ${'$'}i into ${'$'}doc
            """.trimIndent(),
        )
    }

    // --------------------------------------------------------------- read ---

    /** The record at [nodeKey], as the raw response body. */
    public fun findByKey(
        nodeKey: Long,
        revision: Revision? = null,
    ): String? =
        client.readResource(
            dbName,
            dbType,
            storeName,
            ReadOptions(nodeId = nodeKey, revision = revision),
            token(),
        )

    /** Every record matching [queryMatch], a JSON object of fields that must be equal. */
    public fun findMany(
        queryMatch: String,
        revision: Revision? = null,
    ): List<JsonNode> =
        queryRecords(
            """
            $QUERY_FUNCTION
            for ${'$'}i in $document where local:q(${'$'}i, jn:parse(${jsoniqLiteral(queryMatch)})) return ${'$'}i
            """.trimIndent(),
            revision,
        )

    /**
     * Every revision in which the subtree at [nodeKey] changed, with the node's
     * state in each.
     */
    public fun historyEmbed(
        nodeKey: Long,
        revision: Revision? = null,
    ): List<RevisionData> =
        queryRevisions(
            """
            let ${'$'}node := sdb:select-item(${'$'}${'$'}, $nodeKey)
            let ${'$'}result := for ${'$'}rev in jn:all-times(${'$'}node)
             return if (not(exists(jn:previous(${'$'}rev)))) then ${'$'}rev
             else if (sdb:hash(${'$'}rev) ne sdb:hash(jn:previous(${'$'}rev))) then ${'$'}rev
             else ()
            return ${'$'}result
            """.trimIndent(),
            revision,
        )

    /** Every revision of the node at [nodeKey], from `sdb:item-history`. */
    public fun historyRevision(
        nodeKey: Long,
        revision: Revision? = null,
    ): List<RevisionData> =
        queryRevisions("sdb:item-history(sdb:select-item(${'$'}${'$'}, $nodeKey))", revision)

    /**
     * The revision coordinates — number and timestamp, without the data — of
     * every revision in which the subtree at [nodeKey] changed.
     */
    public fun historySubtreeRevision(
        nodeKey: Long,
        revision: Revision? = null,
    ): List<RevisionData> {
        val coordinates =
            """{"revisionNumber": sdb:revision(${'$'}rev), "revisionTimestamp": xs:string(sdb:timestamp(${'$'}rev))}"""
        return queryRevisions(
            """
            let ${'$'}node := sdb:select-item(${'$'}${'$'}, $nodeKey)
            let ${'$'}result := for ${'$'}rev in jn:all-times(${'$'}node)
             return if (not(exists(jn:previous(${'$'}rev)))) then $coordinates
             else if (sdb:hash(${'$'}rev) ne sdb:hash(jn:previous(${'$'}rev))) then $coordinates
             else ()
            return ${'$'}result
            """.trimIndent(),
            revision,
        )
    }

    // ------------------------------------------------------------- update ---

    /**
     * Applies the fields of [update] to the record at [nodeKey].
     *
     * @param upsert insert a field the record does not have yet, instead of
     *   only replacing fields it already has.
     */
    public fun updateByKey(
        nodeKey: Long,
        update: String,
        upsert: Boolean = true,
    ): String? =
        executeQuery(
            """
            ${fieldFunction(upsert)}
            let ${'$'}rec := sdb:select-item(jn:doc(${jsoniqLiteral(dbName)},${jsoniqLiteral(storeName)}),$nodeKey)
            return local:${fieldFunctionName(upsert)}(${'$'}rec, jn:parse(${jsoniqLiteral(update)}))
            """.trimIndent(),
        )

    /** Applies the fields of [update] to every record matching [queryMatch]. */
    public fun updateMany(
        queryMatch: String,
        update: String,
        upsert: Boolean = true,
    ): String? =
        executeQuery(
            """
            $QUERY_FUNCTION
            ${fieldFunction(upsert)}
            for ${'$'}i in $document where local:q(${'$'}i, jn:parse(${jsoniqLiteral(queryMatch)}))
            return local:${fieldFunctionName(upsert)}(${'$'}i, jn:parse(${jsoniqLiteral(update)}))
            """.trimIndent(),
        )

    // ------------------------------------------------------------- delete ---

    /** Removes [fields] from the record at [nodeKey]. */
    public fun deleteFieldsByKey(
        nodeKey: Long,
        fields: List<String>,
    ): String? =
        executeQuery(
            """
            let ${'$'}obj := sdb:select-item(jn:doc(${jsoniqLiteral(dbName)},${jsoniqLiteral(storeName)}),$nodeKey)
            let ${'$'}fields := ${fields.toJsoniqArray()}
            for ${'$'}i in ${'$'}fields return delete json ${'$'}obj.${'$'}i
            """.trimIndent(),
        )

    /** Removes [fields] from every record matching [queryMatch]. */
    public fun deleteFields(
        queryMatch: String,
        fields: List<String>,
    ): String? =
        executeQuery(
            """
            $QUERY_FUNCTION
            let ${'$'}fields := ${fields.toJsoniqArray()}
            for ${'$'}rec in $document where local:q(${'$'}rec, jn:parse(${jsoniqLiteral(queryMatch)}))
            return for ${'$'}i in ${'$'}fields return delete json ${'$'}rec.${'$'}i
            """.trimIndent(),
        )

    /** Removes every record matching [queryMatch]. */
    public fun deleteRecords(queryMatch: String): String? =
        executeQuery(
            """
            $QUERY_FUNCTION
            let ${'$'}doc := $document
             let ${'$'}m := for ${'$'}i at ${'$'}pos in ${'$'}doc where local:q(${'$'}i, jn:parse(${jsoniqLiteral(
                queryMatch,
            )})) return ${'$'}pos - 1
             for ${'$'}i in ${'$'}m order by ${'$'}i descending return delete json ${'$'}doc[[${'$'}i]]
            """.trimIndent(),
        )

    // ----------------------------------------------------------- plumbing ---

    private fun executeQuery(query: String): String? = client.executeQuery(QueryRequest(query), token())

    private fun queryRecords(
        query: String,
        revision: Revision?,
    ): List<JsonNode> {
        val body = readWithQuery(query, revision) ?: return emptyList()
        return mapper.readValue(body, QueryResult::class.java).rest
    }

    private fun queryRevisions(
        query: String,
        revision: Revision?,
    ): List<RevisionData> {
        val body = readWithQuery(query, revision) ?: return emptyList()
        val envelope = mapper.readTree(body).get("rest") ?: return emptyList()
        return envelope.map { mapper.treeToValue(it, RevisionData::class.java) }
    }

    private fun readWithQuery(
        query: String,
        revision: Revision?,
    ): String? =
        client.readResource(
            dbName,
            dbType,
            storeName,
            ReadOptions(revision = revision, query = query),
            token(),
        )

    private fun fieldFunction(upsert: Boolean): String = if (upsert) UPSERT_FUNCTION else UPDATE_FUNCTION

    private fun fieldFunctionName(upsert: Boolean): String = if (upsert) "upsert-fields" else "update-fields"

    private fun List<String>.toJsoniqArray(): String = "jn:parse(${jsoniqLiteral(mapper.writeValueAsString(this))})"

    public companion object {
        /**
         * Renders [value] as a JSONiq string literal.
         *
         * XQuery escapes a single quote inside a single-quoted literal by
         * doubling it, and that is the only escape such a literal needs — which
         * is why this is enough to keep a payload from breaking out of one
         * (KC-STO-01).
         */
        public fun jsoniqLiteral(value: String): String = "'" + value.replace("'", "''") + "'"

        private val QUERY_FUNCTION =
            """
            declare function local:q(${'$'}i, ${'$'}q) {
            let ${'$'}m := for ${'$'}k in jn:keys(${'$'}q) return if (not(empty(${'$'}i.${'$'}k))) then deep-equal(${'$'}i.${'$'}k, ${'$'}q.${'$'}k) else false()
             return empty(index-of(${'$'}m, false()))
            };
            """.trimIndent()

        private val UPSERT_FUNCTION =
            """
            declare %updating function local:upsert-fields(${'$'}r, ${'$'}u) {
            for ${'$'}key in bit:fields(${'$'}u) return if (empty(${'$'}r.${'$'}key)) then insert json ${'$'}u into ${'$'}r
             else replace json value of ${'$'}r.${'$'}key with ${'$'}u.${'$'}key
            };
            """.trimIndent()

        private val UPDATE_FUNCTION =
            """
            declare %updating function local:update-fields(${'$'}r, ${'$'}u) {
            for ${'$'}key in bit:fields(${'$'}u) return replace json value of ${'$'}r.${'$'}key with ${'$'}u.${'$'}key
            };
            """.trimIndent()
    }
}
