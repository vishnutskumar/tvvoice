package local.tvvoice

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Authenticated TOFU TLS pinning for Local LAN Host Docker containers.
 *
 * - During `POST /pair` (6-character single-use pairing code), captures the server's leaf X.509
 *   SHA-256 fingerprint so it can be pinned once the host proves knowledge of the pairing code.
 * - On every subsequent LAN call, strictly enforces that exact SHA-256 certificate pin (blocking
 *   MITM and working seamlessly with Docker's auto-generated local TLS certs across all releases).
 * - Public HTTPS cloud endpoints use Android's standard system trust anchors (`network.xml`).
 */
internal object LanTlsTrust {
    fun sha256Hex(cert: X509Certificate): String = MessageDigest.getInstance("SHA-256")
        .digest(cert.encoded)
        .joinToString("") { "%02x".format(it) }

    /**
     * Opens an [HttpURLConnection] configured for either:
     * 1. Strict SHA-256 certificate pinning when [pinnedSha256] is non-blank, OR
     * 2. Pairing-time fingerprint capture when [captureFingerprint] is provided (ONLY for `POST /pair`), OR
     * 3. Default Android `network.xml` trust anchors (system CAs + optional local `@raw/tvca`).
     */
    fun openConnection(
        urlStr: String,
        pinnedSha256: String = "",
        captureFingerprint: AtomicReference<String?>? = null
    ): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        if (conn !is HttpsURLConnection) return conn

        val normalizedPin = pinnedSha256.trim().lowercase()
        if (normalizedPin.isNotEmpty()) {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val leaf = chain.firstOrNull()
                        ?: throw CertificateException("Empty server certificate chain")
                    val observed = sha256Hex(leaf)
                    if (!observed.equals(normalizedPin, ignoreCase = true)) {
                        throw CertificateException("Host TLS certificate pin mismatch — re-pair required")
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf(tm), SecureRandom())
            conn.sslSocketFactory = sslCtx.socketFactory
            conn.hostnameVerifier = HostnameVerifier { _, session ->
                val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@HostnameVerifier false
                sha256Hex(leaf).equals(normalizedPin, ignoreCase = true)
            }
        } else if (captureFingerprint != null) {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val leaf = chain.firstOrNull()
                        ?: throw CertificateException("Empty server certificate chain")
                    captureFingerprint.set(sha256Hex(leaf))
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf(tm), SecureRandom())
            conn.sslSocketFactory = sslCtx.socketFactory
            conn.hostnameVerifier = HostnameVerifier { _, session ->
                session.peerCertificates.firstOrNull() is X509Certificate
            }
        }
        return conn
    }
}
