package com.redeye.parentalmonitor.utils

object SettingsBackup {
    const val MAGIC = "REDEYE2:"
    private const val MAGIC_LEGACY = "REDEYE1:"
    private const val ITERATIONS = 210_000
    private const val ITERATIONS_LEGACY = 100_000
    private const val KEY_ALGORITHM = "AES"
    private const val KDF_MODERN = "PBKDF2WithHmacSHA256"
    private const val KDF_LEGACY = "PBKDF2WithHmacSHA1"
    private const val MIN_PIN = 10
    private const val MIN_PIN_LEGACY = 4
    // Batas ukuran blob di dalam fungsi sendiri (issue
    // #1688): dulu batas hanya hidup di pemanggil dan tak
    // seragam (Telegram 64 KB, lokal 1 MB) — pemanggil masa
    // depan yang lupa membatasi akan mendekode Base64 +
    // menjalankan PBKDF2 210 ribu iterasi atas blob
    // sewenang-wenang. Plafon internal mengikuti batas
    // pemanggil terbesar yang sah (impor lokal 1 MB);
    // blob cadangan asli hanya ratusan aksara.
    private const val MAX_BLOB_CHARS = 1_048_576

    data class BackupData(val token: String, val chatId: String, val syncInterval: Int, val cameraInterval: Int, val ownerId: Long = 0L, val accessPin: String = "", val legacy: Boolean = false, val newerVersion: Boolean = false, val pinDropped: Boolean = false)

    fun looksStructurallyValid(blob: String): Boolean {
        val raw = blob.trim()
        if (raw.length > MAX_BLOB_CHARS) return false
        val legacy = raw.startsWith(MAGIC_LEGACY)
        if (!legacy && !raw.startsWith(MAGIC)) return false
        val body = if (legacy) raw.removePrefix(MAGIC_LEGACY) else raw.removePrefix(MAGIC)
        return try {
            android.util.Base64.decode(body, android.util.Base64.DEFAULT).size > 16 + 12 + 16
        } catch (_: Exception) {
            false
        }
    }

    fun export(token: String, chatId: String, syncInterval: Int, cameraInterval: Int, ownerId: Long, accessPin: String, pin: String): String {
        require(token.isNotEmpty() && chatId.isNotEmpty())
        // Medan yang import() wajibkan divalidasi di sini
        // juga (issue #2188): owner negatif dulu lolos
        // ekspor dan menghasilkan berkas yang impornya
        // PASTI melempar — baru ketahuan saat pemulihan
        // benar-benar dibutuhkan.
        require(ownerId >= 0L)
        require(pin.length >= MIN_PIN)
        val random = java.security.SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val plain = org.json.JSONObject()
            .put("v", 1)
            .put("token", token)
            .put("chat", chatId)
            .put("interval", syncInterval)
            .put("camera", cameraInterval)
            .put("owner", ownerId)
            .put("accessPin", accessPin)
            .toString().toByteArray(Charsets.UTF_8)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, deriveKey(pin, salt, true, ITERATIONS), javax.crypto.spec.GCMParameterSpec(128, iv))
        val out = salt + iv + cipher.doFinal(plain)
        return MAGIC + android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }

    fun import(blob: String, pin: String): BackupData {
        val raw = blob.trim()
        require(raw.length <= MAX_BLOB_CHARS)
        val legacy = raw.startsWith(MAGIC_LEGACY)
        require(legacy || raw.startsWith(MAGIC))
        // Batas PIN mengikuti formatnya (issue #2187):
        // batas warisan 4 aksara dulu berlaku juga untuk
        // blob modern, jadi blob REDEYE2: buatan eksternal
        // ber-PIN 4-9 aksara diterima — jaminan kekuatan
        // PIN format modern (10) kini ditegakkan di impor
        // juga, bukan hanya di ekspor.
        require(pin.length >= if (legacy) MIN_PIN_LEGACY else MIN_PIN)
        val body = if (legacy) raw.removePrefix(MAGIC_LEGACY) else raw.removePrefix(MAGIC)
        val all = android.util.Base64.decode(body, android.util.Base64.DEFAULT)
        require(all.size > 16 + 12 + 16)
        val salt = all.copyOfRange(0, 16)
        val iv = all.copyOfRange(16, 28)
        val cipherText = all.copyOfRange(28, all.size)
        val plain = decrypt(cipherText, pin, salt, iv, if (legacy) ITERATIONS_LEGACY else ITERATIONS).toString(Charsets.UTF_8)
        val o = org.json.JSONObject(plain)
        return backupDataFromFields(
            getString = { k -> o.optString(k, "") },
            getInt = { k, d -> o.optInt(k, d) },
            getLong = { k, d -> o.optLong(k, d) },
            legacy = legacy
        )
    }

    // Keputusan medan MURNI (issue #1618): dipisah dari
    // org.json/Base64 seperti inti kripto dipisah dari
    // Android, agar penerimaan versi, koersi interval,
    // penolakan token/chat kosong, dan tanda #1559 bisa
    // diuji JVM. Badan dipindah VERBATIM dari import();
    // satu-satunya perubahan adalah sumber bacanya
    // (akses tidak langsung), bukan keputusannya.
    internal fun backupDataFromFields(getString: (String) -> String, getInt: (String, Int) -> Int, getLong: (String, Long) -> Long, legacy: Boolean): BackupData {
        val versi = getInt("v", 0)
        require(versi in 1..2)
        val token = getString("token")
        val chat = getString("chat")
        require(token.isNotEmpty() && chat.isNotEmpty())
        val owner = getLong("owner", 0L)
        require(owner >= 0L)
        // PIN yang dibawa tetapi tak memenuhi syarat
        // dicatat sebagai pinDropped (issue #1559): dulu
        // dibuang senyap lalu dilaporkan seolah cadangan
        // memang tidak membawa PIN. Hash PIN (issue #2248)
        // diterima apa adanya — cadangan baru membawa
        // hash, bukan plaintext.
        val pinMentah = getString("accessPin")
        val accessPin = pinMentah.takeIf { AccessPin.isValid(it) || AccessPin.isHashed(it) } ?: ""
        // Versi lebih baru dari yang ditulis ekspor (1)
        // diterima demi kompatibilitas, tetapi ditandai
        // agar pemulihan memperingatkan pemilik bahwa
        // sebagian isi bisa tak dikenal (issue #1559).
        return BackupData(token, chat, getInt("interval", 5).coerceIn(1, 1440), getInt("camera", 1).coerceIn(0, 60), owner, accessPin, legacy, newerVersion = versi > 1, pinDropped = pinMentah.isNotEmpty() && accessPin.isEmpty())
    }

    internal fun decrypt(cipherText: ByteArray, pin: String, salt: ByteArray, iv: ByteArray, iterations: Int): ByteArray {
        var failure: Exception? = null
        // Kandidat modern dicoba dari KEDUA jalur derivasi: enkripsi di
        // perangkat yang SecretKeyFactory-nya gagal memakai PBKDF2 tulisan
        // tangan (sandi sebagai byte UTF-8), sedangkan jalur pabrik bisa
        // mengonversi char sandi secara berbeda untuk PIN non-ASCII —
        // mencoba pabrik saja membuat cadangan seperti itu tak terpulihkan
        // di perangkat lain (issue #686).
        val candidates: List<() -> javax.crypto.SecretKey> = listOf(
            { deriveKey(pin, salt, true, iterations) },
            { javax.crypto.spec.SecretKeySpec(pbkdf2Sha256(pin, salt, iterations, 32), KEY_ALGORITHM) },
            { deriveKey(pin, salt, false, iterations) }
        )
        // Kandidat yang menghasilkan kunci IDENTIK tak
        // dicoba dua kali (issue #2155): untuk PIN ASCII
        // jalur pabrik dan PBKDF2 tulisan tangan menghasilkan
        // kunci yang sama persis, jadi percobaan impor yang
        // gagal (PIN salah/blob rusak) dulu membakar 210.000
        // iterasi PBKDF2 ekstra tanpa nilai apa pun. Kandidat
        // yang kuncinya berbeda (PIN non-ASCII, warisan SHA1)
        // tetap dicoba semua demi kompatibilitas #686.
        val triedKeys = mutableListOf<ByteArray>()
        for (makeKey in candidates) {
            try {
                val key = makeKey()
                val encoded = key.encoded ?: continue
                if (triedKeys.any { it.contentEquals(encoded) }) continue
                triedKeys.add(encoded)
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
                return cipher.doFinal(cipherText)
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        throw failure ?: javax.crypto.AEADBadTagException("gagal mendekripsi")
    }

    internal fun deriveKey(pin: String, salt: ByteArray, modern: Boolean, iterations: Int): javax.crypto.SecretKey {
        if (modern) {
            try {
                val factory = javax.crypto.SecretKeyFactory.getInstance(KDF_MODERN)
                val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
                return javax.crypto.spec.SecretKeySpec(factory.generateSecret(spec).encoded, KEY_ALGORITHM)
            } catch (_: Exception) {
                return javax.crypto.spec.SecretKeySpec(pbkdf2Sha256(pin, salt, iterations, 32), KEY_ALGORITHM)
            }
        }
        val factory = javax.crypto.SecretKeyFactory.getInstance(KDF_LEGACY)
        val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return javax.crypto.spec.SecretKeySpec(factory.generateSecret(spec).encoded, KEY_ALGORITHM)
    }

    internal fun pbkdf2Sha256(pin: String, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        val key = javax.crypto.spec.SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256")
        val hLen = 32
        val blocks = (keyLength + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val input = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, input, 0, salt.size)
        for (i in 1..blocks) {
            input[salt.size] = (i ushr 24).toByte()
            input[salt.size + 1] = (i ushr 16).toByte()
            input[salt.size + 2] = (i ushr 8).toByte()
            input[salt.size + 3] = i.toByte()
            mac.init(key)
            var u = mac.doFinal(input)
            val t = u.copyOf()
            for (c in 2..iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            System.arraycopy(t, 0, out, (i - 1) * hLen, hLen)
        }
        return out.copyOf(keyLength)
    }
}
