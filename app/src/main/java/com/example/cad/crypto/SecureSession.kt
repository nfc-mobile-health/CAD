package com.example.cad.crypto

import com.example.cad.nfc.CardTransport
import com.example.cad.protocol.Apdu
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey

/**
 * The applet's secure channel. Each command uses a fresh counter value:
 * IV = AES(Kenc, block), MAC = CMAC(Kmac, block || ciphertext), block = direction | 0 | counter.
 */
class SecureSession(private val kenc: ByteArray, private val kmac: ByteArray) {
    private var ctr = 0

    /** Wraps a plain short APDU (CLA INS P1 P2 [Lc data] Le). The card receives INS P1 P2 data. */
    fun wrap(plaintextApdu: ByteArray): ByteArray {
        val data = if (plaintextApdu.size > 5) {
            plaintextApdu.copyOfRange(5, 5 + (plaintextApdu[4].toInt() and 0xFF))
        } else {
            byteArrayOf()
        }
        ctr++
        val blk = CadCrypto.smBlock(0, ctr)
        val c = CadCrypto.cbc(kenc, CadCrypto.aesEcb(kenc, blk), CadCrypto.pad(plaintextApdu.copyOfRange(1, 4) + data), true)
        return Apdu.secureApdu(c + CadCrypto.cmac(kmac, blk + c))
    }

    /** Checks and decrypts the reply to the last [wrap]. Returns the inner response: data || SW. */
    fun unwrap(secureResponse: ByteArray): ByteArray {
        val st = Apdu.status(secureResponse)
        if (st == Apdu.SW_NO_SECURE_SESSION) throw CardLockedException("Card reported no secure session (6982)")
        if (st != Apdu.SW_SUCCESS) throw SecurityException("Secure channel refused: ${st?.toString(16)}")
        val d = Apdu.data(secureResponse)
        if (d.size < 32 || d.size % 16 != 0) throw SecurityException("Bad secure reply length ${d.size}")
        val blk = CadCrypto.smBlock(1, ctr)
        val c = d.copyOf(d.size - 16)
        if (!MessageDigest.isEqual(CadCrypto.cmac(kmac, blk + c), d.copyOfRange(d.size - 16, d.size))) {
            throw SecurityException("Card reply MAC is wrong")
        }
        return CadCrypto.unpad(CadCrypto.cbc(kenc, CadCrypto.aesEcb(kenc, blk), c, false))?.takeIf { it.size >= 2 }
            ?: throw SecurityException("Bad secure reply padding")
    }

    companion object {
        private const val CHUNK = 200

        /** The paper's five messages, as the applet runs them (docs/mutual-auth.md section 2). */
        suspend fun establish(
            transport: CardTransport,
            cadCert: ByteArray = CadCrypto.hex(TestPki.CAD_CERT),
            cadPrivateKey: PrivateKey = CadCrypto.parsePrivateKey(TestPki.CAD_KEY_PEM),
            caKey: PublicKey = CadCrypto.publicKey(CadCrypto.hex(TestPki.CA_MODULUS)),
        ): SecureSession = try {
            val total = u16(chained(transport, Apdu.INS_AUTH1, cadCert))                 // message 1
            if (total != CadCrypto.CERT_LEN + 256) throw AuthenticationException("Unexpected message 2 length $total")
            val m2 = readOut(transport, total)                                           // message 2
            val cardKey = CadCrypto.parseCert(m2.copyOf(CadCrypto.CERT_LEN), caKey, CadCrypto.ROLE_CARD)
                ?: throw AuthenticationException("Card certificate rejected")
            val n1 = CadCrypto.decryptRsa(m2.copyOfRange(CadCrypto.CERT_LEN, total), cadPrivateKey)
            if (n1.size != 16) throw AuthenticationException("N1 was ${n1.size} bytes")
            val n2 = CadCrypto.random(16)
            chained(transport, Apdu.INS_AUTH2, CadCrypto.encryptRsa(CadCrypto.incrementNonce(n1) + n2, cardKey)) // 3
            val ack = CadCrypto.decryptRsa(readOut(transport, 256), cadPrivateKey)      // message 4
            if (!MessageDigest.isEqual(ack, CadCrypto.incrementNonce(n2))) {
                throw AuthenticationException("Card did not prove N2+1")
            }
            val htk = CadCrypto.random(16)
            chained(transport, Apdu.INS_AUTH3, CadCrypto.encryptRsa(htk, cardKey))       // message 5
            SecureSession(CadCrypto.kdf(1, htk, n1, n2), CadCrypto.kdf(2, htk, n1, n2))
        } catch (e: GeneralSecurityException) {
            throw AuthenticationException("Handshake crypto failed", e)
        }

        /** Sends a message in 200-byte chunks: CLA 90 while more follows, CLA 80 on the last. */
        private suspend fun chained(transport: CardTransport, ins: Int, data: ByteArray): ByteArray {
            var resp = byteArrayOf()
            for (off in data.indices step CHUNK) {
                val end = minOf(off + CHUNK, data.size)
                resp = transport.exchange(Apdu.chainPart(ins, end == data.size, data.copyOfRange(off, end)))
                val st = Apdu.status(resp)
                if (st != Apdu.SW_SUCCESS) throw AuthenticationException("Card refused INS ${ins.toString(16)}: ${st?.toString(16)}")
            }
            return Apdu.data(resp)
        }

        private suspend fun readOut(transport: CardTransport, total: Int): ByteArray {
            var out = byteArrayOf()
            while (out.size < total) {
                val resp = transport.exchange(Apdu.readOut(out.size))
                val d = Apdu.data(resp)
                if (Apdu.status(resp) != Apdu.SW_SUCCESS || d.isEmpty()) throw AuthenticationException("READ_OUT failed")
                out += d
            }
            if (out.size != total) throw AuthenticationException("READ_OUT returned ${out.size} of $total bytes")
            return out
        }

        private fun u16(d: ByteArray): Int =
            if (d.size == 2) ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF) else -1
    }
}

open class AuthenticationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
open class CardLockedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
