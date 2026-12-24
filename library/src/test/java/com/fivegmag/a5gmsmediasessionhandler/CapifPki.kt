package com.fivegmag.a5gmsmediasessionhandler

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** The test certificates and keys of src/test/resources/capif (see README.txt there), and the TLS context of the CAPIF core function test double */
object CapifPki {
    fun text(name: String): String = CapifPki::class.java.getResourceAsStream("/capif/$name")!!.readBytes().toString(Charsets.UTF_8)

    fun certificate(name: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(text(name).toByteArray())) as X509Certificate

    fun privateKey(name: String): PrivateKey {
        val base64 = text(name).lines().filter { !it.startsWith("-----") }.joinToString("")
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)))
    }

    /** The key pair that the tests make the API invoker use: its certificate was issued by the root CA of the fixtures */
    fun invokerKeyPair(): KeyPair = KeyPair(certificate("invoker.pem").publicKey, privateKey("invoker-key.pem"))

    /** The public key as the API invoker puts it into the onboarding request (PEM of the SubjectPublicKeyInfo) */
    fun pemOfPublicKey(key: java.security.PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded) + "\n-----END PUBLIC KEY-----\n"

    /** The server side of TLS: the certificate of the CAPIF core function, and the root CA that the certificates of API invokers must chain to */
    fun serverContext(): SSLContext {
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("ccf", privateKey("ccf-key.pem"), CharArray(0), arrayOf(certificate("ccf.pem")))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }.keyManagers
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("ca", certificate("ca.pem"))
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }.trustManagers
        return SSLContext.getInstance("TLS").apply { init(keyManagers, trustManagers, null) }
    }
}
