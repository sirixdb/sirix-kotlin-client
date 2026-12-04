package io.sirix.ktsirix

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import com.fasterxml.jackson.databind.ObjectMapper
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The contract suite: every test names the requirement from `docs/CONTRACT.md`
 * it proves, and asserts what goes on the wire — method, path, query
 * parameters, headers, body — plus what comes back off it.
 *
 * It is written against the specification rather than against this client. The
 * fixture replies with bodies copied from a running SirixDB server, so a test
 * can only pass if the client speaks the server's protocol; `src/integrationTest`
 * re-runs the same expectations against a real server.
 *
 * Unless a test is about authentication it uses an anonymous session, so the
 * request it records is the one it is about and not a `/token` round trip.
 */
class WireContractTest {
    private lateinit var server: MockWebServer

    @BeforeEach
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.close()
    }

    private fun host(): String = server.url("/").toString().removeSuffix("/")

    /**
     * The next request the server recorded, or a failure.
     *
     * Unbounded `takeRequest()` waits forever, so a change that stops the
     * client from sending a request turns this suite from red into hung — and a
     * hung suite reports nothing at all. Every wait here is bounded.
     */
    private fun nextRequest(): RecordedRequest =
        server.takeRequest(2, TimeUnit.SECONDS)
            ?: error("The client sent no request within 2s, but the test expected one.")

    private fun client(): SyncClient = SyncClient(host(), HTTP)

    private fun sirix(): Sirix = Sirix.connectAnonymously(host(), HTTP)

    private fun resource(
        dbName: String = DB,
        type: DbType = DbType.JSON,
        resourceName: String = RES,
    ): Resource = sirix().database(dbName, type).getResource(resourceName)

    private fun store(
        dbName: String = DB,
        resourceName: String = RES,
        root: String = "",
    ): JsonStore = sirix().database(dbName, DbType.JSON).getJsonStore(resourceName, root)

    // ---------------------------------------------------------------- auth ---

    @Nested
    @DisplayName("authentication")
    inner class Auth {
        @Test
        @DisplayName("KC-AUTH-01: POST /token sends only username and password")
        fun tokenRequestBody() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            AuthenticationManager(USER, PASSWORD, client()).getAccessToken()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.url.encodedPath).isEqualTo("/token")
            val body = request.bodyAsString()
            assertThat(body).contains(""""username":"$USER"""")
            assertThat(body).contains(""""password":"$PASSWORD"""")
            assertThat(body).doesNotContain("grant_type")
        }

        @Test
        @DisplayName("KC-AUTH-02: the Keycloak token response binds its snake_case fields")
        fun tokenResponseIsSnakeCase() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            assertThat(AuthenticationManager(USER, PASSWORD, client()).getAccessToken())
                .isEqualTo("keycloak-access-token")
        }

        @Test
        @DisplayName("KC-AUTH-03: an auth.mode=none token body has no expires_in or refresh_token")
        fun tokenResponseWithoutKeycloakFields() {
            server.enqueue(json(TOKEN_AUTH_MODE_NONE))
            assertThat(AuthenticationManager(USER, PASSWORD, client()).getAccessToken())
                .isEqualTo("auth-mode-none")
        }

        @Test
        @DisplayName("KC-AUTH-03: a token with no expires_in is not treated as expired")
        fun tokenWithoutExpiryIsNotRenewed() {
            server.enqueue(json(TOKEN_AUTH_MODE_NONE))
            val manager = AuthenticationManager(USER, PASSWORD, client())
            manager.getAccessToken()
            manager.getAccessToken()
            assertThat(server.requestCount).isEqualTo(1)
        }

        @Test
        @DisplayName("KC-AUTH-04: an expired token is renewed with {\"refresh_token\": …}")
        fun expiredTokenIsRefreshed() {
            server.enqueue(json(TOKEN_ALREADY_EXPIRED))
            server.enqueue(json(TOKEN_KEYCLOAK))
            val manager = AuthenticationManager(USER, PASSWORD, client())
            assertThat(manager.getAccessToken()).isEqualTo("expiring-token")
            assertThat(manager.getAccessToken()).isEqualTo("keycloak-access-token")

            nextRequest()
            val refresh = nextRequest()
            assertThat(refresh.url.encodedPath).isEqualTo("/token")
            assertThat(refresh.bodyAsString()).isEqualTo("""{"refresh_token":"first-refresh-token"}""")
        }

        @Test
        @DisplayName("KC-AUTH-03: an expired token with no refresh token re-authenticates")
        fun expiredTokenWithoutRefreshTokenReauthenticates() {
            server.enqueue(json(TOKEN_EXPIRED_NO_REFRESH))
            server.enqueue(json(TOKEN_KEYCLOAK))
            val manager = AuthenticationManager(USER, PASSWORD, client())
            manager.getAccessToken()
            manager.getAccessToken()

            nextRequest()
            val second = nextRequest()
            assertThat(second.bodyAsString()).contains(""""username":"$USER"""")
        }

        @Test
        @DisplayName("KC-AUTH-05: data requests carry Authorization: Bearer <token>")
        fun bearerHeader() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            server.enqueue(json("""{"databases":[]}"""))
            val client = client()
            Sirix(client, AuthenticationManager(USER, PASSWORD, client)).getInfo(withResources = false)

            nextRequest()
            assertThat(nextRequest().headers["Authorization"]).isEqualTo("Bearer keycloak-access-token")
        }

        @Test
        @DisplayName("KC-AUTH-06: an anonymous session sends no Authorization header and no /token call")
        fun anonymousSessionSendsNoCredentials() {
            server.enqueue(json("""{"databases":[]}"""))
            val sirix = sirix()
            assertThat(sirix.getInfo(withResources = false)).isEmpty()

            val request = nextRequest()
            assertThat(request.url.encodedPath).isEqualTo("/")
            assertThat(request.headers["Authorization"]).isNull()
            assertThat(server.requestCount).isEqualTo(1)
        }

        @Test
        @DisplayName("KC-AUTH-07: a cached, unexpired token is reused without another /token call")
        fun tokenIsCached() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            val manager = AuthenticationManager(USER, PASSWORD, client())
            assertThat(manager.getAccessToken()).isEqualTo("keycloak-access-token")
            assertThat(manager.getAccessToken()).isEqualTo("keycloak-access-token")
            assertThat(server.requestCount).isEqualTo(1)
        }

        @Test
        @DisplayName("KC-AUTH-08: POST /logout sends a principal envelope with the hyphenated token names")
        fun logoutSendsPrincipalEnvelope() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            server.enqueue(json("""{"databases":[]}"""))
            server.enqueue(MockResponse.Builder().code(200).build())
            val client = client()
            val sirix = Sirix(client, AuthenticationManager(USER, PASSWORD, client))
            sirix.getInfo(withResources = false)
            sirix.logout()

            nextRequest()
            nextRequest()
            val logout = nextRequest()
            assertThat(logout.method).isEqualTo("POST")
            assertThat(logout.url.encodedPath).isEqualTo("/logout")

            val principal = MAPPER.readTree(logout.bodyAsString()).get("principal")
            // What the server's revoke call actually reads.
            assertThat(principal.get("access-token").asText()).isEqualTo("keycloak-access-token")
            assertThat(principal.get("refresh-token").asText()).isEqualTo("keycloak-refresh-token")
            // Kept so the request survives the server being fixed to read what
            // `openapi.yaml` documents.
            assertThat(principal.get("access_token").asText()).isEqualTo("keycloak-access-token")
        }

        @Test
        @DisplayName("KC-AUTH-08: a token with no refresh token is not revocable, so no request is sent")
        fun logoutWithoutRefreshTokenSendsNothing() {
            server.enqueue(json(TOKEN_AUTH_MODE_NONE))
            server.enqueue(json("""{"databases":[]}"""))
            val client = client()
            val sirix = Sirix(client, AuthenticationManager(USER, PASSWORD, client))
            sirix.getInfo(withResources = false)
            nextRequest()
            nextRequest()

            sirix.logout()

            // The server revokes both tokens and fails the whole request when
            // the refresh token is missing, so sending it would only produce a
            // 500. There is no server-side session to end either.
            assertThat(server.requestCount).isEqualTo(2)
        }

        @Test
        @DisplayName("KC-AUTH-06: an anonymous manager reports itself as such and holds no token")
        fun anonymousManager() {
            assertThat(AuthenticationManager.anonymous().isAnonymous).isTrue()
            assertThat(AuthenticationManager.anonymous().getAccessToken()).isNull()
        }
    }

    // -------------------------------------------------------------- server ---

    @Nested
    @DisplayName("server-level endpoints")
    inner class Server {
        @Test
        @DisplayName("KC-SRV-01: GET / decodes the lowercase json/xml database type")
        fun databaseListingType() {
            server.enqueue(json("""{"databases":[{"name":"mydb","type":"json","resources":["orders"]}]}"""))
            val databases = sirix().getInfo(withResources = true)

            assertThat(databases).hasSize(1)
            assertThat(databases[0].name).isEqualTo("mydb")
            assertThat(databases[0].type).isEqualTo(DbType.JSON)
            assertThat(databases[0].resources).isEqualTo(listOf("orders"))
            assertThat(nextRequest().url.queryParameter("withResources")).isEqualTo("true")
        }

        @Test
        @DisplayName("KC-SRV-01: an xml database type decodes too")
        fun databaseListingXmlType() {
            server.enqueue(json("""{"databases":[{"name":"mydb","type":"xml"}]}"""))
            assertThat(sirix().getInfo(withResources = false)[0].type).isEqualTo(DbType.XML)
        }

        @Test
        @DisplayName("KC-SRV-02: resources is absent without withResources=true")
        fun databaseListingWithoutResources() {
            server.enqueue(json("""{"databases":[{"name":"mydb","type":"json"}]}"""))
            val databases = sirix().getInfo(withResources = false)

            assertThat(databases[0].resources).isNull()
            assertThat(nextRequest().url.queryParameter("withResources")).isNull()
        }

        @Test
        @DisplayName("KC-SRV-03: a query body omits absent fields instead of sending null")
        fun queryBodyOmitsAbsentFields() {
            server.enqueue(json("""{"rest":[2]}"""))
            sirix().query("1+1")

            val request = nextRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.url.encodedPath).isEqualTo("/")
            assertThat(request.bodyAsString()).isEqualTo("""{"query":"1+1"}""")
        }

        @Test
        @DisplayName("KC-SRV-03: a result-sequence window and commit metadata go in the body")
        fun queryBodyWithOptionalFields() {
            server.enqueue(json("""{"rest":[]}"""))
            sirix().query(
                "(1,2,3)",
                startResultSeqIndex = 1,
                endResultSeqIndex = 2,
                commitMessage = "bulk load",
                commitTimestamp = Instant.parse("2024-01-09T15:30:00Z"),
            )

            val body = MAPPER.readTree(nextRequest().bodyAsString())
            assertThat(body.get("startResultSeqIndex").asLong()).isEqualTo(1L)
            assertThat(body.get("endResultSeqIndex").asLong()).isEqualTo(2L)
            assertThat(body.get("commitMessage").asText()).isEqualTo("bulk load")
            assertThat(body.get("commitTimestamp").asText()).isEqualTo("2024-01-09T15:30:00Z")
        }

        @Test
        @DisplayName("KC-SRV-04: a read query answers {\"rest\":[…]}")
        fun queryResultEnvelope() {
            server.enqueue(json("""{"rest":[2,3]}"""))
            val results = sirix().queryResult("(2,3)")

            assertThat(results).hasSize(2)
            assertThat(results[0].asInt()).isEqualTo(2)
        }

        @Test
        @DisplayName("KC-SRV-04: plan=true answers {\"results\":…,\"plan\":…}")
        fun queryResultWithPlan() {
            server.enqueue(json("""{"results":{"rest":[2]},"plan":{"type":"Int","value":"2"}}"""))
            val answer = sirix().queryWithPlan("1+1")

            assertThat(answer.results.rest).hasSize(1)
            assertThat(answer.plan).isNotNull()
            val body = MAPPER.readTree(nextRequest().bodyAsString())
            assertThat(body.get("plan").asBoolean()).isTrue()
            assertThat(body.get("planStage").asText()).isEqualTo("optimized")
        }

        @Test
        @DisplayName("KC-SRV-05: DELETE / removes every database")
        fun deleteAll() {
            server.enqueue(MockResponse.Builder().code(204).build())
            sirix().deleteAll()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("DELETE")
            assertThat(request.url.encodedPath).isEqualTo("/")
        }

        @Test
        @DisplayName("KC-SRV-06: health, metrics and the specification are fetched without a token")
        fun observabilityEndpoints() {
            server.enqueue(json("""{"status":"UP"}"""))
            assertThat(sirix().health()).isEqualTo("""{"status":"UP"}""")
            assertThat(nextRequest().url.encodedPath).isEqualTo("/health")

            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("# HELP x\n")
                    .build(),
            )
            assertThat(sirix().metrics()).contains("# HELP")
            assertThat(nextRequest().url.encodedPath).isEqualTo("/metrics")

            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("openapi: 3.1.0\n")
                    .build(),
            )
            assertThat(sirix().openApiSpecification()).contains("openapi: 3.1.0")
            assertThat(nextRequest().url.encodedPath).isEqualTo("/openapi.yaml")
        }
    }

    // ------------------------------------------------------------ database ---

    @Nested
    @DisplayName("database-level endpoints")
    inner class DatabaseEndpoints {
        @Test
        @DisplayName("KC-DB-01: PUT /{database} creates a database with a type Content-Type and an empty body")
        fun createDatabase() {
            server.enqueue(MockResponse.Builder().code(201).build())
            sirix().database(DB, DbType.JSON).create()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("PUT")
            assertThat(request.url.encodedPath).isEqualTo("/$DB")
            assertThat(request.headers["Content-Type"]).isNotNull()
            assertThat(request.headers["Content-Type"]!!).contains("application/json")
            assertThat(request.bodyAsString()).isEqualTo("")
        }

        @Test
        @DisplayName("KC-DB-01: an XML database is created with an XML Content-Type")
        fun createXmlDatabase() {
            server.enqueue(MockResponse.Builder().code(201).build())
            sirix().database(DB, DbType.XML).create()

            assertThat(nextRequest().headers["Content-Type"]!!).contains("application/xml")
        }

        @Test
        @DisplayName("KC-DB-02: GET /{database} returns the resource-name list")
        fun listResources() {
            server.enqueue(json("""{"resources":["orders","customers"]}"""))
            val resources = sirix().database(DB, DbType.JSON).listResources()

            assertThat(resources).isEqualTo(listOf("orders", "customers"))
            val request = nextRequest()
            assertThat(request.method).isEqualTo("GET")
            assertThat(request.url.encodedPath).isEqualTo("/$DB")
        }

        @Test
        @DisplayName("KC-DB-03: DELETE /{database} removes the database")
        fun deleteDatabase() {
            server.enqueue(MockResponse.Builder().code(204).build())
            sirix().database(DB, DbType.JSON).delete()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("DELETE")
            assertThat(request.url.encodedPath).isEqualTo("/$DB")
        }

        @Test
        @DisplayName("KC-DB-04: POST /{database} bulk-creates one resource per multipart entry")
        fun bulkCreate() {
            server.enqueue(MockResponse.Builder().code(201).build())
            sirix().database(DB, DbType.JSON).createResources(
                mapOf("orders.json" to """[{"a":1}]""", "customers.json" to """[{"b":2}]"""),
                CreateOptions(hashType = HashType.ROLLING, useDeweyIDs = true),
            )

            val request = nextRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.url.encodedPath).isEqualTo("/$DB")
            assertThat(request.url.queryParameter("hashType")).isEqualTo("ROLLING")
            assertThat(request.url.queryParameter("useDeweyIDs")).isEqualTo("true")
            assertThat(request.headers["Content-Type"]!!).contains("multipart/form-data")
            val body = request.bodyAsString()
            assertThat(body).contains("""name="orders.json"""")
            assertThat(body).contains("""filename="orders.json"""")
            assertThat(body).contains("""[{"a":1}]""")
            assertThat(body).contains("""name="customers.json"""")
        }
    }

    // ------------------------------------------------------------ resource ---

    @Nested
    @DisplayName("resource-level endpoints")
    inner class ResourceEndpoints {
        @Test
        @DisplayName("KC-RES-01: PUT /{database}/{resource} stores the body, hashType only when asked")
        fun createResource() {
            server.enqueue(json("""{"a":1}"""))
            resource().create("""{"a":1}""")

            val request = nextRequest()
            assertThat(request.method).isEqualTo("PUT")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(request.url.queryParameter("hashType")).isNull()
            assertThat(request.bodyAsString()).isEqualTo("""{"a":1}""")
            assertThat(request.headers["Content-Type"]!!).contains("application/json")
        }

        @Test
        @DisplayName("KC-RES-01: create parameters are sent under their server names")
        fun createResourceWithOptions() {
            server.enqueue(json(""))
            resource().create(
                """{"a":1}""",
                hashType = HashType.ROLLING,
                useDeweyIDs = true,
                commitMessage = "initial load",
                commitTimestamp = Instant.parse("2024-01-09T15:30:00Z"),
            )

            val url = nextRequest().url
            assertThat(url.queryParameter("hashType")).isEqualTo("ROLLING")
            assertThat(url.queryParameter("useDeweyIDs")).isEqualTo("true")
            assertThat(url.queryParameter("commitMessage")).isEqualTo("initial load")
            assertThat(url.queryParameter("commitTimestamp")).isEqualTo("2024-01-09T15:30:00Z")
        }

        @Test
        @DisplayName("KC-RES-02: HEAD carries the database segment and an Accept header")
        fun headPathIncludesDatabase() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "1835046745825206430")
                    .build(),
            )
            val hash = resource().nodeHash(2L)

            assertThat(hash).isEqualTo(1835046745825206430L)
            val request = nextRequest()
            assertThat(request.method).isEqualTo("HEAD")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(request.url.queryParameter("nodeId")).isEqualTo("2")
            assertThat(request.headers["Accept"]).isEqualTo("application/json")
        }

        @Test
        @DisplayName("KC-RES-02: an XML resource is HEADed with an XML Accept header")
        fun headOfXmlResource() {
            server.enqueue(MockResponse.Builder().code(200).build())
            resource(type = DbType.XML).nodeHash()

            assertThat(nextRequest().headers["Accept"]).isEqualTo("application/xml")
        }

        @Test
        @DisplayName("KC-RES-03: a negative ETag is a valid node hash")
        fun negativeEtag() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "-6636238098985240345")
                    .build(),
            )
            assertThat(resource().nodeHash(1L)).isEqualTo(-6636238098985240345L)
        }

        @Test
        @DisplayName("KC-RES-03: a quoted ETag is accepted")
        fun quotedEtag() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "\"42\"")
                    .build(),
            )
            assertThat(resource().nodeHash(1L)).isEqualTo(42L)
        }

        @Test
        @DisplayName("KC-RES-03: no ETag on a hashType=NONE resource means no hash, not an error")
        fun absentEtag() {
            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(resource().nodeHash(1L)).isNull()
        }

        @Test
        @DisplayName("KC-RES-03: an empty ETag means no hash too")
        fun emptyEtag() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "")
                    .build(),
            )
            assertThat(resource().nodeHash(1L)).isNull()
        }

        @Test
        @DisplayName("KC-RES-03: a missing resource is reported as not found, not as a missing hash")
        fun missingResourceOnHead() {
            server.enqueue(MockResponse.Builder().code(404).build())
            assertThrows(SirixNotFoundException::class.java) { resource().nodeHash(1L) }
        }

        @Test
        @DisplayName("KC-RES-04: read parameters are sent under their server names")
        fun readParameters() {
            server.enqueue(json("[]"))
            resource().read(
                nodeId = 7L,
                maxLevel = 3L,
                maxChildren = 4L,
                numberOfNodes = 5L,
                prettyPrint = true,
            )

            val url = nextRequest().url
            assertThat(url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(url.queryParameter("nodeId")).isEqualTo("7")
            assertThat(url.queryParameter("maxLevel")).isEqualTo("3")
            assertThat(url.queryParameter("maxChildren")).isEqualTo("4")
            assertThat(url.queryParameter("numberOfNodes")).isEqualTo("5")
            assertThat(url.queryParameter("prettyPrint")).isEqualTo("true")
        }

        @Test
        @DisplayName("KC-RES-04: a read with no arguments sends no query parameters at all")
        fun readWithoutParameters() {
            server.enqueue(json("[]"))
            resource().read()

            val request = nextRequest()
            assertThat(request.url.querySize).isEqualTo(0)
            assertThat(request.target).isEqualTo("/$DB/$RES")
        }

        @Test
        @DisplayName("KC-RES-04: a single revision is selected with revision / revision-timestamp")
        fun readSingleRevision() {
            server.enqueue(json("[]"))
            resource().read(revision = Revision.of(2))
            assertThat(nextRequest().url.queryParameter("revision")).isEqualTo("2")

            server.enqueue(json("[]"))
            val at = Instant.parse("2024-01-09T15:30:00Z")
            resource().read(revision = Revision.at(at))
            assertThat(nextRequest().url.queryParameter("revision-timestamp")).isEqualTo("2024-01-09T15:30:00Z")
        }

        @Test
        @DisplayName("KC-RES-04: a revision range uses start-revision / end-revision")
        fun readRevisionRange() {
            server.enqueue(json("""{"sirix":[]}"""))
            resource().read(revisionRange = Revision.of(1) to Revision.of(3))

            val url = nextRequest().url
            assertThat(url.queryParameter("start-revision")).isEqualTo("1")
            assertThat(url.queryParameter("end-revision")).isEqualTo("3")
        }

        @Test
        @DisplayName("KC-RES-04: a timestamp range uses the *-revision-timestamp pair")
        fun readTimestampRange() {
            server.enqueue(json("""{"sirix":[]}"""))
            val from = Instant.parse("2024-01-09T15:30:00Z")
            val to = Instant.parse("2024-01-10T08:00:00Z")
            resource().read(revisionRange = Revision.at(from) to Revision.at(to))

            val url = nextRequest().url
            assertThat(url.queryParameter("start-revision-timestamp")).isEqualTo("2024-01-09T15:30:00Z")
            assertThat(url.queryParameter("end-revision-timestamp")).isEqualTo("2024-01-10T08:00:00Z")
        }

        @Test
        @DisplayName("KC-RES-05: the pagination cursor is startNodeKey, never lastTopLevelNodeKey")
        fun paginationCursorIsStartNodeKey() {
            server.enqueue(json("""{"value":[]}"""))
            resource().read(nextTopLevelNodes = 10, startNodeKey = 5L)

            val request = nextRequest()
            assertThat(request.url.queryParameter("nextTopLevelNodes")).isEqualTo("10")
            assertThat(request.url.queryParameter("startNodeKey")).isEqualTo("5")
            assertThat(request.url.queryParameterNames).doesNotContain("lastTopLevelNodeKey")
            assertThat(request.target).doesNotContain("lastTopLevelNodeKey")
        }

        @Test
        @DisplayName("KC-RES-06: withMetaData takes exactly true / nodeKey / nodeKeyAndChildCount")
        fun metadataParameter() {
            mapOf(
                MetadataType.ALL to "true",
                MetadataType.KEY to "nodeKey",
                MetadataType.KEY_AND_CHILD_COUNT to "nodeKeyAndChildCount",
            ).forEach { (type, wireValue) ->
                server.enqueue(json("[]"))
                resource().read(metadataType = type)
                assertThat(nextRequest().url.queryParameter("withMetaData")).isEqualTo(wireValue)
            }
        }

        @Test
        @DisplayName("KC-RES-11: both paginated shapes decode to the list of records")
        fun paginatedShapes() {
            server.enqueue(json("""[{"a":1},{"a":2}]"""))
            assertThat(resource().readRecords(nextTopLevelNodes = 2)).hasSize(2)
            assertThat(nextRequest().url.queryParameter("startNodeKey")).isNull()

            server.enqueue(json("""{"value":[{"a":3},{"a":4}]}"""))
            val page2 = resource().readRecords(nextTopLevelNodes = 2, startNodeKey = 4L)
            assertThat(page2).hasSize(2)
            assertThat(page2[0].get("a").asInt()).isEqualTo(3)
            assertThat(nextRequest().url.queryParameter("startNodeKey")).isEqualTo("4")
        }

        @Test
        @DisplayName("KC-RES-11: a record page carries the cursor for the next page")
        fun recordPageCursor() {
            // A full page: the cursor is the last record's node key, and the
            // page asks for the keys it needs to produce it.
            server.enqueue(
                json(
                    """{"metadata":{"nodeKey":1},"value":[
                        {"metadata":{"nodeKey":2},"value":{"a":1}},
                        {"metadata":{"nodeKey":4},"value":{"a":2}}]}""",
                ),
            )
            val first = resource().readRecordPage(nextTopLevelNodes = 2)

            assertThat(first.records).hasSize(2)
            assertThat(first.records[0].metadata.nodeKey).isEqualTo(2L)
            assertThat(first.nextStartNodeKey).isEqualTo(4L)
            val request = nextRequest()
            assertThat(request.url.queryParameter("withMetaData")).isEqualTo("nodeKey")
            assertThat(request.url.queryParameter("nextTopLevelNodes")).isEqualTo("2")

            // A short page is the last one, so the loop ends.
            server.enqueue(json("""{"value":[{"metadata":{"nodeKey":6},"value":{"a":3}}]}"""))
            val last = resource().readRecordPage(nextTopLevelNodes = 2, startNodeKey = 4L)

            assertThat(last.records).hasSize(1)
            assertThat(last.nextStartNodeKey).isNull()
            assertThat(nextRequest().url.queryParameter("startNodeKey")).isEqualTo("4")
        }

        @Test
        @DisplayName("KC-TYP-05: a metadata tree unwraps back to the document it describes")
        fun metadataUnwraps() {
            // Shapes copied from a live server: a member with a key is an
            // object field, one without is an array element.
            val body =
                """{"metadata":{"nodeKey":1,"type":"ARRAY"},"value":[
                    {"metadata":{"nodeKey":2,"type":"OBJECT"},"value":[
                        {"key":"a","metadata":{"nodeKey":3,"type":"OBJECT_NAMED_NUMBER"},"value":1},
                        {"key":"tags","metadata":{"nodeKey":4,"type":"OBJECT_NAMED_ARRAY"},"value":[
                            {"metadata":{"nodeKey":5,"type":"STRING_VALUE"},"value":"x"},
                            {"metadata":{"nodeKey":6,"type":"STRING_VALUE"},"value":"y"}]},
                        {"key":"empty","metadata":{"nodeKey":7,"type":"OBJECT_NAMED_OBJECT"},"value":[]}]}]}"""
            server.enqueue(json(body))

            val document = resource().readMetadata().toDocument()

            assertThat(MAPPER.writeValueAsString(document))
                .isEqualTo("""[{"a":1,"tags":["x","y"],"empty":{}}]""")
            nextRequest()
        }

        @Test
        @DisplayName("KC-TYP-05: without the node type an empty container cannot be told apart, and stays an array")
        fun metadataUnwrapsWithoutTypes() {
            server.enqueue(json("""{"metadata":{"nodeKey":1},"value":[{"key":"a","metadata":{"nodeKey":2},"value":[]}]}"""))

            val document = resource().readMetadata(metadataType = MetadataType.KEY).toDocument()

            assertThat(MAPPER.writeValueAsString(document)).isEqualTo("""{"a":[]}""")
            nextRequest()
        }

        @Test
        @DisplayName("KC-RES-11: an empty page ends the loop and a non-positive page size is refused")
        fun recordPageEdges() {
            server.enqueue(json("""{"value":[]}"""))
            val empty = resource().readRecordPage(nextTopLevelNodes = 2, startNodeKey = 6L)
            assertThat(empty.records).isEmpty()
            assertThat(empty.nextStartNodeKey).isNull()
            nextRequest()

            assertThrows(IllegalArgumentException::class.java) { resource().readRecordPage(nextTopLevelNodes = 0) }
        }

        @Test
        @DisplayName("KC-RES-10: a multi-revision read decodes the sirix envelope")
        fun multiRevisionEnvelope() {
            server.enqueue(json(MULTI_REVISION_BODY))
            val revisions = resource().readRevisions(Revision.of(1), Revision.of(2))

            assertThat(revisions).hasSize(2)
            assertThat(revisions[0].revisionNumber).isEqualTo(1)
            // The envelope carries no timestamp, which must not fail decoding.
            assertThat(revisions[0].revisionTimestamp).isNull()
            assertThat(
                revisions[1]
                    .revision!!
                    .get(1)
                    .get("a")
                    .asInt(),
            ).isEqualTo(99)
        }

        @Test
        @DisplayName("KC-TYP-05: a fused member's value is a bare array of child nodes")
        fun metadataTree() {
            server.enqueue(json(METADATA_BODY))
            val node = resource().readMetadata()

            assertThat(node.metadata.nodeKey).isEqualTo(1L)
            assertThat(node.metadata.type).isEqualTo(NodeType.OBJECT)
            assertThat(node.metadata.hash).isEqualTo("fb116d9324ebd299")
            assertThat(node.metadata.hashAsLong()).isEqualTo(-355382416838503783L)
            assertThat(node.metadata.childCount).isEqualTo(1L)
            val member = node.children().single()
            assertThat(member.key).isEqualTo("o")
            assertThat(member.metadata.type).isEqualTo(NodeType.OBJECT_NAMED_OBJECT)
            assertThat(member.value.isArray).isTrue()
            assertThat(
                member
                    .children()
                    .single()
                    .metadata.type,
            ).isEqualTo(NodeType.OBJECT_NAMED_NUMBER)
            assertThat(member.children().single().children()).isEmpty()
        }

        @Test
        @DisplayName("KC-RES-07: POST update carries the database segment, insert and If-Match")
        fun updatePathAndPrecondition() {
            server.enqueue(json("[]"))
            resource().update(
                nodeId = 2L,
                data = """{"a":99}""",
                insert = InsertPosition.AS_RIGHT_SIBLING,
                ifMatch = 1835046745825206430L,
            )

            val request = nextRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(request.url.queryParameter("nodeId")).isEqualTo("2")
            assertThat(request.url.queryParameter("insert")).isEqualTo("asRightSibling")
            assertThat(request.headers["If-Match"]).isEqualTo("1835046745825206430")
            assertThat(request.headers["ETag"]).isNull()
            assertThat(request.bodyAsString()).isEqualTo("""{"a":99}""")
        }

        @Test
        @DisplayName("KC-RES-07: every JSON insertion mode is sent under its server spelling")
        fun insertionModes() {
            mapOf(
                InsertPosition.AS_FIRST_CHILD to "asFirstChild",
                InsertPosition.AS_LEFT_SIBLING to "asLeftSibling",
                InsertPosition.AS_RIGHT_SIBLING to "asRightSibling",
            ).forEach { (position, wireValue) ->
                server.enqueue(json("[]"))
                resource().update(nodeId = 2L, data = "1", insert = position, ifMatch = 1L)
                assertThat(nextRequest().url.queryParameter("insert")).isEqualTo(wireValue)
            }
        }

        @Test
        @DisplayName("KC-RES-07: the JSON pipeline has no replace mode, and the client says so")
        fun jsonHasNoReplaceMode() {
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    resource().update(nodeId = 2L, data = "1", insert = InsertPosition.REPLACE, ifMatch = 1L)
                }
            assertThat(failure.message!!).contains("replace json value of")
            assertThat(server.requestCount).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-RES-07: the XML pipeline does accept replace")
        fun xmlAcceptsReplaceMode() {
            server.enqueue(json(""))
            resource(type = DbType.XML).update(nodeId = 2L, data = "<a/>", insert = InsertPosition.REPLACE, ifMatch = 1L)

            assertThat(nextRequest().url.queryParameter("insert")).isEqualTo("replace")
        }

        @Test
        @DisplayName("KC-RES-08: an unknown precondition is fetched with HEAD before the update")
        fun updateFetchesHash() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "42")
                    .build(),
            )
            server.enqueue(json("[]"))
            resource().update(nodeId = 2L, data = "1", insert = InsertPosition.AS_FIRST_CHILD)

            val head = nextRequest()
            assertThat(head.method).isEqualTo("HEAD")
            assertThat(head.url.queryParameter("nodeId")).isEqualTo("2")
            assertThat(nextRequest().headers["If-Match"]).isEqualTo("42")
        }

        @Test
        @DisplayName("KC-RES-08: a hash-free resource is updated without an If-Match header")
        fun updateWithoutHash() {
            server.enqueue(MockResponse.Builder().code(200).build())
            server.enqueue(json("[]"))
            resource().update(nodeId = 2L, data = "1", insert = InsertPosition.AS_FIRST_CHILD)

            nextRequest()
            assertThat(nextRequest().headers["If-Match"]).isNull()
        }

        @Test
        @DisplayName("KC-RES-07: commit metadata is sent with an update")
        fun updateCommitMetadata() {
            server.enqueue(json("[]"))
            resource().update(
                nodeId = 2L,
                data = "1",
                insert = InsertPosition.AS_FIRST_CHILD,
                ifMatch = 1L,
                commitMessage = "patch",
                commitTimestamp = Instant.parse("2024-01-09T15:30:00Z"),
            )

            val url = nextRequest().url
            assertThat(url.queryParameter("commitMessage")).isEqualTo("patch")
            assertThat(url.queryParameter("commitTimestamp")).isEqualTo("2024-01-09T15:30:00Z")
        }

        @Test
        @DisplayName("KC-RES-09: DELETE carries the database segment, and the node id when given")
        fun deleteSubtree() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "42")
                    .build(),
            )
            server.enqueue(MockResponse.Builder().code(204).build())
            resource().delete(nodeId = 3L)

            nextRequest()
            val request = nextRequest()
            assertThat(request.method).isEqualTo("DELETE")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(request.url.queryParameter("nodeId")).isEqualTo("3")
            assertThat(request.headers["If-Match"]).isEqualTo("42")
        }

        @Test
        @DisplayName("KC-RES-09: deleting the whole resource sends no nodeId and no precondition")
        fun deleteResource() {
            server.enqueue(MockResponse.Builder().code(204).build())
            resource().delete()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("DELETE")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(request.url.queryParameter("nodeId")).isNull()
            assertThat(request.headers["If-Match"]).isNull()
            assertThat(server.requestCount).isEqualTo(1)
        }

        @Test
        @DisplayName("KC-RES-02: HEAD is used for the existence check")
        fun resourceExists() {
            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(resource().exists()).isTrue()

            val request = nextRequest()
            assertThat(request.method).isEqualTo("HEAD")
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES")
        }

        @Test
        @DisplayName("KC-RES-02: a 404 from HEAD means the resource does not exist")
        fun resourceDoesNotExist() {
            server.enqueue(MockResponse.Builder().code(404).build())
            assertThat(resource().exists()).isFalse()
        }

        @Test
        @DisplayName("KC-RES-12: a resource-scoped query goes in the query parameter")
        fun resourceScopedQuery() {
            server.enqueue(json("""{"rest":[]}"""))
            resource().query(".a", startResultSeqIndex = 0, endResultSeqIndex = 9)

            val url = nextRequest().url
            assertThat(url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(url.queryParameter("query")).isEqualTo(".a")
            assertThat(url.queryParameter("startResultSeqIndex")).isEqualTo("0")
            assertThat(url.queryParameter("endResultSeqIndex")).isEqualTo("9")
        }
    }

    // ---------------------------------------------------------- versioning ---

    @Nested
    @DisplayName("versioning endpoints")
    inner class Versioning {
        @Test
        @DisplayName("KC-HIS-01: history always asks for application/json, even for an XML database")
        fun historyAcceptHeader() {
            server.enqueue(json(HISTORY_BODY))
            resource(type = DbType.XML).history()

            val request = nextRequest()
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES/history")
            assertThat(request.headers["Accept"]).isEqualTo("application/json")
        }

        @Test
        @DisplayName("KC-HIS-02: a history item binds revision, not revisionNumber")
        fun historyItemFields() {
            server.enqueue(json(HISTORY_BODY))
            val history = resource().history()

            assertThat(history).hasSize(2)
            assertThat(history[0].revision).isEqualTo(2)
            assertThat(history[0].author).isEqualTo("admin")
            assertThat(history[0].commitMessage).isEqualTo("fix prices")
            assertThat(history[0].revisionTimestamp).isEqualTo(Instant.parse("2024-01-10T08:00:00.000000Z"))
            assertThat(history[1].commitMessage).isEqualTo("")
        }

        @Test
        @DisplayName("KC-HIS-03: history pagination uses camelCase revisions / startRevision / endRevision")
        fun historyPagination() {
            server.enqueue(json(HISTORY_BODY))
            resource().history(revisions = 2)
            assertThat(nextRequest().url.queryParameter("revisions")).isEqualTo("2")

            server.enqueue(json(HISTORY_BODY))
            resource().history(startRevision = 1, endRevision = 2)
            val url = nextRequest().url
            assertThat(url.queryParameter("startRevision")).isEqualTo("1")
            assertThat(url.queryParameter("endRevision")).isEqualTo("2")
        }

        @Test
        @DisplayName("KC-HIS-03: half a history range is rejected before the request goes out")
        fun historyRangeNeedsBothBounds() {
            assertThrows(IllegalArgumentException::class.java) { resource().history(startRevision = 1) }
            assertThrows(IllegalArgumentException::class.java) { resource().history(endRevision = 2) }
            assertThrows(IllegalArgumentException::class.java) {
                resource().history(revisions = 1, startRevision = 1, endRevision = 2)
            }
            assertThat(server.requestCount).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-DIF-01: diff sends first-revision and second-revision, and nothing else")
        fun diffRevisionParameters() {
            server.enqueue(json(DIFF_BODY))
            resource().diff(firstRevision = 1, secondRevision = 2)

            val request = nextRequest()
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES/diff")
            assertThat(request.url.queryParameter("first-revision")).isEqualTo("1")
            assertThat(request.url.queryParameter("second-revision")).isEqualTo("2")
            assertThat(request.url.queryParameterNames).doesNotContain("end-revision")
            assertThat(request.url.queryParameterNames).doesNotContain("first-revision-timestamp")
            assertThat(request.url.queryParameterNames).doesNotContain("end-revision-timestamp")
            assertThat(request.headers["Accept"]).isEqualTo("application/json")
        }

        @Test
        @DisplayName("KC-DIF-01: the 1 <= first < second constraint is checked before the request")
        fun diffRevisionConstraint() {
            assertThrows(IllegalArgumentException::class.java) { resource().diff(firstRevision = 0, secondRevision = 2) }
            assertThrows(IllegalArgumentException::class.java) { resource().diff(firstRevision = 2, secondRevision = 2) }
            assertThrows(IllegalArgumentException::class.java) { resource().diff(firstRevision = 3, secondRevision = 2) }
            assertThat(server.requestCount).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-DIF-02: diff takes startNodeKey, maxDepth and include-data")
        fun diffOptionalParameters() {
            server.enqueue(json(DIFF_BODY))
            resource().diff(firstRevision = 1, secondRevision = 2, startNodeKey = 4L, maxDepth = 2L, includeData = true)

            val url = nextRequest().url
            assertThat(url.queryParameter("startNodeKey")).isEqualTo("4")
            assertThat(url.queryParameter("maxDepth")).isEqualTo("2")
            assertThat(url.queryParameter("include-data")).isEqualTo("true")
        }

        @Test
        @DisplayName("KC-DIF-03: the diff envelope decodes into a typed result")
        fun diffEnvelope() {
            server.enqueue(json(DIFF_BODY))
            val diff = resource().diff(firstRevision = 1, secondRevision = 2)

            assertThat(diff.database).isEqualTo("mydb")
            assertThat(diff.resource).isEqualTo("myresource")
            assertThat(diff.oldRevision).isEqualTo(1)
            assertThat(diff.newRevision).isEqualTo(2)
            assertThat(diff.diffs).hasSize(1)
            val insert = diff.diffs[0].insert
            assertThat(insert).isNotNull()
            assertThat(insert!!.nodeKey).isEqualTo(10L)
            assertThat(insert.insertPositionNodeKey).isEqualTo(2L)
            assertThat(insert.insertPosition).isEqualTo(InsertPosition.AS_RIGHT_SIBLING)
            assertThat(insert.type).isEqualTo(DataType.JSON_FRAGMENT)
            assertThat(insert.path).isEqualTo("/[1]")
            assertThat(diff.diffs[0].delete).isNull()
        }

        @Test
        @DisplayName("KC-DIF-03, KC-TYP-04: delete, update and replace entries decode too")
        fun diffOperationKinds() {
            server.enqueue(json(DIFF_BODY_ALL_KINDS))
            val operations = resource().diff(firstRevision = 1, secondRevision = 2).diffs

            assertThat(operations).hasSize(3)
            assertThat(operations[0].delete!!.nodeKey).isEqualTo(5L)
            assertThat(operations[1].update!!.type).isEqualTo(DataType.STRING)
            assertThat(operations[1].update!!.value!!.asText()).isEqualTo("new")
            assertThat(operations[2].replace!!.oldNodeKey).isEqualTo(7L)
            assertThat(operations[2].replace!!.newNodeKey).isEqualTo(11L)
        }

        @Test
        @DisplayName("KC-PS-01: pathSummary decodes its entries and takes an optional revision")
        fun pathSummary() {
            server.enqueue(json(PATH_SUMMARY_BODY))
            val summary = resource().pathSummary(revision = 2)

            val request = nextRequest()
            assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES/pathSummary")
            assertThat(request.url.queryParameter("revision")).isEqualTo("2")
            assertThat(request.headers["Accept"]).isEqualTo("application/json")
            assertThat(summary).hasSize(2)
            assertThat(summary[0].nodeKey).isEqualTo(1L)
            assertThat(summary[0].path).isEqualTo("/[]")
            assertThat(summary[0].references).isEqualTo(1)
            assertThat(summary[0].level).isEqualTo(1)
        }
    }

    // -------------------------------------------------------------- errors ---

    @Nested
    @DisplayName("errors")
    inner class Errors {
        @Test
        @DisplayName("KC-ERR-01: the error envelope reaches the caller as status plus message")
        fun errorEnvelope() {
            server.enqueue(error(400, """{"statusCode":400,"message":"revision 99 out of range [1, 4]"}"""))
            val failure = assertThrows(SirixBadRequestException::class.java) { resource().read() }

            assertThat(failure.statusCode).isEqualTo(400)
            assertThat(failure.serverMessage).isEqualTo("revision 99 out of range [1, 4]")
            assertThat(failure.message!!).contains("revision 99 out of range")
        }

        @Test
        @DisplayName("KC-ERR-02: each documented status maps to its own type")
        fun statusTypes() {
            listOf(
                401 to SirixUnauthorizedException::class.java,
                403 to SirixForbiddenException::class.java,
                404 to SirixNotFoundException::class.java,
                500 to SirixServerException::class.java,
            ).forEach { (status, type) ->
                server.enqueue(error(status, """{"statusCode":$status,"message":"nope"}"""))
                assertThrows(type) { resource().read() }
            }
        }

        @Test
        @DisplayName("KC-ERR-03: an empty 404 body still produces a typed failure")
        fun emptyNotFoundBody() {
            server.enqueue(MockResponse.Builder().code(404).build())
            val failure =
                assertThrows(SirixNotFoundException::class.java) {
                    sirix().database(DB, DbType.JSON).listResources()
                }

            assertThat(failure.statusCode).isEqualTo(404)
            assertThat(failure.serverMessage).isNull()
        }

        @Test
        @DisplayName("KC-ERR-03: a non-JSON error body is carried through as-is")
        fun nonJsonErrorBody() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(502)
                    .body("<html>gateway</html>")
                    .build(),
            )
            val failure = assertThrows(SirixServerException::class.java) { resource().read() }

            assertThat(failure.serverMessage).isNull()
            assertThat(failure.responseBody).isEqualTo("<html>gateway</html>")
        }

        @Test
        @DisplayName("KC-ERR-01: an undecodable success body is a decoding failure, not a silent empty result")
        fun undecodableBody() {
            server.enqueue(json("""{"unexpected":true}"""))
            assertThrows(SirixResponseDecodingException::class.java) { resource().history() }
        }
    }

    // --------------------------------------------------------------- types ---

    @Nested
    @DisplayName("types")
    inner class TypeMapping {
        @Test
        @DisplayName("KC-TYP-03: the hex metadata hash converts to the decimal ETag value")
        fun hashEncodings() {
            assertThat(NodeHash.fromHex("62828fc7bc621621")).isEqualTo(7098394050711131681L)
            assertThat(NodeHash.toHex(7098394050711131681L)).isEqualTo("62828fc7bc621621")
            // The hex form is unsigned, so this one does not fit a signed parse.
            assertThat(NodeHash.fromHex("fb116d9324ebd299")).isEqualTo(-355382416838503783L)
            assertThat(NodeHash.toHex(-355382416838503783L)).isEqualTo("fb116d9324ebd299")
            // Leading zeros are significant on the way back out.
            assertThat(NodeHash.toHex(NodeHash.fromHex("0b05679a83a126d4"))).isEqualTo("0b05679a83a126d4")
        }

        @Test
        @DisplayName("KC-TYP-03: a value that is not a node hash is rejected clearly")
        fun invalidHash() {
            assertThrows(IllegalArgumentException::class.java) { NodeHash.fromHex("not-a-hash") }
        }

        @Test
        @DisplayName("KC-TYP-04: diff value types and insert positions map to their wire spellings")
        fun diffValueTypes() {
            assertThat(DataType.fromWire("jsonFragment")).isEqualTo(DataType.JSON_FRAGMENT)
            assertThat(DataType.fromWire("null")).isEqualTo(DataType.NULL)
            assertThat(DataType.NUMBER.toWire()).isEqualTo("number")
            assertThrows(IllegalArgumentException::class.java) { DataType.fromWire("fragment") }

            assertThat(InsertPosition.fromWire("asFirstChild")).isEqualTo(InsertPosition.AS_FIRST_CHILD)
            assertThat(InsertPosition.fromWire("ASRIGHTSIBLING")).isEqualTo(InsertPosition.AS_RIGHT_SIBLING)
            assertThat(InsertPosition.AS_LEFT_SIBLING.toWire()).isEqualTo("asLeftSibling")
            assertThrows(IllegalArgumentException::class.java) { InsertPosition.fromWire("before") }
        }

        @Test
        @DisplayName("KC-TYP-01: a node key beyond Int range survives the round trip")
        fun nodeKeysAreLongs() {
            val beyondInt = 5_000_000_000L
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "7")
                    .build(),
            )
            server.enqueue(json("[]"))
            resource().update(nodeId = beyondInt, data = "1", insert = InsertPosition.AS_FIRST_CHILD)

            assertThat(nextRequest().url.queryParameter("nodeId")).isEqualTo("5000000000")
            assertThat(nextRequest().url.queryParameter("nodeId")).isEqualTo("5000000000")

            server.enqueue(json("""{"pathSummary":[{"nodeKey":5000000000,"path":"/[]","references":1,"level":1}]}"""))
            assertThat(resource().pathSummary().single().nodeKey).isEqualTo(beyondInt)
        }

        @Test
        @DisplayName("KC-TYP-02: the fused object-member kinds decode, and an unknown kind does not fail")
        fun nodeKinds() {
            assertThat(NodeType.fromWire("OBJECT_NAMED_STRING")).isEqualTo(NodeType.OBJECT_NAMED_STRING)
            assertThat(NodeType.fromWire("OBJECT_NAMED_ARRAY")).isEqualTo(NodeType.OBJECT_NAMED_ARRAY)
            assertThat(NodeType.fromWire("NUMBER_VALUE")).isEqualTo(NodeType.NUMBER_VALUE)
            assertThat(NodeType.fromWire("OBJECT_KEY")).isEqualTo(NodeType.OBJECT_KEY)
            assertThat(NodeType.fromWire("SOMETHING_NEW")).isEqualTo(NodeType.UNKNOWN)
        }

        @Test
        @DisplayName("KC-SRV-01: a database type is read from its lowercase wire name only")
        fun databaseTypeMapping() {
            assertThat(DbType.fromWire("json")).isEqualTo(DbType.JSON)
            assertThat(DbType.fromWire("XML")).isEqualTo(DbType.XML)
            assertThat(DbType.JSON.toWire()).isEqualTo("json")
            assertThat(DbType.JSON.mediaType).isEqualTo("application/json")
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("yaml") }
        }
    }

    // ----------------------------------------------------------- json store ---

    @Nested
    @DisplayName("JSONiq store helpers")
    inner class Store {
        @Test
        @DisplayName("KC-STO-01: a single quote in a payload cannot terminate the JSONiq literal")
        fun quotesAreEscaped() {
            server.enqueue(json(""))
            store().insertOne("""{"name":"it's"}""")

            val query = nextRequest().queryText()
            assertThat(query).contains("""jn:parse('{"name":"it''s"}')""")
        }

        @Test
        @DisplayName("KC-STO-01: a single quote in a database or resource name is escaped too")
        fun namesAreEscaped() {
            server.enqueue(json(""))
            store(dbName = "it's", resourceName = "a'b").insertOne("""{"a":1}""")

            val query = nextRequest().queryText()
            assertThat(query).contains("""jn:doc('it''s','a''b')""")
        }

        @Test
        @DisplayName("KC-STO-01: the escape is the one XQuery defines for a single-quoted literal")
        fun literalEscaping() {
            assertThat(JsonStore.jsoniqLiteral("plain")).isEqualTo("'plain'")
            assertThat(JsonStore.jsoniqLiteral("it's")).isEqualTo("'it''s'")
            assertThat(JsonStore.jsoniqLiteral("''")).isEqualTo("''''''")
        }

        @Test
        @DisplayName("KC-STO-02: deleteFieldsByKey iterates the field list it declares")
        fun deleteFieldsUsesDeclaredVariable() {
            server.enqueue(json(""))
            store().deleteFieldsByKey(3L, listOf("a", "b"))

            val query = nextRequest().queryText()
            assertThat(query).contains("let \$fields :=")
            assertThat(query).doesNotContain("let \$update :=")
            assertThat(query).contains("for \$i in \$fields")
        }

        @Test
        @DisplayName("KC-STO-02: deleteFields declares the list it iterates per matched record")
        fun deleteFieldsByQueryUsesDeclaredVariable() {
            server.enqueue(json(""))
            store().deleteFields("""{"a":1}""", listOf("b"))

            val query = nextRequest().queryText()
            assertThat(query).contains("let \$fields :=")
            assertThat(query).contains("for \$i in \$fields return delete json \$rec.\$i")
        }

        @Test
        @DisplayName("KC-STO-01: the record store appends through POST / as an updating query")
        fun insertGoesThroughQueryEndpoint() {
            server.enqueue(json(""))
            store(root = ".records").insertOne("""{"a":1}""")

            val request = nextRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.url.encodedPath).isEqualTo("/")
            assertThat(request.queryText()).contains("into jn:doc('$DB','$RES').records")
        }

        @Test
        @DisplayName("KC-RES-10: the JSONiq time-travel helpers decode revision coordinates")
        fun historyHelpersDecode() {
            server.enqueue(json(ITEM_HISTORY_BODY))
            val revisions = store().historyRevision(2L)

            assertThat(revisions).hasSize(2)
            assertThat(revisions[0].revisionNumber).isEqualTo(1)
            assertThat(revisions[0].revisionTimestamp).isEqualTo(Instant.parse("2026-12-04T06:42:45.221363Z"))
            assertThat(revisions[1].revision!!.get("a").asInt()).isEqualTo(2)
            val url = nextRequest().url
            assertThat(url.encodedPath).isEqualTo("/$DB/$RES")
            assertThat(url.queryParameter("query")!!).contains("sdb:item-history")
        }

        @Test
        @DisplayName("KC-STO-01: the subtree-revision helper sends a complete query, not a placeholder")
        fun subtreeRevisionQueryIsComplete() {
            server.enqueue(json("""{"rest":[]}"""))
            store().historySubtreeRevision(2L)

            val query = nextRequest().url.queryParameter("query")!!
            assertThat(query).doesNotContain("{revision_data}")
            assertThat(query).contains("\"revisionNumber\": sdb:revision(\$rev)")
            // A stray quote used to terminate the FLWOR expression mid-clause.
            assertThat(query).doesNotContain("jn:all-times(\$node)\"")
        }

        @Test
        @DisplayName("KC-DB-02: a JSON store needs a JSON database")
        fun jsonStoreNeedsJsonDatabase() {
            assertThrows(IllegalArgumentException::class.java) {
                sirix().database(DB, DbType.XML).getJsonStore(RES)
            }
        }
    }

    private fun RecordedRequest.bodyAsString(): String = body?.utf8() ?: ""

    private fun RecordedRequest.queryText(): String = MAPPER.readTree(bodyAsString()).get("query").asText()

    private companion object {
        const val USER = "admin"
        const val PASSWORD = "secret"
        const val DB = "mydb"
        const val RES = "myresource"

        val MAPPER = ObjectMapper()

        /**
         * A call that waits forever is a test that hangs. The fixture enqueues
         * exactly the responses the call under test should consume, so anything
         * that asks for one more must fail fast rather than block — which also
         * keeps mutation testing finite, since a surviving-by-timeout mutant
         * tells us nothing.
         */
        val HTTP: OkHttpClient =
            OkHttpClient
                .Builder()
                .callTimeout(2, TimeUnit.SECONDS)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()

        const val TOKEN_KEYCLOAK =
            """{"access_token":"keycloak-access-token","token_type":"Bearer","expires_in":300,""" +
                """"refresh_token":"keycloak-refresh-token","refresh_expires_in":1800,"scope":"profile email"}"""

        const val TOKEN_AUTH_MODE_NONE =
            """{"access_token":"auth-mode-none","token_type":"Bearer",""" +
                """"sub":"00000000-0000-0000-0000-000000000000","preferred_username":"admin"}"""

        /** `expires_in: 0` is already inside the renewal leeway, so the next call must renew. */
        const val TOKEN_ALREADY_EXPIRED =
            """{"access_token":"expiring-token","token_type":"Bearer","expires_in":0,""" +
                """"refresh_token":"first-refresh-token"}"""

        const val TOKEN_EXPIRED_NO_REFRESH =
            """{"access_token":"expiring-token","token_type":"Bearer","expires_in":0}"""

        const val HISTORY_BODY =
            """{"history":[""" +
                """{"revision":2,"revisionTimestamp":"2024-01-10T08:00:00.000000Z","author":"admin","commitMessage":"fix prices"},""" +
                """{"revision":1,"revisionTimestamp":"2024-01-09T15:30:00.000000Z","author":"admin","commitMessage":""}]}"""

        const val DIFF_BODY =
            """{"database":"mydb","resource":"myresource","old-revision":1,"new-revision":2,"diffs":[""" +
                """{"insert":{"nodeKey":10,"insertPositionNodeKey":2,"insertPosition":"asRightSibling",""" +
                """"path":"/[1]","type":"jsonFragment"}}]}"""

        const val DIFF_BODY_ALL_KINDS =
            """{"database":"mydb","resource":"myresource","old-revision":1,"new-revision":2,"diffs":[""" +
                """{"delete":{"nodeKey":5,"depth":2}},""" +
                """{"update":{"nodeKey":6,"type":"string","value":"new"}},""" +
                """{"replace":{"oldNodeKey":7,"newNodeKey":11,"type":"jsonFragment"}}]}"""

        const val PATH_SUMMARY_BODY =
            """{"pathSummary":[{"nodeKey":1,"path":"/[]","references":1,"level":1},""" +
                """{"nodeKey":2,"path":"/[]/a","references":5,"level":2}]}"""

        const val MULTI_REVISION_BODY =
            """{"sirix":[{"revisionNumber":1,"revision":[{"a":1},{"a":2}]},""" +
                """{"revisionNumber":2,"revision":[{"a":1},{"a":99}]}]}"""

        const val METADATA_BODY =
            """{"metadata":{"nodeKey":1,"hash":"fb116d9324ebd299","type":"OBJECT","descendantCount":2,"childCount":1},""" +
                """"value":[{"key":"o","metadata":{"nodeKey":2,"hash":"bc43ab2144f55610",""" +
                """"type":"OBJECT_NAMED_OBJECT","childCount":1},"value":[{"key":"k",""" +
                """"metadata":{"nodeKey":3,"type":"OBJECT_NAMED_NUMBER"},"value":1}]}]}"""

        const val ITEM_HISTORY_BODY =
            """{"rest":[{"revisionNumber":1,"revisionTimestamp":"2026-12-04T06:42:45.221363Z","revision":{"a":1}},""" +
                """{"revisionNumber":2,"revisionTimestamp":"2026-12-04T06:43:00.409024Z","revision":{"a":2}}]}"""

        fun json(body: String): MockResponse =
            MockResponse
                .Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(body)
                .build()

        fun error(
            code: Int,
            body: String,
        ): MockResponse =
            MockResponse
                .Builder()
                .code(code)
                .addHeader("Content-Type", "application/json")
                .body(body)
                .build()
    }
}
