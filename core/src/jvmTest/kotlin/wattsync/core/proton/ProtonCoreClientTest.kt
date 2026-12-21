package wattsync.core.proton

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class ProtonCoreClientTest {
    private val server = MockProtonAuthServer()
    private val http = HttpClient(CIO)

    private val session = ProtonSession(
        userId = "user-id-1",
        uid = "uid-1",
        accessToken = "access-token-1",
        refreshToken = "refresh-token-1",
        scope = "full",
    )

    @AfterTest
    fun tearDown() {
        server.close()
        http.close()
    }

    private fun client(identity: ProtonIdentity = IDENTITY) =
        ProtonCoreClient(http, identity, server.authBaseUrl)

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private companion object {
        val IDENTITY = ProtonIdentity(semver = "1.2.3", buildSuffix = "abc123f")
    }

    @Test
    fun userKeysReadsEveryKeyAndSendsTheSessionHeaders() {
        server.userKeysResponse = json(
            """
            {"Code":1000,"Keys":[
              {"ID":"key-1","PrivateKey":"-----BEGIN PGP PRIVATE KEY BLOCK-----key1",
               "Primary":1,"Active":1,"Flags":3},
              {"ID":"key-2","PrivateKey":"-----BEGIN PGP PRIVATE KEY BLOCK-----key2",
               "Primary":0,"Active":1}
            ]}
            """.trimIndent(),
        )

        val keys = runBlocking { client().userKeys(session) }

        assertEquals(2, keys.size)
        assertEquals("key-1", keys[0].keyId)
        assertEquals("-----BEGIN PGP PRIVATE KEY BLOCK-----key1", keys[0].armoredPrivateKey.decodeToString())
        assertTrue(keys[0].primary)
        assertTrue(keys[0].active)
        assertEquals("key-2", keys[1].keyId)
        assertFalse(keys[1].primary)

        val headers = server.headers.getValue("/core/v4/keys")
        assertEquals("uid-1", headers["x-pm-uid"])
        assertEquals("Bearer access-token-1", headers["authorization"])
        assertEquals("external-drive-wattsync@1.2.3-stable+abc123f", headers["x-pm-appversion"])
    }

    @Test
    fun theIdentityIsSentOnEveryRead() {
        server.userKeysResponse = json("""{"Keys":[]}""")
        server.keySaltsResponse = json("""{"KeySalts":[]}""")
        server.addressesResponse = json("""{"Addresses":[]}""")
        server.publicKeysResponse = json("""{"RecipientType":1,"Keys":[]}""")

        runBlocking {
            val client = client()
            client.userKeys(session)
            client.keySalts(session)
            client.addresses(session)
            client.publicKeys(session, "other@example.com")
        }

        for (path in listOf("/core/v4/keys", "/core/v4/keys/salts", "/core/v4/addresses")) {
            assertEquals(
                "external-drive-wattsync@1.2.3-stable+abc123f",
                server.headers.getValue(path)["x-pm-appversion"],
                "no identity on $path",
            )
        }
    }

    @Test
    fun keySaltsAreDecodedAndAKeyWithoutASaltIsDropped() {
        server.keySaltsResponse = json(
            """
            {"Code":1000,"KeySalts":[
              {"ID":"key-1","KeySalt":"AAECAwQFBgcICQoLDA0ODw=="},
              {"ID":"key-2"}
            ]}
            """.trimIndent(),
        )

        val salts = runBlocking { client().keySalts(session) }

        assertEquals(1, salts.size)
        assertEquals("key-1", salts[0].keyId)
        assertContentEquals(ByteArray(16) { it.toByte() }, salts[0].salt)
    }

    @Test
    fun addressesCarryTheirLockedKeysAndTheirOrder() {
        server.addressesResponse = json(
            """
            {"Code":1000,"Addresses":[
              {"ID":"address-2","Email":"second@example.com","Order":2,"Status":1,"Type":1,
               "Keys":[{"ID":"akey-2","PrivateKey":"-----BEGIN PGP PRIVATE KEY BLOCK-----a2",
                        "Token":"-----BEGIN PGP MESSAGE-----t2",
                        "Signature":"-----BEGIN PGP SIGNATURE-----s2","Primary":1,"Active":0,
                        "Flags":2}]},
              {"ID":"address-1","Email":"first@example.com","Order":1,"Status":1,"Type":1,
               "Keys":[{"ID":"akey-1","PrivateKey":"-----BEGIN PGP PRIVATE KEY BLOCK-----a1",
                        "Token":"-----BEGIN PGP MESSAGE-----t1",
                        "Signature":"-----BEGIN PGP SIGNATURE-----s1","Primary":1,"Active":1}]}
            ]}
            """.trimIndent(),
        )

        val addresses = runBlocking { client().addresses(session) }

        assertEquals(listOf("address-2", "address-1"), addresses.map { it.addressId })
        val second = addresses[0]
        assertEquals("second@example.com", second.email)
        assertEquals(2, second.order)
        assertEquals("akey-2", second.keys.single().keyId)
        assertFalse(second.keys.single().active)
        assertTrue(second.keys.single().primary)
        assertTrue(second.keys.single().allowedForEncryption)
        assertFalse(second.keys.single().allowedForVerification)
        assertEquals(ProtonAddressStatus.ENABLED, second.status)
        assertEquals(
            "-----BEGIN PGP MESSAGE-----t2",
            second.keys.single().token.decodeToString(),
        )
        assertTrue(addresses[1].keys.single().active)
    }

    @Test
    fun aRejectedSessionIsReportedAsSuch() {
        server.coreStatus = 401
        server.userKeysResponse = json("""{"Code":401,"Error":"Unauthorized"}""")

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking { client().userKeys(session) }
        }

        assertEquals(ProtonAuthFailure.REJECTED, failure.failure)
        assertTrue(failure.message!!.contains("401"))
    }

    @Test
    fun anAnswerThatIsNotJsonIsAMalformedResponse() {
        server.coreRawBody = "<html>the wrong service answered</html>"

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking { client().addresses(session) }
        }

        assertEquals(ProtonAuthFailure.MALFORMED_RESPONSE, failure.failure)
        assertTrue(failure.message!!.contains("/core/v4/addresses"))
    }

    @Test
    fun anEmptyAnswerIsAnEmptyListRatherThanAFailure() {
        server.userKeysResponse = json("""{"Code":1000}""")

        assertEquals(0, runBlocking { client().userKeys(session) }.size)
    }

    @Test
    fun anotherAddressesPublicKeysAreReadWithTheAddressInTheQuery() {
        server.publicKeysResponse = json(
            """
            {"Code":1000,"RecipientType":1,"Keys":[
              {"Flags":3,"PublicKey":"-----BEGIN PGP PUBLIC KEY BLOCK-----p1"},
              {"Flags":2,"PublicKey":"-----BEGIN PGP PUBLIC KEY BLOCK-----p2"}
            ]}
            """.trimIndent(),
        )

        val answer = runBlocking { client().publicKeys(session, "first+tag@example.com") }

        assertEquals(ProtonRecipientType.INTERNAL, answer.recipientType)
        assertEquals(
            listOf(
                "-----BEGIN PGP PUBLIC KEY BLOCK-----p1",
                "-----BEGIN PGP PUBLIC KEY BLOCK-----p2",
            ),
            answer.keys.map { it.decodeToString() },
        )
        assertEquals("Email=first%2Btag%40example.com", server.queries.getValue("/core/v4/keys"))
        assertEquals("Bearer access-token-1", server.headers.getValue("/core/v4/keys")["authorization"])
    }

    @Test
    fun anAddressOutsideProtonIsNotReportedAsInternal() {
        server.publicKeysResponse = json("""{"Code":1000,"RecipientType":2,"Keys":[]}""")

        val answer = runBlocking { client().publicKeys(session, "somebody@example.com") }

        assertEquals(ProtonRecipientType.EXTERNAL, answer.recipientType)
        assertEquals(0, answer.keys.size)
    }

    @Test
    fun aRecipientTypeThisClientDoesNotKnowIsNotTreatedAsInternal() {
        server.publicKeysResponse = json("""{"Code":1000,"RecipientType":7}""")

        val answer = runBlocking { client().publicKeys(session, "strange@example.com") }

        assertEquals(ProtonRecipientType.UNKNOWN, answer.recipientType)
        assertEquals(0, answer.keys.size)
    }

    @Test
    fun aRefusedPublicKeyLookupIsReportedAsARejection() {
        server.coreStatus = 401
        server.publicKeysResponse = json("""{"Code":401}""")

        val failure = assertFailsWith<ProtonAuthException> {
            runBlocking { client().publicKeys(session, "other@example.com") }
        }

        assertEquals(ProtonAuthFailure.REJECTED, failure.failure)
    }
}
