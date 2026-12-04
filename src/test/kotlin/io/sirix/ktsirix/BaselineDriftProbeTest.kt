package io.sirix.ktsirix

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * TEMPORARY reproduction harness, not part of the shipped suite.
 *
 * It drives the pre-1.0 client against a fake server and prints what each call
 * actually puts on the wire, next to what `docs/CONTRACT.md` requires. Its
 * output is the "fails on main first" record for every drift fixed afterwards.
 */
class BaselineDriftProbeTest {
    private val findings = mutableListOf<String>()

    private fun record(
        id: String,
        expected: String,
        actual: String,
    ) {
        val verdict = if (expected == actual) "PASS" else "FAIL"
        findings += "$verdict  $id\n        required: $expected\n        actual:   $actual"
    }

    /** Drive one throwaway call so the token request leaves the recorded queue. */
    private fun Sirix.warmUpToken(server: MockWebServer) {
        server.enqueue(json("""{"databases":[]}"""))
        runCatching { getInfo(withResources = false) }
        server.takeRequest()
        server.takeRequest()
    }

    private fun json(body: String): MockResponse =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()

    private fun fixture(block: (MockWebServer, Sirix) -> Unit) {
        MockWebServer().use { server ->
            server.start()
            val host = server.url("/").toString().removeSuffix("/")
            val client = SyncClient(host)
            // Serve the camelCase shape THIS client can decode, so each probe below
            // isolates its own drift instead of failing at the token step (KC-AUTH-02).
            server.enqueue(json(TOKEN_CAMEL_CASE))
            val sirix = Sirix(client, AuthenticationManager("admin", "secret", client))
            sirix.warmUpToken(server)
            block(server, sirix)
        }
    }

    @Test
    fun probe() {
        probeTokenRequestBody()
        probeKeycloakTokenDecoding()
        probeAuthModeNoneTokenDecoding()
        probeDatabaseListingType()
        probeDatabaseListingWithoutResources()
        probeDatabaseCreate()
        probeDatabaseInfoShape()
        probePaginationCursor()
        probeMetadataParameter()
        probeDiffParameters()
        probeHistoryAccept()
        probeEtagPath()
        probeUpdatePathAndHeader()
        probeDeletePath()
        probeErrorEnvelope()
        probeJsonStoreQuoting()
        probeJsonStoreDeleteFields()

        println("\n===== BASELINE DRIFT PROBE (pre-fix client) =====")
        findings.forEach(::println)
        val failed = findings.count { it.startsWith("FAIL") }
        println("===== $failed of ${findings.size} contract checks FAIL on this commit =====\n")
    }

    private fun probeTokenRequestBody() {
        MockWebServer().use { server ->
            server.start()
            val client = SyncClient(server.url("/").toString().removeSuffix("/"))
            server.enqueue(json(TOKEN_KEYCLOAK))
            runCatching { AuthenticationManager("admin", "secret", client).getAccessToken() }
            val body = server.takeRequest().body?.utf8()
            record(
                "KC-AUTH-01 POST /token body carries no grant_type",
                "no grant_type",
                if (body?.contains("grant_type") == true) "body=$body" else "no grant_type",
            )
        }
    }

    private fun probeKeycloakTokenDecoding() {
        MockWebServer().use { server ->
            server.start()
            val client = SyncClient(server.url("/").toString().removeSuffix("/"))
            server.enqueue(json(TOKEN_KEYCLOAK))
            val outcome =
                runCatching { AuthenticationManager("admin", "secret", client).getAccessToken() }
                    .fold({ it }, { "threw ${it::class.simpleName}: ${it.message?.lines()?.first()}" })
            record("KC-AUTH-02 snake_case token response decodes", "keycloak-access-token", outcome)
        }
    }

    private fun probeAuthModeNoneTokenDecoding() {
        MockWebServer().use { server ->
            server.start()
            val client = SyncClient(server.url("/").toString().removeSuffix("/"))
            server.enqueue(json(TOKEN_NONE))
            val outcome =
                runCatching { AuthenticationManager("admin", "secret", client).getAccessToken() }
                    .fold({ it }, { "threw ${it::class.simpleName}: ${it.message?.lines()?.first()}" })
            record("KC-AUTH-03 auth.mode=none token response decodes", "auth-mode-none", outcome)
        }
    }

    private fun probeDatabaseListingType() {
        fixture { server, sirix ->
            server.enqueue(json("""{"databases":[{"name":"mydb","type":"json","resources":["orders"]}]}"""))
            val outcome =
                runCatching { sirix.getInfo(withResources = true) }
                    .fold({ "${it.first().name}/${it.first().type}" }, { "threw ${it::class.simpleName}" })
            record("KC-SRV-01 GET / decodes lowercase type", "mydb/JSON", outcome)
        }
    }

    private fun probeDatabaseListingWithoutResources() {
        fixture { server, sirix ->
            server.enqueue(json("""{"databases":[{"name":"mydb","type":"json"}]}"""))
            val outcome =
                runCatching { sirix.getInfo(withResources = false) }
                    .fold({ "decoded, resources=${it.first().resources}" }, { "threw ${it::class.simpleName}" })
            record("KC-SRV-02 absent resources decodes", "decoded, resources=null", outcome)
        }
    }

    private fun probeDatabaseCreate() {
        fixture { server, sirix ->
            server.enqueue(MockResponse.Builder().code(201).build())
            val outcome =
                runCatching { sirix.database("mydb", DbType.JSON).create() }
                    .fold({ "PUT sent" }, { "threw ${it::class.simpleName}: ${it.message}" })
            record("KC-DB-01 PUT /{database} is issued", "PUT sent", outcome)
        }
    }

    private fun probeDatabaseInfoShape() {
        fixture { server, sirix ->
            server.enqueue(json("""{"resources":["orders","customers"]}"""))
            val outcome =
                runCatching { sirix.database("mydb", DbType.JSON).getInfo() }
                    .fold({ "decoded $it" }, { "threw ${it::class.simpleName}" })
            record("KC-DB-02 GET /{database} yields a resource list", "decoded [orders, customers]", outcome)
        }
    }

    private fun probePaginationCursor() {
        fixture { server, sirix ->
            server.enqueue(json("""{"value":[]}"""))
            runCatching {
                sirix.database("mydb", DbType.JSON).getResource("myresource")
                    .read(topLevelLimit = 10, topLevelSkipLastNode = 5)
            }
            val target = server.takeRequest().target
            record(
                "KC-RES-05 pagination cursor is startNodeKey",
                "query carries startNodeKey=5 and no lastTopLevelNodeKey",
                "target=$target",
            )
        }
    }

    private fun probeMetadataParameter() {
        fixture { server, sirix ->
            server.enqueue(json("[]"))
            runCatching {
                sirix.database("mydb", DbType.JSON).getResource("myresource").read(metadataType = MetadataType.ALL)
            }
            val url = server.takeRequest().url
            record(
                "KC-RES-06 withMetaData=true",
                "withMetaData=true",
                "withMetaData=${url.queryParameter("withMetaData")} withMetadata=${url.queryParameter("withMetadata")}",
            )
        }
    }

    private fun probeDiffParameters() {
        fixture { server, sirix ->
            server.enqueue(json("""{"diffs":[]}"""))
            runCatching {
                sirix.database("mydb", DbType.JSON).getResource("myresource")
                    .diff(Revision(revisionNumber = 1) to Revision(revisionNumber = 2), null, null)
            }
            val target = server.takeRequest().target
            record(
                "KC-DIF-01 diff sends first-revision and second-revision",
                "first-revision=1&second-revision=2",
                "target=$target",
            )
        }
    }

    private fun probeHistoryAccept() {
        fixture { server, sirix ->
            server.enqueue(json(HISTORY))
            runCatching { sirix.database("mydb", DbType.XML).getResource("myresource").history() }
            val accept = server.takeRequest().headers["Accept"]
            record("KC-HIS-01 history asks for application/json", "application/json", "$accept")
        }
    }

    private fun probeEtagPath() {
        fixture { server, sirix ->
            server.enqueue(MockResponse.Builder().code(200).addHeader("ETag", "42").build())
            runCatching { sirix.database("mydb", DbType.JSON).getResource("myresource").getEtag(2) }
            val path = server.takeRequest().url.encodedPath
            record("KC-RES-02 HEAD path carries the database", "/mydb/myresource", path)
        }
    }

    private fun probeUpdatePathAndHeader() {
        fixture { server, sirix ->
            server.enqueue(json("[]"))
            runCatching {
                sirix.database("mydb", DbType.JSON).getResource("myresource")
                    .update(2, """{"a":1}""", Insert.RIGHT, etag = "42")
            }
            val request = server.takeRequest()
            record("KC-RES-07 update path carries the database", "/mydb/myresource", request.url.encodedPath)
            record(
                "KC-RES-08 the precondition goes in If-Match",
                "If-Match=42",
                "If-Match=${request.headers["If-Match"]} ETag=${request.headers["ETag"]}",
            )
        }
    }

    private fun probeDeletePath() {
        fixture { server, sirix ->
            server.enqueue(MockResponse.Builder().code(204).build())
            runCatching { sirix.database("mydb", DbType.JSON).getResource("myresource").delete() }
            val path = server.takeRequest().url.encodedPath
            record("KC-RES-09 delete path carries the database", "/mydb/myresource", path)
        }
    }

    private fun probeErrorEnvelope() {
        fixture { server, sirix ->
            server.enqueue(
                MockResponse.Builder().code(404)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"statusCode":404,"message":"Node with ID 9 not found."}""")
                    .build(),
            )
            val outcome =
                runCatching { sirix.database("mydb", DbType.JSON).getResource("myresource").read(nodeId = 9) }
                    .fold({ "returned $it" }, { "${it::class.simpleName}" })
            record("KC-ERR-02 404 raises a distinguishable type", "SirixNotFoundException", outcome)
        }
    }

    private fun probeJsonStoreQuoting() {
        fixture { server, sirix ->
            server.enqueue(json(""))
            runCatching {
                sirix.database("mydb", DbType.JSON).getJsonStore("myresource").insertOne("""{"name":"it's"}""")
            }
            val body = server.takeRequest().body?.utf8()
            record(
                "KC-STO-01 a quote in the payload is escaped",
                """query contains jn:parse('{"name":"it''s"}')""",
                "body=$body",
            )
        }
    }

    private fun probeJsonStoreDeleteFields() {
        fixture { server, sirix ->
            server.enqueue(json(""))
            runCatching {
                sirix.database("mydb", DbType.JSON).getJsonStore("myresource").deleteFieldsByKey(3, listOf("a", "b"))
            }
            val body = server.takeRequest().body?.utf8()
            record(
                "KC-STO-02 deleteFieldsByKey declares the variable it iterates",
                """query declares let ${'$'}fields""",
                "body=$body",
            )
        }
    }

    private companion object {
        const val TOKEN_KEYCLOAK =
            """{"access_token":"keycloak-access-token","token_type":"Bearer","expires_in":300,""" +
                """"refresh_token":"keycloak-refresh-token","refresh_expires_in":1800}"""
        const val TOKEN_CAMEL_CASE =
            """{"accessToken":"camel","expiresIn":300,"refreshToken":"camel-refresh"}"""
        const val TOKEN_NONE =
            """{"access_token":"auth-mode-none","token_type":"Bearer","preferred_username":"admin"}"""
        const val HISTORY =
            """{"history":[{"revision":1,"revisionTimestamp":"2024-01-09T15:30:00Z","author":"admin","commitMessage":""}]}"""

        @Suppress("unused")
        val UNUSED: Instant = Instant.EPOCH
    }
}
