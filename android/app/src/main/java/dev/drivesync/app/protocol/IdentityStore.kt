package dev.drivesync.app.protocol

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory

class IdentityStore private constructor(
    private val privateKey: PrivateKey,
    val certificate: X509Certificate,
) {
    val certDer: ByteArray = certificate.encoded
    val fingerprintSha256: String = sha256Hex(certDer)

    fun keyManagerFactory(): KeyManagerFactory {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("drivesync", privateKey, EMPTY_PASS, arrayOf(certificate))
        }
        return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, EMPTY_PASS)
        }
    }

    companion object {
        private val EMPTY_PASS = CharArray(0)
        private const val TEN_YEARS_MS = 10L * 365 * 24 * 60 * 60 * 1000

        fun loadOrCreate(identityDir: File, deviceUuid: String): IdentityStore {
            identityDir.mkdirs()
            val keyFile = File(identityDir, "private_key.pkcs8")
            val certFile = File(identityDir, "device_cert.der")

            if (keyFile.exists() && certFile.exists()) {
                val loaded = runCatching {
                    val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                    val privateKey = KeyFactory.getInstance("EC").generatePrivate(keySpec)
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                    IdentityStore(privateKey, cert)
                }.getOrNull()
                if (loaded != null) return loaded
            }

            val kpg = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            }
            val kp = kpg.generateKeyPair()
            val now = System.currentTimeMillis()
            val subject = X500Name("CN=DriveSync-$deviceUuid")
            val serial = BigInteger(128, SecureRandom())
            val builder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                Date(now - 60_000L),
                Date(now + TEN_YEARS_MS),
                subject,
                kp.public,
            )
            // Explicit provider instance avoids colliding with Android's built-in "BC" provider.
            val bcProvider = BouncyCastleProvider()
            val signer = JcaContentSignerBuilder("SHA256withECDSA")
                .setProvider(bcProvider)
                .build(kp.private)
            val cert = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(builder.build(signer))

            keyFile.writeBytes(kp.private.encoded)
            certFile.writeBytes(cert.encoded)
            return IdentityStore(kp.private, cert)
        }
    }
}
