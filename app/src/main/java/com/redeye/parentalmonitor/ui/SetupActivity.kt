package com.redeye.parentalmonitor.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.data.MessageQueue
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.utils.AccessPin
import com.redeye.parentalmonitor.utils.MessageScheduler
import com.redeye.parentalmonitor.utils.Html
import com.redeye.parentalmonitor.utils.NetworkUtils
import com.redeye.parentalmonitor.network.TelegramMessage
import com.redeye.parentalmonitor.receiver.AdminReceiver
import com.redeye.parentalmonitor.service.MonitoringService
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import com.redeye.parentalmonitor.utils.ServiceStart

class SetupActivity : AppCompatActivity() {

    // Sentuhan pertama getter ini bisa membangun instance (buka
    // penyimpanan terenkripsi = disk + KeyStore), dan penangan ketuk
    // memanggilnya sinkron di benang utama — ketegangan yang dicatat
    // issue #1230 terhadap aturan berkas ini sendiri (#1143). Sisa
    // risikonya DITERIMA secara sadar: pemuat onCreate menghangatkan
    // instance di benang IO sejak layar dibuat (ketuk nyata selalu
    // datang sesudah tata letak tampil), dampak terburuknya jank
    // satu kali di perangkat kelas bawah tanpa risiko data, dan
    // mengubah semua penangan ketuk jadi asinkron berarti merombak
    // model interaksi seluruh layar demi dugaan itu.
    private val prefs: PreferencesManager
        get() = PreferencesManager.peekInstance() ?: PreferencesManager.getInstance(this)
    private lateinit var botTokenInput: TextInputEditText
    private lateinit var chatIdInput: TextInputEditText
    private lateinit var accessPinInput: TextInputEditText
    private lateinit var syncIntervalInput: TextInputEditText
    private lateinit var cameraIntervalInput: TextInputEditText
    private lateinit var statusText: TextView
    private lateinit var toggleButton: MaterialButton
    private lateinit var permissionButton: MaterialButton
    private lateinit var notifButton: MaterialButton
    private lateinit var shotButton: MaterialButton
    private lateinit var a11yButton: MaterialButton
    private var testJob: kotlinx.coroutines.Job? = null
    private val startGuard = Any()
    private var startingMonitoring = false
    private var lastNotifToggleAt = 0L
    // Username bot dari getMe terakhir yang terverifikasi di sesi
    // layar ini (issue #875): hanya DITAHAN di ingatan dulu dan baru
    // ditulis ke prefs bersamaan kredensial yang benar-benar
    // disimpan — menulisnya langsung saat uji membuat nama bot yang
    // tak jadi dipakai menempel permanen di prefs.
    private var usernameBotTeruji: String = ""
    // Token pasangan usernameBotTeruji (issue #1611):
    // username hanya boleh ditulis ke prefs bila token
    // yang baru disimpan adalah token yang menghasilkannya.
    private var tokenBotTeruji: String = ""
    // Kunci pasangan teruji (issue #2160): verifikasi bisa
    // berjalan bersamaan dari jalur simpan dan jalur tes;
    // tulis/baca pasangan username+token wajib atomik agar
    // tak terbentuk pasangan campur (username token B +
    // token A) yang justru lolos penjaga ikatan #1611.
    private val terujiLock = Any()
    private val testSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val statusSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private var statusJob: kotlinx.coroutines.Job? = null
    private val configMutex = kotlinx.coroutines.sync.Mutex()
    private val ioExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
    // Blob cadangan mengikuti preseden yang sama
    // (issue #1485): teks sandi token+PIN tak lagi
    // ditulis ke Bundle saved-state (#1305 menahan
    // token & PIN dari Bundle; blob adalah wadah
    // ketiganya sekaligus).
    private var pendingBackupBlob: String?
        get() = BackupBlobHolder.value
        set(value) {
            BackupBlobHolder.value = value
        }
    private var pendingRestoreOwnerId = 0L
    // Token impor hidup di holder pendamping proses seperti
    // PIN (issue #1305): selamat dari buat-ulang aktivitas
    // tanpa pernah menyentuh Bundle saved-state.
    private var pendingRestoreToken: String
        get() = RestoreTokenHolder.value
        set(value) {
            RestoreTokenHolder.value = value
        }
    private var pendingRestoreChatId = ""
    private var pendingRestorePinExpected = false
    private var pendingRestoreAccessPin: String
        get() = RestorePinHolder.value
        set(value) {
            RestorePinHolder.value = value
        }
    private var fieldsLoaded = false
    private var loadedConfigured = false
    private var loadedSyncInterval = com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL
    private var loadedCameraInterval = 1

    private val backupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val blob = pendingBackupBlob
        pendingBackupBlob = null
        if (uri == null) return@registerForActivityResult
        if (blob == null) {
            Toast.makeText(this, getString(R.string.backup_fail), Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val ok = try {
                val out = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("openOutputStream null")
                out.use { it.write(blob.toByteArray(Charsets.UTF_8)) }
                true
            } catch (_: Exception) {
                false
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                Toast.makeText(this@SetupActivity, getString(if (ok) R.string.backup_done else R.string.backup_fail), Toast.LENGTH_LONG).show()
            }
        }
    }

    private val restoreLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val text = readBackupText(uri)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                // Impor membatalkan simpan/tes terbang
                // (issue #1464): pola yang sama dengan jalur
                // hapus — tanpa kenaikan generasi ini,
                // penyelesaian simpan lama lolos penjaga,
                // memanggil clearPendingRestore() dan menimpa
                // kolom impor dengan masker.
                try { saveSeq.incrementAndGet() } catch (_: Exception) { }
                try { testSeq.incrementAndGet() } catch (_: Exception) { }
                if (text.isNullOrBlank()) {
                    Toast.makeText(this@SetupActivity, getString(R.string.restore_bad), Toast.LENGTH_LONG).show()
                    return@withContext
                }
                if (!com.redeye.parentalmonitor.utils.SettingsBackup.looksStructurallyValid(text)) {
                    Toast.makeText(this@SetupActivity, getString(R.string.restore_bad), Toast.LENGTH_LONG).show()
                    return@withContext
                }
                askPin(getString(R.string.restore_pin_title), false) { pin ->
                    if (pin == null) return@askPin
                    if (com.redeye.parentalmonitor.utils.RestorePinGate.locked(try { prefs.restorePinLockoutUntil } catch (_: Exception) { 0L }, System.currentTimeMillis(), try { prefs.restorePinLockoutElapsedStart } catch (_: Exception) { 0L }, android.os.SystemClock.elapsedRealtime())) {
                        Toast.makeText(this@SetupActivity, getString(R.string.restore_pin_locked), Toast.LENGTH_LONG).show()
                        return@askPin
                    }
                    lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
                        val data = try {
                            com.redeye.parentalmonitor.utils.SettingsBackup.import(text, pin)
                        } catch (_: Exception) {
                            null
                        }
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            if (data == null) {
                                // Cermin jalur Telegram (issue #873):
                                // percobaan identik tak dihitung ulang.
                                val (_, _, counted) = prefs.registerRestorePinFailure(text, pin)
                                if (!counted) {
                                    Toast.makeText(this@SetupActivity, getString(R.string.restore_same_attempt), Toast.LENGTH_LONG).show()
                                    return@withContext
                                }
                                Toast.makeText(this@SetupActivity, getString(R.string.restore_bad), Toast.LENGTH_LONG).show()
                                return@withContext
                            }
                            prefs.resetRestorePinGate()
                            try {
                                botTokenInput.setText(data.token)
                                chatIdInput.setText(data.chatId)
                                syncIntervalInput.setText(data.syncInterval.toString())
                                cameraIntervalInput.setText(data.cameraInterval.toString())
                                pendingRestoreOwnerId = data.ownerId
                                pendingRestoreToken = data.token
                                pendingRestoreChatId = data.chatId
                                pendingRestoreAccessPin = data.accessPin
                                pendingRestorePinExpected = data.accessPin.isNotEmpty()
                                if (data.accessPin.isNotEmpty()) accessPinInput.setText(STORED_MASK)
                            } catch (_: Exception) {
                            }
                            Toast.makeText(this@SetupActivity, getString(R.string.restore_done), Toast.LENGTH_LONG).show()
                            // Tanda #1559 juga dilaporkan di
                            // permukaan lokal (issue #1604):
                            // jalur Telegram sudah, Setup dulu
                            // mengabaikan keduanya.
                            if (data.newerVersion) {
                                Toast.makeText(this@SetupActivity, getString(R.string.restore_newer_warn), Toast.LENGTH_LONG).show()
                            }
                            if (data.pinDropped) {
                                Toast.makeText(this@SetupActivity, getString(R.string.restore_pin_dropped_warn), Toast.LENGTH_LONG).show()
                            }
                            if (data.legacy) {
                                // Format warisan lemah (issue #1169):
                                // blob bocor bisa ditebak luring, jadi
                                // kredensial hasil impor harus dirotasi.
                                Toast.makeText(this@SetupActivity, getString(R.string.restore_legacy_warn), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        }
    }

    private val requiredPermissions: Array<String>
        get() = com.redeye.parentalmonitor.utils.AppPermissions.requiredPermissions

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        try {
            if (result.entries.any { !it.value && it.key != Manifest.permission.POST_NOTIFICATIONS && !com.redeye.parentalmonitor.utils.AppPermissions.isOptional(it.key) && !shouldShowRequestPermissionRationale(it.key) }) {
                Toast.makeText(this, getString(R.string.setup_open_settings), Toast.LENGTH_LONG).show()
                openAppSettings()
            }
        } catch (_: Exception) {
        }
        val fine = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if ((fine || coarse) && !com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Toast.makeText(this, getString(R.string.setup_bg_request), Toast.LENGTH_LONG).show()
                openAppSettings()
            } else {
                try {
                    backgroundPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } catch (_: Exception) {
                }
            }
        }
        updateStatus()
    }

    private val backgroundPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        try {
            if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                Toast.makeText(this, getString(R.string.setup_open_settings), Toast.LENGTH_LONG).show()
                openAppSettings()
            }
        } catch (_: Exception) {
        }
        updateStatus()
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        try {
            updateStatus()
        } catch (_: Exception) {
        }
    }

    private val deviceAdminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            Toast.makeText(this, getString(R.string.setup_admin_ok), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.setup_admin_denied), Toast.LENGTH_SHORT).show()
        }
        updateStatus()
    }

    private val shotRequestBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pairingLinkBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    // Penjaga dialog PIN bersama (issue #1613): satu
    // dialog verifikasi PIN akses pada satu waktu.
    private val pinGateBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        try { shotRequestBusy.set(false) } catch (_: Exception) { }
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            try { com.redeye.parentalmonitor.utils.ScreenCapture.grant(res.resultCode, data) } catch (_: Exception) { }
            Toast.makeText(this, getString(R.string.setup_shot_ok), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.setup_shot_denied), Toast.LENGTH_SHORT).show()
        }
        try { updateStatus() } catch (_: Exception) { }
    }

    companion object {
        private val persistScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        // Jatah bangun-ulang dari halaman Setup (issue #1124).
        private val setupReviveAt = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile
        private var saveJob: kotlinx.coroutines.Job? = null
        private val saveSeq = java.util.concurrent.atomic.AtomicInteger(0)
        private const val STORED_MASK = "••••••••"
        private val TOKEN_REGEX = Regex("^[0-9]+:[A-Za-z0-9_-]{35,}$")
        private val CHAT_ID_REGEX = Regex("^-?[0-9]+$")
        private val USERNAME_REGEX = Regex("^@[A-Za-z0-9_]{5,32}$")
        private const val MIN_BACKUP_PIN = 10
        private const val MIN_RESTORE_PIN = 4
        private const val MAX_BACKUP_BYTES = 1_000_000L
        private const val STATE_RESTORE_OWNER = "state_restore_owner"
        private const val STATE_RESTORE_PIN = "state_restore_pin"
        private const val STATE_RESTORE_CHAT = "state_restore_chat"

        private object RestorePinHolder {
            @Volatile
            var value: String = ""
        }

        private object RestoreTokenHolder {
            @Volatile
            var value: String = ""
        }

        private object BackupBlobHolder {
            @Volatile
            var value: String? = null
        }
    }

    private fun isChatIdValid(chatId: String): Boolean {
        if (chatId.matches(USERNAME_REGEX)) return true
        if (!chatId.matches(CHAT_ID_REGEX)) return false
        val v = chatId.toLongOrNull() ?: return false
        if (v == 0L) return false
        return chatId.trimStart('-').length >= 4
    }

    private fun resolveStored(raw: String, stored: String): String {
        return if (raw == STORED_MASK) stored else raw
    }

    private data class CredentialInput(
        val token: String,
        val chatId: String,
        val storedToken: String,
        val storedChatId: String
    )

    private suspend fun resolveCredentialInput(rawToken: String, rawChat: String): CredentialInput? {
        val storedToken = try { prefs.botToken } catch (_: Exception) { "" }
        val storedChatId = try { prefs.chatId } catch (_: Exception) { "" }
        val token = resolveStored(rawToken, storedToken)
        val chatId = resolveStored(rawChat, storedChatId)
        if (token.isEmpty() || chatId.isEmpty()) {
            showToast(R.string.setup_fill_all, Toast.LENGTH_SHORT)
            return null
        }
        if (!token.matches(TOKEN_REGEX)) {
            showToast(R.string.setup_bad_token, Toast.LENGTH_SHORT)
            return null
        }
        if (!isChatIdValid(chatId)) {
            showToast(R.string.setup_bad_chat, Toast.LENGTH_SHORT)
            return null
        }
        return CredentialInput(token, chatId, storedToken, storedChatId)
    }

    private suspend fun showToast(resId: Int, duration: Int) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            Toast.makeText(this@SetupActivity, getString(resId), duration).show()
        }
    }

    private sealed class VerifyOutcome {
        data class Success(val effectiveChatId: String) : VerifyOutcome()
        data class HttpError(val code: Int, val fromGetMe: Boolean) : VerifyOutcome()
        data class Error(val detail: String) : VerifyOutcome()
        object Stale : VerifyOutcome()
    }

    // Badan error respons yang tak dibaca ditutup agar
    // koneksinya kembali ke pool bersama (issue #1352,
    // keluarga #950/#1337).
    private suspend fun verifyCredentials(token: String, chatId: String, isStale: () -> Boolean): VerifyOutcome {
        return try {
            val meResp = TelegramClient.api.getMe("https://api.telegram.org/bot" + token + "/getMe")
            if (isStale()) return VerifyOutcome.Stale
            if (!meResp.isSuccessful || meResp.body()?.ok != true) {
                val code = meResp.code()
                NetworkUtils.tutupBadanError(meResp)
                return VerifyOutcome.HttpError(code, true)
            }
            // Username bot yang terverifikasi (issue #843) dipakai
            // layanan untuk mengenali perintah @BotLain — tetapi di
            // sini hanya ditahan di ingatan (issue #875): token ini
            // mungkin hanya diuji dan tak jadi disimpan, sedangkan
            // penulisan langsung ke prefs tak pernah dikoreksi
            // layanan sehingga nama bot asing menempel permanen.
            // Persistensi terjadi di simpanUsernameBotTeruji() pada
            // jalur simpan yang benar-benar menyimpan kredensial ini.
            var botUsername = ""
            var botId = 0L
            try {
                val meObj = meResp.body()?.result?.asJsonObject
                botUsername = meObj?.get("username")?.asString.orEmpty()
                botId = meObj?.get("id")?.asLong ?: 0L
                if (botUsername.isNotEmpty()) {
                    synchronized(terujiLock) {
                        usernameBotTeruji = botUsername
                        tokenBotTeruji = token
                    }
                }
            } catch (_: Exception) {
            }
            val enc = try { java.net.URLEncoder.encode(chatId, "UTF-8") } catch (_: Exception) { chatId }
            val chatResp = TelegramClient.api.getChat("https://api.telegram.org/bot" + token + "/getChat?chat_id=" + enc)
            if (isStale()) return VerifyOutcome.Stale
            if (!chatResp.isSuccessful || chatResp.body()?.ok != true) {
                val code = chatResp.code()
                NetworkUtils.tutupBadanError(chatResp)
                return VerifyOutcome.HttpError(code, false)
            }
            var effectiveChat = chatId
            if (effectiveChat.startsWith("@")) {
                val resolved = try { chatResp.body()?.result?.asJsonObject?.get("id")?.asLong?.toString().orEmpty() } catch (_: Exception) { "" }
                if (resolved.isNotEmpty() && resolved != "0") effectiveChat = resolved
            }
            // Keanggotaan bot di chat tujuan (issue #872): getChat
            // atas chat publik berhasil TANPA bot menjadi anggota,
            // jadi token bot lain + @channelpublik sebelumnya lulus
            // "berhasil" walau laporan tak akan pernah terkirim ke
            // sana. Chat privat dikecualikan (tak ada konsep anggota).
            // Panggilan pemeriksanya yang gagal tidak menggagalkan —
            // hanya jawaban definitif bukan-anggota yang menolak.
            try {
                val chatType = chatResp.body()?.result?.asJsonObject?.get("type")?.asString.orEmpty()
                if (botId > 0L && chatType.isNotEmpty() && chatType != "private") {
                    val encChat = try { java.net.URLEncoder.encode(effectiveChat, "UTF-8") } catch (_: Exception) { effectiveChat }
                    val memResp = TelegramClient.api.getChatMember("https://api.telegram.org/bot" + token + "/getChatMember?chat_id=" + encChat + "&user_id=" + botId)
                    if (isStale()) return VerifyOutcome.Stale
                    if (memResp.isSuccessful && memResp.body()?.ok == true) {
                        val memObj = memResp.body()?.result?.asJsonObject
                        val status = memObj?.get("status")?.asString.orEmpty()
                        val isMember = memObj?.get("is_member")?.asBoolean ?: true
                        // Anggota restricted wajib boleh MENGIRIM
                        // (issue #1612): bot yang dibisukan admin
                        // lulus is_member tetapi semua laporannya
                        // ditolak Telegram — tes tak boleh menyebut
                        // itu 'terhubung'. Medan absen = bawaan
                        // lama (dianggap boleh).
                        val bolehKirim = memObj?.get("can_send_messages")?.asBoolean ?: true
                        val anggota = status == "member" || status == "administrator" ||
                            status == "creator" || (status == "restricted" && isMember && bolehKirim)
                        if (!anggota) {
                            val namaBot = if (botUsername.isNotEmpty()) "@" + botUsername else getString(R.string.setup_test_this_bot)
                            return VerifyOutcome.Error(getString(R.string.setup_test_not_member, namaBot))
                        }
                    }
                    if (!memResp.isSuccessful) NetworkUtils.tutupBadanError(memResp)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            VerifyOutcome.Success(effectiveChat)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Pengecualian jaringan tampil sebagai teks
            // ramah (issue #1615): pesan host mentah
            // berbahasa Inggris ('Unable to resolve host
            // ...') dulu bocor mentah ke toast pengguna
            // Indonesia karena konsumen hanya memakai
            // teks ramah bila rinciannya KOSONG. Rincian
            // dikosongkan untuk keluarga IOException —
            // konsumen menggantinya dengan teks
            // 'tak ada jaringan' yang sudah ada.
            if (e is java.io.IOException) VerifyOutcome.Error("") else VerifyOutcome.Error(redactToken(e.message))
        }
    }

    // Tulis username bot teruji ke prefs (issue #875): dipanggil
    // HANYA dari jalur yang baru saja berhasil menyimpan kredensial
    // milik bot itu, agar nama di prefs selalu milik token tersimpan.
    private fun simpanUsernameBotTeruji(tokenTersimpan: String) {
        val (u, tokenPasangan) = synchronized(terujiLock) { usernameBotTeruji to tokenBotTeruji }
        // Ikatan token (issue #1611): cabang simpan luring
        // mencapai fungsi ini walau verifikasi token yang
        // disimpan GAGAL — tanpa ikatan, username basi
        // milik token lain yang diuji lebih dulu di sesi
        // layar yang sama tertulis permanen untuk token
        // tersimpan dan layanan salah memilah perintah
        // beralamat @Bot (#843) tanpa koreksi diri.
        if (u.isNotEmpty() && tokenPasangan.isNotEmpty() && tokenPasangan == tokenTersimpan) {
            try { prefs.botUsername = u } catch (_: Exception) { }
        }
    }

    private fun redactToken(value: String?): String {
        val raw = value ?: return ""
        if (raw.isEmpty()) return ""
        val secrets = mutableSetOf<String>()
        try {
            prefs.botToken.takeIf { it.isNotEmpty() }?.let { secrets.add(it) }
        } catch (_: Exception) {
        }
        try {
            prefs.chatId.takeIf { it.isNotEmpty() }?.let { secrets.add(it) }
        } catch (_: Exception) {
        }
        try {
            prefs.accessPin.takeIf { it.isNotEmpty() }?.let { secrets.add(it) }
        } catch (_: Exception) {
        }
        if (::botTokenInput.isInitialized) {
            val typed = botTokenInput.text?.toString()?.trim().orEmpty()
            if (typed.isNotEmpty() && typed != STORED_MASK) secrets.add(typed)
        }
        if (::chatIdInput.isInitialized) {
            val typedChat = chatIdInput.text?.toString()?.trim().orEmpty()
            if (typedChat.isNotEmpty() && typedChat != STORED_MASK) secrets.add(typedChat)
        }
        if (::accessPinInput.isInitialized) {
            val typedPin = accessPinInput.text?.toString()?.trim().orEmpty()
            if (typedPin.isNotEmpty() && typedPin != STORED_MASK) secrets.add(typedPin)
        }
        return com.redeye.parentalmonitor.utils.Redact.token(raw, *secrets.toTypedArray())
    }

    private fun hasForegroundLocation(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun requestLocationPermissions() {
        if (!hasAllPermissions()) {
            permissionLauncher.launch(requiredPermissions)
            return
        }
        if (!com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this)) {
            requestBackgroundLocation()
            return
        }
        Toast.makeText(this, getString(R.string.setup_bg_granted), Toast.LENGTH_SHORT).show()
    }

    private fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Toast.makeText(this, getString(R.string.setup_bg_request), Toast.LENGTH_LONG).show()
            openAppSettings()
            return
        }
        try {
            backgroundPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } catch (_: Exception) {
            openAppSettings()
        }
    }

    private fun openAppSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_setup)

        // Tepi-ke-tepi dipaksakan bagi aplikasi target
        // SDK 35+ sejak Android 15 dan opt-out tema
        // diabaikan untuk target 36 di Android 16
        // (issue #1709): tanpa penanganan insets isi
        // digambar menembus bar sistem dan baris tombol
        // terbawah bisa tertutup gesture bar. Beri
        // bantalan bar sistem pada akar tampilan; hanya
        // API 35+ (di sana penegakannya berlaku), API
        // lebih lama tak berubah.
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            val akar = findViewById<android.view.View>(android.R.id.content)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(akar) { v, insets ->
                val bar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                v.setPadding(bar.left, bar.top, bar.right, bar.bottom)
                insets
            }
        }

        pendingRestoreOwnerId = savedInstanceState?.getLong(STATE_RESTORE_OWNER, 0L) ?: 0L
        pendingRestorePinExpected = savedInstanceState?.getBoolean(STATE_RESTORE_PIN, false) ?: false
        pendingRestoreChatId = savedInstanceState?.getString(STATE_RESTORE_CHAT) ?: ""
        if (savedInstanceState == null) {
            pendingRestoreAccessPin = ""
        }

        try {
            supportActionBar?.hide()
        } catch (_: Exception) {
        }

        botTokenInput = findViewById(R.id.setupBotTokenInput)
        chatIdInput = findViewById(R.id.setupChatIdInput)
        accessPinInput = findViewById(R.id.setupAccessPinInput)
        syncIntervalInput = findViewById(R.id.setupSyncIntervalInput)
        cameraIntervalInput = findViewById(R.id.setupCameraIntervalInput)
        statusText = findViewById(R.id.setupStatusText)
        toggleButton = findViewById(R.id.setupToggleButton)
        permissionButton = findViewById(R.id.setupPermissionButton)
        notifButton = findViewById(R.id.setupNotifButton)
        shotButton = findViewById(R.id.setupShotButton)
        a11yButton = findViewById(R.id.setupA11yButton)

        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            try {
                PreferencesManager.refreshInstance(this@SetupActivity)
            } catch (_: Exception) {
            }
            try {
                PreferencesManager.getInstance(this@SetupActivity)
            } catch (_: Exception) {
            }
            val tokenMasked = try { prefs.botToken.isNotEmpty() } catch (_: Exception) { false }
            val chatMasked = try { prefs.chatId.isNotEmpty() } catch (_: Exception) { false }
            val accessPinMasked = try { prefs.accessPin.isNotEmpty() } catch (_: Exception) { false }
            val syncVal = try { prefs.syncInterval.toString() } catch (_: Exception) { com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL.toString() }
            val camVal = try { prefs.cameraInterval.toString() } catch (_: Exception) { "1" }
            val configuredNow = try { prefs.isConfigured() } catch (_: Exception) { false }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                loadedConfigured = configuredNow
                loadedSyncInterval = syncVal.toIntOrNull() ?: com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL
                loadedCameraInterval = camVal.toIntOrNull() ?: 1
                try {
                    if (botTokenInput.text.toString().isEmpty() && tokenMasked) botTokenInput.setText(STORED_MASK)
                    if (chatIdInput.text.toString().isEmpty() && chatMasked) chatIdInput.setText(STORED_MASK)
                    if (accessPinInput.text.toString().isEmpty() && accessPinMasked) accessPinInput.setText(STORED_MASK)
                    if (syncIntervalInput.text.toString().isEmpty()) syncIntervalInput.setText(syncVal)
                    if (cameraIntervalInput.text.toString().isEmpty()) cameraIntervalInput.setText(camVal)
                } catch (_: Exception) {
                }
                fieldsLoaded = true
                try {
                    updateStatus()
                } catch (_: Exception) {
                }
            }
        }

        val saveButton = findViewById<MaterialButton>(R.id.setupSaveButton)
        saveButton.setOnClickListener { saveSettings() }
        saveButton.setOnLongClickListener {
            askClearCredentials()
            true
        }
        findViewById<MaterialButton>(R.id.setupTestButton).setOnClickListener { testConnection() }
        findViewById<MaterialButton>(R.id.setupBackupButton).setOnClickListener { backupSettings() }
        findViewById<MaterialButton>(R.id.setupRestoreButton).setOnClickListener {
            try {
                restoreLauncher.launch(arrayOf("application/octet-stream", "*/*"))
            } catch (_: Exception) {
            }
        }
        findViewById<MaterialButton>(R.id.setupHealthButton).setOnClickListener { showHealthDialog() }
        findViewById<MaterialButton>(R.id.setupPairLinkButton).setOnClickListener { copyPairingLink() }
        // Kode restore = faktor kedua /restore: dialog yang
        // menampilkan + menyalinnya digerbang PIN akses bila
        // terpasang (issue #1303) — sakelar mode ketat di
        // dialog induknya saja sudah digerbang (#766), jadi
        // kode mentahnya tak boleh lebih terbuka dari itu.
        findViewById<MaterialButton>(R.id.setupRestoreCodeButton).setOnClickListener { verifyStoredAccessPin { showRestoreCodeDialog() } }
        permissionButton.setOnClickListener {
            requestLocationPermissions()
        }
        findViewById<MaterialButton>(R.id.setupAdminButton).setOnClickListener { activateDeviceAdmin() }
        toggleButton.setOnClickListener { toggleMonitoring() }
        findViewById<MaterialButton>(R.id.setupBatteryButton).setOnClickListener { requestBatteryExemption() }
        findViewById<MaterialButton>(R.id.setupAntiKillButton).setOnClickListener { showAntiKillWizard() }
        findViewById<MaterialButton>(R.id.setupSelfCheckButton).setOnClickListener { startSelfCheck() }
        findViewById<MaterialButton>(R.id.setupUsageButton).setOnClickListener { com.redeye.parentalmonitor.utils.UsageAccess.openSettings(this) }
        findViewById<MaterialButton>(R.id.setupSendStatusButton).setOnClickListener { sendStatusNow() }
        notifButton.setOnClickListener { toggleNotifForwarding() }
        shotButton.setOnClickListener { requestScreenCapture() }
        a11yButton.setOnClickListener { openAccessibilitySettings() }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                val meta = getSharedPreferences("setup_meta", MODE_PRIVATE)
                if (!meta.getBoolean("notif_asked", false)) {
                    try { meta.edit().putBoolean("notif_asked", true).apply() } catch (_: Exception) { }
                    try { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) {
        }

        // updateStatus() TIDAK dipanggil langsung di sini
        // (issue #1092): onResume yang selalu mengikuti
        // onCreate memanggilnya, dan korutin pemuat memanggil
        // ulang sesudah field terisi — panggilan ketiga di
        // akhir onCreate dulu murni duplikat (±20 dekripsi +
        // ±25 cek izin untuk teks yang identik).
    }

    override fun onResume() {
        super.onResume()
        reviveMonitoringIfNeeded()
        updateStatus()
    }

    override fun onDestroy() {
        if (isFinishing) {
            try { pendingRestoreAccessPin = "" } catch (_: Exception) { }
            try { pendingRestoreToken = "" } catch (_: Exception) { }
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_RESTORE_OWNER, pendingRestoreOwnerId)
        outState.putBoolean(STATE_RESTORE_PIN, pendingRestorePinExpected)
        // Token bot hasil impor SENGAJA tak ditulis ke Bundle
        // (issue #1305): ia mengikuti preseden PIN impor yang
        // hanya hidup di holder memori — saved-state bisa
        // terekstrak dari perangkat terkompromi, sedangkan
        // token adalah kunci kendali bot. Sesudah aktivitas
        // dibuat ulang sistem, ikatan restore tertunda gugur
        // dan owner cukup mengimpor ulang berkas cadangan.
        outState.putString(STATE_RESTORE_CHAT, pendingRestoreChatId)
    }

    private fun reviveMonitoringIfNeeded() {
        // Layanan sehat tak perlu dibangunkan (issue #1124):
        // kembarannya di layanan notifikasi sudah memakai cek
        // berjalan + klaim jatah CAS 60 detik (#1104); situs ini
        // tertinggal — setiap onResume dan beberapa tombol
        // membayar rantai cek izin penuh + startForegroundService
        // yang dijawab layanan dengan siklus start penuh.
        try {
            if (com.redeye.parentalmonitor.service.MonitoringService.isRunning) return
        } catch (_: Exception) {
        }
        // Kelayakan MURAH dinilai SEBELUM klaim, di benang IO
        // (issue #1143 + #1155): dulu jatah dibakar panggilan
        // mana pun — onResume saat konfigurasi belum lengkap
        // (pasti tak layak) menghanguskan jatah, lalu simpan
        // sah <60 detik sesudahnya gagal membangunkan layanan
        // tanpa penjelasan. Penilaian pindah ke dalam launch
        // karena sentuhan pertama getter prefs bisa MEMBANGUN
        // instance (buka penyimpanan terenkripsi = disk +
        // KeyStore) — itu tak boleh sinkron di benang utama.
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val layakMurah = try {
                prefs.isMonitoringEnabled && prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring
            } catch (_: Exception) {
                false
            }
            if (!layakMurah) return@launch
            val nowRevive = android.os.SystemClock.elapsedRealtime()
            while (true) {
                val lastRevive = setupReviveAt.get()
                if (nowRevive - lastRevive < 60_000L) return@launch
                if (setupReviveAt.compareAndSet(lastRevive, nowRevive)) break
            }
            val shouldRevive = try {
                prefs.isMonitoringEnabled && prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring && hasAllPermissions() && com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this@SetupActivity)
            } catch (_: Exception) {
                false
            }
            if (!shouldRevive) return@launch
            try {
                val intent = Intent(this@SetupActivity, MonitoringService::class.java).apply {
                    action = MonitoringService.ACTION_START_MONITORING
                }
                try {
                    startForegroundService(intent)
                } catch (e: Exception) {
                    try { com.redeye.parentalmonitor.utils.MessageScheduler.scheduleBootRestart(this@SetupActivity) } catch (_: Exception) { }
                    throw e
                }
            } catch (_: Exception) {
                android.util.Log.w("SetupActivity", "Revive monitoring failed")
            }
        }
    }

    private fun askClearCredentials() {
        verifyStoredAccessPin { confirmClearCredentials() }
    }

    private fun verifyStoredAccessPin(action: () -> Unit) {
        // Satu dialog PIN pada satu waktu (issue #1613):
        // ketuk ganda pada Simpan (atau tombol sensitif
        // lain) selagi dialog PIN pertama terbuka dulu
        // menumpuk dialog kedua — gerbang seq simpan baru
        // menggigit SESUDAH gerbang PIN, jadi stack-nya
        // lolos. Panggilan kedua kini diabaikan selama
        // dialog pertama belum selesai; askPin menjamin
        // callback-nya terpanggil tepat satu kali di
        // semua jalan keluar, jadi penjaga selalu lepas.
        if (!pinGateBusy.compareAndSet(false, true)) return
        // Anggaran lockout SENDIRI untuk PIN akses (issue #767): rahasia
        // ini beda dari PIN cadangan, jadi kegagalan/keberhasilan restore
        // tak boleh mengunci atau mereset gerbang kredensial di sini.
        // Restore lokal dan jarak jauh tetap berbagi anggaran restore
        // karena keduanya memeriksa PIN cadangan yang sama.
        val storedPin = try { prefs.accessPin } catch (_: Exception) { "" }
        if (storedPin.isEmpty()) {
            try { action() } finally { pinGateBusy.set(false) }
            return
        }
        val lockUntil = try { prefs.accessPinLockoutUntil } catch (_: Exception) { 0L }
        if (com.redeye.parentalmonitor.utils.RestorePinGate.locked(lockUntil, System.currentTimeMillis(), try { prefs.accessPinLockoutElapsedStart } catch (_: Exception) { 0L }, android.os.SystemClock.elapsedRealtime())) {
            pinGateBusy.set(false)
            Toast.makeText(this, getString(R.string.restore_pin_locked), Toast.LENGTH_LONG).show()
            return
        }
        try {
            askPin(getString(R.string.setup_verify_pin_title), false) { pin ->
                try {
                    if (pin == null) return@askPin
                    if (!com.redeye.parentalmonitor.utils.AccessPin.verify(storedPin, pin)) {
                        val newLock = prefs.registerAccessPinFailure().second
                        Toast.makeText(this, getString(if (newLock > 0L) R.string.restore_pin_locked else R.string.setup_bad_access_pin), Toast.LENGTH_LONG).show()
                        return@askPin
                    }
                    prefs.resetAccessPinGate()
                    action()
                } finally {
                    pinGateBusy.set(false)
                }
            }
        } catch (e: Exception) {
            pinGateBusy.set(false)
            throw e
        }
    }

    private fun confirmClearCredentials() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.setup_clear_title))
            .setMessage(getString(R.string.setup_clear_text))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> clearCredentials() }
            .show()
    }

    private fun clearCredentials() {
        try { saveSeq.incrementAndGet() } catch (_: Exception) { }
        try { testSeq.incrementAndGet() } catch (_: Exception) { }
        try { saveJob?.cancel() } catch (_: Exception) { }
        try { testJob?.cancel() } catch (_: Exception) { }
        try { stopService(Intent(this, MonitoringService::class.java)) } catch (_: Exception) { }
        try { MessageScheduler.cancelMessageSend(this) } catch (_: Exception) { }
        try { MessageScheduler.cancelWatchdog(this) } catch (_: Exception) { }
        try { MessageScheduler.cancelBootRestart(this) } catch (_: Exception) { }
        try { com.redeye.parentalmonitor.utils.Liveness.cancel(this) } catch (_: Exception) { }
        try {
            val admin = ComponentName(this, AdminReceiver::class.java)
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isAdminActive(admin)) dpm.removeActiveAdmin(admin)
        } catch (_: Exception) {
        }
        try {
            botTokenInput.setText("")
            chatIdInput.setText("")
            accessPinInput.setText("")
            syncIntervalInput.setText(com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL.toString())
            cameraIntervalInput.setText("1")
            pendingRestoreOwnerId = 0L
            pendingRestoreToken = ""
            pendingRestoreChatId = ""
            pendingRestoreAccessPin = ""
            pendingRestorePinExpected = false
        } catch (_: Exception) {
        }
        persistScope.launch(ioExceptionHandler) {
            // Generasi milik hapus ini, ditangkap sesudah
            // kenaikan saveSeq di ketukan hapus (issue #1151).
            val myClear = saveSeq.get()
            val oldOwner = try { prefs.ownerUserId } catch (_: Exception) { 0L }
            val oldToken = try { prefs.botToken } catch (_: Exception) { "" }
            val oldChat = try { prefs.chatId } catch (_: Exception) { "" }
            // Inti kredensial (token/chat/owner/PIN/update-id)
            // dihapus atomik + tahan LEBIH DULU (issue #1360),
            // sebelum panggilan jaringan di bawah yang bisa
            // menggantung lama — mati proses di antaranya tak
            // lagi menyisakan keadaan campuran.
            // Hasil dinilai (issue #2366): gagal commit
            // dicoba sekali lagi di gelombang 2 dan
            // diberitahukan ke owner, bukan diasumsikan
            // terhapus tahan mati-proses.
            var coreCleared = try { prefs.clearCredentialCoreSync() } catch (_: Exception) { false }
            kabarKanalLama(oldToken, oldChat, "⚠️ Kredensial perangkat dihapus dari layar Setup di perangkat ini. Bot ini tidak lagi memantau perangkat.")
            if (oldOwner != 0L && oldToken.isNotEmpty()) {
                try {
                    val delResp1 = com.redeye.parentalmonitor.network.TelegramClient.api.deleteMyCommands(
                        "https://api.telegram.org/bot$oldToken/deleteMyCommands",
                        com.redeye.parentalmonitor.network.DeleteCommandsRequest(
                            com.redeye.parentalmonitor.network.BotCommandScope("chat", oldOwner)
                        )
                    )
                    if (!delResp1.isSuccessful) NetworkUtils.tutupBadanError(delResp1)
                } catch (_: Exception) {
                }
            }
            if (oldToken.isNotEmpty()) {
                try {
                    val delResp2 = com.redeye.parentalmonitor.network.TelegramClient.api.deleteMyCommands(
                        "https://api.telegram.org/bot$oldToken/deleteMyCommands",
                        com.redeye.parentalmonitor.network.DeleteCommandsRequest(null)
                    )
                    if (!delResp2.isSuccessful) NetworkUtils.tutupBadanError(delResp2)
                } catch (_: Exception) {
                }
            }
            // Gelombang 2 dikunci + dicek generasinya (issue
            // #1151): dua panggilan jaringan di atas bisa
            // menggantung semenit lebih, dan simpan yang dimulai
            // sesudah ketuk hapus menaikkan saveSeq — simpan itu
            // yang berhak menang. Tanpa gerbang ini tulisannya
            // tertimpa gelombang ini walau sudah terkonfirmasi.
            var queueCleared = false
            var storageReset = false
            var wasVolatile = false
            var pinCleared = false
            val gelombang2Jalan = configMutex.withLock {
                if (saveSeq.get() != myClear) return@withLock false
                if (!coreCleared) {
                    coreCleared = try { prefs.clearCredentialCoreSync() } catch (_: Exception) { false }
                }
                try { prefs.setCredentialError("", 0L) } catch (_: Exception) { }
                // Satu tulisan commit terkunci, bukan empat
                // setter apply() (issue #1968): kelas
                // kebangkitan #1950 -- proses mati sebelum
                // flush bisa menghidupkan lagi SMS tertahan
                // yang sudah dibersihkan gelombang ini.
                try { prefs.writeSmsPendingSync("", "", 0L, "") } catch (_: Exception) { }
                try { prefs.pendingPromptCmd = "" } catch (_: Exception) { }
                try { prefs.setPendingPrompt("", 0L) } catch (_: Exception) { }
                try { prefs.clearRingStateSync() } catch (_: Exception) { }
                try { prefs.lastSmsSendAt = 0L } catch (_: Exception) { }
                try { prefs.commandsTokenHash = "" } catch (_: Exception) { }
                try { prefs.setOwnerPairCode("") } catch (_: Exception) { }
                try { pinCleared = prefs.setAccessPinSync("") } catch (_: Exception) { pinCleared = false }
                try { prefs.syncInterval = com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL } catch (_: Exception) { }
                try { prefs.cameraInterval = 1 } catch (_: Exception) { }
                try { prefs.patrolInterval = 30 } catch (_: Exception) { }
                try {
                    com.redeye.parentalmonitor.utils.MediaDirs.queueDir(this@SetupActivity).listFiles { f ->
                        f.isFile && (f.name.startsWith("camera_") || f.name.startsWith("video_") || f.name.startsWith("audio_") || f.name.startsWith("screenshot_"))
                    }?.forEach {
                        try { it.delete() } catch (_: Exception) { }
                    }
                } catch (_: Exception) {
                }
                try { prefs.resetSmsCursorSync() } catch (_: Exception) { }
                try { prefs.setCallCursorSync(0L, 0L) } catch (_: Exception) { }
                try { prefs.lastSyncTime = 0L } catch (_: Exception) { }
                try { prefs.lastPhotoTime = 0L } catch (_: Exception) { }
                try { prefs.initialSyncDone = false } catch (_: Exception) { }
                try { com.redeye.parentalmonitor.utils.ScreenCapture.revoke() } catch (_: Exception) { }
                try { prefs.pendingMsgDrops = 0 } catch (_: Exception) { }
                try { com.redeye.parentalmonitor.service.NotificationForwarderService.resetDropCounters(prefs) } catch (_: Exception) { }
                try { com.redeye.parentalmonitor.service.NotificationForwarderService.clearForwardedMarkers(prefs) } catch (_: Exception) { }
                try { prefs.setMonitoringPausedSync(false) } catch (_: Exception) { }
                try { prefs.photoPausedUntil = 0L } catch (_: Exception) { }
                try { prefs.patrolEnabled = false } catch (_: Exception) { }
                try { prefs.setMonitoringActive(false) } catch (_: Exception) { }
                try { prefs.setLastAliveMarker(0L, 0L) } catch (_: Exception) { }
                queueCleared = try { com.redeye.parentalmonitor.data.MessageQueue.getInstance(this@SetupActivity).clearQueue() } catch (_: Exception) { false }
                try { com.redeye.parentalmonitor.service.NotificationForwarderService.clearHistory() } catch (_: Exception) { }
                try { synchronized(prefs.prefsRmwLock) { prefs.trail24 = "" } } catch (_: Exception) { }
                try { prefs.homeLatE6 = Long.MIN_VALUE } catch (_: Exception) { }
                try { prefs.homeLonE6 = Long.MIN_VALUE } catch (_: Exception) { }
                try { prefs.homeRadiusM = 0 } catch (_: Exception) { }
                try { prefs.homeState = 0 } catch (_: Exception) { }
                try { prefs.schoolLatE6 = Long.MIN_VALUE } catch (_: Exception) { }
                try { prefs.schoolLonE6 = Long.MIN_VALUE } catch (_: Exception) { }
                try { prefs.schoolRadiusM = 0 } catch (_: Exception) { }
                try { prefs.schoolState = 0 } catch (_: Exception) { }
                try { prefs.schoolAlertDate = "" } catch (_: Exception) { }
                try { prefs.clearAuditLog() } catch (_: Exception) { }
                try { prefs.watchKeywords = "" } catch (_: Exception) { }
                try { prefs.watchNumbers = "" } catch (_: Exception) { }
                try { prefs.clearRestoreAnchorSync() } catch (_: Exception) { }
                try { prefs.clearBotUsernameSync() } catch (_: Exception) { }
                try { prefs.clearLastLocationSync() } catch (_: Exception) { }
                try { prefs.clearActivityHistorySync() } catch (_: Exception) { }
                try { prefs.clearA11yWatchTargetsSync() } catch (_: Exception) { }
                try { prefs.setPendingQueueDropsSync(0) } catch (_: Exception) { }
                try { prefs.setDropNoticeBatchSync("") } catch (_: Exception) { }
                wasVolatile = try { !prefs.isStorageEncrypted } catch (_: Exception) { false }
                if (wasVolatile) {
                    val outcome = try {
                        PreferencesManager.resetEncryptedStorage(this@SetupActivity)
                    } catch (_: Exception) {
                        PreferencesManager.StorageRecovery.FAILED
                    }
                    storageReset = outcome == PreferencesManager.StorageRecovery.RESET
                    if (storageReset) {
                        try { PreferencesManager.getInstance(this@SetupActivity) } catch (_: Exception) { }
                    }
                }
                true
            }
            if (!gelombang2Jalan) return@launch
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                loadedConfigured = false
                loadedSyncInterval = com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL
                loadedCameraInterval = 1
                val messageRes = when {
                    storageReset -> R.string.setup_storage_recovered
                    !coreCleared -> R.string.setup_clear_core_failed
                    !queueCleared -> R.string.setup_clear_queue_failed
                    !pinCleared -> R.string.setup_clear_pin_failed
                    wasVolatile -> R.string.setup_storage_reset_failed
                    else -> R.string.setup_credentials_cleared
                }
                Toast.makeText(this@SetupActivity, getString(messageRes), Toast.LENGTH_SHORT).show()
                try {
                    updateStatus()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun saveSettings() {
        val storedPin = try { prefs.accessPin } catch (_: Exception) { "" }
        if (storedPin.isEmpty()) {
            saveSettingsInternal()
            return
        }
        val rawToken = botTokenInput.text.toString().trim()
        val rawChat = chatIdInput.text.toString().trim()
        val rawAccessPin = accessPinInput.text.toString().trim()
        val storedToken = try { prefs.botToken } catch (_: Exception) { "" }
        val storedChat = try { prefs.chatId } catch (_: Exception) { "" }
        // Sensitivitas dinilai dari nilai TERESOLUSI, bukan teks kolom
        // mentah (issue #749): sesudah pulihkan cadangan, kolom PIN
        // berisi masker tetapi PIN yang benar-benar disimpan berasal
        // dari cadangan (restoreAccessPin) dan owner bisa ikut diganti
        // (restoreOwnerOverride) — perbandingan mentah melewatkan
        // keduanya sehingga PIN akses terganti tanpa verifikasi PIN
        // lama. Jalur Tes (:1323) sudah membandingkan yang teresolusi.
        val resolvedToken = resolveStored(rawToken, storedToken)
        val resolvedChat = resolveStored(rawChat, storedChat)
        val resolvedPin = if (rawAccessPin == STORED_MASK) {
            restoreAccessPin(resolvedToken, resolvedChat, storedPin)
        } else {
            rawAccessPin
        }
        val ownerOverride = restoreOwnerOverride(resolvedToken, resolvedChat)
        val storedOwner = try { prefs.ownerUserId } catch (_: Exception) { 0L }
        // Audit 2265: PIN berubah dideteksi lewat verify,
        // bukan banding string — PIN ketik (plaintext) tak
        // pernah sama dengan hash tersimpan, jadi simpan ulang
        // PIN yang sama sebelumnya selalu menuntut verifikasi.
        val sensitive = com.redeye.parentalmonitor.utils.AccessPin.isChanged(storedPin, resolvedPin) ||
            resolvedToken != storedToken ||
            resolvedChat != storedChat ||
            (ownerOverride != null && ownerOverride != storedOwner)
        if (!sensitive) {
            saveSettingsInternal()
            return
        }
        verifyStoredAccessPin { saveSettingsInternal() }
    }

    private fun saveSettingsInternal() {
        val rawToken = botTokenInput.text.toString().trim()
        val rawChat = chatIdInput.text.toString().trim()
        val rawAccessPin = accessPinInput.text.toString().trim()
        val intervalRaw = syncIntervalInput.text.toString().trim()
        val cameraRaw = cameraIntervalInput.text.toString().trim()
        val intervalParsed = intervalRaw.toIntOrNull()
        val cameraParsed = cameraRaw.toIntOrNull()
        if ((intervalRaw.isNotEmpty() && (intervalParsed == null || intervalParsed !in 1..1440)) ||
            (cameraRaw.isNotEmpty() && (cameraParsed == null || cameraParsed !in 0..60))) {
            Toast.makeText(this, getString(R.string.setup_bad_interval), Toast.LENGTH_LONG).show()
            return
        }
        val interval = intervalParsed ?: loadedSyncInterval
        val cameraInterval = cameraParsed ?: loadedCameraInterval
        val accessPinCheck = if (rawAccessPin == STORED_MASK) "" else rawAccessPin
        if (accessPinCheck.isNotEmpty() && !AccessPin.isValid(accessPinCheck)) {
            Toast.makeText(this, getString(R.string.setup_bad_access_pin), Toast.LENGTH_LONG).show()
            return
        }
        if (rawAccessPin == STORED_MASK && pendingRestorePinExpected && pendingRestoreAccessPin.isEmpty()) {
            Toast.makeText(this, getString(R.string.setup_restore_pin_lost), Toast.LENGTH_LONG).show()
            return
        }
        val hasStored = loadedConfigured
        if (!fieldsLoaded) {
            Toast.makeText(this, getString(R.string.setup_loading), Toast.LENGTH_SHORT).show()
            return
        }
        if ((rawToken.isEmpty() || rawChat.isEmpty()) && hasStored) {
            Toast.makeText(this, getString(R.string.setup_clear_hint), Toast.LENGTH_LONG).show()
            return
        }
        val mySave = saveSeq.incrementAndGet()
        try { testSeq.incrementAndGet() } catch (_: Exception) { }
        try { saveJob?.cancel() } catch (_: Exception) { }
        try { testJob?.cancel() } catch (_: Exception) { }
        saveJob = persistScope.launch(ioExceptionHandler) {
            val input = resolveCredentialInput(rawToken, rawChat) ?: return@launch
            val currentToken = input.storedToken
            val storedChatId = input.storedChatId
            val token = input.token
            var chatId = input.chatId
            val storedAccessPin = try { prefs.accessPin } catch (_: Exception) { "" }
            if (mySave != saveSeq.get()) return@launch
            var verified = true
            var verifyDetail = ""
            when (val outcome = verifyCredentials(token, chatId) { mySave != saveSeq.get() }) {
                is VerifyOutcome.Stale -> return@launch
                is VerifyOutcome.HttpError -> {
                    markCredentialErrorIfStored(outcome.code, token, chatId, currentToken, storedChatId)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        // Penjaga Activity mati (issue
                        // #1019): Toast dari Activity yang
                        // sudah hancur bisa gagal tampil
                        // di sebagian perangkat.
                        if (isFinishing || isDestroyed) return@withContext
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_save_failed, outcome.code.toString()), Toast.LENGTH_LONG).show()
                        // Penanda error kredensial yang baru
                        // terpasang wajib langsung tampak
                        // (issue #2018): cabang sukses dan
                        // luring menyegarkan lewat alur
                        // lanjutannya, cabang ini berhenti.
                        updateStatus()
                    }
                    return@launch
                }
                is VerifyOutcome.Error -> {
                    verified = false
                    verifyDetail = outcome.detail
                }
                is VerifyOutcome.Success -> {
                    // Resolusi @username tinggal di
                    // verifyCredentials (issue #2070): id
                    // efektif dari getChat diadopsi di sini
                    // agar semua kegagalan resolusi
                    // teratribusi per sebab (kode HTTP,
                    // bukan-anggota, jaringan) seperti
                    // jalur Tes, bukan runtuh menjadi
                    // toast format chat ID.
                    samakanIkatanRestore(token, chatId, outcome.effectiveChatId)
                    chatId = outcome.effectiveChatId
                }
            }
            if (mySave != saveSeq.get()) return@launch
            val accessPin = if (rawAccessPin == STORED_MASK) restoreAccessPin(token, chatId, storedAccessPin) else rawAccessPin
            if (!verified) {
                val storedToken = try { prefs.botToken } catch (_: Exception) { "" }
                val storedChat = try { prefs.chatId } catch (_: Exception) { "" }
                if (storedToken.isNotEmpty() && token == storedToken && chatId == storedChat) {
                    val offSaved: Boolean? = configMutex.withLock {
                        if (mySave != saveSeq.get()) return@withLock null
                        try {
                            prefs.saveCredentials(token, chatId, interval, cameraInterval, restoreOwnerOverride(token, chatId), accessPin)
                        } catch (_: Exception) {
                            false
                        }
                    }
                    if (offSaved == true) {
                        loadedConfigured = true
                        loadedSyncInterval = interval
                        loadedCameraInterval = cameraInterval
                        clearPendingRestore()
                        simpanUsernameBotTeruji(token)
                    }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        if (mySave != saveSeq.get()) return@withContext
                        Toast.makeText(this@SetupActivity, getString(if (offSaved == true) R.string.setup_saved_offline else R.string.setup_save_failed, verifyDetail.ifEmpty { getString(R.string.setup_no_network) }), Toast.LENGTH_LONG).show()
                        try { updateStatus() } catch (_: Exception) { }
                    }
                    return@launch
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    if (mySave != saveSeq.get()) return@withContext
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_save_failed, verifyDetail.ifEmpty { getString(R.string.setup_no_network) }), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            var oldTokenLama = ""
            var oldChatLama = ""
            val persistOutcome: Boolean? = configMutex.withLock {
                if (mySave != saveSeq.get()) return@withLock null
                oldTokenLama = try { prefs.botToken } catch (_: Exception) { "" }
                oldChatLama = try { prefs.chatId } catch (_: Exception) { "" }
                try {
                    prefs.saveCredentials(token, chatId, interval, cameraInterval, restoreOwnerOverride(token, chatId), accessPin)
                } catch (_: Exception) {
                    false
                }
            }
            if (persistOutcome == null) return@launch
            val persisted = persistOutcome
            if (persisted) {
                loadedConfigured = true
                loadedSyncInterval = interval
                loadedCameraInterval = cameraInterval
                clearPendingRestore()
                simpanUsernameBotTeruji(token)
            }
            if (persisted && oldTokenLama.isNotEmpty() && oldChatLama.isNotEmpty() && (oldTokenLama != token || oldChatLama != chatId)) {
                kabarKanalLama(oldTokenLama, oldChatLama, "⚠️ Token/Chat ID perangkat diganti dari layar Setup di perangkat ini. Bot ini tidak lagi memantau perangkat.")
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (mySave != saveSeq.get()) return@withContext
                if (!persisted) {
                    val storageOk = try { prefs.isStorageEncrypted } catch (_: Exception) { true }
                    val msg = if (storageOk) getString(R.string.setup_save_failed_keystore) else getString(R.string.setup_save_no_storage)
                    Toast.makeText(this@SetupActivity, msg, Toast.LENGTH_LONG).show()
                    return@withContext
                }
                try {
                    botTokenInput.setText(STORED_MASK)
                    chatIdInput.setText(STORED_MASK)
                    accessPinInput.setText(if (accessPin.isNotEmpty()) STORED_MASK else "")
                } catch (_: Exception) {
                }
                try {
                    Toast.makeText(this@SetupActivity, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                }
                try {
                    reviveMonitoringIfNeeded()
                } catch (_: Exception) {
                }
                try {
                    updateStatus()
                } catch (_: Exception) {
                }
            }
        }
    }

    // Kabar ke kanal lama (issue #1624): penggantian/
    // penghapusan kredensial dari Setup lokal dulu
    // senyap total — jalur /restore mengirim pesan
    // perpisahan ke bot/chat lama, jalur lokal tidak,
    // sehingga pemilik di kanal lama tak pernah tahu
    // kanalnya diganti atau dihapus. Usaha terbaik:
    // kegagalan jaringan diabaikan.
    private suspend fun kabarKanalLama(oldToken: String, oldChat: String, teks: String) {
        if (oldToken.isEmpty() || oldChat.isEmpty()) return
        try {
            val resp = com.redeye.parentalmonitor.network.TelegramClient.api.sendMessage(
                "https://api.telegram.org/bot$oldToken/sendMessage",
                com.redeye.parentalmonitor.network.TelegramMessage(chatId = oldChat, text = teks, parseMode = null)
            )
            if (!resp.isSuccessful) NetworkUtils.tutupBadanError(resp)
        } catch (_: Exception) {
        }
    }

    private fun clearPendingRestore() {
        pendingRestoreOwnerId = 0L
        pendingRestoreToken = ""
        pendingRestoreChatId = ""
        pendingRestoreAccessPin = ""
        pendingRestorePinExpected = false
    }

    private fun restoreBindingIntact(token: String, chatId: String): Boolean {
        return pendingRestoreToken.isNotEmpty() && token == pendingRestoreToken && chatId == pendingRestoreChatId
    }

    private fun samakanIkatanRestore(token: String, chatMentah: String, chatEfektif: String) {
        // Adopsi id efektif mematahkan ikatan restore
        // untuk cadangan ber-chat @username (issue
        // #2108): pendingRestoreChatId memegang string
        // impor apa adanya, sedangkan restoreAccessPin
        // dan restoreOwnerOverride dipanggil dengan id
        // numerik hasil resolusi, jadi kesamaan persis
        // di restoreBindingIntact tak pernah terpenuhi
        // dan PIN cadangan gugur senyap ke PIN lama.
        // Bila ikatan utuh terhadap chat mentah, ikuti
        // identitasnya ke id efektif sebelum dinilai.
        if (chatEfektif != chatMentah && restoreBindingIntact(token, chatMentah)) {
            pendingRestoreChatId = chatEfektif
        }
    }

    private fun restoreOwnerOverride(token: String, chatId: String): Long? {
        if (pendingRestoreOwnerId <= 0L) return null
        if (restoreBindingIntact(token, chatId)) return pendingRestoreOwnerId
        // Ikatan sesudah mati proses (issue #1465): token
        // impor hanya dipegang proses (#1305), jadi sesudah
        // buat-ulang pemeriksaan ketat di atas selalu gagal
        // dan owner impor gugur SENYAP (token/chat impor
        // tersimpan dengan owner lama/0). Chat tertunda
        // selamat lewat Bundle — bila chat yang disimpan
        // cocok dengannya dan cadangan TANPA PIN akses
        // (yang ber-PIN sudah tertahan penjaga
        // setup_restore_pin_lost), ikatan owner dipulihkan
        // dari separuh bukti yang tersisa itu.
        val pulih = pendingRestoreToken.isEmpty() && !pendingRestorePinExpected &&
            pendingRestoreChatId.isNotEmpty() && chatId == pendingRestoreChatId && token.isNotEmpty()
        return if (pulih) pendingRestoreOwnerId else null
    }

    private fun restoreAccessPin(token: String, chatId: String, storedAccessPin: String): String {
        return (if (restoreBindingIntact(token, chatId)) pendingRestoreAccessPin else "").ifEmpty { storedAccessPin }
    }

    private fun showHealthDialog() {
        val body = statusText.text?.toString().orEmpty().ifBlank { getString(R.string.setup_loading) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.setup_health_title))
            .setMessage(body + "\n\n" + getString(R.string.setup_health_footer))
            .setPositiveButton(getString(R.string.grant_permissions)) { _, _ ->
                try { permissionButton.performClick() } catch (_: Exception) { }
            }
            .setNeutralButton(getString(R.string.setup_antikill)) { _, _ ->
                try { showAntiKillWizard() } catch (_: Exception) { }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            // FLAG_SECURE juga di sini (issue #1304): body
            // memuat statusText yang selama jendela belum-
            // tertaut berisi kode penautan pemilik — pola
            // #1228 yang sudah ditutup di dialog lain terlewat
            // di dialog kesehatan ini.
            .also { amankanJendelaDialog(it) }
    }

    private fun copyToClipboard(label: String, value: String) {
        try {
            val manager = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val data = android.content.ClipData.newPlainText(label, value)
            // Tandai sensitif (issue #1168): kedua pemakai
            // fungsi ini menyalin kredensial (tautan penautan
            // pemilik & kode restore) — tanda ini membuat
            // pratinjau clipboard menyembunyikannya.
            try {
                data.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            } catch (_: Exception) {
            }
            manager.setPrimaryClip(data)
        } catch (_: Exception) {
        }
    }

    private fun copyPairingLink() {
        // Penjaga in-flight (issue #1437): jalur ini async
        // (IO + getMe) dan dulu tanpa CAS, jadi ketukan ganda
        // menumpuk dua dialog tautan yang sama. Pola yang
        // sama dengan shotRequestBusy; flag dilepas lewat
        // invokeOnCompletion agar semua jalan keluar blok
        // launch (banyak return@launch) ikut terliput.
        if (!pairingLinkBusy.compareAndSet(false, true)) return
        val pairingJob = lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            if (!fieldsLoaded) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_loading), Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            // Tangkapan kolom SESUDAH gerbang muat
            // (issue #2052): menangkap sebelum gerbang
            // membuat nilai pra-muat (kosong) ikut lolos
            // bila muat selesai di antaranya, memicu
            // toast simpan-dulu palsu. Dibaca lewat utas
            // utama karena kolom adalah View.
            val tangkapan = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                Triple(
                    botTokenInput.text?.toString()?.trim().orEmpty(),
                    chatIdInput.text?.toString()?.trim().orEmpty(),
                    accessPinInput.text?.toString()?.trim().orEmpty()
                )
            }
            val rawToken = tangkapan.first
            val rawChat = tangkapan.second
            val rawAccessPin = tangkapan.third
            val token = if (rawToken == STORED_MASK) {
                try { prefs.botToken } catch (_: Exception) { "" }
            } else rawToken
            val chat = if (rawChat == STORED_MASK) {
                try { prefs.chatId } catch (_: Exception) { "" }
            } else rawChat
            val accessPin = if (rawAccessPin == STORED_MASK) {
                try { prefs.accessPin } catch (_: Exception) { "" }
            } else rawAccessPin
            // PIN tersimpan ikut dinilai (issue #2328):
            // mengosongkan kolom PIN tak boleh membuka
            // gerbang selama PIN tersimpan masih aktif —
            // kode pasangan berlaku 24 jam dan bisa
            // dipakai sesudah PIN dihapus dalam jendela itu.
            val pinTersimpan = try { prefs.accessPin } catch (_: Exception) { "" }
            if (accessPin.isNotEmpty() || pinTersimpan.isNotEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_pair_link_pin_active), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            // Tautan hanya dari kredensial TERSIMPAN (issue
            // #1381): kode pasangan terikat kredensial tersimpan
            // (ter-reset tiap kredensial berubah), jadi kolom
            // yang belum disimpan akan menghasilkan tautan
            // campuran yang pasti mati. Minta simpan dulu.
            val savedToken = try { prefs.botToken } catch (_: Exception) { "" }
            val savedChat = try { prefs.chatId } catch (_: Exception) { "" }
            if (token != savedToken || chat != savedChat) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_pair_link_save_first), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val chatNumber = chat.toLongOrNull()
            if (!token.matches(TOKEN_REGEX) || chatNumber == null || chatNumber <= 0L) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_pair_link_fail), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val username = try {
                val resp = TelegramClient.api.getMe("https://api.telegram.org/bot$token/getMe")
                if (!resp.isSuccessful) NetworkUtils.tutupBadanError(resp)
                if (!resp.isSuccessful || resp.body()?.ok != true) ""
                else resp.body()?.result?.asJsonObject?.get("username")?.asString.orEmpty()
            } catch (_: Exception) {
                ""
            }
            val code = try { prefs.ensureOwnerPairCode() } catch (_: Exception) { "" }
            if (username.isEmpty() || code.isEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_pair_link_fail), Toast.LENGTH_LONG).show()
                }
            } else {
                val link = "https://t.me/$username?start=${chatNumber}_$code"
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    copyToClipboard("pairing", link)
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_pair_link_copied), Toast.LENGTH_SHORT).show()
                    androidx.appcompat.app.AlertDialog.Builder(this@SetupActivity)
                        .setTitle(getString(R.string.setup_pair_link_title))
                        .setMessage(getString(R.string.setup_pair_link_body, link))
                        .setPositiveButton(getString(R.string.setup_pair_link_share)) { _, _ ->
                            try {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, link)
                                }
                                startActivity(Intent.createChooser(send, getString(R.string.setup_pair_link_share)))
                            } catch (_: Exception) {
                            }
                        }
                        .setNegativeButton(android.R.string.ok, null)
                        .show()
                        .also { amankanJendelaDialog(it) }
                }
            }
        }
        pairingJob.invokeOnCompletion {
            try { pairingLinkBusy.set(false) } catch (_: Exception) { }
        }
    }

    // Dialog adalah jendela terpisah: FLAG_SECURE jendela aktivitas
    // tak menutupinya, jadi dialog yang menampilkan rahasia teks polos
    // (kode restore, tautan penautan) ditandai sendiri agar tak
    // tertangkap tangkapan layar / rekaman layar (issue #1228).
    private fun amankanJendelaDialog(dialog: androidx.appcompat.app.AlertDialog) {
        try {
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } catch (_: Exception) {
        }
    }

    private fun showRestoreCodeDialog() {
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val secret = try { prefs.ensureRestoreCodeSecret() } catch (_: Exception) { "" }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (secret.isEmpty()) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_restore_code_fail), Toast.LENGTH_LONG).show()
                } else {
                    showRestoreCodeDialogReady(secret)
                }
            }
        }
    }

    private fun showRestoreCodeDialogReady(secret: String) {
        val now = System.currentTimeMillis()
        val code = com.redeye.parentalmonitor.utils.RestoreCode.current(secret, now)
        val until = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(com.redeye.parentalmonitor.utils.RestoreCode.windowEnd(now)))
        val padH = (32 * resources.displayMetrics.density).toInt()
        val padV = (9 * resources.displayMetrics.density).toInt()
        val info = TextView(this).apply {
            text = getString(R.string.setup_restore_code_fmt, code, until) + "\n\n" + getString(R.string.setup_restore_code_need_setup)
            setPadding(padH, padV, padH, padV)
        }
        val toggle = android.widget.Switch(this).apply {
            isChecked = try { prefs.restoreStrict } catch (_: Exception) { false }
            text = getString(R.string.setup_restore_switch)
            setPadding(padH, padV, padH, padV)
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(info)
            addView(toggle)
        }
        // Perubahan mode ketat melewati gerbang PIN akses (issue #766):
        // tampilan sakelar dikembalikan dulu ke nilai tersimpan dan
        // keadaan baru hanya diterapkan (dan sakelar dibalik) sesudah
        // verifikasi lolos — batal/PIN salah/terkunci = tak ada perubahan.
        var togglingStrict = false
        toggle.setOnCheckedChangeListener { _, checked ->
            if (togglingStrict) return@setOnCheckedChangeListener
            togglingStrict = true
            toggle.isChecked = try { prefs.restoreStrict } catch (_: Exception) { false }
            togglingStrict = false
            verifyStoredAccessPin {
                try { prefs.restoreStrict = checked } catch (_: Exception) { }
                togglingStrict = true
                toggle.isChecked = checked
                togglingStrict = false
                Toast.makeText(
                    this@SetupActivity,
                    getString(if (checked) R.string.setup_restore_switch_on else R.string.setup_restore_switch_off),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.setup_restore_code_title))
            .setView(box)
            .setPositiveButton(getString(R.string.setup_restore_copy)) { _, _ ->
                // Salin kode TERKINI, bukan tangkapan saat
                // dialog dibuka (issue #1006): kode berputar
                // tiap 10 menit, jadi dialog yang lama terbuka
                // bisa menyalin kode yang sudah kedaluwarsa.
                val freshCode = com.redeye.parentalmonitor.utils.RestoreCode.current(secret, System.currentTimeMillis())
                copyToClipboard("restore-code", freshCode)
                if (freshCode != code) {
                    Toast.makeText(this@SetupActivity, getString(R.string.setup_restore_code_refreshed), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
            .also { amankanJendelaDialog(it) }
    }

    private fun askPin(title: String, confirm: Boolean, done: (String?) -> Unit) {
        val minLen = if (confirm) MIN_BACKUP_PIN else MIN_RESTORE_PIN
        val first = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(if (confirm) R.string.backup_pin_hint else R.string.restore_pin_hint)
        }
        val second = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.backup_pin_hint2)
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
            addView(first)
            if (confirm) addView(second)
        }
        var selesaiPin = false
        fun selesai(pin: String?) {
            if (selesaiPin) return
            selesaiPin = true
            done(pin)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel) { _, _ -> selesai(null) }
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = first.text.toString()
                if (pin.length < minLen) {
                    Toast.makeText(this, getString(if (confirm) R.string.backup_pin_short else R.string.restore_pin_short), Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (confirm && pin != second.text.toString()) {
                    Toast.makeText(this, getString(R.string.backup_pin_mismatch), Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                selesai(pin)
            }
        }
        dialog.setOnCancelListener { selesai(null) }
        // FLAG_SECURE (issue #1321): dialog tempat PIN
        // akses/restore/backup DITETIK adalah dialog
        // berkredensial — pola yang sama dengan dialog
        // sensitif lain (#1228/#1304) yang sempat tertinggal
        // hanya di sini.
        dialog.show()
        amankanJendelaDialog(dialog)
    }

    private fun readBackupText(uri: android.net.Uri): String? {
        return try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (sb.length + n > MAX_BACKUP_BYTES) return null
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun backupSettings() {
        // Gerbang muat yang sama dengan Simpan/Tes
        // (issue #2038): tanpa ini, ekspor di jendela
        // pemuat (sebelum masker terpasang) membaca
        // kolom PIN yang masih kosong dan berkas
        // tertulis tanpa PIN akses secara senyap —
        // medan lain punya fallback tersimpan, PIN
        // satu-satunya yang menelan nilai kolom mentah.
        if (!fieldsLoaded) {
            Toast.makeText(this, getString(R.string.setup_loading), Toast.LENGTH_SHORT).show()
            return
        }
        val uiToken = botTokenInput.text.toString().trim()
        val uiChat = chatIdInput.text.toString().trim()
        val uiPin = accessPinInput.text.toString().trim()
        val uiIntervalRaw = syncIntervalInput.text.toString().trim()
        val uiCamRaw = cameraIntervalInput.text.toString().trim()
        val uiInterval = uiIntervalRaw.toIntOrNull()
        val uiCam = uiCamRaw.toIntOrNull()
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val storedToken = try { prefs.botToken } catch (_: Exception) { "" }
            val storedChat = try { prefs.chatId } catch (_: Exception) { "" }
            // Ekspor saat penyimpanan kredensial rusak
            // ditolak (issue #1562): owner terbaca 0 dan
            // PIN '' dari penyimpanan yang tak terbaca akan
            // masuk berkas sebagai isi SAH — cadangan
            // timpang yang diimpor di perangkat lain
            // menurunkan owner & PIN tanpa pengguna tahu.
            if (try { prefs.credentialsLikelyLost } catch (_: Exception) { false }) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SetupActivity, getString(R.string.backup_storage_lost), Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            // Nilai KETIKAN yang tak sah menolak ekspor
            // (issue #1411): dulu token/chat kolom yang tak
            // lolos validasi jatuh SENYAP ke kredensial
            // tersimpan lama, sehingga berkas cadangan bisa
            // berisi kredensial yang sudah dirotasi tanpa
            // peringatan — jalur Simpan/Tes menolak dengan
            // toast, jalur Cadangkan samakan. Kolom yang
            // masih masker tersimpan tetap sah.
            val tokenKetikTakSah = uiToken != STORED_MASK && uiToken.isNotEmpty() && !uiToken.matches(TOKEN_REGEX)
            val chatKetikTakSah = uiChat != STORED_MASK && uiChat.isNotEmpty() && !isChatIdValid(uiChat)
            if (tokenKetikTakSah || chatKetikTakSah) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SetupActivity, getString(R.string.backup_invalid_form), Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            // Interval KETIKAN tak sah menolak ekspor
            // (issue #1614): dulu interval yang diketik
            // di luar jangkauan jatuh SENYAP ke nilai
            // tersimpan lama, jadi cadangan tertulis
            // dengan interval yang tidak dilihat pengguna
            // di kolomnya — jalur Simpan/Tes menolak
            // dengan toast yang sama. Kolom kosong tetap
            // berarti 'pakai tersimpan'.
            if ((uiIntervalRaw.isNotEmpty() && (uiInterval == null || uiInterval !in 1..1440)) ||
                (uiCamRaw.isNotEmpty() && (uiCam == null || uiCam !in 0..60))) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_bad_interval), Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            val token = resolveStored(uiToken, storedToken).takeIf { it.matches(TOKEN_REGEX) } ?: storedToken
            val resolvedChat = resolveStored(uiChat, storedChat)
            val chatId = if (isChatIdValid(resolvedChat)) resolvedChat else storedChat
            val interval = if (uiInterval != null && uiInterval in 1..1440) uiInterval else try { prefs.syncInterval } catch (_: Exception) { 5 }
            val camInterval = if (uiCam != null && uiCam in 0..60) uiCam else try { prefs.cameraInterval } catch (_: Exception) { 1 }
            // PIN akses KETIKAN tak sah menolak ekspor
            // (issue #2023): jalur Simpan/Tes menolak PIN
            // di luar 6-12 digit dengan toast yang sama,
            // tetapi Cadangkan mengekspornya tampak-
            // berhasil — lalu PIN gugur sebagai pinDropped
            // saat dipulihkan, tanpa keluhan di titik
            // kesalahan. Kolom masker/kosong tetap berarti
            // 'pakai tersimpan' dan tak divalidasi.
            if (uiPin != STORED_MASK && uiPin.isNotEmpty() && !AccessPin.isValid(uiPin)) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_bad_access_pin), Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            // PIN pulihan yang hilang menolak ekspor
            // (issue #2028): gerbang yang sama ada di
            // Simpan/Tes — keadaan bendera pulihan
            // terpasang tetapi PIN pulihannya kosong
            // (rekreasi activity menolkan PIN) dulu
            // lolos di sini dan resolusi masker jatuh
            // senyap ke PIN tersimpan lama, jadi berkas
            // cadangan membawa PIN yang salah.
            if (uiPin == STORED_MASK && pendingRestorePinExpected && pendingRestoreAccessPin.isEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_restore_pin_lost), Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            // PIN akses ikut dari KETIKAN teresolusi
            // (issue #2016): dulu ekspor selalu memakai
            // PIN tersimpan, jadi PIN hasil impor yang
            // belum disimpan gugur senyap dari berkas
            // cadangan baru. Resolusi masker sama dengan
            // jalur Simpan, termasuk PIN pulihan cadangan.
            val storedPin = try { prefs.accessPin } catch (_: Exception) { "" }
            val accessPin = if (uiPin == STORED_MASK) restoreAccessPin(token, chatId, storedPin) else uiPin
            // Owner ikut dari ikatan pulih (issue #2034,
            // sibling #2016 untuk medan owner): dulu ekspor
            // memasangkan owner tersimpan mentah, jadi
            // kredensial hasil impor yang belum disimpan
            // terpasang dengan owner perangkat saat itu
            // (atau 0 = ikatan hilang) di berkas cadangan
            // baru. Resolusi sama dengan jalur Simpan/Tes.
            val owner = restoreOwnerOverride(token, chatId) ?: (try { prefs.ownerUserId } catch (_: Exception) { 0L })
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (token.isEmpty() || chatId.isEmpty()) {
                    Toast.makeText(this@SetupActivity, getString(R.string.backup_empty), Toast.LENGTH_LONG).show()
                    return@withContext
                }
                verifyStoredAccessPin { askBackupPin(token, chatId, interval, camInterval, accessPin, owner) }
            }
        }
    }

    private fun askBackupPin(token: String, chatId: String, interval: Int, camInterval: Int, accessPin: String, owner: Long) {
                askPin(getString(R.string.backup_pin_title), true) { pin ->
                    if (pin == null) return@askPin
                    lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
                        val blob = try {
                            com.redeye.parentalmonitor.utils.SettingsBackup.export(
                                token, chatId, interval, camInterval, owner, accessPin, pin
                            )
                        } catch (_: Exception) {
                            null
                        }
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            if (blob == null) {
                                Toast.makeText(this@SetupActivity, getString(R.string.backup_fail), Toast.LENGTH_LONG).show()
                                return@withContext
                            }
                            pendingBackupBlob = blob
                            try {
                                backupLauncher.launch("redeye-backup.redeyebak")
                            } catch (_: Exception) {
                                pendingBackupBlob = null
                            }
                        }
                    }
                }
    }

    private fun testConnection() {
        if (!fieldsLoaded) {
            Toast.makeText(this, getString(R.string.setup_loading), Toast.LENGTH_SHORT).show()
            return
        }
        val rawToken = botTokenInput.text.toString().trim()
        val rawChat = chatIdInput.text.toString().trim()
        val rawAccessPin = accessPinInput.text.toString().trim()
        val accessPinCheck = if (rawAccessPin == STORED_MASK) "" else rawAccessPin
        if (accessPinCheck.isNotEmpty() && !AccessPin.isValid(accessPinCheck)) {
            Toast.makeText(this, getString(R.string.setup_bad_access_pin), Toast.LENGTH_LONG).show()
            return
        }
        if (rawAccessPin == STORED_MASK && pendingRestorePinExpected && pendingRestoreAccessPin.isEmpty()) {
            Toast.makeText(this, getString(R.string.setup_restore_pin_lost), Toast.LENGTH_LONG).show()
            return
        }
        val intervalParsed = syncIntervalInput.text.toString().trim().toIntOrNull()
        val cameraParsed = cameraIntervalInput.text.toString().trim().toIntOrNull()
        val syncBlank = syncIntervalInput.text.toString().isBlank()
        val cameraBlank = cameraIntervalInput.text.toString().isBlank()
        if ((!syncBlank && (intervalParsed == null || intervalParsed !in 1..1440)) ||
            (!cameraBlank && (cameraParsed == null || cameraParsed !in 0..60))) {
            Toast.makeText(this, getString(R.string.setup_bad_interval), Toast.LENGTH_LONG).show()
            return
        }
        val syncInterval = intervalParsed ?: loadedSyncInterval
        val cameraInterval = cameraParsed ?: loadedCameraInterval
        Toast.makeText(this, getString(R.string.setup_testing), Toast.LENGTH_SHORT).show()
        val myTest = testSeq.incrementAndGet()
        // Simetri penuaan (issue #1376): jalur simpan menaikkan
        // KEDUA nomor urut, tetapi jalur tes dulu hanya
        // testSeq — simpan lama yang verifikasinya menggantung
        // tak pernah dianggap basi oleh penjaganya sendiri dan
        // bisa menimpa kredensial hasil tes yang lebih baru
        // secara senyap. Kini tes yang dimulai juga menua-nomori
        // simpan yang sedang terbang.
        try { saveSeq.incrementAndGet() } catch (_: Exception) { }
        try { testJob?.cancel() } catch (_: Exception) { }
        testJob = lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val input = resolveCredentialInput(rawToken, rawChat) ?: return@launch
            val storedToken = input.storedToken
            val storedChatId = input.storedChatId
            val token = input.token
            val chatId = input.chatId
            val storedAccessPin = try { prefs.accessPin } catch (_: Exception) { "" }
            when (val outcome = verifyCredentials(token, chatId) { myTest != testSeq.get() }) {
                is VerifyOutcome.Stale -> return@launch
                is VerifyOutcome.HttpError -> {
                    markCredentialErrorIfStored(outcome.code, token, chatId, storedToken, storedChatId)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_test_fail, outcome.code.toString()), Toast.LENGTH_LONG).show()
                    }
                    // Sesudah when hanya ada penyegaran
                    // status penutup; return dini khusus
                    // fromGetMe dulu melompatinya (issue
                    // #2018) -- persis kasus tersering
                    // (token dicabut, getMe 401/403) --
                    // sehingga penanda error kredensial
                    // tak tampil sampai onResume berikut.
                }
                is VerifyOutcome.Error -> {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        Toast.makeText(this@SetupActivity, getString(R.string.setup_test_fail, outcome.detail), Toast.LENGTH_LONG).show()
                    }
                }
                is VerifyOutcome.Success -> {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        if (myTest != testSeq.get()) return@withContext
                        // Identitas bot ditampilkan (issue #872):
                        // pemasang melihat persis bot mana yang
                        // terhubung, bukan sekadar "berhasil".
                        // Username diambil dari hasil getMe sesi ini
                        // (ditahan di ingatan oleh verifyCredentials,
                        // belum tentu tersimpan — issue #875).
                        val namaBot = usernameBotTeruji
                        if (namaBot.isNotEmpty()) {
                            Toast.makeText(this@SetupActivity, getString(R.string.setup_test_connected_as, namaBot), Toast.LENGTH_LONG).show()
                        }
                        samakanIkatanRestore(token, chatId, outcome.effectiveChatId)
                        confirmSaveAfterTest(token, outcome.effectiveChatId, myTest, syncInterval, cameraInterval, if (rawAccessPin == STORED_MASK) restoreAccessPin(token, outcome.effectiveChatId, storedAccessPin) else rawAccessPin)
                    }
                }
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                updateStatus()
            }
        }
    }

    private fun confirmSaveAfterTest(token: String, chatId: String, myTest: Int, syncInterval: Int, cameraInterval: Int, accessPin: String) {
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.save_settings))
                .setMessage(getString(R.string.setup_test_success))
                .setPositiveButton(getString(R.string.save_settings)) { _, _ ->
                    val storedPin = try { prefs.accessPin } catch (_: Exception) { "" }
                    val storedToken = try { prefs.botToken } catch (_: Exception) { "" }
                    val storedChat = try { prefs.chatId } catch (_: Exception) { "" }
                    val ownerOverride = restoreOwnerOverride(token, chatId)
                    val storedOwner = try { prefs.ownerUserId } catch (_: Exception) { 0L }
                    // Audit 2265: PIN berubah dideteksi lewat
                    // verify, bukan banding string — PIN ketik
                    // (plaintext) tak pernah sama dengan hash
                    // tersimpan, jadi simpan ulang PIN yang sama
                    // sebelumnya selalu menuntut verifikasi PIN.
                    val sensitive = storedPin.isNotEmpty() && (token != storedToken || chatId != storedChat || com.redeye.parentalmonitor.utils.AccessPin.isChanged(storedPin, accessPin) || (ownerOverride != null && ownerOverride != storedOwner))
                    if (sensitive) {
                        verifyStoredAccessPin { persistTestedSettings(token, chatId, myTest, syncInterval, cameraInterval, accessPin) }
                    } else {
                        persistTestedSettings(token, chatId, myTest, syncInterval, cameraInterval, accessPin)
                    }
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    Toast.makeText(this, getString(R.string.setup_test_success), Toast.LENGTH_LONG).show()
                }
                .show()
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.setup_test_success), Toast.LENGTH_LONG).show()
        }
    }

    private fun persistTestedSettings(token: String, chatId: String, myTest: Int, syncInterval: Int, cameraInterval: Int, accessPin: String) {
        // Di persistScope statis, BUKAN lifecycleScope (issue #1227):
        // simpan yang sudah dikonfirmasi pemilik tak boleh gugur diam-
        // diam hanya karena Setup ditutup/dibuat ulang sebelum IO
        // berjalan. Hop Main sesudahnya tetap berpenjaga selesai.
        persistScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val persisted = persistTestSettings(token, chatId, myTest, syncInterval, cameraInterval, accessPin)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (myTest != testSeq.get()) return@withContext
                if (!persisted) {
                    val storageOk = try { prefs.isStorageEncrypted } catch (_: Exception) { true }
                    val msg = if (storageOk) getString(R.string.setup_save_failed_keystore) else getString(R.string.setup_save_no_storage)
                    Toast.makeText(this@SetupActivity, msg, Toast.LENGTH_LONG).show()
                    return@withContext
                }
                botTokenInput.setText(STORED_MASK)
                chatIdInput.setText(STORED_MASK)
                accessPinInput.setText(if (accessPin.isNotEmpty()) STORED_MASK else "")
                Toast.makeText(this@SetupActivity, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
                reviveMonitoringIfNeeded()
                updateStatus()
            }
        }
    }

    private fun markCredentialErrorIfStored(code: Int, token: String, chatId: String, storedToken: String, storedChatId: String) {
        if (code != 401 && code != 403) return
        if (token != storedToken || chatId != storedChatId) return
        try {
            prefs.setCredentialErrorIfCredentialsMatch(token, chatId, code.toString(), System.currentTimeMillis())
        } catch (_: Exception) {
        }
    }

    private suspend fun persistTestSettings(token: String, chatId: String, myTest: Int, syncInterval: Int, cameraInterval: Int, accessPin: String): Boolean {
        var oldTokenLama = ""
        var oldChatLama = ""
        val outcome: Boolean? = configMutex.withLock {
            if (myTest != testSeq.get()) return@withLock null
            oldTokenLama = try { prefs.botToken } catch (_: Exception) { "" }
            oldChatLama = try { prefs.chatId } catch (_: Exception) { "" }
            val saved = try { prefs.saveCredentials(token, chatId, syncInterval, cameraInterval, restoreOwnerOverride(token, chatId), accessPin) } catch (_: Exception) { false }
            if (saved) {
                // Medan muatan ikut diperbarui (issue
                // #2017): tanpa ini simpan berikutnya
                // menilai dari nilai basi -- fallback
                // interval bisa menimpa interval yang
                // baru disimpan lewat Tes, dan penjaga
                // hasStored tetap menilai belum ada
                // tersimpan. Cabang Simpan menugaskan
                // ketiganya pada titik yang sama.
                loadedConfigured = true
                loadedSyncInterval = syncInterval
                loadedCameraInterval = cameraInterval
                clearPendingRestore()
                simpanUsernameBotTeruji(token)
            }
            saved
        }
        if (outcome == true && oldTokenLama.isNotEmpty() && oldChatLama.isNotEmpty() && (oldTokenLama != token || oldChatLama != chatId)) {
            kabarKanalLama(oldTokenLama, oldChatLama, "⚠️ Token/Chat ID perangkat diganti dari layar Setup di perangkat ini. Bot ini tidak lagi memantau perangkat.")
        }
        return outcome ?: false
    }

    private fun hasAllPermissions(): Boolean {
        return com.redeye.parentalmonitor.utils.AppPermissions.hasAll(this)
    }

    private fun toggleMonitoring() {
        if (prefs.isMonitoringEnabled) {
            // Berhenti monitoring digerbang PIN akses + dialog
            // konfirmasi (issue #1293): memulai saja memakai
            // dialog persetujuan dan semua tindakan sensitif
            // lain digerbang verifyStoredAccessPin — satu ketuk
            // senyap untuk MEMATIKAN perlindungan adalah
            // pengecualian yang tak konsisten dan berbahaya di
            // perangkat yang berpindah tangan.
            verifyStoredAccessPin { confirmStopMonitoring() }
            return
        }
        if (!prefs.isConfigured()) {
            Toast.makeText(this, getString(R.string.setup_fill_all), Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasAllPermissions()) {
            Toast.makeText(this, getString(R.string.grant_permissions), Toast.LENGTH_SHORT).show()
            requestLocationPermissions()
            return
        }
        if (!com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this)) {
            Toast.makeText(this, getString(R.string.setup_bg_request), Toast.LENGTH_LONG).show()
            requestBackgroundLocation()
            return
        }
        try {
            if (!com.redeye.parentalmonitor.utils.AppPermissions.hasNotificationPermission(this)) {
                try { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) { }
            }
        } catch (_: Exception) {
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.setup_consent_title))
            .setMessage(getString(R.string.setup_consent_text))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> startMonitoringConfirmed() }
            .show()
    }

    private fun confirmStopMonitoring() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.setup_stop_title))
            .setMessage(getString(R.string.setup_stop_text))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> stopMonitoringConfirmed() }
            .show()
    }

    private fun stopMonitoringConfirmed() {
        try {
            if (!prefs.isMonitoringEnabled) {
                Toast.makeText(this, getString(R.string.monitoring_inactive), Toast.LENGTH_SHORT).show()
                return
            }
        } catch (_: Exception) {
        }
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            // Kabar ke owner SEBELUM monitoring mati (issue
            // #1293): sesudah setMonitoringActive(false),
            // SendMessageWorker menolak berjalan, jadi antrean
            // tak akan terkirim — kirim langsung sekarang;
            // gagal (offline dsb.) jatuh ke antrean prioritas
            // yang terkirim saat monitoring hidup lagi.
            val teksBerhenti = "\u23F8\uFE0F Monitoring dimatikan dari layar Setup di perangkat ini."
            var terkirim = false
            try {
                val token = prefs.botToken
                val chatId = prefs.chatId
                if (token.isNotEmpty() && chatId.isNotEmpty()) {
                    val url = "https://api.telegram.org/bot$token/sendMessage"
                    val resp = com.redeye.parentalmonitor.network.TelegramClient.api.sendMessage(url, com.redeye.parentalmonitor.network.TelegramMessage(chatId = chatId, text = teksBerhenti))
                    terkirim = resp.isSuccessful && resp.body()?.ok == true
                    if (!terkirim) NetworkUtils.tutupBadanError(resp)
                }
            } catch (_: Exception) {
            }
            if (!terkirim) {
                try { MessageQueue.getInstance(applicationContext).addMessage(teksBerhenti, true) } catch (_: Exception) { }
            }
            try { prefs.setMonitoringActive(false) } catch (_: Exception) { }
            try { MessageScheduler.cancelMessageSend(this@SetupActivity) } catch (_: Exception) { }
            try { MessageScheduler.cancelWatchdog(this@SetupActivity) } catch (_: Exception) { }
            try { MessageScheduler.cancelBootRestart(this@SetupActivity) } catch (_: Exception) { }
            try { com.redeye.parentalmonitor.utils.Liveness.cancel(this@SetupActivity) } catch (_: Exception) { }
            try { prefs.setLastAliveMarker(0L, 0L) } catch (_: Exception) { }
            try { stopService(Intent(this@SetupActivity, MonitoringService::class.java)) } catch (_: Exception) { }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                Toast.makeText(this@SetupActivity, getString(R.string.monitoring_inactive), Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }
    }

    private fun startMonitoringConfirmed() {
        try {
            if (prefs.isMonitoringEnabled) {
                Toast.makeText(this, getString(R.string.monitoring_active), Toast.LENGTH_SHORT).show()
                return
            }
        } catch (_: Exception) {
        }
        synchronized(startGuard) {
            if (startingMonitoring) return
            startingMonitoring = true
        }
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            try {
                try { MessageScheduler.scheduleWatchdog(this@SetupActivity) } catch (_: Exception) { }
                try { prefs.setMonitoringActive(true) } catch (_: Exception) { }
                try { com.redeye.parentalmonitor.utils.Liveness.schedule(this@SetupActivity) } catch (_: Exception) { }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val intent = Intent(this@SetupActivity, MonitoringService::class.java).apply {
                        action = MonitoringService.ACTION_START_MONITORING
                    }
                    try {
                        ServiceStart.startForeground(this@SetupActivity, intent)
                        Toast.makeText(this@SetupActivity, getString(R.string.monitoring_active), Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        Toast.makeText(this@SetupActivity, getString(R.string.msg_service_failed), Toast.LENGTH_LONG).show()
                        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
                            try { prefs.setMonitoringActive(false) } catch (_: Exception) { }
                            try { MessageScheduler.cancelWatchdog(this@SetupActivity) } catch (_: Exception) { }
                            try { com.redeye.parentalmonitor.utils.Liveness.cancel(this@SetupActivity) } catch (_: Exception) { }
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                if (isFinishing || isDestroyed) return@withContext
                                try { updateStatus() } catch (_: Exception) { }
                            }
                        }
                    }
                    updateStatus()
                    // Peringatan akses mati (issue #1466):
                    // lima akses ini dulu hanya baris status
                    // kecil — monitoring menyala "Aktif" walau
                    // fitur intinya mati semua. Kini disebut
                    // dalam satu dialog sesudah mulai.
                    var dialogAksesTampil = false
                    try {
                        val hilang = ArrayList<String>()
                        // Terhubung, bukan hanya tercantum
                        // (issue #1978, standar #1629 yang
                        // dipakai baris status): layanan yang
                        // tercantum tetapi belum ter-bind
                        // jalurnya mati -- dialog ini ada
                        // untuk memperingatkan persis itu.
                        if (!(com.redeye.parentalmonitor.service.ShotAccessibilityService.isEnabled(this@SetupActivity) && com.redeye.parentalmonitor.service.ShotAccessibilityService.isBound())) hilang.add(getString(R.string.setup_access_a11y))
                        if (!isNotificationAccessGranted()) hilang.add(getString(R.string.setup_access_notif))
                        if (!com.redeye.parentalmonitor.utils.UsageAccess.granted(this@SetupActivity)) hilang.add(getString(R.string.setup_access_usage))
                        val adminOn2 = try { (getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager).isAdminActive(android.content.ComponentName(this@SetupActivity, com.redeye.parentalmonitor.receiver.AdminReceiver::class.java)) } catch (_: Exception) { false }
                        if (!adminOn2) hilang.add(getString(R.string.setup_access_admin))
                        if (!com.redeye.parentalmonitor.utils.ScreenCapture.granted()) hilang.add(getString(R.string.setup_access_shot))
                        if (hilang.isNotEmpty()) {
                            dialogAksesTampil = true
                            androidx.appcompat.app.AlertDialog.Builder(this@SetupActivity)
                                .setTitle(getString(R.string.setup_start_missing_title))
                                .setMessage(getString(R.string.setup_start_missing_body, hilang.joinToString("\n") { "• " + it }))
                                .setPositiveButton(getString(R.string.grant_permissions)) { _, _ ->
                                    try { permissionButton.performClick() } catch (_: Exception) { }
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        // Satu dialog per lintasan (issue
                        // #1473): wizard anti-kill langsung
                        // menimpa dialog akses mati pada
                        // lintasan sukses yang sama. Wizard
                        // tetap terjangkau dari tombolnya.
                        if (!dialogAksesTampil && (!isBatteryExempt() || !com.redeye.parentalmonitor.utils.AutoStart.canDrawOverlays(this@SetupActivity))) {
                            showAntiKillWizard()
                        }
                    } catch (_: Exception) {
                    }
                }
            } finally {
                synchronized(startGuard) { startingMonitoring = false }
            }
        }
    }

    private fun isBatteryExempt(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            false
        }
    }

    private fun isNotificationAccessGranted(): Boolean {
        return try {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        } catch (_: Exception) {
            false
        }
    }

    private fun toggleNotifForwarding() {
        val nowToggle = android.os.SystemClock.elapsedRealtime()
        if (nowToggle - lastNotifToggleAt < 2_000L) return
        lastNotifToggleAt = nowToggle
        val currentlyOn = try { prefs.notifForwardEnabled } catch (_: Exception) { false }
        val target = !currentlyOn
        // Mematikan kanal laporan digerbang PIN akses (issue
        // #1322): konsisten dengan model ancaman jalur berhenti
        // monitoring (#1293). Menyalakan tetap satu ketuk.
        // Target ditulis eksplisit (bukan negasi saat eksekusi)
        // agar jeda dialog PIN tak membalik arah sakelar.
        if (!target) {
            verifyStoredAccessPin { applyNotifForwarding(target) }
        } else {
            applyNotifForwarding(target)
        }
    }

    private fun applyNotifForwarding(next: Boolean) {
        if (!isNotificationAccessGranted()) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
            }
            return
        }
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            try { prefs.notifForwardEnabled = next } catch (_: Exception) { }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                Toast.makeText(
                    this@SetupActivity,
                    getString(if (next) R.string.setup_notif_on else R.string.setup_notif_off),
                    Toast.LENGTH_SHORT
                ).show()
                updateStatus()
            }
        }
    }

    private fun requestBatteryExemption() {
        if (isBatteryExempt()) {
            Toast.makeText(this, getString(R.string.setup_battery_on), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startSelfCheck() {
        if (!prefs.isMonitoringEnabled || !MonitoringService.isRunning) {
            Toast.makeText(this, getString(R.string.selfcheck_off), Toast.LENGTH_LONG).show()
            return
        }
        try {
            val intent = Intent(this, MonitoringService::class.java).apply {
                action = MonitoringService.ACTION_LIVENESS_TEST
            }
            ServiceStart.startForeground(this, intent)
            Toast.makeText(this, getString(R.string.selfcheck_started), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAntiKillWizard() {
        val brand = com.redeye.parentalmonitor.utils.AutoStart.manufacturerLabel()
        val batteryOk = isBatteryExempt()
        val overlayOk = com.redeye.parentalmonitor.utils.AutoStart.canDrawOverlays(this)
        val message = buildString {
            append(getString(R.string.antikill_text, brand))
            append("\n\n")
            appendLine(getString(if (batteryOk) R.string.antikill_battery_ok else R.string.antikill_battery_off))
            append(getString(if (overlayOk) R.string.antikill_overlay_ok else R.string.antikill_overlay_off))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.antikill_title))
            .setMessage(message)
            .setPositiveButton(getString(R.string.antikill_autostart)) { _, _ ->
                try {
                    if (!com.redeye.parentalmonitor.utils.AutoStart.open(this)) {
                        Toast.makeText(this, getString(R.string.antikill_unknown), Toast.LENGTH_LONG).show()
                    }
                } catch (_: Exception) {
                }
            }
            .setNeutralButton(getString(R.string.antikill_overlay)) { _, _ ->
                try {
                    if (!com.redeye.parentalmonitor.utils.AutoStart.openOverlaySettings(this)) {
                        Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sendStatusNow() {
        if (!prefs.isConfigured()) {
            Toast.makeText(this, getString(R.string.setup_fill_all), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            NetworkUtils.sweepAuthBlock(prefs)
            if (prefs.credentialError.isNotEmpty()) {
                Toast.makeText(this, getString(R.string.setup_status_failed, prefs.credentialError), Toast.LENGTH_LONG).show()
                return
            }
        } catch (_: Exception) {
        }
        lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            var pending = ""
            try {
                val token = prefs.botToken
                val chatId = prefs.chatId
                val lastSync = prefs.lastSyncTime
                // Muatan Telegram: literal Indonesia SELALU
                // (issue #1526) — dulu dirakit dari string
                // setup_status_live_* sehingga bahasanya
                // mengikuti locale perangkat, melanggar aturan
                // pesan Telegram satu bahasa. Pola teksBerhenti.
                val text = buildString {
                    appendLine("📊 <b>Status</b> (langsung)")
                    appendLine("Pemantauan: " + if (prefs.isMonitoringEnabled) "nyala" else "mati")
                    appendLine("Sinkron terakhir: " + if (lastSync > 0) com.redeye.parentalmonitor.utils.TimeFmt.full(lastSync) else "Tidak pernah")
                    appendLine("Foto terakhir: " + if (prefs.lastPhotoTime > 0) com.redeye.parentalmonitor.utils.TimeFmt.full(prefs.lastPhotoTime) else "Tidak pernah")
                    appendLine("Baterai: " + if (isBatteryExempt()) "tanpa batas" else "dibatasi")
                }
                val url = "https://api.telegram.org/bot$token/sendMessage"
                pending = text
                // Hormati gerbang rate-limit global sebelum
                // menembak (issue #1354): jendela batas yang
                // diketahui komponen lain berarti kiriman ini
                // hampir pasti memanen 429 — antrekan saja.
                val sisaRate = try { NetworkUtils.rateLimitedRemainMs() } catch (_: Exception) { 0L }
                if (sisaRate > 0L) {
                    queueStatusMessage(text)
                    val toastWait = getString(R.string.setup_status_failed, "429")
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        Toast.makeText(this@SetupActivity, toastWait, Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                val resp = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = chatId, text = text))
                val ok = resp.isSuccessful && resp.body()?.ok == true
                var failCode = resp.code()
                if (ok) {
                    // Terkirim = pending DIBERSIHKAN sekarang
                    // (issue #2221, pola #1194): pengecualian
                    // apa pun sesudah titik ini (setter prefs,
                    // Toast, revive) tak boleh jatuh ke catch
                    // yang mengantrekan ulang status yang
                    // sudah diterima Telegram.
                    pending = ""
                    prefs.setCredentialErrorIfCredentialsMatch(token, chatId, "", 0L)
                } else if (resp.code() == 429) {
                    val retryAfter = try {
                        NetworkUtils.parseRetryAfter(resp.errorBody()?.string())
                    } catch (_: Exception) {
                        5L
                    }
                    // Ajarkan jendelanya ke gerbang global
                    // (issue #1354): konsumen 429 lain semua
                    // memanggil noteRateLimited; tanpa ini
                    // layanan/worker menembak menembus jendela
                    // yang masih aktif.
                    try { NetworkUtils.noteRateLimited(retryAfter) } catch (_: Exception) { }
                    try {
                        MessageQueue.getInstance(applicationContext).addMessage(text, true)
                        MessageScheduler.scheduleMessageSendNext(applicationContext, retryAfter * 1000L)
                    } catch (_: Exception) {
                    }
                } else if (resp.code() == 401 || resp.code() == 403) {
                    NetworkUtils.tutupBadanError(resp)
                    markCredentialError(resp.code(), token, chatId)
                    queueStatusMessage(text)
                } else if (resp.code() == 400) {
                    val goneBody = try { resp.errorBody()?.string() } catch (_: Exception) { null }
                    val migratedDirect = NetworkUtils.extractMigratedChatId(goneBody)
                    val storedChatNow = try { prefs.chatId } catch (_: Exception) { chatId }
                    if (migratedDirect != null && migratedDirect != chatId && storedChatNow == chatId) {
                        applyMigratedChatId(chatId, migratedDirect)
                        try {
                            val retryResp = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = migratedDirect, text = text))
                            if (retryResp.isSuccessful && retryResp.body()?.ok == true) {
                                pending = ""
                                prefs.setCredentialErrorIfCredentialsMatch(token, migratedDirect, "", 0L)
                                toastStatusSent()
                                return@launch
                            }
                            failCode = retryResp.code()
                            if (retryResp.code() == 401 || retryResp.code() == 403) {
                                markCredentialError(retryResp.code(), token, migratedDirect)
                            } else if (retryResp.code() == 400) {
                                val retryBody = try { retryResp.errorBody()?.string() } catch (_: Exception) { null }
                                if (NetworkUtils.isChatMissing(retryBody) && NetworkUtils.extractMigratedChatId(retryBody) == null) {
                                    markCredentialError(retryResp.code(), token, migratedDirect)
                                }
                            }
                            NetworkUtils.tutupBadanError(retryResp)
                        } catch (_: Exception) {
                        }
                        queueStatusMessage(text)
                        val toastRetry = getString(R.string.setup_status_failed, failCode.toString())
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            Toast.makeText(this@SetupActivity, toastRetry, Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    if (NetworkUtils.isChatMissing(goneBody)) {
                        markCredentialError(resp.code(), token, chatId)
                    } else {
                        val plain = Html.unescape(text)
                        if (plain != text) {
                            try {
                                val plainResp = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = chatId, text = plain, parseMode = null))
                                if (plainResp.isSuccessful && plainResp.body()?.ok == true) {
                                    pending = ""
                                    toastStatusSent()
                                    return@launch
                                }
                                failCode = plainResp.code()
                                if (plainResp.code() == 401 || plainResp.code() == 403) {
                                    markCredentialError(plainResp.code(), token, chatId)
                                } else if (plainResp.code() == 400) {
                                    val plainBody = try {
                                        plainResp.errorBody()?.string()
                                    } catch (_: Exception) {
                                        null
                                    }
                                    val migratedPlain = NetworkUtils.extractMigratedChatId(plainBody)
                                    val storedChatPlain = try { prefs.chatId } catch (_: Exception) { chatId }
                                    if (migratedPlain != null && migratedPlain != chatId && storedChatPlain == chatId) {
                                        applyMigratedChatId(chatId, migratedPlain)
                                        try {
                                            val retryPlain = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = migratedPlain, text = plain, parseMode = null))
                                            if (retryPlain.isSuccessful && retryPlain.body()?.ok == true) {
                                                pending = ""
                                                toastStatusSent()
                                                return@launch
                                            }
                                            failCode = retryPlain.code()
                                            if (retryPlain.code() == 400) {
                                                val retryPlainBody = try { retryPlain.errorBody()?.string() } catch (_: Exception) { null }
                                                if (NetworkUtils.isChatMissing(retryPlainBody) && NetworkUtils.extractMigratedChatId(retryPlainBody) == null) {
                                                    markCredentialError(retryPlain.code(), token, migratedPlain)
                                                }
                                            }
                                            NetworkUtils.tutupBadanError(retryPlain)
                                        } catch (_: Exception) {
                                        }
                                    } else if (NetworkUtils.isChatMissing(plainBody)) {
                                        markCredentialError(plainResp.code(), token, chatId)
                                    }
                                }
                                NetworkUtils.tutupBadanError(plainResp)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    queueStatusMessage(text)
                } else {
                    NetworkUtils.tutupBadanError(resp)
                    queueStatusMessage(text)
                }
                val toastRes = if (ok) getString(R.string.setup_status_sent) else getString(R.string.setup_status_failed, failCode.toString())
                val toastLen = if (ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    Toast.makeText(this@SetupActivity, toastRes, toastLen).show()
                    if (ok) reviveMonitoringIfNeeded()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                try {
                    if (pending.isNotEmpty()) {
                        MessageQueue.getInstance(applicationContext).addMessage(pending, true)
                        MessageScheduler.scheduleMessageSend(applicationContext)
                    }
                } catch (_: Exception) {
                }
                val failure = getString(R.string.setup_status_failed, redactToken(e.message))
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    Toast.makeText(this@SetupActivity, failure, Toast.LENGTH_LONG).show()
                }
            }
        }
    }


    private fun markCredentialError(code: Int, token: String, chatId: String) {
        try {
            prefs.setCredentialErrorIfCredentialsMatch(token, chatId, code.toString(), System.currentTimeMillis())
        } catch (_: Exception) {
        }
    }

    private fun queueStatusMessage(text: String) {
        try {
            MessageQueue.getInstance(applicationContext).addMessage(text, true)
            MessageScheduler.scheduleMessageSend(applicationContext)
        } catch (_: Exception) {
        }
    }

    private suspend fun toastStatusSent() {
        val toastOk = getString(R.string.setup_status_sent)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            // Penjaga Activity mati (issue #1194, standar
            // #1019): Toast yang melempar di sini tertangkap
            // catch-all pemanggil sebagai kegagalan kirim,
            // padahal statusnya sudah terkirim — pesan yang
            // sama lalu diantrekan ulang menjadi duplikat.
            if (isFinishing || isDestroyed) return@withContext
            Toast.makeText(this@SetupActivity, toastOk, Toast.LENGTH_SHORT).show()
            reviveMonitoringIfNeeded()
        }
    }

    private suspend fun applyMigratedChatId(expectedChatId: String, newChatId: String) {
        // Tulis lewat CAS+commit (issue #1396): setter chatId
        // polos memakai apply() sehingga klaim "diperbarui
        // otomatis" bisa mendahului fakta cakram dan kalah
        // oleh mati proses; jalur layanan sudah memakai
        // setChatIdIfCurrentSync sejak #1377 — samakan.
        val tertulis = try {
            prefs.setChatIdIfCurrentSync(expectedChatId, newChatId)
        } catch (_: Exception) {
            false
        }
        if (!tertulis) return
        try {
            prefs.setCredentialError("", 0L)
        } catch (_: Exception) {
        }
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                chatIdInput.setText(STORED_MASK)
            }
        } catch (_: Exception) {
        }
        queueStatusMessage("\u267B\uFE0F Grup ditingkatkan jadi supergrup \u2014 Chat ID diperbarui otomatis.")
    }

    private fun requestScreenCapture() {
        try {
            if (!shotRequestBusy.compareAndSet(false, true)) return
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            try { shotRequestBusy.set(false) } catch (_: Exception) { }
            Toast.makeText(this, getString(R.string.setup_shot_unsupported), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAccessibilitySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.setup_a11y_restricted_title))
                .setMessage(getString(R.string.setup_a11y_restricted_body))
                .setPositiveButton(getString(R.string.setup_a11y_app_info)) { _, _ -> openAppSettings() }
                .setNeutralButton(getString(R.string.setup_a11y_open_settings)) { _, _ -> launchAccessibilitySettings() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        launchAccessibilitySettings()
    }

    private fun launchAccessibilitySettings() {
        try {
            try {
                prefs.setA11ySettingsGrace(
                    System.currentTimeMillis() + com.redeye.parentalmonitor.utils.TamperGuard.GRACE_MS,
                    android.os.SystemClock.elapsedRealtime() + com.redeye.parentalmonitor.utils.TamperGuard.GRACE_MS,
                    com.redeye.parentalmonitor.receiver.BootReceiver.bootCount(this))
            } catch (_: Exception) {
            }
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            queueStatusMessage(getString(R.string.setup_a11y_how))
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.setup_a11y_how), Toast.LENGTH_LONG).show()
        }
    }

    private fun activateDeviceAdmin() {
        val admin = ComponentName(this, AdminReceiver::class.java)
        try {
            if ((getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager).isAdminActive(admin)) {
                Toast.makeText(this, getString(R.string.setup_admin_on), Toast.LENGTH_SHORT).show()
                return
            }
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_description))
            }
            try {
                prefs.setA11yAdminGrace(
                    System.currentTimeMillis() + com.redeye.parentalmonitor.utils.TamperGuard.GRACE_MS,
                    android.os.SystemClock.elapsedRealtime() + com.redeye.parentalmonitor.utils.TamperGuard.GRACE_MS,
                    com.redeye.parentalmonitor.receiver.BootReceiver.bootCount(this))
            } catch (_: Exception) {
            }
            deviceAdminLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.msg_action_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateStatus() {
        val myStatus = statusSeq.incrementAndGet()
        try { statusJob?.cancel() } catch (_: Exception) { }
        statusJob = lifecycleScope.launch(ioExceptionHandler + kotlinx.coroutines.Dispatchers.IO) {
            val configured = try { prefs.isConfigured() } catch (_: Exception) { false }
            val perms = hasAllPermissions()
            val enabled = try { prefs.isMonitoringEnabled } catch (_: Exception) { false }
            val running = enabled && MonitoringService.isRunning
            val paused = try { prefs.monitoringPaused } catch (_: Exception) { false }
            val bg = com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this@SetupActivity)
            val fg = hasForegroundLocation()
            val exempt = isBatteryExempt()
            val encrypted = try { prefs.isStorageEncrypted } catch (_: Exception) { false }
            val credErr = try { prefs.credentialError } catch (_: Exception) { "" }
            val ownerKnown = try { prefs.ownerUserId != 0L } catch (_: Exception) { false }
            val accessPinActive = try { prefs.accessPin.isNotEmpty() } catch (_: Exception) { false }
            val pairCode = try {
                if (!configured || ownerKnown || accessPinActive) "" else prefs.currentOwnerPairCode()
            } catch (_: Exception) {
                ""
            }
            val ownerLine = if (ownerKnown) "\n" + getString(R.string.setup_status_owner_known)
            else if (accessPinActive) "\n" + getString(R.string.setup_status_owner_unknown_pin)
            else if (pairCode.isNotEmpty()) "\n" + getString(R.string.setup_status_owner_unknown_code, pairCode)
            else "\n" + getString(R.string.setup_status_owner_unknown)
            val notifOn = try { prefs.notifForwardEnabled } catch (_: Exception) { true }
            val shotOn = try { com.redeye.parentalmonitor.utils.ScreenCapture.granted() } catch (_: Exception) { false }
            // Status wajib terhubung, bukan hanya tercantum
            // (issue #1629, keluarga #1606): layanan yang
            // tercantum di pengaturan belum tentu ter-bind,
            // dan status "nyala" dari isEnabled saja bohong.
            val a11yOn = com.redeye.parentalmonitor.service.ShotAccessibilityService.isEnabled(this@SetupActivity) && com.redeye.parentalmonitor.service.ShotAccessibilityService.isBound()
            val postOn = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) true else try { ContextCompat.checkSelfPermission(this@SetupActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED } catch (_: Exception) { false }
            // Keadaan KANAL peringatan (issue #1557): izin
            // POST_NOTIFICATIONS saja tak cukup — kanal yang
            // dimatikan pengguna/OEM menelan semua peringatan
            // lokal secara senyap walau izin diberikan.
            val kanalMati = try {
                val nmStatus = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                nmStatus.getNotificationChannel(com.redeye.parentalmonitor.ParentalMonitorApp.RESUME_CHANNEL_ID)?.importance == android.app.NotificationManager.IMPORTANCE_NONE
            } catch (_: Exception) { false }
            val kanalLine = if (kanalMati) "\n" + getString(R.string.setup_status_channel_off) else ""
            val listener = isNotificationAccessGranted()
            val adminOn = try { (getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager).isAdminActive(ComponentName(this@SetupActivity, AdminReceiver::class.java)) } catch (_: Exception) { false }
            val lastAlive = try { prefs.lastAliveAt } catch (_: Exception) { 0L }
            val lastAliveElapsed = try { prefs.lastAliveElapsed } catch (_: Exception) { 0L }
            val kills = try { prefs.livenessKills } catch (_: Exception) { 0 }
            val heartHours = try { prefs.heartbeatHours } catch (_: Exception) { 0 }
            val nowWallAgo = System.currentTimeMillis()
            val nowElapsedAgo = android.os.SystemClock.elapsedRealtime()
            val aliveAgoMin = if (lastAliveElapsed > 0L && com.redeye.parentalmonitor.utils.BootClock.sameBoot(lastAlive, lastAliveElapsed, nowWallAgo, nowElapsedAgo)) ((nowElapsedAgo - lastAliveElapsed) / 60_000L).coerceAtLeast(0L)
            else if (lastAlive > 0L) ((nowWallAgo - lastAlive) / 60_000L).coerceAtLeast(0L) else -1L
            val testSec = try { prefs.liveTestLastSec } catch (_: Exception) { -1 }
            val testPending = try { prefs.liveTestPending } catch (_: Exception) { false }
            val testLine = if (testPending) getString(R.string.setup_status_selfcheck_running)
            else if (testSec >= 0) getString(R.string.setup_status_selfcheck_sec, testSec)
            else getString(R.string.setup_status_selfcheck_none)
            val livenessLine = "\n" + getString(
                R.string.setup_status_liveness_fmt,
                getString(if (running) R.string.setup_status_alive else R.string.setup_status_dead),
                if (aliveAgoMin >= 0L) getString(R.string.setup_status_alive_ago, aliveAgoMin) else "",
                if (kills > 0) getString(R.string.setup_status_recovered, kills) else "",
                com.redeye.parentalmonitor.utils.Liveness.intervalTextLocalized(this@SetupActivity),
                testLine,
                if (heartHours > 0) getString(R.string.setup_status_heartbeat_hours, heartHours) else getString(R.string.setup_status_heartbeat_off)
            )
            val authLine = if (credErr.isNotEmpty()) "\n" + getString(R.string.setup_status_auth_failed, credErr) else ""
            val usageOn = try { com.redeye.parentalmonitor.utils.UsageAccess.granted(this@SetupActivity) } catch (_: Exception) { false }
            val usageLine = "\n" + getString(R.string.setup_status_usage_fmt, getString(if (usageOn) R.string.setup_status_ready else R.string.setup_status_usage_off))
            val storageReason = try { PreferencesManager.storageFailureReason } catch (_: Exception) { "" }
            val storageLabel = when {
                try { prefs.credentialsLikelyLost } catch (_: Exception) { false } -> getString(R.string.setup_status_storage_lost)
                encrypted -> getString(R.string.setup_status_storage_enc)
                storageReason.isNotEmpty() -> getString(R.string.setup_status_storage_plain_reason, storageReason)
                else -> getString(R.string.setup_status_storage_plain)
            }
            val body = getString(
                R.string.setup_status_fmt,
                if (configured) "OK" else "-",
                if (perms) "OK" else "-",
                if (running && paused) getString(R.string.monitoring_paused) else if (running) getString(R.string.monitoring_active) else getString(R.string.monitoring_inactive)
            ) + "\n" + getString(R.string.setup_status_battery_fmt, getString(if (exempt) R.string.setup_status_battery_free else R.string.setup_status_battery_limited)) +
                "\n" + getString(R.string.setup_status_storage_fmt, storageLabel) +
                authLine + ownerLine + livenessLine + usageLine +
                "\n" + getString(R.string.setup_status_notif_fmt, getString(if (listener && notifOn) R.string.setup_status_forwarded else R.string.setup_status_off)) +
                "\n" + getString(R.string.setup_status_shot_fmt, getString(if (shotOn) R.string.setup_status_allowed else R.string.setup_status_off)) +
                "\n" + getString(R.string.setup_status_a11y_fmt, getString(if (a11yOn) R.string.setup_status_on else R.string.setup_status_off)) +
                "\n" + getString(R.string.setup_status_admin_fmt, getString(if (adminOn) R.string.setup_status_on else R.string.setup_status_off)) +
                "\n" + getString(R.string.setup_status_post_fmt, getString(if (postOn) R.string.setup_status_allowed else R.string.setup_status_blocked)) + kanalLine +
                "\n" + getString(R.string.setup_status_patrol_fmt, try { if (prefs.patrolEnabled) getString(R.string.setup_status_patrol_on, prefs.patrolInterval) else getString(R.string.setup_status_off) } catch (_: Exception) { "-" }) +
                "\n" + getString(
                    R.string.setup_location_fmt,
                    if (fg) "OK" else "-",
                    if (bg) "OK" else "-"
                )
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (myStatus != statusSeq.get()) return@withContext
                statusText.text = body
                toggleButton.text = if (enabled) getString(R.string.disable_monitoring) else getString(R.string.enable_monitoring)
                toggleButton.isEnabled = configured || enabled
                permissionButton.text = when {
                    !perms -> getString(R.string.grant_permissions)
                    !bg -> getString(R.string.setup_bg_request)
                    else -> getString(R.string.msg_permissions_granted)
                }
                notifButton.text = when {
                    !listener -> getString(R.string.setup_notif)
                    notifOn -> getString(R.string.setup_notif_on)
                    else -> getString(R.string.setup_notif_off)
                }
                shotButton.text = if (shotOn) getString(R.string.setup_shot_ok) else getString(R.string.setup_shot)
                a11yButton.text = if (a11yOn) getString(R.string.setup_a11y_on) else getString(R.string.setup_a11y)
            }
        }
    }
}
