package com.example.nursingdevice

import android.util.Base64
import android.util.Log
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NSE-AA (NFC Secure Element-Based Mutual Authentication and Attestation)
 * Cryptographic utilities implementing the protocol from:
 * Sethia, D., Gupta, D., & Saran, H. (2019). "NFC Secure Element-Based
 * Mutual Authentication and Attestation for IoT Access"
 * IEEE Transactions on Consumer Electronics, 64(4).
 */
object CryptoUtils {

    // ===== NSE-AA Pre-shared Credentials (TCA Personalization Phase, Section III-A.1) =====

    // K_UD: Pre-shared 256-bit symmetric key between Aggregator (D) and NursingDevice (U)
    // Must be identical to the Aggregator's K_UD
    private val K_UD = hexToBytes(
        "A1B2C3D4E5F60718293A4B5C6D7E8F90" +
        "F0E1D2C3B4A59687A1B2C3D4E5F60718"
    )

    // --- NursingDevice identity (User Device U in the paper) ---
    private const val MY_DEVICE_ID = "NURSING_DEVICE_001"
    private val MY_SALT = hexToBytes("F801E7D6C5B4A392810F6E5D4C3B2A19") // b_U
    private const val MY_PWD = "nurse_secure_2024"                        // pwd_U
    // pwb_U = H(pwd_U || b_U) — credential stored on the SE per paper Section III-A.1
    val MY_PWB: ByteArray = computePwb(MY_PWD, MY_SALT)

    // --- Aggregator identity (IoT Device D) — for verification ---
    private const val OTHER_DEVICE_ID = "AGGREGATOR_DEVICE_001"
    private val OTHER_SALT = hexToBytes("1A2B3C4D5E6F708192A3B4C5D6E7F801") // b_D
    private const val OTHER_PWD = "agg_secure_2024"                          // pwd_D
    val OTHER_PWB: ByteArray = computePwb(OTHER_PWD, OTHER_SALT)

    // Auth command prefix for the mutual authentication response message
    val CMD_AUTH_RESP = "AUTH_RES".toByteArray(Charsets.UTF_8) // 8 bytes

    // ===== Virtual Identity Generation (Section III-A.2) =====
    // id_VH = H(id_AH || N_H)[0:16] — anonymizes real device identity per session

    fun generateMyVirtualIdentity(nonce: ByteArray): ByteArray =
        sha256(MY_DEVICE_ID.toByteArray(Charsets.UTF_8) + nonce).copyOfRange(0, 16)

    fun computeOtherVirtualIdentity(nonce: ByteArray): ByteArray =
        sha256(OTHER_DEVICE_ID.toByteArray(Charsets.UTF_8) + nonce).copyOfRange(0, 16)

    // ===== Cryptographic Primitives =====

    fun generateNonce(): ByteArray {
        val nonce = ByteArray(16)
        SecureRandom().nextBytes(nonce)
        return nonce
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    // AES-256-CBC encrypt with random IV. Returns: IV(16) || ciphertext
    fun aesEncrypt(data: ByteArray, key: ByteArray): ByteArray {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return iv + cipher.doFinal(data)
    }

    // AES-256-CBC decrypt. Expects: IV(16) || ciphertext
    fun aesDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            IvParameterSpec(data.copyOfRange(0, 16))
        )
        return cipher.doFinal(data.copyOfRange(16, data.size))
    }

    // HMAC-SHA256 for message integrity verification
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    // ===== NSE-AA Session Key Derivation (KDF, Section III-A.2) =====
    // K_S = HMAC(K_UD, "NSE-AA" || pwb_reader || pwb_server || N_reader || N_server)[0:16]
    fun deriveSessionKey(
        pwbReader: ByteArray, pwbServer: ByteArray,
        nonceReader: ByteArray, nonceServer: ByteArray
    ): ByteArray {
        val material = "NSE-AA".toByteArray(Charsets.UTF_8) +
            pwbReader + pwbServer + nonceReader + nonceServer
        return hmacSha256(K_UD, material).copyOfRange(0, 16) // 128-bit AES session key
    }

    fun getKUD(): ByteArray = K_UD.copyOf()

    // XOR encryption for post-auth lightweight data transfer (per paper's symmetric approach)
    fun xorEncryptDecrypt(data: ByteArray, sessionKey: ByteArray): ByteArray {
        val output = ByteArray(data.size)
        for (i in data.indices) {
            output[i] = (data[i].toInt() xor sessionKey[i % sessionKey.size].toInt()).toByte()
        }
        return output
    }

    // ------------------------------------------------------------------------
    // Phase 3 — credential-backed keys + certificate verification.
    //
    // When CERT_AUTH_ENABLED is true, the NFC handshake should use the per-device
    // credential (loaded via CredentialStore.unlock at login) and verify the
    // peer's certificate against the stored CA cert, instead of the hardcoded
    // MY_PRIVATE_KEY_STR / OTHER_PUBLIC_KEY_STR pair.
    //
    // Flag defaults to false so the existing (working, hardcoded-key) handshake is
    // preserved until the cert-exchange step is integrated and tested on hardware.
    // See CREDENTIALS_AND_STORAGE_PLAN.md §8 / PHASE_2_3_DEVICE_TESTING.md.
    // ------------------------------------------------------------------------

    // Cert-based mutual auth is fully wired (cert exchange on all endpoints).
    // Requires BOTH devices registered + logged in (credential loaded in memory).
    // Set to false on BOTH apps to fall back to the legacy hardcoded-key handshake.
    const val CERT_AUTH_ENABLED = true

    // APDU command for the added cert-exchange step (reader -> card).
    val CMD_AUTH_SEND_CERT = "AUTH_CRT".toByteArray(Charsets.UTF_8)
    // Reader -> card: request the next chunk of the card's certificate.
    val CMD_AUTH_GET_CERT = "AUTH_CRG".toByteArray(Charsets.UTF_8)

    // Chunked framing for the auth phase: [cmd(8)][flag(1)][payload<=AUTH_CHUNK_SIZE].
    // Some NFC controllers (e.g. Galaxy Tab Active5) cannot receive extended-length
    // APDUs in HCE mode, so certs (~1.3 KB) and the 256-byte key/signature blocks
    // must be split into small APDUs, like the 245-byte file-transfer chunks.
    const val AUTH_CHUNK_MORE: Byte = 0x00 // more chunks follow
    const val AUTH_CHUNK_LAST: Byte = 0x01 // final chunk — process the payload
    const val AUTH_CHUNK_SIZE = 240
    // AES-GCM adds a 12-byte nonce and 16-byte authentication tag. Keep the
    // encrypted response within the short APDU response budget.

    /** This device's private key from the unlocked credential, or null if locked. */
    fun getSessionPrivateKey(): PrivateKey? {
        val b64 = CredentialHolder.current?.privateKeyB64 ?: return null
        val spec = PKCS8EncodedKeySpec(Base64.decode(b64, Base64.DEFAULT))
        return KeyFactory.getInstance("RSA").generatePrivate(spec)
    }

    /** This device's own certificate (PEM) to present to a peer, or null. */
    fun getMyCertificatePem(): String? = CredentialHolder.current?.certPem

    /** The CA certificate (PEM) this device trusts, or null. */
    fun getCaCertificatePem(): String? = CredentialHolder.current?.caCertPem

    private fun parseCert(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))) as X509Certificate

    /**
     * Verify a peer's certificate against our stored CA cert and return the peer's
     * public key. Throws PeerCertException with an EXACT, human-readable reason on
     * any failure, so the NFC UI/logs can show precisely what went wrong.
     */
    fun verifyPeerCert(peerCertPem: String): PublicKey {
        val caPem = getCaCertificatePem()
            ?: throw PeerCertException("no CA certificate on this device — log in with your PIN first")

        val ca = try { parseCert(caPem) }
            catch (e: Exception) { throw PeerCertException("stored CA certificate is unreadable: ${e.message}") }

        val peer = try { parseCert(peerCertPem) }
            catch (e: Exception) { throw PeerCertException("peer sent a malformed certificate: ${e.message}") }

        try {
            peer.verify(ca.publicKey)
        } catch (e: java.security.SignatureException) {
            throw PeerCertException("peer certificate is NOT signed by the trusted CA (untrusted / different CA)")
        } catch (e: Exception) {
            throw PeerCertException("could not verify peer certificate signature: ${e.message}")
        }

        try {
            peer.checkValidity()
        } catch (e: java.security.cert.CertificateExpiredException) {
            throw PeerCertException("peer certificate expired on ${peer.notAfter}")
        } catch (e: java.security.cert.CertificateNotYetValidException) {
            throw PeerCertException("peer certificate not valid until ${peer.notBefore} (check device clock)")
        }

        return peer.publicKey
    }

    /** Null-returning convenience wrapper around [verifyPeerCert] (logs the reason). */
    fun verifyPeerCertAndExtractKey(peerCertPem: String): PublicKey? =
        try { verifyPeerCert(peerCertPem) }
        catch (e: Exception) { Log.e("CryptoUtils", "Peer cert rejected: ${e.message}"); null }
}

/** Thrown when a peer's NFC certificate cannot be trusted. Message states the exact reason. */
class PeerCertException(message: String) : Exception(message)
