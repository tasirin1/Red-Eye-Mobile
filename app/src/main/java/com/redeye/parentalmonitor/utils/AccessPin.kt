package com.redeye.parentalmonitor.utils

import java.security.MessageDigest

object AccessPin {
    const val MIN_LENGTH = 6
    const val MAX_LENGTH = 12

    // Hash PIN (issue #2248): PBKDF2-HMAC-SHA256 bersalt acak,
    // format "pbkdf2$<iterasi>$<saltHex>$<hashHex>". PIN hanya
    // 6-12 digit — SHA-256 polos bisa di-brute-force offline
    // dalam hitungan detik dari 1 juta kemungkinan, jadi
    // dipakai KDF lambat: 100.000 iterasi.
    private const val HASH_PREFIX = "pbkdf2"
    private const val HASH_ITERATIONS = 100_000
    private const val HASH_SALT_BYTES = 16
    private const val HASH_KEY_BYTES = 32

    fun isValid(value: String): Boolean {
        val pin = value.trim()
        return pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }
    }

    fun verify(expected: String, provided: String): Boolean {
        val stored = expected.trim()
        val input = provided.trim()
        if (stored.isEmpty() || input.isEmpty()) return false
        if (isHashed(stored)) {
            val parts = stored.split("$")
            val iterations = parts[1].toIntOrNull() ?: return false
            val salt = fromHex(parts[2]) ?: return false
            val expectedHash = fromHex(parts[3]) ?: return false
            val derived = try { derive(input, salt, iterations) } catch (_: Exception) { return false }
            return MessageDigest.isEqual(expectedHash, derived)
        }
        return MessageDigest.isEqual(stored.toByteArray(Charsets.UTF_8), input.toByteArray(Charsets.UTF_8))
    }

    // Audit 2265: deteksi "PIN berubah" — PIN input (plaintext)
    // tak pernah sama string-nya dengan hash tersimpan, jadi
    // banding string saja selalu menganggap PIN sama sebagai
    // berubah. verify() menutupnya: hash lawan plaintext yang
    // sama, dan PIN lama plaintext pra-migrasi lawan plaintext
    // yang sama, sama-sama "tidak berubah"; "" lawan "" juga
    // bukan perubahan (verify sendiri menolak "" dua arah).
    fun isChanged(stored: String, provided: String): Boolean {
        return stored != provided && !verify(stored, provided)
    }

    // Hash ketat (issue #2248): awalan + iterasi + salt 16
    // byte hex + hash 32 byte hex. String mirip-hash yang
    // rusak ditolak — menerimanya akan menyimpan nilai yang
    // tak pernah bisa diverifikasi dan mengunci pemilik.
    fun isHashed(value: String): Boolean {
        val parts = value.split("$")
        if (parts.size != 4 || parts[0] != HASH_PREFIX) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations < 1 || iterations > 1_000_000) return false
        if (parts[2].length != HASH_SALT_BYTES * 2 || fromHex(parts[2]) == null) return false
        if (parts[3].length != HASH_KEY_BYTES * 2 || fromHex(parts[3]) == null) return false
        return true
    }

    // Hash PIN plaintext; "" bila derivasi gagal (pemanggil
    // wajib JANGAN menyimpan "" itu — PIN lama dipertahankan).
    fun hash(pin: String): String {
        return try {
            val salt = ByteArray(HASH_SALT_BYTES).also { java.security.SecureRandom().nextBytes(it) }
            val derived = derive(pin, salt, HASH_ITERATIONS)
            HASH_PREFIX + "$" + HASH_ITERATIONS + "$" + toHex(salt) + "$" + toHex(derived)
        } catch (_: Exception) {
            ""
        }
    }

    // Nilai yang disimpan di prefs (issue #2248): PIN plaintext
    // di-hash; hash yang sudah jadi (mis. dari cadangan baru)
    // diteruskan apa adanya agar tidak ter-hash ganda; kosong
    // tetap kosong.
    fun forStorage(value: String): String {
        if (value.isEmpty() || isHashed(value)) return value
        return hash(value)
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        return try {
            val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, iterations, HASH_KEY_BYTES * 8)
            factory.generateSecret(spec).encoded
        } catch (_: Exception) {
            // Perangkat tanpa pabrik PBKDF2 (pola
            // SettingsBackup#686): PBKDF2 tulisan tangan.
            SettingsBackup.pbkdf2Sha256(pin, salt, iterations, HASH_KEY_BYTES)
        }
    }

    private fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            null
        }
    }
}
