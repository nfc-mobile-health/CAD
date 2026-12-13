package com.example.cad

import com.example.cad.crypto.CadCrypto
import com.example.cad.crypto.SecureSession
import com.example.cad.crypto.TestPki
import com.example.cad.protocol.Apdu
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Checks every primitive against vectors made by gen_vectors.py from mcard_cad.py. */
class Phase3CryptoTest {
    private fun h(s: String) = CadCrypto.hex(s)
    private val v = GoldenVectors
    private val ca = CadCrypto.publicKey(h(TestPki.CA_MODULUS))

    @Test
    fun kdfMatchesReference() {
        assertArrayEquals(h(v.KENC), CadCrypto.kdf(1, h(v.HTK), h(v.N1), h(v.N2)))
        assertArrayEquals(h(v.KMAC), CadCrypto.kdf(2, h(v.HTK), h(v.N1), h(v.N2)))
    }

    @Test
    fun cmacMatchesReferenceForEmptyFullAndPartialBlocks() {
        val msg = h(v.CMAC_MSG_40)
        assertArrayEquals(h(v.CMAC_0), CadCrypto.cmac(h(v.KMAC), msg.copyOf(0)))
        assertArrayEquals(h(v.CMAC_16), CadCrypto.cmac(h(v.KMAC), msg.copyOf(16)))
        assertArrayEquals(h(v.CMAC_40), CadCrypto.cmac(h(v.KMAC), msg))
    }

    @Test
    fun secureFramesMatchReference() {
        val s = SecureSession(h(v.KENC), h(v.KMAC))
        val f1 = s.wrap(Apdu.GET_INFO)
        assertArrayEquals(Apdu.secureApdu(h(v.CMD_GET_INFO_CTR1)), f1)
        assertArrayEquals(h(v.REPLY_INFO_CTR1_PLAIN), s.unwrap(Apdu.response(h(v.REPLY_INFO_CTR1))))
        assertArrayEquals(Apdu.secureApdu(h(v.CMD_ADD_RECORD_P1_01_CTR2)), s.wrap(Apdu.addRecord(h(v.MAX_BLOB))))
    }

    @Test(expected = SecurityException::class)
    fun tamperedReplyIsRejected() {
        val s = SecureSession(h(v.KENC), h(v.KMAC))
        s.wrap(Apdu.GET_INFO)
        val bad = h(v.REPLY_INFO_CTR1)
        bad[0] = (bad[0].toInt() xor 1).toByte()
        s.unwrap(Apdu.response(bad))
    }

    @Test
    fun oaepDecryptsReferenceCiphertext() {
        val key = CadCrypto.parsePrivateKey(GoldenVectors.CAD_KEY_PEM)
        assertArrayEquals(h(v.OAEP_SECRET), CadCrypto.decryptRsa(h(v.OAEP_TO_CAD), key))
    }

    @Test
    fun compactCertificateChecksRoleAndSignature() {
        val card = h(v.CARD_CERT)
        assertNotNull(CadCrypto.parseCert(card, ca, CadCrypto.ROLE_CARD))
        assertNotNull(CadCrypto.parseCert(h(GoldenVectors.CAD_CERT), ca, CadCrypto.ROLE_CAD))
        assertNull("wrong role", CadCrypto.parseCert(h(GoldenVectors.CAD_CERT), ca, CadCrypto.ROLE_CARD))
        assertNull("bad signature", CadCrypto.parseCert(card.copyOf().also { it[529] = (it[529] + 1).toByte() }, ca, CadCrypto.ROLE_CARD))
        assertNull("modulus swapped", CadCrypto.parseCert(card.copyOf().also { it[100] = (it[100] + 1).toByte() }, ca, CadCrypto.ROLE_CARD))
        assertNull("short", CadCrypto.parseCert(card.copyOf(529), ca, CadCrypto.ROLE_CARD))
    }

    @Test
    fun nonceIncrementCarries() {
        assertArrayEquals(ByteArray(16), CadCrypto.incrementNonce(ByteArray(16) { 0xFF.toByte() }))
        assertArrayEquals(ByteArray(16).also { it[14] = 1 }, CadCrypto.incrementNonce(ByteArray(16).also { it[15] = 0xFF.toByte() }))
    }
}
