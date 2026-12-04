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
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private fun retryingHttp(): OkHttpClient =
        HTTP
            .newBuilder()
            .dns { List(2) { InetAddress.getLoopbackAddress() } }
            .fastFallback(false)
            .build()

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
            assertThat(principal.size()).isEqualTo(2)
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

            // And a credentialed one does not claim to be anonymous: that flag
            // is what decides whether a token is fetched at all.
            server.enqueue(json(TOKEN_KEYCLOAK))
            val credentialed = AuthenticationManager(USER, PASSWORD, client())
            assertThat(credentialed.isAnonymous).isFalse()
            assertThat(credentialed.getAccessToken()).isEqualTo("keycloak-access-token")
            assertThat(nextRequest().url.encodedPath).isEqualTo("/token")
        }

        @Test
        @DisplayName("KC-AUTH-06: logging out an anonymous or unused session sends nothing")
        fun logoutWithoutASession() {
            AuthenticationManager.anonymous().logout()
            AuthenticationManager(USER, PASSWORD, client()).logout()

            assertThat(server.requestCount).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-AUTH-07: the renewal leeway retires a token that would expire in flight")
        fun renewalLeewayBoundary() {
            val now = Instant.parse("2024-01-10T08:00:00Z")

            fun usableWith(expiresIn: Long) =
                TokenResponse(accessToken = "t", expiresIn = expiresIn)
                    .toAccessToken(now)
                    .isUsableAt(now)

            // The leeway is 5 seconds: shorter than one round trip is not
            // usable, because the token would expire on the way out.
            assertThat(usableWith(4)).isFalse()
            assertThat(usableWith(5)).isFalse()
            assertThat(usableWith(6)).isTrue()
            // No expiry at all means the server never said it expires.
            assertThat(TokenResponse(accessToken = "t").toAccessToken(now).isUsableAt(now)).isTrue()
        }

        @Test
        @DisplayName("KC-AUTH-08: logout retains only the working token pair")
        fun logoutPayloadFields() {
            server.enqueue(json(TOKEN_KEYCLOAK))
            val full = client().authenticate(USER, PASSWORD).logoutPayload()
            nextRequest()
            assertThat(full).isEqualTo(
                mapOf("principal" to mapOf("access-token" to "keycloak-access-token", "refresh-token" to "keycloak-refresh-token")),
            )
            server.enqueue(json(TOKEN_AUTH_MODE_NONE))
            val sparse = client().authenticate(USER, PASSWORD).logoutPayload()
            nextRequest()
            assertThat(sparse).isEqualTo(mapOf("principal" to mapOf("access-token" to "auth-mode-none")))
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
            assertThat(request.url.queryParameter("withMetaData")).isEqualTo("true")
            assertThat(request.url.queryParameter("nextTopLevelNodes")).isEqualTo("2")

            // A short page is the last one, so the loop ends.
            server.enqueue(json("""{"value":[{"metadata":{"nodeKey":6},"value":{"a":3}}]}"""))
            val last = resource().readRecordPage(nextTopLevelNodes = 2, startNodeKey = 4L)

            assertThat(last.records).hasSize(1)
            assertThat(last.nextStartNodeKey).isNull()
            assertThat(nextRequest().url.queryParameter("startNodeKey")).isEqualTo("4")
        }

        @Test
        @DisplayName("KC-RES-11: record pages preserve empty and nested container types")
        fun recordPageContainers() {
            val body =
                """{"value":[
                    {"metadata":{"nodeKey":2,"type":"OBJECT"},"value":{}},
                    {"metadata":{"nodeKey":3,"type":"ARRAY"},"value":[]},
                    {"metadata":{"nodeKey":4,"type":"OBJECT"},"value":[
                        {"key":"nested","metadata":{"nodeKey":5,"type":"OBJECT_NAMED_OBJECT"},"value":[{}]},
                        {"key":"array","metadata":{"nodeKey":6,"type":"OBJECT_NAMED_ARRAY"},"value":[]}]}]}"""
            for (cursor in listOf(null, 1L)) {
                server.enqueue(json(body))
                val page = resource().readRecordPage(3, startNodeKey = cursor)
                assertThat(page.values()).isEqualTo(MAPPER.readTree("""[{},[],{"nested":{},"array":[]}]""").toList())
                assertThat(page.nextStartNodeKey).isEqualTo(4L)
                assertThat(nextRequest().url.queryParameter("withMetaData")).isEqualTo("true")
            }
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
                        {"key":"empty","metadata":{"nodeKey":7,"type":"OBJECT_NAMED_OBJECT"},"value":[{}]}]}]}"""
            server.enqueue(json(body))

            val document = resource().readMetadata().toDocument()

            assertThat(MAPPER.writeValueAsString(document))
                .isEqualTo("""[{"a":1,"tags":["x","y"],"empty":{}}]""")
            nextRequest()
        }

        @Test
        @DisplayName("KC-TYP-05: an array of unnamed members unwraps to an array, a scalar to itself")
        fun metadataUnwrapsEachContainerKind() {
            // The server distinguishes the two containers only by whether its
            // members carry a key, so each branch needs its own case.
            server.enqueue(
                json(
                    """{"metadata":{"nodeKey":1,"type":"ARRAY"},"value":[
                        {"metadata":{"nodeKey":2,"type":"NUMBER_VALUE"},"value":1},
                        {"metadata":{"nodeKey":3,"type":"STRING_VALUE"},"value":"two"}]}""",
                ),
            )
            assertThat(MAPPER.writeValueAsString(resource().readMetadata().toDocument()))
                .isEqualTo("""[1,"two"]""")
            nextRequest()

            server.enqueue(json("""{"metadata":{"nodeKey":2,"type":"NUMBER_VALUE"},"value":42}"""))
            assertThat(MAPPER.writeValueAsString(resource().readMetadata().toDocument())).isEqualTo("42")
            nextRequest()

            server.enqueue(json("""{"metadata":{"nodeKey":1,"type":"OBJECT"},"value":[]}"""))
            assertThat(MAPPER.writeValueAsString(resource().readMetadata().toDocument())).isEqualTo("{}")
            nextRequest()

            server.enqueue(json("""{"metadata":{"nodeKey":1,"type":"ARRAY"},"value":[]}"""))
            assertThat(MAPPER.writeValueAsString(resource().readMetadata().toDocument())).isEqualTo("[]")
            nextRequest()
        }

        @Test
        @DisplayName("KC-RES-11: a page's records unwrap to the documents they describe")
        fun recordPageValues() {
            server.enqueue(
                json(
                    """{"metadata":{"nodeKey":1},"value":[
                        {"metadata":{"nodeKey":2},"value":[{"key":"a","metadata":{"nodeKey":3},"value":1}]}]}""",
                ),
            )
            val page = resource().readRecordPage(nextTopLevelNodes = 2)

            assertThat(MAPPER.writeValueAsString(page.values())).isEqualTo("""[{"a":1}]""")
            nextRequest()
        }

        @Test
        @DisplayName("KC-TYP-05: without the node type an empty container cannot be told apart, and stays an array")
        fun metadataUnwrapsWithoutTypes() {
            server.enqueue(json("""{"metadata":{"nodeKey":1},"value":[{"key":"a","metadata":{"nodeKey":2},"value":[]}]}"""))

            val document = resource().readMetadata(metadataType = MetadataType.KEY).toDocument()

            assertThat(MAPPER.writeValueAsString(document)).isEqualTo("""{"a":[]}""")
            nextRequest()

            // The live serializer uses a bare object marker for an empty
            // fused object member, including when its type is not requested.
            server.enqueue(json("""{"metadata":{"nodeKey":1},"value":[{"key":"a","metadata":{"nodeKey":2},"value":[{}]}]}"""))
            val explicitObject = resource().readMetadata(metadataType = MetadataType.KEY)
            assertThat(explicitObject.children().single().children()).isEmpty()
            assertThat(MAPPER.writeValueAsString(explicitObject.toDocument())).isEqualTo("""{"a":{}}""")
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
        @DisplayName("KC-RES-10: a one-revision numeric range preserves every document shape")
        fun singleRevisionRanges() {
            val documents =
                listOf(
                    """{"a":1}""",
                    """[{"a":1}]""",
                    "42",
                    "null",
                    """{"sirix":[{"revisionNumber":99,"revision":{"a":"document data"}}],"revisionNumber":88}""",
                )
            for (document in documents) {
                server.enqueue(json(document))
                val revisions = resource().readRevisions(Revision.of(1), Revision.of(1))
                assertThat(revisions).isEqualTo(listOf(RevisionData(1, revision = MAPPER.readTree(document))))
                val request = nextRequest()
                assertThat(request.url.queryParameter("start-revision")).isEqualTo("1")
                assertThat(request.url.queryParameter("end-revision")).isEqualTo("1")
            }
        }

        @Test
        @DisplayName("KC-RES-10: timestamp ranges use server coordinates to identify a single revision")
        fun timestampRangesResolveToSingleRevision() {
            val first = Instant.parse("2024-01-09T15:30:01Z")
            val last = first.plusSeconds(5)
            val document = """{"sirix":[{"revisionNumber":99,"revision":null}],"a":1}"""
            for (to in listOf(first, last)) {
                server.enqueue(json("""{"rest":[2]}"""))
                if (to != first) server.enqueue(json("""{"rest":[2]}"""))
                server.enqueue(json(document))
                val revisions = resource().readRevisions(Revision.at(first), Revision.at(to))
                assertThat(revisions).isEqualTo(listOf(RevisionData(2, revision = MAPPER.readTree(document))))
                val startQuery = nextRequest().url
                assertThat(startQuery.queryParameter("revision-timestamp")).isEqualTo(first.toString())
                assertThat(startQuery.queryParameter("query")).isEqualTo("sdb:revision(\$\$)")
                if (to != first) {
                    val endQuery = nextRequest().url
                    assertThat(endQuery.queryParameter("revision-timestamp")).isEqualTo(to.toString())
                    assertThat(endQuery.queryParameter("query")).isEqualTo("sdb:revision(\$\$)")
                }
                val read = nextRequest().url
                assertThat(read.queryParameter("start-revision")).isEqualTo("2")
                assertThat(read.queryParameter("end-revision")).isEqualTo("2")
                assertThat(read.queryParameter("query")).isNull()
            }
        }

        @Test
        @DisplayName("KC-RES-10: timestamp and mixed-selector ranges retain multiple revisions")
        fun resolvedMultiRevisionRanges() {
            val first = Instant.parse("2024-01-09T15:30:00Z")
            val last = Instant.parse(TIMESTAMP)
            val ranges =
                listOf(
                    Revision.at(first) to Revision.at(last),
                    Revision.of(1) to Revision.at(last),
                    Revision.at(first) to Revision.of(2),
                )
            for ((from, to) in ranges) {
                if (from.revisionTimestamp != null) server.enqueue(json("""{"rest":[1]}"""))
                if (to.revisionTimestamp != null) server.enqueue(json("""{"rest":[2]}"""))
                server.enqueue(json(MULTI_REVISION_BODY))
                val revisions = resource().readRevisions(from, to)
                assertThat(revisions.map { it.revisionNumber }).isEqualTo(listOf(1, 2))
                assertThat(
                    revisions[1]
                        .revision!!
                        .get(1)
                        .get("a")
                        .asInt(),
                ).isEqualTo(99)
                if (from.revisionTimestamp != null) nextRequest()
                if (to.revisionTimestamp != null) nextRequest()
                val read = nextRequest().url
                assertThat(read.queryParameter("start-revision")).isEqualTo("1")
                assertThat(read.queryParameter("end-revision")).isEqualTo("2")
            }
        }

        @Test
        @DisplayName("KC-RES-10: revision ranges reject ambiguous selectors and invalid coordinates")
        fun invalidRevisionRanges() {
            assertThrows(IllegalArgumentException::class.java) { resource().readRevisions(Revision(), Revision.of(1)) }
            assertThrows(IllegalArgumentException::class.java) {
                resource().readRevisions(Revision(1, Instant.parse(TIMESTAMP)), Revision.of(1))
            }
            assertThrows(IllegalArgumentException::class.java) { resource().readRevisions(Revision.of(0), Revision.of(0)) }
            assertThrows(IllegalArgumentException::class.java) { resource().readRevisions(Revision.of(2), Revision.of(1)) }
            assertThat(server.requestCount).isEqualTo(0)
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

    @Nested
    @DisplayName("mutation transport")
    inner class MutationTransport {
        private fun assertSingleCommitAfterLostResponse(
            method: String,
            path: String,
            action: (Sirix, ApiClient) -> Unit,
        ) {
            MockWebServer().use { remote ->
                val commits = AtomicInteger()
                remote.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.method == "HEAD") return MockResponse.Builder().code(200).build()
                            return if (commits.incrementAndGet() == 1) {
                                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                            } else {
                                json("""{"rest":[],"revision":4,"previousHead":3,"access_token":"replayed"}""")
                            }
                        }
                    }
                remote.start()
                val host =
                    remote
                        .url("/")
                        .newBuilder()
                        .host("mutation.test")
                        .build()
                        .toString()
                val api: ApiClient = SyncClient(host, retryingHttp())
                val sirix = Sirix(api, AuthenticationManager.anonymous())
                assertThrows(IOException::class.java) { action(sirix, api) }
                assertThat(commits.get()).isEqualTo(1)
                var sent = remote.takeRequest(2, TimeUnit.SECONDS) ?: error("No request reached the server")
                if (sent.method == "HEAD") {
                    assertThat(sent.headers["If-Match"]).isNull()
                    sent = remote.takeRequest(2, TimeUnit.SECONDS) ?: error("No mutation reached the server")
                }
                assertThat(sent.method).isEqualTo(method)
                assertThat(sent.url.encodedPath).isEqualTo(path)
                assertThat(sent.bodyAsString().isNotEmpty()).isEqualTo(method == "POST" || method == "PUT" && path != "/$DB")
            }
        }

        @Test
        @DisplayName("KC-TRN-01: JSON and XML updates commit only once after a lost response")
        fun resourceUpdatesDoNotReplay() {
            for (type in listOf(DbType.JSON, DbType.XML)) {
                for (ifMatch in listOf(null, 42L)) {
                    assertSingleCommitAfterLostResponse("POST", "/$DB/$RES") { sirix, _ ->
                        sirix.database(DB, type).getResource(RES).update(
                            nodeId = 2L,
                            data = if (type == DbType.JSON) "1" else "<record/>",
                            insert = InsertPosition.AS_FIRST_CHILD,
                            ifMatch = ifMatch,
                        )
                    }
                }
                assertSingleCommitAfterLostResponse("POST", "/$DB/$RES") { _, api ->
                    api.updateResource(
                        DB,
                        type,
                        RES,
                        null,
                        if (type == DbType.JSON) "1" else "<record/>",
                        InsertPosition.AS_FIRST_CHILD,
                        null,
                        UpdateOptions(),
                        null,
                    )
                }
            }
        }

        @Test
        @DisplayName("KC-TRN-01: direct and Sirix query POSTs commit only once after a lost response")
        fun queryPostsDoNotReplay() {
            val query = "append json {\"a\":1} into jn:doc('$DB','$RES')"
            val actions: List<(Sirix, ApiClient) -> Unit> =
                listOf(
                    { _, api -> api.executeQuery(QueryRequest(query), null) },
                    { sirix, _ -> sirix.query(query) },
                    { sirix, _ -> sirix.queryResult(query) },
                    { sirix, _ -> sirix.queryWithPlan(query) },
                )
            actions.forEach { assertSingleCommitAfterLostResponse("POST", "/", it) }
        }

        @Test
        @DisplayName("KC-TRN-01: resource query GETs execute once after a lost response")
        fun resourceQueryGetsDoNotReplay() {
            for (type in listOf(DbType.JSON, DbType.XML)) {
                val query =
                    if (type == DbType.JSON) {
                        "append json {\"a\":1} into jn:doc('$DB','$RES')"
                    } else {
                        "insert node <a/> into xn:doc('$DB','$RES')"
                    }
                assertSingleCommitAfterLostResponse("GET", "/$DB/$RES") { sirix, _ ->
                    sirix.database(DB, type).getResource(RES).query(
                        query,
                        nodeId = 2L,
                        revision = Revision.of(1),
                        startResultSeqIndex = 0,
                        endResultSeqIndex = 9,
                    )
                }
                assertSingleCommitAfterLostResponse("GET", "/$DB/$RES") { _, api ->
                    api.readResource(DB, type, RES, ReadOptions(query = query), "token")
                }
            }
            for (query in listOf("", "1")) {
                assertSingleCommitAfterLostResponse("GET", "/$DB/$RES") { _, api ->
                    api.readResource(DB, DbType.JSON, RES, ReadOptions(query = query), null)
                }
            }
        }

        @Test
        @DisplayName("KC-TRN-01: store and revision-resolution query GETs execute once after a lost response")
        fun queryGetHelpersDoNotReplay() {
            val actions: List<(Sirix, ApiClient) -> Unit> =
                listOf(
                    { sirix, _ -> sirix.database(DB, DbType.JSON).getJsonStore(RES).findMany("{}") },
                    { sirix, _ -> sirix.database(DB, DbType.JSON).getJsonStore(RES).historyEmbed(2L) },
                    { sirix, _ -> sirix.database(DB, DbType.JSON).getJsonStore(RES).historyRevision(2L) },
                    { sirix, _ -> sirix.database(DB, DbType.JSON).getJsonStore(RES).historySubtreeRevision(2L) },
                    { sirix, _ ->
                        sirix.database(DB, DbType.JSON).getResource(RES).readRevisions(
                            Revision.at(Instant.parse(TIMESTAMP)),
                            Revision.at(Instant.parse(TIMESTAMP)),
                        )
                    },
                )
            actions.forEach { assertSingleCommitAfterLostResponse("GET", "/$DB/$RES", it) }
        }

        @Test
        @DisplayName("KC-TRN-01: resource query GET follow-ups never transmit a second request")
        fun resourceQueryGetFollowUpsDoNotReplay() {
            for (status in listOf(408, 503, 301, 302, 303, 307, 308, 401)) {
                for (direct in listOf(false, true)) {
                    MockWebServer().use { remote ->
                        remote.start()
                        remote.enqueue(
                            MockResponse
                                .Builder()
                                .code(status)
                                .addHeader("Retry-After", "0")
                                .addHeader("Location", remote.url("/$DB/$RES?query=follow-up"))
                                .build(),
                        )
                        remote.enqueue(json("""{"rest":[]}"""))
                        val http =
                            retryingHttp()
                                .newBuilder()
                                .authenticator { _, response ->
                                    response.request
                                        .newBuilder()
                                        .header("Authorization", "Bearer renewed")
                                        .build()
                                }.build()
                        val api = SyncClient(remote.url("/").toString(), http)
                        val sirix = Sirix(api, AuthenticationManager.anonymous())
                        assertThrows(IOException::class.java) {
                            if (direct) {
                                api.readResource(DB, DbType.JSON, RES, ReadOptions(query = "append json 1 into \$\$"), null)
                            } else {
                                sirix.database(DB, DbType.JSON).getResource(RES).query("append json 1 into \$\$")
                            }
                        }
                        assertThat(remote.requestCount).isEqualTo(1)
                    }
                }
            }
        }

        @Test
        @DisplayName("KC-RES-04: ordinary resource GETs retain recovery and follow-up behavior")
        fun ordinaryReadsRetainTransportBehavior() {
            val responses =
                listOf(
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build(),
                    MockResponse.Builder().code(408).build(),
                    MockResponse
                        .Builder()
                        .code(503)
                        .addHeader("Retry-After", "0")
                        .build(),
                    MockResponse
                        .Builder()
                        .code(307)
                        .addHeader("Location", "/$DB/$RES")
                        .build(),
                )
            for (response in responses) {
                MockWebServer().use { remote ->
                    remote.start()
                    remote.enqueue(response)
                    remote.enqueue(json("[]"))
                    val host =
                        remote
                            .url("/")
                            .newBuilder()
                            .host("mutation.test")
                            .build()
                            .toString()
                    val sirix = Sirix.connectAnonymously(host, retryingHttp())
                    assertThat(sirix.database(DB, DbType.JSON).getResource(RES).read()).isEqualTo("[]")
                    assertThat(remote.requestCount).isEqualTo(2)
                }
            }
        }

        @Test
        @DisplayName("KC-RES-12: resource query guards reset for each explicit invocation")
        fun resourceQueryGuardIsPerInvocation() {
            server.enqueue(json("""{"rest":[1]}"""))
            server.enqueue(json("""{"rest":[2]}"""))
            val resource = resource()
            assertThat(resource.query("1")).isEqualTo("""{"rest":[1]}""")
            assertThat(resource.query("2")).isEqualTo("""{"rest":[2]}""")
            assertThat(nextRequest().url.queryParameter("query")).isEqualTo("1")
            assertThat(nextRequest().url.queryParameter("query")).isEqualTo("2")
        }

        @Test
        @DisplayName("KC-TRN-01: every store mutation commits only once after a lost response")
        fun storeMutationsDoNotReplay() {
            val mutations: List<(JsonStore) -> Unit> =
                listOf(
                    { it.insertOne("""{"a":1}""") },
                    { it.insertMany(listOf("""{"a":1}""", """{"a":2}""")) },
                    { it.updateByKey(2L, """{"a":2}""", upsert = true) },
                    { it.updateByKey(2L, """{"a":2}""", upsert = false) },
                    { it.updateMany("""{"a":1}""", """{"a":2}""", upsert = true) },
                    { it.updateMany("""{"a":1}""", """{"a":2}""", upsert = false) },
                    { it.deleteFieldsByKey(2L, listOf("a")) },
                    { it.deleteFields("""{"a":1}""", listOf("a")) },
                    { it.deleteRecords("""{"a":1}""") },
                )
            mutations.forEach { mutation ->
                assertSingleCommitAfterLostResponse("POST", "/") { sirix, _ ->
                    mutation(sirix.database(DB, DbType.JSON).getJsonStore(RES))
                }
            }
        }

        @Test
        @DisplayName("KC-TRN-01: authentication and creation bodies are not replayed after a lost response")
        fun siblingBodiesDoNotReplay() {
            val authActions: List<(Sirix, ApiClient) -> Unit> =
                listOf(
                    { _, api -> api.authenticate(USER, PASSWORD) },
                    { _, api -> api.refreshToken("refresh") },
                )
            authActions.forEach { assertSingleCommitAfterLostResponse("POST", "/token", it) }
            assertSingleCommitAfterLostResponse("POST", "/logout") { _, api ->
                api.logout(mapOf("principal" to mapOf("access-token" to "access", "refresh-token" to "refresh")))
            }
            for (type in listOf(DbType.JSON, DbType.XML)) {
                val data = if (type == DbType.JSON) "[]" else "<records/>"
                assertSingleCommitAfterLostResponse("PUT", "/$DB") { sirix, _ -> sirix.database(DB, type).create() }
                assertSingleCommitAfterLostResponse("PUT", "/$DB/$RES") { sirix, _ ->
                    sirix.database(DB, type).getResource(RES).create(data)
                }
                assertSingleCommitAfterLostResponse("POST", "/$DB") { sirix, _ ->
                    sirix.database(DB, type).createResources(mapOf(RES to data))
                }
            }
        }
    }

    // ---------------------------------------------------------- versioning ---

    @Nested
    @DisplayName("versioning endpoints")
    inner class Versioning {
        @Test
        @DisplayName("KC-REV-01: revert sends a JSON body for JSON and XML resources")
        fun revertResource() {
            for (type in listOf(DbType.JSON, DbType.XML)) {
                server.enqueue(json("""{"revision":3,"previousHead":2}"""))
                val result = resource(type = type).revert(1, expectedHead = 2, message = "Undo & restore")
                assertThat(result).isEqualTo(RevertResult(3, 2))
                val request = nextRequest()
                assertThat(request.method).isEqualTo("POST")
                assertThat(request.url.encodedPath).isEqualTo("/$DB/$RES/revert")
                assertThat(request.url.query).isNull()
                assertThat(request.headers["Content-Type"]!!).contains("application/json")
                assertThat(request.headers["Accept"]).isEqualTo("application/json")
                assertThat(request.queryBody()).isEqualTo(
                    MAPPER.readTree("""{"targetRevision":1,"expectedHead":2,"message":"Undo & restore"}"""),
                )
            }
            server.enqueue(json("""{"revision":4,"previousHead":3}"""))
            assertThat(client().revert(DB, RES, 1, null, null, "token")).isEqualTo(RevertResult(4, 3))
            val request = nextRequest()
            assertThat(request.queryBody()).isEqualTo(MAPPER.readTree("""{"targetRevision":1}"""))
            assertThat(request.headers["Authorization"]).isEqualTo("Bearer token")
        }

        @Test
        @DisplayName("KC-REV-01: revert rejects invalid coordinates and preserves server failures")
        fun revertFailures() {
            assertThrows(IllegalArgumentException::class.java) { resource().revert(0) }
            assertThrows(IllegalArgumentException::class.java) { resource().revert(1, expectedHead = 0) }
            assertThat(server.requestCount).isEqualTo(0)
            for (status in listOf(409, 410)) {
                server.enqueue(error(status, "Revert refused"))
                val failure = assertThrows(SirixHttpClientException::class.java) { resource().revert(1, expectedHead = 2) }
                assertThat(failure.statusCode).isEqualTo(status)
                nextRequest()
            }
        }

        @Test
        @DisplayName("KC-REV-01: an ambiguous lost response never replays a restoration")
        fun revertDoesNotReplayAfterLostResponse() {
            val http = retryingHttp()
            MockWebServer().use { remote ->
                remote.start()
                remote.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
                remote.enqueue(json("""{"revision":4,"previousHead":3}"""))
                val request =
                    Request
                        .Builder()
                        .url(
                            remote
                                .url("/control")
                                .newBuilder()
                                .host("revert.test")
                                .build(),
                        ).post("{}".toRequestBody("application/json".toMediaType()))
                        .build()
                http.newCall(request).execute().use { assertThat(it.code).isEqualTo(200) }
                assertThat(remote.requestCount).isEqualTo(2)
            }
            for (expectedHead in listOf(null, 2)) {
                for (type in listOf(DbType.JSON, DbType.XML)) {
                    MockWebServer().use { remote ->
                        remote.start()
                        remote.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
                        remote.enqueue(json("""{"revision":4,"previousHead":3}"""))
                        val host =
                            remote
                                .url("/")
                                .newBuilder()
                                .host("revert.test")
                                .build()
                                .toString()
                        val api: ApiClient = SyncClient(host, http)
                        val resource = Sirix(api, AuthenticationManager.anonymous()).database(DB, type).getResource(RES)
                        assertThrows(IOException::class.java) {
                            if (type == DbType.JSON) {
                                api.revert(DB, RES, 1, expectedHead, "restore", null)
                            } else {
                                resource.revert(1, expectedHead, "restore")
                            }
                        }
                        assertThat(remote.requestCount).isEqualTo(1)
                        val sent = remote.takeRequest(2, TimeUnit.SECONDS) ?: error("Revert was not sent")
                        assertThat(sent.url.encodedPath).isEqualTo("/$DB/$RES/revert")
                        assertThat(sent.queryBody().get("targetRevision").asInt()).isEqualTo(1)
                    }
                }
            }
        }

        @Test
        @DisplayName("KC-REV-01: retry responses and redirects never replay a restoration")
        fun revertDoesNotReplayFollowUps() {
            for (status in listOf(408, 503, 307, 308)) {
                MockWebServer().use { remote ->
                    remote.start()
                    remote.enqueue(
                        MockResponse
                            .Builder()
                            .code(status)
                            .addHeader("Retry-After", "0")
                            .addHeader("Location", remote.url("/redirected-revert"))
                            .build(),
                    )
                    remote.enqueue(json("""{"revision":4,"previousHead":3}"""))
                    val api = SyncClient(remote.url("/").toString(), HTTP)
                    val failure = assertThrows(SirixHttpClientException::class.java) { api.revert(DB, RES, 1, null, null, null) }
                    assertThat(failure.statusCode).isEqualTo(status)
                    assertThat(remote.requestCount).isEqualTo(1)
                }
            }
        }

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

            // Every field of every kind, because a field that decodes into
            // nothing is indistinguishable from one the server never sent.
            val delete = operations[0].delete!!
            assertThat(delete.nodeKey).isEqualTo(5L)
            assertThat(delete.deweyID).isEqualTo("1.3.5")
            assertThat(delete.depth).isEqualTo(2)

            val update = operations[1].update!!
            assertThat(update.nodeKey).isEqualTo(6L)
            assertThat(update.deweyID).isEqualTo("1.3.7")
            assertThat(update.depth).isEqualTo(3)
            assertThat(update.name).isEqualTo("title")
            assertThat(update.type).isEqualTo(DataType.STRING)
            assertThat(update.value!!.asText()).isEqualTo("new")

            val replace = operations[2].replace!!
            assertThat(replace.oldNodeKey).isEqualTo(7L)
            assertThat(replace.newNodeKey).isEqualTo(11L)
            assertThat(replace.deweyID).isEqualTo("1.3.9")
            assertThat(replace.depth).isEqualTo(4)
            assertThat(replace.type).isEqualTo(DataType.JSON_FRAGMENT)
            // The server sends the fragment as a JSON string, not as inline JSON.
            assertThat(replace.data!!.asText()).isEqualTo("[1,2]")
        }

        @Test
        @DisplayName("KC-DIF-03: name-only, value-only and combined updates decode independently")
        fun diffPartialUpdates() {
            val body =
                """{"database":"$DB","resource":"$RES","old-revision":1,"new-revision":2,"diffs":[
                    {"update":{"nodeKey":3,"name":"renamed"}},
                    {"update":{"nodeKey":4,"type":"number","value":2}},
                    {"update":{"nodeKey":5,"name":"title","type":"string","value":"new"}}]}"""
            val calls: List<() -> Diff> =
                listOf(
                    { resource().diff(1, 2) },
                    { client().diff(DB, RES, 1, 2, DiffOptions(), null) },
                )
            for (call in calls) {
                server.enqueue(json(body))
                val updates = call().diffs.map { requireNotNull(it.update) }
                assertThat(updates[0].nodeKey).isEqualTo(3L)
                assertThat(updates[0].name).isEqualTo("renamed")
                assertThat(updates[0].type).isNull()
                assertThat(updates[0].value).isNull()
                assertThat(updates[1].name).isNull()
                assertThat(updates[1].type).isEqualTo(DataType.NUMBER)
                assertThat(updates[1].value!!.asInt()).isEqualTo(2)
                assertThat(updates[2].name).isEqualTo("title")
                assertThat(updates[2].type).isEqualTo(DataType.STRING)
                assertThat(updates[2].value!!.asText()).isEqualTo("new")
                nextRequest()
            }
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
            assertThat(InsertPosition.fromWire("asRightSibling")).isEqualTo(InsertPosition.AS_RIGHT_SIBLING)
            assertThat(InsertPosition.AS_LEFT_SIBLING.toWire()).isEqualTo("asLeftSibling")
            assertThrows(IllegalArgumentException::class.java) { InsertPosition.fromWire("before") }
        }

        @Test
        @DisplayName("KC-SRV-01, KC-TYP-02, KC-TYP-04: enum decoding rejects case variants")
        fun enumSpellingsAreExact() {
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("XML") }
            assertThrows(IllegalArgumentException::class.java) { NodeType.fromWire("object") }
            assertThrows(IllegalArgumentException::class.java) { DataType.fromWire("JSONFRAGMENT") }
            assertThrows(IllegalArgumentException::class.java) { InsertPosition.fromWire("ASRIGHTSIBLING") }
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
        @DisplayName("KC-TYP-02: the fused object-member kinds decode with exact server spellings")
        fun nodeKinds() {
            assertThat(NodeType.fromWire("OBJECT_NAMED_STRING")).isEqualTo(NodeType.OBJECT_NAMED_STRING)
            assertThat(NodeType.fromWire("OBJECT_NAMED_ARRAY")).isEqualTo(NodeType.OBJECT_NAMED_ARRAY)
            assertThat(NodeType.fromWire("NUMBER_VALUE")).isEqualTo(NodeType.NUMBER_VALUE)
            assertThat(NodeType.fromWire("OBJECT_KEY")).isEqualTo(NodeType.OBJECT_KEY)
            assertThrows(IllegalArgumentException::class.java) { NodeType.fromWire("SOMETHING_NEW") }
        }

        @Test
        @DisplayName("KC-SRV-01: a database type is read from its lowercase wire name only")
        fun databaseTypeMapping() {
            assertThat(DbType.fromWire("json")).isEqualTo(DbType.JSON)
            assertThat(DbType.fromWire("xml")).isEqualTo(DbType.XML)
            assertThat(DbType.JSON.toWire()).isEqualTo("json")
            assertThat(DbType.JSON.mediaType).isEqualTo("application/json")
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("yaml") }
        }
    }

    // ----------------------------------------------------------- json store ---

    @Nested
    @DisplayName("plumbing")
    inner class Plumbing {
        @Test
        @DisplayName("KC-ERR-03: an empty body where one is required is a decoding failure, not a null")
        fun emptyBodyWhereOneIsRequired() {
            fun emptyFor(block: () -> Unit) {
                server.enqueue(MockResponse.Builder().code(200).build())
                assertThrows(SirixResponseDecodingException::class.java) { block() }
                nextRequest()
            }

            emptyFor { resource().readTree() }
            emptyFor { resource().readMetadata() }
            emptyFor { resource().readRevisions(Revision.of(1), Revision.of(2)) }
            emptyFor { sirix().queryWithPlan("1") }

            // Two reads are deliberately not failures. No records past the end
            // of a resource is a legitimate answer, and an updating query
            // answers no body at all — so neither may throw.
            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(resource().readRecords(nextTopLevelNodes = 2)).isEmpty()
            nextRequest()

            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(sirix().queryResult("delete json jn:doc('d','r')[[0]]")).isEmpty()
            nextRequest()
        }

        @Test
        @DisplayName("KC-ERR-01: a failure with a blank or message-less body still carries its status")
        fun errorWithoutAMessage() {
            server.enqueue(MockResponse.Builder().code(500).build())
            val blank = assertThrows(SirixServerException::class.java) { sirix().health() }
            assertThat(blank.statusCode).isEqualTo(500)
            assertThat(blank.serverMessage).isNull()
            nextRequest()

            server.enqueue(
                MockResponse
                    .Builder()
                    .code(400)
                    .body("   ")
                    .build(),
            )
            assertThat(assertThrows(SirixBadRequestException::class.java) { sirix().health() }.serverMessage).isNull()
            nextRequest()

            // Valid JSON without a `message`, and a `message` that is not a
            // string, are both "no message" rather than a decoding failure.
            server.enqueue(json("""{"statusCode":400}""").newBuilder().code(400).build())
            assertThat(assertThrows(SirixBadRequestException::class.java) { sirix().health() }.serverMessage).isNull()
            nextRequest()

            server.enqueue(json("""{"message":{"nested":true}}""").newBuilder().code(400).build())
            assertThat(assertThrows(SirixBadRequestException::class.java) { sirix().health() }.serverMessage).isNull()
            nextRequest()
        }

        @Test
        @DisplayName("KC-RES-04: a read with no parameters sends no query string at all")
        fun noParametersMeansNoQueryString() {
            server.enqueue(json("[]"))
            resource().read()

            val request = nextRequest()
            assertThat(request.url.querySize).isEqualTo(0)
            assertThat(request.target).isEqualTo("/$DB/$RES")
        }

        @Test
        @DisplayName("KC-RES-02: a HEAD carries the node and revision coordinates it is given")
        fun headCoordinates() {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "7")
                    .build(),
            )
            resource().nodeHash(nodeId = 4L, revision = Revision.of(3))
            val byNumber = nextRequest()
            assertThat(byNumber.url.queryParameter("nodeId")).isEqualTo("4")
            assertThat(byNumber.url.queryParameter("revision")).isEqualTo("3")

            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "7")
                    .build(),
            )
            resource().nodeHash(revision = Revision.at(Instant.parse(TIMESTAMP)))
            val byTimestamp = nextRequest()
            assertThat(byTimestamp.url.queryParameter("revision-timestamp")).isEqualTo(TIMESTAMP)
            assertThat(byTimestamp.url.queryParameterNames).doesNotContain("nodeId")
        }

        @Test
        @DisplayName("KC-RES-09: a delete carries the node id and the precondition it is given, and omits them otherwise")
        fun deleteCoordinates() {
            server.enqueue(MockResponse.Builder().code(204).build())
            resource().delete(nodeId = 4L, ifMatch = 42L)
            val targeted = nextRequest()
            assertThat(targeted.url.queryParameter("nodeId")).isEqualTo("4")
            assertThat(targeted.headers[IF_MATCH]).isEqualTo("42")

            server.enqueue(MockResponse.Builder().code(204).build())
            resource().delete()
            val whole = nextRequest()
            assertThat(whole.url.querySize).isEqualTo(0)
            assertThat(whole.headers[IF_MATCH]).isNull()
        }

        @Test
        @DisplayName("KC-RES-07: an update without a precondition sends no If-Match header")
        fun updateWithoutPrecondition() {
            // `ifMatch = 0` is a real hash, not "absent": only a hash-free
            // resource has no precondition to send, and the client must not
            // invent one.
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .addHeader("ETag", "7")
                    .build(),
            )
            server.enqueue(json("[]"))
            resource().update(nodeId = 2L, data = "1", insert = InsertPosition.AS_FIRST_CHILD)
            nextRequest()
            assertThat(nextRequest().headers[IF_MATCH]).isEqualTo("7")

            server.enqueue(json("[]"))
            resource().update(nodeId = 2L, data = "1", insert = InsertPosition.AS_FIRST_CHILD, ifMatch = 0L)
            assertThat(nextRequest().headers[IF_MATCH]).isEqualTo("0")
        }

        @Test
        @DisplayName("KC-PS-01: pathSummary omits the revision when it is not given")
        fun pathSummaryWithoutRevision() {
            server.enqueue(json(PATH_SUMMARY_BODY))
            resource().pathSummary()

            assertThat(nextRequest().url.querySize).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-DB-04: a bulk create with no parts is refused before a request is made")
        fun bulkCreateNeedsParts() {
            assertThrows(IllegalArgumentException::class.java) {
                sirix().database(DB, DbType.JSON).createResources(emptyMap())
            }
            assertThat(server.requestCount).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-AUTH-01: the host is accepted with or without a trailing slash, and never empty")
        fun hostNormalisation() {
            listOf("http://localhost:9443", "http://localhost:9443/", "  http://localhost:9443  ").forEach { host ->
                assertThat(SyncClient(host).toString()).isNotNull()
            }
            listOf("", "   ", "/").forEach { host ->
                assertThrows(IllegalArgumentException::class.java) { SyncClient(host) }
            }
        }

        @Test
        @DisplayName("KC-SRV-01: a database type decodes only its lowercase wire name")
        fun databaseTypeFromWire() {
            assertThat(DbType.fromWire("json")).isEqualTo(DbType.JSON)
            assertThat(DbType.fromWire("xml")).isEqualTo(DbType.XML)
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("application/json") }
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("APPLICATION/XML") }
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("yaml") }
            assertThrows(IllegalArgumentException::class.java) { DbType.fromWire("") }
        }

        @Test
        @DisplayName("KC-TYP-05: a scalar node has no children")
        fun scalarHasNoChildren() {
            server.enqueue(json("""{"metadata":{"nodeKey":3,"type":"NUMBER_VALUE"},"value":42}"""))
            assertThat(resource().readMetadata().children()).isEmpty()
            nextRequest()
        }

        @Test
        @DisplayName("KC-RES-01: a write hands back the body the server answered with")
        fun writesReturnTheServerBody() {
            // Every write returns `String?` — the server's own answer. A caller
            // that reads it must get it, and `null` must mean "no body" rather
            // than "discarded on the way".
            server.enqueue(json("""{"created":true}"""))
            assertThat(resource().create("[]")).isEqualTo("""{"created":true}""")
            nextRequest()

            server.enqueue(json("""{"updated":true}"""))
            assertThat(
                resource().update(nodeId = 2L, data = "1", insert = InsertPosition.AS_FIRST_CHILD, ifMatch = 7L),
            ).isEqualTo("""{"updated":true}""")
            nextRequest()

            server.enqueue(json("""{"rest":[7]}"""))
            assertThat(resource().query("1+6")).isEqualTo("""{"rest":[7]}""")
            nextRequest()

            server.enqueue(MockResponse.Builder().code(201).build())
            assertThat(resource().create("[]")).isNull()
            nextRequest()
        }

        @Test
        @DisplayName("KC-STO-03: every store operation hands back the body the server answered with")
        fun storeOperationsReturnTheServerBody() {
            fun bodyOf(block: (JsonStore) -> String?): String? {
                server.enqueue(json("""{"rest":["ok"]}"""))
                val answer = block(store())
                nextRequest()
                return answer
            }

            val expected = """{"rest":["ok"]}"""
            assertThat(bodyOf { it.create("[]") }).isEqualTo(expected)
            assertThat(bodyOf { it.insertOne("""{"a":1}""") }).isEqualTo(expected)
            assertThat(bodyOf { it.insertMany(listOf("""{"a":1}""")) }).isEqualTo(expected)
            assertThat(bodyOf { it.updateByKey(2L, """{"a":1}""") }).isEqualTo(expected)
            assertThat(bodyOf { it.updateMany("""{"a":1}""", """{"b":2}""") }).isEqualTo(expected)
            assertThat(bodyOf { it.deleteFieldsByKey(2L, listOf("a")) }).isEqualTo(expected)
            assertThat(bodyOf { it.deleteFields("""{"a":1}""", listOf("a")) }).isEqualTo(expected)
            assertThat(bodyOf { it.deleteRecords("""{"a":1}""") }).isEqualTo(expected)
        }

        @Test
        @DisplayName("KC-STO-03: a store reports a missing resource as absent, not as present")
        fun storeDoesNotExist() {
            server.enqueue(MockResponse.Builder().code(404).build())
            assertThat(store().exists()).isFalse()
            nextRequest()
        }

        @Test
        @DisplayName("KC-AUTH-06: an anonymous resource or store sends no Authorization header at all")
        fun anonymousOperationsSendNoHeader() {
            server.enqueue(json("[]"))
            resource().readTree()
            assertThat(nextRequest().headers["Authorization"]).isNull()

            server.enqueue(json("""{"rest":[]}"""))
            store().insertOne("""{"a":1}""")
            // An empty bearer token is not "no token": the server would answer
            // 401 rather than run the request as the anonymous principal.
            assertThat(nextRequest().headers["Authorization"]).isNull()
        }

        @Test
        @DisplayName("KC-ERR-03: an observability endpoint that answers no body is a decoding failure")
        fun observabilityWithoutABody() {
            server.enqueue(MockResponse.Builder().code(200).build())
            assertThrows(SirixResponseDecodingException::class.java) { sirix().health() }
            nextRequest()

            server.enqueue(MockResponse.Builder().code(200).build())
            assertThrows(SirixResponseDecodingException::class.java) { sirix().metrics() }
            nextRequest()

            server.enqueue(MockResponse.Builder().code(200).build())
            assertThrows(SirixResponseDecodingException::class.java) { sirix().openApiSpecification() }
            nextRequest()
        }

        @Test
        @DisplayName("KC-AUTH-01: an empty host is refused with a message that says so")
        fun emptyHostMessage() {
            // Not merely "some IllegalArgumentException": without the check,
            // the URL parser throws its own, and the caller cannot tell an
            // empty host from a malformed one.
            val failure = assertThrows(IllegalArgumentException::class.java) { SyncClient("   ") }
            assertThat(failure.message!!).contains("must not be empty")
        }

        @Test
        @DisplayName("KC-RES-07, KC-RES-09: a write with no precondition sends no If-Match header")
        fun clientLevelOptionalHeaders() {
            // Driven through the client directly: `Resource` always resolves a
            // precondition first, so the no-precondition path is only reachable
            // here — and it is the path a hash-free resource takes.
            server.enqueue(json("[]"))
            client().updateResource(
                DB,
                DbType.JSON,
                RES,
                nodeId = 2L,
                data = "1",
                insert = InsertPosition.AS_FIRST_CHILD,
                ifMatch = null,
                options = UpdateOptions(),
                accessToken = null,
            )
            val update = nextRequest()
            assertThat(update.headers[IF_MATCH]).isNull()
            assertThat(update.headers["Authorization"]).isNull()

            server.enqueue(MockResponse.Builder().code(204).build())
            client().deleteResource(DB, DbType.JSON, RES, nodeId = null, ifMatch = null, accessToken = null)
            val delete = nextRequest()
            assertThat(delete.headers[IF_MATCH]).isNull()
            assertThat(delete.url.querySize).isEqualTo(0)
        }

        @Test
        @DisplayName("KC-SRV-04: a query plan decodes every stage name the server can report")
        fun planStages() {
            val stages =
                mapOf(
                    PlanStage.PARSED to "parsed",
                    PlanStage.OPTIMIZED to "optimized",
                    PlanStage.BOTH to "both",
                    PlanStage.CANDIDATES to "candidates",
                )
            stages.forEach { (stage, wireValue) ->
                server.enqueue(json("""{"results":{"rest":[1]},"plan":{"stage":"$wireValue"}}"""))
                sirix().queryWithPlan("1", planStage = stage)
                assertThat(nextRequest().queryBody().get("planStage").asText()).isEqualTo(wireValue)
            }
        }
    }

    @Nested
    @DisplayName("JSONiq store operations")
    inner class StoreOperations {
        @Test
        @DisplayName("KC-STO-03: every store operation reaches the endpoint it belongs to")
        fun endpoints() {
            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(store().exists()).isTrue()
            val head = nextRequest()
            assertThat(head.method).isEqualTo("HEAD")
            assertThat(head.url.encodedPath).isEqualTo("/$DB/$RES")

            server.enqueue(json("""{"rest":[]}"""))
            store().create("""[]""", hashType = HashType.ROLLING)
            val create = nextRequest()
            assertThat(create.method).isEqualTo("PUT")
            assertThat(create.url.queryParameter("hashType")).isEqualTo("ROLLING")

            server.enqueue(json(HISTORY_BODY))
            assertThat(store().resourceHistory()).hasSize(2)
            assertThat(nextRequest().url.encodedPath).isEqualTo("/$DB/$RES/history")

            server.enqueue(json("""{"a":1}"""))
            assertThat(store().findByKey(4L)).isEqualTo("""{"a":1}""")
            val read = nextRequest()
            assertThat(read.method).isEqualTo("GET")
            assertThat(read.url.queryParameter("nodeId")).isEqualTo("4")
        }

        @Test
        @DisplayName("KC-STO-03: an insert, update or delete is an updating query on POST /")
        fun updatingQueries() {
            fun queryOf(block: (JsonStore) -> Unit): String {
                server.enqueue(json("""{"rest":[]}"""))
                block(store())
                val request = nextRequest()
                assertThat(request.method).isEqualTo("POST")
                assertThat(request.url.encodedPath).isEqualTo("/")
                return request.queryText()
            }

            assertThat(queryOf { it.insertOne("""{"a":1}""") })
                .contains("""append json jn:parse('{"a":1}') into""")
            assertThat(queryOf { it.insertMany(listOf("""{"a":1}""", """{"a":2}""")) })
                .contains("for \$i in jn:parse('[{\"a\":1}, {\"a\":2}]') return append json \$i into \$doc")
            assertThat(queryOf { it.deleteRecords("""{"a":1}""") })
                .contains("order by \$i descending return delete json")
        }

        @Test
        @DisplayName("KC-STO-03: upsert selects a different JSONiq function from a plain update")
        fun upsertSelectsItsOwnFunction() {
            // The declaration and the call have to be asserted separately: the
            // function body names itself, so matching the name alone passes
            // even when the call site has lost it.
            server.enqueue(json("""{"rest":[]}"""))
            store().updateByKey(4L, """{"a":1}""", upsert = true)
            val upsert = nextRequest().queryText()
            assertThat(upsert).contains("declare %updating function local:upsert-fields(")
            assertThat(upsert).contains("return local:upsert-fields(")
            assertThat(upsert).doesNotContain("local:update-fields(")

            server.enqueue(json("""{"rest":[]}"""))
            store().updateByKey(4L, """{"a":1}""", upsert = false)
            val update = nextRequest().queryText()
            assertThat(update).contains("declare %updating function local:update-fields(")
            assertThat(update).contains("return local:update-fields(")
            assertThat(update).doesNotContain("local:upsert-fields(")

            server.enqueue(json("""{"rest":[]}"""))
            store().updateMany("""{"b":2}""", """{"a":1}""", upsert = false)
            val many = nextRequest().queryText()
            assertThat(many).contains("declare %updating function local:update-fields(")
            assertThat(many).contains("return local:update-fields(")
        }

        @Test
        @DisplayName("KC-STO-03: a record query decodes the rest envelope, and no body is an empty result")
        fun recordQueriesDecode() {
            server.enqueue(
                json(
                    """{"rest":[
                        {"revisionNumber":1,"revisionTimestamp":"$TIMESTAMP","revision":{"a":1}},
                        {"revisionNumber":1,"revisionTimestamp":"$TIMESTAMP","revision":{"a":2}}]}""",
                ),
            )
            assertThat(store().findMany("{}").map { it.get("a").asInt() }).isEqualTo(listOf(1, 2))
            assertThat(nextRequest().url.queryParameter("query")!!).contains("local:q(")

            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(store().findMany("""{"a":1}""")).isEmpty()
            nextRequest()
        }

        @Test
        @DisplayName("KC-STO-04: findMany unwraps only the stored-result wrapper")
        fun storedQueryRecordsUnwrapOnce() {
            val record = """{"a":1,"revision":{"nested":true},"revisionNumber":99,"sirix":[1]}"""
            val body = """{"rest":[{"revisionNumber":2,"revisionTimestamp":"$TIMESTAMP","revision":$record}]}"""
            server.enqueue(json(body))
            assertThat(store().findMany("""{"a":1}"""))
                .isEqualTo(listOf(MAPPER.readTree(record)))
            nextRequest()

            server.enqueue(json(body))
            assertThat(sirix().queryResult("jn:doc('$DB','$RES')"))
                .isEqualTo(MAPPER.readTree(body).get("rest").toList())
            nextRequest()

            server.enqueue(json("""{"rest":[$record,1,null]}"""))
            assertThat(sirix().queryResult("($record,1,null)"))
                .isEqualTo(MAPPER.readTree("""[$record,1,null]""").toList())
            nextRequest()
        }

        @Test
        @DisplayName("KC-STO-03: a revision query decodes revision coordinates, and an absent envelope is empty")
        fun revisionQueriesDecode() {
            server.enqueue(json("""{"rest":[{"revisionNumber":1,"revisionTimestamp":"$TIMESTAMP"}]}"""))
            val embedded = store().historyEmbed(4L)
            assertThat(embedded).hasSize(1)
            assertThat(embedded[0].revisionNumber).isEqualTo(1)
            assertThat(embedded[0].revisionTimestamp).isEqualTo(Instant.parse(TIMESTAMP))
            assertThat(nextRequest().url.queryParameter("query")!!).contains("jn:all-times(")

            // A body without the envelope is not a failure: an updating query
            // and an empty sequence both answer one.
            server.enqueue(json("""{}"""))
            assertThat(store().historyRevision(4L)).isEmpty()
            nextRequest()

            server.enqueue(MockResponse.Builder().code(200).build())
            assertThat(store().historySubtreeRevision(4L)).isEmpty()
            nextRequest()

            // And the non-empty case, or "returns nothing" would look correct.
            server.enqueue(json("""{"rest":[{"revisionNumber":3,"revisionTimestamp":"$TIMESTAMP"}]}"""))
            val coordinates = store().historySubtreeRevision(4L)
            assertThat(coordinates).hasSize(1)
            assertThat(coordinates[0].revisionNumber).isEqualTo(3)
            // It projects revision coordinates rather than the node itself,
            // which is what makes one type serve both history shapes.
            assertThat(nextRequest().url.queryParameter("query")!!)
                .contains("""{"revisionNumber": sdb:revision(""")
        }

        @Test
        @DisplayName("KC-STO-01: a field name list is escaped as a JSONiq literal, not interpolated raw")
        fun fieldListIsEscaped() {
            server.enqueue(json("""{"rest":[]}"""))
            store().deleteFields("""{"a":1}""", listOf("it's", "b"))

            assertThat(nextRequest().queryText()).contains("""jn:parse('["it''s","b"]')""")
        }

        @Test
        @DisplayName("KC-RES-12: a store addresses a nested root when it is given one")
        fun nestedRoot() {
            server.enqueue(json("""{"rest":[]}"""))
            store(root = ".records").insertOne("""{"a":1}""")

            assertThat(nextRequest().queryText()).contains("jn:doc('$DB','$RES').records")
        }
    }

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
            assertThat(JsonStore.jsoniqLiteral("A&B &amp; &#65; &apos;")).isEqualTo("'A&amp;B &amp;amp; &amp;#65; &amp;apos;'")
            assertThat(JsonStore.jsoniqLiteral("it's")).isEqualTo("'it''s'")
            assertThat(JsonStore.jsoniqLiteral("''")).isEqualTo("''''''")
        }

        @Test
        @DisplayName("KC-STO-01: ampersands in payloads and names survive JSONiq entity expansion")
        fun ampersandsAreEscaped() {
            server.enqueue(json(""))
            store(dbName = "A&B", resourceName = "&amp;").insertMany(listOf("""{"text":"A&B &amp;"}"""))
            val query = nextRequest().queryText()
            assertThat(query).contains("jn:doc('A&amp;B','&amp;amp;')")
            assertThat(query).contains("""jn:parse('[{"text":"A&amp;B &amp;amp;"}]')""")
        }

        @Test
        @DisplayName("KC-STO-04: findMany uses the selected revision context and nested root")
        fun findManyUsesRevisionContext() {
            for (revision in listOf(Revision.of(1), Revision.at(Instant.parse(TIMESTAMP)))) {
                server.enqueue(json("""{"rest":[{"revisionNumber":1,"revisionTimestamp":"$TIMESTAMP","revision":{"a":1}}]}"""))
                assertThat(store(root = ".records").findMany("""{"a":1}""", revision))
                    .isEqualTo(listOf(MAPPER.readTree("""{"a":1}""")))
                val url = nextRequest().url
                assertThat(url.queryParameter("query")!!).contains("for \$i in \$\$.records where")
                assertThat(url.queryParameter("query")!!).doesNotContain("jn:doc(")
                if (revision.revisionNumber != null) {
                    assertThat(url.queryParameter("revision")).isEqualTo("1")
                } else {
                    assertThat(url.queryParameter("revision-timestamp")).isEqualTo(TIMESTAMP)
                }
            }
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

    private fun RecordedRequest.queryText(): String = queryBody().get("query").asText()

    private fun RecordedRequest.queryBody(): JsonNode = MAPPER.readTree(bodyAsString())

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

        const val TIMESTAMP = "2024-01-10T08:00:00Z"
        const val IF_MATCH = "If-Match"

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
                """{"delete":{"nodeKey":5,"deweyID":"1.3.5","depth":2}},""" +
                """{"update":{"nodeKey":6,"deweyID":"1.3.7","depth":3,"name":"title","type":"string","value":"new"}},""" +
                """{"replace":{"oldNodeKey":7,"newNodeKey":11,"deweyID":"1.3.9","depth":4,""" +
                """"type":"jsonFragment","data":"[1,2]"}}]}"""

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
