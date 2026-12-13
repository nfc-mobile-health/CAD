package com.example.cad

import com.example.cad.crypto.CadCrypto
import com.example.cad.crypto.Registration
import com.example.cad.crypto.TestPki
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.RSAPublicKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationTest {
    private val own = (CadCrypto.parsePrivateKey(TestPki.CAD_KEY_PEM) as RSAPrivateCrtKey)
        .let { KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(it.modulus, it.publicExponent)) }
    private val cert = CadCrypto.hex(TestPki.CAD_CERT)

    @Test
    fun acceptsCaSignedCertForOwnKeyAndRole() = assertTrue(Registration.certifies(cert, own, CadCrypto.ROLE_CAD))

    @Test
    fun rejectsWrongRole() = assertFalse(Registration.certifies(cert, own, CadCrypto.ROLE_CARD))

    @Test
    fun rejectsValidCertForAnotherKey() =
        assertFalse(Registration.certifies(CadCrypto.hex(GoldenVectors.CARD_CERT), own, CadCrypto.ROLE_CARD))

    @Test
    fun rejectsTamperedCert() =
        assertFalse(Registration.certifies(cert.copyOf().also { it[20] = (it[20] + 1).toByte() }, own, CadCrypto.ROLE_CAD))
}
