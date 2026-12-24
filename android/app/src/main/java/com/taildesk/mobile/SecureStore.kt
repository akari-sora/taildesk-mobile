// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 祕密的安全儲存：主機 token 和 Tailscale OAuth client secret 只放這裡。
 * 用 Android Keystore 裡的 AES-256-GCM 金鑰加密，密文（IV + ciphertext，
 * Base64）存在專屬 SharedPreferences。金鑰不出 Keystore。
 * 不用已 deprecated 的 EncryptedSharedPreferences。
 * 讀不出來（金鑰被清、密文壞掉）就當沒有，不要讓 App 崩掉。
 */
class SecureStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 存成功回 true；失敗回 false，呼叫端不要假設存好了 */
    fun put(key: String, secret: String): Boolean {
        if (secret.isEmpty()) {
            remove(key)
            return true
        }
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
            val stored = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ciphertext, Base64.NO_WRAP)
            // commit 而不是 apply：回傳值要能代表真的寫進去了
            check(prefs.edit().putString(key, stored).commit())
        }.isSuccess
    }

    fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return runCatching {
            val (ivPart, cipherPart) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(ivPart, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(cipherPart, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()
    }

    /** 有沒有存過，不解密 */
    fun has(key: String): Boolean = prefs.contains(key)

    fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    // 金鑰生成要同步：平行探測/連線同時第一次存取不能各生一把
    @Synchronized
    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val FILE = "taildesk_secrets"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "taildesk_secrets_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        /** 每台主機的 token 用位址當鍵的一部分；位址先拿掉 token 參數 */
        fun hostTokenKey(address: String): String = "host_token:" + SavedHosts.identity(address)

        const val CLIENT_ID = "client_id"
        const val TAILSCALE_CLIENT_ID = "tailscale_oauth_client_id"
        const val TAILSCALE_CLIENT_SECRET = "tailscale_oauth_client_secret"
    }
}
