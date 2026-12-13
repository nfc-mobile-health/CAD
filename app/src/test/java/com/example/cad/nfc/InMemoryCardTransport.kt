package com.example.cad.nfc

import com.example.cad.GoldenVectors
import com.example.cad.crypto.CadCrypto
import com.example.cad.crypto.TestPki
import com.example.cad.protocol.Apdu
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey

/**
 * In-memory model of MCardApplet: the same handshake, channel, status words and limits
 * (10 records, 2,048-byte ring). Plays the hmCard with the hmCard's test key.
 */
class InMemoryCardTransport(
    private val basicInfo: ByteArray? = null,
    private val cardCert: ByteArray = CadCrypto.hex(GoldenVectors.CARD_CERT),
    private val cardKey: PrivateKey = CadCrypto.parsePrivateKey(GoldenVectors.CARD_KEY_PEM),
    private val caKey: PublicKey = CadCrypto.publicKey(CadCrypto.hex(TestPki.CA_MODULUS)),
    /** false lets Phase 1 and 2 tests send data commands in the clear; the applet always needs a session. */
    var requireSecureSession: Boolean = false,
) : CardTransport {
    companion object {
        const val MAX_RECORDS = 10
        const val RING_SIZE = 2048
        private const val PAGE = 200
        private const val IDLE = 0
        private const val M2 = 1
        private const val M4 = 2
        private const val SESSION = 3
    }

    private val records = ArrayList<ByteArray>() // newest first
    private var state = IDLE
    private val rx = ByteArrayOutputStream()
    private var out = byteArrayOf()
    private var cadKey: PublicKey? = null
    private var n1 = byteArrayOf()
    private var n2 = byteArrayOf()
    private var kenc = byteArrayOf()
    private var kmac = byteArrayOf()
    private var ctr = 0

    val sessionOpen: Boolean get() = state == SESSION

    private fun endSession() {
        state = IDLE
        rx.reset()
        out = byteArrayOf()
        ctr = 0
    }

    override suspend fun exchange(command: ByteArray): ByteArray {
        if (command.contentEquals(Apdu.SELECT)) {
            endSession()
            return sw(Apdu.SW_SUCCESS)
        }
        if (command.size < 4) return sw(Apdu.SW_WRONG_LENGTH)
        val cla = command[0].toInt() and 0xFF
        val ins = command[1].toInt() and 0xFF
        val isAuth = ins == Apdu.INS_AUTH1 || ins == Apdu.INS_AUTH2 || ins == Apdu.INS_AUTH3
        if (cla != 0x80 && !(cla == 0x90 && isAuth)) return sw(Apdu.SW_CLA_NOT_SUPPORTED)
        val body = if (command.size > 5) command.copyOfRange(5, 5 + (command[4].toInt() and 0xFF)) else byteArrayOf()
        return try {
            when {
                isAuth -> auth(ins, cla == 0x80, body)
                ins == Apdu.INS_READ_OUT -> readOut(command)
                ins == Apdu.INS_SECURE -> secure(body)
                ins in listOf(0x00, 0x02, 0x10, 0x12) ->
                    if (requireSecureSession) sw(Apdu.SW_NO_SECURE_SESSION) else inner(ins, command[2], command[3], body)
                else -> sw(Apdu.SW_INS_NOT_SUPPORTED)
            }
        } catch (_: GeneralSecurityException) {
            fail()
        }
    }

    override fun close() = Unit

    private fun fail(): ByteArray {
        endSession()
        return sw(Apdu.SW_NO_SECURE_SESSION)
    }

    private fun auth(ins: Int, last: Boolean, chunk: ByteArray): ByteArray {
        val want = when (ins) {
            Apdu.INS_AUTH1 -> IDLE
            Apdu.INS_AUTH2 -> M2
            else -> M4
        }
        if (ins == Apdu.INS_AUTH1 && rx.size() == 0) endSession() // a new AUTH_1 ends any session
        else if (state != want) return fail()
        val total = if (ins == Apdu.INS_AUTH1) CadCrypto.CERT_LEN else 256
        rx.write(chunk)
        val end = rx.size()
        if (chunk.isEmpty() || end > total || last != (end == total)) return fail()
        if (!last) return sw(Apdu.SW_SUCCESS)
        val msg = rx.toByteArray()
        rx.reset()
        when (ins) {
            Apdu.INS_AUTH1 -> {
                val key = CadCrypto.parseCert(msg, caKey, CadCrypto.ROLE_CAD) ?: return fail()
                cadKey = key
                n1 = CadCrypto.random(16)
                out = cardCert + CadCrypto.encryptRsa(n1, key)
                state = M2
            }
            Apdu.INS_AUTH2 -> {
                val p = CadCrypto.decryptRsa(msg, cardKey)
                if (p.size != 32 || !MessageDigest.isEqual(p.copyOf(16), CadCrypto.incrementNonce(n1))) return fail()
                n2 = p.copyOfRange(16, 32)
                out = CadCrypto.encryptRsa(CadCrypto.incrementNonce(n2), cadKey!!)
                state = M4
            }
            else -> {
                val htk = CadCrypto.decryptRsa(msg, cardKey)
                if (htk.size != 16) return fail()
                kenc = CadCrypto.kdf(1, htk, n1, n2)
                kmac = CadCrypto.kdf(2, htk, n1, n2)
                ctr = 0
                out = byteArrayOf()
                state = SESSION
                return sw(Apdu.SW_SUCCESS)
            }
        }
        return Apdu.response(byteArrayOf((out.size ushr 8).toByte(), out.size.toByte()))
    }

    private fun readOut(command: ByteArray): ByteArray {
        if (state != M2 && state != M4) return sw(Apdu.SW_NO_SECURE_SESSION)
        val off = ((command[2].toInt() and 0xFF) shl 8) or (command[3].toInt() and 0xFF)
        if (off >= out.size) return sw(Apdu.SW_WRONG_P1P2)
        return Apdu.response(out.copyOfRange(off, minOf(off + PAGE, out.size)))
    }

    private fun smFail(): ByteArray {
        endSession()
        return sw(Apdu.SW_SM_ERROR)
    }

    private fun secure(f: ByteArray): ByteArray {
        if (state != SESSION) return sw(Apdu.SW_NO_SECURE_SESSION)
        val clen = f.size - 16
        if (clen < 16 || clen % 16 != 0 || clen > 192) return smFail()
        ctr++
        val blk = CadCrypto.smBlock(0, ctr)
        val c = f.copyOf(clen)
        if (!MessageDigest.isEqual(CadCrypto.cmac(kmac, blk + c), f.copyOfRange(clen, f.size))) return smFail()
        val p = CadCrypto.unpad(CadCrypto.cbc(kenc, CadCrypto.aesEcb(kenc, blk), c, false))
            ?.takeIf { it.size >= 3 } ?: return smFail()
        val reply = inner(p[0].toInt() and 0xFF, p[1], p[2], p.copyOfRange(3, p.size))
        val rb = CadCrypto.smBlock(1, ctr)
        val rc = CadCrypto.cbc(kenc, CadCrypto.aesEcb(kenc, rb), CadCrypto.pad(reply), true)
        return Apdu.response(rc + CadCrypto.cmac(kmac, rb + rc))
    }

    /** Data commands, as MCardApplet.inner answers them. Returns data || SW. */
    private fun inner(ins: Int, p1: Byte, p2: Byte, data: ByteArray): ByteArray {
        val p1p2Zero = p1 == 0.toByte() && p2 == 0.toByte()
        val used = records.sumOf { 1 + it.size }
        return when (ins) {
            0x00 -> if (!p1p2Zero) sw(Apdu.SW_WRONG_P1P2) else Apdu.response(
                byteArrayOf(1, 1) + u16(records.size) + u16(MAX_RECORDS) + u16(RING_SIZE) + u16(RING_SIZE - used) +
                    byteArrayOf(if (basicInfo == null) 0 else 1),
            )
            0x02 -> when {
                !p1p2Zero -> sw(Apdu.SW_WRONG_P1P2)
                basicInfo == null -> sw(Apdu.SW_NOT_FOUND)
                else -> Apdu.response(basicInfo)
            }
            0x10 -> when {
                (p1 != 0.toByte() && p1 != 1.toByte()) || p2 != 0.toByte() -> sw(Apdu.SW_WRONG_P1P2)
                basicInfo == null -> sw(Apdu.SW_CONDITIONS_NOT_SATISFIED)
                data.size !in 1..180 -> sw(Apdu.SW_WRONG_LENGTH)
                (data[0].toInt() and 0xE0) != 0x20 -> sw(Apdu.SW_INCORRECT_DATA)
                records.firstOrNull()?.contentEquals(data) == true -> Apdu.response(byteArrayOf(1) + u16(records.size))
                p1 == 0.toByte() && (records.size >= MAX_RECORDS || used + data.size + 1 > RING_SIZE) ->
                    sw(Apdu.SW_CARD_FULL)
                else -> {
                    records.add(0, data)
                    while (records.size > MAX_RECORDS || records.sumOf { 1 + it.size } > RING_SIZE) records.removeAt(records.lastIndex)
                    Apdu.response(byteArrayOf(0) + u16(records.size))
                }
            }
            0x12 -> {
                val start = ((p1.toInt() and 0xFF) shl 8) or (p2.toInt() and 0xFF)
                var page = byteArrayOf()
                var n = 0
                if (start < records.size) {
                    for (r in records.drop(start)) {
                        if (5 + page.size + 1 + r.size > PAGE) break
                        page += byteArrayOf(r.size.toByte()) + r
                        n++
                    }
                }
                val remaining = if (start < records.size) records.size - start - n else 0
                Apdu.response(u16(records.size) + u16(remaining) + byteArrayOf(n.toByte()) + page)
            }
            else -> sw(Apdu.SW_INS_NOT_SUPPORTED)
        }
    }

    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun sw(status: Int) = Apdu.response(status = status)
}
