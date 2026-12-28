package ai.symbiotic.core.peer

import ai.symbiotic.core.contracts.mesh.Digest
import java.io.IOException
import java.math.BigInteger
import org.bouncycastle.crypto.CryptoException
import org.bouncycastle.crypto.agreement.jpake.JPAKEParticipant
import org.bouncycastle.crypto.agreement.jpake.JPAKERound1Payload
import org.bouncycastle.crypto.agreement.jpake.JPAKERound2Payload
import org.bouncycastle.crypto.agreement.jpake.JPAKERound3Payload

/**
 * The beacon and the initial TLS peer are untrusted. Prove knowledge of the displayed PIN
 * with Bouncy Castle's J-PAKE, using the actual TLS certificates as participant IDs. Never
 * accept IDs supplied in a message, transmit the PIN, or persist trust before confirmation.
 */
internal fun PeerConnection.confirmPin(pin: String, phone: Digest, mac: Digest, onMac: Boolean) {
  val phoneId = "phone/${phone.sha256Hex}"
  val macId = "mac/${mac.sha256Hex}"
  val other = if (onMac) phoneId else macId
  val participant = JPAKEParticipant(if (onMac) macId else phoneId, pin.toCharArray())

  fun exchange(vararg fields: BigInteger): List<BigInteger> {
    send(PeerMessage.Round(fields.map { it.toString(16) }))
    val reply = receive(8192)
    if (reply is PeerMessage.Failure) throw IOException(reply.message)
    if (reply !is PeerMessage.Round || reply.values.size != fields.size) throw IOException("Invalid pairing reply")
    return reply.values.map {
      // The library's default group is 3072 bits. The confirmation tag can be signed.
      require(it.length in 1..769)
      BigInteger(it, 16)
    }
  }

  try {
    val first = participant.createRound1PayloadToSend()
    val one = exchange(first.gx1, first.gx2, *first.knowledgeProofForX1, *first.knowledgeProofForX2)
    participant.validateRound1PayloadReceived(
      JPAKERound1Payload(other, one[0], one[1], arrayOf(one[2], one[3]), arrayOf(one[4], one[5])),
    )
    val second = participant.createRound2PayloadToSend()
    val two = exchange(second.a, *second.knowledgeProofForX2s)
    participant.validateRound2PayloadReceived(JPAKERound2Payload(other, two[0], arrayOf(two[1], two[2])))
    val key = participant.calculateKeyingMaterial()
    val tag = exchange(participant.createRound3PayloadToSend(key).macTag).single()
    participant.validateRound3PayloadReceived(JPAKERound3Payload(other, tag), key)
  } catch (e: CryptoException) {
    throw IOException("The code didn’t match. Check the current code on your Mac.", e)
  } catch (e: RuntimeException) {
    throw IOException("Invalid pairing reply", e)
  }
}
