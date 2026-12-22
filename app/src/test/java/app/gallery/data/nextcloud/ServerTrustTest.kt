package app.gallery.data.nextcloud

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Test

class ServerTrustTest {
    private val servers = mutableListOf<MockWebServer>()
    private val cert = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName("localhost").build()

    @After fun tearDown() = servers.forEach { it.close() }

    private fun https(c: HeldCertificate): MockWebServer = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(c).build().sslSocketFactory())
        start()
        servers += this
    }

    private fun MockWebServer.base() = url("/").toString().trimEnd('/')
    private fun ok(body: String = "{}", code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
    private fun get(s: MockWebServer) = Request.Builder().url(s.url("/x")).build()

    @Test fun `self-signed is refused by default`() = runTest {
        val s = https(cert)
        val e = runCatching { baseHttpClient { null }.text(get(s)) }.exceptionOrNull()!!
        assertThat(ServerTrust.isCertificateError(e)).isTrue()
        assertThat(s.requestCount).isEqualTo(0)
    }

    @Test fun `reading the certificate sends no request, and only that certificate is then accepted`() = runTest {
        val s = https(cert)
        val pin = ServerTrust.untrustedCertificate(s.base())
        assertThat(pin).isEqualTo(ServerTrust.sha256(cert.certificate))
        assertThat(s.requestCount).isEqualTo(0)

        val http = baseHttpClient(ServerTrust { pin }) { null }
        s.enqueue(ok("hi"))
        assertThat(http.text(get(s))).isEqualTo("hi")

        val impostor = https(HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName("localhost").build())
        val e = runCatching { http.text(get(impostor)) }.exceptionOrNull()!!
        assertThat(ServerTrust.isCertificateError(e)).isTrue()
        assertThat(impostor.requestCount).isEqualTo(0)
    }

    @Test fun `the allowed certificate may name another address`() = runTest {
        val other = HeldCertificate.Builder().commonName("nas").addSubjectAlternativeName("nas.lan").build()
        val s = https(other)
        s.enqueue(ok("hi"))
        val trust = ServerTrust { null }.apply { signingIn = ServerTrust.untrustedCertificate(s.base()) }
        assertThat(baseHttpClient(trust) { null }.text(get(s))).isEqualTo("hi")
    }

    @Test fun `an unreachable server is not reported as a certificate`() = runTest {
        val s = https(cert)
        val base = s.base()
        s.close()
        val e = runCatching { ServerTrust.untrustedCertificate(base) }.exceptionOrNull()!!
        assertThat(ServerTrust.isCertificateError(e)).isFalse()
    }

    @Test fun `login polling survives a lost connection`() = runTest {
        val s = MockWebServer().apply { start(); servers += this }
        val http = baseHttpClient { null }
        // Two drops: OkHttp may silently retry the first one itself.
        repeat(2) { s.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()) }
        s.enqueue(ok("", 404))
        s.enqueue(ok("""{"server":"${s.base()}","loginName":"alice","appPassword":"secret"}"""))
        val started = LoginFlow.Started(s.base(), "${s.base()}/poll", "T", s.base())
        assertThat(LoginFlow(http, MemoriesApi(http) { null }).poll(started)?.appPassword).isEqualTo("secret")
    }

    @Test fun `a refused password mentions two-factor and is tried once`() = runTest {
        val s = MockWebServer().apply { start(); servers += this }
        val http = baseHttpClient { null }
        s.enqueue(ok("", 401))
        val e = runCatching { LoginFlow(http, MemoriesApi(http) { null }).finish(LoginFlow.Credentials2(s.base(), "alice", "real-password")) }.exceptionOrNull()
        assertThat(e).isInstanceOf(LoginFlow.RejectedException::class.java)
        assertThat(e).hasMessageThat().contains("two-factor")
        assertThat(s.requestCount).isEqualTo(1)
    }
}
