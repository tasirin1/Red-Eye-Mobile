package com.redeye.parentalmonitor.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class PreferencesManager(context: Context) {

    enum class StorageRecovery { FAILED, RESET }

    private val appContext = context.applicationContext

    private val securePrefs: Pair<SharedPreferences, Boolean> = openPrefs(appContext)

    @Volatile
    private var storageEncrypted = securePrefs.second

    @Volatile
    private var sharedPreferences: SharedPreferences = securePrefs.first

    private fun prefString(key: String, default: String): String =
        try { sharedPreferences.getString(key, default) ?: default } catch (_: Exception) { default }

    private fun prefLong(key: String, default: Long): Long =
        try { sharedPreferences.getLong(key, default) } catch (_: Exception) { default }

    private fun prefInt(key: String, default: Int): Int =
        try { sharedPreferences.getInt(key, default) } catch (_: Exception) { default }

    private fun prefBoolean(key: String, default: Boolean): Boolean =
        try { sharedPreferences.getBoolean(key, default) } catch (_: Exception) { default }

    private fun prefFloat(key: String, default: Float): Float =
        try { sharedPreferences.getFloat(key, default) } catch (_: Exception) { default }

    val isStorageEncrypted: Boolean
        get() = storageEncrypted

    // Berkas penyimpanan terenkripsi ADA di disk tetapi tak bisa
    // dibuka (kunci KeyStore hilang/ter-invalidasi): perangkat ini
    // PERNAH terkonfigurasi dan kredensialnya kini tak terbaca
    // (issue #916) — keadaan yang harus dibedakan dari pemasangan
    // baru yang memang belum berisi apa pun.
    val credentialsLikelyLost: Boolean
        get() = !storageEncrypted && try {
            java.io.File(appContext.filesDir.parentFile, "shared_prefs/${PREFS_NAME}.xml").exists()
        } catch (_: Exception) {
            false
        }

    val prefsRmwLock = Any()
    private val listenerLock = Any()
    private val listenerSet = mutableSetOf<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()

    private val upgradeLock = Any()
    private val pairCodeLock = Any()
    private val smsPendingLock = Any()
    private val auditLock = Any()
    private val restoreSecretLock = Any()

    // Cermin memori log audit (issue #1929): appendAudit dulu membaca
    // ulang seluruh string log dari prefs terenkripsi pada tiap
    // panggilan. Cermin dimuat sekali dari prefs, lalu tiap append
    // tetap ditulis tembus (putString + apply) sehingga daya tahan
    // tak berubah. Semua akses dijaga auditLock; clearAuditLog
    // membuang cermin agar muat ulang dari prefs yang sudah kosong.
    private var auditMirror: MutableList<String>? = null

    private enum class UpgradeResult { SUCCESS, UNSTABLE, FAILED }

    fun upgradeToPersistent(): Boolean {
        if (storageEncrypted) return true
        // Tidur antar-percobaan di LUAR upgradeLock (issue
        // #2181): kunci hanya dipegang selama satu percobaan
        // sungguhan, jadi reopenStorage/penyimpanan
        // kredensial tak ikut membeku selama jeda stabilitas
        // KeyStore. Keadaan dinilai ulang di dalam kunci
        // pada tiap percobaan.
        for (attempt in 1..UPGRADE_ATTEMPTS) {
            val result = synchronized(upgradeLock) {
                if (storageEncrypted) return@synchronized UpgradeResult.SUCCESS
                if (attempt > 1) {
                    resetCachedMasterKey()
                }
                attemptUpgradeToPersistent()
            }
            if (result == UpgradeResult.SUCCESS) return true
            if (result == UpgradeResult.UNSTABLE && attempt < UPGRADE_ATTEMPTS) {
                try { Thread.sleep(150L) } catch (_: InterruptedException) { }
            }
        }
        return false
    }

    private fun syncPrefsInto(from: SharedPreferences?, to: SharedPreferences, state: Map<String, Any?>): Boolean {
        if (from == null) return false
        return try {
            val target = HashMap(to.all)
            val editor = to.edit()
            var changed = false
            for ((key, value) in state) {
                if (!target.containsKey(key) || target[key] != value) {
                    putEntryInto(editor, key, value)
                    changed = true
                }
            }
            for (key in target.keys) {
                if (!state.containsKey(key)) {
                    editor.remove(key)
                    changed = true
                }
            }
            !changed || editor.commit()
        } catch (_: Exception) {
            false
        }
    }

    private fun mergeLateWritesInto(to: SharedPreferences, memNow: Map<String, Any?>, baseMem: Map<String, Any?>, baseFresh: Map<String, Any?>): Boolean {
        return try {
            var result = false
            var done = false
            var tries = 0
            val raced = mutableSetOf<String>()
            var finalPass = false
            while (!done) {
                tries++
                val target = HashMap(to.all)
                val editor = to.edit()
                var changed = false
                val touched = mutableSetOf<String>()
                for ((key, value) in memNow) {
                    if (key in raced) continue
                    if (baseMem.containsKey(key) && baseMem[key] == value) continue
                    if (target.containsKey(key) && target[key] != baseFresh[key]) continue
                    if (!target.containsKey(key) && baseFresh.containsKey(key)) continue
                    if (!target.containsKey(key) || target[key] != value) {
                        putEntryInto(editor, key, value)
                        changed = true
                        touched.add(key)
                    }
                }
                for (key in target.keys) {
                    if (key in raced) continue
                    if (memNow.containsKey(key)) continue
                    if (!baseMem.containsKey(key)) continue
                    if (target[key] != baseFresh[key]) continue
                    editor.remove(key)
                    changed = true
                    touched.add(key)
                }
                if (!changed) {
                    result = true
                    done = true
                } else if (finalPass) {
                    result = editor.commit()
                    done = true
                } else {
                    val latest = HashMap(to.all)
                    val drifted = touched.filter { key ->
                        latest.containsKey(key) != target.containsKey(key) || latest[key] != target[key]
                    }
                    if (drifted.isEmpty()) {
                        result = editor.commit()
                        done = true
                    } else {
                        raced.addAll(drifted)
                        if (tries >= 3) finalPass = true
                    }
                }
            }
            result
        } catch (_: Exception) {
            false
        }
    }

    private fun attemptUpgradeToPersistent(): UpgradeResult {
        return try {
            val fresh = openEncryptedPrefs(appContext, PREFS_NAME)
            val mem = sharedPreferences
            val firstSnap: Map<String, Any?> = try { HashMap(snapshot()) } catch (_: Exception) { emptyMap<String, Any?>() }
            val firstTarget: Map<String, Any?> = try { HashMap(fresh.all) } catch (_: Exception) { HashMap<String, Any?>() }
            val adopt = firstSnap.isEmpty() && firstTarget.isNotEmpty()
            if (!adopt) {
                var stable = false
                var attempts = 0
                while (!stable && attempts < 5) {
                    attempts++
                    val cur: Map<String, Any?> = try { HashMap(mem?.all ?: emptyMap<String, Any?>()) } catch (_: Exception) { emptyMap<String, Any?>() }
                    // Kunci yang dihapus selama sesi volatile
                    // (issue #2253): dibaca segar tiap percobaan
                    // dari MemoryPrefs — jepretan sekali di luar
                    // loop bisa basi bila kunci dihapus lalu
                    // ditulis lagi di tengah upgrade, dan cek
                    // stabilitas hanya membandingkan cur, bukan
                    // jepretan itu. Hanya kunci yang masih
                    // hilang dari cur yang dibuang (removed -
                    // cur.keys): tulis ulang sesudah hapus
                    // membatalkan penghapusan itu.
                    val removed: Set<String> = try { (mem as? MemoryPrefs)?.removedKeysSnapshot() ?: emptySet() } catch (_: Exception) { emptySet() }
                    // Gabung, jangan timpa (issue #942): kunci yang
                    // hanya ada di store persisten lama (mis.
                    // kredensial) wajib selamat dari upgrade —
                    // snapshot volatile menang per kunci yang sama,
                    // bukan menghapus sisanya. Penghapusan yang
                    // terjadi selama sesi volatile kini ikut
                    // terbawa (issue #2253): kunci yang eksplisit
                    // dihapus dicatat MemoryPrefs dan dibuang dari
                    // gabungan — tanpa ini rahasia restore yang
                    // dihapus saat volatile bangkit dari store
                    // lama. Kunci yang tak pernah disentuh tetap
                    // selamat, jadi tradeoff #942 (kehilangan
                    // penghapusan lebih aman daripada kehilangan
                    // kredensial) tetap berlaku: yang hilang
                    // hanyalah penghapusan yang memang diminta.
                    val merged = com.redeye.parentalmonitor.utils.UpgradeMerge.merge(firstTarget, cur, removed)
                    if (!syncPrefsInto(mem, fresh, merged)) return UpgradeResult.FAILED
                    val after: Map<String, Any?> = try { HashMap(mem?.all ?: emptyMap<String, Any?>()) } catch (_: Exception) { emptyMap<String, Any?>() }
                    val freshNow: Map<String, Any?> = try { HashMap(fresh.all) } catch (_: Exception) { emptyMap<String, Any?>() }
                    stable = after == cur && freshNow == merged
                    if (!stable && attempts < 5) {
                        try { Thread.sleep(50L) } catch (_: Exception) { }
                    }
                }
                if (!stable) return UpgradeResult.UNSTABLE
                // Samakan isi volatile dengan state gabungan agar
                // loop konvergensi sesudah saklar membandingkan
                // dua store yang setara (issue #942). Kegagalan di
                // sini tak menggagalkan upgrade: loop konvergensi
                // tetap menyelaraskan tulisan yang datang telat.
                try {
                    val targetNow: Map<String, Any?> = try { HashMap(fresh.all) } catch (_: Exception) { emptyMap<String, Any?>() }
                    if (mem != null) syncPrefsInto(fresh, mem, targetNow)
                } catch (_: Exception) { }
            }
            if (adopt) {
                // Jalur adopsi (issue #2253): store persisten
                // dipakai apa adanya tanpa gabung, jadi
                // penghapusan volatile yang tercatat tak ikut —
                // hapus eksplisit di sini, dengan jepretan
                // segar (tulis ulang sesudah hapus sudah
                // mengeluarkan kunci dari daftar). Di jalur
                // gabung, syncPrefsInto sudah membuang kunci
                // yang tak ada di merged, jadi tak perlu
                // diulang.
                // Penghapusan SEBELUM tukar sharedPreferences
                // (issue #2365): dulu tukar dulu baru hapus,
                // jadi commit gagal -> FAILED tetapi percobaan
                // berikut membaca mem = fresh (bukan
                // MemoryPrefs lama), daftar penghapusan tak
                // terjangkau, dan rahasia era volatile tetap
                // hidup di cakram pada SUCCESS berikutnya.
                // Kini gagal commit meninggalkan MemoryPrefs
                // sebagai store resmi beserta daftarnya.
                val removedNow: Set<String> = try { (mem as? MemoryPrefs)?.removedKeysSnapshot() ?: emptySet() } catch (_: Exception) { emptySet() }
                if (removedNow.isNotEmpty()) {
                    // Hasil commit dinilai (issue #2338).
                    val terhapus = try {
                        val editor = fresh.edit()
                        for (key in removedNow) editor.remove(key)
                        editor.commit()
                    } catch (_: Exception) { false }
                    if (!terhapus) return UpgradeResult.FAILED
                    // Tulis ulang yang mendarat di mem selama
                    // penghapusan berjalan adalah nilai baru,
                    // bukan rahasia lama: bawa ke fresh agar
                    // tukar di bawah tak menelannya.
                    val tulisUlang: Map<String, Any?> = try {
                        HashMap(mem?.all ?: emptyMap<String, Any?>()).filterKeys { it in removedNow }
                    } catch (_: Exception) { emptyMap() }
                    if (tulisUlang.isNotEmpty()) {
                        val terbawa = try {
                            val editor = fresh.edit()
                            for ((key, value) in tulisUlang) putEntryInto(editor, key, value)
                            editor.commit()
                        } catch (_: Exception) { false }
                        if (!terbawa) return UpgradeResult.FAILED
                    }
                }
            }
            val baseMem: Map<String, Any?> = try { HashMap(mem?.all ?: emptyMap<String, Any?>()) } catch (_: Exception) { emptyMap<String, Any?>() }
            val baseFresh: Map<String, Any?> = try { HashMap(fresh.all) } catch (_: Exception) { emptyMap<String, Any?>() }
            sharedPreferences = fresh
            // Penyimpanan resmi berganti ke store persisten:
            // cermin himpunan dikenal memuat isi store LAMA
            // dan wajib dibuang di sini juga (issue #1340,
            // simetri reopenStorageLocked #1047) — tanpa ini
            // jawaban "sudah dikenal" berasal dari data
            // pra-upgrade, dan penulisan berikutnya
            // membangkitkan himpunan lama menimpa gabungan
            // yang baru saja ditulis ke store persisten.
            synchronized(a11yKnownAppsLock) { knownAppsMirror = null }
            // Cermin audit era volatile juga dibuang
            // (issue #2339, simetri reopenStorageLocked
            // #1934): append pertama sesudah upgrade
            // menimpa log gabungan dengan isi cermin
            // volatile saja bila cermin ini bertahan.
            synchronized(auditLock) { auditMirror = null }
            if (!adopt) {
                var guard = 0
                var stablePasses = 0
                while (guard < 10 && stablePasses < 2) {
                    guard++
                    val memNow: Map<String, Any?> = try { HashMap(mem?.all ?: emptyMap<String, Any?>()) } catch (_: Exception) { emptyMap<String, Any?>() }
                    val freshNow: Map<String, Any?> = try { HashMap(fresh.all) } catch (_: Exception) { emptyMap<String, Any?>() }
                    if (memNow == freshNow) {
                        stablePasses++
                        if (stablePasses < 2) {
                            try { Thread.sleep(50L) } catch (_: InterruptedException) { }
                        }
                        continue
                    }
                    stablePasses = 0
                    if (!mergeLateWritesInto(fresh, memNow, baseMem, baseFresh)) break
                }
            }
            synchronized(listenerLock) {
                for (l in listenerSet) {
                    try { fresh.registerOnSharedPreferenceChangeListener(l) } catch (_: Exception) { }
                }
            }
            clearStorageError()
            storageEncrypted = true
            UpgradeResult.SUCCESS
        } catch (e: Exception) {
            markStorageError(describeStorageError(e))
            UpgradeResult.FAILED
        }
    }

    // Pertukaran penyimpanan diserialkan dengan upgrade
    // (issue #1102): reopenStorage dulu berjalan tanpa
    // upgradeLock yang dipakai upgradeToPersistent, jadi
    // reset-dari-Setup dan refresh-upgrade bisa saling
    // menimpa hasil tukar beserta tulisan di antaranya.
    // Jendela sisa yang DITERIMA (issue #1213, DUGAAN):
    // penulis per-kunci tidak ikut memegang upgradeLock —
    // editor satu-ekspresi yang terambil dari objek lama
    // lalu ter-apply tepat sesudah field berpindah menulis
    // ke store yang ditinggalkan. Diterima karena: semua
    // setter memakai editor satu ekspresi (jendelanya
    // selebar beberapa instruksi), pertukaran hanya terjadi
    // pada momen upgrade/reset yang langka dan digerakkan
    // pemilik, lintasan konvergensi menyapu keadaan yang
    // terlihat, dan dampak terburuknya satu tulisan
    // kursor/sinkron yang sembuh sendiri — bukan kredensial
    // (penulis kredensial berurutan lewat saveCredentials
    // atomik #446).
    private fun reopenStorage(): Boolean {
        synchronized(upgradeLock) {
            return reopenStorageLocked()
        }
    }

    private fun reopenStorageLocked(): Boolean {
        val opened = openPrefs(appContext)
        sharedPreferences = opened.first
        storageEncrypted = opened.second
        // Penyimpanan diganti (reset): cermin himpunan dikenal
        // memuat isi berkas LAMA dan wajib dibuang, kalau tidak
        // jawaban "sudah dikenal" berasal dari data pra-reset
        // dan penulisan berikutnya membangkitkan himpunan lama
        // ke prefs baru (issue #1047).
        synchronized(a11yKnownAppsLock) { knownAppsMirror = null }
        // Cermin log audit (#1929) sama nasibnya: tanpa dibuang,
        // append berikutnya membangkitkan baris pra-reset ke
        // prefs baru (issue #1934).
        synchronized(auditLock) { auditMirror = null }
        synchronized(listenerLock) {
            for (l in listenerSet) {
                try { opened.first.registerOnSharedPreferenceChangeListener(l) } catch (_: Exception) { }
            }
        }
        return storageEncrypted
    }

    private fun putEntryInto(editor: android.content.SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            null -> editor.remove(key)
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Set<*> -> try {
                @Suppress("UNCHECKED_CAST")
                editor.putStringSet(key, value as Set<String>)
            } catch (_: Exception) {
                android.util.Log.w("PreferencesManager", "Dropping non-string set for $key during migration")
            }
            else -> android.util.Log.w("PreferencesManager", "Dropping unknown type for $key during migration")
        }
    }

    private fun commitGuarded(editor: android.content.SharedPreferences.Editor): Boolean {
        return try {
            editor.commit()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private val credentialLock = Any()

        @Volatile
        private var instance: PreferencesManager? = null

        fun getInstance(context: Context): PreferencesManager {
            return instance ?: synchronized(this) {
                instance ?: PreferencesManager(context.applicationContext).also { instance = it }
            }
        }

        fun peekInstance(): PreferencesManager? = instance

        @Volatile
        private var sharedMasterKey: MasterKey? = null

        @Volatile
        private var lastStorageError: String = ""

        val storageFailureReason: String
            get() = lastStorageError

        private const val OPEN_ATTEMPTS = 3
        private const val UPGRADE_ATTEMPTS = 4
        const val MAX_A11Y_KNOWN_APPS = 1000

        fun getMasterKey(context: Context): MasterKey {
            return sharedMasterKey ?: synchronized(this) {
                sharedMasterKey ?: MasterKey.Builder(context.applicationContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                    .also { sharedMasterKey = it }
            }
        }

        private fun resetCachedMasterKey() {
            synchronized(this) {
                sharedMasterKey = null
            }
        }

        private fun markStorageError(reason: String) {
            synchronized(this) {
                lastStorageError = reason
            }
        }

        private fun clearStorageError() {
            synchronized(this) {
                lastStorageError = ""
            }
        }

        private const val PREFS_NAME = "secure_prefs"

        // Nama berkas penanda boot bersama (issue #1659):
        // kontrak antara BootReceiver dan BootRestartWorker
        // — sebelumnya literal "boot_meta" tersalin 9 kali,
        // jadi mengganti nama di satu komponen akan memutus
        // kontraknya diam-diam.
        const val BOOT_META_PREFS_NAME = "boot_meta"

        private val secureRandom = java.security.SecureRandom()

        private fun openPrefs(context: Context): Pair<SharedPreferences, Boolean> {
            var failure: Exception? = null
            for (attempt in 1..OPEN_ATTEMPTS) {
                try {
                    val opened = openEncryptedPrefs(context, PREFS_NAME)
                    lastStorageError = ""
                    return Pair(opened, true)
                } catch (e: Exception) {
                    failure = e
                    synchronized(this) {
                        sharedMasterKey = null
                    }
                }
            }
            lastStorageError = describeStorageError(failure)
            android.util.Log.w("PreferencesManager", "Encrypted prefs unavailable, using volatile memory", failure)
            return Pair(MemoryPrefs(), false)
        }

        private fun describeStorageError(e: Exception?): String {
            if (e == null) return "unknown"
            val name = try { e.javaClass.simpleName.ifEmpty { "Exception" } } catch (_: Exception) { "Exception" }
            val message = try {
                e.message.orEmpty().replace(Regex("[^A-Za-z0-9 .:_-]"), " ").replace(Regex(" +"), " ").trim()
            } catch (_: Exception) {
                ""
            }
            val safeName = name.replace(Regex("[^A-Za-z0-9]"), "")
            val safeMessage = message.take(120)
            return if (safeMessage.isEmpty()) safeName else safeName + ": " + safeMessage
        }

        fun openEncryptedPrefs(context: Context, prefsName: String): SharedPreferences {
            try {
                return createEncryptedPrefs(context, prefsName)
            } catch (e: Exception) {
                try {
                    synchronized(this) {
                        sharedMasterKey = null
                    }
                } catch (_: Exception) {
                }
                throw e
            }
        }

        // RENCANA MIGRASI security-crypto (issue #1196):
        // seluruh API EncryptedSharedPreferences/MasterKey
        // terdepresiasi sejak 1.1.0-alpha07 dan artefaknya tak
        // berencana rilis lagi. Fungsi ini SATU-SATUNYA corong
        // konstruksinya di repo (terverifikasi grep) — semua
        // konsumen lewat openEncryptedPrefs — jadi migrasi
        // cukup menyentuh satu titik ini. Rancangan pengganti:
        // SharedPreferences berkas biasa yang nilainya
        // dienkripsi AES-256-GCM dengan kunci AndroidKeyStore
        // dan kuncinya ditransformasi deterministik (pengganti
        // peran AES256_SIV agar pencarian kunci tetap bisa);
        // langkahnya: baca warisan -> tulis format baru ->
        // verifikasi baca -> hapus warisan, di belakang
        // openEncryptedPrefs yang sama. Pemicu eksekusi:
        // sebelum menaikkan toolchain yang membuang artefak
        // ini, atau bila artefak ditarik dari repositori.
        private fun createEncryptedPrefs(context: Context, prefsName: String): SharedPreferences {
            return EncryptedSharedPreferences.create(
                context.applicationContext,
                prefsName,
                getMasterKey(context),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        const val KEY_BOT_TOKEN = "bot_token"
        const val KEY_CHAT_ID = "chat_id"
        const val KEY_BOT_USERNAME = "bot_username"
        const val KEY_MONITORING_ENABLED = "monitoring_enabled"
        private const val KEY_LAST_SYNC = "last_sync"
        const val KEY_SYNC_INTERVAL = "sync_interval"
        private const val KEY_LAST_SMS_ID = "last_sms_id"
        private const val KEY_LAST_SMS_TIMESTAMP = "last_sms_timestamp"
        private const val KEY_LAST_SMS_ID_MAX = "last_sms_id_max"
        private const val KEY_LAST_CALL_TIMESTAMP = "last_call_timestamp"
        private const val KEY_SIM_IDENTITY = "sim_identity"
        private const val KEY_LAST_CALL_ID = "last_call_id"
        private const val KEY_LAST_CALL_ID_MAX = "last_call_id_max"
        const val KEY_USER_DISABLED = "user_disabled_monitoring"
        private const val KEY_INITIAL_SYNC_DONE = "initial_sync_done"
        const val KEY_CAMERA_INTERVAL = "camera_interval"
        private const val KEY_LAST_UPDATE_ID = "last_update_id"
        private const val KEY_CREDENTIAL_GENERATION = "credential_generation"
        private const val KEY_LAST_PHOTO_TIME = "last_photo_time"
        private const val KEY_LAST_CAM_ERR_NOTICE = "last_cam_err_notice"
        private const val KEY_LAST_UPLOAD_ERR_NOTICE = "last_upload_err_notice"
        private const val KEY_LAST_CAM_ERR_AT = "last_cam_err_at"
        private const val KEY_LAST_UPLOAD_ERR_AT = "last_upload_err_at"
        const val KEY_MONITORING_PAUSED = "monitoring_paused"
        const val KEY_PHOTO_PAUSED_UNTIL = "photo_paused_until"
        const val KEY_PHOTO_PAUSE_SOURCE = "photo_pause_source"
        private const val KEY_PHOTO_PAUSED_ELAPSED_UNTIL = "photo_paused_elapsed_until"
        const val KEY_PATROL_ENABLED = "patrol_enabled"
        const val KEY_NIGHT_MODE = "night_mode"
        const val KEY_PATROL_INTERVAL = "patrol_interval"
        private const val KEY_CAMERA_FACING = "camera_facing"
        const val KEY_USER_CONSENTED = "user_consented_monitoring"
        const val KEY_NOTIF_FORWARD = "notif_forward_enabled"
        private const val KEY_OTP_MASK = "otp_mask_enabled"
        private const val KEY_RESTORE_STRICT = "restore_strict_enabled"
        private const val KEY_RESTORE_PIN_FAIL_COUNT = "restore_pin_fail_count"
        private const val KEY_RESTORE_PIN_LAST_KEY = "restore_pin_last_key"
        private const val KEY_RESTORE_PIN_LOCKOUT_UNTIL = "restore_pin_lockout_until"
        private const val KEY_RESTORE_PIN_LOCKOUT_ELAPSED_START = "restore_pin_lockout_elapsed_start"
        private const val KEY_ACCESS_PIN_FAIL_COUNT = "access_pin_fail_count"
        private const val KEY_ACCESS_PIN_LOCKOUT_UNTIL = "access_pin_lockout_until"
        private const val KEY_ACCESS_PIN_LOCKOUT_ELAPSED_START = "access_pin_lockout_elapsed_start"
        private const val KEY_RESTORE_CODE_FAIL_COUNT = "restore_code_fail_count"
        private const val KEY_RESTORE_CODE_LOCKOUT_UNTIL = "restore_code_lockout_until"
        private const val KEY_RESTORE_CODE_LOCKOUT_ELAPSED_START = "restore_code_lockout_elapsed_start"
        private const val KEY_LOGIN_GLOBAL_LOCKOUT_UNTIL = "login_global_lockout_until"
        private const val KEY_LOGIN_GLOBAL_LOCKOUT_ELAPSED_START = "login_global_lockout_elapsed_start"
        private const val KEY_LOGIN_SENDER_LOCKOUTS = "login_sender_lockouts"
        private const val KEY_LOGIN_FAIL_BUDGET = "login_fail_budget"
        private const val KEY_PAIR_FAIL_BUDGET = "pair_fail_budget"
        private const val KEY_PAIR_GLOBAL_LOCKOUT_UNTIL = "pair_global_lockout_until"
        private const val KEY_PAIR_GLOBAL_LOCKOUT_ELAPSED_START = "pair_global_lockout_elapsed_start"
        private const val KEY_RESTORE_SECRET = "restore_code_secret"
        private const val KEY_AUDIT_LOG = "audit_log"
        const val KEY_CRED_ERROR = "credential_error"
        private const val KEY_CRED_ERROR_AT = "credential_error_at"
        private const val KEY_CRED_ERROR_ELAPSED = "credential_error_elapsed"
        private const val KEY_COMMANDS_TOKEN_HASH = "commands_token_hash"
        private const val KEY_RING_PREV_VOL = "ring_prev_volume"
        private const val KEY_RING_SAVED_AT = "ring_saved_at"
        private const val KEY_PENDING_PROMPT_CMD = "pending_prompt_cmd"
        private const val KEY_PENDING_PROMPT_AT = "pending_prompt_at"
        private const val KEY_PENDING_SMS_NUMBER = "pending_sms_number"
        private const val KEY_PENDING_SMS_TEXT = "pending_sms_text"
        private const val KEY_PENDING_SMS_AT = "pending_sms_at"
        private const val KEY_PENDING_SMS_OWNER = "pending_sms_owner"
        private const val KEY_PENDING_CLEAR_AT = "pending_clear_at"
        private const val KEY_PENDING_CLEAR_OWNER = "pending_clear_owner"
        private const val KEY_PENDING_CLEAR_MSG = "pending_clear_msg"
        private const val KEY_RESTORE_CONFIRMED_JSON = "restore_confirmed_json"
        private const val KEY_RESTORE_EPOCH = "restore_epoch"
        private const val KEY_RESTORE_CONFIRMED_DEADLINE = "restore_confirmed_deadline"
        private const val KEY_PENDING_CLEANUP_SPEC = "pending_cleanup_spec"
        private const val KEY_PENDING_CLEANUP_AT = "pending_cleanup_at"
        private const val KEY_PENDING_CLEANUP_OWNER = "pending_cleanup_owner"
        private const val KEY_PENDING_CLEANUP_MSG = "pending_cleanup_msg"
        private const val KEY_LAST_SMS_SEND_AT = "last_sms_send_at"
        const val KEY_OWNER_ID = "owner_user_id"
        const val KEY_ACCESS_PIN = "access_pin"
        private const val KEY_OWNER_PAIR_CODE = "owner_pair_code"
        private const val KEY_OWNER_PAIR_AT = "owner_pair_at"
        private const val KEY_PENDING_MSG_DROPS = "pending_msg_drops"
        private const val KEY_PENDING_QUEUE_DROPS = "pending_queue_drops"
        private const val KEY_PENDING_NOTIF_DROPS = "pending_notif_drops"
        private const val KEY_DROP_NOTICE_BATCH = "drop_notice_batch"
        private const val KEY_FORWARDED_NOTIF_IDS = "forwarded_notif_ids"
        private const val KEY_NOTIF_GROUP_FORWARDED = "notif_group_forwarded"
        private const val KEY_PENDING_NOTIF_DROPS_SINCE = "pending_notif_drops_since"
        private const val KEY_PERM_HEALTH_ALERT = "perm_health_alert_at"
        private const val KEY_PERM_SNAPSHOT = "perm_snapshot"
        private const val KEY_LAST_PHOTO_HASH = "last_photo_hash"
        private const val KEY_HELD_PHOTO_HASH = "held_photo_hash"
        private const val KEY_HELD_PHOTO_HASHES = "held_photo_hashes"
        private const val KEY_DIGEST_AT = "digest_at"
        private const val KEY_PATROL_LAST_AT = "patrol_last_at"
        private const val KEY_PATROL_LAST_ELAPSED = "patrol_last_elapsed"
        private const val KEY_BATTERY_ALERT_AT = "battery_alert_at"
        private const val KEY_BATTERY_CRITICAL_ALERT_AT = "battery_critical_alert_at"
        private const val KEY_LAST_LOC_LAT = "last_loc_lat_e6"
        private const val KEY_LAST_LOC_LON = "last_loc_lon_e6"
        private const val KEY_LAST_LOC_AT = "last_loc_at"
        private const val KEY_LAST_LOC_ACC = "last_loc_acc_m"
        private const val KEY_TRAIL = "trail_24"
        private const val KEY_TRAIL_TRIMMED_FROM = "trail_trimmed_from"
        private const val KEY_DAILY_FACTS = "daily_facts"
        private const val KEY_ANOMALY_ALERTS = "anomaly_alerts"
        private const val KEY_ANOMALY_ALERTS_AT = "anomaly_alerts_at"
        private const val KEY_BEGADANG_DATE = "begadang_date"
        private const val KEY_BEGADANG_DATE_AT = "begadang_date_at"
        private const val KEY_JEMPUT_RAD = "jemput_radius_m"
        const val KEY_WATCH_KEYWORDS = "watch_keywords"
        private const val KEY_HOME_LAT = "home_lat_e6"
        private const val KEY_HOME_LON = "home_lon_e6"
        private const val KEY_HOME_RAD = "home_radius_m"
        private const val KEY_HOME_STATE = "home_state"
        private const val KEY_HOME_ALERT_AT = "home_alert_at"
        private const val KEY_SCHOOL_LAT = "school_lat_e6"
        private const val KEY_SCHOOL_LON = "school_lon_e6"
        private const val KEY_SCHOOL_RAD = "school_radius_m"
        private const val KEY_SCHOOL_STATE = "school_state"
        private const val KEY_SCHOOL_ALERT_AT = "school_alert_at"
        private const val KEY_NIGHT_DIGEST_DATE = "night_digest_date"
        private const val KEY_NIGHT_DIGEST_DONE_AT = "night_digest_done_at"
        private const val KEY_NIGHT_DIGEST_OFFSET = "night_digest_offset"
        private const val KEY_LAST_DATA_AT = "last_data_at"
        private const val KEY_LOC_FAIL_COUNT = "loc_fail_count"
        private const val KEY_HEALTH_ALERT_AT = "health_alert_at"
        const val KEY_WATCH_NUMBERS = "watch_numbers"
        private const val KEY_CURFEW_TIME = "curfew_time"
        private const val KEY_CURFEW_DATE = "curfew_alert_date"
        private const val KEY_CURFEW_DATE_AT = "curfew_alert_date_at"
        private const val KEY_SCHOOL_DATE = "school_alert_date"
        private const val KEY_SCHOOL_DATE_AT = "school_alert_date_at"
        private const val KEY_LAST_ALIVE_AT = "last_alive_at"
        private const val KEY_LAST_ALIVE_ELAPSED = "last_alive_elapsed"
        private const val KEY_LIVENESS_KILLS = "liveness_kills"
        private const val KEY_LIVENESS_KILLS_UNREPORTED = "liveness_kills_unreported"
        private const val KEY_LIVENESS_REPORT_AT = "liveness_report_at"
        private const val KEY_HEARTBEAT_HOURS = "heartbeat_hours"
        private const val KEY_HEARTBEAT_AT = "heartbeat_at"
        private const val KEY_HEARTBEAT_ELAPSED = "heartbeat_elapsed"
        private const val KEY_LIVE_TEST_PENDING = "live_test_pending"
        private const val KEY_LIVE_TEST_STARTED_ELAPSED = "live_test_started_elapsed"
        private const val KEY_LIVE_TEST_STARTED_WALL = "live_test_started_wall"
        private const val KEY_LIVE_TEST_BOOT_COUNT = "live_test_boot_count"
        private const val KEY_LIVE_TEST_BY_ALARM = "live_test_by_alarm"
        private const val KEY_LIVE_TEST_LAST_SEC = "live_test_last_sec"
        private const val KEY_LAST_SEND_OK_ELAPSED = "last_send_ok_elapsed"
        private const val KEY_LAST_SEND_OK_WALL = "last_send_ok_wall"
        private const val KEY_SILENT_HEAL_AT = "silent_heal_at"
        private const val KEY_SILENT_HEAL_STAGE = "silent_heal_stage"
        private const val KEY_SILENT_HEALS = "silent_heals"
        private const val KEY_VEHICLE_ALERT_ENABLED = "vehicle_alert_enabled"
        private const val KEY_LAST_VEHICLE_ALERT_AT = "last_vehicle_alert_at"
        private const val KEY_DATA_SAVER_ENABLED = "data_saver_enabled"
        private const val KEY_DATA_SAVER_NOTICE_AT = "data_saver_notice_at"
        private const val KEY_A11Y_USAGE_DATE = "a11y_usage_date"
        private const val KEY_A11Y_USAGE_JSON = "a11y_usage_json"
        private const val KEY_A11Y_USAGE_PREV_DATE = "a11y_usage_prev_date"
        private const val KEY_A11Y_USAGE_PREV_JSON = "a11y_usage_prev_json"
        private const val KEY_A11Y_USAGE_PREV2_DATE = "a11y_usage_prev2_date"
        private const val KEY_A11Y_USAGE_PREV2_JSON = "a11y_usage_prev2_json"
        private const val KEY_A11Y_NIGHT_ALERT_PKG = "a11y_night_alert_pkg"
        private const val KEY_A11Y_NIGHT_ALERT_AT = "a11y_night_alert_at"
        private const val KEY_A11Y_NIGHT_ALERT_ELAPSED = "a11y_night_alert_elapsed"
        private const val KEY_A11Y_OPEN_SESSION_PKG = "a11y_open_session_pkg"
        private const val KEY_A11Y_OPEN_SESSION_START_WALL = "a11y_open_session_start_wall"
        private const val KEY_A11Y_OPEN_SESSION_START_ELAPSED = "a11y_open_session_start_elapsed"
        private const val KEY_A11Y_KNOWN_APPS = "a11y_known_apps"
        private const val KEY_A11Y_KNOWN_SEEDED = "a11y_known_seeded"
        private const val KEY_LAST_PACKAGE_EVENT = "last_package_event"
        private const val KEY_A11Y_APP_ALERT = "a11y_app_alert"
        private const val KEY_A11Y_TAMPER = "a11y_tamper"
        private const val KEY_A11Y_SETTINGS_GRACE = "a11y_settings_grace"
        private const val KEY_A11Y_ADMIN_GRACE = "a11y_admin_grace"
        private const val KEY_A11Y_SETTINGS_GRACE_ELAPSED = "a11y_settings_grace_elapsed"
        private const val KEY_A11Y_SETTINGS_GRACE_BOOT = "a11y_settings_grace_boot"
        private const val KEY_A11Y_ADMIN_GRACE_BOOT = "a11y_admin_grace_boot"
        private const val KEY_A11Y_ADMIN_GRACE_ELAPSED = "a11y_admin_grace_elapsed"
        private const val KEY_A11Y_APP_WATCH = "a11y_app_watch"
        private const val KEY_A11Y_APP_WATCH_PACKAGES = "a11y_app_watch_packages"
        private const val KEY_A11Y_EVER_ENABLED = "a11y_ever_enabled"
        private const val KEY_A11Y_DISABLED_ALERT_AT = "a11y_disabled_alert_at"
        const val KEY_A11Y_UNBOUND_SINCE_AT = "a11y_unbound_since_at"
        private const val KEY_A11Y_KEYWORD_DAY = "a11y_keyword_day"
        private const val KEY_A11Y_KEYWORD_DAY_AT = "a11y_keyword_day_at"
        private const val KEY_A11Y_KEYWORD_COUNT = "a11y_keyword_count"
        private const val KEY_A11Y_KEYWORD_JSON = "a11y_keyword_json"
        private const val KEY_A11Y_TAMPER_JSON = "a11y_tamper_json"

        private fun clearStaleCredentialError(target: PreferencesManager) {
            try {
                val now = System.currentTimeMillis()
                val errCode = target.credentialError
                val errAt = target.credentialErrorAt
                if (errAt == 0L) return
                // Pola jam ganda yang sama dengan sweepAuthBlock
                // (issue #756 — salinan ini tertinggal dari perbaikan
                // #733): usia blokir dihitung dari jangkar monoton bila
                // ada; pembersihan dini karena jam dinding mundur hanya
                // berlaku untuk penanda warisan tanpa jangkar.
                val elapsed = target.credentialErrorElapsed
                val age = com.redeye.parentalmonitor.utils.NetworkUtils.blockAgeMs(
                    errAt, elapsed, now, android.os.SystemClock.elapsedRealtime()
                )
                if (age >= 30 * 60_000L || (elapsed <= 0L && now < errAt)) {
                    // Penjaga kecocokan (issue #2336): penanda
                    // yang dinilai basi di atas tak boleh
                    // menghapus penanda BARU yang dipasang
                    // jalur lain di sela baca dan hapus.
                    target.clearCredentialErrorIfMatches(errCode, errAt, elapsed)
                }
            } catch (_: Exception) {
            }
        }

        fun refreshInstance(context: Context): Boolean {
            val current = synchronized(this) {
                instance ?: try {
                    val created = PreferencesManager(context.applicationContext)
                    if (instance == null) instance = created
                    instance
                } catch (_: Exception) {
                    null
                }
            } ?: return false
            if (current.isStorageEncrypted) return true
            return try {
                if (current.upgradeToPersistent()) {
                    clearStaleCredentialError(current)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

        fun resetEncryptedStorage(context: Context): StorageRecovery {
            // Urutan kunci tunggal (issue #2359):
            // upgradeLock SELALU sebelum monitor companion.
            // Jalur upgrade memegang upgradeLock lalu
            // mengambil monitor companion
            // (clearStorageError/markStorageError/
            // resetCachedMasterKey/openEncryptedPrefs);
            // reset dulu sebaliknya (monitor companion ->
            // reopenStorage -> upgradeLock) sehingga
            // keduanya bisa deadlock permanen. Reset kini
            // mengambil upgradeLock instans lebih dulu;
            // reopenStorage di dalam mengambilnya lagi
            // secara reentrant. Tanpa instans tak ada
            // upgrade yang berjalan, jadi langsung jalan
            // (pembuatan instans terserialkan monitor
            // companion di dalam).
            val existing = instance
            return if (existing != null) {
                synchronized(existing.upgradeLock) {
                    resetEncryptedStorageLocked(context)
                }
            } else {
                resetEncryptedStorageLocked(context)
            }
        }

        private fun resetEncryptedStorageLocked(context: Context): StorageRecovery {
            var current: PreferencesManager? = null
            var reopened = false
            var preservedGeneration = 0L
            synchronized(this) {
                preservedGeneration = try { instance?.credentialGeneration ?: 0L } catch (_: Exception) { 0L }
                try {
                    val app = context.applicationContext
                    // Hasil hapus dinilai (issue #2324):
                    // deleteSharedPreferences mengembalikan
                    // false tanpa melempar; dulu master key
                    // tetap dihapus sesudahnya sehingga
                    // berkas prefs selamat tapi tak bisa
                    // didekripsi selamanya. Berkas yang memang
                    // tak ada (false sah) dibedakan dari
                    // gagal hapus berkas yang ada.
                    for (nama in listOf(PREFS_NAME, MessageQueue.QUEUE_PREFS_NAME)) {
                        val berkas = java.io.File(java.io.File(app.filesDir.parentFile, "shared_prefs"), "$nama.xml")
                        val ada = try { berkas.exists() } catch (_: Exception) { false }
                        val terhapus = app.deleteSharedPreferences(nama)
                        if (ada && !terhapus) {
                            android.util.Log.w("PreferencesManager", "Gagal menghapus prefs terenkripsi: $nama")
                            return StorageRecovery.FAILED
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("PreferencesManager", "Gagal menghapus prefs terenkripsi", e)
                    return StorageRecovery.FAILED
                }
                try {
                    val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore")
                    keyStore.load(null)
                    keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                } catch (_: Exception) {
                }
                sharedMasterKey = null
                current = instance
                reopened = try { current?.reopenStorage() == true } catch (_: Exception) { false }
            }
            return try {
                val ok = if (current != null) reopened else getInstance(context).isStorageEncrypted
                if (ok && preservedGeneration > 0L) {
                    try { (current ?: instance)?.seedCredentialGeneration(preservedGeneration + 1) } catch (_: Exception) { }
                }
                if (ok) {
                    try {
                        MessageQueue.getInstance(context).reopenAfterStorageReset()
                    } catch (_: Exception) {
                    }
                    StorageRecovery.RESET
                } else {
                    StorageRecovery.FAILED
                }
            } catch (_: Exception) {
                StorageRecovery.FAILED
            }
        }
    }

    val botToken: String
        get() = prefString(KEY_BOT_TOKEN, "")

    val chatId: String
        get() = prefString(KEY_CHAT_ID, "")

    // Username bot sendiri (issue #843): dipelajari dari getMe agar
    // perintah beralamat @BotLain bisa dikenali bukan untuk bot ini.
    // Metadata saja, bukan kredensial — tak menaikkan generasi.
    var botUsername: String
        get() = prefString(KEY_BOT_USERNAME, "")
        set(value) {
            // Audit 2292: commit, bukan apply — pengosongan
            // saat token berganti yang hanya apply() bisa bangkit
            // dari cakram bila proses mati sebelum flush, sehingga
            // username bot lama menempel pada token baru dan gerbang
            // belajar getMe (yang hanya jalan bila kosong) tak
            // terisi ulang; perintah untuk bot baru diabaikan
            // sebagai "untuk bot lain" (sekelas #2004/#1996).
            sharedPreferences.edit().putString(KEY_BOT_USERNAME, value).commit()
        }

    val isMonitoringEnabled: Boolean
        get() = prefBoolean(KEY_MONITORING_ENABLED, false)

    var lastSyncTime: Long
        get() = prefLong(KEY_LAST_SYNC, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_SYNC, value).apply()

    var syncInterval: Int
        get() = prefInt(KEY_SYNC_INTERVAL, com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL)
        set(value) = sharedPreferences.edit().putInt(KEY_SYNC_INTERVAL, value).apply()

    val lastSmsId: Long
        get() = prefLong(KEY_LAST_SMS_ID, 0L)

    // Jangkar sapuan baris sisipan terlambat sisi SMS
    // (issue #2020): id terbesar yang pernah terkirim —
    // pasangan kursor tak cukup karena DATE SMS adalah cap
    // SMSC, jadi baris yang ditahan SMSC tiba ber-id besar
    // bertanggal kecil dan tak terpilih keyset lagi.
    val lastSmsIdMax: Long
        get() = prefLong(KEY_LAST_SMS_ID_MAX, 0L)

    val lastSmsTimestamp: Long
        get() = prefLong(KEY_LAST_SMS_TIMESTAMP, 0L)

    val lastCallTimestamp: Long
        get() = prefLong(KEY_LAST_CALL_TIMESTAMP, 0L)

    val lastCallId: Long
        get() = prefLong(KEY_LAST_CALL_ID, 0L)

    // Id panggilan terbesar yang sungguh terkirim (issue
    // #2012): jangkar sapuan baris sisipan terlambat.
    // Terpisah dari pasangan kursor keyset (#655).
    val lastCallIdMax: Long
        get() = prefLong(KEY_LAST_CALL_ID_MAX, 0L)

    val userDisabledMonitoring: Boolean
        get() = prefBoolean(KEY_USER_DISABLED, false)

    var initialSyncDone: Boolean
        get() = prefBoolean(KEY_INITIAL_SYNC_DONE, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_INITIAL_SYNC_DONE, value).apply()

    fun setInitialSyncDoneSync(done: Boolean): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putBoolean(KEY_INITIAL_SYNC_DONE, done))
        } catch (_: Exception) {
            false
        }
    }

    var cameraInterval: Int
        get() = prefInt(KEY_CAMERA_INTERVAL, 1)
        set(value) = sharedPreferences.edit().putInt(KEY_CAMERA_INTERVAL, value).apply()

    val lastUpdateId: Long
        get() = prefLong(KEY_LAST_UPDATE_ID, 0L)

    private fun commitWithRetry(build: (android.content.SharedPreferences.Editor) -> android.content.SharedPreferences.Editor): Boolean {
        // Tiap percobaan ditangkap sendiri (issue #1180):
        // sebelumnya satu try membungkus kedua commit sehingga
        // commit pertama yang MELEMPAR langsung gagal total
        // tanpa percobaan kedua — retry hanya berlaku untuk
        // commit yang mengembalikan false.
        for (percobaan in 0..1) {
            val ok = try {
                build(sharedPreferences.edit()).commit()
            } catch (_: Exception) {
                false
            }
            if (ok) return true
        }
        return false
    }

    fun setLastUpdateIdSync(id: Long): Boolean {
        return commitWithRetry { it.putLong(KEY_LAST_UPDATE_ID, id) }
    }

    // Hapus INTI kredensial sekaligus — atomik dan tahan
    // (issue #1360): jalur hapus di Setup sebelumnya menulis
    // token/chat/owner lewat setter individual apply(), dan
    // PIN baru dihapus pada gelombang kedua SESUDAH panggilan
    // jaringan yang bisa menggantung semenit lebih. Mati
    // proses di jendela itu menyisakan keadaan campuran
    // (token kosong tetapi PIN lama masih dipakai /login),
    // dan apply() yang belum ter-flush bisa membangkitkan
    // kredensial "terhapus" sesudah restart paksa. Satu
    // editor + commit() menutup kedua jendela; generasi
    // kredensial naik sekali, seperti saveCredentials.
    fun clearCredentialCoreSync(): Boolean {
        return try {
            synchronized(credentialLock) {
                val editor = sharedPreferences.edit()
                    .putString(KEY_BOT_TOKEN, "")
                    .putString(KEY_CHAT_ID, "")
                    .putLong(KEY_OWNER_ID, 0L)
                    .putString(KEY_ACCESS_PIN, "")
                    .putLong(KEY_LAST_UPDATE_ID, 0L)
                    // Hapus lokal juga membatalkan catatan
                    // restore tertahan (issue #1600): tanpa
                    // ini cadangan terkonfirmasi bisa bangkit
                    // dan menghidupkan lagi kredensial yang
                    // baru dihapus pemilik lewat Setup.
                    .putString(KEY_RESTORE_CONFIRMED_JSON, "")
                    .putLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
                    // Audit 2266: residu kredensial ikut
                    // dihapus di gelombang inti, bukan
                    // bergantung pada gelombang 2 pemanggil
                    // (Setup) yang berjalan sesudah panggilan
                    // jaringan dan terlewat bila proses mati:
                    // kode pairing + token hash perintah +
                    // catatan error kredensial + rahasia
                    // restore (dibuat ulang malas saat
                    // dipakai lagi, seperti #2003).
                    .putString(KEY_OWNER_PAIR_CODE, "")
                    .putLong(KEY_OWNER_PAIR_AT, 0L)
                    .putString(KEY_COMMANDS_TOKEN_HASH, "")
                    .putString(KEY_CRED_ERROR, "")
                    .putLong(KEY_CRED_ERROR_AT, 0L)
                    .putLong(KEY_CRED_ERROR_ELAPSED, 0L)
                    .remove(KEY_RESTORE_SECRET)
                    // Audit 2293: residu #2266 — username bot
                    // ikut dihapus di gelombang inti, bukan
                    // bergantung pada gelombang 2 Setup yang
                    // berjalan sesudah panggilan jaringan:
                    // mati proses di antaranya menyisakan
                    // username era lama untuk token baru dan
                    // gerbang belajar getMe (yang hanya jalan
                    // bila kosong) tak terisi ulang.
                    .putString(KEY_BOT_USERNAME, "")
                bumpCredentialGeneration(editor)
                // Commit yang membersihkan kode pasangan
                // terserialkan dengan ensureOwnerPairCode
                // (issue #1951): kunci pasangan diambil di
                // dalam kunci kredensial di semua situs.
                // Hasil commit dikembalikan (issue #2366):
                // dulu dibuang + pengecualian ditelan,
                // jadi penghapusan yang gagal tercakram
                // tak terdeteksi pemanggil Setup.
                synchronized(pairCodeLock) { editor.commit() }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setLastUpdateIdIfGenerationSync(id: Long, generation: Long): Boolean {
        return synchronized(credentialLock) {
            if (credentialGeneration != generation) return@synchronized false
            if (id <= lastUpdateId) return@synchronized true
            setLastUpdateIdSync(id) && lastUpdateId >= id
        }
    }

    fun seedCredentialGeneration(value: Long) {
        synchronized(credentialLock) {
            if (value > credentialGeneration) {
                try {
                    sharedPreferences.edit().putLong(KEY_CREDENTIAL_GENERATION, value).commit()
                } catch (_: Exception) {
                }
            }
        }
    }

    val credentialGeneration: Long
        get() = prefLong(KEY_CREDENTIAL_GENERATION, 0L)

    var lastPhotoTime: Long
        get() = prefLong(KEY_LAST_PHOTO_TIME, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_PHOTO_TIME, value).apply()

    var lastCameraErrorNotice: Long
        get() = prefLong(KEY_LAST_CAM_ERR_NOTICE, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_CAM_ERR_NOTICE, value).apply()

    var lastUploadErrorNotice: Long
        get() = prefLong(KEY_LAST_UPLOAD_ERR_NOTICE, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_UPLOAD_ERR_NOTICE, value).apply()

    var lastCameraErrorAt: Long
        get() = prefLong(KEY_LAST_CAM_ERR_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_CAM_ERR_AT, value).apply()

    var lastUploadErrorAt: Long
        get() = prefLong(KEY_LAST_UPLOAD_ERR_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_UPLOAD_ERR_AT, value).apply()

    val monitoringPaused: Boolean
        get() = prefBoolean(KEY_MONITORING_PAUSED, false)

    // Varian commit untuk gerbang jeda utama (issue #1395):
    // monitoringPaused dibaca semua jalur sebagai penentu
    // pemantauan jalan/berhenti; penulisan /stop yang hanya
    // apply() bisa hilang oleh mati proses di jendela flush
    // sehingga pemantauan bangkit sendiri sesudah restart
    // tanpa sepengetahuan pemilik.
    fun setMonitoringPausedSync(paused: Boolean): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putBoolean(KEY_MONITORING_PAUSED, paused))
        } catch (_: Exception) {
            false
        }
    }

    private val packageEventLock = Any()

    // Klaim peristiwa paket untuk dedupe antar-instance
    // receiver (issue #1413): PackageChangeReceiver hidup
    // sebagai receiver manifest DAN instance dinamis;
    // satu-satunya pencegah alert ganda selama ini adalah
    // larangan siaran implisit API 26+ yang bisa diabaikan
    // OEM. Klaim pertama dalam jendela 15 detik menang;
    // salinan siaran yang sama (instance mana pun) kalah.
    fun claimPackageEvent(action: String, pkg: String, now: Long): Boolean {
        synchronized(packageEventLock) {
            val kunci = action + "|" + pkg
            val tersimpan = try { sharedPreferences.getString(KEY_LAST_PACKAGE_EVENT, "") ?: "" } catch (_: Exception) { "" }
            // Himpunan kecil klaim terakhir (issue #1429):
            // satu slot tunggal tergusur oleh peristiwa paket
            // LAIN yang menyelinap di antara dua salinan
            // siaran yang sama, sehingga alert ganda masih
            // mungkin. Simpan sampai 8 entri (aksi|paket|cap)
            // dan buang yang kedaluwarsa saat menulis.
            val entri = ArrayList<String>()
            var sudahAda = false
            for (bagian in tersimpan.split(";")) {
                val p1 = bagian.lastIndexOf('|')
                if (p1 <= 0) continue
                val ts = bagian.substring(p1 + 1).toLongOrNull() ?: continue
                if (now - ts !in 0..15_000L) continue
                if (bagian.substring(0, p1) == kunci) sudahAda = true
                entri.add(bagian)
            }
            if (sudahAda) return false
            entri.add(kunci + "|" + now)
            val gabung = entri.takeLast(8).joinToString(";")
            return try {
                // Arah gagal diselaraskan (issue #1429): klaim
                // yang gagal disimpan JANGAN membatalkan alert
                // — pemanggil pun memilih lanjut pada jalur
                // pengecualiannya. Risikonya hanya alert ganda,
                // bukan alert hilang.
                commitGuarded(sharedPreferences.edit().putString(KEY_LAST_PACKAGE_EVENT, gabung))
                true
            } catch (_: Exception) {
                true
            }
        }
    }

    var photoPausedUntil: Long
        get() = prefLong(KEY_PHOTO_PAUSED_UNTIL, 0L)
        set(value) {
            // Jangkar monoton disimpan dalam edit yang sama
            // (issue #939): tenggat elapsedRealtime pendamping
            // tenggat jam dinding, agar sisa jeda kebal
            // kemunduran jam dinding.
            val elapsed = try {
                if (value > 0L) {
                    android.os.SystemClock.elapsedRealtime() +
                        (value - System.currentTimeMillis()).coerceAtLeast(0L)
                } else {
                    0L
                }
            } catch (_: Exception) {
                0L
            }
            // commit, bukan apply (issue #1996,
            // residu terakhir keluarga #1979): penulis
            // setter ini memasang jeda admin loop kamera
            // dan menolkan jeda saat wipe -- flush yang
            // hilang bisa membatalkan jeda admin atau
            // menghidupkan jeda lama sesudah wipe.
            sharedPreferences.edit()
                .putLong(KEY_PHOTO_PAUSED_UNTIL, value)
                .putLong(KEY_PHOTO_PAUSED_ELAPSED_UNTIL, elapsed)
                .commit()
        }

    val photoPausedElapsedUntil: Long
        get() = prefLong(KEY_PHOTO_PAUSED_ELAPSED_UNTIL, 0L)

    var photoPauseSource: Int
        get() = prefInt(KEY_PHOTO_PAUSE_SOURCE, 0)
        set(value) {
            sharedPreferences.edit().putInt(KEY_PHOTO_PAUSE_SOURCE, value).commit()
        }

    fun setPhotoPause(until: Long, source: Int) {
        try {
            val elapsed = if (until > 0L) {
                android.os.SystemClock.elapsedRealtime() +
                    (until - System.currentTimeMillis()).coerceAtLeast(0L)
            } else {
                0L
            }
            // commit (issue #1979): jeda foto adalah
            // keputusan pengguna yang dibaca lagi sesudah
            // proses bangkit -- apply yang hilang oleh
            // kematian proses membatalkan jeda senyap dan
            // foto otomatis jalan lagi di masa jeda.
            sharedPreferences.edit()
                .putLong(KEY_PHOTO_PAUSED_UNTIL, until)
                .putLong(KEY_PHOTO_PAUSED_ELAPSED_UNTIL, elapsed)
                .putInt(KEY_PHOTO_PAUSE_SOURCE, source)
                .commit()
        } catch (_: Exception) {
        }
    }

    var patrolEnabled: Boolean
        get() = prefBoolean(KEY_PATROL_ENABLED, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_PATROL_ENABLED, value).apply()

    var nightMode: Boolean
        get() = prefBoolean(KEY_NIGHT_MODE, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_NIGHT_MODE, value).apply()

    var patrolInterval: Int
        get() = prefInt(KEY_PATROL_INTERVAL, 30)
        set(value) = sharedPreferences.edit().putInt(KEY_PATROL_INTERVAL, value).apply()

    var cameraFacing: String
        get() = prefString(KEY_CAMERA_FACING, "front")
        set(value) = sharedPreferences.edit().putString(KEY_CAMERA_FACING, value).apply()

    fun isConfigured(): Boolean {
        return try { botToken.isNotEmpty() && chatId.isNotEmpty() } catch (_: Exception) { false }
    }

    fun registerChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        // Tambah ke himpunan + tempel ke objek prefs yang
        // SAMA di bawah satu kunci (issue #1102): membaca
        // field di luar kunci bisa menempelkan listener ke
        // objek lama yang sedang ditinggalkan pertukaran
        // penyimpanan — listener tak pernah menerima
        // perubahan dari objek baru.
        synchronized(listenerLock) {
            listenerSet.add(listener)
            try { sharedPreferences.registerOnSharedPreferenceChangeListener(listener) } catch (_: Exception) { }
        }
    }

    fun unregisterChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listenerLock) {
            listenerSet.remove(listener)
            try { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) } catch (_: Exception) { }
        }
    }

    fun snapshot(): Map<String, Any?> {
        return try {
            val raw = sharedPreferences.all
            val copy = HashMap<String, Any?>(raw.size)
            for ((k, v) in raw) {
                copy[k] = if (v is Set<*>) HashSet(v) else v
            }
            copy
        } catch (_: Exception) {
            emptyMap()
        }
    }

    val userConsentedMonitoring: Boolean
        get() = prefBoolean(KEY_USER_CONSENTED, false)

    var notifForwardEnabled: Boolean
        get() = prefBoolean(KEY_NOTIF_FORWARD, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_NOTIF_FORWARD, value).apply()

    var otpMaskEnabled: Boolean
        get() = prefBoolean(KEY_OTP_MASK, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_OTP_MASK, value).apply()

    var restoreStrict: Boolean
        get() = prefBoolean(KEY_RESTORE_STRICT, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_RESTORE_STRICT, value).apply()

    val restorePinLockoutUntil: Long
        get() = try { sharedPreferences.getLong(KEY_RESTORE_PIN_LOCKOUT_UNTIL, 0L) } catch (_: Exception) { 0L }

    val restorePinLockoutElapsedStart: Long
        get() = try { sharedPreferences.getLong(KEY_RESTORE_PIN_LOCKOUT_ELAPSED_START, 0L) } catch (_: Exception) { 0L }

    // Catat kegagalan PIN restore secara ATOMIK (issue
    // #1210): anggaran lockout DIBAGI restore lokal
    // (SetupActivity) dan jarak jauh (MonitoringService),
    // jadi baca-hitung-tulis wajib di bawah prefsRmwLock
    // yang sama untuk kedua pemanggil — tanpa kunci, dua
    // tebakan berbeda yang bersamaan terhitung satu.
    // Seluruh keadaan ditulis dalam SATU edit commit agar
    // mati proses di tengah tak menyisakan lockoutUntil
    // tanpa jangkar monotonnya.
    fun registerRestorePinFailure(blob: String, pin: String): Triple<Int, Long, Boolean> {
        synchronized(prefsRmwLock) {
            val prevCount = try { sharedPreferences.getInt(KEY_RESTORE_PIN_FAIL_COUNT, 0) } catch (_: Exception) { 0 }
            val prevKey = prefString(KEY_RESTORE_PIN_LAST_KEY, "")
            val newKey = com.redeye.parentalmonitor.utils.RestorePinGate.attemptKey(blob, pin)
            val hasil = com.redeye.parentalmonitor.utils.RestorePinGate.registerFailure(prevCount, System.currentTimeMillis(), prevKey, newKey)
            if (hasil.third) {
                try {
                    val editor = sharedPreferences.edit()
                        .putInt(KEY_RESTORE_PIN_FAIL_COUNT, hasil.first)
                        .putString(KEY_RESTORE_PIN_LAST_KEY, newKey)
                    if (hasil.second > 0L) {
                        editor.putLong(KEY_RESTORE_PIN_LOCKOUT_UNTIL, hasil.second)
                            .putLong(KEY_RESTORE_PIN_LOCKOUT_ELAPSED_START, android.os.SystemClock.elapsedRealtime())
                    }
                    // Hasil commit dinilai (issue #2180):
                    // commit yang gagal tulis membiarkan
                    // lockout hanya hidup di peta in-memory —
                    // hilang saat proses mati. Satu percobaan
                    // ulang menutup kegagalan sesaat.
                    if (!editor.commit()) editor.commit()
                } catch (_: Exception) {
                }
            }
            return hasil
        }
    }

    // Pasangan atomik yang sama untuk gerbang PIN akses
    // (issue #1211): hitungan + pasangan lockout satu commit
    // di bawah kunci yang sama, bukan tiga transaksi lepas.
    fun registerAccessPinFailure(): Pair<Int, Long> {
        synchronized(prefsRmwLock) {
            val prev = try { sharedPreferences.getInt(KEY_ACCESS_PIN_FAIL_COUNT, 0) } catch (_: Exception) { 0 }
            val hasil = com.redeye.parentalmonitor.utils.RestorePinGate.registerFailure(prev, System.currentTimeMillis())
            try {
                val editor = sharedPreferences.edit().putInt(KEY_ACCESS_PIN_FAIL_COUNT, hasil.first)
                if (hasil.second > 0L) {
                    editor.putLong(KEY_ACCESS_PIN_LOCKOUT_UNTIL, hasil.second)
                        .putLong(KEY_ACCESS_PIN_LOCKOUT_ELAPSED_START, android.os.SystemClock.elapsedRealtime())
                }
                // Hasil commit dinilai (issue #2180).
                if (!editor.commit()) editor.commit()
            } catch (_: Exception) {
            }
            return hasil
        }
    }

    // Reset sukses atomik untuk kedua gerbang PIN (issue
    // #1221): pasangan jalur gagalnya sudah satu commit
    // terkunci sejak #1210/#1211 — reset yang masih
    // berkeping bisa menelan atau menghapus lockout yang
    // baru tercatat oleh commit jalur gagal yang berbalapan.
    fun resetRestorePinGate() {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putInt(KEY_RESTORE_PIN_FAIL_COUNT, 0)
                    .putString(KEY_RESTORE_PIN_LAST_KEY, "")
                    .putLong(KEY_RESTORE_PIN_LOCKOUT_UNTIL, 0L)
                    .putLong(KEY_RESTORE_PIN_LOCKOUT_ELAPSED_START, 0L)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    // Padanan reset atomik untuk gerbang KODE restore (issue
    // #1279): gerbang terakhir yang reset suksesnya masih berupa
    // setter polos di luar prefsRmwLock, tak saling mengecualikan
    // dengan registerRestoreCodeFailure yang terkunci.
    fun resetRestoreCodeGate() {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putInt(KEY_RESTORE_CODE_FAIL_COUNT, 0)
                    .putLong(KEY_RESTORE_CODE_LOCKOUT_UNTIL, 0L)
                    .putLong(KEY_RESTORE_CODE_LOCKOUT_ELAPSED_START, 0L)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    fun resetAccessPinGate() {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putInt(KEY_ACCESS_PIN_FAIL_COUNT, 0)
                    .putLong(KEY_ACCESS_PIN_LOCKOUT_UNTIL, 0L)
                    .putLong(KEY_ACCESS_PIN_LOCKOUT_ELAPSED_START, 0L)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    // Dan untuk gerbang kode restore (issue #1211): kenaikan
    // hitungan, reset saat memicu kunci, dan pasangan lockout
    // ditulis satu commit. Mengembalikan true bila kegagalan
    // ini memicu lockout.
    fun registerRestoreCodeFailure(maxFails: Int, lockMs: Long, nowMs: Long): Boolean {
        synchronized(prefsRmwLock) {
            val fails = (try { sharedPreferences.getInt(KEY_RESTORE_CODE_FAIL_COUNT, 0) } catch (_: Exception) { 0 }) + 1
            val terkunci = fails >= maxFails
            try {
                val editor = sharedPreferences.edit()
                if (terkunci) {
                    editor.putInt(KEY_RESTORE_CODE_FAIL_COUNT, 0)
                        .putLong(KEY_RESTORE_CODE_LOCKOUT_UNTIL, nowMs + lockMs)
                        .putLong(KEY_RESTORE_CODE_LOCKOUT_ELAPSED_START, android.os.SystemClock.elapsedRealtime())
                } else {
                    editor.putInt(KEY_RESTORE_CODE_FAIL_COUNT, fails)
                }
                // Hasil commit dinilai (issue #2180).
                if (!editor.commit()) editor.commit()
            } catch (_: Exception) {
            }
            return terkunci
        }
    }

    val accessPinLockoutUntil: Long
        get() = try { sharedPreferences.getLong(KEY_ACCESS_PIN_LOCKOUT_UNTIL, 0L) } catch (_: Exception) { 0L }

    val accessPinLockoutElapsedStart: Long
        get() = try { sharedPreferences.getLong(KEY_ACCESS_PIN_LOCKOUT_ELAPSED_START, 0L) } catch (_: Exception) { 0L }

    val restoreCodeLockoutUntil: Long
        get() = try { sharedPreferences.getLong(KEY_RESTORE_CODE_LOCKOUT_UNTIL, 0L) } catch (_: Exception) { 0L }

    val restoreCodeLockoutElapsedStart: Long
        get() = try { sharedPreferences.getLong(KEY_RESTORE_CODE_LOCKOUT_ELAPSED_START, 0L) } catch (_: Exception) { 0L }

    // Kunci anti-brute-force /login yang persisten (issue #1251):
    // pasangan jam ganda seperti gerbang kode restore (#698), agar
    // restart proses tak mereset kunci yang sedang berjalan.
    val loginGlobalLockoutUntil: Long
        get() = try { sharedPreferences.getLong(KEY_LOGIN_GLOBAL_LOCKOUT_UNTIL, 0L) } catch (_: Exception) { 0L }

    val loginGlobalLockoutElapsedStart: Long
        get() = try { sharedPreferences.getLong(KEY_LOGIN_GLOBAL_LOCKOUT_ELAPSED_START, 0L) } catch (_: Exception) { 0L }

    // Tulis pasangan kunci global /login dalam SATU commit
    // terkunci (issue #1299): dua setter terpisah bisa sobek
    // oleh mati proses di antaranya — cap dinding baru
    // berpasangan cap elapsed lama membuat penilai kunci
    // dua jam menilai kunci 15 menit sudah kedaluwarsa.
    // Pola yang sama dengan resetRestoreCodeGate.
    fun setLoginGlobalLockout(untilWall: Long, elapsedStart: Long) {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putLong(KEY_LOGIN_GLOBAL_LOCKOUT_UNTIL, untilWall)
                    .putLong(KEY_LOGIN_GLOBAL_LOCKOUT_ELAPSED_START, elapsedStart)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    // Kunci anti-brute-force pairing persisten (issue
    // #2246): pasangan jam ganda seperti kunci global
    // /login (#1251), agar restart proses tak mereset
    // kunci pairing 1 jam yang sedang berjalan.
    val pairGlobalLockoutUntil: Long
        get() = try { sharedPreferences.getLong(KEY_PAIR_GLOBAL_LOCKOUT_UNTIL, 0L) } catch (_: Exception) { 0L }

    val pairGlobalLockoutElapsedStart: Long
        get() = try { sharedPreferences.getLong(KEY_PAIR_GLOBAL_LOCKOUT_ELAPSED_START, 0L) } catch (_: Exception) { 0L }

    // Tulis pasangan kunci global pairing dalam SATU commit
    // terkunci (issue #2246, pola #1299): dua setter terpisah
    // bisa sobek oleh mati proses di antaranya.
    fun setPairGlobalLockout(untilWall: Long, elapsedStart: Long) {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putLong(KEY_PAIR_GLOBAL_LOCKOUT_UNTIL, untilWall)
                    .putLong(KEY_PAIR_GLOBAL_LOCKOUT_ELAPSED_START, elapsedStart)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    // Anggaran gagal pairing persisten (issue #2246):
    // "g=<global>,<capDinding>" seperti anggaran /login.
    var pairFailBudget: String
        get() = prefString(KEY_PAIR_FAIL_BUDGET, "")
        set(value) { try { sharedPreferences.edit().putString(KEY_PAIR_FAIL_BUDGET, value).commit() } catch (_: Exception) { } }

    // Anggaran gagal /login persisten (issue #1257):
    // "g=<global>" + entri "senderId,jumlah,capDinding" dipisah ';'.
    var loginFailBudget: String
        get() = prefString(KEY_LOGIN_FAIL_BUDGET, "")
        set(value) { try { sharedPreferences.edit().putString(KEY_LOGIN_FAIL_BUDGET, value).commit() } catch (_: Exception) { } }

    // Entri "senderId,untilWall,elapsedStart" dipisah ';'.
    var loginSenderLockouts: String
        get() = prefString(KEY_LOGIN_SENDER_LOCKOUTS, "")
        set(value) { try { sharedPreferences.edit().putString(KEY_LOGIN_SENDER_LOCKOUTS, value).commit() } catch (_: Exception) { } }

    // Gerbang penyimpanan terenkripsi (issue #2249):
    // rahasia plaintext yang WAJIB bisa dibaca lagi
    // (kode pairing, rahasia restore) tak boleh ditulis
    // selama mode volatile — samakan dengan
    // saveCredentials() yang menolak bila
    // !storageEncrypted. Dicoba dulu
    // upgradeToPersistent(); bila tetap volatile,
    // pemanggil gagal tertutup (""/false) dan
    // pemanggil yang sudah menanganinya (Setup,
    // MonitoringService) menampilkan kegagalan.
    // PIN akses tak perlu gerbang ini: setter-nya
    // menyimpan hash PBKDF2 sejak #2248, bukan
    // plaintext — hash di MemoryPrefs sama nilainya
    // dengan hash di store terenkripsi sesudah
    // upgrade, jadi tak ada paparan tambahan.
    // Dipanggil SEBELUM kunci per-rahasia (pola
    // saveCredentials): upgrade memegang upgradeLock
    // dan bisa tidur antar-percobaan.
    private fun requireEncryptedStorage(): Boolean {
        if (storageEncrypted) return true
        val upgraded = try { upgradeToPersistent() } catch (_: Exception) { false }
        return upgraded && storageEncrypted
    }

    // Baca-saja tanpa membuat (issue #2224): untuk
    // redaksi laporan crash — ensure* tak boleh dipanggil
    // dari jalur crash karena ia MEMBUAT rahasia baru
    // bila belum ada.
    fun peekRestoreCodeSecret(): String {
        return try { sharedPreferences.getString(KEY_RESTORE_SECRET, "") ?: "" } catch (_: Exception) { "" }
    }

    // Baca-saja tanpa membuat (issue #2252, pola #2224):
    // untuk redaksi laporan crash — kode pairing ikut
    // disamarkan; ensure* tak boleh dipanggil dari jalur
    // crash karena ia MEMBUAT kode baru bila belum ada.
    // Masa berlaku sengaja tak diperiksa: kode yang sudah
    // kedaluwarsa pun tetap sensitif di laporan (berlaku
    // 24 jam dan pernah sah dipakai pairing).
    fun peekOwnerPairCode(): String {
        return try {
            val cur = sharedPreferences.getString(KEY_OWNER_PAIR_CODE, "") ?: ""
            if (cur.length == 6 && cur.all { it in '0'..'9' }) cur else ""
        } catch (_: Exception) { "" }
    }

    fun ensureRestoreCodeSecret(): String {
        // Gerbang mode volatile (issue #2249): jangan
        // membuat rahasia baru selama penyimpanan belum
        // terenkripsi — pemanggil gagal tertutup ("").
        if (!requireEncryptedStorage()) return ""
        // Kunci khusus (issue #1179): sebelumnya meminjam
        // auditLock milik log audit — menyesatkan pembaca dan
        // berebut dengan penulisan log.
        synchronized(restoreSecretLock) {
            try {
                val cur = sharedPreferences.getString(KEY_RESTORE_SECRET, "") ?: ""
                if (cur.length == 64 && cur.all { it in '0'..'9' || it in 'a'..'f' }) return cur
                val fresh = com.redeye.parentalmonitor.utils.RestoreCode.generateSecret()
                val saved = try {
                    sharedPreferences.edit().putString(KEY_RESTORE_SECRET, fresh).commit()
                } catch (_: Exception) {
                    false
                }
                if (!saved) return ""
                return fresh
            } catch (_: Exception) {
                return ""
            }
        }
    }

    fun rotateRestoreCodeSecret(): Boolean {
        // Gerbang mode volatile (issue #2249): jangan
        // memutar rahasia selama penyimpanan belum
        // terenkripsi — pemanggil gagal tertutup (false)
        // dan sesi restore tidak dibuka (#1258).
        if (!requireEncryptedStorage()) return false
        // Putar rahasia kode restore (issue #1250): kode ketat
        // bersifat sekali pakai — begitu satu kode lolos verifikasi,
        // rahasia diganti sehingga kode yang sama (dan semua kode
        // dari rahasia lama) mati seketika, tak bisa membuka sesi
        // restore kedua selama jendela TOTP-nya masih hidup.
        synchronized(restoreSecretLock) {
            return try {
                val fresh = com.redeye.parentalmonitor.utils.RestoreCode.generateSecret()
                sharedPreferences.edit().putString(KEY_RESTORE_SECRET, fresh).commit()
            } catch (_: Exception) {
                false
            }
        }
    }

    val auditLog: String
        get() = prefString(KEY_AUDIT_LOG, "")

    fun clearAuditLog() {
        synchronized(auditLock) {
            // Cermin SELALU dinolkan (issue #2002,
            // mengoreksi premis #1990): kontrak cermin
            // adalah peta in-memory, dan commit()
            // menerapkan penghapusan ke peta in-memory
            // lebih dulu -- nilai false-nya hanya
            // melaporkan kegagalan tulis cakram, tanpa
            // rollback. Mempertahankan cermin lama pada
            // commit false membuat appendAudit berikutnya
            // menulis ulang seluruh log pra-bersih dari
            // cermin dan flush-nya memermanenkannya ke
            // cakram. Sisa yang tak terhapuskan dari sini:
            // bila tulis cakram memang gagal, salinan
            // cakram lama dapat bangkit sesudah proses
            // mati; keadaan in-memory tetap bersih.
            try {
                sharedPreferences.edit().remove(KEY_AUDIT_LOG).commit()
            } catch (_: Exception) {
            }
            auditMirror = null
        }
    }

    fun appendAudit(event: String, source: String) {
        synchronized(auditLock) {
            try {
                val safeEvent = event.replace('\t', ' ').replace('\n', ' ').take(80)
                val safeSource = source.replace('\t', ' ').replace('\n', ' ').take(40)
                val line = System.currentTimeMillis().toString() + "\t" + safeEvent + "\t" + safeSource
                val lines = auditMirror ?: run {
                    // Gagal muat bukan kosong (issue #2383):
                    // cermin kosong yang dicache membuat append
                    // berikut menimpa riwayat audit persisten.
                    // Batalkan append ini; muatan dicoba lagi
                    // pada append berikutnya.
                    val current = try { sharedPreferences.getString(KEY_AUDIT_LOG, "") ?: "" } catch (_: Exception) { return@synchronized }
                    // Pecah manual setara split('\n') (aturan gerbang:
                    // tanpa .split di baris baru).
                    val loaded = mutableListOf<String>()
                    var awal = 0
                    while (current.isNotEmpty()) {
                        val idx = current.indexOf('\n', awal)
                        if (idx < 0) {
                            loaded.add(current.substring(awal))
                            break
                        }
                        loaded.add(current.substring(awal, idx))
                        awal = idx + 1
                    }
                    auditMirror = loaded
                    loaded
                }
                lines.add(line)
                while (lines.size > 50) lines.removeAt(0)
                sharedPreferences.edit().putString(KEY_AUDIT_LOG, lines.joinToString("\n")).apply()
            } catch (_: Exception) {
            }
        }
    }

    val credentialError: String
        get() = prefString(KEY_CRED_ERROR, "")

    val credentialErrorAt: Long
        get() = prefLong(KEY_CRED_ERROR_AT, 0L)

    // Jangkar jam monoton pendamping credentialErrorAt (issue #733):
    // blokir auth tidak lagi bisa dibuka lebih awal dengan memundurkan
    // jam dinding. 0 berarti penanda warisan tanpa jangkar.
    val credentialErrorElapsed: Long
        get() = prefLong(KEY_CRED_ERROR_ELAPSED, 0L)

    // Lima penulis penanda blokir kredensial memakai
    // commit(), bukan apply() (issue #1370): penanda ini
    // keadaan keamanan — mati proses sebelum apply() ter-flush
    // menghapus blokir dari cakram dan restart mengulang kirim
    // dengan kredensial mati. Standar yang sama seperti
    // gerbang lockout dan saveCredentials di berkas ini.
    fun setCredentialError(code: String, at: Long) {
        try {
            synchronized(credentialLock) {
                val elapsed = if (at > 0L) android.os.SystemClock.elapsedRealtime() else 0L
                sharedPreferences.edit().putString(KEY_CRED_ERROR, code).putLong(KEY_CRED_ERROR_AT, at).putLong(KEY_CRED_ERROR_ELAPSED, elapsed).commit()
            }
        } catch (_: Exception) {
        }
    }

    // Hapus penanda error hanya bila isinya masih persis yang
    // dibaca pemanggil (issue #1052): sweepAuthBlock menilai
    // penanda lama basi, tetapi tanpa penjaga ini penanda
    // 401/403 SEGAR yang ditulis jalur kirim di antaranya ikut
    // terhapus dan blokir kredensial runtuh.
    fun clearCredentialErrorIfMatches(code: String, at: Long, elapsed: Long): Boolean {
        return try {
            synchronized(credentialLock) {
                if (credentialError != code || credentialErrorAt != at || credentialErrorElapsed != elapsed) return@synchronized false
                // Hasil commit dinilai (issue #2337,
                // doktrin #2180).
                sharedPreferences.edit().putString(KEY_CRED_ERROR, "").putLong(KEY_CRED_ERROR_AT, 0L).putLong(KEY_CRED_ERROR_ELAPSED, 0L).commit()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setCredentialErrorIfCredentialsMatch(token: String, chat: String, code: String, at: Long): Boolean {
        return synchronized(credentialLock) {
            if (botToken != token || chatId != chat) return@synchronized false
            if (credentialError == code && credentialErrorAt == at) return@synchronized true
            try {
                val elapsed = if (at > 0L) android.os.SystemClock.elapsedRealtime() else 0L
                // Hasil commit dinilai (issue #2337).
                sharedPreferences.edit().putString(KEY_CRED_ERROR, code).putLong(KEY_CRED_ERROR_AT, at).putLong(KEY_CRED_ERROR_ELAPSED, elapsed).commit()
            } catch (_: Exception) {
                false
            }
        }
    }

    var commandsTokenHash: String
        get() = prefString(KEY_COMMANDS_TOKEN_HASH, "")
        set(value) = sharedPreferences.edit().putString(KEY_COMMANDS_TOKEN_HASH, value).apply()

    val ringPrevVolume: Int
        get() = prefInt(KEY_RING_PREV_VOL, -1)

    val ringSavedAt: Long
        get() = prefLong(KEY_RING_SAVED_AT, 0L)

    val lastAliveAt: Long
        get() = prefLong(KEY_LAST_ALIVE_AT, 0L)

    val lastAliveElapsed: Long
        get() = prefLong(KEY_LAST_ALIVE_ELAPSED, 0L)

    fun setLastAliveMarker(wallAt: Long, elapsedAt: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_LAST_ALIVE_AT, wallAt)
                .putLong(KEY_LAST_ALIVE_ELAPSED, elapsedAt)
                .apply()
        } catch (_: Exception) {
        }
    }

    val livenessKills: Int
        get() = prefInt(KEY_LIVENESS_KILLS, 0)

    val livenessKillsUnreported: Int
        get() = prefInt(KEY_LIVENESS_KILLS_UNREPORTED, 0)

    val livenessReportAt: Long
        get() = prefLong(KEY_LIVENESS_REPORT_AT, 0L)

    // Dua fungsi penghitung liveness di bawah satu kunci
    // (issue #924): baca-ubah-tulis tanpa kunci berhadapan
    // dengan penolan penghitung di markLivenessReported bisa
    // membuat laporan kill dobel atau hilang.
    // Keduanya commit, bukan apply (issue #1981):
    // penghitung ini ada justru untuk dibaca sesudah
    // kematian proses -- flush yang hilang membuat
    // kenaikan tak tercatat atau tanda terlapor bangkit.
    fun incrementLivenessKills(): Int {
        synchronized(prefsRmwLock) {
            val unreported = prefInt(KEY_LIVENESS_KILLS_UNREPORTED, 0) + 1
            try {
                sharedPreferences.edit()
                    .putInt(KEY_LIVENESS_KILLS, prefInt(KEY_LIVENESS_KILLS, 0) + 1)
                    .putInt(KEY_LIVENESS_KILLS_UNREPORTED, unreported)
                    .commit()
            } catch (_: Exception) {
            }
            return unreported
        }
    }

    fun markLivenessReported(reportAt: Long) {
        synchronized(prefsRmwLock) {
            try {
                sharedPreferences.edit()
                    .putLong(KEY_LIVENESS_REPORT_AT, reportAt)
                    .putInt(KEY_LIVENESS_KILLS_UNREPORTED, 0)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    var heartbeatHours: Int
        get() = prefInt(KEY_HEARTBEAT_HOURS, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_HEARTBEAT_HOURS, value).apply()

    val heartbeatAt: Long
        get() = prefLong(KEY_HEARTBEAT_AT, 0L)

    // Pasangan monoton cap heartbeat (issue #1105): jangkar
    // dinding saja membuat lompatan jam maju memicu heartbeat
    // prematur + cap palsu, dan koreksinya memperpanjang
    // senyap. Pola pasangan yang sama dengan patroli (#923).
    val heartbeatElapsed: Long
        get() = prefLong(KEY_HEARTBEAT_ELAPSED, 0L)

    fun setHeartbeatAt(at: Long, elapsed: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_HEARTBEAT_AT, at)
                .putLong(KEY_HEARTBEAT_ELAPSED, elapsed)
                .apply()
        } catch (_: Exception) {
        }
    }

    val liveTestPending: Boolean
        get() = prefBoolean(KEY_LIVE_TEST_PENDING, false)

    val liveTestStartedElapsed: Long
        get() = prefLong(KEY_LIVE_TEST_STARTED_ELAPSED, 0L)

    // commit (issue #1980): label pemicu adalah bagian
    // keadaan uji anti-mati yang dibaca vonis sesudah
    // bangkit -- pasangan begin/clear-nya sudah commit
    // oleh #1970, label ini tertinggal.
    var liveTestByAlarm: Boolean
        get() = prefBoolean(KEY_LIVE_TEST_BY_ALARM, false)
        set(value) {
            sharedPreferences.edit().putBoolean(KEY_LIVE_TEST_BY_ALARM, value).commit()
        }

    // Pasangan dinding cap mulai uji (issue #1020): deteksi
    // reboot tak lagi hanya dari elapsed — uji yang dimulai
    // pada uptime kecil lalu reboot lolos sebagai "durasi
    // singkat yang sah" dan laporannya palsu.
    val liveTestStartedWall: Long
        get() = prefLong(KEY_LIVE_TEST_STARTED_WALL, 0L)

    // Penghitung boot persisten saat uji dimulai (issue
    // #1034): bukti reboot yang kebal jam — penghitung di
    // boot_meta bertambah sekali per boot oleh BootReceiver.
    // 0 = tak diketahui (uji warisan) → vonis memakai jam.
    val liveTestBootCount: Long
        get() = prefLong(KEY_LIVE_TEST_BOOT_COUNT, 0L)

    // Kedua penulis keadaan uji memakai commit (issue
    // #1970): satu-satunya tujuan keadaan ini adalah
    // selamat dari kematian proses untuk dibaca sesudah
    // bangkit; apply yang hilang oleh kematian yang justru
    // sedang diuji membuat uji berjalan senyap tanpa vonis.
    fun beginLiveTest(startedElapsed: Long, startedWall: Long, bootCount: Long = 0L) {
        try {
            sharedPreferences.edit()
                .putBoolean(KEY_LIVE_TEST_PENDING, true)
                .putLong(KEY_LIVE_TEST_STARTED_ELAPSED, startedElapsed)
                .putLong(KEY_LIVE_TEST_STARTED_WALL, startedWall)
                .putLong(KEY_LIVE_TEST_BOOT_COUNT, bootCount)
                .putBoolean(KEY_LIVE_TEST_BY_ALARM, false)
                .commit()
        } catch (_: Exception) {
        }
    }

    fun clearLiveTest() {
        try {
            sharedPreferences.edit()
                .putBoolean(KEY_LIVE_TEST_PENDING, false)
                .putLong(KEY_LIVE_TEST_STARTED_ELAPSED, 0L)
                .putLong(KEY_LIVE_TEST_STARTED_WALL, 0L)
                .putLong(KEY_LIVE_TEST_BOOT_COUNT, 0L)
                .putBoolean(KEY_LIVE_TEST_BY_ALARM, false)
                .commit()
        } catch (_: Exception) {
        }
    }

    var liveTestLastSec: Int
        get() = prefInt(KEY_LIVE_TEST_LAST_SEC, -1)
        set(value) = sharedPreferences.edit().putInt(KEY_LIVE_TEST_LAST_SEC, value).apply()

    val lastSendOkElapsed: Long
        get() = prefLong(KEY_LAST_SEND_OK_ELAPSED, 0L)

    // Pasangan dinding penanda kirim (issue #1021): usia
    // bisu tak lagi dihitung dari elapsed lintas boot.
    val lastSendOkWall: Long
        get() = prefLong(KEY_LAST_SEND_OK_WALL, 0L)

    fun setLastSendOkMarker(elapsedAt: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_LAST_SEND_OK_ELAPSED, elapsedAt)
                .putLong(KEY_LAST_SEND_OK_WALL, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
    }

    var silentHealAt: Long
        get() = prefLong(KEY_SILENT_HEAL_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_SILENT_HEAL_AT, value).apply()

    var silentHealStage: Int
        get() = prefInt(KEY_SILENT_HEAL_STAGE, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_SILENT_HEAL_STAGE, value).apply()

    var silentHeals: Int
        get() = prefInt(KEY_SILENT_HEALS, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_SILENT_HEALS, value).apply()

    var vehicleAlertEnabled: Boolean
        get() = prefBoolean(KEY_VEHICLE_ALERT_ENABLED, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_VEHICLE_ALERT_ENABLED, value).apply()

    var lastVehicleAlertAt: Long
        get() = prefLong(KEY_LAST_VEHICLE_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_VEHICLE_ALERT_AT, value).apply()

    var dataSaverEnabled: Boolean
        get() = prefBoolean(KEY_DATA_SAVER_ENABLED, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_DATA_SAVER_ENABLED, value).apply()

    var dataSaverNoticeAt: Long
        get() = prefLong(KEY_DATA_SAVER_NOTICE_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_DATA_SAVER_NOTICE_AT, value).apply()

    fun setRingStateSync(prev: Int, at: Long): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putInt(KEY_RING_PREV_VOL, prev).putLong(KEY_RING_SAVED_AT, at))
        } catch (_: Exception) {
            false
        }
    }

    fun clearRingStateSync(): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putInt(KEY_RING_PREV_VOL, -1).putLong(KEY_RING_SAVED_AT, 0L))
        } catch (_: Exception) {
            false
        }
    }

    // Penulis pasangan prompt dalam SATU edit (issue #923, pola
    // #890): cmd+cap yang ditulis dua apply() terpisah bisa
    // tercampur oleh kematian proses di antaranya (cmd baru
    // dengan cap lama/nol).
    fun setPendingPrompt(command: String, at: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_PENDING_PROMPT_CMD, command)
                .putLong(KEY_PENDING_PROMPT_AT, at)
                .apply()
        } catch (_: Exception) {
        }
    }

    var pendingPromptCmd: String
        get() = prefString(KEY_PENDING_PROMPT_CMD, "")
        set(value) = sharedPreferences.edit().putString(KEY_PENDING_PROMPT_CMD, value).apply()

    val pendingPromptAt: Long
        get() = prefLong(KEY_PENDING_PROMPT_AT, 0L)

    // Tahap konfirmasi buang antrean (issue #1531):
    // /clearqueue dua tahap terikat pemilik seperti /sms.
    // Restore terkonfirmasi yang bertahan lintas proses
    // (issue #1534): JSON data cadangan tervalidasi +
    // tenggat dindingnya, agar jendela batal 60 detik
    // tidak gugur senyap saat proses mati di tengahnya.
    // Epoch restore yang PERSISTEN (issue #1547): epoch
    // murni memori mulai dari 0 tiap proses sehingga
    // salinan di catatan restore tertahan selalu cocok
    // sesudah restart — logout yang mematikan restore
    // bisa hidup lagi. Kini disimpan dan hanya naik.
    // Ketiga setter keadaan restore di bawah memakai
    // commit(), BUKAN apply() (issue #1687): ini keadaan
    // keamanan (standar berkas ini sendiri sejak #1370) —
    // kematian proses di jendela flush apply() bisa
    // menggugurkan restore yang sudah terkonfirmasi
    // (#1534) atau menghidupkan lagi restore yang sudah
    // dibatalkan pemilik lewat /restore batal.
    var restoreEpochPersisted: Long
        get() = prefLong(KEY_RESTORE_EPOCH, 0L)
        set(value) { sharedPreferences.edit().putLong(KEY_RESTORE_EPOCH, value).commit() }

    // Gerbang volatile (issue #2304, pola #2291):
    // setter ini menulis kunci yang sama dengan
    // saveRestoreConfirmed() — tanpa gerbang, pemanggil
    // masa depan bisa menyimpan JSON kredensial lengkap
    // selama mode volatile lewat properti ini. Sengaja
    // HANYA memeriksa flag, tanpa memanggil
    // requireEncryptedStorage(), alasan yang sama
    // dengan #2291 (bisa tidur sambil memegang
    // restoreLock). Hanya tulisan tak-kosong yang
    // digerbang: pengosongan ("") adalah pembersihan
    // catatan dan harus selalu lolos — kalau tidak,
    // catatan basi tak bisa dihapus selama volatile.
    // Kedelapan situs pemanggil kini hanya menulis "".
    var restoreConfirmedJson: String
        get() = prefString(KEY_RESTORE_CONFIRMED_JSON, "")
        set(value) {
            if (!com.redeye.parentalmonitor.utils.RestoreRules.canWriteRecord(value, storageEncrypted)) return
            sharedPreferences.edit().putString(KEY_RESTORE_CONFIRMED_JSON, value).commit()
        }

    var restoreConfirmedDeadline: Long
        get() = prefLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
        set(value) { sharedPreferences.edit().putLong(KEY_RESTORE_CONFIRMED_DEADLINE, value).commit() }

    // Pasangan catatan restore ditulis SATU commit
    // (issue #1722): dua setter terpisah menyisakan
    // jendela mati-proses berisi JSON baru + tenggat
    // basi (0) yang pemeriksa startup baca sebagai
    // jatuh tempo seketika, menghapus jendela batal
    // 60 detik. Hasil commit dikembalikan agar
    // pemanggil bisa membedakan tersimpan/gagal.
    // Gerbang volatile (issue #2291, defensif):
    // JSON ini kredensial lengkap — jangan tulis
    // selama penyimpanan belum terenkripsi. Sengaja
    // HANYA memeriksa flag, tanpa memanggil
    // requireEncryptedStorage(): pemanggil tunggal
    // di MonitoringService sudah melewati gerbang
    // upgrade lewat verifikasi kode restore, dan
    // upgradeToPersistent() bisa tidur antar-percobaan
    // — memanggilnya di sini berarti tidur sambil
    // memegang restoreLock. Kegagalan di sini
    // ditangani jalur #1727 di pemanggil (restore
    // lanjut di memori + pemilik diperingatkan).
    fun saveRestoreConfirmed(json: String, deadline: Long): Boolean {
        if (!com.redeye.parentalmonitor.utils.CredentialGates.bolehSimpanRestoreConfirmed(storageEncrypted)) return false
        return try {
            sharedPreferences.edit()
                .putString(KEY_RESTORE_CONFIRMED_JSON, json)
                .putLong(KEY_RESTORE_CONFIRMED_DEADLINE, deadline)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    // Tahap konfirmasi bersihkan media (issue #1542).
    val pendingCleanupSpec: String
        get() = prefString(KEY_PENDING_CLEANUP_SPEC, "")

    val pendingCleanupAt: Long
        get() = prefLong(KEY_PENDING_CLEANUP_AT, 0L)

    val pendingCleanupOwner: String
        get() = prefString(KEY_PENDING_CLEANUP_OWNER, "")

    // ID pesan penahap (issue #1601): kiriman ulang
    // update yang sama tidak boleh terbaca konfirmasi.
    val pendingCleanupMsgId: Long
        get() = prefLong(KEY_PENDING_CLEANUP_MSG, 0L)

    val pendingClearQueueAt: Long
        get() = prefLong(KEY_PENDING_CLEAR_AT, 0L)

    val pendingClearQueueOwner: String
        get() = prefString(KEY_PENDING_CLEAR_OWNER, "")

    // ID pesan penahap (issue #1601).
    val pendingClearQueueMsgId: Long
        get() = prefLong(KEY_PENDING_CLEAR_MSG, 0L)

    // Penulisan tahap konfirmasi SATU commit
    // (issue #1744), pola writeSmsPendingSync:
    // penulisan per-field dengan apply() terpisah
    // bisa mempersist awalan saja bila proses mati
    // di tengah penahapan — ID pesan yang ditulis
    // terakhir hilang dan ikatan #1601 yang
    // bergantung padanya gugur, sehingga kiriman
    // ulang update tahap-1 terbaca konfirmasi.
    fun savePendingCleanup(spec: String, at: Long, owner: String, msgId: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_PENDING_CLEANUP_SPEC, spec)
                .putLong(KEY_PENDING_CLEANUP_AT, at)
                .putString(KEY_PENDING_CLEANUP_OWNER, owner)
                .putLong(KEY_PENDING_CLEANUP_MSG, msgId)
                .commit()
        } catch (_: Exception) {
        }
    }

    fun clearPendingCleanup() {
        try {
            sharedPreferences.edit()
                .remove(KEY_PENDING_CLEANUP_SPEC)
                .remove(KEY_PENDING_CLEANUP_AT)
                .remove(KEY_PENDING_CLEANUP_OWNER)
                .remove(KEY_PENDING_CLEANUP_MSG)
                .commit()
        } catch (_: Exception) {
        }
    }

    fun savePendingClearQueue(at: Long, owner: String, msgId: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_PENDING_CLEAR_AT, at)
                .putString(KEY_PENDING_CLEAR_OWNER, owner)
                .putLong(KEY_PENDING_CLEAR_MSG, msgId)
                .commit()
        } catch (_: Exception) {
        }
    }

    fun clearPendingClearQueue() {
        try {
            sharedPreferences.edit()
                .remove(KEY_PENDING_CLEAR_AT)
                .remove(KEY_PENDING_CLEAR_OWNER)
                .remove(KEY_PENDING_CLEAR_MSG)
                .commit()
        } catch (_: Exception) {
        }
    }

    // Baca-saja (issue #2183): setter per-medan dulu ada
    // tanpa satu pun penulis — penulisan SMS tertunda
    // WAJIB lewat writeSmsPendingSync yang atomik
    // (#1744); setter lepas membiarkan pasangan
    // nomor-baru/isi-lama terpersist bila proses mati di
    // tengah urutan.
    val pendingSmsNumber: String
        get() = prefString(KEY_PENDING_SMS_NUMBER, "")

    val pendingSmsText: String
        get() = prefString(KEY_PENDING_SMS_TEXT, "")

    val pendingSmsAt: Long
        get() = prefLong(KEY_PENDING_SMS_AT, 0L)

    var lastSmsSendAt: Long
        get() = prefLong(KEY_LAST_SMS_SEND_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_SMS_SEND_AT, value).apply()

    val pendingSmsOwner: String
        get() = prefString(KEY_PENDING_SMS_OWNER, "")

    val ownerUserId: Long
        get() = prefLong(KEY_OWNER_ID, 0L)

    var accessPin: String
        get() = prefString(KEY_ACCESS_PIN, "")
        // Audit 2294: setter mengembalikan Unit, jadi
        // pemanggil tak bisa membedakan PIN tersimpan
        // atau gagal — tulis lewat setAccessPinSync
        // yang mengembalikan hasil commit.
        set(value) { setAccessPinSync(value) }

    fun setAccessPinSync(value: String): Boolean {
        return synchronized(credentialLock) {
            // PIN disimpan sebagai hash (issue #2248):
            // forStorage meng-hash plaintext dan meneruskan
            // hash yang sudah jadi; hash yang gagal ("") tak
            // boleh mengosongkan PIN lama.
            val toStore = com.redeye.parentalmonitor.utils.AccessPin.forStorage(value)
            if (value.isNotEmpty() && toStore.isEmpty()) return@synchronized false
            // Audit 2265: PIN berubah dideteksi lewat
            // verify, bukan banding string — plaintext
            // tak pernah sama dengan hash tersimpan, jadi
            // simpan ulang PIN yang sama sebelumnya selalu
            // menaikkan generasi dan menghapus kode pairing.
            val pinChanged = com.redeye.parentalmonitor.utils.AccessPin.isChanged(accessPin, value)
            // commit(), bukan apply() (issue #2150):
            // PIN akses adalah keadaan keamanan (doktrin
            // #1370) — apply() yang belum ter-flush saat
            // proses mati membuat PIN lama bangkit dari
            // cakram, sama seperti penulis kredensial lain
            // yang semuanya commit(). Hasil commit
            // diperiksa (audit 2265): commit yang gagal
            // membiarkan PIN lama bangkit sesudah restart,
            // jadi gagal dicoba sekali lagi lalu dicatat.
            val committed = commitWithRetry { editor ->
                editor.putString(KEY_ACCESS_PIN, toStore)
                if (pinChanged) bumpCredentialGeneration(editor)
                editor
            }
            if (!committed) android.util.Log.w("PreferencesManager", "accessPin: commit gagal — PIN lama bisa bangkit sesudah restart")
            committed
        }
    }

    fun setOwnerIdSync(id: Long): Boolean {
        return try {
            synchronized(credentialLock) {
                val editor = sharedPreferences.edit().putLong(KEY_OWNER_ID, id)
                if (id != ownerUserId) bumpCredentialGeneration(editor)
                editor.commit()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun adoptOwnerChatSync(ownerId: Long, newChatId: String): Boolean {
        if (ownerId == 0L || newChatId.isEmpty()) return false
        return try {
            synchronized(credentialLock) {
                // Audit 2255: adopsi chat owner membatalkan
                // catatan restore tertahan — restore yang
                // sudah dikonfirmasi membawa chat lama, dan
                // bila diterapkan sesudah migrasi ia menimpa
                // chat hasil migrasi dengan chat yang sudah
                // mati. Pola yang sama seperti simpan
                // kredensial (issue #1600).
                val editor = sharedPreferences.edit()
                    .putLong(KEY_OWNER_ID, ownerId)
                    .putString(KEY_CHAT_ID, newChatId)
                    .putString(KEY_OWNER_PAIR_CODE, "")
                    .putString(KEY_COMMANDS_TOKEN_HASH, "")
                    .putString(KEY_CRED_ERROR, "")
                    .putLong(KEY_CRED_ERROR_AT, 0L)
                    .putLong(KEY_CRED_ERROR_ELAPSED, 0L)
                    .putString(KEY_RESTORE_CONFIRMED_JSON, "")
                    .putLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
                if (ownerId != ownerUserId || newChatId != chatId) bumpCredentialGeneration(editor)
                // Commit yang membersihkan kode pasangan wajib
                // terserialkan dengan ensureOwnerPairCode
                // (issue #1951): kunci pasangan diambil di dalam
                // kunci kredensial di semua situs, tak pernah
                // sebaliknya, jadi tak ada jalan buntu.
                synchronized(pairCodeLock) { editor.commit() }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clearOwnerSync(): Boolean {
        return try {
            synchronized(credentialLock) {
                val editor = sharedPreferences.edit()
                    .putLong(KEY_OWNER_ID, 0L)
                    .putString(KEY_OWNER_PAIR_CODE, "")
                    .putLong(KEY_OWNER_PAIR_AT, 0L)
                    .putString(KEY_COMMANDS_TOKEN_HASH, "")
                    // Audit 2266: logout ikut membersihkan
                    // residu kredensial dalam commit yang sama
                    // (catatan restore terkonfirmasi, error
                    // kredensial, rahasia restore, last
                    // update id) — sebelumnya hanya dibersihkan
                    // di jalur pemanggil atau tidak sama sekali.
                    // Pembersihan restore-terkonfirmasi di
                    // MonitoringService sesudahnya kini no-op.
                    .putString(KEY_RESTORE_CONFIRMED_JSON, "")
                    .putLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
                    .putString(KEY_CRED_ERROR, "")
                    .putLong(KEY_CRED_ERROR_AT, 0L)
                    .putLong(KEY_CRED_ERROR_ELAPSED, 0L)
                    .remove(KEY_RESTORE_SECRET)
                    .putLong(KEY_LAST_UPDATE_ID, 0L)
                if (ownerUserId != 0L) bumpCredentialGeneration(editor)
                synchronized(pairCodeLock) { editor.commit() }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setOwnerPairCode(value: String) {
        synchronized(pairCodeLock) {
            // commit, bukan apply (issue #1969): pemanggil
            // tunggalnya pembersihan kode saat hapus data.
            // apply yang belum ter-flush saat proses mati
            // membangkitkan kode yang sudah dibatalkan --
            // dan AT-nya sudah 0 ter-commit gelombang 1,
            // keadaan yang oleh pembaca dianggap sah.
            sharedPreferences.edit().putString(KEY_OWNER_PAIR_CODE, value).commit()
        }
    }

    fun ensureOwnerPairCode(): String {
        // Gerbang mode volatile (issue #2249): jangan
        // membuat kode pairing baru selama penyimpanan
        // belum terenkripsi — pemanggil gagal tertutup ("").
        if (!requireEncryptedStorage()) return ""
        synchronized(pairCodeLock) {
            try {
                val cur = try { sharedPreferences.getString(KEY_OWNER_PAIR_CODE, "") ?: "" } catch (_: Exception) { "" }
                if (cur.length == 6 && cur.all { it in '0'..'9' }) {
                    val at = try { sharedPreferences.getLong(KEY_OWNER_PAIR_AT, 0L) } catch (_: Exception) { 0L }
                    if (at == 0L) {
                        try { sharedPreferences.edit().putLong(KEY_OWNER_PAIR_AT, System.currentTimeMillis()).apply() } catch (_: Exception) { }
                        return cur
                    }
                    val nowPairCode = System.currentTimeMillis()
                    if (at <= nowPairCode && nowPairCode - at < 24 * 60 * 60_000L) return cur
                }
                val code = (100000 + secureRandom.nextInt(900000)).toString()
                val saved = try {
                    sharedPreferences.edit().putString(KEY_OWNER_PAIR_CODE, code).putLong(KEY_OWNER_PAIR_AT, System.currentTimeMillis()).commit()
                } catch (_: Exception) {
                    false
                }
                if (!saved) return ""
                return try { sharedPreferences.getString(KEY_OWNER_PAIR_CODE, "") ?: "" } catch (_: Exception) { "" }
            } catch (_: Exception) {
                return ""
            }
        }
    }

    fun currentOwnerPairCode(): String {
        synchronized(pairCodeLock) {
            val cur = try { sharedPreferences.getString(KEY_OWNER_PAIR_CODE, "") ?: "" } catch (_: Exception) { return "" }
            if (cur.length != 6 || !cur.all { it in '0'..'9' }) return ""
            val at = try { sharedPreferences.getLong(KEY_OWNER_PAIR_AT, 0L) } catch (_: Exception) { 0L }
            if (at == 0L) {
                // Kode warisan tanpa cap waktu (issue #2151):
                // cap sekarang agar masa berlaku 24 jamnya
                // mulai terbaca pertama kali — tanpa cap ini
                // kode diterima selamanya.
                try { sharedPreferences.edit().putLong(KEY_OWNER_PAIR_AT, System.currentTimeMillis()).commit() } catch (_: Exception) { }
                return cur
            }
            val now = System.currentTimeMillis()
            return if (at <= now && now - at < 24 * 60 * 60_000L) cur else ""
        }
    }

    fun clearOwnerPairCodeSync(): Boolean {
        synchronized(pairCodeLock) {
            return try {
                sharedPreferences.edit()
                    .putString(KEY_OWNER_PAIR_CODE, "")
                    .putLong(KEY_OWNER_PAIR_AT, 0L)
                    .commit()
            } catch (_: Exception) {
                false
            }
        }
    }

    var pendingMsgDrops: Int
        get() = prefInt(KEY_PENDING_MSG_DROPS, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_PENDING_MSG_DROPS, value).apply()

    fun setPendingMsgDropsSync(value: Int): Boolean {
        return try {
            sharedPreferences.edit().putInt(KEY_PENDING_MSG_DROPS, value).commit()
        } catch (_: Exception) {
            false
        }
    }

    // Pasangan pendingMsgDrops untuk kehilangan karena
    // antrean lokal menolak (issue #1633) — sebabnya
    // berbeda dari penolakan Telegram dan laporannya
    // tak boleh tercampur.
    val pendingQueueDrops: Int
        get() = prefInt(KEY_PENDING_QUEUE_DROPS, 0)

    // Wipe Setup menolkan penghitung ini + batch
    // pemberitahuannya (issue #2008): saudaranya
    // pendingMsgDrops sudah lebih dulu dinolkan, dan
    // sisa hitungan era lama membuat start pertama era
    // baru mengirim pemberitahuan kehilangan warisan.
    fun setPendingQueueDropsSync(value: Int): Boolean {
        return try {
            sharedPreferences.edit().putInt(KEY_PENDING_QUEUE_DROPS, value).commit()
        } catch (_: Exception) {
            false
        }
    }

    val pendingNotifDrops: Int
        get() = prefInt(KEY_PENDING_NOTIF_DROPS, 0)

    fun setPendingNotifDropsSync(value: Int): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putInt(KEY_PENDING_NOTIF_DROPS, value))
        } catch (_: Exception) {
            false
        }
    }

    val dropNoticeBatch: String
        get() = prefString(KEY_DROP_NOTICE_BATCH, "")

    fun setDropNoticeBatchSync(batch: String): Boolean {
        return try {
            commitGuarded(sharedPreferences.edit().putString(KEY_DROP_NOTICE_BATCH, batch))
        } catch (_: Exception) {
            false
        }
    }

    val pendingNotifDropsSince: Long
        get() = prefLong(KEY_PENDING_NOTIF_DROPS_SINCE, 0L)

    fun setPendingNotifDropsSync(value: Int, since: Long): Boolean {
        return try {
            commitGuarded(
                sharedPreferences.edit()
                    .putInt(KEY_PENDING_NOTIF_DROPS, value)
                    .putLong(KEY_PENDING_NOTIF_DROPS_SINCE, since)
            )
        } catch (_: Exception) {
            false
        }
    }

    fun setDropNoticeStateSync(value: Int, batch: String, since: Long): Boolean {
        return try {
            commitGuarded(
                sharedPreferences.edit()
                    .putInt(KEY_PENDING_NOTIF_DROPS, value)
                    .putString(KEY_DROP_NOTICE_BATCH, batch)
                    .putLong(KEY_PENDING_NOTIF_DROPS_SINCE, since)
            )
        } catch (_: Exception) {
            false
        }
    }

    // Pengurai daftar CSV bersama (issue #986): badan dua
    // getter daftar penanda dulu salinan persis selain kunci.
    private fun prefStringList(key: String): List<String> {
        val raw = prefString(key, "")
        if (raw.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        while (start <= raw.length) {
            val sep = raw.indexOf(',', start)
            val part = if (sep >= 0) raw.substring(start, sep) else raw.substring(start)
            val v = part.trim()
            if (v.isNotEmpty()) out.add(v)
            if (sep < 0) break
            start = sep + 1
        }
        return out
    }

    val forwardedNotifIds: List<String>
        get() = prefStringList(KEY_FORWARDED_NOTIF_IDS)

    val notifGroupForwarded: List<String>
        get() = prefStringList(KEY_NOTIF_GROUP_FORWARDED)

    // Generasi potret penanda terakhir yang tertulis
    // (issue #1983): potret yang lebih tua ditolak --
    // isinya sudah terkandung di tulisan yang lebih
    // baru -- jadi tak ada jalur persist yang bisa
    // menghidupkan lagi tanda yang sudah tergantikan.
    private var generasiPenandaTertulis = -1L

    // Pembersihan penanda untuk wipe (issue #1992):
    // kedua kunci dibuang dalam satu commit dan
    // penjaga generasi NAIK ke lantai generasi yang
    // diteruskan pemanggil di kunci yang sama (issue
    // #1999, BUKAN dinolkan): potret pra-wipe yang
    // terlanjur terbang tertolak sebagai basi,
    // sedangkan potret sah berikutnya (generasi >=
    // lantai) tetap diterima.
    fun clearForwardedMarkersSync(generasiLantai: Long): Boolean {
        synchronized(prefsRmwLock) {
            val ok = try {
                sharedPreferences.edit()
                    .remove(KEY_NOTIF_GROUP_FORWARDED)
                    .remove(KEY_FORWARDED_NOTIF_IDS)
                    .commit()
            } catch (_: Exception) {
                false
            }
            // Penjaga NAIK ke lantai generasi pasca-bersih,
            // BUKAN dinolkan (issue #1999): potret basi
            // yang terlanjur terbang sebelum wipe membawa
            // generasi di bawah lantai ini dan tertolak;
            // menolkan penjaga justru menerimanya lagi,
            // dan kematian proses di jendela sebelum job
            // menimpa dengan potret kosong membuatnya
            // menetap.
            if (ok && generasiLantai > generasiPenandaTertulis) {
                generasiPenandaTertulis = generasiLantai
            }
            return ok
        }
    }

    fun clearRestoreAnchorSync(): Boolean {
        // Jangkar kepercayaan restore ikut dihapus saat
        // wipe (issue #2003, pola #1600): gelombang lama
        // menghapus catatan restore terkonfirmasi tetapi
        // membiarkan rahasia akar HMAC dan flag mode
        // ketatnya, jadi rantai kepercayaan era lama
        // diam-diam mengikat era baru. Rahasia dibuat
        // ulang malas pada pemakaian berikutnya. Kunci
        // anti-brute-force (lockout/epoch) SENGAJA tidak
        // disentuh -- menolkannya melemahkan keamanan.
        synchronized(restoreSecretLock) {
            return try {
                sharedPreferences.edit()
                    .remove(KEY_RESTORE_SECRET)
                    .remove(KEY_RESTORE_STRICT)
                    .commit()
            } catch (_: Exception) {
                false
            }
        }
    }

    fun clearBotUsernameSync(): Boolean {
        // Username bot ikut dihapus saat wipe (issue
        // #2004): nilainya menggerbangi perutean
        // perintah grup dan gerbang belajar getMe hanya
        // berjalan bila kosong. Username basi yang
        // bertahan membuat perintah untuk bot BARU
        // diabaikan sebagai "untuk bot lain" dan gerbang
        // belajar tak pernah terisi ulang. Lewat commit,
        // bukan setter apply(), agar kematian proses
        // sesudah wipe tak menghidupkannya lagi.
        return try {
            sharedPreferences.edit().remove(KEY_BOT_USERNAME).commit()
        } catch (_: Exception) {
            false
        }
    }

    fun clearLastLocationSync(): Boolean {
        // Titik lokasi terakhir ikut dihapus saat wipe
        // (issue #2005): wipe yang sama sudah menghapus
        // trail 24 jam dan koordinat rumah/sekolah, jadi
        // membiarkan satu titik presisi terakhir bertahan
        // itu inkonsisten -- titik itu dibaca jalur jejak
        // terakhir (ShutdownReceiver dan lastSentLatLon)
        // dan bisa memancar di era baru.
        return try {
            sharedPreferences.edit()
                .remove(KEY_LAST_LOC_LAT)
                .remove(KEY_LAST_LOC_LON)
                .remove(KEY_LAST_LOC_AT)
                .remove(KEY_LAST_LOC_ACC)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    fun clearActivityHistorySync(): Boolean {
        // Keluarga riwayat aktivitas ikut dihapus saat
        // wipe (issue #2006): fakta harian 14 hari,
        // riwayat pemakaian aksesibilitas tiga generasi,
        // riwayat kata kunci, dan paket peringatan malam.
        // Yang paling tajam: kunci-kunci di riwayat kata
        // kunci ADALAH kata pantau itu sendiri, jadi
        // membiarkannya membocorkan kosakata yang daftar
        // pantaunya sudah dihapus gelombang yang sama.
        return try {
            sharedPreferences.edit()
                .remove(KEY_DAILY_FACTS)
                .remove(KEY_A11Y_USAGE_DATE)
                .remove(KEY_A11Y_USAGE_JSON)
                .remove(KEY_A11Y_USAGE_PREV_DATE)
                .remove(KEY_A11Y_USAGE_PREV_JSON)
                .remove(KEY_A11Y_USAGE_PREV2_DATE)
                .remove(KEY_A11Y_USAGE_PREV2_JSON)
                .remove(KEY_A11Y_KEYWORD_JSON)
                .remove(KEY_A11Y_NIGHT_ALERT_PKG)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    fun clearA11yWatchTargetsSync(): Boolean {
        // Target pantau aksesibilitas ikut dihapus saat
        // wipe (issue #2007): daftar paket pantau, flag
        // app-watch/app-alert/tamper, dan daftar aplikasi
        // dikenal. Wipe yang sama sudah menghapus kata
        // dan nomor pantau, jadi membiarkan targetnya
        // bertahan membuat era baru diam-diam mewarisi
        // pengawasan era lama. Daftar dikenal dibangun
        // ulang dari keadaan perangkat pada pemakaian
        // berikutnya.
        // Seluruh badan memegang a11yKnownAppsLock
        // (issue #2013): tanpa itu penulis known-apps
        // yang sudah membaca cermin pra-wipe bisa
        // mendaratkan commit-nya sesudah commit
        // penghapusan ini dan menulis balik seluruh
        // himpunan -- serial terhadap keempat penulis.
        return synchronized(a11yKnownAppsLock) {
            try {
                val ok = sharedPreferences.edit()
                    .remove(KEY_A11Y_APP_WATCH_PACKAGES)
                    .remove(KEY_A11Y_APP_WATCH)
                    .remove(KEY_A11Y_APP_ALERT)
                    .remove(KEY_A11Y_TAMPER)
                    .remove(KEY_A11Y_KNOWN_APPS)
                    .remove(KEY_A11Y_KNOWN_SEEDED)
                    .commit()
                // Cermin himpunan aplikasi dikenal wajib ikut
                // dinolkan (issue #2009): tanpa ini
                // knownAppsLocked terus menyajikan himpunan
                // pra-wipe, dan penulis berikutnya (seed pada
                // start sesudah flag seeded ikut terhapus)
                // menulis seluruh himpunan cermin itu balik ke
                // preferensi — penghapusan di atas batal
                // senyap. commit() menerapkan edit ke peta
                // in-memory sebelum melaporkan hasil cakram,
                // jadi cermin dinolkan apa pun nilai ok —
                // doktrin yang sama dengan penolan cermin di
                // jalur ganti store dan reopenStorageLocked.
                knownAppsMirror = null
                ok
            } catch (_: Exception) {
                false
            }
        }
    }

    fun setForwardedMarkersSync(groupValues: List<String>, idValues: List<String>, generasi: Long): Boolean {
        synchronized(prefsRmwLock) {
            if (generasi < generasiPenandaTertulis) return true
            val ok = try {
                sharedPreferences.edit()
                    .putString(KEY_NOTIF_GROUP_FORWARDED, groupValues.joinToString(","))
                    .putString(KEY_FORWARDED_NOTIF_IDS, idValues.joinToString(","))
                    .commit()
            } catch (_: Exception) {
                false
            }
            if (ok) generasiPenandaTertulis = generasi
            return ok
        }
    }

    val permSnapshot: Int
        get() = prefInt(KEY_PERM_SNAPSHOT, -1)

    fun setPermSnapshotSync(value: Int): Boolean {
        return try {
            sharedPreferences.edit().putInt(KEY_PERM_SNAPSHOT, value).commit()
        } catch (_: Exception) {
            false
        }
    }

    val lastPhotoHash: Long
        get() = prefLong(KEY_LAST_PHOTO_HASH, 0L)

    fun setLastPhotoHashSync(value: Long): Boolean {
        return try {
            sharedPreferences.edit().putLong(KEY_LAST_PHOTO_HASH, value).commit()
        } catch (_: Exception) {
            false
        }
    }

    val heldPhotoHash: Long
        get() = prefLong(KEY_HELD_PHOTO_HASH, 0L)

    val heldPhotoEntriesRaw: String
        get() = prefString(KEY_HELD_PHOTO_HASHES, "")

    // Pasangan daftar entri + penolkan hash warisan dalam SATU
    // edit atomik (issue #1147): dua commit terpisah menyisakan
    // jendela mati-proses di mana daftar baru tersimpan tetapi
    // hash warisan belum dinolkan, dan bacaan berikutnya
    // menggabungkan entri warisan yang baru dilepas itu kembali
    // sebagai entri hantu (kelas #923).
    fun setHeldPhotoEntriesAndClearLegacySync(value: String): Boolean {
        return try {
            sharedPreferences.edit()
                .putString(KEY_HELD_PHOTO_HASHES, value)
                .putLong(KEY_HELD_PHOTO_HASH, 0L)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    var digestAt: Long
        get() = prefLong(KEY_DIGEST_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_DIGEST_AT, value).apply()

    val patrolLastAt: Long
        get() = prefLong(KEY_PATROL_LAST_AT, 0L)

    val patrolLastElapsed: Long
        get() = prefLong(KEY_PATROL_LAST_ELAPSED, 0L)

    // Penulis pasangan cap patroli (dinding+monoton) dalam SATU
    // edit (issue #923, pola #890) agar tak tercampur oleh
    // kematian proses di antara dua penulisan terpisah.
    fun setPatrolLast(at: Long, elapsed: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_PATROL_LAST_AT, at)
                .putLong(KEY_PATROL_LAST_ELAPSED, elapsed)
                .apply()
        } catch (_: Exception) {
        }
    }

    var batteryAlertAt: Long
        get() = prefLong(KEY_BATTERY_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_BATTERY_ALERT_AT, value).apply()

    // Cap peringatan baterai kritis (jejak terakhir,
    // keputusan pemilik 2026-11-12): terpisah dari cap
    // peringatan biasa agar tingkat kritis tak tertahan
    // jeda 24 jam tingkat biasa.
    var batteryCriticalAlertAt: Long
        get() = prefLong(KEY_BATTERY_CRITICAL_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_BATTERY_CRITICAL_ALERT_AT, value).apply()

    val lastLocLatE6: Long
        get() = prefLong(KEY_LAST_LOC_LAT, Long.MIN_VALUE)

    val lastLocLonE6: Long
        get() = prefLong(KEY_LAST_LOC_LON, Long.MIN_VALUE)

    var lastLocAt: Long
        get() = prefLong(KEY_LAST_LOC_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_LOC_AT, value).apply()

    val lastLocAccM: Float
        get() = prefFloat(KEY_LAST_LOC_ACC, -1f)

    var simIdentity: String
        get() = prefString(KEY_SIM_IDENTITY, "")
        set(value) = sharedPreferences.edit().putString(KEY_SIM_IDENTITY, value).apply()

    var trail24: String
        get() = prefString(KEY_TRAIL, "")
        set(value) = sharedPreferences.edit().putString(KEY_TRAIL, value).apply()

    var dailyFacts: String
        get() = prefString(KEY_DAILY_FACTS, "")
        set(value) = sharedPreferences.edit().putString(KEY_DAILY_FACTS, value).apply()

    val anomalyAlerts: String
        get() = prefString(KEY_ANOMALY_ALERTS, "")

    // Epoch penulisan cap anomali (issue #1029, pola #852):
    // pasangan wajib agar cap bertanggal masa depan hasil
    // excursi jam bisa dikenali sebagai basi oleh DayStamp.
    val anomalyAlertsAtMs: Long
        get() = prefLong(KEY_ANOMALY_ALERTS_AT, 0L)

    // Tulis cap anomali + epoch-nya dalam SATU edit (pola
    // #890): dua apply() terpisah bisa menyisakan pasangan
    // tak konsisten bila proses mati di antaranya.
    fun setAnomalyAlerts(value: String, atMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_ANOMALY_ALERTS, value)
                .putLong(KEY_ANOMALY_ALERTS_AT, atMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    val trailTrimmedFrom: Long
        get() = prefLong(KEY_TRAIL_TRIMMED_FROM, 0L)

    fun recordSentLocation(lat: Double, lon: Double, trail: String?, accuracyM: Float = -1f, trimmedFrom: Long = -1L) {
        try {
            val editor = sharedPreferences.edit()
                .putLong(KEY_LAST_LOC_LAT, (lat * 1_000_000).toLong())
                .putLong(KEY_LAST_LOC_LON, (lon * 1_000_000).toLong())
                .putLong(KEY_LAST_LOC_AT, System.currentTimeMillis())
            if (accuracyM >= 0f) editor.putFloat(KEY_LAST_LOC_ACC, accuracyM)
            if (trail != null) editor.putString(KEY_TRAIL, trail)
            if (trimmedFrom >= 0L) editor.putLong(KEY_TRAIL_TRIMMED_FROM, trimmedFrom)
            editor.apply()
        } catch (_: Exception) {
        }
    }

    val begadangDate: String
        get() = prefString(KEY_BEGADANG_DATE, "")

    // Epoch penulisan cap begadang (issue #1029, pola #852).
    val begadangDateAtMs: Long
        get() = prefLong(KEY_BEGADANG_DATE_AT, 0L)

    fun setBegadangDone(date: String, atMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_BEGADANG_DATE, date)
                .putLong(KEY_BEGADANG_DATE_AT, atMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    var jemputRadiusM: Int
        get() = prefInt(KEY_JEMPUT_RAD, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_JEMPUT_RAD, value).apply()

    val permHealthAlertAt: Long
        get() = prefLong(KEY_PERM_HEALTH_ALERT, 0L)

    fun setPermHealthAlertAtSync(value: Long): Boolean {
        return try {
            sharedPreferences.edit().putLong(KEY_PERM_HEALTH_ALERT, value).commit()
        } catch (_: Exception) {
            false
        }
    }

    var watchKeywords: String
        get() = prefString(KEY_WATCH_KEYWORDS, "")
        set(value) = sharedPreferences.edit().putString(KEY_WATCH_KEYWORDS, value).apply()

    val a11yUsageDate: String
        get() = prefString(KEY_A11Y_USAGE_DATE, "")

    val a11yUsageJson: String
        get() = prefString(KEY_A11Y_USAGE_JSON, "")

    // Slot sebelumnya data pemakaian (issue #1037): slot
    // tunggal yatim saat tanggal perangkat melompat lalu
    // proses restart di tengah excursi — persist bertanggal
    // palsu menimpa akumulasi hari asli. Setiap penulisan
    // yang mengganti tanggal merotasi isi lama ke slot
    // cadangan dalam edit yang sama; loadUsage memulihkan
    // dari cadangan bila tanggal slot utama bukan hari ini
    // tetapi tanggal cadangan adalah hari ini.
    val a11yUsagePrevDate: String
        get() = prefString(KEY_A11Y_USAGE_PREV_DATE, "")

    val a11yUsagePrevJson: String
        get() = prefString(KEY_A11Y_USAGE_PREV_JSON, "")

    // Generasi cadangan kedua (issue #1054): satu slot
    // cadangan hanya tahan satu lompatan tanggal — excursi
    // dua langkah (D -> F1 -> F2, restart di antaranya)
    // menimpa cadangan berisi D sebelum jam terkoreksi.
    // Rotasi kini dua generasi: utama -> prev -> prev2.
    val a11yUsagePrev2Date: String
        get() = prefString(KEY_A11Y_USAGE_PREV2_DATE, "")

    val a11yUsagePrev2Json: String
        get() = prefString(KEY_A11Y_USAGE_PREV2_JSON, "")

    // Seluruh RMW rotasi slot diserialkan di lapisan PM
    // (issue #1281): pemanggil memang berdisiplin gate di
    // A11yMonitor hari ini, tetapi keputusan rotasi membaca 3
    // tanggal slot lalu menulis 6 kunci — dua penulis bersamaan
    // dari jalur mana pun bisa saling menimpa rotasi.
    fun setA11yUsage(date: String, json: String) {
        synchronized(a11yUsageLock) { setA11yUsageSeri(date, json) }
    }

    private fun setA11yUsageSeri(date: String, json: String) {
        try {
            // Penempatan slot sadar tanggal (issue #1127):
            // rotasi lama berjalan pada SETIAP ganti tanggal
            // tulis — satu tulis bertanggal palsu (perjalanan
            // jam maju) + satu tulis koreksi merotasi dua kali
            // dan membuang riwayat kemarin/kemarin-lusa,
            // digantikan hari hantu. Kini: tanggal maju merotasi
            // seperti biasa; tanggal yang cocok slot cadangan
            // memperbarui slot ITU (tulis susulan hari kemarin
            // memang sah); tanggal tak dikenal yang lebih tua
            // dari semua slot diabaikan. Kunci hari yyyy-MM-dd
            // terurut leksikografis.
            val curDate = prefString(KEY_A11Y_USAGE_DATE, "")
            val prevDate = prefString(KEY_A11Y_USAGE_PREV_DATE, "")
            val prev2Date = prefString(KEY_A11Y_USAGE_PREV2_DATE, "")
            // Hantu yang bisa DIBUKTIKAN (issue #1153): tulis
            // hidup (tanggalnya = hari ini menurut jam saat ini)
            // berhadapan slot kini yang melompat >=2 hari ke
            // depan. Margin sehari melindungi koreksi mundur
            // yang menyebrangi tengah malam (slot kini besok
            // tepat masih mungkin data malam yang sah).
            // Satu titik waktu untuk kedua kunci (issue
            // #1162): dua panggilan jam terpisah bisa berbeda
            // hari bila tengah malam jatuh di antaranya.
            val nowMs = System.currentTimeMillis()
            val todayNow = try { com.redeye.parentalmonitor.utils.TimeFmt.dayKey(nowMs) } catch (_: Exception) { "" }
            val tomorrowNow = try { com.redeye.parentalmonitor.utils.TimeFmt.dayKey(nowMs + 86_400_000L) } catch (_: Exception) { "" }
            val liveGhost = todayNow.isNotEmpty() && tomorrowNow.isNotEmpty() && date == todayNow && curDate > tomorrowNow
            val editor = sharedPreferences.edit()
            when {
                curDate.isEmpty() || date == curDate ->
                    editor.putString(KEY_A11Y_USAGE_DATE, date)
                        .putString(KEY_A11Y_USAGE_JSON, json)
                date > curDate -> {
                    editor.putString(KEY_A11Y_USAGE_PREV2_DATE, prevDate)
                    editor.putString(KEY_A11Y_USAGE_PREV2_JSON, prefString(KEY_A11Y_USAGE_PREV_JSON, ""))
                    editor.putString(KEY_A11Y_USAGE_PREV_DATE, curDate)
                    editor.putString(KEY_A11Y_USAGE_PREV_JSON, prefString(KEY_A11Y_USAGE_JSON, ""))
                    editor.putString(KEY_A11Y_USAGE_DATE, date)
                    editor.putString(KEY_A11Y_USAGE_JSON, json)
                }
                date == prevDate ->
                    editor.putString(KEY_A11Y_USAGE_PREV_JSON, json)
                date == prev2Date ->
                    editor.putString(KEY_A11Y_USAGE_PREV2_JSON, json)
                liveGhost -> {
                    // Slot kini (dan mungkin cadangan) berisi
                    // tanggal hantu terbukti: tulis hidup hari ini
                    // mengambil alih slot kini, cadangan hantu
                    // diruntuhkan — prev2 yang bukan hantu naik
                    // ke prev, sisanya dikosongkan.
                    editor.putString(KEY_A11Y_USAGE_DATE, date)
                    editor.putString(KEY_A11Y_USAGE_JSON, json)
                    if (prevDate > tomorrowNow) {
                        if (prev2Date.isNotEmpty() && prev2Date <= tomorrowNow) {
                            editor.putString(KEY_A11Y_USAGE_PREV_DATE, prev2Date)
                            editor.putString(KEY_A11Y_USAGE_PREV_JSON, prefString(KEY_A11Y_USAGE_PREV2_JSON, ""))
                        } else {
                            editor.putString(KEY_A11Y_USAGE_PREV_DATE, "")
                            editor.putString(KEY_A11Y_USAGE_PREV_JSON, "")
                        }
                        editor.putString(KEY_A11Y_USAGE_PREV2_DATE, "")
                        editor.putString(KEY_A11Y_USAGE_PREV2_JSON, "")
                    } else if (prev2Date > tomorrowNow) {
                        editor.putString(KEY_A11Y_USAGE_PREV2_DATE, "")
                        editor.putString(KEY_A11Y_USAGE_PREV2_JSON, "")
                    }
                }
                prevDate.isNotEmpty() && date < curDate && date > prevDate -> {
                    // Slot kini memuat tanggal HANTU masa depan
                    // (issue #1141): ekskursi jam maju jauh yang
                    // sudah dikoreksi menyisakan tanggal masa
                    // depan di slot kini, dan tulis hari-hari
                    // sebenarnya di antaranya tak cocok slot mana
                    // pun — dulu terbuang diam-diam berhari-hari.
                    // Hari sebenarnya mengambil alih slot kini;
                    // data hantu (label tanggal yang belum pernah
                    // terjadi) dibuang. Syarat cadangan tak kosong
                    // membedakan dari tulis kemarin pada pemasangan
                    // baru, yang tetap diabaikan seperti sebelumnya.
                    editor.putString(KEY_A11Y_USAGE_DATE, date)
                    editor.putString(KEY_A11Y_USAGE_JSON, json)
                }
                else -> return
            }
            editor.apply()
        } catch (_: Exception) {
        }
    }

    val a11yNightAlertPkg: String
        get() = prefString(KEY_A11Y_NIGHT_ALERT_PKG, "")

    val a11yNightAlertAt: Long
        get() = prefLong(KEY_A11Y_NIGHT_ALERT_AT, 0L)

    val a11yNightAlertElapsed: Long
        get() = prefLong(KEY_A11Y_NIGHT_ALERT_ELAPSED, 0L)

    fun setA11yNightAlert(pkg: String, atWall: Long, atElapsed: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_A11Y_NIGHT_ALERT_PKG, pkg)
                .putLong(KEY_A11Y_NIGHT_ALERT_AT, atWall)
                .putLong(KEY_A11Y_NIGHT_ALERT_ELAPSED, atElapsed)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun clearA11yNightAlertPkg() {
        try {
            sharedPreferences.edit().remove(KEY_A11Y_NIGHT_ALERT_PKG).apply()
        } catch (_: Exception) {
        }
    }

    val a11yOpenSessionPkg: String
        get() = prefString(KEY_A11Y_OPEN_SESSION_PKG, "")

    val a11yOpenSessionStartWall: Long
        get() = prefLong(KEY_A11Y_OPEN_SESSION_START_WALL, 0L)

    val a11yOpenSessionStartElapsed: Long
        get() = prefLong(KEY_A11Y_OPEN_SESSION_START_ELAPSED, 0L)

    fun setA11yOpenSession(pkg: String, startWall: Long, startElapsed: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_A11Y_OPEN_SESSION_PKG, pkg)
                .putLong(KEY_A11Y_OPEN_SESSION_START_WALL, startWall)
                .putLong(KEY_A11Y_OPEN_SESSION_START_ELAPSED, startElapsed)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun clearA11yOpenSession() {
        try {
            sharedPreferences.edit()
                .remove(KEY_A11Y_OPEN_SESSION_PKG)
                .remove(KEY_A11Y_OPEN_SESSION_START_WALL)
                .remove(KEY_A11Y_OPEN_SESSION_START_ELAPSED)
                .apply()
        } catch (_: Exception) {
        }
    }

    val a11yKeywordAlertDay: String
        get() = prefString(KEY_A11Y_KEYWORD_DAY, "")

    val a11yKeywordAlertCount: Int
        get() = prefInt(KEY_A11Y_KEYWORD_COUNT, 0)

    val a11yKeywordAlertJson: String
        get() = prefString(KEY_A11Y_KEYWORD_JSON, "")

    // Peta jeda alert tamper per alasan (issue #799): sebelumnya hanya
    // di memori A11yMonitor sehingga restart proses mengulang alert.
    var a11yTamperAlertJson: String
        get() = prefString(KEY_A11Y_TAMPER_JSON, "")
        set(value) = sharedPreferences.edit().putString(KEY_A11Y_TAMPER_JSON, value).apply()

    // Epoch penulisan pasangan hari kata pantau (issue
    // #1053, pola DayStamp #1029): tanpa ini, anggaran yang
    // terakumulasi pada tanggal palsu hasil excursi jam
    // terwarisi utuh saat tanggal aslinya tiba.
    val a11yKeywordAlertDayAtMs: Long
        get() = prefLong(KEY_A11Y_KEYWORD_DAY_AT, 0L)

    fun setA11yKeywordAlertState(day: String, count: Int, json: String, atMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_A11Y_KEYWORD_DAY, day)
                .putInt(KEY_A11Y_KEYWORD_COUNT, count)
                .putString(KEY_A11Y_KEYWORD_JSON, json)
                .putLong(KEY_A11Y_KEYWORD_DAY_AT, atMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    val a11yKnownSeeded: Boolean
        get() = prefBoolean(KEY_A11Y_KNOWN_SEEDED, false)

    var a11yAppAlert: Boolean
        get() = prefBoolean(KEY_A11Y_APP_ALERT, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_A11Y_APP_ALERT, value).apply()

    var a11yTamperEnabled: Boolean
        get() = prefBoolean(KEY_A11Y_TAMPER, true)
        set(value) = sharedPreferences.edit().putBoolean(KEY_A11Y_TAMPER, value).apply()

    val a11ySettingsGraceUntil: Long
        get() = prefLong(KEY_A11Y_SETTINGS_GRACE, 0L)

    val a11yAdminGraceUntil: Long
        get() = prefLong(KEY_A11Y_ADMIN_GRACE, 0L)

    // Pasangan elapsed masa tenggang Setup (issue #1007):
    // jangkar monoton agar tenggang tak bisa diperpanjang
    // dengan memundurkan jam dinding.
    val a11ySettingsGraceElapsedUntil: Long
        get() = prefLong(KEY_A11Y_SETTINGS_GRACE_ELAPSED, 0L)

    val a11yAdminGraceElapsedUntil: Long
        get() = prefLong(KEY_A11Y_ADMIN_GRACE_ELAPSED, 0L)

    // Penghitung boot saat cap tenggang ditulis (issue
    // #1035): cap elapsed yang ditulis pada uptime kecil
    // boot sebelumnya tak terbedakan dari cap segar hanya
    // dari angka elapsed — penghitung boot persisten
    // (#1034) yang membedakannya. 0 = cap warisan.
    val a11ySettingsGraceBootCount: Long
        get() = prefLong(KEY_A11Y_SETTINGS_GRACE_BOOT, 0L)

    val a11yAdminGraceBootCount: Long
        get() = prefLong(KEY_A11Y_ADMIN_GRACE_BOOT, 0L)

    // Penulisan cap tenggang wajib SATU edit (issue #1049):
    // tiga setter terpisah bisa terputus di tengah oleh mati
    // proses, menyisakan cap elapsed baru berpasangan penanda
    // boot lama (atau sebaliknya) dan tenggang diputuskan
    // dari cabang yang salah.
    fun setA11ySettingsGrace(until: Long, elapsedUntil: Long, bootCount: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_A11Y_SETTINGS_GRACE, until)
                .putLong(KEY_A11Y_SETTINGS_GRACE_ELAPSED, elapsedUntil)
                .putLong(KEY_A11Y_SETTINGS_GRACE_BOOT, bootCount)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun setA11yAdminGrace(until: Long, elapsedUntil: Long, bootCount: Long) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_A11Y_ADMIN_GRACE, until)
                .putLong(KEY_A11Y_ADMIN_GRACE_ELAPSED, elapsedUntil)
                .putLong(KEY_A11Y_ADMIN_GRACE_BOOT, bootCount)
                .apply()
        } catch (_: Exception) {
        }
    }

    var a11yAppWatchEnabled: Boolean
        get() = prefBoolean(KEY_A11Y_APP_WATCH, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_A11Y_APP_WATCH, value).apply()

    var a11yAppWatchPackages: String
        get() = prefString(KEY_A11Y_APP_WATCH_PACKAGES, "")
        set(value) = sharedPreferences.edit().putString(KEY_A11Y_APP_WATCH_PACKAGES, value).apply()

    fun a11yAppWatchPackageSet(): MutableSet<String> {
        return try {
            a11yAppWatchPackages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        } catch (_: Exception) {
            HashSet()
        }
    }

    fun setA11yAppWatchPackageSet(packages: Collection<String>) {
        val value = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().joinToString(",")
        a11yAppWatchPackages = value
    }

    var accessibilityEverEnabled: Boolean
        get() = prefBoolean(KEY_A11Y_EVER_ENABLED, false)
        set(value) = sharedPreferences.edit().putBoolean(KEY_A11Y_EVER_ENABLED, value).apply()

    var a11yDisabledAlertAt: Long
        get() = prefLong(KEY_A11Y_DISABLED_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_A11Y_DISABLED_ALERT_AT, value).apply()

    // Pembersihan warisan izin layar (issue #1516): era
    // izin MediaProjection persisten menyimpan
    // screenshot_result_code + screenshot_data (URI intent
    // izin) di prefs terenkripsi; izin dipindah ke memori
    // proses (cb5df418) tanpa pembersihan satu-kali,
    // jadi artefaknya menetap di perangkat naik versi.
    // Idempoten — aman dipanggil tiap start layanan.
    fun bersihkanWarisanIzinLayar() {
        try {
            if (sharedPreferences.contains("screenshot_result_code") || sharedPreferences.contains("screenshot_data")) {
                sharedPreferences.edit().remove("screenshot_result_code").remove("screenshot_data").apply()
            }
        } catch (_: Exception) {
        }
    }

    // Cap pertama kali layanan A11y terlihat TERCANTUM
    // aktif tetapi tak ter-bind (issue #1505): kesehatan
    // kini menuntut keadaan bind nyata sesudah tenggang,
    // bukan daftar setelan semata.
    var a11yUnboundSinceAt: Long
        get() = prefLong(KEY_A11Y_UNBOUND_SINCE_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_A11Y_UNBOUND_SINCE_AT, value).apply()

    // Cermin memori himpunan aplikasi dikenal (issue #1038):
    // prefs ini EncryptedSharedPreferences, jadi getStringSet
    // mendekripsi SETIAP entri + menyalin himpunan — dan
    // rememberA11yApp memanggilnya di SETIAP pergantian
    // aplikasi depan hanya untuk uji keanggotaan. Cermin di
    // bawah a11yKnownAppsLock yang sudah ada (keempat penulis
    // melewatinya) membuat jalur umum O(1); dekripsi penuh
    // hanya terjadi sekali per proses.
    @Volatile
    private var knownAppsMirror: HashSet<String>? = null

    // Plafon keras himpunan aplikasi dikenal (issue
    // #1771): tanpa ini himpunan hanya menyusut lewat
    // rekonsiliasi berkala, jadi selama A11y lama tak
    // aktif entri basi menumpuk tanpa batas di prefs.
    // Kelebihan dipangkas dengan membuang entri
    // sebarang dari himpunan (akibat terburuknya satu
    // alert "aplikasi baru" berulang untuk aplikasi
    // yang terbuang) — rekonsiliasi tetap penyeimbang
    // utamanya.
    private fun pangkasKnownAppsLocked(current: HashSet<String>) {
        while (current.size > MAX_A11Y_KNOWN_APPS) {
            val it = current.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    // Hanya dipanggil sambil memegang a11yKnownAppsLock.
    // Null = gagal muat (issue #2383): dulu pengecualian
    // getStringSet menjadi himpunan kosong yang DICACHE,
    // lalu penulisan berikut menimpa isi persisten sah.
    // Pemanggil membatalkan tulisannya; muatan dicoba
    // lagi pada panggilan berikut.
    private fun knownAppsLocked(): HashSet<String>? {
        knownAppsMirror?.let { return it }
        val loaded = try { sharedPreferences.getStringSet(KEY_A11Y_KNOWN_APPS, emptySet())?.toHashSet() ?: HashSet() } catch (_: Exception) { return null }
        knownAppsMirror = loaded
        return loaded
    }

    // Kebalikan rememberA11yApp (issue #854): uninstall menghapus
    // nama dari himpunan dikenal agar pemasangan ulang di kemudian
    // hari kembali memicu alert "aplikasi baru dibuka". Tanpa ini
    // himpunan bersifat tambah-saja seumur pemasangan.
    // Kunci khusus baca-ubah-tulis himpunan aplikasi dikenal
    // (issue #917): empat fungsi di bawah dipanggil lintas thread
    // (receiver paket vs layanan Aksesibilitas); tanpa kunci,
    // lost-update membuat alert aplikasi baru dobel atau aplikasi
    // yang baru di-uninstall tertimpa masuk lagi.
    private val a11yKnownAppsLock = Any()
    private val a11yUsageLock = Any()

    fun forgetA11yApp(packageName: String) {
        if (packageName.isEmpty()) return
        try {
            synchronized(a11yKnownAppsLock) {
                val current = knownAppsLocked() ?: return
                if (current.remove(packageName)) {
                    // commit(), bukan apply() (issue #1356):
                    // himpunan dikenal menentukan alert aplikasi
                    // baru; tulisan apply() yang hilang karena
                    // proses dibunuh sebelum flush asinkron
                    // membangkitkan entri yang sudah dilupakan.
                    sharedPreferences.edit().putStringSet(KEY_A11Y_KNOWN_APPS, HashSet(current)).commit()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun rememberA11yApp(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        return try {
            synchronized(a11yKnownAppsLock) {
                val current = knownAppsLocked() ?: return false
                if (packageName in current) return false
                current.add(packageName)
                pangkasKnownAppsLocked(current)
                sharedPreferences.edit().putStringSet(KEY_A11Y_KNOWN_APPS, HashSet(current)).commit()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // Rekonsiliasi himpunan dikenal (issue #1277): peristiwa
    // copot selama layanan mati tak pernah sampai ke
    // forgetA11yApp, jadi entri aplikasi yang sudah tercopot
    // basi selamanya dan pasang-ulangnya lolos dari alert
    // "aplikasi baru". Penyetelan berkala membuang entri yang
    // tak lagi terpasang; daftar terpasang kosong (kueri gagal)
    // tidak pernah dipakai memangkas.
    // Nilai kembali (issue #1334): true HANYA bila badan
    // pangkas sungguh berjalan sampai selesai — daftar kosong
    // (dilewati) dan kegagalan internal (ditelan di sini)
    // sama-sama false, agar pemanggil tidak menganggap
    // rekonsiliasi sudah terjadi padahal belum.
    fun pruneA11yKnownApps(installed: Collection<String>): Boolean {
        if (installed.isEmpty()) return false
        return try {
            synchronized(a11yKnownAppsLock) {
                val current = knownAppsLocked() ?: return false
                val terpasang = installed.toHashSet()
                if (current.removeAll { it !in terpasang }) {
                    sharedPreferences.edit().putStringSet(KEY_A11Y_KNOWN_APPS, HashSet(current)).commit()
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun seedA11yKnownApps(packages: Collection<String>) {
        try {
            synchronized(a11yKnownAppsLock) {
                val current = knownAppsLocked() ?: return
                current.addAll(packages)
                pangkasKnownAppsLocked(current)
                sharedPreferences.edit()
                    .putStringSet(KEY_A11Y_KNOWN_APPS, HashSet(current))
                    .putBoolean(KEY_A11Y_KNOWN_SEEDED, true)
                    .commit()
            }
        } catch (_: Exception) {
        }
    }

    var homeLatE6: Long
        get() = prefLong(KEY_HOME_LAT, Long.MIN_VALUE)
        set(value) = sharedPreferences.edit().putLong(KEY_HOME_LAT, value).apply()

    var homeLonE6: Long
        get() = prefLong(KEY_HOME_LON, Long.MIN_VALUE)
        set(value) = sharedPreferences.edit().putLong(KEY_HOME_LON, value).apply()

    var homeRadiusM: Int
        get() = prefInt(KEY_HOME_RAD, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_HOME_RAD, value).apply()

    var homeState: Int
        get() = prefInt(KEY_HOME_STATE, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_HOME_STATE, value).apply()

    var homeAlertAt: Long
        get() = prefLong(KEY_HOME_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_HOME_ALERT_AT, value).apply()

    var schoolLatE6: Long
        get() = prefLong(KEY_SCHOOL_LAT, Long.MIN_VALUE)
        set(value) = sharedPreferences.edit().putLong(KEY_SCHOOL_LAT, value).apply()

    var schoolLonE6: Long
        get() = prefLong(KEY_SCHOOL_LON, Long.MIN_VALUE)
        set(value) = sharedPreferences.edit().putLong(KEY_SCHOOL_LON, value).apply()

    var schoolRadiusM: Int
        get() = prefInt(KEY_SCHOOL_RAD, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_SCHOOL_RAD, value).apply()

    var schoolState: Int
        get() = prefInt(KEY_SCHOOL_STATE, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_SCHOOL_STATE, value).apply()

    var schoolAlertAt: Long
        get() = prefLong(KEY_SCHOOL_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_SCHOOL_ALERT_AT, value).apply()

    fun setHomeFence(latE6: Long, lonE6: Long, radiusM: Int) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_HOME_LAT, latE6)
                .putLong(KEY_HOME_LON, lonE6)
                .putInt(KEY_HOME_RAD, radiusM)
                .putInt(KEY_HOME_STATE, 0)
                .putLong(KEY_HOME_ALERT_AT, 0L)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun setSchoolFence(latE6: Long, lonE6: Long, radiusM: Int) {
        try {
            sharedPreferences.edit()
                .putLong(KEY_SCHOOL_LAT, latE6)
                .putLong(KEY_SCHOOL_LON, lonE6)
                .putInt(KEY_SCHOOL_RAD, radiusM)
                .putInt(KEY_SCHOOL_STATE, 0)
                .putLong(KEY_SCHOOL_ALERT_AT, 0L)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun clearHomeFence() {
        try {
            sharedPreferences.edit()
                .putInt(KEY_HOME_RAD, 0)
                .putInt(KEY_HOME_STATE, 0)
                .putLong(KEY_HOME_ALERT_AT, 0L)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun clearSchoolFence() {
        try {
            sharedPreferences.edit()
                .putInt(KEY_SCHOOL_RAD, 0)
                .putInt(KEY_SCHOOL_STATE, 0)
                .putLong(KEY_SCHOOL_ALERT_AT, 0L)
                .apply()
        } catch (_: Exception) {
        }
    }

    val nightDigestDate: String
        get() = prefString(KEY_NIGHT_DIGEST_DATE, "")

    // Pasangan cap digest malam ditulis dalam SATU transaksi
    // (issue #890): dua apply() terpisah bisa menyisakan pasangan
    // tak konsisten bila proses mati di antaranya — tanggal baru
    // dengan epoch lama terbaca DigestSchedule sebagai geser zona
    // waktu sehingga digest malam yang sama terkirim ulang.
    // Sejak #1079 ketiganya (tanggal, epoch, offset zona saat
    // tulis) satu transaksi dengan alasan yang sama.
    fun setNightDigestDone(date: String, atMs: Long, offsetMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_NIGHT_DIGEST_DATE, date)
                .putLong(KEY_NIGHT_DIGEST_DONE_AT, atMs)
                .putLong(KEY_NIGHT_DIGEST_OFFSET, offsetMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    // Offset zona saat cap digest malam ditulis (issue #1079):
    // saksi pindah zona kecil ke barat; Long.MIN_VALUE = cap
    // warisan sebelum offset disimpan.
    val nightDigestOffsetMs: Long
        get() = prefLong(KEY_NIGHT_DIGEST_OFFSET, Long.MIN_VALUE)

    // Epoch saat cap digest malam ditulis (issue #852): membedakan
    // pindah zona waktu (epoch normal) dari jam dimundurkan (epoch
    // mundur) pada kunci hari yang sama-sama terbaca mundur.
    val nightDigestDoneAtMs: Long
        get() = prefLong(KEY_NIGHT_DIGEST_DONE_AT, 0L)

    var lastDataAt: Long
        get() = prefLong(KEY_LAST_DATA_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_LAST_DATA_AT, value).apply()

    var locFailCount: Int
        get() = prefInt(KEY_LOC_FAIL_COUNT, 0)
        set(value) = sharedPreferences.edit().putInt(KEY_LOC_FAIL_COUNT, value).apply()

    var healthAlertAt: Long
        get() = prefLong(KEY_HEALTH_ALERT_AT, 0L)
        set(value) = sharedPreferences.edit().putLong(KEY_HEALTH_ALERT_AT, value).apply()

    var watchNumbers: String
        get() = prefString(KEY_WATCH_NUMBERS, "")
        set(value) = sharedPreferences.edit().putString(KEY_WATCH_NUMBERS, value).apply()

    var curfewTime: String
        get() = prefString(KEY_CURFEW_TIME, "")
        set(value) = sharedPreferences.edit().putString(KEY_CURFEW_TIME, value).apply()

    val curfewAlertDate: String
        get() = prefString(KEY_CURFEW_DATE, "")

    // Epoch penulisan cap jam malam (issue #1029, pola #852).
    val curfewAlertDateAtMs: Long
        get() = prefLong(KEY_CURFEW_DATE_AT, 0L)

    fun setCurfewAlertDone(date: String, atMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_CURFEW_DATE, date)
                .putLong(KEY_CURFEW_DATE_AT, atMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    var schoolAlertDate: String
        get() = prefString(KEY_SCHOOL_DATE, "")
        set(value) = sharedPreferences.edit().putString(KEY_SCHOOL_DATE, value).apply()

    // Epoch penulisan cap sekolah (issue #1029, pola #852).
    val schoolAlertDateAtMs: Long
        get() = prefLong(KEY_SCHOOL_DATE_AT, 0L)

    fun setSchoolAlertDone(date: String, atMs: Long) {
        try {
            sharedPreferences.edit()
                .putString(KEY_SCHOOL_DATE, date)
                .putLong(KEY_SCHOOL_DATE_AT, atMs)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun writeSmsPendingSync(number: String, text: String, at: Long, owner: String) {
        synchronized(smsPendingLock) {
            try {
                sharedPreferences.edit()
                    .putString(KEY_PENDING_SMS_NUMBER, number)
                    .putString(KEY_PENDING_SMS_TEXT, text)
                    .putLong(KEY_PENDING_SMS_AT, at)
                    .putString(KEY_PENDING_SMS_OWNER, owner)
                    .commit()
            } catch (_: Exception) {
            }
        }
    }

    fun clearSmsPendingIf(at: Long) {
        synchronized(smsPendingLock) {
            try {
                if (sharedPreferences.getLong(KEY_PENDING_SMS_AT, 0L) == at) {
                    sharedPreferences.edit()
                        .putString(KEY_PENDING_SMS_NUMBER, "")
                        .putString(KEY_PENDING_SMS_TEXT, "")
                        .putLong(KEY_PENDING_SMS_AT, 0L)
                        .putString(KEY_PENDING_SMS_OWNER, "")
                        .commit()
                }
            } catch (_: Exception) {
            }
        }
    }

    data class SmsPendingSync(val number: String?, val text: String?, val at: Long, val owner: String?)

    fun readSmsPendingSync(): SmsPendingSync {
        synchronized(smsPendingLock) {
            return SmsPendingSync(
                try { sharedPreferences.getString(KEY_PENDING_SMS_NUMBER, "") } catch (_: Exception) { null },
                try { sharedPreferences.getString(KEY_PENDING_SMS_TEXT, "") } catch (_: Exception) { null },
                try { sharedPreferences.getLong(KEY_PENDING_SMS_AT, 0L) } catch (_: Exception) { 0L },
                try { sharedPreferences.getString(KEY_PENDING_SMS_OWNER, "") } catch (_: Exception) { null }
            )
        }
    }

    // idMax >= 0 ikut menulis jangkar sapuan #2020 dalam
    // commit yang sama; pasangan (0, 0) adalah reset penuh
    // dan selalu menolkan jangkar juga, apa pun idMax-nya.
    // Jangkar tak pernah mundur (#2022): nilai terbit =
    // jangkarTakMundur(tersimpan, idMax).
    fun setSmsCursorSync(id: Long, timestamp: Long = 0L, idMax: Long = -1L): Boolean {
        return commitWithRetry { editor ->
            editor.putLong(KEY_LAST_SMS_ID, id)
            if (timestamp > 0L) editor.putLong(KEY_LAST_SMS_TIMESTAMP, timestamp)
            if (id == 0L && timestamp == 0L) editor.putLong(KEY_LAST_SMS_ID_MAX, 0L)
            else if (idMax >= 0L) editor.putLong(KEY_LAST_SMS_ID_MAX, com.redeye.parentalmonitor.utils.CursorAdvance.jangkarTakMundur(lastSmsIdMax, idMax))
            editor
        }
    }

    // idMax >= 0 ikut menulis jangkar sapuan #2012 dalam
    // commit yang sama; pasangan (0, 0) adalah reset penuh
    // dan selalu menolkan jangkar juga, apa pun idMax-nya.
    // Jangkar tak pernah mundur (#2022): nilai terbit =
    // jangkarTakMundur(tersimpan, idMax).
    fun setCallCursorSync(timestamp: Long, id: Long, idMax: Long = -1L): Boolean {
        return commitWithRetry { editor ->
            editor.putLong(KEY_LAST_CALL_TIMESTAMP, timestamp).putLong(KEY_LAST_CALL_ID, id)
            if (timestamp == 0L && id == 0L) editor.putLong(KEY_LAST_CALL_ID_MAX, 0L)
            else if (idMax >= 0L) editor.putLong(KEY_LAST_CALL_ID_MAX, com.redeye.parentalmonitor.utils.CursorAdvance.jangkarTakMundur(lastCallIdMax, idMax))
            editor
        }
    }

    fun resetSmsCursorSync(): Boolean {
        return commitWithRetry { it.putLong(KEY_LAST_SMS_ID, 0L).putLong(KEY_LAST_SMS_TIMESTAMP, 0L).putLong(KEY_LAST_SMS_ID_MAX, 0L) }
    }

    fun resetCallCursorSync(): Boolean {
        return commitWithRetry { it.putLong(KEY_LAST_CALL_TIMESTAMP, 0L).putLong(KEY_LAST_CALL_ID, 0L).putLong(KEY_LAST_CALL_ID_MAX, 0L) }
    }

    fun setLastSmsSendAtSync(now: Long): Boolean {
        return commitWithRetry { it.putLong(KEY_LAST_SMS_SEND_AT, now) }
    }

    private fun bumpCredentialGeneration(editor: android.content.SharedPreferences.Editor) {
        editor.putLong(KEY_CREDENTIAL_GENERATION, credentialGeneration + 1)
    }

    private fun putCredentialState(editor: android.content.SharedPreferences.Editor, newToken: String, newChatId: String) {
        val tokenChanged = try { newToken != botToken } catch (_: Exception) { true }
        val chatChanged = try { newChatId != chatId } catch (_: Exception) { true }
        val rencana = com.redeye.parentalmonitor.utils.CredentialGates.rencanaReset(tokenChanged, chatChanged)
        if (rencana.resetTurunan) {
            editor.putString(KEY_COMMANDS_TOKEN_HASH, "")
            editor.putString(KEY_OWNER_PAIR_CODE, "")
            // Audit 2305 (residu #2292/#875): username bot milik
            // token LAMA ikut dikosongkan di commit yang sama
            // dengan tulis token — bukan bergantung pada listener
            // MonitoringService (hanya hidup saat layanan jalan)
            // atau pada simpanUsernameBotTeruji di Setup (commit
            // kedua sesudah commit token, jadi mati proses di
            // antaranya menyisakan username era lama untuk token
            // baru dan gerbang belajar getMe yang hanya jalan bila
            // kosong tak pernah terisi ulang; sekelas #2293).
            // Hanya bila token berubah: ganti chat saja memakai
            // bot yang sama, jadi username-nya tetap sah.
            if (rencana.kosongkanUsername) editor.putString(KEY_BOT_USERNAME, "")
            editor.remove(KEY_LAST_UPDATE_ID)
            bumpCredentialGeneration(editor)
            editor.remove(KEY_INITIAL_SYNC_DONE)
            editor.putLong(KEY_LAST_SMS_ID, 0L)
            editor.putLong(KEY_LAST_SMS_TIMESTAMP, 0L)
            editor.putLong(KEY_LAST_SMS_ID_MAX, 0L)
            editor.putLong(KEY_LAST_CALL_TIMESTAMP, 0L)
            editor.putLong(KEY_LAST_CALL_ID, 0L)
            editor.putLong(KEY_LAST_CALL_ID_MAX, 0L)
            editor.putLong(KEY_OWNER_ID, 0L)
        }
        editor.putString(KEY_CRED_ERROR, "")
        editor.putLong(KEY_CRED_ERROR_AT, 0L)
        editor.putLong(KEY_CRED_ERROR_ELAPSED, 0L)
    }

    // Varian CAS untuk adopsi migrasi (issue #1377): Chat ID
    // hanya diganti bila isinya masih persis chat yang dipakai
    // kiriman yang memicu migrasi. Respons migrate_to_chat_id
    // yang basi — tiba sesudah pemilik mengganti kredensial —
    // ditolak di sini, bukan menimpa kredensial baru secara
    // senyap dan persisten.
    fun setChatIdIfCurrentSync(expectedChatId: String, newChatId: String): Boolean {
        return try {
            synchronized(credentialLock) {
                if (chatId != expectedChatId) return@synchronized false
                // Audit 2268: adopsi migrasi membatalkan catatan
                // restore tertahan dalam commit yang sama — sama
                // seperti adoptOwnerChatSync (Audit 2255) dan
                // saveCredentials (issue #1600). Tanpa ini restore
                // yang sudah dikonfirmasi membawa chat lama dan
                // bila diterapkan sesudah migrasi ia menimpa chat
                // hasil migrasi dengan chat yang sudah mati.
                // Epoch TIDAK dinaikkan di sini: rantai terapkan
                // (pemeriksa startup) hanya membaca catatan
                // persisten, dan epoch dalam-memori hanya bisa
                // naik dari MonitoringService — pemanggil jalur
                // ini (layanan, worker, CrashReporter) tak
                // menjangkaunya.
                // Penanda error kredensial ikut dibersihkan
                // dalam commit yang sama (issue #2385, pola
                // adoptOwnerChatSync): mati proses antar
                // commit pemanggil dulu menyisakan blokir
                // auth menempel chat migrasi yang sehat.
                val editor = sharedPreferences.edit().putString(KEY_CHAT_ID, newChatId)
                    .putString(KEY_CRED_ERROR, "")
                    .putLong(KEY_CRED_ERROR_AT, 0L)
                    .putLong(KEY_CRED_ERROR_ELAPSED, 0L)
                    .putString(KEY_RESTORE_CONFIRMED_JSON, "")
                    .putLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
                if (newChatId != chatId) bumpCredentialGeneration(editor)
                editor.commit()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun saveCredentials(newToken: String, newChatId: String, newSyncInterval: Int, newCameraInterval: Int, ownerIdOverride: Long? = null, newAccessPin: String? = null): Boolean {
        if (!storageEncrypted) {
            val upgraded = try { upgradeToPersistent() } catch (_: Exception) { false }
            if (!upgraded || !storageEncrypted) return false
        }
        return synchronized(credentialLock) {
            try {
                val editor = sharedPreferences.edit()
                putCredentialState(editor, newToken, newChatId)
                if (ownerIdOverride != null) {
                    editor.putLong(KEY_OWNER_ID, ownerIdOverride)
                    if (ownerIdOverride != ownerUserId) bumpCredentialGeneration(editor)
                }
                editor.putString(KEY_BOT_TOKEN, newToken)
                editor.putString(KEY_CHAT_ID, newChatId)
                editor.putInt(KEY_SYNC_INTERVAL, newSyncInterval)
                editor.putInt(KEY_CAMERA_INTERVAL, newCameraInterval)
                if (newAccessPin != null) {
                    // PIN disimpan sebagai hash (issue #2248):
                    // plaintext di-hash, hash yang sudah jadi
                    // diteruskan; hash yang gagal menggagalkan
                    // seluruh simpan agar PIN lama tak hilang
                    // diam-diam diganti kosong.
                    val pinToStore = com.redeye.parentalmonitor.utils.AccessPin.forStorage(newAccessPin)
                    if (newAccessPin.isNotEmpty() && pinToStore.isEmpty()) return@synchronized false
                    // Audit 2265: PIN berubah dideteksi lewat
                    // verify, bukan banding string — plaintext
                    // tak pernah sama dengan hash tersimpan.
                    if (com.redeye.parentalmonitor.utils.AccessPin.isChanged(accessPin, newAccessPin)) {
                        bumpCredentialGeneration(editor)
                        // PIN berubah ikut memutar kode
                        // pasangan (issue #2091): tautan
                        // pasangan yang dicetak sebelum PIN
                        // ada/berubah tidak boleh tetap
                        // menyelesaikan pairing tanpa PIN
                        // baru -- putCredentialState hanya
                        // mengosongkannya bila token/chat
                        // berubah, jadi perubahan PIN saja
                        // harus mengosongkannya di sini, di
                        // editor yang sama.
                        editor.putString(KEY_OWNER_PAIR_CODE, "")
                        editor.putLong(KEY_OWNER_PAIR_AT, 0L)
                    }
                    editor.putString(KEY_ACCESS_PIN, pinToStore)
                }
                // Simpan kredensial membatalkan catatan
                // restore tertahan (issue #1600): cadangan
                // terkonfirmasi via Telegram tidak boleh
                // bangkit menimpa kredensial yang baru
                // dipilih pemilik di perangkat ini. Jalur
                // penerapan Telegram sudah mengklaim
                // (mengosongkan) catatannya sebelum sampai
                // ke sini, jadi di sana ini no-op.
                editor.putString(KEY_RESTORE_CONFIRMED_JSON, "")
                editor.putLong(KEY_RESTORE_CONFIRMED_DEADLINE, 0L)
                synchronized(pairCodeLock) { editor.commit() }
            } catch (_: Exception) {
                false
            }
        }
    }

    fun setMonitoringActive(active: Boolean): Boolean {
        val editor = sharedPreferences.edit()
        editor.putBoolean(KEY_MONITORING_ENABLED, active)
        if (active) {
            editor.putBoolean(KEY_USER_DISABLED, false)
            editor.putBoolean(KEY_USER_CONSENTED, true)
            editor.putBoolean(KEY_MONITORING_PAUSED, false)
            editor.putLong(KEY_PHOTO_PAUSED_UNTIL, 0L)
            editor.putLong(KEY_PHOTO_PAUSED_ELAPSED_UNTIL, 0L)
            editor.putInt(KEY_PHOTO_PAUSE_SOURCE, 0)
        } else {
            editor.putBoolean(KEY_USER_DISABLED, true)
        }
        return commitGuarded(editor)
    }

private class MemoryPrefs : SharedPreferences {
    private val data = java.util.concurrent.ConcurrentHashMap<String, Any?>()
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
    // Kunci yang dihapus selama mode volatile (issue
    // #2253): upgrade menggabung isi store persisten
    // lama, jadi penghapusan yang tak tercatat bangkit
    // lagi dari sana. Dicatat di apply() agar upgrade
    // bisa menghormatinya; tulis ulang sesudah hapus
    // mengeluarkan kunci dari daftar (penghapusan yang
    // dibatalkan bukan penghapusan).
    private val removedKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    // Iterasi synchronizedSet wajib memegang monitornya
    // (issue #2384): HashSet(removedKeys) telanjang bisa
    // CME saat penulis prefs bersamaan mengubah himpunan,
    // dan pemanggil menelannya menjadi "tak ada
    // penghapusan" — rahasia terhapus bangkit dari store
    // lama saat upgrade.
    fun removedKeysSnapshot(): Set<String> = synchronized(removedKeys) { HashSet(removedKeys) }
    override fun getAll(): Map<String, *> = HashMap(data)
    override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? {
        @Suppress("UNCHECKED_CAST")
        val stored = data[key] as? Set<String>
        return if (stored != null) HashSet(stored) else defValues
    }
    override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
    override fun contains(key: String): Boolean = data.containsKey(key)
    override fun edit(): SharedPreferences.Editor = MemoryEditor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners.add(listener) }
    }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners.remove(listener) }
    }
    private inner class MemoryEditor : SharedPreferences.Editor {
        private val pending = HashMap<String, Any?>()
        private var clearAll = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putStringSet(key: String, values: Set<String>?): SharedPreferences.Editor = apply { pending[key] = if (values != null) HashSet(values) else null }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            // Kunci yang hilang karena clear() ikut diberitahu
            // ke listener (issue #1181): sebelumnya hanya kunci
            // pending yang diumumkan sehingga pendengar
            // kredensial melewatkan penghapusan massal — kontrak
            // SharedPreferences menuntut pemberitahuan itu.
            val clearedKeys = if (clearAll) HashSet(data.keys) else emptySet()
            if (clearAll) data.clear()
            for ((k, v) in pending) {
                if (v == null) data.remove(k) else data[k] = v
            }
            // Catat penghapusan bersih (issue #2253):
            // clear() menghapus semua kunci saat itu, lalu
            // tiap entri pending: null berarti hapus,
            // non-null berarti tulis (membatalkan hapus
            // sebelumnya atas kunci yang sama).
            if (clearAll) removedKeys.addAll(clearedKeys)
            for ((k, v) in pending) {
                if (v == null) removedKeys.add(k) else removedKeys.remove(k)
            }
            val changed = HashSet(pending.keys)
            changed.addAll(clearedKeys)
            pending.clear()
            clearAll = false
            val copy = synchronized(listeners) { ArrayList(listeners) }
            for (l in copy) {
                for (k in changed) {
                    try { l.onSharedPreferenceChanged(this@MemoryPrefs, k) } catch (_: Exception) { }
                }
            }
        }
    }
}
}
