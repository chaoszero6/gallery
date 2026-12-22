package app.gallery.data.nextcloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Lets the app talk to a server with a self-signed certificate without switching certificate
 * checks off: the certificate seen at sign-in is remembered (SHA-256), and only that exact one is
 * accepted besides those the phone already trusts. Anyone else's certificate is still refused, so
 * the app password can't be read by someone in the middle.
 */
class ServerTrust(private val saved: () -> String?) {
    /** The certificate accepted while signing in, before there is an account to keep it in. */
    @Volatile var signingIn: String? = null

    private fun accepts(cert: Certificate?): Boolean {
        val pin = signingIn ?: saved() ?: return false
        return cert != null && sha256(cert) == pin
    }

    fun applyTo(b: OkHttpClient.Builder): OkHttpClient.Builder = b.checks(
        Checks { chain, systemCheck -> if (!accepts(chain.firstOrNull())) systemCheck() },
        // Self-signed certificates often don't name the address used (an IP, for example).
        { host, session -> strictHostname.verify(host, session) || accepts(session.leaf()) },
    )

    companion object {
        private val strictHostname: HostnameVerifier by lazy { OkHttpClient().hostnameVerifier }
        private val system: X509ExtendedTrustManager by lazy {
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()
        }

        fun sha256(cert: Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

        /** "ab12cd" as "AB:12:CD", the way browsers and openssl show fingerprints. */
        fun display(sha256: String): String = sha256.uppercase().chunked(2).joinToString(":")

        /**
         * Fingerprint of the server's certificate if the phone doesn't trust it by itself, or null
         * if it does (or the address is not https). An untrusted connection is dropped during the
         * handshake, so nothing is sent over it.
         */
        suspend fun untrustedCertificate(server: String): String? = withContext(Dispatchers.IO) {
            if (!server.startsWith("https://")) return@withContext null
            var refused: Certificate? = null
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .checks(
                    Checks { chain, systemCheck ->
                        try {
                            systemCheck()
                        } catch (e: CertificateException) {
                            refused = chain.firstOrNull()
                            throw e
                        }
                    },
                    { host, session -> strictHostname.verify(host, session).also { if (!it) refused = session.leaf() } },
                )
                .build()
            try {
                client.newCall(Request.Builder().url("$server/").head().build()).await().close()
                null
            } catch (e: IOException) {
                refused?.let { sha256(it) } ?: throw e
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }

        /**
         * True if a request failed because the server's certificate isn't trusted. For a server with
         * several addresses (IPv4 and IPv6), OkHttp throws the first address's error and adds the
         * others as suppressed ones, so those are checked too.
         */
        fun isCertificateError(e: Throwable): Boolean = isCertificateError(e, 8)

        private fun isCertificateError(e: Throwable, depth: Int): Boolean =
            e is CertificateException || e is SSLPeerUnverifiedException ||
                depth > 0 && (listOfNotNull(e.cause) + e.suppressed).any { isCertificateError(it, depth - 1) }

        private fun SSLSession.leaf(): Certificate? = runCatching { peerCertificates.firstOrNull() }.getOrNull()

        private fun OkHttpClient.Builder.checks(tm: Checks, names: HostnameVerifier): OkHttpClient.Builder {
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            return sslSocketFactory(ssl.socketFactory, tm).hostnameVerifier(names)
        }
    }

    /**
     * Runs [check] for each server certificate, giving it the phone's normal check to call. The
     * socket is passed on because Android's check uses it to find the host name.
     */
    private class Checks(private val check: (Array<out X509Certificate>, systemCheck: () -> Unit) -> Unit) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) =
            check(chain) { system.checkServerTrusted(chain, authType, socket) }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) =
            check(chain) { system.checkServerTrusted(chain, authType, engine) }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
            check(chain) { system.checkServerTrusted(chain, authType) }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) = system.checkClientTrusted(chain, authType, socket)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) = system.checkClientTrusted(chain, authType, engine)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
    }
}
