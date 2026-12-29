package com.example.checkin.oauth

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Trae 设备密钥对与 ECDSA DeviceProof 签名（纯 JCA，minSdk 26+ 可用，可在 JVM 单测直接运行）。
 *
 * 与官方客户端 `main.js` 的 `wet()` / `yet()` 一致：
 * - 曲线：NIST P-256（secp256r1），私钥导出 PKCS#8 PEM，公钥导出 SPKI PEM；
 * - 待签名串：`method\npath\nclientId\nrefreshToken\ntimestamp\nnonce`（6 段 `\n` 连接）；
 * - 算法：SHA256withECDSA（DER 编码），结果标准 Base64（非 url-safe）。
 */
object TraeDeviceProof {

    fun generateKeyPairPem(): Pair<String, String> {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val priv = toPem("PRIVATE KEY", kp.private.encoded)
        val pub = toPem("PUBLIC KEY", kp.public.encoded)
        return priv to pub
    }

    fun signBase64(privatePem: String, message: String): String {
        val key = parsePrivateKey(privatePem)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key)
        signer.update(message.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    fun buildRefreshMessage(
        method: String,
        path: String,
        clientId: String,
        refreshToken: String,
        timestampSec: Long,
        nonce: String,
    ): String = listOf(method, path, clientId, refreshToken, timestampSec.toString(), nonce)
        .joinToString("\n")

    fun parsePrivateKey(privatePem: String): PrivateKey {
        val der = Base64.getMimeDecoder().decode(pemBody(privatePem))
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    fun parsePublicKey(publicPem: String): PublicKey {
        val der = Base64.getMimeDecoder().decode(pemBody(publicPem))
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    }

    private fun pemBody(pem: String): String =
        pem.lines().filterNot { it.trim().startsWith("-----") }.joinToString("").replace("\\s".toRegex(), "")

    private fun toPem(label: String, encoded: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
    }
}
