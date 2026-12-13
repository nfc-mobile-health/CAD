package com.example.cad

import com.example.cad.crypto.CadCrypto
import com.example.cad.crypto.Registration
import com.example.cad.crypto.TestPki
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.RSAPublicKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationTest {
    private val own = (CadCrypto.parsePrivateKey(GoldenVectors.CAD_KEY_PEM) as RSAPrivateCrtKey)
        .let { KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(it.modulus, it.publicExponent)) }
    private val testCa = CadCrypto.publicKey(CadCrypto.hex(TestPki.CA_MODULUS))
    private fun certifies(cert: ByteArray, own: PublicKey, role: Int) = Registration.certifies(cert, own, role, testCa)
    private val cert = CadCrypto.hex(GoldenVectors.CAD_CERT)

    @Test
    fun acceptsCaSignedCertForOwnKeyAndRole() = assertTrue(certifies(cert, own, CadCrypto.ROLE_CAD))

    @Test
    fun rejectsWrongRole() = assertFalse(certifies(cert, own, CadCrypto.ROLE_CARD))

    @Test
    fun rejectsValidCertForAnotherKey() =
        assertFalse(certifies(CadCrypto.hex(GoldenVectors.CARD_CERT), own, CadCrypto.ROLE_CARD))

    @Test
    fun rejectsTamperedCert() =
        assertFalse(certifies(cert.copyOf().also { it[20] = (it[20] + 1).toByte() }, own, CadCrypto.ROLE_CAD))
}
