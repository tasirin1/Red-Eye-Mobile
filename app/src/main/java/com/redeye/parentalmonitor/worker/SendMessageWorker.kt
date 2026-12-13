package com.redeye.parentalmonitor.worker

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.redeye.parentalmonitor.ParentalMonitorApp
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.data.MessageQueue
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.network.TelegramMessage
import com.redeye.parentalmonitor.utils.Html
import com.redeye.parentalmonitor.utils.MessageScheduler
import com.redeye.parentalmonitor.utils.NetworkUtils
import com.redeye.parentalmonitor.utils.TelegramSendPolicy
import kotlinx.coroutines.delay

class SendMessageWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private val activeRuns = java.util.concurrent.atomic.AtomicInteger(0)

        @Volatile
        private var lastSendOkNoteAt = 0L

        // Audit 2237: slot notifikasi sama dengan
        // MonitoringService.AUTH_NOTIF_ID — satu pengingat
        // auth, bukan dua tumpuk; layanan membatalkannya
        // saat kirim sukses (noteSendOk).
        private const val CRED_DEAD_NOTIF_ID = 5
        private const val CRED_DEAD_THROTTLE_MS = 6 * 60 * 60_000L

        @Volatile
        private var lastCredDeadElapsed = 0L

        // Audit 2237: penanda pengingat terpajang (issue
        // #1926) — nilai awal true, sisa proses sebelumnya
        // bisa masih terpajang dan kirim sukses pertama
        // wajib membersihkannya.
        @Volatile
        private var credDeadNotifPosted = true

        fun isRunning(): Boolean = activeRuns.get() > 0
    }

    private val credsTouched = java.util.concurrent.atomic.AtomicBoolean(true)
    private val credListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> credsTouched.set(true) }

    // Potongan tertolak yang pencatatannya menunggu
    // bukti hapus asal oleh pemanggil (issue #2064):
    // kunci = id pesan asal, nilai = jumlah potongan.
    private val potonganTertolakTertunda = mutableMapOf<String, Int>()

    private val messageQueue: MessageQueue by lazy { MessageQueue.getInstance(applicationContext) }
    private val preferencesManager: PreferencesManager by lazy {
        try { PreferencesManager.refreshInstance(context.applicationContext) } catch (_: Exception) { }
        PreferencesManager.getInstance(context.applicationContext)
    }

    override suspend fun doWork(): Result {
        val runStartedElapsed = android.os.SystemClock.elapsedRealtime()
        // Epoch reservasi pekerjaan ini (issue #2381).
        val epochRun = inputData.getLong(MessageScheduler.KEY_OUTSTANDING_EPOCH, -1L)
        // Penjaga run-tunggal (issue #1103): pola yang sama
        // dengan BootRestartWorker. Tanpa ini, ekor run lama
        // yang dibatalkan REPLACE bisa berjalan bersama run
        // pengganti dari snapshot antrean yang sama — pesan
        // terkirim dua kali dan kegagalan terhitung dua kali.
        // Run yang ditolak selesai sebagai sukses senyap;
        // run yang sedang berjalan tetap menguras antrean.
        if (activeRuns.getAndIncrement() > 0) {
            activeRuns.decrementAndGet()
            // Jaring pengaman antrean (issue #1294): asumsi
            // "run yang berjalan tetap menguras" runtuh bila
            // run itu ekor yang SEDANG dibatalkan (jalur heal
            // /clearqueue cancel->enqueue: ekor lama bisa masih
            // flushSync sampai 5 dtk saat pengganti tiba di
            // sini, lalu ekor itu pergi lewat jalur batal yang
            // tak menjadwalkan apa pun). Sisakan satu run
            // tertunda APPEND_OR_REPLACE: pada run sehat ia
            // hanya menemukan antrean kosong, pada ekor sekarat
            // ia yang menyelamatkan antrean dari menunggu
            // watchdog +-15 menit.
            // Lepaskan slot outstandingSends milik run ini
            // (issue #1313): reservasi dibuat saat penjadwalan
            // dan jalur lolos penjaga melepaskannya di finally —
            // cabang tertolak kembali TANPA finally itu, jadi
            // tiap penolakan membocorkan satu slot permanen dan
            // ±3 penolakan menjenuhkan MAX_OUTSTANDING_SEND,
            // meredam semua penjadwalan kirim per jendela
            // self-heal. Invariant kini: setiap doWork
            // melepaskan tepat satu slot (di sini, atau finally).
            try {
                MessageScheduler.onSendRunFinished(epochRun)
            } catch (_: Exception) {
            }
            try {
                MessageScheduler.scheduleMessageSendNext(applicationContext, 15_000L)
            } catch (_: Exception) {
            }
            return Result.success()
        }
        try { preferencesManager.registerChangeListener(credListener) } catch (_: Exception) { }
        try {
            return try {
                doWorkInternal()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Jalur batal ikut meninggalkan jadwal (issue
                // #1294): pembatalan REPLACE menjanjikan run
                // pengganti, tetapi pengganti itu bisa ditolak
                // penjaga run-tunggal oleh ekor run INI — jadwal
                // tertunda di sini (APPEND_OR_REPLACE, tak
                // membatalkan siapa pun) menutup celahnya.
                // Pengecualian (issue #1320): pembatalan SENGAJA
                // owner (cancelMessageSend sejak run ini mulai)
                // TIDAK dibangkitkan lagi — rantai yang baru
                // dibatalkan untuk berhenti monitoring/logout
                // tak boleh hidup kembali sebagai pekerjaan
                // hantu walau run-nya berhenti di gerbang
                // prasyarat.
                if (!MessageScheduler.deliberateCancelAtOrAfter(runStartedElapsed)) {
                    try {
                        MessageScheduler.scheduleMessageSendNext(applicationContext, 15_000L)
                    } catch (_: Exception) {
                    }
                }
                throw e
            } catch (e: Exception) {
                // Catat kegagalan total (issue #965): pola lama
                // menelannya senyap sebagai sukses — kegagalan
                // deterministik berputar tiap ±60 detik tanpa
                // jejak apa pun untuk didiagnosis.
                // Jejak diredaksi sebagai teks (issue #2303, pola
                // #2285): argumen throwable mentah mencetak
                // e.toString() tanpa redaksi sebagai baris pertama
                // jejak di logcat.
                val jejak = com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))
                android.util.Log.e("SendMessageWorker", "doWork gagal total, jadwal ulang 60 dtk: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n$jejak")
                try {
                    MessageScheduler.scheduleMessageSendNext(applicationContext, 60_000L)
                } catch (_: Exception) {
                }
                Result.success()
            }
        } finally {
            try { preferencesManager.unregisterChangeListener(credListener) } catch (_: Exception) { }
            try {
                activeRuns.updateAndGet { if (it > 0) it - 1 else 0 }
            } catch (_: Exception) {
            }
            try {
                MessageScheduler.onSendRunFinished(epochRun)
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun doWorkInternal(): Result {
        guardPreconditions()?.let { return it }

        val runGen = messageQueue.queueGeneration()
        // Prioritas jalan lebih dulu dalam putaran ini (issue #846):
        // sebelumnya urutan kirim murni FIFO sehingga pesan prioritas
        // di posisi 100 menunggu lima putaran worker. Urutan di dalam
        // kelas yang sama tetap FIFO (pengurutan stabil).
        // Penuaan antrean (issue #1513): pesan biasa yang
        // sudah menunggu > 60 menit naik ke tingkat atas
        // (di bawah prioritas sejati) — tanpa ini arus
        // prioritas ramai membuat laporan biasa kelaparan
        // sampai tereviksi/kedaluwarsa. Urutan stabil:
        // FIFO tetap berlaku di dalam tingkat yang sama.
        val nowWallAging = System.currentTimeMillis()
        val queue = messageQueue.getQueue().sortedWith(
            compareByDescending<com.redeye.parentalmonitor.data.models.QueuedMessage> { it.priority || (nowWallAging - it.timestamp > 60 * 60_000L) }
                .thenByDescending { it.priority }
        )
        if (queue.isEmpty()) {
            return Result.success()
        }

        val sentIds = mutableListOf<String>()
        val failedIds = mutableListOf<String>()
        val rejectedIds = mutableListOf<String>()
        var authCode = 0
        var rateLimitedSecs = 0L
        var processed = 0
        val runToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
        val runChatId = try { preferencesManager.chatId } catch (_: Exception) { "" }
        if (runToken.isEmpty() || runChatId.isEmpty()) return Result.success()
        var credsChanged = false
        var flushedSent = 0

        var queueCleared = false
        var pausedMidLoop = false
        val runDeadlineAt = android.os.SystemClock.elapsedRealtime() + 8 * 60_000L
        for (queuedMessage in queue) {
            try {
                if (messageQueue.queueGeneration() != runGen) {
                    queueCleared = true
                    break
                }
            } catch (_: Exception) {
            }
            if (ownerLoginPending()) {
                break
            }
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                pausedMidLoop = true
                rescheduleIn30Min(true)
                break
            }
            val rateRemainMs = try { NetworkUtils.rateLimitedRemainMs() } catch (_: Exception) { 0L }
            if (rateRemainMs > 0L) {
                rateLimitedSecs = (rateRemainMs + 999L) / 1000L
                break
            }
            if (processed >= 20 || android.os.SystemClock.elapsedRealtime() >= runDeadlineAt) {
                break
            }
            if (credsTouched.getAndSet(false)) {
                val curToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
                val curChat = try { preferencesManager.chatId } catch (_: Exception) { "" }
                if (curToken.isEmpty() || curChat.isEmpty()) {
                    break
                }
                if (curToken != runToken || curChat != runChatId) {
                    credsChanged = true
                    break
                }
            }
            processed++
            try {
                val outcome = sendMessage(queuedMessage.message, runToken, runChatId, queuedMessage.retryCount, queuedMessage.id, runDeadlineAt, queuedMessage.priority, runGen, queuedMessage.chunksSent)
                when (outcome) {
                    is SendOutcome.Sent -> {
                        sentIds.add(queuedMessage.id)
                        noteSendOk()
                        // Hapus dari antrean per kelompok, bukan
                        // per pesan (issue #946): satu penghapusan
                        // memaksa tulis sinkron SELURUH antrean ke
                        // disk, jadi drain 20 pesan dulu membayar
                        // 20 tulis penuh. Checkpoint tiap 10 pesan
                        // + titik flush batch yang sudah ada di
                        // bawah membereskan sisanya; bila proses
                        // mati di tengah drain, paling banyak 9
                        // pesan terkirim yang terkirim ulang
                        // (arah gagal aman: ganda, bukan hilang).
                        if (sentIds.size - flushedSent >= 10) {
                            try {
                                if (messageQueue.removeMessages(sentIds)) {
                                    flushedSent = sentIds.size
                                    catatTertundaSesudahHapus(sentIds, runGen)
                                }
                            } catch (_: Exception) {
                            }
                        }
                        delay(100)
                    }
                    is SendOutcome.RateLimited -> {
                        rateLimitedSecs = outcome.retryAfterSecs
                        break
                    }
                    is SendOutcome.AuthFailed -> {
                        authCode = outcome.code
                        break
                    }
                    SendOutcome.Rejected -> {
                        rejectedIds.add(queuedMessage.id)
                    }
                    SendOutcome.Failed -> {
                        failedIds.add(queuedMessage.id)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (sentIds.size > flushedSent) {
                    try {
                        if (messageQueue.removeMessages(sentIds)) catatTertundaSesudahHapus(sentIds, runGen)
                        messageQueue.flushSync()
                    } catch (_: Exception) {
                    }
                }
                throw e
            } catch (e: Exception) {
                // Redaksi standar (issue #1170): Redact.token
                // juga menangkap bentuk token dari pola, bukan
                // hanya snapshot berjalan.
                val detail = com.redeye.parentalmonitor.utils.Redact.token(e.message, runToken, runChatId)
                android.util.Log.e("SendMessageWorker", "Exception processing message: $detail")
                failedIds.add(queuedMessage.id)
                continue
            }
        }

        if (credsChanged) {
            if (!queueCleared && sentIds.size > flushedSent) {
                try {
                    if (messageQueue.removeMessages(sentIds)) catatTertundaSesudahHapus(sentIds, runGen)
                    messageQueue.flushSync()
                } catch (_: Exception) {
                }
            }
            try {
                com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(applicationContext)
            } catch (_: Exception) {
            }
            return Result.success()
        }
        if (!queueCleared && sentIds.size > flushedSent) {
            try {
                if (messageQueue.removeMessages(sentIds)) catatTertundaSesudahHapus(sentIds, runGen)
            } catch (_: Exception) {
            }
        }
        if (!queueCleared && rejectedIds.isNotEmpty() && credsSame(runToken, runChatId)) {
            val removedRejected = try {
                messageQueue.removeMessages(rejectedIds)
            } catch (_: Exception) {
                false
            }
            if (removedRejected) {
                // Gerbang generasi (issue #2071, pola
                // #822): penolakan pra-wipe tidak dicatat
                // ke buku besar generasi baru.
                val genSama = try { messageQueue.queueGeneration() == runGen } catch (_: Exception) { true }
                if (genSama) {
                    try {
                        messageQueue.noteRejectedDrops(rejectedIds.size.toLong())
                    } catch (_: Exception) {
                    }
                }
            }
            android.util.Log.w("SendMessageWorker", "Dropped ${rejectedIds.size} permanently rejected message(s) (HTTP 4xx)")
        } else if (rejectedIds.isNotEmpty()) {
            android.util.Log.w("SendMessageWorker", "Keeping ${rejectedIds.size} rejected message(s) for retry under fresh credentials")
        }
        try {
            messageQueue.flushSync()
        } catch (_: Exception) {
        }

        // Audit 2237: laporan drop tetap jalan walau auth/
        // rate-limit gagal — dulu handleAuthOrRate kembali
        // duluan dan reportDrops tak pernah jalan selama
        // kredensial mati. Hasil registrasi transient dari
        // handleAuthOrRate diteruskan agar reportDrops tak
        // mendaftarkannya dua kali (retryCount +1 per
        // pendaftaran — anggaran retry hangus 2x).
        val (authOrRateResult, alreadyRegistered) = handleAuthOrRate(authCode, rateLimitedSecs, failedIds, queueCleared, runToken, runChatId)
        val credsSameNow = credsSame(runToken, runChatId)
        // Penanda auth hanya dihapus bila run ini tak
        // mengalami penolakan auth (issue #2322): pesan
        // awal terkirim lalu token dicabut di tengah run
        // membuat handleAuthOrRate baru saja memasang
        // penanda — menghapusnya di sini mematikan
        // gerbang auth dan worker membakar run tiap
        // pesan baru.
        if (sentIds.isNotEmpty() && credsSameNow && authCode == 0) {
            preferencesManager.setCredentialErrorIfCredentialsMatch(runToken, runChatId, "", 0L)
        }
        val pausedAtTail = try { preferencesManager.monitoringPaused } catch (_: Exception) { false }
        val transientMaxRetry = if (pausedAtTail) 0 else reportDrops(failedIds, rejectedIds, queueCleared, queue, runToken, runChatId, alreadyRegistered)
        if (authOrRateResult != null) {
            return authOrRateResult
        }
        if (messageQueue.getQueueSize() > 0) {
            if (!pausedMidLoop) {
                try {
                    val backoffMs = if (failedIds.isNotEmpty() && !queueCleared) (60_000L shl transientMaxRetry.coerceIn(0, 3)).coerceAtMost(900_000L) else 0L
                    MessageScheduler.scheduleMessageSendNext(applicationContext, backoffMs)
                } catch (_: Exception) {
                }
            }
            return Result.success()
        }
        return Result.success()
    }

    private fun ownerLoginPending(): Boolean {
        // Dijaga (issue #2184): dua baca penyimpanan
        // terenkripsi ini dulu telanjang di kepala loop
        // kirim — lemparan sesaat lolos ke penangkap umum
        // doWork yang mengembalikan success TANPA
        // pembersihan sentIds, jadi pesan terkirim tetap
        // di antrean dan terkirim ulang pada run berikut.
        return try {
            preferencesManager.accessPin.isNotEmpty() && preferencesManager.ownerUserId == 0L
        } catch (_: Exception) {
            false
        }
    }

    private fun rescheduleIn30Min(onlyIfQueued: Boolean) {
        try {
            if (!onlyIfQueued || messageQueue.getQueueSize() > 0) {
                MessageScheduler.scheduleMessageSendNext(applicationContext, 30 * 60_000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun guardPreconditions(): Result? {
        try {
            messageQueue.tryRestorePersistent()
        } catch (_: Exception) {
        }
        if (!preferencesManager.isConfigured()) {
            rescheduleIn30Min(true)
            return Result.success()
        }
        if (ownerLoginPending()) {
            rescheduleIn30Min(true)
            return Result.success()
        }
        if (preferencesManager.userDisabledMonitoring || !preferencesManager.userConsentedMonitoring || !preferencesManager.isMonitoringEnabled) {
            return Result.success()
        }
        if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
            rescheduleIn30Min(true)
            return Result.success()
        }
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            // Audit 2237: blokir auth berulang tetap
            // memberi sinyal lokal (throttle 6 jam di
            // dalam) — dulu run ini pulang senyap tiap
            // 30 menit sampai antrean membusuk.
            notifyCredentialDead()
            rescheduleIn30Min(false)
            return Result.success()
        }
        val rateRemain = NetworkUtils.rateLimitedRemainMs()
        if (rateRemain > 0L) {
            try {
                MessageScheduler.scheduleMessageSendNext(applicationContext, rateRemain)
            } catch (_: Exception) {
            }
            return Result.success()
        }
        return null
    }

    // Pemberitahuan "pesan dibuang" sesudah mentok percobaan
    // (issue #984): dulu blok ini tersalin persis dua kali —
    // di jalur kode auth dan di jalur rate-limit.
    private fun notifyExhaustedDrops(authDropped: Int) {
        try {
            messageQueue.noteExhaustedDrops(authDropped.toLong())
        } catch (_: Exception) {
        }
        val queued = try {
            messageQueue.addMessage("⚠️ $authDropped pesan dalam antrean dibuang (sudah mentok percobaan).", true)
        } catch (_: Exception) {
            false
        }
        if (queued) {
            try {
                val taken = messageQueue.takeExhaustedDrops()
                if (taken > authDropped) messageQueue.restoreExhaustedDrops(taken - authDropped)
            } catch (_: Exception) {
            }
            try {
                MessageScheduler.scheduleMessageSend(applicationContext)
            } catch (_: Exception) {
            }
        }
    }

    // Audit 2237: mengembalikan juga hasil pendaftaran
    // transient agar pemanggil bisa meneruskannya ke
    // reportDrops tanpa mendaftar dua kali.
    private fun handleAuthOrRate(
        authCode: Int,
        rateLimitedSecs: Long,
        failedIds: List<String>,
        queueCleared: Boolean,
        runToken: String,
        runChatId: String
    ): Pair<Result?, Pair<List<String>, Int>?> {
        var registered: Pair<List<String>, Int>? = null
        var authDropped = 0
        val sameCreds = credsSame(runToken, runChatId)
        if ((authCode != 0 || rateLimitedSecs > 0) && !queueCleared && failedIds.isNotEmpty() && sameCreds) {
            try {
                if (NetworkUtils.isNetworkAvailable(applicationContext)) {
                    registered = messageQueue.registerTransientFailures(failedIds)
                    authDropped = registered.first.size
                }
            } catch (_: Exception) {
            }
        }
        if (authCode != 0) {
            val marked = preferencesManager.setCredentialErrorIfCredentialsMatch(
                runToken,
                runChatId,
                authCode.toString(),
                System.currentTimeMillis()
            )
            if (!marked) {
                // #2129: pesan yang sudah gugur di registerTransientFailures tetap
                // dicatat walau penanda galat kredensial gagal dipasang.
                if (authDropped > 0 && !queueCleared && sameCreds) {
                    notifyExhaustedDrops(authDropped)
                }
                MessageScheduler.scheduleMessageSend(applicationContext)
                return Pair(Result.success(), registered)
            }
            android.util.Log.e("SendMessageWorker", "Auth rejected ($authCode), keeping queued messages until credentials are fixed")
            // Audit 2237: sinyal lokal pertama saat
            // kredensial mati terdeteksi — dulu hanya
            // Log.e dan flag yang baru terlihat bila
            // owner membuka Setup di HP anak.
            notifyCredentialDead()
            if (authDropped > 0 && !queueCleared && sameCreds) {
                notifyExhaustedDrops(authDropped)
            }
            return Pair(Result.success(), registered)
        }

        if (rateLimitedSecs > 0) {
            NetworkUtils.noteRateLimited(rateLimitedSecs)
            try {
                MessageScheduler.scheduleMessageSendNext(applicationContext, rateLimitedSecs * 1000L)
            } catch (_: Exception) {
            }
            if (authDropped > 0 && !queueCleared && sameCreds) {
                notifyExhaustedDrops(authDropped)
            }
            return Pair(Result.success(), registered)
        }
        return Pair(null, registered)
    }

    // Audit 2237: pengingat lokal saat kredensial Telegram
    // mati — pola BootRestartWorker.postSetupReminder, teks
    // samaran yang sama dengan pengingat auth
    // MonitoringService (judul/teks tak menyebut bot/token,
    // issue #741/#1412), throttle 6 jam seperti di sana.
    // Hanya bila ada pesan tertahan: antrean kosong tak
    // butuh sinyal. Dibatalkan layanan saat kirim sukses
    // (MonitoringService.noteSendOk, issue #1556).
    private fun notifyCredentialDead() {
        try {
            if (messageQueue.getQueueSize() <= 0) return
        } catch (_: Exception) {
            return
        }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val lastElapsed = lastCredDeadElapsed
        if (lastElapsed != 0L && nowElapsed - lastElapsed < CRED_DEAD_THROTTLE_MS) return
        val nowWall = System.currentTimeMillis()
        try {
            val meta = applicationContext.getSharedPreferences(PreferencesManager.BOOT_META_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val lastWall = meta.getLong("last_cred_dead_wall", 0L)
            val sinceLast = nowWall - lastWall
            if (lastWall != 0L && sinceLast > -CRED_DEAD_THROTTLE_MS && sinceLast < CRED_DEAD_THROTTLE_MS) return
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                androidx.core.content.ContextCompat.checkSelfPermission(applicationContext, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
        } catch (_: Exception) {
        }
        try {
            val tap = android.app.PendingIntent.getActivity(
                applicationContext,
                0,
                Intent(applicationContext, com.redeye.parentalmonitor.ui.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(applicationContext, ParentalMonitorApp.RESUME_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(applicationContext.getString(R.string.app_name))
                .setContentText(applicationContext.getString(R.string.auth_reminder_text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            if (manager == null) {
                android.util.Log.w("SendMessageWorker", "NotificationManager tak tersedia; pengingat kredensial dilewati")
                return
            }
            manager.notify(CRED_DEAD_NOTIF_ID, notification)
            credDeadNotifPosted = true
            lastCredDeadElapsed = nowElapsed
            try {
                applicationContext.getSharedPreferences(PreferencesManager.BOOT_META_PREFS_NAME, android.content.Context.MODE_PRIVATE).edit().putLong("last_cred_dead_wall", nowWall).apply()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun reportDrops(
        failedIds: List<String>,
        rejectedIds: List<String>,
        queueCleared: Boolean,
        queue: List<com.redeye.parentalmonitor.data.models.QueuedMessage>,
        runToken: String,
        runChatId: String,
        alreadyRegistered: Pair<List<String>, Int>? = null
    ): Int {
        var transientMaxRetry = 0
        val dropParts = mutableListOf<String>()
        var dropTotal = 0
        var dropSample = ""
        var expiredTaken = 0L
        var overflowTaken = 0L
        var prioTaken = 0L
        var exhaustedTaken = 0L
        var rejectedTaken = 0L
        var corruptTaken = 0L
        val sameCreds = credsSame(runToken, runChatId)
        // Generasi antrean saat pengambilan (issue #822): bila
        // /clearqueue berjalan di tengah laporan ini, restore di
        // bawah tak boleh membangkitkan angka pra-pembersihan.
        val dropGen = try { messageQueue.queueGeneration() } catch (_: Exception) { -1L }
        if (!queueCleared && sameCreds) {
            try {
                val expired = messageQueue.takeExpiredDrops()
                if (expired > 0L) {
                    expiredTaken = expired
                    dropTotal += expired.toInt()
                    dropParts.add("$expired kedaluwarsa (lebih dari 7 hari)")
                }
                val overflow = messageQueue.takeOverflowDrops()
                if (overflow > 0L) {
                    overflowTaken = overflow
                    dropTotal += overflow.toInt()
                    val prio = try { messageQueue.takePriorityDrops() } catch (_: Exception) { 0L }
                    prioTaken = prio
                    dropParts.add("$overflow paling lama di antrean (antrean penuh saat offline)" + if (prio > 0L) ", termasuk $prio prioritas" else "")
                }
            } catch (_: Exception) {
            }
        }
        if (!queueCleared && failedIds.isNotEmpty() && sameCreds) {
            val online = try {
                NetworkUtils.isNetworkAvailable(applicationContext)
            } catch (_: Exception) {
                true
            }
            if (online) {
                try {
                    // Audit 2237: pakai hasil pendaftaran
                    // handleAuthOrRate bila ada — mendaftar
                    // ulang membakar anggaran retry 2x, dan
                    // noteExhaustedDrops-nya sudah dibayar
                    // notifyExhaustedDrops di sana.
                    val droppedT = alreadyRegistered ?: messageQueue.registerTransientFailures(failedIds)
                    val dropped = droppedT.first
                    transientMaxRetry = maxOf(transientMaxRetry, droppedT.second)
                    if (dropped.isNotEmpty() && sameCreds) {
                        android.util.Log.w("SendMessageWorker", "Dropped ${dropped.size} message(s) after max retries")
                        if (alreadyRegistered == null) {
                            try {
                                messageQueue.noteExhaustedDrops(dropped.size.toLong())
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (!queueCleared && sameCreds) {
            try {
                val exhausted = messageQueue.takeExhaustedDrops()
                if (exhausted > 0L) {
                    exhaustedTaken = exhausted
                    dropTotal += exhausted.toInt()
                    dropParts.add("$exhausted setelah percobaan maksimal")
                }
            } catch (_: Exception) {
            }
        }

        if (!queueCleared && sameCreds) {
            try {
                val rejected = messageQueue.takeRejectedDrops()
                if (rejected > 0L) {
                    rejectedTaken = rejected
                    if (rejectedIds.isNotEmpty()) {
                        dropSample = try {
                            queue.firstOrNull { it.id in rejectedIds }?.message.orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                    }
                    dropTotal += rejected.toInt()
                    dropParts.add("$rejected ditolak (HTTP 4xx)")
                }
            } catch (_: Exception) {
            }
        }
        if (!queueCleared && sameCreds) {
            try {
                val corrupt = messageQueue.takeCorruptDrops()
                if (corrupt > 0L) {
                    corruptTaken = corrupt
                    dropTotal += corrupt.toInt()
                    dropParts.add("$corrupt hilang (data antrean rusak)")
                }
            } catch (_: Exception) {
            }
        }
        // Kesamaan kredensial dinilai ULANG tepat sebelum
        // kirim (issue #2382): sameCreds awal bisa basi
        // sesudah rangkaian take*Drops, dan contoh isi
        // pesan tertolak tak boleh terkirim ke token/chat
        // snapshot lama sesudah rotasi. Gagal nilai ulang
        // = reported false, hitungan dipulihkan di bawah
        // untuk run berikut dengan kredensial kini.
        if (!queueCleared && dropTotal > 0 && sameCreds) {
            val reported = if (!credsSame(runToken, runChatId)) false else try {
                sendDropNotice(dropTotal, runToken, runChatId, dropSample, dropParts.joinToString("; "))
            } catch (_: Exception) {
                false
            }
            if (!reported) {
                // Lewati restore bila antrean dibersihkan sesudah
                // pengambilan (issue #822): angka lama akan bangkit
                // sebagai laporan drop hantu pada run berikutnya.
                val genSama = try { messageQueue.queueGeneration() == dropGen } catch (_: Exception) { true }
                if (genSama) {
                try {
                    messageQueue.restoreExpiredDrops(expiredTaken)
                } catch (_: Exception) {
                }
                try {
                    messageQueue.restoreOverflowDrops(overflowTaken)
                } catch (_: Exception) {
                }
                try {
                    messageQueue.restorePriorityDrops(prioTaken)
                } catch (_: Exception) {
                }
                try {
                    messageQueue.restoreExhaustedDrops(exhaustedTaken)
                } catch (_: Exception) {
                }
                try {
                    messageQueue.restoreRejectedDrops(rejectedTaken)
                } catch (_: Exception) {
                }
                try {
                    messageQueue.restoreCorruptDrops(corruptTaken)
                } catch (_: Exception) {
                }
                }
            }
        }
        return transientMaxRetry
    }

    private fun credsSame(token: String, chatId: String): Boolean {
        return try {
            preferencesManager.botToken == token && preferencesManager.chatId == chatId
        } catch (_: Exception) {
            false
        }
    }

    // Tutup errorBody pada cabang yang tidak membacanya
    // (issue #1337): body error yang tak dikonsumsi menahan
    // koneksi OkHttp di luar pool — pola yang sama dengan
    // jalur poll #950 di MonitoringService.
    private fun closeErrorBody(response: retrofit2.Response<*>) {
        try { response.errorBody()?.close() } catch (_: Exception) { }
    }

    // Audit 2261: sukses kirim wajib membawa
    // result.message_id yang sah — lihat
    // TelegramSendPolicy.hasValidMessageId. Tanpa
    // itu respons jatuh ke cabang gagal sementara di
    // bawah (pesan dipertahankan, bukan dihapus).
    private fun sendOkWithMessageId(response: retrofit2.Response<com.redeye.parentalmonitor.network.TelegramResponse>): Boolean {
        val body = response.body() ?: return false
        return response.isSuccessful && body.ok && TelegramSendPolicy.hasValidMessageId(body.result)
    }

    private sealed interface SendOutcome {
        object Sent : SendOutcome
        object Failed : SendOutcome
        class RateLimited(val retryAfterSecs: Long) : SendOutcome
        class AuthFailed(val code: Int) : SendOutcome
        object Rejected : SendOutcome
    }


    private suspend fun sendPlainFallback(message: String, botToken: String, chatId: String): SendOutcome {
        return try {
            val plain = Html.unescape(message)
            val url = sendMessageUrl(botToken)
            val response = TelegramClient.api.sendMessage(
                url,
                TelegramMessage(chatId = chatId, text = plain, parseMode = null)
            )
            if (sendOkWithMessageId(response)) {
                SendOutcome.Sent
            } else if (response.code() == 429) {
                rateLimited(response)
            } else if (response.code() == 401) {
                closeErrorBody(response)
                SendOutcome.AuthFailed(401)
            } else if (response.code() == 403) {
                classify403(response, chatId)
            } else if (response.code() == 408 || response.code() >= 500) {
                closeErrorBody(response)
                SendOutcome.Failed
            } else if (response.code() == 400) {
                classify400(response, chatId) ?: SendOutcome.Rejected
            } else {
                // Kode tak terdaftar (404/409/413/422, ...) BUKAN
                // penolakan permanen (issue #966): hanya 400/
                // 401/403 yang terbukti permanen di kode ini.
                // Perlakukan sebagai gagal sementara — pesan
                // dipertahankan dan dicoba lagi lewat anggaran
                // retry, bukan dihapus permanen.
                closeErrorBody(response)
                SendOutcome.Failed
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SendOutcome.Failed
        }
    }


    private fun splitChunk(text: String, max: Int): Int {
        return com.redeye.parentalmonitor.utils.TextChunk.safeCut(text, max)
    }

    private suspend fun sendSingleChunk(chunk: String, botToken: String, chatId: String): SendOutcome {
        return try {
            val url = sendMessageUrl(botToken)
            val response = TelegramClient.api.sendMessage(
                url,
                TelegramMessage(chatId = chatId, text = chunk, parseMode = "HTML")
            )
            if (sendOkWithMessageId(response)) {
                SendOutcome.Sent
            } else if (response.code() == 400) {
                classify400(response, chatId) ?: sendPlainFallback(chunk, botToken, chatId)
            } else if (response.code() == 429) {
                rateLimited(response)
            } else if (response.code() == 401) {
                closeErrorBody(response)
                SendOutcome.AuthFailed(401)
            } else if (response.code() == 403) {
                classify403(response, chatId)
            } else if (response.code() == 408 || response.code() >= 500) {
                closeErrorBody(response)
                SendOutcome.Failed
            } else {
                // Sama seperti sendPlainFallback (issue #966):
                // kode tak terdaftar = gagal sementara, bukan
                // penolakan permanen.
                closeErrorBody(response)
                SendOutcome.Failed
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            SendOutcome.Failed
        }
    }

    // Pencatatan potongan pesan yang ditolak permanen
    // (issue #2040, diperluas #2047): dipanggil di
    // SETIAP jalan keluar yang menyelesaikan pesan pada
    // run ini -- ekor tangga vonis bukan satu-satunya
    // jalan Sent; return dini kredensial berganti dan
    // tenggat serta jalur batal juga mengakhiri pesan
    // (asal dihapus, sisa terantre sebagai pesan baru),
    // dan potongan yang sudah tertolak pada run itu
    // hilang permanen di semua jalan tersebut.
    private fun catatPotonganTertolak(jumlah: Int) {
        if (jumlah <= 0) return
        try {
            com.redeye.parentalmonitor.data.MessageQueue.getInstance(applicationContext)
                .noteRejectedDrops(jumlah.toLong())
        } catch (_: Exception) {
        }
    }

    // Mencatat potongan tertolak tertunda milik pesan
    // yang asal-nya baru saja terbukti terhapus oleh
    // hapus batch pemanggil (issue #2064). Gerbang
    // generasi (issue #2071, pola #822): wipe antrean
    // di tengah run menolkan buku besar drop dan
    // mengganti generasi -- entri pra-wipe dibuang
    // tanpa dicatat agar tak lahir laporan gugur
    // hantu di buku besar generasi baru.
    private fun catatTertundaSesudahHapus(ids: Collection<String>, generasiRun: Long) {
        val genSama = try { messageQueue.queueGeneration() == generasiRun } catch (_: Exception) { true }
        for (id in ids) {
            val jumlah = potonganTertolakTertunda.remove(id) ?: continue
            if (genSama) catatPotonganTertolak(jumlah)
        }
    }

    private suspend fun sendChunked(message: String, botToken: String, chatId: String, retryCount: Int = 0, origId: String? = null, deadlineAt: Long = Long.MAX_VALUE, priority: Boolean = false, runGen: Long = -1L, chunksSent: Int = 0): SendOutcome {
        val parts = mutableListOf<String>()
        var rest = message
        while (rest.length > 4000) {
            val cut = splitChunk(rest, 4000)
            parts.add(rest.substring(0, cut))
            rest = rest.substring(cut)
        }
        parts.add(rest)
        // Generasi antrean berubah = antrean dibersihkan/diganti di tengah
        // kirim (issue #692): potongan sisa TIDAK boleh diantrekan ulang
        // dan pengiriman pesan ini harus berhenti.
        fun genStale(): Boolean = runGen >= 0L && (try { messageQueue.queueGeneration() } catch (_: Exception) { runGen } != runGen)
        // Id remainder yang terakhir diantrekan (Audit 2260):
        // bila pesan asal gagal dihapus sesudah remainder
        // terantre, remainder di-rollback supaya ekor tak
        // terkirim dua kali — asal yang utuh dicoba lagi
        // dari kemajuan potongan (arah gagal aman: tunda,
        // bukan ganda dan bukan hilang).
        var remainderId: String? = null
        // Anggaran retry hanya dibakar kegagalan transien
        // (issue #2323): 429/auth/tenggat/pembatalan/ganti
        // kredensial bukan kesalahan pesan — dulu semua
        // remainder lahir retryCount+1 sehingga laporan
        // panjang yang berulang kena 429 akhirnya dibuang
        // sebagai gagal permanen.
        fun queueRemainder(fromIdx: Int, bakarAnggaran: Boolean = false): Boolean {
            if (genStale()) return false
            val id = try {
                messageQueue.addMessageReturningId(parts.subList(fromIdx, parts.size).joinToString(""), priority, retryCount = if (bakarAnggaran) retryCount + 1 else retryCount)
            } catch (_: Exception) {
                null
            }
            if (id == null) return false
            remainderId = id
            return true
        }
        // Hapus pesan asal sesudah sisanya terantre (issue
        // #1680): hasil removeMessages dulu diabaikan di
        // keenam situs — persist hapus yang gagal total
        // (lolos retry internal antrean) membuat asal bangkit
        // di run berikutnya sementara sisanya juga terkirim,
        // jadi potongan ekor diterima dua kali. Kini dicoba
        // ulang terbatas dengan flush di sela percobaan;
        // false berarti asal sungguh belum terhapus.
        fun removeOrigin(): Boolean {
            val id = origId ?: return true
            repeat(3) {
                try {
                    if (messageQueue.removeMessages(listOf(id))) return true
                } catch (_: Exception) {
                }
                try { messageQueue.flushSync() } catch (_: Exception) { }
            }
            return false
        }
        // Audit 2260: batalkan remainder yang baru diantrekan
        // (best-effort, pola removeOrigin: ulang 3x + flush
        // di sela). Dipanggil bila hapus asal gagal sesudah
        // remainder terantre — tanpa ini asal dan remainder
        // hidup bersamaan dan ekor terkirim dua kali pada run
        // berikut. Gagal total di sini dicatat ke log: ekor
        // masih bisa ganda, tapi hanya bila hapus asal DAN
        // rollback sama-sama gagal persist.
        fun rollbackRemainder() {
            val id = remainderId ?: return
            remainderId = null
            repeat(3) {
                try {
                    if (messageQueue.removeMessages(listOf(id))) return
                } catch (_: Exception) {
                }
                try { messageQueue.flushSync() } catch (_: Exception) { }
            }
            android.util.Log.e("SendMessageWorker", "Rollback remainder gagal: ekor pesan asal bisa terkirim dua kali")
        }
        var rateAfter = 0L
        var authCode = 0
        var failed = 0
        var failedKept = false
        var remainderQueued = false
        // Bukti hapus asal untuk jalur sisa (issue
        // #2058): ekor hanya boleh mencatat potongan
        // tertolak atas nama remainderQueued bila
        // pesan asal BENAR terhapus; asal yang selamat
        // dari penghapusan tetap pembawa potongan itu
        // dan akan menghitungnya pada run-nya sendiri.
        var asalTerhapus = false
        var rejected = 0
        // Audit 2260: potongan yang ditolak permanen dan
        // BELUM ditandai pada potongan terkirim — penanda
        // ditempel pada potongan berikutnya yang berhasil
        // terkirim, lalu penghitung ini direset (penghitung
        // agregat `rejected` di atas tetap jalan sendiri
        // untuk laporan drop).
        var belumDitandai = 0
        // Lanjutkan dari kemajuan persisten (issue #1682):
        // nilai di luar rentang sehat diperlakukan sebagai
        // belum ada kemajuan (kirim ulang penuh, arah aman).
        val mulaiDari = if (chunksSent in 1 until parts.size) chunksSent else 0
        for (idx in mulaiDari until parts.size) {
            val part = parts[idx]
            if (genStale()) return SendOutcome.Failed
            // Kredensial berganti di tengah pesan panjang (issue #693):
            // sisa potongan TIDAK diteruskan ke bot/chat snapshot lama —
            // antrekan ulang agar run berikutnya memakainya dengan
            // kredensial baru, sama seperti jalur tenggat. Berlaku juga
            // untuk potongan pertama (issue #722); nilai kosong dari baca
            // prefs yang gagal sesaat (prefString mengembalikan "") TIDAK
            // dianggap pergantian — pengosongan sungguhan (logout/Setup)
            // menaikkan generasi antrean dan tertangkap genStale().
            val curToken = try { preferencesManager.botToken } catch (_: Exception) { botToken }
            val curChat = try { preferencesManager.chatId } catch (_: Exception) { chatId }
            if ((curToken.isNotEmpty() && curToken != botToken) || (curChat.isNotEmpty() && curChat != chatId)) {
                if (!queueRemainder(idx)) return SendOutcome.Failed
                if (!removeOrigin()) {
                    // Audit 2260: asal gagal dihapus — batalkan
                    // remainder, asal utuh dicoba lagi run
                    // berikut dari kemajuan potongan.
                    rollbackRemainder()
                    return SendOutcome.Failed
                }
                catatPotonganTertolak(rejected)
                try {
                    MessageScheduler.scheduleMessageSend(applicationContext)
                } catch (_: Exception) {
                }
                return SendOutcome.Sent
            }
            if (android.os.SystemClock.elapsedRealtime() >= deadlineAt) {
                if (idx == 0) return SendOutcome.Failed
                val queued = queueRemainder(idx)
                if (!queued) return SendOutcome.Failed
                if (!removeOrigin()) {
                    // Audit 2260: lihat jalur kredensial di atas.
                    rollbackRemainder()
                    return SendOutcome.Failed
                }
                catatPotonganTertolak(rejected)
                try {
                    MessageScheduler.scheduleMessageSend(applicationContext)
                } catch (_: Exception) {
                }
                return SendOutcome.Sent
            }
            // Audit 2260: potongan yang ditolak permanen
            // sebelumnya ditandai pada potongan berikutnya
            // yang dikirim — tanpa ini potongan awal yang
            // sudah terkirim tampil utuh di Telegram tanpa
            // jejak ada bagian yang hilang di tengah
            // (laporan drop agregat #2040 tetap jalan
            // sebagai backstop). Penanda menumpang pada
            // potongan berikut (±70 aksara; potongan ≤4000
            // jadi tetap di bawah batas 4096 Telegram),
            // tanpa karakter khusus HTML, dan tak masuk
            // antrean: remainder disusun dari parts, bukan
            // teks kirim ini. Bila potongan tertolak adalah
            // yang terakhir, tak ada potongan berikut yang
            // bisa membawa penanda — laporan drop agregat
            // yang memberitahukannya.
            val teksKirim = if (belumDitandai > 0) part + "\n⚠️ [Peringatan: $belumDitandai potongan pesan ini ditolak Telegram dan hilang]" else part
            when (val outcome = sendSingleChunk(teksKirim, botToken, chatId)) {
                is SendOutcome.Sent -> {
                    noteSendOk()
                    // Penanda sudah sampai ke Telegram.
                    belumDitandai = 0
                    var kemajuanTersimpan = false
                    try {
                        if (origId != null) {
                            // Nilai kembali WAJIB dihormati
                            // (issue #2057): false tanpa
                            // lemparan berarti kemajuan TIDAK
                            // tersimpan (item hilang, mode
                            // volatile berbalik, persist
                            // gagal 3x) -- mencatat potongan
                            // tertolak saat itu membuatnya
                            // tercatat prematur lalu ganda.
                            // Kemajuan + catatan tertolak kini
                            // SATU operasi terkunci (issue
                            // #2185): tak ada lagi jendela
                            // mati-proses di antara keduanya
                            // yang menghilangkan catatan
                            // tertolak (#2049) dari laporan.
                            kemajuanTersimpan = if (rejected > 0) {
                                messageQueue.noteChunkProgressWithRejected(origId, idx + 1, rejected.toLong())
                            } else {
                                messageQueue.noteChunkProgress(origId, idx + 1)
                            }
                            if (kemajuanTersimpan && rejected > 0) rejected = 0
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        delay(500)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (idx + 1 < parts.size) {
                            val queued = queueRemainder(idx + 1)
                            if (queued) {
                                // Catat hanya bila asal
                                // benar terhapus (#2058).
                                if (removeOrigin()) catatPotonganTertolak(rejected) else rollbackRemainder()
                                try {
                                    MessageScheduler.scheduleMessageSend(applicationContext)
                                } catch (_: Exception) {
                                }
                            }
                        } else {
                            if (removeOrigin()) catatPotonganTertolak(rejected)
                        }
                        throw e
                    }
                }
                is SendOutcome.RateLimited -> {
                    if (idx > 0 && !remainderQueued) {
                        remainderQueued = queueRemainder(idx)
                        if (remainderQueued) {
                            try {
                                MessageScheduler.scheduleMessageSendNext(applicationContext, outcome.retryAfterSecs * 1000L)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (remainderQueued) {
                        try {
                            NetworkUtils.noteRateLimited(outcome.retryAfterSecs)
                        } catch (_: Exception) {
                        }
                        asalTerhapus = removeOrigin()
                        // Audit 2260: asal gagal dihapus —
                        // batalkan remainder; vonis tetap
                        // RateLimited dan asal dicoba lagi
                        // dari kemajuan potongan sesudah jeda.
                        if (!asalTerhapus) rollbackRemainder()
                        rateAfter = outcome.retryAfterSecs
                        break
                    }
                    rateAfter = outcome.retryAfterSecs
                    break
                }
                is SendOutcome.AuthFailed -> {
                    if (idx > 0 && !remainderQueued) {
                        remainderQueued = queueRemainder(idx)
                        if (remainderQueued) {
                            try {
                                MessageScheduler.scheduleMessageSend(applicationContext)
                                preferencesManager.setCredentialErrorIfCredentialsMatch(
                                    botToken,
                                    chatId,
                                    outcome.code.toString(),
                                    System.currentTimeMillis()
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (remainderQueued) {
                        // Hasil akhir harus AuthFailed, bukan Sent (issue
                        // #745): penanda yang baru dipasang di atas dihapus
                        // lagi oleh ekor doWorkInternal bila run ini keluar
                        // sebagai Sent. handleAuthOrRate memasang ulang
                        // penanda yang sama. Pesan asal dibuang di sini
                        // karena sisanya sudah terantre sebagai pesan baru.
                        asalTerhapus = removeOrigin()
                        // Audit 2260: asal gagal dihapus —
                        // batalkan remainder; vonis tetap
                        // AuthFailed dan asal dicoba lagi dari
                        // kemajuan potongan sesudah auth pulih.
                        if (!asalTerhapus) rollbackRemainder()
                        authCode = outcome.code
                        break
                    }
                    authCode = outcome.code
                    break
                }
                SendOutcome.Failed -> {
                    failed++
                    if (idx > 0 && !failedKept) {
                        failedKept = queueRemainder(idx, bakarAnggaran = true)
                        if (failedKept) {
                            // Audit 2260: asal dibuktikan
                            // terhapus di sini (bukan hanya
                            // mengandalkan hapus batch
                            // pemanggil) — bila gagal,
                            // batalkan remainder dan biarkan
                            // asal dicoba lagi, bukan ganda.
                            // Bila berhasil, potongan tertolak
                            // dicatat langsung (pola jalur
                            // kredensial/tenggat): asal tak
                            // mungkin bangkit dan mencatatnya
                            // lagi sendiri, jadi penundaan
                            // #2064 sampai hapus batch justru
                            // berisiko menghilangkan hitungan
                            // bila hapus batch itu gagal.
                            if (!removeOrigin()) {
                                rollbackRemainder()
                                failedKept = false
                            } else {
                                catatPotonganTertolak(rejected)
                                rejected = 0
                                try {
                                    MessageScheduler.scheduleMessageSend(applicationContext)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    break
                }
                SendOutcome.Rejected -> {
                    // Potongan ditolak permanen (issue #1632):
                    // buang potongan INI saja dan lanjutkan ke
                    // potongan berikutnya — pola yang sama
                    // seperti sendFitted di layanan. Dulu
                    // cabang ini break dan vonis akhir Failed
                    // untuk seluruh pesan: potongan sah
                    // sesudahnya tak pernah dicoba, pesan
                    // terbuang berlabel 'exhausted' sesudah
                    // ±20 percobaan, dan sisa yang diantrekan
                    // ulang mulai dari potongan tertolak itu
                    // sendiri (blokade yang sama tiap run).
                    // Audit 2260: potongan ini dihitung juga
                    // sebagai belum-ditandai — penanda ditempel
                    // pada potongan berikutnya yang terkirim.
                    rejected++
                    belumDitandai++
                }
            }
        }
        val vonis = when {
            rateAfter > 0L -> SendOutcome.RateLimited(rateAfter)
            authCode != 0 -> SendOutcome.AuthFailed(authCode)
            remainderQueued -> SendOutcome.Sent
            failed > 0 -> if (failedKept) SendOutcome.Sent else SendOutcome.Failed
        // Sisa potongan yang GAGAL diantrekan ulang (issue
        // #1515): vonis Rejected akan membuang pesan asal
        // & menghitungnya 'ditolak HTTP 4xx', padahal sebab
        // gugurnya antre LOKAL — sisanya hilang dengan label
        // salah. Vonis Failed mempertahankan pesan asal
        // untuk dicoba lagi (anggaran percobaan antrean
        // tetap membatasinya), statistik tetap jujur.
        // Potongan tertolak yang dilewati (issue #1632):
        // bila sisa pesan terantre untuk dicoba lagi
        // (failedKept) pesan bertahan sebagai Sent; bila
        // tidak, vonis jujurnya Rejected — pesan tak
        // terkirim utuh karena penolakan permanen, bukan
        // kegagalan sementara. Kasus #1515 di atas berbeda:
        // di sana tak ada potongan yang ditolak Telegram,
        // yang gagal adalah antre LOKAL-nya.
            rejected > 0 -> if (failedKept) SendOutcome.Sent else SendOutcome.Rejected
            else -> SendOutcome.Sent
        }
        // Potongan tertolak dicatat saat pesan selesai
        // diproses run ini (issue #2040, diperluas
        // #2048, dikoreksi #2058, ditunda #2064): vonis Sent, ATAU sisa
        // sudah terantre sebagai pesan baru DAN pesan
        // asal terbukti terhapus (remainderQueued +
        // asalTerhapus -- tanpa bukti hapus itu asal
        // yang selamat akan mencoba lagi potongan yang
        // sama dan mencatatnya sendiri, jadi mencatat
        // di sini berarti hitung ganda). Vonis tanpa
        // sisa terantre mempertahankan pesan untuk
        // dicoba lagi utuh -- potongannya belum hilang
        // -- dan vonis Rejected sudah menghitung
        // pesannya sekali di tingkat pesan.
        if (vonis == SendOutcome.Sent && failedKept) {
            // Jalur failedKept (issue #2064): sisa pesan
            // terantre sebagai pesan baru, tetapi pesan
            // asal dihapus PEMANGGIL lewat hapus batch
            // yang hasilnya tidak mengalir ke sini.
            // Mencatat sekarang berisiko hitung ganda
            // (asal yang selamat dari hapus gagal akan
            // menolak dan mencatat potongan yang sama
            // pada run-nya sendiri), jadi pencatatan
            // ditunda sampai hapus batch itu terbukti.
            if (rejected > 0 && origId != null) {
                potonganTertolakTertunda[origId] = rejected
            }
        } else if (vonis == SendOutcome.Sent || (remainderQueued && asalTerhapus)) {
            catatPotonganTertolak(rejected)
        }
        return vonis
    }

    private suspend fun sendDropNotice(count: Int, botToken: String, chatId: String, sample: String = "", detail: String = ""): Boolean {
        // Pemeriksaan terakhir sebelum kirim langsung
        // (issue #2382): kredensial snapshot yang sudah
        // dirotasi tak menerima contoh isi pesan; false
        // membuat pemanggil memulihkan hitungan drop.
        if (!credsSame(botToken, chatId)) return false
        val clean = try {
            Html.unescape(sample).trim().take(120)
        } catch (_: Exception) {
            ""
        }
        val reason = detail.ifEmpty { "setelah percobaan maksimal" }
        val text = if (clean.isEmpty()) {
            "⚠️ $count pesan dalam antrean dibuang ($reason). Bisa ada celah di riwayat SMS/panggilan; cek ulang dengan /lastsms, /lastcalls, atau /history."
        } else {
            "⚠️ $count pesan dalam antrean dibuang ($reason). Contoh: $clean"
        }
        try {
            val url = sendMessageUrl(botToken)
            val response = TelegramClient.api.sendMessage(
                url,
                TelegramMessage(chatId = chatId, text = text, parseMode = null)
            )
            if (sendOkWithMessageId(response)) return true
            // Badan error ditutup seperti semua fungsi saudara
            // (issue #1367): respons gagal yang dibuang tanpa
            // ditutup menahan koneksi di pool bersama.
            closeErrorBody(response)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Pembatalan tak boleh jatuh ke antre cadangan
            // (issue #2345): worker yang dibatalkan tak
            // mengantre kabar sesudah batal.
            throw e
        } catch (_: Exception) {
        }
        return try {
            val queued = messageQueue.addMessage(text, true)
            if (queued) {
                try {
                    MessageScheduler.scheduleMessageSend(applicationContext)
                } catch (_: Exception) {
                }
            }
            queued
        } catch (_: Exception) {
            false
        }
    }

    private fun adoptMigratedChat(body: String?, currentChatId: String): Boolean {
        return NetworkUtils.adoptMigratedChat(
            preferencesManager,
            body,
            currentChatId,
            refresh = { },
            announce = {
                try {
                    messageQueue.addMessage(NetworkUtils.MIGRATED_CHAT_NOTICE, true)
                    MessageScheduler.scheduleMessageSend(applicationContext)
                } catch (_: Exception) {
                }
            }
        )
    }

    private fun sendMessageUrl(botToken: String): String = "https://api.telegram.org/bot${botToken}/sendMessage"

    private fun rateLimited(response: retrofit2.Response<*>): SendOutcome.RateLimited {
        val errBody = try { response.errorBody()?.string() } catch (_: Exception) { null }
        val retryAfterSecs = try {
            NetworkUtils.parseRetryAfter(errBody)
        } catch (_: Exception) {
            5L
        }
        android.util.Log.w("SendMessageWorker", "Rate limited, retrying after ${retryAfterSecs}s")
        return SendOutcome.RateLimited(retryAfterSecs)
    }

    private fun classify400(response: retrofit2.Response<*>, chatId: String): SendOutcome? {
        val body400 = try { response.errorBody()?.string() } catch (_: Exception) { null }
        val chatGone = try { NetworkUtils.isChatMissing(body400) } catch (_: Exception) { false }
        if (chatGone) {
            return if (adoptMigratedChat(body400, chatId)) SendOutcome.Failed else SendOutcome.AuthFailed(response.code())
        }
        if (NetworkUtils.isRightsLimited(body400)) return SendOutcome.Failed
        return null
    }

    private fun classify403(response: retrofit2.Response<*>, chatId: String): SendOutcome {
        val body = try { response.errorBody()?.string() } catch (_: Exception) { null }
        val adopted = try {
            NetworkUtils.isChatMissing(body) && adoptMigratedChat(body, chatId)
        } catch (_: Exception) {
            false
        }
        return if (adopted) SendOutcome.Failed else SendOutcome.AuthFailed(403)
    }

    private fun noteSendOk() {
        // Audit 2237: kirim sukses membuktikan kredensial
        // hidup lagi — batalkan pengingat kredensial mati
        // (semantik #1556 seperti
        // MonitoringService.noteSendOk).
        if (credDeadNotifPosted) {
            try {
                val managerNotif = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                managerNotif?.cancel(CRED_DEAD_NOTIF_ID)
                credDeadNotifPosted = false
            } catch (_: Exception) {
            }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSendOkNoteAt >= 30_000L) {
            lastSendOkNoteAt = now
            try {
                preferencesManager.setLastSendOkMarker(now)
            } catch (_: Exception) {
            }
        }
        try {
            if (preferencesManager.silentHealStage != 0) preferencesManager.silentHealStage = 0
        } catch (_: Exception) {
        }
    }

    private suspend fun sendMessage(message: String, botToken: String, chatId: String, retryCount: Int = 0, origId: String? = null, deadlineAt: Long = Long.MAX_VALUE, priority: Boolean = false, runGen: Long = -1L, chunksSent: Int = 0): SendOutcome {
        // Pesan panjang langsung terpotong (issue #1732):
        // sejajar jalur layanan yang memeriksa panjang
        // lebih dulu. Sebelumnya worker mencoba utuh dan
        // hanya mencapai sendChunked lewat respons 400
        // persis — kegagalan transien pada percobaan utuh
        // membakar anggaran retry tanpa satu pun percobaan
        // terpotong. Klasifikasi per potongan tetap sama
        // (sendSingleChunk memakai classify400/403 yang
        // sama), dan kelanjutan chunksSent diteruskan.
        if (message.length > 4000) return sendChunked(message, botToken, chatId, retryCount, origId, deadlineAt, priority, runGen, chunksSent)
        return try {
            val url = sendMessageUrl(botToken)
            val response = TelegramClient.api.sendMessage(
                url,
                TelegramMessage(chatId = chatId, text = message, parseMode = "HTML")
            )

            if (sendOkWithMessageId(response)) {
                SendOutcome.Sent
            } else if (response.code() == 400) {
                // Pesan >4000 tak pernah mencapai cabang ini
                // (gerbang #1732 di pintu fungsi memotongnya
                // lebih dulu) — cabang mati itu dihapus di
                // issue #1782; fallback-nya selalu teks polos.
                classify400(response, chatId) ?: sendPlainFallback(message, botToken, chatId)
            } else if (response.code() == 429) {
                rateLimited(response)
            } else if (response.code() == 401) {
                closeErrorBody(response)
                SendOutcome.AuthFailed(401)
            } else if (response.code() == 403) {
                classify403(response, chatId)
            } else if (response.code() == 408 || response.code() >= 500) {
                closeErrorBody(response)
                SendOutcome.Failed
            } else {
                // Situs ketiga pola yang sama (issue #966):
                // kode tak terdaftar = gagal sementara.
                // Badan error ditutup seperti kedua fungsi
                // saudara (issue #1351, sisa #1337): cabang ini
                // tak membacanya, dan badan tak tertutup menahan
                // koneksi di luar pool bersama.
                closeErrorBody(response)
                SendOutcome.Failed
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SendOutcome.Failed
        }
    }
}
