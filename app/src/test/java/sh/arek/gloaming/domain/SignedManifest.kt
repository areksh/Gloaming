package sh.arek.gloaming.domain

import sh.arek.gloaming.data.CachedManifest
import sh.arek.gloaming.data.ManifestRepository
import sh.arek.gloaming.data.ManifestStore
import sh.arek.gloaming.net.HttpFetcher
import sh.arek.gloaming.net.HttpResult

/**
 * A manifest the repository will accept, for the pass and calendar poller
 * tests that need the forecast endpoint out of it.
 *
 * The repository verifies before it parses, so this is a real signature over
 * these exact bytes - the same pair `SkyPollerTest` carries. Served from memory;
 * nothing here goes near a network.
 */
object SignedManifest {

    private const val URL = "https://sky.arek.sh/v1/index.json"

    private fun hex(v: String) = v.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val publicKey = hex("225e9e2dbb74f7daedc7ff9d9f5bda8714068a2ad7ecf27a312838fc6bc6d93d")
    private val signature = hex(
        "ca47a38885037b3646291bfd9f6e6d14e89c1381ed966e07f42a6ec581aa6388" +
            "1343eed0721ef7c67e0987ff32ca90f0f7a6da3de03daf0554739e73d8cf6f0f",
    )
    private val body = (
        """{"schema":1,"min_supported_version":1,"message":null,""" +
            """"endpoints":{"status":"https://sky.arek.sh/v1/status.json",""" +
            """"oval":"https://sky.arek.sh/v1/oval.bin",""" +
            """"weather":"https://api.open-meteo.com/v1/forecast"}}"""
        ).toByteArray()

    private object Served : HttpFetcher {
        override suspend fun get(url: String, etag: String?): HttpResult = when (url) {
            URL -> HttpResult.Ok(body, "etag")
            "$URL.sig" -> HttpResult.Ok(signature, "etag")
            else -> throw java.io.IOException("no network in this test")
        }
    }

    private class Held(var stored: CachedManifest? = null) : ManifestStore {
        override fun read() = stored
        override fun write(cached: CachedManifest) { stored = cached }
        override fun writtenAt(): Long? = null
    }

    fun repository() = ManifestRepository(Served, Held(), publicKey, URL)

    /**
     * A manifest that names [endpoints], for a test that needs one the pair
     * above does not carry - the elements, say.
     *
     * Signed here, with a key made for the one repository: the repository
     * checks a real Ed25519 signature, and the JDK can make one.
     */
    fun naming(endpoints: Map<String, String>): ManifestRepository {
        val keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val named = endpoints.entries.joinToString(",") { (key, url) -> "\"$key\":\"$url\"" }
        val body = """{"schema":1,"min_supported_version":1,"message":null,"endpoints":{$named}}"""
            .toByteArray()
        val signature = java.security.Signature.getInstance("Ed25519").run {
            initSign(keys.private)
            update(body)
            sign()
        }
        // The X.509 encoding of an Ed25519 key ends in the 32 raw bytes.
        val publicKey = keys.public.encoded.takeLast(32).toByteArray()
        val served = object : HttpFetcher {
            override suspend fun get(url: String, etag: String?): HttpResult = when (url) {
                URL -> HttpResult.Ok(body, "etag")
                "$URL.sig" -> HttpResult.Ok(signature, "etag")
                else -> throw java.io.IOException("no network in this test")
            }
        }
        return ManifestRepository(served, Held(), publicKey, URL)
    }
}
