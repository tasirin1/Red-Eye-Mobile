package com.redeye.parentalmonitor.utils

import android.content.Context
import android.os.Build
import com.redeye.parentalmonitor.BuildConfig
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.network.TelegramMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

object CrashReporter {

    private const val PENDING_FILE = "crash_pending.txt"
    private const val JOURNAL_FILE = "crash_journal.txt"
    private const val FLAG_FILE = "safe_mode_active.flag"
    private const val MAX_CHARS = 3500
    private const val MAX_FRAMES = 25
    private const val MAX_CAUSES = 4

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val flushing = java.util.concurrent.atomic.AtomicBoolean(false)

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                noteCrash(appContext)
            } catch (_: Exception) {
            }
            try {
                saveNow(appContext, thread, error)
            } catch (_: Exception) {
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
        scope.launch {
            try {
                flushPending(appContext)
            } catch (_: Exception) {
            }
        }
    }

    fun pendingReport(context: Context): String? {
        return try {
            synchronized(saveLock) {
                val file = pendingFile(context.applicationContext)
                if (!file.exists()) null
                else stripElapsed(file.readText()).takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    // internal (bukan private) agar terkunci uji JVM
    // (issue #1312): logika string murni penentu laporan
    // mana yang bertahan/tergabung — pola SettingsBackup.
    internal fun stripElapsed(raw: String): String {
        val nl = raw.indexOf('\n')
        if (nl <= 0) return raw
        return if (raw.substring(0, nl).toLongOrNull() != null) raw.substring(nl + 1) else raw
    }

    fun clearPending(context: Context, sent: String? = null) {
        if (sent == null) {
            synchronized(saveLock) {
                try {
                    pendingFile(context.applicationContext).delete()
                } catch (_: Exception) {
                }
            }
            return
        }
        synchronized(saveLock) {
            try {
                val file = pendingFile(context.applicationContext)
                if (!file.exists()) return
                val raw = file.readText()
                val elapsed0 = raw.substringBefore('\n').toLongOrNull() ?: 0L
                val cur = stripElapsed(raw)
                val rest = if (cur.startsWith(sent)) cur.substring(sent.length).removePrefix("\n---\n") else cur
                if (rest.isBlank()) {
                    file.delete()
                    return
                }
                keepRemainder(file, raw, rest, elapsed0)
            } catch (_: Exception) {
            }
        }
    }

    fun saveNow(context: Context, thread: Thread, error: Throwable, background: Boolean = false) {
        try {
            savePending(context.applicationContext, buildReport(context.applicationContext, thread, error, background))
        } catch (_: Exception) {
        } catch (t: Throwable) {
            // Kelas Error ikut ditangkap (issue #2225):
            // crash OOM bisa membuat buildReport sendiri
            // melempar Error tepat saat memori kritis —
            // laporan untuk crash yang paling penting itu
            // dulu hilang total. Coba laporan minimal.
            try {
                savePending(context.applicationContext, "<b>Force close</b>\n<pre>" + error.javaClass.name + "</pre>")
            } catch (_: Throwable) {
            }
        }
    }

    fun saveNow(context: Context, error: Throwable, background: Boolean = false) {
        saveNow(context, Thread.currentThread(), error, background)
    }

    private fun pendingFile(context: Context): File {
        return File(context.filesDir, PENDING_FILE)
    }

    private fun journalFile(context: Context): File {
        return File(context.filesDir, JOURNAL_FILE)
    }

    // Jurnal crash untuk gerbang mode aman (CrashLoopGate):
    // satu baris cap waktu epoch per crash FATAL (proses
    // mati) — dipanggil hanya dari handler uncaught;
    // laporan latar non-fatal (saveNow background) tidak
    // dihitung, jadi mode aman tak terpicu kegagalan
    // korutin yang tak membunuh proses.
    fun noteCrash(context: Context) {
        try {
            synchronized(saveLock) {
                val file = journalFile(context.applicationContext)
                val lama = if (file.exists()) CrashLoopGate.parse(file.readText()) else emptyList()
                val baru = CrashLoopGate.catat(lama, System.currentTimeMillis())
                // Tulis atomik tmp+rename seperti laporan
                // pending (issue #1939): writeText langsung
                // bisa tersobek dan mengosongkan jurnal.
                writeReportFile(file, CrashLoopGate.serialkan(baru))
            }
        } catch (_: Exception) {
        }
    }

    fun crashJournal(context: Context): List<Long> {
        return try {
            synchronized(saveLock) {
                val file = journalFile(context.applicationContext)
                if (file.exists()) CrashLoopGate.parse(file.readText()) else emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearCrashJournal(context: Context) {
        try {
            synchronized(saveLock) {
                journalFile(context.applicationContext).delete()
            }
        } catch (_: Exception) {
        }
    }

    // Bendera mode aman aktif: keberadaan berkas = aktif.
    // Dipakai layanan untuk memberi tahu transisi masuk/
    // keluar tepat sekali, bukan tiap proses mulai.
    fun safeModeFlag(context: Context): Boolean {
        return try {
            File(context.applicationContext.filesDir, FLAG_FILE).exists()
        } catch (_: Exception) {
            false
        }
    }

    fun setSafeModeFlag(context: Context, aktif: Boolean) {
        try {
            val file = File(context.applicationContext.filesDir, FLAG_FILE)
            if (aktif) file.writeText("1") else file.delete()
        } catch (_: Exception) {
        }
    }

    private val saveLock = Any()

    private fun savePending(context: Context, report: String) {
        synchronized(saveLock) {
            val file = pendingFile(context)
            val prevRaw = try {
                if (file.exists()) file.readText() else ""
            } catch (_: Exception) {
                ""
            }
            val prev = stripElapsed(prevRaw)
            val merged = if (prev.isBlank()) report else (prev + "\n---\n" + report)
            val cap = MAX_CHARS * 2 + 16
            var start = if (merged.length > cap) merged.length - cap else 0
            if (start > 0 && start < merged.length && Character.isLowSurrogate(merged[start]) && Character.isHighSurrogate(merged[start - 1])) start += 1
            // Potong di BATAS laporan (issue #2226): titik
            // potong mentah bisa jatuh di tengah tag/entitas
            // HTML laporan lama sehingga gabungan ditolak
            // Telegram (400). Maju ke pemisah laporan
            // berikutnya agar kepala selalu awal laporan utuh.
            if (start > 0) {
                val sep = merged.indexOf("\n---\n", start)
                if (sep >= 0) start = sep + 5
            }
            val combined = if (start > 0) merged.substring(start) else merged
            val elapsed0 = prevRaw.substringBefore('\n').toLongOrNull() ?: 0L
            val prefix = if (start > 0 || elapsed0 <= 0L) android.os.SystemClock.elapsedRealtime() else elapsed0
            writeReportFile(file, prefix.toString() + "\n" + combined)
        }
    }

    private fun writeReportFile(file: File, text: String) {
        val tmp = File(file.parent, file.name + ".tmp")
        try {
            synchronized(saveLock) {
                tmp.writeText(text)
                if (tmp.renameTo(file)) return
                // rename gagal (lintas volume dsb): jangan
                // copyTo langsung ke berkas tujuan (issue
                // #1283) — penimpaan sepotong-sepotong itu
                // meninggalkan laporan setengah jadi bila
                // proses mati di tengah salinan. Salin ke temp
                // kedua lalu rename dari sana; salinan langsung
                // hanya jalan terakhir.
                val part = File(file.parent, file.name + ".part")
                try {
                    tmp.copyTo(part, overwrite = true)
                    if (part.renameTo(file)) return
                } catch (_: Exception) {
                } finally {
                    try { if (part.exists()) part.delete() } catch (_: Exception) { }
                }
                tmp.copyTo(file, overwrite = true)
            }
        } catch (_: Exception) {
        } finally {
            try {
                if (tmp.exists()) tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun writePendingRest(file: File, elapsed0: Long, rest: String) {
        try {
            writeReportFile(file, (if (elapsed0 > 0L) elapsed0 else android.os.SystemClock.elapsedRealtime()).toString() + "\n" + rest)
        } catch (_: Exception) {
        }
    }

    // internal untuk uji JVM (issue #1312); elapsed0 > 0
    // di uji agar tak menyentuh SystemClock.
    internal fun keepRemainder(file: File, raw: String, rest: String, elapsed0: Long) {
        try {
            synchronized(saveLock) {
                val cur = try { if (file.exists()) file.readText() else null } catch (_: Exception) { null }
                if (cur == null || cur == raw) {
                    if (rest.isBlank()) {
                        try { if (cur != null) file.delete() } catch (_: Exception) { }
                    } else writePendingRest(file, elapsed0, rest)
                    return
                }
                val appended = if (cur.startsWith(raw)) cur.substring(raw.length).removePrefix("\n---\n") else null
                if (appended != null) {
                    val combined = when {
                        rest.isBlank() -> appended
                        appended.isBlank() -> rest
                        else -> rest + "\n---\n" + appended
                    }
                    writePendingRest(file, elapsed0, combined)
                    return
                }
                val curReport = stripElapsed(cur)
                val combined = if (rest.isBlank()) curReport else (curReport + "\n---\n" + rest)
                writePendingRest(file, elapsed0, combined)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun flushPending(context: Context) {
        if (!flushing.compareAndSet(false, true)) return
        try {
            val file = pendingFile(context)
            val raw = try {
                if (!file.exists()) return
                file.readText()
            } catch (_: Exception) {
                return
            }
            if (raw.isBlank()) {
                keepRemainder(file, raw, "", 0L)
                return
            }
            val report = stripElapsed(raw)
            val savedElapsed0 = raw.substring(0, raw.indexOf('\n').takeIf { it > 0 } ?: 0).toLongOrNull() ?: 0L
            if (report.isBlank()) {
                keepRemainder(file, raw, "", 0L)
                return
            }
            if (!NetworkUtils.isNetworkAvailable(context)) return
            try {
                if (NetworkUtils.isAuthBlocked(PreferencesManager.getInstance(context))) return
            } catch (_: Exception) {
            }
            try { PreferencesManager.refreshInstance(context) } catch (_: Exception) { }
            val prefs = PreferencesManager.getInstance(context)
            val token = try {
                prefs.botToken
            } catch (_: Exception) {
                ""
            }
            val chatId = try {
                prefs.chatId
            } catch (_: Exception) {
                ""
            }
            val awaitingLogin = try {
                prefs.accessPin.isNotEmpty() && prefs.ownerUserId == 0L
            } catch (_: Exception) {
                false
            }
            if (awaitingLogin) return
            val monitoringOff = try {
                prefs.userDisabledMonitoring || !prefs.userConsentedMonitoring || !prefs.isMonitoringEnabled
            } catch (_: Exception) {
                false
            }
            if (monitoringOff) return
            try {
                val wallAge = System.currentTimeMillis() - file.lastModified()
                val savedElapsed = savedElapsed0
                // Usia monoton hanya sah bila awalan elapsed
                // terbukti dari boot yang sama (issue #1022):
                // lintas boot, uptime baru yang melampaui
                // awalan lama membuat laporan basi terbaca
                // muda dan lolos batas buang 7 hari.
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                val monoSameBoot = savedElapsed > 0L &&
                    (BootClock.sameBoot(file.lastModified(), savedElapsed, System.currentTimeMillis(), nowElapsed) ||
                        BootClock.sameBootOrClockShift(file.lastModified(), savedElapsed, System.currentTimeMillis(), nowElapsed))
                val monoAge = if (monoSameBoot) nowElapsed - savedElapsed else wallAge
                val age = if (wallAge < 0L && monoAge < 0L) 0L else if (wallAge < 0L) monoAge else if (monoAge < 0L) wallAge else minOf(wallAge, monoAge)
                if (age > 7 * 24 * 60 * 60_000L) {
                    keepRemainder(file, raw, "", 0L)
                    return
                }
            } catch (_: Exception) {
            }
            if (token.isEmpty() || chatId.isEmpty()) return
            try {
                if (NetworkUtils.rateLimitedRemainMs() > 0L) return
            } catch (_: Exception) {
            }
            try {
                val cut = if (report.length > 4000) TextChunk.safeCut(report, 4000) else report.length
                val fitted = report.take(cut)
                val rest = if (cut < report.length) report.substring(cut) else ""
                val url = "https://api.telegram.org/bot$token/sendMessage"
                val response = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = chatId, text = fitted, parseMode = "HTML"))
                // Audit 2264: ok:true saja bukan bukti kirim — wajib ada
                // result.message_id sah (gerbang #2261); tanpa itu
                // laporan dipertahankan (gagal sementara), bukan dihapus.
                if (response.isSuccessful && response.body()?.ok == true && TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                    if (rest.isBlank()) {
                        keepRemainder(file, raw, "", 0L)
                    } else {
                        keepRemainder(file, raw, rest, savedElapsed0)
                    }
                } else if (response.code() == 429) {
                    try {
                        NetworkUtils.noteRateLimited(NetworkUtils.parseRetryAfter(response.errorBody()?.string()))
                    } catch (_: Exception) {
                    }
                } else if (response.code() == 401 || response.code() == 403) {
                    NetworkUtils.tutupBadanError(response)
                    try {
                        prefs.setCredentialErrorIfCredentialsMatch(token, chatId, response.code().toString(), System.currentTimeMillis())
                    } catch (_: Exception) {
                    }
                } else if (response.code() == 400) {
                    val body = try {
                        response.errorBody()?.string()
                    } catch (_: Exception) {
                        null
                    }
                    if (NetworkUtils.isChatMissing(body)) {
                        val adopted = try {
                            NetworkUtils.adoptMigratedChat(prefs, body, chatId, refresh = {}, announce = {})
                        } catch (_: Exception) {
                            false
                        }
                        if (!adopted) {
                            try {
                                prefs.setCredentialErrorIfCredentialsMatch(token, chatId, "400", System.currentTimeMillis())
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (!NetworkUtils.isChatMissing(body)) {
                        var permanentReject = false
                        val delivered: Boolean = try {
                            val plain = Html.unescape(fitted)
                            val plainResp = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = chatId, text = plain, parseMode = null))
                            // Audit 2264: jalur kirim-ulang plaintext memakai
                            // gerbang message_id yang sama — tanpa itu laporan
                            // dipertahankan, bukan dihapus.
                            if (plainResp.isSuccessful && plainResp.body()?.ok == true && TelegramSendPolicy.hasValidMessageId(plainResp.body()?.result)) {
                                true
                            } else if (plainResp.code() == 429) {
                                try {
                                    NetworkUtils.noteRateLimited(NetworkUtils.parseRetryAfter(plainResp.errorBody()?.string()))
                                } catch (_: Exception) { }
                                false
                            } else if (plainResp.code() == 401 || plainResp.code() == 403) {
                                try { prefs.setCredentialErrorIfCredentialsMatch(token, chatId, plainResp.code().toString(), System.currentTimeMillis()) } catch (_: Exception) { }
                                NetworkUtils.tutupBadanError(plainResp)
                                false
                            } else if (plainResp.code() == 400) {
                                val fbBody = try { plainResp.errorBody()?.string() } catch (_: Exception) { null }
                                if (NetworkUtils.isChatMissing(fbBody)) {
                                    val adopted = try {
                                        NetworkUtils.adoptMigratedChat(prefs, fbBody, chatId, refresh = {}, announce = {})
                                    } catch (_: Exception) {
                                        false
                                    }
                                    if (!adopted) {
                                        try { prefs.setCredentialErrorIfCredentialsMatch(token, chatId, "400", System.currentTimeMillis()) } catch (_: Exception) { }
                                    }
                                } else {
                                    permanentReject = true
                                }
                                false
                            } else {
                                NetworkUtils.tutupBadanError(plainResp)
                                false
                            }
                        } catch (_: Exception) {
                            false
                        }
                        if (delivered) {
                            if (rest.isBlank()) {
                                keepRemainder(file, raw, "", 0L)
                            } else {
                                keepRemainder(file, raw, rest, savedElapsed0)
                            }
                        } else if (permanentReject) {
                            val sep = report.indexOf("\n---\n")
                            if (sep >= 0) {
                                keepRemainder(file, raw, report.substring(sep + 5), savedElapsed0)
                            } else {
                                // Lewat keepRemainder juga
                                // (issue #1989): delete telanjang
                                // di luar saveLock menghapus
                                // laporan baru yang digabungkan
                                // savePending selama jendela
                                // jaringan sejak raw dibaca.
                                // Cap usia 0L, bukan
                                // savedElapsed0 (issue #1997):
                                // sisa kosong berarti tak ada
                                // isi laporan tertolak yang
                                // bertahan -- yang ditulis ulang
                                // hanya laporan baru hasil
                                // gabungan, jadi umurnya mulai
                                // segar seperti lima situs
                                // saudara; mewarisi cap lahir
                                // laporan tertolak bisa membuat
                                // gerbang buang 7 hari membuang
                                // laporan baru sebelum terkirim.
                                keepRemainder(file, raw, "", 0L)
                            }
                        }
                    }
                } else {
                    NetworkUtils.tutupBadanError(response)
                }
            } catch (_: Exception) {
            }
        } finally {
            flushing.set(false)
        }
    }

    // Badan error respons yang tak dibaca ditutup agar
    // koneksinya kembali ke pool bersama (issue #1352,
    // keluarga #950/#1337).
    private fun safeTake(text: String, max: Int): String {
        return text.take(TextChunk.safeCut(text, max))
    }

    private fun buildReport(context: Context, thread: Thread, error: Throwable, background: Boolean = false): String {
        val body = StringBuilder()
        body.append("v").append(BuildConfig.VERSION_NAME)
            .append(" api").append(Build.VERSION.SDK_INT)
            .append(' ').append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append('\n').append(thread.name).append('\n')
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSES) {
            if (depth > 0) body.append("Caused by: ")
            body.append(current.javaClass.name).append(": ").append(current.message ?: "").append('\n')
            val frames = current.stackTrace.take(MAX_FRAMES)
            for (frame in frames) {
                body.append("  at ").append(frame.className).append('.').append(frame.methodName)
                    .append(" (").append(frame.fileName ?: "?").append(':').append(frame.lineNumber).append(")\n")
            }
            current = current.cause
            depth++
        }
        var raw = body.toString()
        val secrets = try {
            val prefs = PreferencesManager.getInstance(context)
            // Rahasia pemulihan ikut diredaksi (issue
            // #2224): daftar lama hanya menutup token/chat/
            // PIN akses, jadi pesan pengecualian jalur
            // restore bisa membawa rahasia pemulihan apa
            // adanya ke laporan.
            // Daftar diperluas (issue #2252): kode pairing
            // 6 digit, owner user ID, dan chat ID migrasi
            // (diektrak dari teks laporan — pra-adopsi ia
            // hanya hidup di sana, bukan di prefs; pasca-
            // adopsi ia sama dengan chatId). Owner ID 0
            // (belum login) sengaja dikosongkan: "0" sebagai
            // rahasia akan menutupi setiap angka 0 di laporan.
            val ownerId = prefs.ownerUserId
            arrayOf(
                prefs.botToken,
                prefs.chatId,
                prefs.accessPin,
                prefs.peekRestoreCodeSecret(),
                prefs.peekOwnerPairCode(),
                if (ownerId != 0L) ownerId.toString() else "",
                NetworkUtils.extractMigratedChatIdForRedaction(raw) ?: ""
            )
        } catch (_: Exception) {
            emptyArray()
        }
        raw = Redact.token(raw, *secrets)
        if (raw.length > MAX_CHARS) raw = safeTake(raw, MAX_CHARS)
        val escaped = Html.escape(raw)
        val title = if (background) "<b>Kegagalan background (aplikasi tetap jalan)</b>" else "<b>Force close</b>"
        val full = title + "\n<pre>" + escaped + "</pre>"
        if (full.length <= 4000) return full
        val keep = TextChunk.safeCut(escaped, (4000 - title.length - 42).coerceAtLeast(500))
        return title + "\n<pre>" + safeTake(escaped, keep) + "</pre>"
    }

}
