package no.grokbot.stedslogger

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import java.security.cert.X509Certificate
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Dummy host and loopback only (this repo is public). The local TLS server
 * requires SNI for [HOST] and presents a self-signed cert for that name.
 */
class AdbTlsTest {

    companion object {
        private const val HOST = "dashboard.example.test"
        private const val OTHER_HOST = "other.example.test"
        private const val STORE_PASS = "test-only-password"

        /** Checks the name against the certificate SAN/CN (JVM Android stubs do not). */
        val certHostVerifier = HostnameVerifier { hostname, session ->
            val cert = session.peerCertificates.first() as X509Certificate
            val dns = mutableListOf<String>()
            cert.subjectAlternativeNames?.forEach { entry ->
                if (entry[0] as Int == 2) dns += entry[1] as String
            }
            if (dns.isEmpty()) {
                Regex("CN=([^,]+)").find(cert.subjectX500Principal.name)?.groupValues?.get(1)
                    ?.let { dns += it }
            }
            hostname in dns
        }
    }

    private lateinit var workDir: File
    private lateinit var clientFactory: SSLSocketFactory
    private var server: SSLServerSocket? = null
    private var serverThread: Thread? = null

    @Before fun setUp() {
        workDir = File.createTempFile("adbtls", "dir").apply { delete(); mkdir() }
        val ks = File(workDir, "server.jks")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=$HOST", "-validity", "2",
            "-keystore", ks.absolutePath, "-storepass", STORE_PASS, "-keypass", STORE_PASS,
            "-ext", "SAN=dns:$HOST",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed:\n$out", 0, proc.waitFor())

        val store = KeyStore.getInstance("JKS")
        ks.inputStream().use { store.load(it, STORE_PASS.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(store, STORE_PASS.toCharArray())
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(store)

        val serverCtx = SSLContext.getInstance("TLS")
        serverCtx.init(kmf.keyManagers, null, null)
        val ss = serverCtx.serverSocketFactory.createServerSocket(0) as SSLServerSocket
        val params = ss.sslParameters
        params.sniMatchers = listOf(SNIHostName.createSNIMatcher("dashboard\\.example\\.test"))
        ss.sslParameters = params
        ss.needClientAuth = false
        server = ss

        val clientCtx = SSLContext.getInstance("TLS")
        clientCtx.init(null, tmf.trustManagers, null)
        clientFactory = clientCtx.socketFactory
    }

    @After fun tearDown() {
        try { server?.close() } catch (_: Exception) {}
        serverThread?.interrupt()
        workDir.deleteRecursively()
    }

    @Test fun stripIpBrackets_ipv4Unchanged() {
        assertEquals("192.0.2.1", AdbTls.stripIpBrackets("192.0.2.1"))
    }

    @Test fun stripIpBrackets_ipv6() {
        assertEquals("2001:db8::1", AdbTls.stripIpBrackets("[2001:db8::1]"))
    }

    @Test fun sniParameters_setsRequestedHost() {
        val params = AdbTls.sniParameters(javax.net.ssl.SSLContext.getDefault().defaultSSLParameters, HOST)
        val names = params.serverNames
        assertEquals(1, names.size)
        assertEquals(HOST, (names[0] as SNIHostName).asciiName)
    }

    @Test fun openSslSocketToIp_succeedsAndSendsSniForHostname() {
        val ss = server!!
        val port = ss.localPort
        val error = AtomicReference<Throwable?>()
        val seenSni = AtomicReference<List<String>>(emptyList())
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        serverThread = Thread {
            try {
                started.countDown()
                ss.accept().use { raw ->
                    val s = raw as SSLSocket
                    s.startHandshake()
                    val session = s.session
                    val names = if (session is ExtendedSSLSession)
                        session.requestedServerNames.map {
                            if (it is SNIHostName) it.asciiName else it.toString()
                        }
                    else emptyList()
                    seenSni.set(names)
                }
            } catch (e: Exception) {
                error.set(e)
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }
        assertTrue(started.await(2, TimeUnit.SECONDS))

        val sock = AdbTls.openSslSocketToIp(
            ip = "127.0.0.1",
            port = port,
            hostname = HOST,
            connectTimeoutMs = 3_000,
            readTimeoutMs = 3_000,
            socketFactory = clientFactory,
            hostnameVerifier = certHostVerifier,
        )
        sock.use {
            assertTrue(it.isConnected)
            assertTrue(it.session.isValid)
        }
        assertTrue("server handshake did not finish", done.await(3, TimeUnit.SECONDS))
        val serverErr = error.get()
        if (serverErr != null) throw AssertionError("server handshake failed", serverErr)
        assertEquals(listOf(HOST), seenSni.get())
    }

    @Test fun handshakeWithoutSni_sendsNoServerName() {
        val ss = server!!
        val port = ss.localPort
        val done = CountDownLatch(1)
        val seenSni = AtomicReference<List<String>?>(null)
        serverThread = Thread {
            try {
                ss.accept().use { raw ->
                    val s = raw as SSLSocket
                    try { s.startHandshake() } catch (_: Exception) {}
                    val session = s.session
                    seenSni.set(
                        if (session is ExtendedSSLSession)
                            session.requestedServerNames.map {
                                if (it is SNIHostName) it.asciiName else it.toString()
                            }
                        else emptyList(),
                    )
                }
            } catch (_: Exception) {
                if (seenSni.get() == null) seenSni.set(emptyList())
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }

        val ssl = clientFactory.createSocket() as SSLSocket
        try {
            ssl.soTimeout = 3_000
            ssl.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 3_000)
            try { ssl.startHandshake() } catch (_: Exception) {}
        } finally {
            try { ssl.close() } catch (_: Exception) {}
        }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertEquals(
            "a socket that does not set SNI must not present a server name",
            emptyList<String>(),
            seenSni.get() ?: emptyList<String>(),
        )
    }

    @Test fun openSslSocketToIp_rejectsCertificateForDifferentHost() {
        val ss = server!!
        val port = ss.localPort
        val done = CountDownLatch(1)
        serverThread = Thread {
            try { ss.accept().use { it as SSLSocket; it.startHandshake() } } catch (_: Exception) {}
            finally { done.countDown() }
        }.apply { isDaemon = true; start() }

        try {
            AdbTls.openSslSocketToIp(
                ip = "127.0.0.1",
                port = port,
                hostname = OTHER_HOST,
                connectTimeoutMs = 3_000,
                readTimeoutMs = 3_000,
                socketFactory = clientFactory,
                hostnameVerifier = certHostVerifier,
            ).close()
            fail("expected hostname verification to fail")
        } catch (_: SSLPeerUnverifiedException) {
            // expected: requested host is OTHER_HOST, cert is for HOST
        } catch (_: SSLHandshakeException) {
            // some stacks abort earlier because SNI does not match the cert/matcher
        }
        done.await(3, TimeUnit.SECONDS)
    }
}
