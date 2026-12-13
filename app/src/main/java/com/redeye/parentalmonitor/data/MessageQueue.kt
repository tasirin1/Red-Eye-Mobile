package com.redeye.parentalmonitor.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.redeye.parentalmonitor.data.models.QueuedMessage
import com.redeye.parentalmonitor.utils.MessageTrim
import com.redeye.parentalmonitor.utils.NetworkUtils
import com.redeye.parentalmonitor.utils.QueueCap
import com.redeye.parentalmonitor.utils.QueueDecisions
import com.redeye.parentalmonitor.utils.QueueFresh

class MessageQueue private constructor(context: Context) {

    private val appContext = context.applicationContext

    @Volatile
    private var volatileOnly = false
    private val volatileQueue = mutableListOf<QueuedMessage>()
    @Volatile
    private var sharedPreferences: SharedPreferences? = null
    private val overflowDrops = java.util.concurrent.atomic.AtomicLong(0L)
    private val priorityDrops = java.util.concurrent.atomic.AtomicLong(0L)
    private val expiredDrops = java.util.concurrent.atomic.AtomicLong(0L)
    private val exhaustedDrops = java.util.concurrent.atomic.AtomicLong(0L)
    private val rejectedDrops = java.util.concurrent.atomic.AtomicLong(0L)
    private val corruptDrops = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var dropsDirty = false
    // clearQueue yang wipe cakramnya GAGAL (issue #1298;
    // diperluas ke mode persisten oleh issue #1333): memori +
    // baseline sudah ternolkan, tetapi cakram masih memuat
    // hitungan lama; tanpa penanda ini muat aditif saat
    // penyimpanan pulih membangkitkannya sebagai laporan
    // drop hantu. Penanda mati bersama proses (kebangkitan
    // lintas mati-proses = at-least-once yang memang
    // diterima desain volatile).
    private var dropWipePendingVolatile = false

    // Sidik pasangan nilai antrean rusak yang SUDAH
    // dicatat ke kategori corrupt (issue #2082): selama
    // isi tersimpan persis sama dan belum tergantikan
    // tulisan sah, bacaan ulang atas kerusakan fisik
    // yang sama tidak mencatat lagi -- tanpa penanda
    // ini, tulis perbaikan yang terus gagal membuat
    // satu kerusakan terhitung +1 pada setiap siklus
    // pulih. Sidik gugur pada tulisan snapshot yang
    // berhasil dan pada bacaan yang sehat.
    @Volatile
    private var corruptSidikTerakhir: String? = null

    // Jumlah catatan expired yang lahir dari prune
    // readLocked SELAMA restore berjalan dan tulis
    // prune-nya sudah diterima (issue #2083): pesan
    // tersimpan yang terprune itu sudah hilang dari
    // antrean dan tidak kembali ke volatile bila
    // restore gagal, jadi porsi ini dikecualikan dari
    // rollback catch restore. Direset di pintu masuk
    // tryRestorePersistent; semua akses di bawah lock.
    private var expiredPruneSelamaRestore = 0L
    // Porsi catatan prune restore yang SUDAH digabungkan
    // ke kunci expired di cakram di tengah restore
    // (issue #2096): dikurangkan oleh gabungan
    // loadDropCountsLocked agar tidak terhitung dua
    // kali; hilang bersama proses pun aman karena
    // cakramnya sudah memuat jumlahnya.
    private var expiredPruneTerpersistRestore = 0L

    private var persistedOverflowDrops = 0L
    private var persistedExpiredDrops = 0L
    private var persistedPriorityDrops = 0L
    private var persistedExhaustedDrops = 0L
    private var persistedRejectedDrops = 0L
    private var persistedCorruptDrops = 0L
    // Jumlah yang sudah DIAMBIL pelapor tetapi persist hasil
    // ambilnya GAGAL (issue #1332): cakram fisik masih memuat
    // angka itu, jadi gabungan pulih (loadDropCountsLocked
    // aditif) wajib menguranginya — tanpa penanda ini angka
    // terlaporkan bangkit dan terlapor dua kali. Persist drop
    // yang sukses (menulis keenam penghitung sekaligus)
    // menolkan keenam penanda. Penanda mati bersama proses:
    // kebangkitan lintas mati-proses = at-least-once yang
    // memang diterima desain volatile.
    private var takenUnpersistedOverflowDrops = 0L
    private var takenUnpersistedExpiredDrops = 0L
    private var takenUnpersistedPriorityDrops = 0L
    private var takenUnpersistedExhaustedDrops = 0L
    private var takenUnpersistedRejectedDrops = 0L
    private var takenUnpersistedCorruptDrops = 0L
    @Volatile
    private var restoreFailLogged = false
    private var restoringDrops = false
    private var lastPersistAt = 0L
    @Volatile
    private var persistDirty = false
    private val lock = Any()
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "redeye-queue-persist").apply { isDaemon = true }
    }
    // Penjadwal tunda terpisah (issue #705): jadwal ulang drain sebelumnya
    // Thread.sleep di dalam satu-satunya thread persist, menahan drain
    // lain dan sinkronisasi .bak selama tidur itu.
    private val persistScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "redeye-queue-persist-tunda").apply { isDaemon = true }
    }
    private val persistQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val bakSyncQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val persistMutex = Any()
    private val jsonCache = HashMap<String, Pair<QueuedMessage, String>>()
    @Volatile
    private var persistVersion = 0L
    // Salinan memori JSON antrean terakhir yang berhasil ditulis
    // (issue #1046): rotasi cadangan di writeSnapshot dulu membaca
    // ulang dari prefs — dekripsi penuh seluruh JSON lama — pada
    // SETIAP mutasi antrean. Kini baca dari prefs hanya bila
    // salinan ini kosong (tulis pertama sesudah proses mulai /
    // reset penyimpanan). Dijaga persistMutex.
    private var lastWrittenJson: String? = null
    // Himpunan id milik lastWrittenJson (issue #1928):
    // disimpan bersama agar rotasi cadangan tak mem-parse
    // ulang seluruh JSON lama hanya untuk daftar id-nya.
    // Selalu diganti/dibuang berbarengan dengan
    // lastWrittenJson.
    private var lastWrittenIds: Set<String>? = null
    private var pendingSnapshot: Pair<Long, List<QueuedMessage>>? = null
    private var drainFailCount = 0
    private val generationCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private var cached: MutableList<QueuedMessage>? = null
    private val arrayType = Array<QueuedMessage>::class.java

    init {
        // Always try encrypted prefs first; fall back to volatile only if unavailable
        try {
            sharedPreferences = PreferencesManager.openEncryptedPrefs(appContext, QUEUE_PREFS_NAME)
            volatileOnly = false
            try {
                loadDropCountsLocked()
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            android.util.Log.w("MessageQueue", "Encrypted queue unavailable, using volatile memory", e)
            volatileOnly = true
            sharedPreferences = null
        }
        // Schedule persistent restore attempt if we started in volatile mode
        if (volatileOnly) {
            com.redeye.parentalmonitor.utils.Background.runCritical {
                try {
                    tryRestorePersistent()
                } catch (e: Exception) {
                    android.util.Log.e("MessageQueue", "Persistent queue restore failed during init", e)
                }
            }
        }
    }
    companion object {
        const val QUEUE_PREFS_NAME = "encrypted_queue" // publik: jalur reset penyimpanan PreferencesManager wajib memakai konstanta yang sama (issue #1686, pola #1659)
        private const val KEY_QUEUE = "queued_messages"
        private const val KEY_WIPE_PENDING = "queue_wipe_pending"
        private const val KEY_QUEUE_BAK = "queued_messages_bak"
        private const val KEY_OVERFLOW_DROPS = "overflow_drops"
        private const val KEY_EXPIRED_DROPS = "expired_drops"
        private const val KEY_PRIORITY_DROPS = "priority_drops"
        private const val KEY_EXHAUSTED_DROPS = "exhausted_drops"
        private const val KEY_REJECTED_DROPS = "rejected_drops"
        private const val KEY_CORRUPT_DROPS = "corrupt_drops"
        // Batas ukuran antrean & SATU pesan (issue #842/#926)
        // kini di utils/QueueCap & utils/MessageTrim agar
        // terkunci uji (issue #977).
        private const val MAX_TRANSIENT_RETRIES = 20
        private const val MAX_DRAIN_RETRIES = 10
        private const val GIVE_UP_RETRY_MS = 300_000L
        private val gson = Gson()


        @Volatile
        private var instance: MessageQueue? = null

        fun getInstance(context: Context): MessageQueue {
            return instance ?: synchronized(this) {
                instance ?: MessageQueue(context.applicationContext).also { instance = it }
            }
        }
    }

    fun tryRestorePersistent(): Boolean {
        synchronized(lock) {
            if (!volatileOnly) return true
            val pending = volatileQueue.toList()
            val previousOverflowDrops = overflowDrops.get()
            val previousExpiredDrops = expiredDrops.get()
            val previousPriorityDrops = priorityDrops.get()
            val previousExhaustedDrops = exhaustedDrops.get()
            val previousRejectedDrops = rejectedDrops.get()
            val previousCorruptDrops = corruptDrops.get()
            val previousDropsDirty = dropsDirty
            expiredPruneSelamaRestore = 0L
            return try {
                val restored = PreferencesManager.openEncryptedPrefs(appContext, QUEUE_PREFS_NAME)
                sharedPreferences = restored
                volatileOnly = false
                cached = null
                // Salinan JSON terakhir adalah cermin objek
                // prefs LAMA (issue #1087): objek baru bisa
                // berisi antrean berbeda, jadi nolkan seperti
                // reopenAfterStorageReset — writeSnapshot
                // berikutnya membaca isi utama yang sebenarnya
                // untuk rotasi cadangan, bukan salinan basi.
                synchronized(persistMutex) { lastWrittenJson = null; lastWrittenIds = null }
                persistVersion++
                pendingSnapshot = null
                persistDirty = false
                if (pending.isNotEmpty()) {
                    val cutoff = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
                    val freshPending = filterFresh(pending, cutoff)
                    val expired = pending.size - freshPending.size
                    if (expired > 0) {
                        noteExpiredLocked(expired.toLong(), persist = false)
                        android.util.Log.w("MessageQueue", "Dropped $expired expired restore message(s)")
                    }
                    restoringDrops = true
                    val queue = try {
                        readLocked()
                    } finally {
                        restoringDrops = false
                    }.toMutableList()
                    if (volatileOnly) throw IllegalStateException("queue read failed during restore")
                    queue.addAll(freshPending)
                    // Kelonggaran prioritas yang sama dengan jalur
                    // normal (issue #927): batas polos 100 di sini
                    // mengorbankan maks 5 pesan prioritas tertua
                    // yang oleh overCapLocked diberi ruang +5.
                    while (overCapLocked(queue, false)) {
                        evictOldestLocked(queue, persist = false)
                    }
                    if (!persistLocked(queue, force = true, syncOnMain = true)) {
                        throw IllegalStateException("queue write failed during restore")
                    }
                }
                loadDropCountsLocked(add = true)
                // Persist gabungan yang gagal dijadwalkan
                // ulang (issue #2341): dropsDirty tak boleh
                // tertinggal tanpa penjadwalan.
                if (!persistDropCountsLocked()) schedulePersistLocked()
                volatileQueue.clear()
                restoreFailLogged = false
                true
            } catch (e: Exception) {
                if (!restoreFailLogged) {
                    restoreFailLogged = true
                    android.util.Log.e("MessageQueue", "Persistent queue restore failed", e)
                }
                overflowDrops.set(previousOverflowDrops)
                // Kategori expired dikecualikan SEBAGIAN
                // dari rollback (issue #2083): porsi prune
                // readLocked yang sudah tertulis selama
                // restore menggambarkan pesan tersimpan
                // yang sudah hilang dari antrean dan tidak
                // kembali ke volatile -- seperti corrupt,
                // fakta cakramnya tetap benar. Porsi lain
                // (prune pending milik restore ini sendiri)
                // ter-rollback utuh karena pesannya memang
                // kembali ke antrean volatile di bawah.
                val expiredKini = expiredDrops.get()
                val expiredSelamat = minOf(expiredPruneSelamaRestore, maxOf(0L, expiredKini - previousExpiredDrops))
                expiredDrops.set(previousExpiredDrops + expiredSelamat)
                priorityDrops.set(previousPriorityDrops)
                exhaustedDrops.set(previousExhaustedDrops)
                rejectedDrops.set(previousRejectedDrops)
                // Kategori corrupt dikecualikan dari
                // rollback (issue #2073): catatannya
                // merekam fakta keadaan nilai tersimpan
                // (kedua nilai antrean tak terbaca), yang
                // tetap benar walau restore ini gagal --
                // lima kategori lain menggambarkan pesan
                // tertunda yang memang kembali ke antrean
                // volatile, jadi rollback-nya utuh.
                val corruptKini = corruptDrops.get()
                corruptDrops.set(maxOf(previousCorruptDrops, corruptKini))
                dropsDirty = previousDropsDirty || corruptKini > previousCorruptDrops || expiredSelamat > 0L
                volatileQueue.clear()
                volatileQueue.addAll(pending)
                sharedPreferences = null
                volatileOnly = true
                cached = null
                persistVersion++
                pendingSnapshot = null
                persistDirty = false
                false
            }
        }
    }

    // Rahasia untuk redaksi log (issue #2251): pola
    // CrashReporter — token/chat/PIN/rahasia restore
    // diserahkan eksplisit agar pesan exception yang
    // membawanya tertutup; tanpa rahasia, fallback
    // Redact.token hanya menutup pola token Telegram
    // + chat ID, bukan rahasia restore 64-hex, PIN
    // 6-8 digit, atau kode pairing 6 digit.
    // Daftar disamakan dengan CrashReporter (issue
    // #2286, pola #2252): kode pairing, owner user ID,
    // dan chat ID migrasi yang diekstrak dari teks yang
    // diredaksi — pra-adopsi ia hanya hidup di teks
    // pengecualian, bukan di prefs. Owner ID 0 (belum
    // login) sengaja dikosongkan: "0" sebagai rahasia
    // akan menutupi setiap angka 0 di laporan.
    // Nilai kosong dilewati Redact.token; bila
    // PreferencesManager belum ada/gagal dibaca,
    // redaksi jatuh ke fallback seperti dulu.
    private fun secretsUntukRedaksi(teks: String?): Array<String> {
        return try {
            val prefs = PreferencesManager.getInstance(appContext)
            val ownerId = prefs.ownerUserId
            arrayOf(
                prefs.botToken,
                prefs.chatId,
                prefs.accessPin,
                prefs.peekRestoreCodeSecret(),
                prefs.peekOwnerPairCode(),
                if (ownerId != 0L) ownerId.toString() else "",
                NetworkUtils.extractMigratedChatIdForRedaction(teks) ?: ""
            )
        } catch (_: Exception) {
            emptyArray()
        }
    }

    fun reopenAfterStorageReset() {
        synchronized(lock) {
            // Era buku besar berganti di sini sama
            // seperti clearQueue (issue #2084): tanpa
            // kenaikan generasi, semua gerbang anti-hantu
            // yang membaca queueGeneration() (reportDrops
            // #822, pencatatan tertunda #2071, genStale)
            // buta terhadap reset di tengah run dan
            // catatan era lama bisa masuk buku besar era
            // baru sebagai angka hantu.
            generationCounter.incrementAndGet()
            expiredPruneTerpersistRestore = 0L
            // Sidik corrupt era lama dibuang (issue
            // #2341): kerusakan identik era baru wajib
            // dicatat lagi.
            corruptSidikTerakhir = null
            cached = null
            // Kenaikan versi di DALAM persistMutex (issue
            // #2152, pola clearQueue): writeSnapshot memeriksa
            // versi lalu commit di bawah mutex yang sama, jadi
            // kenaikan di luar mutex bisa kalah lomba dengan
            // commit snapshot era lama yang sedang terbang.
            synchronized(persistMutex) { lastWrittenJson = null; lastWrittenIds = null; persistVersion++ }
            volatileQueue.clear()
            dropsDirty = false
            pendingSnapshot = null
            persistDirty = false
            try {
                sharedPreferences = PreferencesManager.openEncryptedPrefs(appContext, QUEUE_PREFS_NAME)
                volatileOnly = false
                restoreFailLogged = false
                clearTakenUnpersistedLocked()
                // Penanda wipe-volatile era SEBELUM reset
                // tak boleh ikut (issue #2037): penghitung
                // baru saja direkonstruksi dari cakram era
                // baru, jadi sisa penanda itu hanya akan
                // membuat gabungan pulih berikutnya
                // melewatkan isi cakram sah era ini.
                dropWipePendingVolatile = false
                loadDropCountsLocked(add = false)
            } catch (e: Exception) {
                sharedPreferences = null
                volatileOnly = true
                // Reset sudah menghapus cakram era lama
                // (issue #2041): hitungan yang belum
                // terpersist adalah milik era yang mati
                // itu -- mengkonversinya terhadap baseline
                // cakram yang terhapus (cara
                // keepUnpersistedDropsLocked di jalur masuk
                // volatile biasa) mewariskan hitungan
                // hantu ke era baru. Mulai segar seperti
                // cabang sukses; penanda wipe sengaja
                // dipertahankan sebagai gerbang gabungan
                // bila penghapusan cakram ternyata gagal
                // senyap.
                overflowDrops.set(0L)
                expiredDrops.set(0L)
                priorityDrops.set(0L)
                exhaustedDrops.set(0L)
                rejectedDrops.set(0L)
                corruptDrops.set(0L)
                persistedOverflowDrops = 0L
                persistedExpiredDrops = 0L
                persistedPriorityDrops = 0L
                persistedExhaustedDrops = 0L
                persistedRejectedDrops = 0L
                persistedCorruptDrops = 0L
                clearTakenUnpersistedLocked()
                dropsDirty = false
                android.util.Log.w("MessageQueue", "Queue reopen failed, using volatile: ${com.redeye.parentalmonitor.utils.Redact.token(e.message, *secretsUntukRedaksi(e.message))}")
            }
        }
    }

    private fun ensureRestored() {
        if (!volatileOnly) return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            com.redeye.parentalmonitor.utils.Background.runCritical {
                try { tryRestorePersistent() } catch (e: Exception) {
                    android.util.Log.e("MessageQueue", "Persistent queue restore failed", e)
                }
            }
            return
        }
        try {
            tryRestorePersistent()
        } catch (e: Exception) {
            android.util.Log.e("MessageQueue", "Persistent queue restore failed", e)
        }
    }

    fun isVolatileOnly(): Boolean = volatileOnly

    fun addMessage(message: String, priority: Boolean = false, retryCount: Int = 0): Boolean {
        return addMessageReturningId(message, priority, retryCount) != null
    }

    // Audit 2260: varian addMessage yang mengembalikan id item
    // yang berhasil diantrekan (null bila tereviksi / persist
    // gagal / tulis masih tertunda debounce, #2257) — dipakai
    // sendChunked untuk me-rollback remainder bila pesan asal
    // gagal dihapus sesudah remainder terantre, supaya ekor
    // tak terkirim dua kali. Kontrak Boolean addMessage tak
    // berubah: true tepat bila id dikembalikan.
    fun addMessageReturningId(message: String, priority: Boolean = false, retryCount: Int = 0): String? {
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                pruneVolatileLocked()
                val item = QueuedMessage(message = potongPesan(message), elapsedAt = android.os.SystemClock.elapsedRealtime(), retryCount = retryCount.coerceAtLeast(0), priority = priority, bootAt = bootWallAt())
                volatileQueue.add(item)
                while (overCapLocked(volatileQueue, priority)) {
                    evictOldestLocked(volatileQueue)
                }
                return if (volatileQueue.any { it === item }) item.id else null
            }
            val queue = readLocked().toMutableList()
            if (volatileOnly) {
                // readLocked baru saja gagal total dan membalik
                // mode ke volatile (issue #915): daftar ini kosong
                // semu — mempersistensikannya akan menimpa antrean
                // tersimpan. Ulangi sebagai tambah-volatile
                // (synchronized bersifat reentrant).
                return addMessageReturningId(message, priority, retryCount)
            }
            val item = QueuedMessage(message = potongPesan(message), elapsedAt = android.os.SystemClock.elapsedRealtime(), retryCount = retryCount.coerceAtLeast(0), priority = priority, bootAt = bootWallAt())
            queue.add(item)
            while (overCapLocked(queue, priority)) {
                evictOldestLocked(queue)
            }
            val persisted = persistLocked(queue)
            return if (persisted && queue.any { it === item }) item.id else null
        }
    }

    // Kontrak nilai kembali (issue #778): true HANYA bila seluruh batch
    // selamat dari eviksi dan terpersisten. Persist kini lewat jalur
    // debounce standar persistLocked (issue #1570): tulis pertama sesudah
    // masa tenang tetap sinkron; ledakan tambah di dalam jendela 2 detik
    // digabung menjadi satu tulis drain yang dijamin tertulis (dirty +
    // retry sampai berhasil), bukan satu tulis penuh paksa per pesan.
    // Tulis yang masih tertunda di debounce / benang utama kini
    // dilaporkan false (issue #2257): drain tetap menulisnya, tetapi
    // true hanya bila sudah tercakram — kematian proses dalam jendela
    // tunda tidak lagi terbaca sukses oleh pemanggil.
    // Setengah kontrak eviksi tidak berubah. Semantik lama "satu selamat
    // = true" membuat pemanggil menandai seluruh batch berhasil —
    // notifikasi yang tereviksi tertandai sudah diteruskan dan potongan
    // laporan memajukan kursor sumbernya. Pada keberhasilan sebagian
    // pemanggil kini menganggap batch gagal: arah gagal aman (yang
    // selamat bisa terkirim ganda saat dicoba lagi, bukan hilang).
    fun addMessages(messages: Collection<String>, priority: Boolean = false): Boolean {
        if (messages.isEmpty()) return true
        return addMessagesPerItem(messages, priority).all { it }
    }

    // Varian per item dari addMessages (issue #791): hasil per pesan
    // memberi tahu pemanggil salvage pesan mana saja yang benar-benar
    // selamat dari eviksi dan terpersisten, agar penandaan "sudah
    // diteruskan" mengikuti itemnya — bukan all-or-nothing yang pada
    // kegagalan sebagian membuat yang selamat terkirim tanpa tanda
    // (dobel) dan yang tereviksi hilang tanpa tercatat.
    fun addMessagesPerItem(messages: Collection<String>, priority: Boolean = false): List<Boolean> {
        return addMessagesPerItemDetailed(messages, priority).map { it == AddItemResult.QUEUED }
    }

    // Hasil per item yang membedakan sebab kegagalan
    // (issue #1633): EVICTED = item tereviksi batas antrean
    // dan SUDAH dihitung akuntansi eviksi antrean sendiri;
    // FAILED = persist gagal, item hilang dan belum
    // terhitung di mana pun. Pemanggil yang melaporkan
    // kehilangan wajib membedakannya agar tak salah label
    // dan tak menghitung ganda.
    enum class AddItemResult { QUEUED, EVICTED, FAILED }

    fun addMessagesPerItemDetailed(messages: Collection<String>, priority: Boolean = false): List<AddItemResult> {
        if (messages.isEmpty()) return emptyList()
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                pruneVolatileLocked()
                val added = messages.map { QueuedMessage(message = potongPesan(it), elapsedAt = android.os.SystemClock.elapsedRealtime(), priority = priority, bootAt = bootWallAt()) }
                volatileQueue.addAll(added)
                var evictedVolatile = 0
                while (overCapLocked(volatileQueue, priority)) {
                    evictOldestLocked(volatileQueue, persist = false)
                    evictedVolatile++
                }
                if (evictedVolatile > 0) persistDropCountsLocked()
                return added.map { item -> if (volatileQueue.any { it === item }) AddItemResult.QUEUED else AddItemResult.EVICTED }
            }
            val queue = readLocked().toMutableList()
            if (volatileOnly) {
                // Sama seperti addMessage (issue #915): baca gagal
                // total di tengah operasi — ulangi sebagai batch
                // volatile, jangan timpa antrean tersimpan.
                return addMessagesPerItemDetailed(messages, priority)
            }
            val addedBatch = messages.map { QueuedMessage(message = potongPesan(it), elapsedAt = android.os.SystemClock.elapsedRealtime(), priority = priority, bootAt = bootWallAt()) }
            queue.addAll(addedBatch)
            var evictedBatch = 0
            while (overCapLocked(queue, priority)) {
                evictOldestLocked(queue, persist = false)
                evictedBatch++
            }
            if (evictedBatch > 0) persistDropCountsLocked()
            val persistedBatch = persistLocked(queue)
            return addedBatch.map { item ->
                when {
                    !persistedBatch -> AddItemResult.FAILED
                    queue.any { it === item } -> AddItemResult.QUEUED
                    else -> AddItemResult.EVICTED
                }
            }
        }
    }

    private fun loadDropCountsLocked(add: Boolean = false) {
        try {
            // Wipe tertunda lintas proses lebih dulu (issue
            // #1371): sesudahnya keenam kunci terbaca nol.
            terapkanWipeTertundaLocked()
            // Tiap kunci dibaca dengan penjaganya sendiri
            // (issue #1109): satu getLong yang melempar
            // (mis. nilai korup beda tipe) dulu menggagalkan
            // SELURUH muat — tak ada setter berjalan, jadi
            // penghitung era lama bertahan dengan
            // dropsDirty=false dan persist berikutnya menulis
            // angka campuran era ke penyimpanan baru sesudah
            // reset. Kini kunci yang gagal terbaca = 0 dan
            // keenam setter selalu berjalan sebagai satu
            // gambar utuh.
            fun bacaKunci(key: String): Long {
                return try { sharedPreferences?.getLong(key, 0L) ?: 0L } catch (_: Exception) { 0L }
            }
            val overflow = bacaKunci(KEY_OVERFLOW_DROPS)
            val expired = bacaKunci(KEY_EXPIRED_DROPS)
            val priority = bacaKunci(KEY_PRIORITY_DROPS)
            val exhausted = bacaKunci(KEY_EXHAUSTED_DROPS)
            val rejected = bacaKunci(KEY_REJECTED_DROPS)
            val corrupt = bacaKunci(KEY_CORRUPT_DROPS)
            persistedOverflowDrops = overflow
            persistedExpiredDrops = expired
            persistedPriorityDrops = priority
            persistedExhaustedDrops = exhausted
            persistedRejectedDrops = rejected
            persistedCorruptDrops = corrupt
            if (add) {
                // Tambah isi cakram (issue #1315, mengoreksi
                // selisih baseline #1297): pada satu-satunya
                // pemanggil aditif (pemulihan dari mode
                // volatile), penghitung memori TIDAK PERNAH
                // memuat isi cakram — volatile-sejak-start
                // memori hanya berisi era volatile (cakram tak
                // tersentuh selama volatile, pengambil hanya
                // menyentuh kolam memori), dan volatile-di-
                // tengah-jalan sudah dikonversi
                // keepUnpersistedDropsLocked menjadi DELTA di
                // atas baseline terpersist tepat sebelum masuk
                // volatile. Mengurangi baseline di sini (cara
                // #1297) membuang baseline itu untuk kedua
                // kalinya: hitungan terpersist-belum-terlapor
                // hilang dari total gabungan. Satu-satunya
                // pengecualian (issue #1332): bagian cakram
                // yang sudah terambil pelapor tetapi persist
                // ambilnya gagal — angka itu sudah terlaporkan,
                // jadi dikurangi lewat penanda terambil agar
                // tak bangkit sebagai laporan ganda.
                // Porsi prune restore yang sudah terpersist
                // di cakram (issue #2096) dikurangkan dari
                // addend expired: jumlahnya sudah terwakili
                // di penghitung memori lewat catatan prune
                // itu sendiri, jadi menambahkannya lagi dari
                // isi cakram akan menghitung dua kali.
                // Lapangan dinolkan di sini karena gabungan
                // inilah satu-satunya konsumennya.
                val pruneTerpersist = expiredPruneTerpersistRestore
                expiredPruneTerpersistRestore = 0L
                if (dropWipePendingVolatile) {
                    // Wipe yang gagal di mode volatile menang
                    // atas isi cakram (issue #1298): jangan
                    // tambah apa pun; dropsDirty di bawah
                    // memastikan keadaan ternolkan tertulis
                    // menimpa hitungan basi di cakram.
                    dropWipePendingVolatile = false
                } else {
                    overflowDrops.addAndGet((overflow - takenUnpersistedOverflowDrops).coerceAtLeast(0L))
                    expiredDrops.addAndGet((expired - takenUnpersistedExpiredDrops - pruneTerpersist).coerceAtLeast(0L))
                    priorityDrops.addAndGet((priority - takenUnpersistedPriorityDrops).coerceAtLeast(0L))
                    exhaustedDrops.addAndGet((exhausted - takenUnpersistedExhaustedDrops).coerceAtLeast(0L))
                    rejectedDrops.addAndGet((rejected - takenUnpersistedRejectedDrops).coerceAtLeast(0L))
                    corruptDrops.addAndGet((corrupt - takenUnpersistedCorruptDrops).coerceAtLeast(0L))
                }
                dropsDirty = true
            } else {
                overflowDrops.set(overflow)
                expiredDrops.set(expired)
                priorityDrops.set(priority)
                exhaustedDrops.set(exhausted)
                rejectedDrops.set(rejected)
                corruptDrops.set(corrupt)
                dropsDirty = false
            }
        } catch (_: Exception) {
        }
    }

    private fun clearTakenUnpersistedLocked() {
        takenUnpersistedOverflowDrops = 0L
        takenUnpersistedExpiredDrops = 0L
        takenUnpersistedPriorityDrops = 0L
        takenUnpersistedExhaustedDrops = 0L
        takenUnpersistedRejectedDrops = 0L
        takenUnpersistedCorruptDrops = 0L
    }

    private fun persistDropCountsLocked(): Boolean {
        if (volatileOnly) return false
        var saved = false
        try {
            val editor = sharedPreferences?.edit()?.putLong(KEY_OVERFLOW_DROPS, overflowDrops.get())?.putLong(KEY_EXPIRED_DROPS, expiredDrops.get())?.putLong(KEY_PRIORITY_DROPS, priorityDrops.get())?.putLong(KEY_EXHAUSTED_DROPS, exhaustedDrops.get())?.putLong(KEY_REJECTED_DROPS, rejectedDrops.get())?.putLong(KEY_CORRUPT_DROPS, corruptDrops.get())
            saved = editor?.commit() == true
            if (saved) {
                persistedOverflowDrops = overflowDrops.get()
                persistedExpiredDrops = expiredDrops.get()
                persistedPriorityDrops = priorityDrops.get()
                persistedExhaustedDrops = exhaustedDrops.get()
                persistedRejectedDrops = rejectedDrops.get()
                persistedCorruptDrops = corruptDrops.get()
                // Cakram kini persis memori (issue #1332):
                // tak ada lagi ambilan yang belum terpersist.
                clearTakenUnpersistedLocked()
            }
            dropsDirty = !saved
        } catch (_: Exception) {
            dropsDirty = true
        }
        return saved
    }

    private fun keepUnpersistedDropsLocked() {
        // Baseline yang dikurangi = bagian terpersist yang
        // MASIH terwakili di memori (issue #1332): ambilan
        // yang persist-nya gagal sudah mengeluarkan bagiannya
        // dari memori, jadi bagian itu tak boleh mengurangi
        // lagi — tanpa koreksi ini drop baru yang masuk
        // sesudah ambil-gagal ikut tertelan konversi delta.
        overflowDrops.set((overflowDrops.get() - (persistedOverflowDrops - takenUnpersistedOverflowDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        expiredDrops.set((expiredDrops.get() - (persistedExpiredDrops - takenUnpersistedExpiredDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        priorityDrops.set((priorityDrops.get() - (persistedPriorityDrops - takenUnpersistedPriorityDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        exhaustedDrops.set((exhaustedDrops.get() - (persistedExhaustedDrops - takenUnpersistedExhaustedDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        rejectedDrops.set((rejectedDrops.get() - (persistedRejectedDrops - takenUnpersistedRejectedDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        corruptDrops.set((corruptDrops.get() - (persistedCorruptDrops - takenUnpersistedCorruptDrops).coerceAtLeast(0L)).coerceAtLeast(0L))
        dropsDirty = true
    }

    private fun noteOverflowLocked(by: Long = 1L, persist: Boolean = true) {
        noteDropLocked(overflowDrops, by, persist)
    }

    private fun noteExpiredLocked(by: Long = 1L, persist: Boolean = true) {
        noteDropLocked(expiredDrops, by, persist)
    }

    private fun noteDropLocked(counter: java.util.concurrent.atomic.AtomicLong, by: Long, persist: Boolean) {
        try {
            counter.addAndGet(by)
        } catch (_: Exception) {
        }
        dropsDirty = true
        if (persist && !restoringDrops) {
            // Persist penghitung ditunda ke drain (issue
            // #1583): commit langsung di sini menulis ulang
            // SELURUH berkas prefs terenkripsi (termasuk blob
            // JSON antrean) hanya untuk mengubah 6 angka —
            // badai drop membayar satu tulis penuh per
            // catatan. Drain memang menulis penghitung kotor
            // pada larinya, dan ambilan laporan tetap persist
            // sinkron lewat jalurnya sendiri (#1332).
            schedulePersistLocked()
        }
    }

    // Batas efektif antrean (issue #842): kelonggaran +5 milik
    // pesan prioritas yang ADA di antrean, bukan bendera pesan yang
    // sedang masuk. Sebelumnya satu pesan biasa yang masuk ke
    // antrean berisi 105 prioritas menyusutkan batas ke 100 dan
    // mengorbankan 5 prioritas tertua.
    private fun overCapLocked(queue: List<QueuedMessage>, incomingPriority: Boolean): Boolean {
        return QueueCap.overCap(queue.size, queue.any { it.priority }, incomingPriority) ||
            QueueCap.overTotalChars(queue.sumOf { it.message.length })
    }

    private fun evictOldestLocked(queue: MutableList<QueuedMessage>, persist: Boolean = true) {
        // Pilihan korban murni di QueueDecisions (issue #1673).
        val evicted = queue.removeAt(QueueDecisions.evictionIndex(queue.map { it.priority }))
        try {
            if (evicted.priority) priorityDrops.incrementAndGet()
        } catch (_: Exception) {
        }
        noteOverflowLocked(persist = persist)
        android.util.Log.w("MessageQueue", "Queue full, dropped oldest message")
    }

    private fun bootWallAt(): Long = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()

    // Terapkan batas ukuran per pesan (issue #926) pada titik
    // konstruksi item antrean.
    private fun potongPesan(message: String): String {
        return MessageTrim.trim(message)
    }

    private fun filterFresh(items: List<QueuedMessage>, wallCutoff: Long): List<QueuedMessage> {
        // Hitungan kesegarannya di QueueFresh (logika murni
        // teruji, issue #1028).
        val now = try {
            android.os.SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            0L
        }
        val bootAt = try {
            bootWallAt()
        } catch (_: Exception) {
            0L
        }
        // TTL per jenis (issue #1512): pesan prioritas/
        // darurat (admin dimatikan, percobaan buka kunci)
        // berumur 30 hari, bukan 7 seperti laporan biasa —
        // HP offline lama tak lagi menguapkan peringatan
        // terpenting lebih dulu. wallCutoff adalah titik
        // 7 hari; titik prioritas 23 hari lebih awal.
        val cutoffPrioritas = wallCutoff - 23 * 24 * 60 * 60_000L
        fun segar(it: QueuedMessage): Boolean =
            QueueFresh.isFresh(it.timestamp, it.elapsedAt, it.bootAt, if (it.priority) cutoffPrioritas else wallCutoff, now, bootAt)
        if (items.size <= 5) return items.filter { segar(it) }
        if (items.all { segar(it) }) return items
        val fresh = items.filter { segar(it) }
        // Penyelamatan "jam melompat" hanya dengan bukti
        // (issue #967): antrean warisan yang sungguh tua
        // memenuhi syarat yang sama persis (mayoritas basi +
        // semua bootAt<=0) dan dulu dipertahankan selamanya.
        // Bukti yang sah: ada pesan bertanggal masa depan.
        val nowWall = System.currentTimeMillis()
        if (QueueFresh.clockJumpRescue(items.size, fresh.size, items.all { it.bootAt <= 0L }, items.any { it.timestamp > nowWall + QueueFresh.FUTURE_PROOF_MS })) {
            android.util.Log.w("MessageQueue", "Clock jump suspected, keeping ${items.size} messages")
            return items
        }
        return fresh
    }

    private fun pruneVolatileLocked() {
        val cutoff = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
        val before = volatileQueue.size
        val fresh = filterFresh(volatileQueue, cutoff)
        val dropped = before - fresh.size
        if (dropped > 0) {
            volatileQueue.clear()
            volatileQueue.addAll(fresh)
            noteExpiredLocked(dropped.toLong())
            android.util.Log.w("MessageQueue", "Dropped $dropped expired volatile message(s)")
        }
    }

    fun getQueue(): List<QueuedMessage> {
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                pruneVolatileLocked()
                return volatileQueue.toList()
            }
            return readLocked().toList()
        }
    }

    fun removeMessages(messageIds: Collection<String>): Boolean {
        if (messageIds.isEmpty()) return true
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                volatileQueue.removeAll { it.id in messageIds }
                return true
            }
            val queue = readLocked().toMutableList()
            if (volatileOnly) {
                // Baca gagal total di tengah operasi (issue #915):
                // penghapusan BELUM terjadi di penyimpanan —
                // laporkan gagal agar pemanggil mencoba lagi,
                // bukan sukses semu yang membuat pesan terkirim
                // bangkit dan terkirim ulang.
                return false
            }
            val removed = queue.removeAll { it.id in messageIds }
            if (!removed && !persistDirty) return true
            val saved = persistWithRetriesLocked(queue)
            if (!saved) android.util.Log.e("MessageQueue", "Failed to persist message removal after retries")
            return saved
        }
    }

    // Catat kemajuan potongan terkirim pada item antrean
    // (issue #1682): persisten agar kematian proses di
    // tengah pesan panjang tidak mengulang potongan awal
    // pada run berikutnya. Kemajuan hidup dan mati
    // bersama itemnya — pesan sisa yang diantrekan ulang
    // adalah item baru yang mulai dari nol.
    fun noteChunkProgress(messageId: String, chunksSent: Int): Boolean {
        if (chunksSent <= 0) return true
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                val i = volatileQueue.indexOfFirst { it.id == messageId }
                if (i < 0) return false
                volatileQueue[i] = volatileQueue[i].copy(chunksSent = chunksSent)
                return true
            }
            val queue = readLocked().toMutableList()
            if (volatileOnly) return false
            val i = queue.indexOfFirst { it.id == messageId }
            if (i < 0) return false
            if (queue[i].chunksSent == chunksSent) return true
            queue[i] = queue[i].copy(chunksSent = chunksSent)
            return persistWithRetriesLocked(queue)
        }
    }

    // Kemajuan potongan + catatan tertolak dalam SATU
    // kunci (issue #2185): dua penulisan terpisah menyisakan
    // jendela mati-proses di antaranya — kemajuan terpersist
    // melewati potongan tertolak sementara catatannya belum
    // sempat ditulis, jadi angka tertolak di laporan kurang
    // hitung permanen. Catatan hanya ditulis bila kemajuan
    // sungguhan tersimpan (invarian #2057 tetap dijaga).
    fun noteChunkProgressWithRejected(messageId: String, chunksSent: Int, rejectedBy: Long): Boolean {
        if (chunksSent <= 0) return true
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                val i = volatileQueue.indexOfFirst { it.id == messageId }
                if (i < 0) return false
                volatileQueue[i] = volatileQueue[i].copy(chunksSent = chunksSent)
                if (rejectedBy > 0L) noteDropLocked(rejectedDrops, rejectedBy, true)
                return true
            }
            val queue = readLocked().toMutableList()
            if (volatileOnly) return false
            val i = queue.indexOfFirst { it.id == messageId }
            if (i < 0) return false
            if (queue[i].chunksSent != chunksSent) {
                queue[i] = queue[i].copy(chunksSent = chunksSent)
                if (!persistWithRetriesLocked(queue)) return false
            }
            if (rejectedBy > 0L) noteDropLocked(rejectedDrops, rejectedBy, true)
            return true
        }
    }

    fun registerTransientFailures(messageIds: Collection<String>): Pair<List<String>, Int> {
        return registerWithBudget(messageIds, MAX_TRANSIENT_RETRIES)
    }

    private fun registerWithBudget(messageIds: Collection<String>, budget: Int): Pair<List<String>, Int> {
        if (messageIds.isEmpty()) return Pair(emptyList(), 0)
        synchronized(lock) {
            // Samakan dengan semua mutasi lain (issue #998):
            // coba pulihkan antrean persisten dulu; tanpa ini
            // pendaftaran retry berjalan di salinan volatile
            // walau penyimpanan sudah bisa dibuka lagi.
            ensureRestored()
            var maxRetry = 0
            if (volatileOnly) {
                pruneVolatileLocked()
                val drop = mutableListOf<String>()
                // Akuntansi anggaran murni di QueueDecisions
                // (issue #1673); di sini hanya penerapan.
                val tertarget = volatileQueue.indices.filter { volatileQueue[it].id in messageIds }
                val (gugur, maksRetry) = QueueDecisions.retryBudgetOutcome(tertarget.map { volatileQueue[it].retryCount }, budget)
                maxRetry = maksRetry
                for ((k, i) in tertarget.withIndex()) {
                    val updated = volatileQueue[i].copy(retryCount = volatileQueue[i].retryCount + 1)
                    volatileQueue[i] = updated
                    if (gugur[k]) drop.add(updated.id)
                }
                volatileQueue.removeAll { it.id in drop }
                return Pair(drop, maxRetry)
            }
            val original = readLocked().toMutableList()
            if (volatileOnly) {
                // Baca gagal total di tengah operasi (issue #915):
                // jangan catat percobaan ulang dari daftar kosong
                // semu; batalkan putaran ini dengan aman.
                return Pair(emptyList(), 0)
            }
            val queue = original.toMutableList()
            val drop = mutableListOf<String>()
            // Akuntansi anggaran murni di QueueDecisions
            // (issue #1673); di sini hanya penerapan.
            val tertarget = queue.indices.filter { queue[it].id in messageIds }
            val (gugur, maksRetry) = QueueDecisions.retryBudgetOutcome(tertarget.map { queue[it].retryCount }, budget)
            maxRetry = maksRetry
            for ((k, i) in tertarget.withIndex()) {
                val updated = queue[i].copy(retryCount = queue[i].retryCount + 1)
                queue[i] = updated
                if (gugur[k]) drop.add(updated.id)
            }
            queue.removeAll { it.id in drop }
            if (!persistWithRetriesLocked(queue)) {
                cached = original
                if (!persistWithRetriesLocked(original)) {
                    android.util.Log.e("MessageQueue", "Failed to persist retry rollback after retries")
                }
                return Pair(emptyList(), maxRetry)
            }
            return Pair(drop, maxRetry)
        }
    }

    private fun persistWithRetriesLocked(queue: MutableList<QueuedMessage>, attempts: Int = 3): Boolean {
        repeat(attempts) {
            if (persistLocked(queue, force = true, syncOnMain = true)) return true
        }
        return false
    }

    fun queueGeneration(): Long {
        return generationCounter.get()
    }

    fun clearQueue(): Boolean {
        synchronized(lock) {
            generationCounter.incrementAndGet()
            expiredPruneTerpersistRestore = 0L
            corruptSidikTerakhir = null
            cached = mutableListOf()
            persistDirty = false
            volatileQueue.clear()
            overflowDrops.set(0L)
            expiredDrops.set(0L)
            priorityDrops.set(0L)
            exhaustedDrops.set(0L)
            rejectedDrops.set(0L)
            corruptDrops.set(0L)
            persistedOverflowDrops = 0L
            persistedExpiredDrops = 0L
            persistedPriorityDrops = 0L
            persistedExhaustedDrops = 0L
            persistedRejectedDrops = 0L
            persistedCorruptDrops = 0L
            dropsDirty = false
            clearTakenUnpersistedLocked()
            val wipe = if (volatileOnly) {
                try {
                    PreferencesManager.openEncryptedPrefs(appContext, QUEUE_PREFS_NAME)
                } catch (_: Exception) {
                    null
                }
            } else {
                sharedPreferences
            }
            val cleared = synchronized(persistMutex) {
                jsonCache.clear()
                lastWrittenJson = null
                lastWrittenIds = null
                persistVersion++
                pendingSnapshot = null
                val removed = try {
                    wipe?.edit()?.remove(KEY_QUEUE)?.remove(KEY_QUEUE_BAK)?.remove(KEY_OVERFLOW_DROPS)?.remove(KEY_EXPIRED_DROPS)?.remove(KEY_PRIORITY_DROPS)?.remove(KEY_EXHAUSTED_DROPS)?.remove(KEY_REJECTED_DROPS)?.remove(KEY_CORRUPT_DROPS)?.remove(KEY_WIPE_PENDING)?.commit() == true
                } catch (_: Exception) {
                    false
                }
                removed || try {
                    wipe?.edit()?.putString(KEY_QUEUE, "[]")?.putString(KEY_QUEUE_BAK, "[]")?.remove(KEY_WIPE_PENDING)
                        ?.putLong(KEY_OVERFLOW_DROPS, 0L)?.putLong(KEY_EXPIRED_DROPS, 0L)
                        ?.putLong(KEY_PRIORITY_DROPS, 0L)?.putLong(KEY_EXHAUSTED_DROPS, 0L)
                        ?.putLong(KEY_REJECTED_DROPS, 0L)?.putLong(KEY_CORRUPT_DROPS, 0L)?.commit() == true
                } catch (_: Exception) {
                    false
                }
            }
            if (!cleared) {
                // Penanda wipe TAHAN di cakram (issue #1371):
                // penanda memori di bawah mati bersama proses,
                // jadi untuk mode persisten wipe yang gagal
                // total dituliskan niatnya ke cakram lewat satu
                // commit kecil terpisah — pemuat berikutnya
                // mengeksekusi wipe SEBELUM membaca isi lama
                // (terapkanWipeTertundaLocked), sehingga
                // antrean terhapus tak bangkit lintas mati-
                // proses dan terkirim ke konfigurasi baru.
                try { wipe?.edit()?.putBoolean(KEY_WIPE_PENDING, true)?.commit() } catch (_: Exception) { }
                persistDirty = true
                // Wipe GAGAL (issue #1333): baseline sudah
                // ternolkan sebelum hasilnya diketahui, jadi
                // keadaan nol ini harus MENANG atas cakram
                // lama di semua mode — penanda wipe tertunda
                // kini dipasang juga di mode persisten (dulu
                // hanya volatile), dan dropsDirty memastikan
                // hitungan nol tertulis menimpa cakram pada
                // persist berikutnya, tanpa menunggu
                // perjalanan pulang-pergi volatile.
                dropWipePendingVolatile = true
                dropsDirty = true
            } else {
                dropWipePendingVolatile = false
            }
            return cleared
        }
    }

    // Lepas cache yang bisa dibangun lagi (issue #1598):
    // dipanggil layanan saat sistem memberi sinyal tekanan
    // memori — jsonCache dibangun ulang malas oleh
    // snapshotJson, jadi membersihkannya aman.
    fun trimCaches() {
        synchronized(persistMutex) { jsonCache.clear() }
    }

    fun flushSync() {
        try {
            val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
            if (volatileOnly && !onMain) {
                try {
                    tryRestorePersistent()
                } catch (_: Exception) {
                }
            }
            if (sharedPreferences == null) return
            synchronized(lock) {
                val pending = cached
                if (pending != null) persistLocked(pending, force = true, syncOnMain = true)
                if (dropsDirty) persistDropCountsLocked()
            }
            if (onMain) return
            try {
                persistExecutor.submit(java.lang.Runnable { }).get(5L, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    // Eksekusi wipe cakram yang tertunda lintas proses
    // (issue #1371): mengembalikan true bila penanda tahan
    // ditemukan (isi cakram baru saja diwipe / memang harus
    // dianggap kosong). Dipanggil pemuat antrean dan pemuat
    // hitungan drop sebelum mereka membaca isi lama.
    private fun terapkanWipeTertundaLocked(): Boolean {
        val tertunda = try { sharedPreferences?.getBoolean(KEY_WIPE_PENDING, false) } catch (_: Exception) { false } == true
        if (!tertunda) return false
        try {
            synchronized(persistMutex) {
                sharedPreferences?.edit()?.remove(KEY_QUEUE)?.remove(KEY_QUEUE_BAK)?.remove(KEY_OVERFLOW_DROPS)?.remove(KEY_EXPIRED_DROPS)?.remove(KEY_PRIORITY_DROPS)?.remove(KEY_EXHAUSTED_DROPS)?.remove(KEY_REJECTED_DROPS)?.remove(KEY_CORRUPT_DROPS)?.remove(KEY_WIPE_PENDING)?.commit()
            }
        } catch (_: Exception) {
        }
        return true
    }

    // Penyelamatan per elemen (issue #1520): mengurai
    // larik JSON antrean elemen demi elemen. Mengembalikan
    // (pesan terselamatkan, jumlah elemen rusak), atau
    // null bila teksnya bukan larik JSON sama sekali
    // (jumlah hilang tak bisa dinilai dari blob itu).
    // Elemen sehat sesudah parse Gson (issue #2379):
    // id/message bisa null walau tipenya non-null.
    private fun elemenSehat(item: QueuedMessage?): Boolean =
        item != null && com.redeye.parentalmonitor.utils.QueueDecisions.elemenAntreanSehat(item.id, item.message)

    private fun salvagePerElemen(teks: String?): Pair<MutableList<QueuedMessage>, Int>? {
        if (teks.isNullOrBlank()) return null
        val akar = try {
            com.google.gson.JsonParser.parseString(teks)
        } catch (_: Exception) {
            return null
        }
        if (!akar.isJsonArray) return null
        val selamat = mutableListOf<QueuedMessage>()
        var rusak = 0
        for (el in akar.asJsonArray) {
            try {
                val item = gson.fromJson(el, QueuedMessage::class.java)
                if (elemenSehat(item)) selamat.add(item) else rusak++
            } catch (_: Exception) {
                rusak++
            }
        }
        return selamat to rusak
    }

    private fun readLocked(): MutableList<QueuedMessage> {
        cached?.let {
            val cutoffCached = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
            val freshCached = filterFresh(it, cutoffCached)
            if (freshCached.size != it.size) {
                noteExpiredLocked((it.size - freshCached.size).toLong())
                android.util.Log.w("MessageQueue", "Dropped ${it.size - freshCached.size} expired message(s)")
                val kept = freshCached.toMutableList()
                persistLocked(kept)
                return kept
            }
            return it
        }
        if (terapkanWipeTertundaLocked()) {
            val kosong = mutableListOf<QueuedMessage>()
            cached = kosong
            return kosong
        }
        var json: String? = null
        var bacaUtamaMelempar = false
        try {
            json = sharedPreferences?.getString(KEY_QUEUE, null)
        } catch (e: Exception) {
            // Lemparan baca utama (issue #2069): dekripsi
            // bisa gagal pada SATU nilai ini sementara
            // nilai cadangan tetap sah -- jangan langsung
            // jatuh ke volatile; coba cadangan dulu dan
            // biarkan tangga parse/salvage di bawah
            // berjalan atas isinya. Hanya bila cadangan
            // juga gagal baca/kosong barulah jatuh ke
            // volatile, dan kehilangannya dicatat sebagai
            // batas bawah corrupt, selaras doktrin kedua
            // blob tak terbaca di tangga parse.
            bacaUtamaMelempar = true
            android.util.Log.w("MessageQueue", "Queue read failed, trying backup value: ${com.redeye.parentalmonitor.utils.Redact.token(e.message, *secretsUntukRedaksi(e.message))}")
        }
        if (bacaUtamaMelempar) {
            val bakJson = try { sharedPreferences?.getString(KEY_QUEUE_BAK, null) } catch (_: Exception) { null }
            if (!bakJson.isNullOrBlank()) {
                json = bakJson
            } else {
                catatCorruptSekali(sidikPasangan(null, bakJson), 1L)
                // Perbaiki nilai rusak di tempat (issue
                // #2074): tulis antrean kosong yang sah
                // menimpa kedua nilai, meniru ujung tangga
                // parse -- bacaan berikutnya lalu melihat
                // antrean kosong yang sehat, bukan
                // menabrak kerusakan yang sama dan
                // mencatat corrupt berulang pada setiap
                // siklus pulih. Bila tulis perbaikan
                // gagal (penyimpanan sungguh tak bisa
                // dipakai), barulah jatuh ke volatile
                // seperti sebelumnya; json tetap null
                // sehingga aliran di bawah memuat antrean
                // kosong.
                val pulih = try {
                    persistLocked(mutableListOf(), force = true, syncOnMain = true, replaceBackup = true)
                } catch (_: Exception) {
                    false
                }
                if (!pulih) {
                    volatileOnly = true
                    keepUnpersistedDropsLocked()
                    cached = null
                    try {
                        com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSendNext(appContext, 60_000L)
                    } catch (_: Exception) {
                    }
                    return mutableListOf()
                }
            }
        }
        var parsedOk = false
        var elemenRusakUtama = 0
        val loaded: MutableList<QueuedMessage> = try {
            if (json == null) mutableListOf()
            else {
                val parsed = gson.fromJson(json, arrayType)?.toMutableList() ?: mutableListOf()
                // Elemen null / medan wajib hilang ditolak
                // (issue #2379), bukan diterima sehat.
                val sehat = parsed.filter { elemenSehat(it) }.toMutableList()
                elemenRusakUtama = parsed.size - sehat.size
                parsedOk = true
                sehat
            }
        } catch (e: Exception) {
            // Penyelamatan per elemen + hitungan hilang
            // (issue #1520): parse all-or-nothing dulu
            // membuang SELURUH antrean gara-gara satu
            // elemen rusak, dan kehilangannya tak dihitung
            // di mana pun. Kini elemen yang masih terbaca
            // diselamatkan, yang rusak DIHITUNG ke kategori
            // corruptDrops dan dilaporkan seperti kategori
            // drop lain; cadangan utuh tetap jalan terakhir.
            val bakJson = try { sharedPreferences?.getString(KEY_QUEUE_BAK, null) } catch (_: Exception) { null }
            val sidik = sidikPasangan(json, bakJson)
            val selamatUtama = salvagePerElemen(json)
            val recovered: MutableList<QueuedMessage>
            if (selamatUtama != null && (selamatUtama.first.isNotEmpty() || selamatUtama.second > 0)) {
                recovered = selamatUtama.first
                var hilangUtama = selamatUtama.second
                if (hilangUtama > 0 && bakJson != null) {
                    // Elemen rusak di utama dicoba dari
                    // cadangan SEBELUM hasil salvage
                    // menimpa cadangan (issue #1728):
                    // cadangan kerap cermin generasi yang
                    // sama, jadi salinan sehat elemen itu
                    // sering masih ada di sana.
                    val dariCadangan: List<QueuedMessage> = try {
                        gson.fromJson(bakJson, arrayType)?.filter { elemenSehat(it) }
                    } catch (_: Exception) {
                        null
                    } ?: salvagePerElemen(bakJson)?.first ?: emptyList()
                    val idSelamat = recovered.map { it.id }.toHashSet()
                    // Saringan bertumbuh (issue #1756):
                    // id yang sudah digabungkan ikut
                    // masuk himpunan, jadi id ganda di
                    // dalam cadangan sendiri tidak lolos
                    // dua-duanya.
                    val tambahan = dariCadangan.filter { idSelamat.add(it.id) }
                    if (tambahan.isNotEmpty()) {
                        recovered.addAll(tambahan)
                        hilangUtama = (hilangUtama - tambahan.size).coerceAtLeast(0)
                        android.util.Log.w("MessageQueue", "Queue salvage: recovered ${tambahan.size} element(s) from backup")
                    }
                }
                if (hilangUtama > 0) {
                    catatCorruptSekali(sidik, hilangUtama.toLong())
                }
                android.util.Log.w("MessageQueue", "Queue storage corrupt, salvaged ${recovered.size} message(s), lost $hilangUtama")
            } else {
                val utuh: MutableList<QueuedMessage>? = try {
                    if (bakJson == null) null
                    else gson.fromJson(bakJson, arrayType)?.filter { elemenSehat(it) }?.toMutableList()
                } catch (_: Exception) {
                    null
                }
                if (utuh != null) {
                    recovered = utuh
                    if (!json.isNullOrBlank()) {
                        // Blob utama rusak total tetapi
                        // cadangan pulih utuh: kejadian
                        // korupnya tetap dicatat dengan
                        // lantai 1 (issue #2101), sejajar
                        // doktrin lantai cabang tetangga --
                        // pesan yang hanya ada di generasi
                        // utama hilang dan jumlah pastinya
                        // tak diketahui.
                        catatCorruptSekali(sidik, 1L)
                    }
                    android.util.Log.w("MessageQueue", "Queue storage corrupt, recovered ${recovered.size} message(s) from backup")
                } else {
                    val selamatBak = salvagePerElemen(bakJson)
                    recovered = selamatBak?.first ?: mutableListOf()
                    val hilang = selamatBak?.second ?: 0
                    if (hilang > 0) {
                        catatCorruptSekali(sidik, hilang.toLong())
                    } else if (!json.isNullOrBlank() || !bakJson.isNullOrBlank()) {
                        // Kedua blob tak terbaca sama sekali:
                        // jumlah pastinya tak diketahui — catat
                        // 1 sebagai batas bawah agar kejadiannya
                        // tetap terhitung & terlaporkan.
                        catatCorruptSekali(sidik, 1L)
                    }
                    android.util.Log.w("MessageQueue", "Queue storage corrupt, salvaged ${recovered.size} message(s) from backup elements, lost $hilang")
                }
            }
            try {
                persistLocked(recovered, force = true, syncOnMain = true, replaceBackup = true)
            } catch (_: Exception) {
            }
            recovered
        }
        if (parsedOk && json != null) {
            try {
                val prefs = sharedPreferences
                if (prefs != null) {
                    synchronized(persistMutex) {
                        val cur = try { prefs.getString(KEY_QUEUE, null) } catch (_: Exception) { null }
                        if (cur != null && prefs.getString(KEY_QUEUE_BAK, null) != cur) {
                            val editor = prefs.edit()?.putString(KEY_QUEUE_BAK, cur)
                            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                                editor?.apply()
                                if (bakSyncQueued.compareAndSet(false, true)) {
                                    try {
                                        persistExecutor.execute {
                                            try {
                                                val live = sharedPreferences
                                                if (live != null) {
                                                    synchronized(persistMutex) {
                                                        val nowMain = try { live.getString(KEY_QUEUE, null) } catch (_: Exception) { null }
                                                        if (nowMain != null && live.getString(KEY_QUEUE_BAK, null) != nowMain) {
                                                            live.edit()?.putString(KEY_QUEUE_BAK, nowMain)?.commit()
                                                        }
                                                    }
                                                }
                                            } catch (_: Exception) {
                                            } finally {
                                                bakSyncQueued.set(false)
                                            }
                                        }
                                    } catch (_: Exception) {
                                        bakSyncQueued.set(false)
                                    }
                                }
                            } else {
                                editor?.commit()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (parsedOk && elemenRusakUtama > 0) {
            // Catat + perbaiki di tempat (issue #2379):
            // tanpa tulis ulang, bacaan berikut menabrak
            // elemen rusak yang sama.
            catatCorruptSekali(sidikPasangan(json, null), elemenRusakUtama.toLong())
            try { persistLocked(loaded, force = true, syncOnMain = true, replaceBackup = true) } catch (_: Exception) { }
        } else if (parsedOk) corruptSidikTerakhir = null
        val cutoff = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
        val fresh = filterFresh(loaded, cutoff).toMutableList()
        if (fresh.size != loaded.size) {
            noteExpiredLocked((loaded.size - fresh.size).toLong())
            android.util.Log.w("MessageQueue", "Dropped ${loaded.size - fresh.size} expired message(s)")
            // Selama restore, tulisan prune harus terbukti
            // tercakram saat itu juga (issue #2090): nilai
            // true dari jalur tunda persistLocked belum
            // menulis apa pun, dan catch restore membuang
            // snapshot tertundanya sambil mempertahankan
            // catatan #2083 -- restore berikutnya lalu
            // mencatat pesan yang sama kedua kalinya.
            // Paksa tulis sinkron seperti akhir tangga
            // parse; di luar restore jalur tunda tetap
            // cukup karena tak ada rollback yang membuang
            // snapshot-nya.
            val pruneTertulis = if (restoringDrops) {
                persistLocked(fresh, force = true, syncOnMain = true)
            } else {
                persistLocked(fresh)
            }
            if (restoringDrops && pruneTertulis) {
                val jumlahPrune = (loaded.size - fresh.size).toLong()
                expiredPruneSelamaRestore += jumlahPrune
                // Catatannya ikut tercakram sekarang juga
                // (issue #2096): gabungkan jumlah prune ke
                // kunci expired di cakram dan daftarkan ke
                // lapangan pengurang gabungan, agar kematian
                // proses sebelum persist akhir restore tidak
                // menghilangkan catatan yang antreannya
                // sudah ter-prune. Gagal commit membiarkan
                // keadaan seperti semula (catatan hanya di
                // memori, jendela lama pada subkasus itu).
                try {
                    val cakramExpired = sharedPreferences?.getLong(KEY_EXPIRED_DROPS, 0L) ?: 0L
                    val editorPrune = sharedPreferences?.edit()
                    if (editorPrune != null && editorPrune.putLong(KEY_EXPIRED_DROPS, cakramExpired + jumlahPrune).commit()) {
                        expiredPruneTerpersistRestore += jumlahPrune
                    }
                } catch (_: Exception) {
                }
            }
            return fresh
        }
        cached = loaded
        return loaded
    }

    private fun persistLocked(queue: MutableList<QueuedMessage>, force: Boolean = false, syncOnMain: Boolean = false, replaceBackup: Boolean = false): Boolean {
        cached = queue
        val prefs = sharedPreferences ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastPersistAt < 2000L) {
            val version = ++persistVersion
            pendingSnapshot = version to ArrayList(queue)
            persistDirty = true
            schedulePersistLocked()
            // Audit 2257: tulis masih tertunda di debounce —
            // laporkan false, bukan true: kematian proses
            // dalam jendela 2 detik menghilangkan pesan yang
            // pemanggil kira sudah terpersist. Menunggu tulis
            // selesai di sini tak bisa: drain butuh kunci
            // yang sedang dipegang pemanggil.
            return false
        }
        lastPersistAt = now
        persistDirty = false
        val version = ++persistVersion
        if (!syncOnMain && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            pendingSnapshot = version to ArrayList(queue)
            persistDirty = true
            schedulePersistLocked()
            // Audit 2257: sama seperti jalur debounce —
            // tulis yang ditunda ke drain bukan persist.
            return false
        }
        val saved = writeSnapshot(prefs, ArrayList(queue), version, replaceBackup)
        if (saved) {
            drainFailCount = 0
        } else {
            // Tulis langsung gagal (issue #1357): snapshot tak
            // boleh hanya hidup di memori dengan persistDirty
            // menggantung — drain yang datang belakangan akan
            // membersihkan dirty tanpa menulis (pendingSnapshot
            // kosong), dan cakram mempertahankan keadaan lama
            // (prune kedaluwarsa terproses dua kali sesudah
            // proses mati, mutasi hilang senyap). Antrikan
            // sebagai pending dan jadwalkan drain agar mesin
            // retry yang sama menyelesaikannya.
            pendingSnapshot = version to ArrayList(queue)
            persistDirty = true
            schedulePersistLocked()
        }
        return saved
    }

    private fun jadwalUlangDrain(delayMs: Long): Boolean {
        return try {
            persistScheduler.schedule({
                try {
                    persistExecutor.execute { drainPersist() }
                } catch (_: Exception) {
                }
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun schedulePersistLocked() {
        if (!persistQueued.compareAndSet(false, true)) return
        try {
            persistExecutor.execute { drainPersist() }
        } catch (_: Exception) {
            persistQueued.set(false)
        }
    }

    private fun snapshotJson(snapshot: List<QueuedMessage>): String {
        if (snapshot.isEmpty()) {
            jsonCache.clear()
            return "[]"
        }
        val sb = StringBuilder()
        sb.append('[')
        var first = true
        for (msg in snapshot) {
            if (!first) sb.append(',')
            first = false
            val hit = jsonCache[msg.id]
            if (hit != null && hit.first == msg) {
                sb.append(hit.second)
            } else {
                val json = gson.toJson(msg)
                jsonCache[msg.id] = msg to json
                sb.append(json)
            }
        }
        sb.append(']')
        // Cache selalu mencerminkan isi snapshot (issue
        // #1594): dulu entri pesan yang sudah terkirim/
        // terhapus baru dibuang bila jumlahnya melewati
        // 2x ukuran antrean + 64, sehingga salinan JSON
        // pesan mati menumpuk di luar batas agregat
        // antrean. Kini dibuang pada persist yang sama —
        // ongkosnya satu HashSet <=105 id per persist yang
        // memang sudah ter-debounce.
        val ids = snapshot.mapTo(HashSet()) { it.id }
        jsonCache.keys.retainAll(ids)
        return sb.toString()
    }

    private fun writeSnapshot(prefs: SharedPreferences, snapshot: List<QueuedMessage>, version: Long, replaceBackup: Boolean = false): Boolean {
        synchronized(persistMutex) {
            if (persistVersion != version) return true
            val json = snapshotJson(snapshot)
            val saved = try {
                val editor = prefs.edit()
                val old = lastWrittenJson ?: try { prefs.getString(KEY_QUEUE, null) } catch (_: Exception) { null }
                if (editor != null && replaceBackup) {
                    editor.putString(KEY_QUEUE_BAK, json)
                } else if (editor != null && old != null && old != json) {
                    // Penghapusan murni menjalar ke
                    // cadangan (issue #1756): tulis yang
                    // id-nya subhimpunan dari isi lama
                    // (jalur terkirim/terhapus) menulis
                    // cadangan = isi baru juga. Rotasi
                    // satu generasi untuk tulis lain
                    // membuat pesan yang sudah sah
                    // terhapus tetap hidup di cadangan
                    // dan bangkit lewat gabungan salvage
                    // #1728 sebagai duplikat.
                    // Id isi lama tanpa parse ulang bila
                    // isi lama adalah tulisan kita sendiri
                    // (issue #1928); parse hanya untuk isi
                    // yang dibaca dari cakram (awal dingin).
                    val idLama = if (lastWrittenJson != null) {
                        lastWrittenIds
                    } else {
                        try {
                            gson.fromJson(old, arrayType)?.map { it.id }?.toHashSet()
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val hapusMurni = idLama != null &&
                        snapshot.all { it.id in idLama }
                    editor.putString(KEY_QUEUE_BAK, if (hapusMurni) json else old)
                }
                // Snapshot sah yang berhasil tertulis
                // menggantikan wipe yang tertunda (issue
                // #1375): penanda KEY_WIPE_PENDING gugur di
                // editor yang sama, atomik dengan isi barunya —
                // tanpa ini penanda basi dari wipe gagal bisa
                // menghapus antrean sah pasca-wipe pada start
                // berikutnya. Persist hitungan drop saja TIDAK
                // menggugurkannya (isi antrean lama di cakram
                // belum tentu sudah terganti).
                editor?.remove(KEY_WIPE_PENDING)
                editor?.putString(KEY_QUEUE, json)?.commit() == true
            } catch (_: Exception) {
                false
            }
            if (saved) {
                corruptSidikTerakhir = null
                lastWrittenJson = json
                lastWrittenIds = snapshot.mapTo(HashSet()) { it.id }
            }
            if (!saved && persistVersion == version) persistDirty = true
            return saved
        }
    }

    private fun drainPersist() {
        while (true) {
            val prefs: SharedPreferences
            val snapshot: List<QueuedMessage>
            val version: Long
            synchronized(lock) {
                val pending = pendingSnapshot
                val currentPrefs = sharedPreferences
                if (pending == null || currentPrefs == null || !persistDirty) {
                    // Tak ada snapshot antrean untuk ditulis,
                    // tetapi penghitung drop bisa kotor sendiri
                    // (issue #1583): tulis penghitungnya saja
                    // sebelum berhenti, jangan dibuang senyap.
                    if (pending == null && currentPrefs != null && dropsDirty) persistDropCountsLocked()
                    pendingSnapshot = null
                    persistDirty = false
                    persistQueued.set(false)
                    return
                }
                pendingSnapshot = null
                persistDirty = false
                prefs = currentPrefs
                version = pending.first
                snapshot = pending.second
                // Penghitung drop tidak ditulis sebelum
                // snapshot antrean: bila proses mati sesudah
                // commit penghitung tetapi sebelum snapshot
                // tercakram, antrean lama dibaca lagi dan
                // batch yang sama dicatat kedua kalinya
                // (issue #2111). Sesudah snapshot berhasil,
                // putaran drain berikutnya menulis penghitung
                // lewat cabang khusus-penghitung di atas.
            }
            if (!writeSnapshot(prefs, snapshot, version)) {
                var delayMs = 0L
                var giveUp = false
                synchronized(lock) {
                    if (pendingSnapshot == null) {
                        pendingSnapshot = version to snapshot
                        persistDirty = true
                    }
                    drainFailCount++
                    if (drainFailCount > MAX_DRAIN_RETRIES) {
                        giveUp = true
                        drainFailCount = 0
                    } else {
                        delayMs = (1000L shl (drainFailCount - 1)).coerceAtMost(60_000L)
                    }
                }
                if (giveUp) {
                    if (!jadwalUlangDrain(GIVE_UP_RETRY_MS)) {
                        persistQueued.set(false)
                    }
                    android.util.Log.e("MessageQueue", "Persist drain retries exhausted; snapshot kept dirty, slow retry scheduled")
                } else if (!jadwalUlangDrain(delayMs)) {
                    persistQueued.set(false)
                }
                return
            }
            synchronized(lock) {
                drainFailCount = 0
                if (pendingSnapshot == null && !persistDirty && !dropsDirty) {
                    persistQueued.set(false)
                    return
                }
                if (pendingSnapshot == null && persistDirty) {
                    pendingSnapshot = cached?.let { persistVersion to ArrayList(it) }
                    persistDirty = pendingSnapshot != null
                }
            }
        }
    }

    fun hasMessages(): Boolean {
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                pruneVolatileLocked()
                return volatileQueue.isNotEmpty()
            }
            return readLocked().isNotEmpty()
        }
    }

    private fun takeDropsLocked(counter: java.util.concurrent.atomic.AtomicLong): Long {
        val n = counter.getAndSet(0L)
        if (n <= 0L) return 0L
        dropsDirty = true
        if (!volatileOnly && !persistDropCountsLocked()) {
            // Persist hasil ambil GAGAL (issue #1332): cakram
            // masih memuat angka yang barusan diambil — catat
            // penandanya agar gabungan pulih tak
            // membangkitkannya sebagai laporan kedua.
            when (counter) {
                overflowDrops -> takenUnpersistedOverflowDrops += n
                expiredDrops -> takenUnpersistedExpiredDrops += n
                priorityDrops -> takenUnpersistedPriorityDrops += n
                exhaustedDrops -> takenUnpersistedExhaustedDrops += n
                rejectedDrops -> takenUnpersistedRejectedDrops += n
                corruptDrops -> takenUnpersistedCorruptDrops += n
            }
        }
        return n
    }

    fun takeOverflowDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(overflowDrops)
        }
    }

    fun takePriorityDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(priorityDrops)
        }
    }

    fun takeExpiredDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(expiredDrops)
        }
    }

    fun restoreOverflowDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda terambil hanya berkurang di mode
            // persisten (issue #2036): saat volatile,
            // angka yang dipulihkan sudah kembali ke
            // memori sedangkan salinan cakramnya masih
            // utuh — menolkan penanda di sini membuat
            // gabungan pulih (loadDropCountsLocked
            // aditif) menambahkannya sekali lagi dari
            // cakram, hitungan ganda dalam proses yang
            // sama. Penanda tetap membuat gabungan
            // menguranginya tepat sekali; persist
            // gabungan yang sukses menolkannya.
            if (!volatileOnly) takenUnpersistedOverflowDrops = (takenUnpersistedOverflowDrops - by).coerceAtLeast(0L)
            noteOverflowLocked(by)
        }
    }

    fun restorePriorityDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda tetap saat volatile (issue #2036).
            if (!volatileOnly) takenUnpersistedPriorityDrops = (takenUnpersistedPriorityDrops - by).coerceAtLeast(0L)
            noteDropLocked(priorityDrops, by, true)
        }
    }

    fun restoreExpiredDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda tetap saat volatile (issue #2036).
            if (!volatileOnly) takenUnpersistedExpiredDrops = (takenUnpersistedExpiredDrops - by).coerceAtLeast(0L)
            noteExpiredLocked(by)
        }
    }

    fun noteExhaustedDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            noteDropLocked(exhaustedDrops, by, true)
        }
    }

    fun noteRejectedDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            noteDropLocked(rejectedDrops, by, true)
        }
    }

    fun takeExhaustedDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(exhaustedDrops)
        }
    }

    fun takeRejectedDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(rejectedDrops)
        }
    }

    fun restoreExhaustedDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda tetap saat volatile (issue #2036).
            if (!volatileOnly) takenUnpersistedExhaustedDrops = (takenUnpersistedExhaustedDrops - by).coerceAtLeast(0L)
            noteDropLocked(exhaustedDrops, by, true)
        }
    }

    fun restoreRejectedDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda tetap saat volatile (issue #2036).
            if (!volatileOnly) takenUnpersistedRejectedDrops = (takenUnpersistedRejectedDrops - by).coerceAtLeast(0L)
            noteDropLocked(rejectedDrops, by, true)
        }
    }

    // Kategori drop keenam (issue #1520): pesan yang
    // hilang karena data antrean RUSAK — dulu kehilangan
    // ini satu-satunya yang tak dihitung/dilaporkan.
    private fun sidikPasangan(a: String?, b: String?): String =
        (a?.length ?: -1).toString() + ":" + (a?.hashCode() ?: 0) + ":" + (b?.length ?: -1) + ":" + (b?.hashCode() ?: 0)

    // Mencatat corrupt hanya bila pasangan nilai rusak
    // ini belum pernah dicatat (issue #2082).
    private fun catatCorruptSekali(sidik: String, jumlah: Long) {
        if (corruptSidikTerakhir == sidik) return
        try {
            noteCorruptDrops(jumlah)
            corruptSidikTerakhir = sidik
        } catch (_: Exception) {
        }
    }

    fun noteCorruptDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            noteDropLocked(corruptDrops, by, true)
        }
    }

    fun takeCorruptDrops(): Long {
        synchronized(lock) {
            return takeDropsLocked(corruptDrops)
        }
    }

    fun restoreCorruptDrops(by: Long) {
        if (by <= 0L) return
        synchronized(lock) {
            // Penanda tetap saat volatile (issue #2036).
            if (!volatileOnly) takenUnpersistedCorruptDrops = (takenUnpersistedCorruptDrops - by).coerceAtLeast(0L)
            noteDropLocked(corruptDrops, by, true)
        }
    }

    fun getQueueSize(): Int {
        synchronized(lock) {
            ensureRestored()
            if (volatileOnly) {
                pruneVolatileLocked()
                return volatileQueue.size
            }
            // Ukuran murah (issue #1775): cache yang
            // sudah termuat dijawab langsung dari
            // ukurannya — sebelumnya pertanyaan ini
            // membayar readLocked() penuh (pindai
            // kesegaran atas seluruh antrean + alokasi
            // daftar saring) pada SETIAP panggilan,
            // termasuk dari dalam loop potongan sinkron.
            // Selisih yang mungkin: pesan kedaluwarsa
            // yang belum terpangkas ikut terhitung
            // sampai bacaan nyata berikutnya (jalur
            // tulis/drain memangkasnya) — untuk pemakai
            // angka ini (tampilan status + batas lunak
            // asupan) selisih sesaat itu aman.
            cached?.let { return it.size }
            return readLocked().size
        }
    }
}
