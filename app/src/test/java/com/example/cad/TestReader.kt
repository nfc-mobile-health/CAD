package com.example.cad

import com.example.cad.crypto.CadCrypto
import com.example.cad.crypto.TestPki
import com.example.cad.nfc.CardTransport
import com.example.cad.nfc.MCardReader

/** A reader that presents the test CAD's cert and key and trusts the test CA. */
fun testReader(transport: CardTransport) = MCardReader(
    transport,
    CadCrypto.hex(GoldenVectors.CAD_CERT),
    CadCrypto.parsePrivateKey(GoldenVectors.CAD_KEY_PEM),
    CadCrypto.publicKey(CadCrypto.hex(TestPki.CA_MODULUS)),
)
