package no.grokbot.stedslogger

import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * TLS client used by the dashboard fallback-IP path: connect to an address
 * (typically an IP literal, so no DNS is needed) while sending SNI and
 * verifying the certificate against the real host name.
 *
 * SNI must be set on an *unconnected* SSLSocket *before* [SSLSocket.connect]
 * / [SSLSocket.startHandshake]. Wrapping an already-connected Socket with
 * [SSLSocketFactory.createSocket] can emit the ClientHello first on some
 * Android 13+ Conscrypt versions; servers that require SNI then abort the
 * handshake (TLS internal_error).
 */
internal object AdbTls {

    /** Strip surrounding brackets from an IPv6 literal (`[2001:db8::1]`). */
    fun stripIpBrackets(ip: String): String =
        ip.trim().removePrefix("[").removeSuffix("]")

    /** SSL parameters that request [hostname] in the SNI extension. */
    fun sniParameters(base: javax.net.ssl.SSLParameters, hostname: String): javax.net.ssl.SSLParameters {
        base.serverNames = listOf(SNIHostName(hostname))
        return base
    }

    /**
     * Opens a TLS connection to [ip]:[port], sending SNI for [hostname] before
     * the handshake, and checks the certificate against [hostname] (not [ip])
     * with the default hostname verifier.
     */
    fun openSslSocketToIp(
        ip: String,
        port: Int,
        hostname: String,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 10_000,
        socketFactory: SSLSocketFactory = SSLContext.getDefault().socketFactory,
        hostnameVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    ): SSLSocket {
        val ssl = socketFactory.createSocket() as SSLSocket
        ssl.sslParameters = sniParameters(ssl.sslParameters, hostname)
        ssl.soTimeout = readTimeoutMs
        try {
            ssl.connect(
                InetSocketAddress(InetAddress.getByName(stripIpBrackets(ip)), port),
                connectTimeoutMs,
            )
            ssl.startHandshake()
            if (!hostnameVerifier.verify(hostname, ssl.session)) {
                throw SSLPeerUnverifiedException("certificate does not match $hostname")
            }
            return ssl
        } catch (e: Exception) {
            try { ssl.close() } catch (_: Exception) {}
            throw e
        }
    }
}
