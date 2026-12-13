package com.example.cad.nfc

import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import android.util.Log
import com.example.cad.protocol.Apdu
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

class IsoDepCardTransport(
    private val isoDep: IsoDep,
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
) : CardTransport {
    private val exchangeMutex = Mutex()

    override suspend fun exchange(command: ByteArray): ByteArray = withContext(Dispatchers.IO) {
        exchangeMutex.withLock {
            try {
                if (!isoDep.isConnected) {
                    isoDep.connect()
                }
                isoDep.timeout = timeoutMillis
                val started = System.nanoTime()
                isoDep.transceive(command).also { logApdu(command, it, (System.nanoTime() - started) / 1_000_000) }
            } catch (error: TagLostException) {
                throw CardTransportException.CardRemoved(error)
            } catch (error: IOException) {
                throw CardTransportException.Communication(error)
            }
        }
    }

    override fun close() {
        runCatching { isoDep.close() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 15_000
        const val TAG = "CadNfc"

        // Off unless `adb shell setprop log.tag.CadNfc DEBUG`. Full bytes only for SELECT and the
        // handshake (public certs, RSA ciphertext); other commands log header, lengths and SW only.
        private fun logApdu(cmd: ByteArray, resp: ByteArray, ms: Long) {
            if (!Log.isLoggable(TAG, Log.DEBUG) || cmd.size < 4) return
            val ins = cmd[1].toInt() and 0xFF
            val full = ins == 0xA4 || ins in Apdu.INS_AUTH1..Apdu.INS_READ_OUT
            val sw = if (resp.size >= 2) resp.copyOfRange(resp.size - 2, resp.size).hex() else "none"
            Log.d(TAG, "> ${cmd.copyOf(4).hex()} (${cmd.size} B)" + if (full) " ${cmd.hex()}" else "")
            Log.d(TAG, "< SW=$sw (${resp.size} B, $ms ms)" + if (full && resp.size > 2) " ${resp.copyOf(resp.size - 2).hex()}" else "")
        }

        private fun ByteArray.hex() = joinToString("") { "%02X".format(it) }
    }
}
