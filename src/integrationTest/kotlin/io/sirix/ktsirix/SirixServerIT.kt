package io.sirix.ktsirix

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsAtLeast
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.sirix.ktsirix.util.DefaultObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * The contract suite again, against a **real** SirixDB server.
 *
 * `src/test` proves the client puts the documented bytes on the wire; this
 * proves the documented bytes are the ones the server actually honours. The two
 * answer different questions, so neither replaces the other — a mocked suite
 * stays green forever against a protocol that has moved on, which is how this
 * client came to have nine API drifts and no failing test.
 *
 * Run it with a server reachable at `SIRIX_IT_URL`:
 *
 * ```
 * docker run -d --name sirix -e SIRIX_AUTH_MODE=none -p 9443:9443 sirixdb/sirix:1.0.0-beta7
 * SIRIX_IT_URL=http://localhost:9443 ./gradlew integrationTest
 * ```
 *
 * Without that variable the suite is skipped, so `./gradlew build` stays
 * hermetic. `SIRIX_IT_USER`/`SIRIX_IT_PASSWORD` switch it to a Keycloak-backed
 * server; without them it connects anonymously, as `auth.mode=none` requires.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "SIRIX_IT_URL", matches = ".+")
@DisplayName("against a real SirixDB server")
class SirixServerIT {
    private lateinit var sirix: Sirix
    private lateinit var database: Database

    private val databaseName = "ktclient_it_${System.currentTimeMillis()}"

    @BeforeAll
    fun connectAndSeed() {
        val url = requireNotNull(serverUrl()) { "SIRIX_IT_URL is required" }
        val http =
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
        val user = System.getenv("SIRIX_IT_USER")
        val password = System.getenv("SIRIX_IT_PASSWORD")
        sirix =
            if (user.isNullOrBlank() || password.isNullOrBlank()) {
                Sirix.connectAnonymously(url, http)
            } else {
                Sirix.connect(url, user, password, http)
            }
        database = sirix.database(databaseName, DbType.JSON)
        database.create()
        database.getResource(HASHED).create(RECORDS, hashType = HashType.ROLLING)
        database.getResource(UNHASHED).create(RECORDS)
    }

    @AfterAll
    fun dropDatabase() {
        // Best effort: a failed test may have left either database absent.
        runCatching { database.delete() }.onFailure { logger.warn("Could not drop {}: {}", databaseName, it.message) }
        runCatching { sirix.database(xmlDatabaseName(), DbType.XML).delete() }
            .onFailure { logger.warn("Could not drop {}: {}", xmlDatabaseName(), it.message) }
    }

    // ------------------------------------------------------- observability ---

    @Test
    @DisplayName("KC-SRV-06: health, metrics and the served specification answer without a token")
    fun observability() {
        assertThat(sirix.health()).contains("UP")
        assertThat(sirix.metrics()).contains("http_requests_total")
        assertThat(sirix.openApiSpecification()).contains("openapi:")
    }

    @Test
    @DisplayName("KC-AUTH-01, KC-AUTH-05, KC-AUTH-08: a real token round-trips and the session can be ended")
    fun authenticatedSession() {
        val user = System.getenv("SIRIX_IT_USER")
        val password = System.getenv("SIRIX_IT_PASSWORD")
        assumeTrue(
            !user.isNullOrBlank() && !password.isNullOrBlank(),
            "needs SIRIX_IT_USER/SIRIX_IT_PASSWORD, i.e. a Keycloak-backed server",
        )

        // Its own connection: logging out revokes the session, and the shared
        // one is still needed by the rest of the suite.
        val own = Sirix.connect(requireNotNull(serverUrl()), user, password, OkHttpClient())
        assertThat(own.getInfo().map { it.name }).contains(databaseName)
        own.logout()
    }

    // ----------------------------------------------------------- listings ---

    @Test
    @DisplayName("KC-SRV-01, KC-SRV-02: the database listing decodes, with and without resources")
    fun databaseListing() {
        val withResources = sirix.getInfo(withResources = true).single { it.name == databaseName }
        assertThat(withResources.type).isEqualTo(DbType.JSON)
        assertThat(withResources.resources).isNotNull()
        assertThat(withResources.resources!!).contains(HASHED)

        val withoutResources = sirix.getInfo(withResources = false).single { it.name == databaseName }
        assertThat(withoutResources.resources).isNull()
    }

    @Test
    @DisplayName("KC-DB-02: GET /{database} answers the resource-name list")
    fun resourceListing() {
        assertThat(database.listResources()).containsAtLeast(HASHED, UNHASHED)
    }

    // ----------------------------------------------------------- resource ---

    @Test
    @DisplayName("KC-RES-02: HEAD reports existence for both a present and an absent resource")
    fun existence() {
        assertThat(database.getResource(HASHED).exists()).isTrue()
        assertThat(database.getResource("no_such_resource").exists()).isFalse()
    }

    @Test
    @DisplayName("KC-RES-03: a hash-storing resource serves an ETag, a hash-free one does not")
    fun nodeHashes() {
        assertThat(database.getResource(HASHED).nodeHash()).isNotNull()
        assertThat(database.getResource(UNHASHED).nodeHash()).isNull()
    }

    @Test
    @DisplayName("KC-TYP-03: the hex metadata hash is the decimal ETag in another base")
    fun hashEncodingsAgree() {
        val resource = database.getResource(HASHED)
        val etag = requireNotNull(resource.nodeHash(nodeId = 2L))
        val metadata = resource.readMetadata(nodeId = 2L, maxLevel = 1L)
        assertThat(metadata.metadata.hashAsLong()).isEqualTo(etag)
        assertThat(metadata.metadata.hash).isEqualTo(NodeHash.toHex(etag))
    }

    @Test
    @DisplayName("KC-RES-04: a read with no parameters returns the stored document")
    fun plainRead() {
        assertThat(database.getResource(HASHED).readTree().size()).isEqualTo(4)
    }

    @Test
    @DisplayName("KC-RES-05, KC-RES-11: startNodeKey pages forward instead of repeating page one")
    fun paginationAdvances() {
        val resource = database.getResource(HASHED)
        val firstPage = resource.readRecords(nextTopLevelNodes = 2)
        assertThat(firstPage).hasSize(2)
        assertThat(firstPage[0].get("a").asInt()).isEqualTo(1)

        // The cursor is the last record's node key. Records of this document are
        // keyed 2, 4, 6, 8, so page two starts after node 4.
        val secondPage = resource.readRecords(nextTopLevelNodes = 2, startNodeKey = 4L)
        assertThat(secondPage).hasSize(2)
        assertThat(secondPage[0].get("a").asInt()).isEqualTo(3)
        assertThat(secondPage[1].get("a").asInt()).isEqualTo(4)
    }

    @Test
    @DisplayName("KC-RES-11: paging the whole resource with the returned cursor visits every record exactly once")
    fun pagingVisitsEveryRecordOnce() {
        // The property that matters is not the shape of one page but that the
        // loop terminates and the pages partition the resource — which is
        // precisely what the old cursor name broke.
        val resource = database.getResource(HASHED)
        val seen = mutableListOf<Int>()
        var cursor: Long? = null
        var pages = 0

        do {
            val page = resource.readRecordPage(nextTopLevelNodes = 3, startNodeKey = cursor)
            page.values().forEach { seen += it.get("a").asInt() }
            cursor = page.nextStartNodeKey
            pages++
        } while (cursor != null && pages < 10)

        assertThat(seen).isEqualTo(listOf(1, 2, 3, 4))
        assertThat(pages).isEqualTo(2)
    }

    @Test
    @DisplayName("KC-RES-05: the pre-1.0 cursor name is rejected by the server, so it must never be sent")
    fun legacyCursorNameIsRejected() {
        // The reason the rename matters, measured rather than asserted from
        // documentation: a client still sending the old name now gets a 400,
        // and before the server started rejecting it, it silently got page one
        // again, forever.
        val url = "${serverUrl()}/$databaseName/$HASHED?nextTopLevelNodes=2&lastTopLevelNodeKey=4"
        val request =
            Request
                .Builder()
                .url(url)
                .apply { bearerToken()?.let { header("Authorization", "Bearer $it") } }
                .build()
        OkHttpClient().newCall(request).execute().use { response ->
            assertThat(response.code).isEqualTo(400)
            assertThat(response.body.string()).contains("lastTopLevelNodeKey")
        }
    }

    @Test
    @DisplayName("KC-RES-06: every withMetaData mode selects the documented field set")
    fun metadataModes() {
        val resource = database.getResource(HASHED)

        val full = resource.readMetadata(maxLevel = 1L, metadataType = MetadataType.ALL)
        assertThat(full.metadata.nodeKey).isEqualTo(1L)
        assertThat(full.metadata.type).isEqualTo(NodeType.ARRAY)
        assertThat(full.metadata.hash).isNotNull()
        assertThat(full.metadata.childCount).isEqualTo(4L)

        val keyOnly = resource.readMetadata(maxLevel = 1L, metadataType = MetadataType.KEY)
        assertThat(keyOnly.metadata.nodeKey).isEqualTo(1L)
        assertThat(keyOnly.metadata.hash).isNull()
        assertThat(keyOnly.metadata.childCount).isNull()

        val keyAndChildren = resource.readMetadata(maxLevel = 1L, metadataType = MetadataType.KEY_AND_CHILD_COUNT)
        assertThat(keyAndChildren.metadata.childCount).isEqualTo(4L)
        assertThat(keyAndChildren.metadata.hash).isNull()
    }

    @Test
    @DisplayName("KC-TYP-02: a current server reports the fused OBJECT_NAMED_* member kinds")
    fun fusedMemberKinds() {
        val resource = database.getResource("kinds")
        resource.create("""{"s":"t","n":1,"b":true,"nul":null,"o":{"k":1},"arr":[1,2]}""", hashType = HashType.ROLLING)
        val kinds = resource.readMetadata().children().mapNotNull { it.metadata.type }

        assertThat(kinds).isEqualTo(
            listOf(
                NodeType.OBJECT_NAMED_STRING,
                NodeType.OBJECT_NAMED_NUMBER,
                NodeType.OBJECT_NAMED_BOOLEAN,
                NodeType.OBJECT_NAMED_NULL,
                NodeType.OBJECT_NAMED_OBJECT,
                NodeType.OBJECT_NAMED_ARRAY,
            ),
        )
    }

    @Test
    @DisplayName("KC-ERR-02: an unknown node key is a not-found failure, not the whole document")
    fun unknownNodeKey() {
        val failure =
            assertThrows(SirixNotFoundException::class.java) {
                database.getResource(HASHED).read(nodeId = 999_999L)
            }
        assertThat(failure.statusCode).isEqualTo(404)
        assertThat(failure.serverMessage!!).contains("999999")
    }

    // ------------------------------------------------------------- update ---

    @Test
    @DisplayName("KC-RES-07, KC-RES-08: an update with the current hash commits a new revision")
    fun updateWithPrecondition() {
        val resource = database.getResource("updates")
        resource.create(RECORDS, hashType = HashType.ROLLING)
        val before = resource.history().size

        resource.update(nodeId = 2L, data = """{"a":99}""", insert = InsertPosition.AS_RIGHT_SIBLING)

        assertThat(resource.history().size).isEqualTo(before + 1)
        assertThat(resource.readTree().size()).isEqualTo(5)
    }

    @Test
    @DisplayName("KC-RES-08: a stale precondition is refused, and the resource is left alone")
    fun staleprecondition() {
        val resource = database.getResource("stale")
        resource.create(RECORDS, hashType = HashType.ROLLING)

        val failure =
            assertThrows(SirixBadRequestException::class.java) {
                resource.update(nodeId = 2L, data = """{"a":99}""", insert = InsertPosition.AS_RIGHT_SIBLING, ifMatch = 1L)
            }
        assertThat(failure.serverMessage!!).contains("changed the resource in the meantime")
        assertThat(resource.readTree().size()).isEqualTo(4)
    }

    @Test
    @DisplayName("KC-RES-07: commit metadata reaches the revision it creates")
    fun commitMetadata() {
        val resource = database.getResource("commits")
        resource.create(RECORDS, hashType = HashType.ROLLING)
        resource.update(
            nodeId = 2L,
            data = """{"a":42}""",
            insert = InsertPosition.AS_RIGHT_SIBLING,
            commitMessage = "added a record",
        )

        assertThat(resource.history(revisions = 1).single().commitMessage).isEqualTo("added a record")
    }

    @Test
    @DisplayName("KC-RES-09: a subtree delete commits a revision; a resource delete removes it")
    fun deletes() {
        val resource = database.getResource("deletes")
        resource.create(RECORDS, hashType = HashType.ROLLING)

        resource.delete(nodeId = 2L)
        assertThat(resource.readTree().size()).isEqualTo(3)

        resource.delete()
        assertThat(resource.exists()).isFalse()
    }

    // --------------------------------------------------------- versioning ---

    @Test
    @DisplayName("KC-HIS-02, KC-HIS-03: history decodes, newest first, and both paginations work")
    fun history() {
        val resource = database.getResource("history")
        resource.create(RECORDS, hashType = HashType.ROLLING)
        resource.update(nodeId = 2L, data = """{"a":5}""", insert = InsertPosition.AS_RIGHT_SIBLING)
        resource.update(nodeId = 2L, data = """{"a":6}""", insert = InsertPosition.AS_RIGHT_SIBLING)

        val all = resource.history()
        assertThat(all.size).isGreaterThanOrEqualTo(3)
        assertThat(all[0].revision).isEqualTo(all.size)
        assertThat(all[0].author).isNotEmpty()
        assertThat(all[0].revisionTimestamp).isNotNull()

        assertThat(resource.history(revisions = 1)).hasSize(1)
        assertThat(resource.history(startRevision = 1, endRevision = 2)).hasSize(2)
    }

    @Test
    @DisplayName("KC-DIF-01, KC-DIF-02, KC-DIF-03: a diff of two integer revisions decodes")
    fun diff() {
        val resource = database.getResource("diffs")
        resource.create(RECORDS, hashType = HashType.ROLLING)
        resource.update(nodeId = 2L, data = """{"a":7}""", insert = InsertPosition.AS_RIGHT_SIBLING)

        val diff = resource.diff(firstRevision = 1, secondRevision = 2)
        assertThat(diff.database).isEqualTo(databaseName)
        assertThat(diff.resource).isEqualTo("diffs")
        assertThat(diff.oldRevision).isEqualTo(1)
        assertThat(diff.newRevision).isEqualTo(2)
        assertThat(diff.diffs).isNotEmpty()
        assertThat(diff.diffs.single().insert).isNotNull()
        assertThat(
            diff.diffs
                .single()
                .insert!!
                .type,
        ).isEqualTo(DataType.JSON_FRAGMENT)
        assertThat(
            diff.diffs
                .single()
                .insert!!
                .data,
        ).isNull()

        val withData = resource.diff(firstRevision = 1, secondRevision = 2, includeData = true)
        assertThat(
            withData.diffs
                .single()
                .insert!!
                .data,
        ).isNotNull()
    }

    @Test
    @DisplayName("KC-PS-01: the path summary decodes")
    fun pathSummary() {
        val summary = database.getResource(HASHED).pathSummary()
        assertThat(summary).isNotEmpty()
        assertThat(summary.map { it.path }).contains("/[]")
    }

    @Test
    @DisplayName("KC-RES-10: a revision range answers the multi-revision envelope")
    fun multiRevisionRead() {
        val resource = database.getResource("revisions")
        resource.create(RECORDS, hashType = HashType.ROLLING)
        resource.update(nodeId = 2L, data = """{"a":8}""", insert = InsertPosition.AS_RIGHT_SIBLING)

        val revisions = resource.readRevisions(Revision.of(1), Revision.of(2))
        assertThat(revisions).hasSize(2)
        assertThat(revisions[0].revisionNumber).isEqualTo(1)
        assertThat(revisions[0].revision!!.size()).isEqualTo(4)
        assertThat(revisions[1].revision!!.size()).isEqualTo(5)
    }

    @Test
    @DisplayName("KC-RES-10: one-revision ranges preserve documents containing envelope-like fields")
    fun singleRevisionRanges() {
        val resource = database.getResource("single_revision")
        val document = """{"sirix":[{"revisionNumber":99,"revision":{"a":"user data"}}],"a":1}"""
        resource.create(document)
        val first = resource.history().single()
        val ranges =
            listOf(
                Revision.of(1) to Revision.of(1),
                Revision.at(first.revisionTimestamp) to Revision.at(first.revisionTimestamp),
                Revision.at(first.revisionTimestamp) to Revision.at(first.revisionTimestamp.plusSeconds(1)),
            )
        for ((from, to) in ranges) {
            val revisions = resource.readRevisions(from, to)
            assertThat(revisions).hasSize(1)
            assertThat(revisions.single().revisionNumber).isEqualTo(1)
            assertThat(revisions.single().revision).isEqualTo(DefaultObjectMapper.instance.readTree(document))
        }
    }

    // --------------------------------------------------------- xml, bulk ---

    @Test
    @DisplayName("KC-HIS-01: an XML resource's history is readable, which needs a JSON Accept header")
    fun xmlHistory() {
        val xmlDatabase = sirix.database(xmlDatabaseName(), DbType.XML)
        xmlDatabase.create()
        val resource = xmlDatabase.getResource("doc")
        resource.create("<root><a>1</a></root>")

        assertThat(resource.history()).hasSize(1)
        assertThat(resource.history().single().author).isNotEmpty()
    }

    @Test
    @DisplayName("KC-DB-04: a multipart upload creates one resource per part")
    fun bulkCreate() {
        database.createResources(
            mapOf("bulk_one.json" to """[{"a":1}]""", "bulk_two.json" to """[{"b":2}]"""),
            CreateOptions(hashType = HashType.ROLLING),
        )

        assertThat(database.listResources()).containsAtLeast("bulk_one.json", "bulk_two.json")
        assertThat(database.getResource("bulk_one.json").readTree().size()).isEqualTo(1)
    }

    // ----------------------------------------------------------- queries ---

    @Test
    @DisplayName("KC-SRV-03, KC-SRV-04: a query answers the rest envelope, with a sequence window")
    fun queries() {
        assertThat(sirix.queryResult("(1,2,3,4,5)").map { it.asInt() }).isEqualTo(listOf(1, 2, 3, 4, 5))
        assertThat(sirix.queryResult("(1,2,3,4,5)", startResultSeqIndex = 1, endResultSeqIndex = 3).map { it.asInt() })
            .isEqualTo(listOf(2, 3, 4))
    }

    @Test
    @DisplayName("KC-SRV-04: plan=true answers the result together with a plan")
    fun queryPlan() {
        val answer = sirix.queryWithPlan("1+1")
        assertThat(
            answer.results.rest
                .single()
                .asInt(),
        ).isEqualTo(2)
        assertThat(answer.plan).isNotNull()
    }

    @Test
    @DisplayName("KC-ERR-01: an invalid query is a bad request carrying the server's own message")
    fun invalidQuery() {
        val failure = assertThrows(SirixBadRequestException::class.java) { sirix.queryResult("this is not jsoniq") }
        assertThat(failure.statusCode).isEqualTo(400)
        assertThat(failure.serverMessage!!).contains("err:")
    }

    // -------------------------------------------------------- json store ---

    @Test
    @DisplayName("KC-STO-01: a record containing a single quote round-trips through the JSONiq literal")
    fun quoteRoundTrip() {
        val store = database.getJsonStore("store")
        store.create("[]")
        store.insertOne("""{"name":"it's","note":"a 'quoted' word"}""")

        val records = database.getResource("store").readTree()
        assertThat(records.size()).isEqualTo(1)
        assertThat(records.get(0).get("name").asText()).isEqualTo("it's")
        assertThat(records.get(0).get("note").asText()).isEqualTo("a 'quoted' word")
    }

    @Test
    @DisplayName("KC-STO-01: a database or resource name containing a quote is addressable")
    fun quotedNames() {
        val quoted = sirix.database(databaseName, DbType.JSON).getJsonStore("it's_a_store")
        quoted.create("[]")
        quoted.insertOne("""{"a":1}""")

        assertThat(database.getResource("it's_a_store").readTree().size()).isEqualTo(1)
    }

    @Test
    @DisplayName("KC-STO-01: ampersands round-trip through every JSONiq literal consumer")
    fun ampersandRoundTrip() {
        val name = "A&B&amp;'s"
        val db = sirix.database("${databaseName}_A&B&amp;", DbType.JSON)
        db.create()
        try {
            val store = db.getJsonStore(name)
            val resource = db.getResource(name)
            store.create("[]")
            store.insertOne("""{"A&B":"&amp;","text":"A&B &#65; &apos;"}""")
            store.insertMany(listOf("""{"A&B":"second"}"""))
            assertThat(resource.readTree()).isEqualTo(
                DefaultObjectMapper.instance.readTree("""[{"A&B":"&amp;","text":"A&B &#65; &apos;"},{"A&B":"second"}]"""),
            )
            assertThat(store.findMany("""{"A&B":"&amp;"}""")).hasSize(1)
            val key =
                requireNotNull(
                    resource
                        .readRecordPage(10)
                        .records
                        .first()
                        .metadata.nodeKey,
                )
            store.updateByKey(key, """{"text":"A&B"}""")
            assertThat(
                resource
                    .readTree()
                    .get(0)
                    .get("text")
                    .asText(),
            ).isEqualTo("A&B")
            store.updateMany("""{"A&B":"second"}""", """{"A&B":"updated &amp;"}""")
            assertThat(
                resource
                    .readTree()
                    .get(1)
                    .get("A&B")
                    .asText(),
            ).isEqualTo("updated &amp;")
            store.deleteFieldsByKey(key, listOf("A&B"))
            assertThat(resource.readTree().get(0).has("A&B")).isFalse()
            store.deleteFields("""{"A&B":"updated &amp;"}""", listOf("A&B"))
            assertThat(resource.readTree().get(1).has("A&B")).isFalse()
            store.deleteRecords("""{"text":"A&B"}""")
            assertThat(resource.readTree()).isEqualTo(DefaultObjectMapper.instance.readTree("[{}]"))
        } finally {
            db.delete()
        }
    }

    @Test
    @DisplayName("KC-RES-11: page values preserve empty objects, arrays and nested containers")
    fun pagingPreservesContainers() {
        val resource = database.getResource("page_containers")
        val input = """[{},{"nested":{}},[],{"nested":[]}]"""
        resource.create(input)
        val values = mutableListOf<com.fasterxml.jackson.databind.JsonNode>()
        var cursor: Long? = null
        do {
            val page = resource.readRecordPage(2, startNodeKey = cursor)
            values.addAll(page.values())
            cursor = page.nextStartNodeKey
        } while (cursor != null)
        assertThat(values).isEqualTo(DefaultObjectMapper.instance.readTree(input).toList())
    }

    @Test
    @DisplayName("KC-STO-03: deleting matching records preserves unmatched records and their order")
    fun deleteMatchingRecords() {
        val store = database.getJsonStore("matching_deletes")
        store.create("""[{"a":1},{"a":2},{"a":1},{"a":1},{"a":3}]""")
        store.deleteRecords("""{"a":1}""")
        val resource = database.getResource("matching_deletes")
        assertThat(resource.readTree()).isEqualTo(DefaultObjectMapper.instance.readTree("""[{"a":2},{"a":3}]"""))
        store.deleteRecords("""{"a":99}""")
        assertThat(resource.readTree()).isEqualTo(DefaultObjectMapper.instance.readTree("""[{"a":2},{"a":3}]"""))
        store.deleteRecords("{}")
        assertThat(resource.readTree()).isEqualTo(DefaultObjectMapper.instance.readTree("[]"))
    }

    @Test
    @DisplayName("KC-STO-04: findMany searches the selected revision and nested root")
    fun findManyAtRevision() {
        val store = database.getJsonStore("historical_matches", root = ".records")
        store.create("""{"records":[{"a":1}]}""")
        val first = store.resourceHistory().single()
        store.updateMany("""{"a":1}""", """{"a":2}""")
        assertThat(store.findMany("""{"a":1}""")).isEmpty()
        for (revision in listOf(Revision.of(1), Revision.at(first.revisionTimestamp))) {
            val matches = store.findMany("""{"a":1}""", revision)
            assertThat(matches).isEqualTo(listOf(DefaultObjectMapper.instance.readTree("""{"a":1}""")))
        }
    }

    @Test
    @DisplayName("KC-STO-05: subtree histories include changes and exclude unrelated commits for every hash mode")
    fun subtreeHistoryWithAndWithoutHashes() {
        for (hashType in listOf(HashType.NONE, HashType.ROLLING, HashType.POSTORDER)) {
            val name = "subtree_${hashType.name}"
            val store = database.getJsonStore(name)
            store.create("""[{"a":1}]""", hashType = hashType)
            store.updateByKey(2L, """{"a":2}""")
            store.insertOne("""{"unrelated":true}""")
            val embedded = store.historyEmbed(2L)
            assertThat(embedded.map { it.revisionNumber }).isEqualTo(listOf(1, 2))
            assertThat(embedded.map { it.revision!!.get("a").asInt() }).isEqualTo(listOf(1, 2))
            assertThat(store.historySubtreeRevision(2L).map { it.revisionNumber }).isEqualTo(listOf(1, 2))
        }
    }

    @Test
    @DisplayName("KC-STO-02: deleteFieldsByKey removes the fields it is given")
    fun deleteFields() {
        val store = database.getJsonStore("fields")
        store.create("""[{"a":1,"b":2,"c":3}]""")
        // maxLevel=1 prunes the children away, so the record's own key needs the
        // unpruned tree.
        val recordKey =
            database
                .getResource("fields")
                .readMetadata(metadataType = MetadataType.KEY)
                .children()
                .single()
                .metadata
                .nodeKey

        store.deleteFieldsByKey(requireNotNull(recordKey), listOf("a", "b"))

        val record = database.getResource("fields").readTree().get(0)
        assertThat(record.has("a")).isFalse()
        assertThat(record.has("b")).isFalse()
        assertThat(record.get("c").asInt()).isEqualTo(3)
    }

    @Test
    @DisplayName("KC-RES-10: the JSONiq time-travel helpers decode revision coordinates")
    fun storeHistoryHelpers() {
        val store = database.getJsonStore("timetravel")
        store.create("""[{"a":1}]""", hashType = HashType.ROLLING)
        store.insertOne("""{"a":2}""")

        val revisions = store.historyRevision(2L)
        assertThat(revisions).isNotEmpty()
        assertThat(revisions[0].revisionNumber).isEqualTo(1)

        val coordinates = store.historySubtreeRevision(2L)
        assertThat(coordinates).isNotEmpty()
        assertThat(coordinates[0].revision).isNull()
        assertThat(coordinates[0].revisionTimestamp).isNotNull()
    }

    @Test
    @DisplayName("KC-SRV-05: an empty store answers an empty listing rather than failing")
    fun emptyListingDecodes() {
        val empty = sirix.database("${databaseName}_empty", DbType.JSON)
        empty.create()
        try {
            assertThat(empty.listResources()).isEmpty()
        } finally {
            empty.delete()
        }
    }

    /**
     * A token for the raw request above, or `null` against a server in
     * `auth.mode=none`.
     *
     * The client's own types deliberately cannot build a request with a
     * parameter they refuse to send, so the one check that the server rejects
     * the pre-1.0 cursor name has to bypass them — and against a Keycloak-backed
     * server a bypassed request still needs a credential, or the 401 hides the
     * 400 the test is about.
     */
    private fun bearerToken(): String? {
        val user = System.getenv("SIRIX_IT_USER")
        val password = System.getenv("SIRIX_IT_PASSWORD")
        if (user.isNullOrBlank() || password.isNullOrBlank()) return null

        val body = """{"username":"$user","password":"$password"}"""
        val request =
            Request
                .Builder()
                .url("${serverUrl()}/token")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
        OkHttpClient().newCall(request).execute().use { response ->
            val payload = DefaultObjectMapper.instance.readTree(response.body.string())
            return requireNotNull(payload.get("access_token")?.asText()) { "no access_token in $payload" }
        }
    }

    private fun xmlDatabaseName() = "${databaseName}_xml"

    private companion object {
        val logger = LoggerFactory.getLogger(SirixServerIT::class.java)

        const val HASHED = "hashed"
        const val UNHASHED = "unhashed"
        const val RECORDS = """[{"a":1},{"a":2},{"a":3},{"a":4}]"""

        fun serverUrl(): String? =
            System
                .getenv("SIRIX_IT_URL")
                ?.trim()
                ?.removeSuffix("/")
                ?.takeIf { it.isNotEmpty() }
    }
}
