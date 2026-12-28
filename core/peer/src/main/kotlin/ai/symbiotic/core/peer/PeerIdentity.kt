package ai.symbiotic.core.peer

import ai.symbiotic.core.contracts.mesh.Digest
import java.io.File
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import okhttp3.tls.HeldCertificate

/**
 * A device's long-lived key and self-signed certificate. Peers know each other by certificate
 * fingerprint, exchanged once while pairing, so no certificate authority is involved.
 */
class PeerIdentity private constructor(private val held: HeldCertificate) {
  val fingerprint: Digest = held.certificate.fingerprint()

  /** TLS that presents this identity and accepts only certificates that [accept] approves. */
  internal fun sslContext(accept: (Digest) -> Boolean): SSLContext {
    val password = CharArray(0)
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
      load(null, null)
      setKeyEntry("peer", held.keyPair.private, password, arrayOf(held.certificate))
    }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
    return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(PinnedTrust(accept)), SecureRandom()) }
  }

  companion object {
    /** Loads the identity in [file], creating it on first use. The file holds a private key. */
    fun loadOrCreate(file: File, name: String): PeerIdentity {
      if (file.exists()) return PeerIdentity(HeldCertificate.decode(file.readText()))
      val held = HeldCertificate.Builder().commonName(name).ecdsa256().duration(3_650, TimeUnit.DAYS).build()
      file.parentFile?.mkdirs()
      val temp = File(file.parentFile, "${file.name}.tmp")
      temp.createNewFile()
      temp.setReadable(false, false)
      temp.setReadable(true, true)
      temp.writeText(held.certificatePem() + held.privateKeyPkcs8Pem())
      check(temp.renameTo(file)) { "Cannot store the peer identity" }
      return PeerIdentity(held)
    }

    internal fun X509Certificate.fingerprint(): Digest = Digest.of(encoded)

    internal fun peerFingerprint(socket: SSLSocket): Digest =
      (socket.session.peerCertificates.first() as X509Certificate).fingerprint()
  }

  private class PinnedTrust(private val accept: (Digest) -> Boolean) : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
      val leaf = chain?.firstOrNull() ?: throw CertificateException("The peer sent no certificate")
      leaf.checkValidity()
      if (!accept(leaf.fingerprint())) throw CertificateException("The peer is not paired with this device")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
  }
}
