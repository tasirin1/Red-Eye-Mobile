package com.redeye.parentalmonitor.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import androidx.core.app.NotificationCompat
import com.redeye.parentalmonitor.ParentalMonitorApp
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.data.MessageQueue
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.network.TelegramMediaClient
import com.redeye.parentalmonitor.network.TelegramMessage
import com.redeye.parentalmonitor.network.TelegramPollClient
import com.redeye.parentalmonitor.utils.AccessPin
import com.redeye.parentalmonitor.utils.AppWatch
import com.redeye.parentalmonitor.utils.BootClock
import com.redeye.parentalmonitor.utils.ChatTujuanMedia
import com.redeye.parentalmonitor.utils.PhotoPause
import com.redeye.parentalmonitor.utils.CommandSuggest
import com.redeye.parentalmonitor.utils.ContactsPaging
import com.redeye.parentalmonitor.utils.HeldPhotos
import com.redeye.parentalmonitor.utils.CrashReporter
import com.redeye.parentalmonitor.utils.CurfewLogic
import com.redeye.parentalmonitor.utils.DayStamp
import com.redeye.parentalmonitor.utils.DailyFacts
import com.redeye.parentalmonitor.utils.DigestHighlights
import com.redeye.parentalmonitor.utils.DigestSchedule
import com.redeye.parentalmonitor.utils.FgsTypes
import com.redeye.parentalmonitor.utils.GeofenceLogic
import com.redeye.parentalmonitor.utils.Html
import com.redeye.parentalmonitor.utils.IntentParser
import com.redeye.parentalmonitor.utils.Liveness
import com.redeye.parentalmonitor.utils.MessageScheduler
import com.redeye.parentalmonitor.utils.OwnerAccess
import com.redeye.parentalmonitor.repository.CallLogRepository
import com.redeye.parentalmonitor.repository.SmsRepository
import com.redeye.parentalmonitor.utils.NetworkUtils
import com.redeye.parentalmonitor.utils.NotificationPrivacy
import com.redeye.parentalmonitor.utils.NumericArg
import com.redeye.parentalmonitor.utils.PatternBaseline
import com.redeye.parentalmonitor.utils.PermReport
import com.redeye.parentalmonitor.utils.PhotoFingerprint
import com.redeye.parentalmonitor.utils.PollTiming
import com.redeye.parentalmonitor.utils.ReportFormat
import com.redeye.parentalmonitor.utils.RingVolume
import com.redeye.parentalmonitor.utils.RestoreCode
import com.redeye.parentalmonitor.utils.RestoreRules
import com.redeye.parentalmonitor.utils.SettingsBackup
import com.redeye.parentalmonitor.utils.Sha256Hex
import com.redeye.parentalmonitor.utils.Sparkline
import com.redeye.parentalmonitor.utils.SmsCommandParser
import com.redeye.parentalmonitor.utils.SmsNumbers
import com.redeye.parentalmonitor.utils.TelegramSendPolicy
import com.redeye.parentalmonitor.utils.TimeFmt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import android.os.BatteryManager
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import com.redeye.parentalmonitor.utils.ServiceStart

class MonitoringService : Service() {

    private lateinit var preferencesManager: PreferencesManager
    private lateinit var smsRepository: SmsRepository
    private lateinit var callLogRepository: CallLogRepository
    private lateinit var messageQueue: MessageQueue
    private lateinit var cameraService: CameraService
    private val batteryManager: BatteryManager? by lazy {
        try { getSystemService(BATTERY_SERVICE) as? BatteryManager } catch (_: Exception) { null }
    }
    private val usageStatsManager: android.app.usage.UsageStatsManager? by lazy {
        try { getSystemService(USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager } catch (_: Exception) { null }
    }
    private val locationManagerSvc: android.location.LocationManager? by lazy {
        try { getSystemService(LOCATION_SERVICE) as? android.location.LocationManager } catch (_: Exception) { null }
    }
    private val connectivityManager: android.net.ConnectivityManager? by lazy {
        try { getSystemService(CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager } catch (_: Exception) { null }
    }
    private val audioManagerSvc: android.media.AudioManager? by lazy {
        try { getSystemService(AUDIO_SERVICE) as? android.media.AudioManager } catch (_: Exception) { null }
    }
    private val powerManagerSvc: android.os.PowerManager? by lazy {
        try { getSystemService(POWER_SERVICE) as? android.os.PowerManager } catch (_: Exception) { null }
    }
    private val devicePolicySvc: android.app.admin.DevicePolicyManager? by lazy {
        try { getSystemService(DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager } catch (_: Exception) { null }
    }
    private val mediaProjectionSvc: MediaProjectionManager? by lazy {
        try { getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager } catch (_: Exception) { null }
    }
    private val windowManagerSvc: android.view.WindowManager? by lazy {
        try { getSystemService(WINDOW_SERVICE) as? android.view.WindowManager } catch (_: Exception) { null }
    }

    private val scopeErrorHandler = CoroutineExceptionHandler { _, error ->
        try {
            CrashReporter.saveNow(this, error, background = true)
        } catch (_: Exception) {
        }
        android.util.Log.e("MonitoringService", "Background failure recorded: ${redactToken(error.message)}")
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + scopeErrorHandler)
    private val commandLock = kotlinx.coroutines.sync.Mutex()
    private val controlLock = kotlinx.coroutines.sync.Mutex()
    // Jalur laporan baca-saja (issue #1921): handler laporan
    // berat (digest/brief/dsb.) tak lagi menahan perintah
    // ubah-keadaan di commandLock, dan sebaliknya; laporan
    // tetap serial sesamanya di kunci ini.
    private val queryLock = kotlinx.coroutines.sync.Mutex()
    private val loginLock = kotlinx.coroutines.sync.Mutex()
    private val locationFetchMutex = kotlinx.coroutines.sync.Mutex()
    // Pelacakan login per pengirim (issue #2373): slot
    // tunggal lama ditimpa /login atau /start pengirim
    // lain dalam batch yang sama, sehingga perintah
    // pengikut login owner dibuang petunjuk belum login.
    // Peta dibatasi: entri selesai dibersihkan tiap
    // penyisipan dan ukuran dipangkas ke 32 tertua.
    private val loginJobPerPengirim = java.util.Collections.synchronizedMap(java.util.LinkedHashMap<String, kotlinx.coroutines.Job>())
    private val adoptionGateLock = Any()
    private val adoptionWaiters = java.util.TreeSet<Pair<Long, String>>(compareBy { it.first })
    private val cameraBusy = AtomicBoolean(false)
    private val smsBusy = AtomicBoolean(false)
    private val ringBusy = AtomicBoolean(false)
    private val recordBusy = AtomicBoolean(false)
    private val recorderActive = AtomicBoolean(false)
    // Penanda getMe pelajar username sedang berjalan (issue #1807).
    private val getMeSedangJalan = AtomicBoolean(false)
    private val phoneStateWarned = AtomicBoolean(false)
    @Volatile
    private var recordingKind = ""
    private val audioFlushBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val photoFlushBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val photoSendMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var curfewFetchFailAt = 0L
    // @Volatile (issue #918): jangkar anti-dobel laporan ini
    // dibaca/ditulis loop pemantau; saat restart loop tumpang
    // tindih sesaat, visibilitas antar-thread menentukan apakah
    // dedup-nya terlihat oleh loop pengganti.
    @Volatile
    private var digestAttemptAnchor = 0L
    @Volatile
    private var curfewAttemptKey = ""
    @Volatile
    private var schoolAttemptKey = ""
    @Volatile
    private var nightDigestAttemptKey = ""
    @Volatile
    private var begadangAttemptKey = ""
    private var trailMirrorRaw: String? = null
    private var trailMirrorPts: List<String>? = null
    private val videoFlushBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    // Penjaga reentransi bersama ketiga prune media
    // (issue #1821): prune tak punya penanda sibuknya
    // sendiri dan flush melepas busy-nya SEBELUM prune
    // berjalan di finally, jadi dua prune bisa berjalan
    // bersamaan dan menghitung korban yang sama.
    private val pruneBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val activeMediaFiles = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<File, Boolean>()
    )
    @Volatile
    private var ringJob: Job? = null
    @Volatile
    private var recordJob: Job? = null
    @Volatile
    private var smsJob: Job? = null
    @Volatile
    private var photoWatchdog: Job? = null
    @Volatile
    private var loopWatchdogJob: Job? = null
    @Volatile
    private var loopWatchdogNoticeAt = 0L
    @Volatile
    private var monitorBeatAt = 0L
    @Volatile
    private var monitorCycleMs = 0L
    @Volatile
    private var cameraBeatAt = 0L
    @Volatile
    private var cameraCycleMs = 0L
    @Volatile
    private var commandBeatAt = 0L
    @Volatile
    private var commandCycleMs = 0L
    @Volatile
    private var patrolBeatAt = 0L
    @Volatile
    private var patrolCycleMs = 0L
    @Volatile
    private var lastGeofenceCheckAt = 0L
    private var geofenceFailStreak = 0
    private var patrolLocFailStreak = 0
    private var patrolLocBackoffUntilElapsed = 0L
    // Gerbang gerak patroli (keputusan pemilik
    // 2026-11-11): stempel picu sensor gerak signifikan
    // terakhir, stempel pengambilan posisi patroli
    // terakhir, dan kesiapan sensornya.
    @Volatile private var gerakTerakhirElapsed = 0L
    @Volatile private var jepretTerakhirElapsed = 0L
    @Volatile private var ambilPosisiTerakhirElapsed = 0L
    @Volatile private var motionSensorSiap = false
    @Volatile private var gerakListenerTerdaftar = false
    // Listener + sensor disimpan agar bisa dibatalkan di
    // onDestroy (issue #2312): dulu listener hanya variabel
    // lokal sehingga bocor per instans service dan mendaftar
    // ulang dirinya selamanya.
    @Volatile private var gerakListener: android.hardware.TriggerEventListener? = null
    @Volatile private var gerakSensor: android.hardware.Sensor? = null
    private val gerakDaftarLock = Any()
    @Volatile
    private var idleDataCycles = 0
    @Volatile
    private var lowPowerNotified = false
    @Volatile
    private var serviceStartAt = 0L
    @Volatile
    private var serviceStartElapsed = 0L
    private val cameraAttempt = java.util.concurrent.atomic.AtomicInteger(0)
    private val videoAttempt = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var videoWatchdog: Job? = null
    @Volatile
    private var videoWakeLock: android.os.PowerManager.WakeLock? = null
    @Volatile
    private var lastDarkPhotoAlertAt = 0L
    private val shotBusy = AtomicBoolean(false)
    @Volatile
    private var shotWatchdog: Job? = null
    private val shotAttempt = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var appliedFgsTypes = 0
    @Volatile
    private var cachedForegroundNotification: android.app.Notification? = null
    @Volatile
    private var cachedNotificationLocale: String? = null
    @Volatile
    private var cachedNotificationPaused: Boolean? = null
    @Volatile
    private var rejectedFgsTypes = 0
    @Volatile
    private var rejectedFgsAt = 0L
    @Volatile
    private var cameraWakeAt = 0L
    @Volatile
    private var cameraWakeNotifiedAt = 0L
    @Volatile
    private var cameraWakeFails = 0
    @Volatile
    private var coreInitialized = false
    // Penanda instance ini SUDAH pernah berhasil foreground
    // (issue #1314): kegagalan menegakkan ULANG pada instance
    // yang hidup tak boleh membunuhnya — prinsip #945 satu
    // lapis di atas startMonitoring. Penanda WAJIB direset
    // tiap foreground dilepas (issue #1331): instance yang
    // bangkit lagi sesudah stopForeground tidak sedang
    // foreground, jadi klaim lamanya tidak berlaku.
    @Volatile
    private var foregroundEstablished = false
    private val shotSessionLock = Any()
    private var shotDisplay: VirtualDisplay? = null
    private var shotReader: ImageReader? = null
    private var shotProjection: MediaProjection? = null
    private var shotStopCallback: MediaProjection.Callback? = null
    private var shotCallbackProjection: MediaProjection? = null
    private var shotWidth = 0
    private var shotHeight = 0
    @Volatile
    private var shotNoFrameFailAt = 0L
    // Backoff kanal screenshot aksesibilitas (issue
    // #1609): kegagalan beruntun + sampai kapan kanal
    // dilewati menuju fallback proyeksi.
    private var shotA11yFailStreak = 0
    private var shotA11yBackoffUntilElapsed = 0L
    @Volatile
    private var lastShotStaleFrame = false

    private enum class MediaSendOutcome {
        SENT, KEPT, DROPPED
    }
    @Volatile
    private var monitoringJob: Job? = null
    @Volatile
    private var cameraJob: Job? = null
    @Volatile
    private var commandJob: Job? = null
    // Kunci tukar job polling (issue #2145): baca-banding-
    // tulis commandJob wajib atomik agar dua pemanggil
    // bersamaan tak sama-sama start() job LAZY berbeda.
    private val commandJobLock = Any()
    // Kunci starter loop pengumpul (issue #2360): cek
    // isActive lalu assign monitoring/camera/patrolJob
    // wajib atomik seperti commandJobLock #2145 — dua
    // pemanggil bersamaan dulu sama-sama membuat loop
    // dan yang kalah assign tetap menjalankan putaran
    // pertamanya penuh (laporan ganda).
    private val loopStartLock = Any()
    @Volatile
    private var initialSyncJob: Job? = null
    @Volatile
    private var patrolJob: Job? = null
    // Relauncher relaunchAfterJoin yang sedang menunggu join,
    // per loop (issue #1033): dulu anonim sehingga semburan
    // restart bisa melahirkan banyak penunggu untuk join yang
    // sama dan teardownJobs tak bisa membatalkannya.
    @Volatile
    private var cameraRelaunchJob: Job? = null
    @Volatile
    private var cameraRelaunchTarget: Job? = null
    @Volatile
    private var patrolRelaunchJob: Job? = null
    @Volatile
    private var patrolRelaunchTarget: Job? = null
    // Kunci cek-lalu-catat relauncher (issue #1051): dedup
    // #1033 membaca pending() lalu track() tanpa kunci, jadi
    // dua pemanggil beda benang (listener prefs di benang
    // utama, handler perintah di korutin IO) bisa sama-sama
    // lolos dan relauncher pertama yatim tak terlacak —
    // teardownJobs tak bisa membatalkannya.
    private val relaunchLock = Any()
    private val initialSyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val initialSyncGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val initialSyncLock = Any()
    @Volatile
    private var initialSyncRetryAt = 0L
    @Volatile
    private var initialStartSent = false
    @Volatile
    private var initialPartialNotified = false
    @Volatile
    private var cachedBotToken = ""
    @Volatile
    private var cachedChatId = ""
    @Volatile
    private var cachedOwnerId = 0L
    @Volatile
    private var cachedAccessPinActive = false
    @Volatile
    private var cachedCredGeneration = 0L
    private class PendingRestore(
        var stage: Int,
        var blob: String? = null,
        var at: Long = SystemClock.elapsedRealtime(),
        var attempts: Int = 0
    )
    @Volatile
    private var pendingRestore: PendingRestore? = null
    // Chat balasan pengganti selama satu perintah sensitif
    // diproses (issue #1541): diisi chat privat peminta
    // bila berbeda dari chat terkonfigurasi, dibersihkan
    // sesudahnya. Kosong = perilaku biasa.
    @Volatile
    // Semantik jendela yang diterima (issue #1553):
    // bidang ini global selama dispatch satu perintah —
    // kiriman latar yang kebetulan berjalan di jendela
    // itu ikut teralih ke chat PRIBADI pemilik (bukan
    // pihak lain) dan kegagalannya DROPPED alih-alih
    // terantre; mengantrekan kiriman apa pun ke chat
    // terkonfigurasi selama jendela sensitif justru
    // risiko silang yang lebih besar. Jendela dibatasi
    // lamanya dispatch perintah itu sendiri.
    private var replyOverrideChatId = ""
    private val replyOverrideLock = Any()
    private var replyOverrideHolders = 0
    @Volatile
    private var ownerEpoch = 0
    // Klaim terapkan restore harus atomik terhadap batal/
    // logout (issue #1078): cek-lalu-terapkan telanjang
    // menyisakan jendela milidetik di ujung masa batal.
    private val restoreLock = Any()
    @Volatile
    private var restoreApplying = false
    // Penanda batal restore (issue #2141): dinaikkan oleh
    // jalur /restore batal di bawah restoreLock. Validasi
    // jaringan fase-1 lama, jadi nomor urut yang berubah
    // selama validasi berarti pemilik sudah membatalkan —
    // sesi konfirmasi tak boleh dipasang lagi.
    private var restoreCancelSeq = 0L
    private val offsetPersistLock = Any()
    private val heldPhotosLock = Any()
    private val heldEntriesCacheLock = Any()
    private var credsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile
    private var credsCheckAt = 0L
    @Volatile
    private var netSnapshot: Pair<Long, Boolean> = 0L to false
    private val netLock = Any()
    @Volatile
    private var cachedCameraInterval = -1
    @Volatile
    private var cachedMonitoringPaused = false
    @Volatile
    private var safeModeNow = false
    @Volatile
    private var cachedPhotoPausedUntil = 0L
    @Volatile
    private var cachedSyncInterval = -1
    @Volatile
    private var cachedPatrolEnabled = false
    @Volatile
    private var cachedPatrolInterval = 30
    @Volatile
    private var cachedVehicleEnabled = true
    @Volatile
    private var cachedDataSaver = false
    @Volatile
    private var dataSaverCheckedAtElapsed = 0L
    @Volatile
    private var dataSaverDeferResult = false
    private val dataSaverNoticeLock = Any()
    private var vehiclePrevFix: Triple<Double, Double, Long>? = null
    private var vehicleFastSamples = 0
    private var vehicleLastSampleFixTime = 0L
    @Volatile
    private var cachedSetupTap: android.app.PendingIntent? = null
    private val handledUpdateIds = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())
    private val handledCallbackIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private fun <T> markSeen(set: MutableSet<T>, id: T, protect: (T) -> Boolean = { false }): Boolean {
        return synchronized(set) {
            val seen = !set.add(id)
            // Eviksi melewati entri yang masih tertunda konfirmasi
            // (issue #734): membuang id pending membuat poll berikutnya
            // menganggapnya baru dan men-dispatch ulang perintah yang
            // sama. Bila semua sisa terlindungi, set boleh melewati cap
            // sementara (terbatas oleh jumlah pending nyata).
            while (set.size > 500) {
                try {
                    val it = set.iterator()
                    var removed = false
                    while (it.hasNext()) {
                        val el = it.next()
                        if (!protect(el)) {
                            it.remove()
                            removed = true
                            break
                        }
                    }
                    if (!removed) break
                } catch (_: Exception) {
                    break
                }
            }
            seen
        }
    }

    private fun forgetSeen(updateId: Long) {
        synchronized(handledUpdateIds) { handledUpdateIds.remove(updateId) }
    }

    companion object {
        const val ACTION_START_MONITORING = "START_MONITORING"
        const val ACTION_LIVENESS_TEST = "LIVENESS_SELF_TEST"
        const val ACTION_REFRESH_FGS = "REFRESH_FGS"
        const val ACTION_TOGGLE_PAUSE = "TOGGLE_PAUSE"
        const val ACTION_ADMIN_ALERT = "ADMIN_ALERT_ATTEMPT"
        const val ACTION_UNLOCK_FAILED = "UNLOCK_FAILED"
        const val EXTRA_UNLOCK_ATTEMPTS = "unlock_attempts"
        const val ACTION_SMS_RECEIVED = "SMS_RECEIVED"
        const val EXTRA_SMS_FLASH = "sms_flash_pairs"
        const val ACTION_CALL_STATE = "CALL_STATE_IDLE"
        const val ACTION_AFTER_SHOT_GRANT = "AFTER_SHOT_GRANT"
        private const val SELF_TEST_ALARM_DELAY_MS = 45_000L
        private val SMS_NUMBER_REGEX = Regex("^\\+?[0-9]{7,15}$")
        private val CMD_SPLIT_REGEX = "\\s+".toRegex()
        // Pemisah non-ASCII dari klien lain (issue #845): NBSP dan
        // spasi Unicode lain, titik dua lebar penuh, koma Arab —
        // dinormalkan ke ASCII agar belah kepala intake konsisten
        // dengan tokenize yang membuang semua non-alfanumerik.
        private val UNICODE_SEP_REGEX = Regex("[\u00A0\u1680\u2000-\u200A\u202F\u205F\u3000\uFF1A\u060C]")
        // Karakter lebar-nol dan soft hyphen (issue #881): tak
        // terlihat dan bukan pemisah, jadi lolos normalisasi #845
        // dan memecah kata di tengah: "jan<ZWSP>gan" tak lagi sama
        // dengan "jangan" sehingga veto bisa diakali salin-tempel.
        // Dibuang utuh, bukan diganti spasi (ia di dalam kata).
        private val ZERO_WIDTH_REGEX = Regex("[\u200B\u200C\u200D\uFEFF\u00AD]")
        private val WATCH_SPLIT_REGEX = "[,;\\s]+".toRegex()
        private val PROMO_KEYWORDS = arrayOf("promo", "diskon", "discount", "cashback", "bonus", "hadiah", "undian", "pinjaman", "kredit", "cicilan", "belanja", "sale", "gratis", "klaim", "voucher", "kupon", "poin", "tukar")
        private val CONNECT_HELPER_REGEX = Regex("(?i)connectHelper:\\d+:\\s*")
        private const val RESTORE_TTL_MS = 10 * 60_000L
        private const val RESTORE_CANCEL_WINDOW_MS = 60_000L
        private const val RESTORE_STAGE_DOC = 1
        private const val RESTORE_STAGE_PIN = 2
        private const val RESTORE_STAGE_CONFIRM = 3
        private val AUDIT_COMMANDS = setOf("/restore", "/stop", "/sms", "/lock", "/lost", "/recover", "/restart", "/clearqueue", "/logout")
        private val MUTATING_COMMANDS = CommandSuggest.MUTATING_COMMANDS
        private val DEFAULT_APP_WATCH_PACKAGES = listOf(
            "com.whatsapp",
            "org.telegram.messenger",
            "com.instagram.android",
            "com.facebook.katana",
            "com.facebook.orca",
            "com.zhiliaoapp.musically",
            "com.snapchat.android",
            "com.twitter.android",
            "com.discord",
            "jp.naver.line.android",
            "com.viber.voip",
            "org.thoughtcrime.securesms",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms"
        )
        private val CONTROL_COMMANDS = setOf("/stop", "/pause", "/resume", "/restart", "/logout", "/clearqueue", "/lock", "/checkdead", "/recover")
        // /sms, /smsconfirm, /watchnumber, /home, /school,
        // /watch, /restore, /appwatch, /appalert, /curfew
        // ikut sensitif (issue #2357): balasannya memuat isi
        // SMS/nomor pantau/koordinat geofence/kata pantau/
        // progres restore/daftar aplikasi pantau/jam malam —
        // dulu tak ikut pengalih chat privat #1541 sehingga
        // bocor ke chat terkonfigurasi (grup). Semuanya sudah
        // MUTATING, jadi gerbang umur/owner tak berubah.
        private val SENSITIVE_COMMANDS = setOf("/screenshot", "/photo", "/record", "/recordvideo", "/location", "/lastcalls", "/lastsms", "/lastnotify", "/contacts", "/history", "/track", "/apps", "/log", "/version", "/status", "/battery", "/uptime", "/storage", "/perms", "/brief", "/alive", "/checkdead", "/screentime", "/digest", "/weekly", "/alertness", "/audit", "/sms", "/smsconfirm", "/watchnumber", "/home", "/school", "/watch", "/restore", "/appwatch", "/appalert", "/curfew")
        // Perintah laporan BACA-SAJA murni (issue #1921):
        // handlernya hanya membaca keadaan lalu membalas,
        // tanpa mengubah keadaan, tanpa aksi perangkat, dan
        // tanpa tangkapan media. Mereka berjalan di queryLock
        // agar yang berat tak menahan jalur perintah lain.
        // Perintah tangkapan (/photo, /screenshot, /location
        // dsb.) SENGAJA tidak di sini: mereka memakai sumber
        // daya perangkat bersama dan tetap di commandLock.
        private val QUERY_COMMANDS = setOf("/status", "/battery", "/uptime", "/storage", "/perms", "/version", "/brief", "/weekly", "/screentime", "/alertness", "/history", "/apps", "/track", "/alive", "/audit", "/lastnotify", "/lastcalls", "/lastsms", "/contacts", "/help")
        private val ALIAS_COMMANDS = mapOf("dimana" to "/location", "lokasi" to "/location", "posisi" to "/location", "foto" to "/photo", "photo" to "/photo", "ding" to "/ring", "bunyi" to "/ring", "kunci" to "/lock", "baterai" to "/battery", "batre" to "/battery", "bantu" to "/help", "tolong" to "/help", "menu" to "/help", "lanjut" to "/resume", "versi" to "/version", "sms" to "/sms", "darurat" to "/emergency", "minggu" to "/weekly", "laporan" to "/weekly", "pulang" to "/curfew", "jejak" to "/track", "waspada" to "/alertness", "hilang" to "/lost", "jemput" to "/pickup", "cekmati" to "/checkdead", "ujimati" to "/checkdead", "sembuh" to "/recover", "pulih" to "/recover", "layar" to "/screentime", "screentime" to "/screentime", "kendara" to "/driving", "berkendara" to "/driving", "kendaraan" to "/driving", "datasaver" to "/datasaver", "hematkuota" to "/datasaver", "kuota" to "/datasaver", "restore" to "/restore", "screenshot" to "/screenshot", "status" to "/status")
        // Frasa perintah dua kata (issue #777): bentuk berjarak dari
        // perintah yang sama — sebelumnya hanya kata pertama yang
        // dipetakan sehingga bentuk ini gugur diam-diam.
        private val ALIAS_PHRASES = mapOf("jam pulang" to "/curfew", "pulang jam" to "/curfew", "hemat kuota" to "/datasaver", "cek mati" to "/checkdead")
        private const val COMMAND_MAX_AGE_SEC = 900L
        private const val ADOPTION_WAIT_DEADLINE_MS = COMMAND_MAX_AGE_SEC * 1000L
        private const val COMMAND_SILENT_AGE_SEC = 3600L
        private const val PAIR_NOTICE_COOLDOWN_MS = 600_000L
        private const val LOGIN_MAX_FAILS = 5
        private const val LOGIN_LOCK_MS = 15 * 60_000L
        private const val RESTORE_CODE_MAX_FAILS = 5
        private const val RESTORE_CODE_LOCK_MS = 15 * 60_000L
        private const val LOGIN_GLOBAL_MAX_FAILS = 50
        private const val LOGIN_GLOBAL_LOCK_MS = 10 * 60_000L
        // Anggaran pairing persisten (issue #2246): 10 tebakan
        // gagal lalu kunci 1 jam — seperti anggaran /login,
        // tetapi untuk kode pairing /start.
        private const val PAIR_GLOBAL_MAX_FAILS = 10
        private const val PAIR_LOCK_MS = 60 * 60_000L
        private const val LOGIN_ATTEMPT_THROTTLE_MS = 1_500L
        private const val MUTATING_MAX_AGE_SEC = 300L
        private const val NUMBER_INPUT_TTL_MS = 300_000L
        private const val PENDING_PROMPT_REPORT_MAX_AGE_MS = 30L * 60L * 1000L
        private val NO_MARKUP = com.redeye.parentalmonitor.network.InlineKeyboardMarkup(emptyList())
        private const val PING_RATE_WINDOW_MS = 120_000L
        private const val PING_RESTART_COOLDOWN_MS = 300_000L
        private const val VIDEO_BYTES_PER_SEC = 300_000L
        private const val MAX_VIDEO_BYTES = 48L * 1024L * 1024L
        private const val MAX_VIDEO_SECONDS = MAX_VIDEO_BYTES / VIDEO_BYTES_PER_SEC
        private const val CAMERA_WAKE_FRESH_MS = 10 * 60_000L
        private const val CAMERA_WAKE_NOTIFY_GAP_MS = 6 * 60 * 60_000L
        private const val NOTIFICATION_ID = 1
        private const val MAX_AUDIO_KEPT = 5
        private const val MAX_VIDEO_KEPT = 3
        private const val MAX_PHOTO_KEPT = 10
        private const val MAX_MEDIA_ATTEMPTS = 20
        private const val DATA_QUEUE_SOFT_LIMIT = 90
        private const val MEDIA_UPLOAD_GRACE_MS = 600_000L
        private const val MEDIA_FLUSH_DEADLINE_MS = 600_000L
        private const val MEDIA_FLUSH_MIN_START_MS = 15_000L
        private const val AUDIO_UPLOAD_TIMEOUT_MS = 300_000L
        private const val VIDEO_UPLOAD_TIMEOUT_MS = 600_000L
        private const val PHOTO_PAUSE_NONE = 0
        private const val PHOTO_PAUSE_ADMIN = 1
        private const val PHOTO_PAUSE_UNKNOWN = 2
        private const val LOW_BATTERY_LEVEL = 15
        private const val CRITICAL_BATTERY_LEVEL = 5
        private const val DATA_SAVER_CHECK_WINDOW_MS = 15_000L
        private const val VEHICLE_MIN_SPEED_MPS = 8.3f
        private const val VEHICLE_MAX_SPEED_MPS = 55f
        private const val VEHICLE_COOLDOWN_MS = 20 * 60_000L
        private const val FENCE_ALERT_COOLDOWN_MS = 20 * 60_000L
        private const val LOCATION_GOOD_ACCURACY_M = 50f
        private const val LOCATION_COARSE_SETTLE_M = 300f
        private const val LOCATION_LASTKNOWN_FRESH_MS = 120_000L
        private const val LOCATION_LASTKNOWN_MAX_MS = 24 * 60 * 60_000L
        private const val LOCATION_STALE_MS = 5 * 60_000L
        private const val SILENT_LINK_MS = 90 * 60_000L
        private const val SILENT_HEAL_SPACING_MS = 45 * 60_000L
        private const val SILENT_MAX_STAGE = 3
        private val storageWarnAt = java.util.concurrent.atomic.AtomicLong(0L)
        private val smsReqSeq = java.util.concurrent.atomic.AtomicInteger(java.util.concurrent.ThreadLocalRandom.current().nextInt())
        private val authReminderAt = java.util.concurrent.atomic.AtomicLong(0L)
        private val storageLossReminderAt = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile
        private var commandsRegFailAt = 0L
        private const val AUTH_NOTIF_ID = 5
        private const val STORAGE_LOSS_NOTIF_ID = 6
        @Volatile
        var isRunning = false
        // Klaim start bersama tiga rantai penghidup (issue
        // #1683): BootReceiver, BootRestartWorker, dan
        // Liveness dulu sama-sama memeriksa isRunning lalu
        // start tanpa klaim atomik — ketiganya bisa membaca
        // false bersamaan dan sama-sama mengirim start
        // (loop restart mubazir sesaat). Kini hanya satu
        // yang memegang klaim dalam jendela 15 detik;
        // jendela sengaja pendek dan klaim kedaluwarsa
        // sendiri, jadi penghidupan sesudah kematian
        // sungguhan tak pernah terhalang lama.
        @Volatile
        private var startClaimElapsed = 0L
        private val startClaimLock = Any()

        fun tryClaimServiceStart(): Boolean {
            if (isRunning) return false
            val now = android.os.SystemClock.elapsedRealtime()
            synchronized(startClaimLock) {
                if (isRunning) return false
                if (now - startClaimElapsed < 15_000L) return false
                startClaimElapsed = now
                return true
            }
        }
        // LRU 300 berkunci (issue #1597): dulu ConcurrentHashMap
        // yang DIKOSONGKAN TOTAL begitu melewati 300 entri —
        // sesudahnya ratusan resolusi PackageManager berulang
        // untuk label yang sama. Kini entri terlama-terpakai
        // terbuang satu-satu seperti cache label saudaranya
        // di A11yMonitor/NotificationForwarder.
        private val appLabelCache: MutableMap<String, Pair<Boolean, String>> = java.util.Collections.synchronizedMap(object : java.util.LinkedHashMap<String, Pair<Boolean, String>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Boolean, String>>?): Boolean = size > 300
        })
        @Volatile
        private var appsCacheAt = 0L
        @Volatile
        private var appsCache: List<String> = emptyList()
        private val appsCacheGen = java.util.concurrent.atomic.AtomicLong(0L)
        private val appsCacheLock = Any()
        private var appsCacheWriteSeq = 0L
        // Cache daftar SEMUA aplikasi untuk /apps
        // (issue #1648): disiplin yang sama dengan
        // appsCache di atas, daftar terpisah karena
        // isinya berbeda (semua aplikasi + penanda
        // nonaktif, bukan hanya yang bisa diluncurkan).
        @Volatile
        private var allAppsCache: List<String> = emptyList()
        @Volatile
        private var allAppsCacheAt = 0L
        private var allAppsCacheWriteSeq = 0L
        // Kunci pindai tunggal daftar aplikasi (issue
        // #2161): pindai penuh diserialkan dan cache dinilai
        // ulang di dalamnya, jadi pemanggil bersamaan kedua
        // memakai hasil segar pemanggil pertama, bukan
        // membayar pindai penuhnya sendiri.
        private val appsScanLock = Any()
        // Cache pasangan (label, paket) pindai launcher
        // untuk resolusi nama aplikasi (issue #1930):
        // disiplin yang sama dengan dua cache di atas —
        // daftar terpisah karena bentuknya pasangan,
        // bukan string jadi.
        @Volatile
        private var launchablePairsCache: List<Pair<String, String>> = emptyList()
        @Volatile
        private var launchablePairsCacheAt = 0L
        private var launchablePairsWriteSeq = 0L

        fun invalidateAppLabel(pkg: String) {
            synchronized(appsCacheLock) {
                appsCacheGen.incrementAndGet()
                try {
                    appsCache = emptyList()
                    appsCacheAt = 0L
                    allAppsCache = emptyList()
                    allAppsCacheAt = 0L
                    launchablePairsCache = emptyList()
                    launchablePairsCacheAt = 0L
                } catch (_: Exception) {
                }
            }
            try {
                appLabelCache.remove(pkg)
            } catch (_: Exception) {
            }
        }

    }

    override fun onCreate() {
        super.onCreate()
        // Tepati batas startForeground LEBIH DULU (issue
        // #1623): inisialisasi prefs terenkripsi sesudah
        // ini bisa menunggu monitor companion yang sedang
        // dipakai pemanasan Application (keystore lambat
        // di perangkat kelas bawah) — bila itu melewati
        // batas ±5 detik startForegroundService, proses
        // celaka sebelum sempat foreground. Notifikasi
        // foreground statis dan tangga tipenya menurun
        // aman ke tipe dasar bila izin/konsen belum
        // terbaca, jadi percobaan awal ini aman; jalur
        // startForegroundImmediate penuh di bawah tetap
        // menilai ulang sesudah init.
        tryForegroundEarly()
        try {
            preferencesManager = PreferencesManager.getInstance(this)
            // Epoch restore dimuat dari simpanan persisten
            // (issue #1547) sebelum pemeriksa restore
            // tertahan menilai catatannya.
            ownerEpoch = try { preferencesManager.restoreEpochPersisted.toInt() } catch (_: Exception) { 0 }
        } catch (_: Exception) {
            // Coba bentuk foreground dulu (issue #1555):
            // instance ini bisa saja dibuat lewat
            // startForegroundService — stopSelf tanpa
            // startForeground sama sekali berisiko
            // RemoteServiceException di perangkat nyata.
            // Gagal pun tak lebih buruk dari sebelumnya:
            // jaring di bawah tetap dijadwalkan.
            try { startForegroundImmediate() } catch (_: Exception) { }
            try {
                Liveness.schedule(this)
            } catch (_: Exception) {
            }
            try {
                MessageScheduler.scheduleBootRestart(this)
            } catch (_: Exception) {
            }
            try {
                stopSelf()
            } catch (_: Exception) {
            }
            return
        }
        // Rekaman terputus oleh kematian proses (issue
        // #1461): penanda dari proses sebelumnya berarti
        // sebuah /record mati di tengah — berkas .tmp-nya
        // memang tak bisa diselamatkan (belum final), tetapi
        // kehilangannya kini BERKABAR, tidak senyap.
        try {
            val penanda = java.io.File(
                com.redeye.parentalmonitor.utils.MediaDirs.queueDir(this), "rekam_aktif.txt"
            )
            if (penanda.exists()) {
                // Penanda dihapus HANYA sesudah kabar berhasil
                // terantre (issue #2154): menghapusnya dulu
                // membuat kegagalan antre menghilangkan
                // satu-satunya bukti kejadian ini permanen.
                serviceScope.launch {
                    try {
                        val terkabar = com.redeye.parentalmonitor.data.MessageQueue.getInstance(this@MonitoringService).addMessage("⚠️ Rekaman sebelumnya terputus di tengah jalan (aplikasi/proses mati) — berkasnya belum final dan tidak bisa diselamatkan.")
                        if (terkabar) {
                            penanda.delete()
                            MessageScheduler.scheduleMessageSend(this@MonitoringService)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            try { preferencesManager.bersihkanWarisanIzinLayar() } catch (_: Exception) { }
            // Pemeriksa restore tertahan (issue #1534):
            // restore terkonfirmasi yang tenggatnya lewat
            // selama proses mati diterapkan sekarang;
            // pemilik sudah dijanjikan 'dipakai dalam 60
            // detik' dan validasi + tes kirim sudah lolos
            // sebelum jendela. Epoch berubah = gugur +
            // berkabar lewat audit & status.
            serviceScope.launch {
                try {
                    val jsonTersimpan = preferencesManager.restoreConfirmedJson
                    val tenggat = preferencesManager.restoreConfirmedDeadline
                    if (jsonTersimpan.isNotEmpty() && pendingRestore == null) {
                        val obj = org.json.JSONObject(jsonTersimpan)
                        val epochTersimpan = obj.optInt("epoch", -1)
                        // Catatan TIDAK dikonsumsi di sini
                        // (issue #1552): kematian kedua selama
                        // sisa jendela harus bisa dilanjutkan
                        // proses berikutnya. Konsumsi berpindah
                        // ke titik terapkan / gugur di bawah;
                        // pembatalan membersihkannya sendiri.
                        if (epochTersimpan == ownerEpoch) {
                            // Wakili sesi di memori selama sisa
                            // jendela agar /restore batal tetap
                            // melihatnya dan bisa menghentikan.
                            val penanda = PendingRestore(RESTORE_STAGE_CONFIRM)
                            // Klaim atomik (issue #1743):
                            // pemasangan penanda + uji catatan
                            // masih ada dalam SATU ruas
                            // restoreLock yang sama dengan ruas
                            // pembatal (#1078). Pembatal kini
                            // selalu menang atau kalah secara
                            // utuh: ia melihat penanda (dijawab
                            // dibatalkan, uji identitas di bawah
                            // menggugurkan klaim ini) atau ia
                            // mendahului klaim (catatannya sudah
                            // kosong di dalam ruas ini, klaim
                            // gugur) — tak ada lagi celah
                            // "dijawab tidak ada sesi" tetapi
                            // restore tetap diterapkan.
                            val terklaim = synchronized(restoreLock) {
                                if (pendingRestore == null &&
                                    preferencesManager.restoreConfirmedJson.isNotEmpty()
                                ) {
                                    pendingRestore = penanda
                                    true
                                } else {
                                    false
                                }
                            }
                            if (!terklaim) return@launch
                            // Plafon sisa jendela (issue #2314):
                            // tenggat jam dinding yang jamnya
                            // dimundurkan sesudah catatan disimpan
                            // membuat sisa berjam-jam/berhari-hari
                            // dan restore tak pernah diterapkan —
                            // jendela batal memang hanya 60 detik.
                            val sisa = (tenggat - System.currentTimeMillis())
                                .coerceAtMost(RESTORE_CANCEL_WINDOW_MS)
                            if (sisa > 0L) delay(sisa)
                            val dataPulih = com.redeye.parentalmonitor.utils.SettingsBackup.BackupData(
                                obj.getString("token"), obj.getString("chat"),
                                obj.optInt("interval", 15), obj.optInt("camera", 15),
                                obj.optLong("owner", 0L), obj.optString("accessPin", ""),
                                obj.optBoolean("legacy", false),
                                obj.optBoolean("baru", false),
                                obj.optBoolean("pinGugur", false)
                            )
                            // Klaim terapkan atomik (issue #2112,
                            // doktrin #1078 yang sama dengan klaim
                            // dalam-memori): uji identitas,
                            // penolkan penanda, dan pemasangan
                            // restoreApplying dalam SATU ruas
                            // restoreLock. Batal yang kalah lomba
                            // kini selalu membaca applying=true
                            // dan menjawab jujur bahwa restore
                            // sedang diterapkan, bukan dibatalkan
                            // atau tidak ada sesi.
                            val terklaimTerapkan = synchronized(restoreLock) {
                                if (pendingRestore !== penanda) {
                                    false
                                } else {
                                    pendingRestore = null
                                    restoreApplying = true
                                    true
                                }
                            }
                            if (!terklaimTerapkan) return@launch
                            try {
                                preferencesManager.restoreConfirmedJson = ""
                                preferencesManager.restoreConfirmedDeadline = 0L
                            } catch (_: Exception) {
                            }
                            try {
                                applyRestoredSettings(dataPulih, epochTersimpan)
                            } finally {
                                synchronized(restoreLock) { restoreApplying = false }
                            }
                        } else {
                            try {
                                preferencesManager.restoreConfirmedJson = ""
                                preferencesManager.restoreConfirmedDeadline = 0L
                            } catch (_: Exception) {
                            }
                            audit("restore tertahan gugur (epoch berubah)", "private")
                        }
                    }
                } catch (_: Exception) {
                    // Catatan korup (issue #2151): parse yang
                    // gagal dulu ditelan senyap sehingga catatan
                    // yang sama gagal ulang di setiap start
                    // seumur data aplikasi. Bersihkan + audit
                    // agar kegagalannya terlihat dan tak berulang.
                    try {
                        if (preferencesManager.restoreConfirmedJson.isNotEmpty()) {
                            preferencesManager.restoreConfirmedJson = ""
                            preferencesManager.restoreConfirmedDeadline = 0L
                            audit("restore tertahan korup dibersihkan", "private")
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            // Penanda video (issue #1509): padanan penanda
            // audio di atas untuk rekam video CameraService.
            val penandaVideo = java.io.File(
                com.redeye.parentalmonitor.utils.MediaDirs.queueDir(this), "rekam_video_aktif.txt"
            )
            if (penandaVideo.exists()) {
                // Pola #2154: hapus penanda sesudah kabar terantre.
                serviceScope.launch {
                    try {
                        val terkabar = com.redeye.parentalmonitor.data.MessageQueue.getInstance(this@MonitoringService).addMessage("⚠️ Rekaman VIDEO sebelumnya terputus di tengah jalan (aplikasi/proses mati) — berkasnya belum final dan tidak bisa diselamatkan.")
                        if (terkabar) {
                            penandaVideo.delete()
                            MessageScheduler.scheduleMessageSend(this@MonitoringService)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            // Penanda foto (issue #1681): padanan penanda
            // video di atas untuk pemotretan CameraService —
            // /photo yang prosesnya mati di tengah jepret
            // kini berkabar, tidak hilang senyap.
            val penandaFoto = java.io.File(
                com.redeye.parentalmonitor.utils.MediaDirs.queueDir(this), "foto_aktif.txt"
            )
            if (penandaFoto.exists()) {
                // Pola #2154: hapus penanda sesudah kabar terantre.
                serviceScope.launch {
                    try {
                        val terkabar = com.redeye.parentalmonitor.data.MessageQueue.getInstance(this@MonitoringService).addMessage("⚠️ Pemotretan foto sebelumnya terputus di tengah jalan (aplikasi/proses mati) — foto tidak tersimpan.")
                        if (terkabar) {
                            penandaFoto.delete()
                            MessageScheduler.scheduleMessageSend(this@MonitoringService)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (!startForegroundImmediate()) {
            // Instance tanpa inisialisasi inti tak bisa pulih
            // lewat intent baru (onStartCommand menolaknya);
            // jadwalkan jaring yang sama seperti jalur gagal
            // PreferencesManager di atas lalu hancurkan diri
            // agar start berikutnya membangun instance segar
            // (issue #1273).
            try {
                Liveness.schedule(this)
            } catch (_: Exception) {
            }
            try {
                MessageScheduler.scheduleBootRestart(this)
            } catch (_: Exception) {
            }
            try {
                stopSelf()
            } catch (_: Exception) {
            }
            return
        }
        invalidateKnownContactCache()
        ensureDynamicRegistrations()
        com.redeye.parentalmonitor.utils.Background.runCritical {
            try {
                if (PreferencesManager.refreshInstance(this)) {
                    refreshCreds()
                    refreshLoopConfig()
                }
            } catch (e: Exception) {
                // Tanpa throwable mentah (issue #2155):
                // stack trace jalur kredensial bisa memuat
                // nilai sensitif; pola mayoritas berkas ini
                // mencatat pesan yang sudah diredaksi saja.
                android.util.Log.e("MonitoringService", "refreshInstance failed during onCreate: ${redactToken(e.message)}")
            }
        }
        credsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            try {
            if (key == PreferencesManager.KEY_BOT_TOKEN || key == PreferencesManager.KEY_CHAT_ID) {
                refreshCreds()
                if (key == PreferencesManager.KEY_BOT_TOKEN) {
                    try {
                        synchronized(handledUpdateIds) { handledUpdateIds.clear() }
                    } catch (_: Exception) {
                    }
                    try {
                        synchronized(handledCallbackIds) { handledCallbackIds.clear() }
                    } catch (_: Exception) {
                    }
                    // Username bot milik token LAMA tak boleh
                    // menempel pada token baru (issue #875): kosongkan
                    // agar blok pelajar di polling mengisinya ulang
                    // dari getMe token yang kini tersimpan.
                    try {
                        preferencesManager.botUsername = ""
                    } catch (_: Exception) {
                    }
                }
                serviceScope.launch { registerBotCommands() }
            }
            if (key == PreferencesManager.KEY_ACCESS_PIN) serviceScope.launch {
                refreshCreds()
                registerBotCommands(force = true)
            }
            if (key == PreferencesManager.KEY_OWNER_ID) serviceScope.launch { registerBotCommands() }
            if (key == PreferencesManager.KEY_CAMERA_INTERVAL || key == PreferencesManager.KEY_MONITORING_PAUSED || key == PreferencesManager.KEY_PHOTO_PAUSED_UNTIL || key == PreferencesManager.KEY_SYNC_INTERVAL || key == PreferencesManager.KEY_PATROL_ENABLED || key == PreferencesManager.KEY_PATROL_INTERVAL) refreshLoopConfig()
            if (key == PreferencesManager.KEY_CAMERA_INTERVAL || key == PreferencesManager.KEY_MONITORING_PAUSED || key == PreferencesManager.KEY_PHOTO_PAUSED_UNTIL) restartCameraLoop()
            if (key == PreferencesManager.KEY_PATROL_ENABLED || key == PreferencesManager.KEY_PATROL_INTERVAL || key == PreferencesManager.KEY_MONITORING_PAUSED) restartPatrolLoop()
            } catch (_: Exception) {
            }
        }
        try { credsListener?.let { preferencesManager.registerChangeListener(it) } } catch (_: Exception) { }
        try {
            smsRepository = SmsRepository(this)
            callLogRepository = CallLogRepository(this)
            messageQueue = MessageQueue.getInstance(this)
            cameraService = CameraService(this)
        } catch (_: Exception) {
            try {
                MessageScheduler.scheduleBootRestart(this)
            } catch (_: Exception) {
            }
            try {
                stopSelf()
            } catch (_: Exception) {
            }
            return
        }
        try {
            val pending = preferencesManager.pendingMsgDrops
            if (pending > 0) {
                msgDropCount.addAndGet(pending)
                scheduleMsgDropFlush()
            }
            val pendingAntre = preferencesManager.pendingQueueDrops
            if (pendingAntre > 0) {
                queueDropCount.addAndGet(pendingAntre)
                scheduleMsgDropFlush()
            }
        } catch (_: Exception) {
        }
        restoreRingVolumeIfStuck()
        reportLostPendingPrompt()
        try { A11yMonitor.attach(this) } catch (_: Exception) { }
        coreInitialized = true
    }


    // Registrasi dinamis dijaga fungsi ini (issue #1278):
    // kegagalan transien satu kali di onCreate tak lagi
    // mematikan receiver paket / observer kontak seumur
    // instance — startMonitoring memanggilnya lagi dan
    // hanya yang belum terdaftar (field masih null) yang
    // dicoba ulang.
    private fun ensureDynamicRegistrations() {
        // Receiver perubahan paket didaftarkan dinamis di
        // API 26+ (issue #1187): sejak Android 8, broadcast
        // implisit PACKAGE_ADDED/REMOVED tidak lagi dikirim
        // ke receiver manifest (kedua aksi itu tidak masuk
        // daftar pengecualian resmi), sehingga entri manifest
        // saja mati total di perangkat modern — notifikasi
        // pasang/copot, forgetA11yApp (#854), dan invalidasi
        // cache tak pernah jalan. Pendaftaran dinamis kini
        // tanpa gerbang versi (minSdk 29); batas >= 26 dulu
        // hanya menghindari kiriman ganda di perangkat lama.
        if (packageReceiver == null) {
            try {
                val receiver = com.redeye.parentalmonitor.receiver.PackageChangeReceiver()
                val filter = android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
                    addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
                    addDataScheme("package")
                }
                androidx.core.content.ContextCompat.registerReceiver(
                    this, receiver, filter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                packageReceiver = receiver
            } catch (_: Exception) {
            }
        }
        try {
            if (contactObserver == null) {
                val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        invalidateKnownContactCache()
                    }
                }
                contentResolver.registerContentObserver(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI, true, observer)
                contactObserver = observer
            }
        } catch (_: Exception) {
        }
    }
    private fun restoreRingVolumeIfStuck() {
        if (ringBusy.get()) return
        restoreRingVolumeShared()
    }

    private fun restoreRingVolumeShared() {
        try {
            RingVolume.restoreStuck(this, preferencesManager)
        } catch (_: Exception) {
        }
    }

    private fun startInitialSync(force: Boolean) {
        // Audit 2307: jangan kumpulkan data awal pra-login —
        // layanan yang hidup-ulang sesudah /logout hanya
        // menjalankan poll perintah; sinkron awal baru jalan
        // sesudah owner /login (dipicu startCollectionLoopsIfNeeded).
        if (awaitingOwnerLogin()) return
        try {
            synchronized(initialSyncLock) {
                if (!force) {
                    val alreadyRunning = initialSyncRunning.get() && initialSyncJob?.isActive == true
                    if (alreadyRunning) return
                }
                try {
                    initialSyncJob?.cancel()
                } catch (_: Exception) {
                }
                initialSyncRunning.set(false)
                if (preferencesManager.initialSyncDone) return
                if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
                if (!initialSyncRunning.compareAndSet(false, true)) return
                val syncGen = initialSyncGen.incrementAndGet()
                initialSyncJob = serviceScope.launch {
                    var locked = false
                    try {
                        // Sinkron awal berbagi kunci data dengan cek
                        // rutin (issue #888): penjaga lama hanya satu
                        // arah — cek rutin menolak saat sinkron awal
                        // berjalan, tetapi sinkron awal tak menunggu
                        // cek yang sudah terlanjur berjalan, jadi
                        // keduanya bisa membaca kursor yang sama dan
                        // riwayat terkirim dua kali. Tunggu kunci
                        // dengan tetap tanggap pada pembatalan dan
                        // generasi yang lebih baru.
                        // Tenggat total tunggu kunci (issue
                        // #2153): pemegang kunci yang menggantung
                        // tak boleh menahan sinkron awal (dan
                        // gerbang coba-ulangnya) selamanya —
                        // sesudah 120 detik percobaan ini gugur
                        // dan penjaga berkala menjadwalkan ulang.
                        val tungguMulai = android.os.SystemClock.elapsedRealtime()
                        while (!locked) {
                            if (initialSyncGen.get() != syncGen) return@launch
                            locked = dataCheckLock.tryAcquire()
                            if (!locked) {
                                if (android.os.SystemClock.elapsedRealtime() - tungguMulai > 120_000L) return@launch
                                delay(200)
                            }
                        }
                        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Starting initial data collection...")
                        sendInitialData()
                        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Initial data collection completed")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Pembatalan tak boleh ditelan (issue
                        // #997): delay/sendInitialData yang dibatalkan
                        // harus menghentikan job ini sungguhan.
                        throw e
                    } catch (_: Exception) {
                    } finally {
                        if (locked) dataCheckLock.release()
                        if (initialSyncGen.get() == syncGen) initialSyncRunning.set(false)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun buildForegroundNotification(): android.app.Notification {
        // Isi notifikasi statis (judul/teks/ikon tetap, tap
        // intent sudah ter-cache): bangun sekali per locale
        // (issue #1094) — dulu dibangun ulang untuk SETIAP
        // intent onStartCommand termasuk REFRESH_FGS per
        // onResume kalkulator, padahal hasilnya identik.
        val localeTag = try { java.util.Locale.getDefault().toLanguageTag() } catch (_: Exception) { "" }
        // Tombol aksi mengikuti keadaan jeda (keputusan
        // pemilik 2026-11-12, kemudahan pakai), jadi kunci
        // cache kini locale + keadaan jeda.
        val pausedNow = try { preferencesManager.monitoringPaused } catch (_: Exception) { false }
        cachedForegroundNotification?.let { if (cachedNotificationLocale == localeTag && cachedNotificationPaused == pausedNow) return it }
        val builder = NotificationCompat.Builder(this, ParentalMonitorApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setSound(null)
            .setVibrate(null)
            .setSilent(true)
            .setShowWhen(false)
        try {
            builder.setContentIntent(setupTapIntent())
        } catch (_: Exception) {
        }
        try {
            builder.addAction(
                if (pausedNow) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                getString(if (pausedNow) R.string.notif_action_resume else R.string.notif_action_pause),
                pauseToggleIntent()
            )
        } catch (_: Exception) {
        }
        val built = builder.build()
        cachedForegroundNotification = built
        cachedNotificationLocale = localeTag
        cachedNotificationPaused = pausedNow
        return built
    }

    private fun pauseToggleIntent(): android.app.PendingIntent {
        val intent = android.content.Intent(this, MonitoringService::class.java).setAction(ACTION_TOGGLE_PAUSE)
        return android.app.PendingIntent.getForegroundService(this, 7, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
    }

    // Segarkan notifikasi latar depan di tempat: label
    // tombol jeda harus mengikuti keadaan jeda terbaru
    // sesudah saklar dari notifikasi maupun /stop//resume.
    private fun refreshForegroundNotification() {
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildForegroundNotification())
        } catch (_: Exception) {
        }
    }

    // Percobaan foreground paling awal (issue #1623):
    // hanya menegakkan startForeground + mencatatnya,
    // TANPA jalur gagal startForegroundImmediate (yang
    // menjadwalkan jaring dan stopSelf) — kegagalan di
    // sini cukup diabaikan karena penilaian penuh tetap
    // berjalan sesudah inisialisasi inti.
    private fun tryForegroundEarly() {
        try {
            val notification = buildForegroundNotification()
            if (applyForegroundTypes(notification)) {
                foregroundEstablished = true
            }
        } catch (_: Exception) {
        }
    }

    private fun startForegroundImmediate(): Boolean {
        try {
            val notification = buildForegroundNotification()
            if (applyForegroundTypes(notification)) {
                foregroundEstablished = true
                return true
            }
        } catch (e: Exception) {
            android.util.Log.w("MonitoringService", "Immediate foreground start failed: ${redactToken(e.message)}")
        }
        // Instance yang sudah pernah foreground tetap foreground
        // di mata sistem; kegagalan transien menegakkan ulang
        // bukan alasan membunuhnya atau menjatuhkan aksi intent
        // yang sedang diantar (issue #1314) — lanjutkan dispatch.
        if (foregroundEstablished) return true
        try {
            MessageScheduler.scheduleBootRestart(this)
        } catch (_: Exception) {
        }
        try {
            MessageScheduler.restoreWatchdog(this)
        } catch (_: Exception) {
        }
        try {
            Liveness.schedule(this)
        } catch (_: Exception) {
        }
        try {
            stopSelf()
        } catch (_: Exception) {
        }
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val foregroundOk = try {
            startForegroundImmediate()
        } catch (_: Exception) {
            false
        }
        if (!foregroundOk) return START_NOT_STICKY
        if (!coreInitialized) {
            // Instance zombie (onCreate gagal di tengah):
            // hancurkan diri agar start berikutnya dari
            // Liveness/BootRestart membangun instance segar
            // dengan onCreate penuh (issue #1273).
            try {
                stopSelf()
            } catch (_: Exception) {
            }
            return START_NOT_STICKY
        }
        return try {
            when (intent?.action) {
            ACTION_START_MONITORING -> {
                startMonitoring()
                return START_STICKY
            }
            ACTION_LIVENESS_TEST -> {
                if (isRunning) {
                    runLivenessSelfTest()
                    return START_STICKY
                }
                if (shouldAutoResume()) {
                    startMonitoring()
                    if (isRunning) {
                        runLivenessSelfTest()
                        return START_STICKY
                    }
                }
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_REFRESH_FGS -> {
                if (!isRunning && shouldAutoResume()) {
                    startMonitoring()
                }
                confirmCameraWakeRestored()
                if (!isRunning) stopSelfResult(startId)
                return if (isRunning) START_STICKY else START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (!isRunning) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                serviceScope.launch { toggleMonitoringPauseFromNotification() }
                return START_STICKY
            }
            ACTION_ADMIN_ALERT -> {
                if (!isRunning && shouldAutoResume()) {
                    startMonitoring()
                }
                if (isRunning) {
                    serviceScope.launch { handleAdminAlert() }
                    return START_STICKY
                }
                serviceScope.launch {
                    try {
                        handleAdminAlert()
                    } catch (_: Exception) {
                    } finally {
                        stopSelfResult(startId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_UNLOCK_FAILED -> {
                if (!isRunning && shouldAutoResume()) {
                    startMonitoring()
                }
                val attempts = intent?.getIntExtra(EXTRA_UNLOCK_ATTEMPTS, 0) ?: 0
                if (isRunning) {
                    serviceScope.launch { handleUnlockFailed(attempts) }
                    return START_STICKY
                }
                serviceScope.launch {
                    try {
                        handleUnlockFailed(attempts)
                    } catch (_: Exception) {
                    } finally {
                        stopSelfResult(startId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SMS_RECEIVED, ACTION_CALL_STATE -> {
                // SMS flash kelas-0 (issue #1476): tak pernah
                // tersimpan di provider, jadi penerima
                // meneruskan isinya langsung lewat extra ini.
                val flash = try { intent?.getStringArrayListExtra(EXTRA_SMS_FLASH) } catch (_: Exception) { null }
                if (flash != null && flash.size >= 2) {
                    serviceScope.launch {
                        try {
                            // Cek ulang keadaan aktif di sisi
                            // layanan (issue #2150): gerbang di
                            // receiver adalah lapis pertama; jeda/
                            // nonaktif yang terjadi di antara
                            // penerimaan dan dispatch intent tak
                            // boleh tetap meneruskan isi SMS.
                            if (!canRunMonitoring(true) || (try { preferencesManager.monitoringPaused } catch (_: Exception) { false })) return@launch
                            var fi = 0
                            while (fi + 1 < flash.size) {
                                val faddr = flash[fi]
                                val fbody = flash[fi + 1]
                                fi += 2
                                sendToTelegram("⚡ <b>SMS flash (kelas-0)</b>\n📞 Nomor: " + com.redeye.parentalmonitor.utils.Html.escape(faddr) + "\n📝 Isi: " + com.redeye.parentalmonitor.utils.Html.escape(smsBodyTampil(fbody)))
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                if (!isRunning && shouldAutoResume()) {
                    startMonitoring()
                }
                if (isRunning) {
                    serviceScope.launch { triggerImmediateCheck() }
                    return START_STICKY
                }
                serviceScope.launch {
                    try {
                        triggerImmediateCheck()
                    } catch (_: Exception) {
                    } finally {
                        stopSelfResult(startId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_AFTER_SHOT_GRANT -> {
                if (!isRunning && shouldAutoResume()) {
                    startMonitoring()
                }
                if (!isRunning) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                serviceScope.launch { sendToTelegram("\u2705 Izin tangkap layar diterima \u2014 mengambil layar\u2026") }
                captureAndSendScreenshot()
                return START_STICKY
            }
            else -> {
                if (shouldAutoResume()) {
                    startMonitoring()
                    return START_STICKY
                }
                try {
                    com.redeye.parentalmonitor.utils.Background.runCritical {
                        try {
                            if (PreferencesManager.refreshInstance(this@MonitoringService)) {
                                preferencesManager = PreferencesManager.getInstance(this@MonitoringService)
                                refreshCreds()
                                refreshLoopConfig()
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("MonitoringService", "refreshInstance failed during onStartCommand: ${redactToken(e.message)}")
                        }
                        try {
                            if (shouldAutoResume()) {
                                startMonitoring()
                            } else {
                                if (needsCredsRetry()) {
                                    MessageScheduler.scheduleBootRestart(this@MonitoringService)
                                }
                                stopSelfResult(startId)
                            }
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
                // STICKY, bukan NOT_STICKY (issue #1636):
                // pemeriksaan ulang asinkron di atas bisa
                // memanggil startMonitoring() sesudah fungsi
                // ini kembali — instance yang berjalan
                // sebagai monitoring tak boleh ber kontrak
                // NOT_STICKY, atau kematian proses berikutnya
                // kehilangan penghidupan ulang oleh sistem.
                // Bila pemeriksaan memutuskan tak lanjut,
                // ia stopSelfResult sendiri di jalurnya.
                return START_STICKY
            }
            }
        } catch (_: Exception) {
            START_STICKY
        }
    }

    private fun canRunMonitoring(requireConfigured: Boolean): Boolean {
        return canRunMonitoringTahu(requireConfigured) ?: false
    }

    // Varian tahu-bedakan-gagal (issue #1637): null berarti
    // baca prefs MELEMPAR, bukan keadaan mati — pemanggil
    // yang membatalkan jaring kebangkitan wajib membedakan
    // keduanya, karena false polos menelan kegagalan baca
    // sesaat sebagai "berhenti sengaja".
    private fun canRunMonitoringTahu(requireConfigured: Boolean): Boolean? {
        return try {
            preferencesManager.isMonitoringEnabled && preferencesManager.isConfigured() == requireConfigured && !preferencesManager.userDisabledMonitoring && preferencesManager.userConsentedMonitoring
        } catch (_: Exception) {
            null
        }
    }

    private fun shouldAutoResume(): Boolean {
        return canRunMonitoring(true)
    }

    private fun needsCredsRetry(): Boolean {
        return canRunMonitoring(false)
    }



    private fun redactToken(value: String?): String {
        val token = try {
            cachedBotToken.ifEmpty { preferencesManager.botToken }
        } catch (_: Exception) {
            ""
        }
        val chat = try {
            cachedChatId.ifEmpty { preferencesManager.chatId }
        } catch (_: Exception) {
            ""
        }
        val pin = try { preferencesManager.accessPin } catch (_: Exception) { "" }
        return com.redeye.parentalmonitor.utils.Redact.token(value, token, chat, pin)
    }

    // Mode aman crash-loop (keputusan pemilik
    // 2026-11-12): vonis CrashLoopGate atas jurnal
    // crash fatal yang dicatat CrashReporter.
    private fun safeModeAktif(): Boolean {
        return try {
            com.redeye.parentalmonitor.utils.CrashLoopGate.modeAman(
                com.redeye.parentalmonitor.utils.CrashReporter.crashJournal(this),
                System.currentTimeMillis()
            )
        } catch (_: Exception) {
            false
        }
    }

    private fun startMonitoring() {
        try {
            if (preferencesManager.userDisabledMonitoring || !preferencesManager.userConsentedMonitoring) {
                android.util.Log.w("MonitoringService", "Monitoring disabled by user; not starting")
                stopMonitoring()
                return
            }
        } catch (e: Exception) {
            // Gagal-aman (issue #2142): baca prefs melempar
            // berarti status nonaktif/consent TAK TERBUKTI,
            // bukan izin jalan — jangan nyalakan loop apa pun
            // (doktrin #1637: gagal baca dibedakan dari mati
            // sengaja). Start berikutnya (watchdog/boot)
            // mencoba lagi sesudah penyimpanan pulih.
            android.util.Log.w("MonitoringService", "Prefs read failed at start; not starting: ${redactToken(e.message)}")
            return
        }
        // Penguat registrasi dinamis (issue #1278): yang gagal
        // terdaftar di onCreate dicoba ulang di setiap start.
        ensureDynamicRegistrations()
        if (monitoringJob?.isActive == true && cameraJob?.isActive == true && commandJob?.isActive == true && loopWatchdogJob?.isActive == true && patrolJob?.isActive == true) {
            refreshCreds()
            refreshLoopConfig()
            return
        }
        serviceStartAt = System.currentTimeMillis()
        serviceStartElapsed = android.os.SystemClock.elapsedRealtime()
        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "=== Starting monitoring service ===")

        // Foreground ditegakkan SEBELUM loop lama dibatalkan
        // (issue #945): urutan lama membatalkan semua loop dulu,
        // jadi satu kegagalan transien saat menegakkan foreground
        // pada intent rutin mematikan layanan yang sebenarnya
        // sehat. Bila loop lama masih hidup dan foreground gagal
        // ditegakkan ulang, biarkan loop lama tetap berjalan —
        // jangan stopSelf.
        val hadLoops = monitoringJob?.isActive == true || cameraJob?.isActive == true ||
            commandJob?.isActive == true || patrolJob?.isActive == true
        val foregroundNotification = try {
            buildForegroundNotification()
        } catch (_: Exception) {
            if (!hadLoops) stopSelf()
            return
        }
        if (!applyForegroundTypes(foregroundNotification)) {
            if (!hadLoops) stopSelf()
            return
        }
        foregroundEstablished = true

        // Snapshot job lama SEBELUM dibatalkan (issue #1077):
        // startMonitoring dulu membatalkan lalu langsung
        // menyalakan pengganti tanpa join — sisa putaran lama
        // yang sedang memblokir (kueri provider bukan titik
        // suspensi) berjalan bersama putaran pertama loop baru.
        val oldJobs = listOfNotNull(monitoringJob, cameraJob, commandJob, initialSyncJob, patrolJob)
        // Cancel any previous loops so a restart never duplicates work
        monitoringJob?.cancel()
        cameraJob?.cancel()
        commandJob?.cancel()
        initialSyncJob?.cancel()
        patrolJob?.cancel()
        // Batal+nolkan relauncher di bawah kunci yang sama
        // dengan pencatatnya (issue #1088): di luar
        // relaunchLock, relaunch yang sedang berjalan bisa
        // mencatat job baru sesudah teardown menolakkan
        // field — relauncher lolos dari pembatalan.
        synchronized(relaunchLock) {
            try { cameraRelaunchJob?.cancel() } catch (_: Exception) { }
            try { patrolRelaunchJob?.cancel() } catch (_: Exception) { }
            cameraRelaunchJob = null
            cameraRelaunchTarget = null
            patrolRelaunchJob = null
            patrolRelaunchTarget = null
        }
        loopRelaunchJob?.cancel()
        idlePolls = 0
        idleSinceElapsed = 0L
        refreshCreds()
        refreshLoopConfig()
        isRunning = true
        ensureForegroundTypes()
        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.d("MonitoringService", "Foreground notification started")
        try {
            Liveness.schedule(this)
        } catch (_: Exception) {
        }
        try {
            Liveness.noteServiceStart(this, preferencesManager)
        } catch (_: Exception) {
        }
        serviceScope.launch { reportLivenessSelfTest() }
        try {
            seedSendOkMarker()
        } catch (_: Exception) {
        }
        if (!preferencesManager.isStorageEncrypted && storageWarnAt.compareAndSet(0L, System.currentTimeMillis())) {
            serviceScope.launch {
                // Bedakan kredensial HILANG (issue #916: berkas
                // terenkripsi ada tapi tak terbaca) dari sekadar
                // mode cadangan — pesannya harus memanggil owner
                // mengisi ulang, bukan menunggu Setup dibuka.
                val hilang = try { preferencesManager.credentialsLikelyLost } catch (_: Exception) { false }
                // Kanal yang benar-benar sampai (issue #1523):
                // pada skenario hilang sungguhan, token untuk
                // Telegram berasal dari store yang sama yang
                // tak terbaca — pesan Telegram secara konstruksi
                // tak pernah terkirim. Notifikasi lokal
                // tersamar (pola #741) adalah satu-satunya
                // pemberitahuan yang pasti terlihat pemegang
                // perangkat; percobaan Telegram tetap berjalan
                // untuk sub-kasus kredensial selamat di memori.
                if (hilang) {
                    try { postAuthFailureReminder(-916, slotTerpisah = true) } catch (_: Exception) { }
                }
                sendToTelegram(
                    if (hilang) "⚠️ Penyimpanan aman rusak/hilang: token & Chat ID yang tersimpan tak terbaca lagi, jadi monitoring berhenti mengirim. Buka aplikasi dan isi ulang kredensial di Setup."
                    else "Mode cadangan: penyimpanan aman tak tersedia, data ditahan di memori sementara sampai Setup dibuka lagi."
                )
            }
        }

        lastLoopRestartAt = android.os.SystemClock.elapsedRealtime()
        val modeAman = safeModeAktif()
        safeModeNow = modeAman
        try {
            val benderaWas = com.redeye.parentalmonitor.utils.CrashReporter.safeModeFlag(this)
            if (modeAman && !benderaWas) {
                com.redeye.parentalmonitor.utils.CrashReporter.setSafeModeFlag(this, true)
                serviceScope.launch {
                    sendToTelegram("\u26A0\uFE0F <b>Mode aman aktif</b>\nAplikasi crash beruntun (3 kali dalam 10 menit), jadi loop berat (kamera, patroli, sinkron data) ditahan dulu agar tidak berputar crash terus. Poll perintah tetap jalan. Kirim /resume untuk memaksa keluar mode aman, atau tunggu 30 menit sejak crash terakhir dan layanan mencoba normal lagi sendiri.")
                }
            } else if (!modeAman && benderaWas) {
                com.redeye.parentalmonitor.utils.CrashReporter.setSafeModeFlag(this, false)
                serviceScope.launch {
                    sendToTelegram("\u25B6\uFE0F Mode aman berakhir — layanan kembali normal.")
                }
            }
        } catch (_: Exception) {
        }

        val startLoops: () -> Unit = {
            if (modeAman) {
                // Mode aman: loop berat sengaja tak
                // dinyalakan; hanya poll perintah dan
                // watchdog di bawah yang berjalan.
            } else {
                startInitialSync(force = false)
                startPeriodicLoops()
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.d("MonitoringService", "Monitoring loop started")
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.d("MonitoringService", "📸 Camera monitoring started")
            }
            serviceScope.launch {
                try {
                    messageQueue.tryRestorePersistent()
                } catch (_: Exception) {
                }
                val ringingNow = try { ringBusy.get() || ringJob?.isActive == true } catch (_: Exception) { false }
                if (!ringingNow) restoreRingVolumeShared()
            }
            startCommandPolling()
            startLoopWatchdog()
            MessageScheduler.restoreWatchdog(this)
            MessageScheduler.scheduleMessageSend(this)
            serviceScope.launch {
                registerBotCommands()
            }
        }
        if (oldJobs.all { it.isCompleted }) {
            startLoops()
        } else {
            // Loop lama belum sungguh berhenti (issue #1077):
            // tunda penyalaan pengganti sampai join tuntas —
            // pola tunggu yang sama dengan restartAllLoops
            // (#918/#1075), dicatat di loopRelaunchJob agar
            // teardown tetap bisa membatalkannya, dan dibatalkan
            // diam-diam bila layanan berhenti di sela tunggu.
            synchronized(loopRestartLock) {
                try { loopRelaunchJob?.cancel() } catch (_: Exception) { }
                loopRelaunchJob = serviceScope.launch {
                    var percobaan = 0
                    while (percobaan < 12) {
                        val selesai = try {
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                for (job in oldJobs) job.join()
                                true
                            } == true
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        if (selesai || oldJobs.all { it.isCompleted }) break
                        percobaan++
                    }
                    if (!isActive || !isRunning) return@launch
                    startLoops()
                }
            }
        }
    }

    private suspend fun runPeriodicCheck(block: suspend () -> Unit) {
        try {
            block.invoke()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // Kumpulan cek sensitif-waktu (issue #920). Dulu hanya
    // dinilai di awal putaran loop data — dengan syncinterval
    // besar (sah sampai 1440 mnt) loop bangun ±sekali sehari
    // pada fase acak sehingga jendela digest malam/susulan bisa
    // tak pernah kedapatan jatuh tempo. Kini kumpulan ini juga
    // dipanggil dari sela tidur loop (lihat pauseAwareDelay),
    // maksimal tiap 5 menit tidur, agar jendelanya tertangkap
    // tanpa mengubah irama sinkron data. Tiap cek menahan
    // dirinya sendiri (cap/jendela di prefs), jadi pemanggilan
    // lebih sering aman.
    private suspend fun runScheduledChecks() {
        runPeriodicCheck { maybeSendHeartbeat() }
        runPeriodicCheck { checkBatteryAlert() }
        runPeriodicCheck { maybeSendDigest() }
        runPeriodicCheck { maybeSendNightDigest() }
        runPeriodicCheck { maybeRetryBotCommands() }
        runPeriodicCheck { checkBegadang() }
        runPeriodicCheck { checkCurfew() }
        runPeriodicCheck { checkGeofenceFallback() }
        runPeriodicCheck { checkQuietHealth() }
        runPeriodicCheck { checkAccessibilityHealth() }
        runPeriodicCheck { checkSilentLink() }
        runPeriodicCheck { checkVehicle() }
    }

    private fun startPeriodicLoops() {
        // Audit 2307: loop pengumpul (data, kamera, patroli)
        // tidak dinyalakan pra-login — layanan yang hidup-ulang
        // sesudah /logout hanya menjalankan poll perintah +
        // watchdog; loop dinyalakan lagi sesudah owner /login
        // (startCollectionLoopsIfNeeded) atau watchdog.
        if (awaitingOwnerLogin()) return
        // Starter idempoten per loop (issue #2313): loop
        // yang masih aktif tak dibuatkan duplikatnya —
        // startCollectionLoopsIfNeeded memanggil fungsi ini
        // utuh bila SATU loop hilang, dan loop lama yang
        // masih hidup dulu tetap jalan bersama duplikatnya
        // sampai puncak iterasi berikutnya.
        val monitoring = synchronized(loopStartLock) { if (monitoringJob?.isActive == true) null else serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            while (isActive && (monitoringJob == null || monitoringJob === self)) {
                try {
                    monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                    monitorCycleMs = if (!cachedMonitoringPaused) syncIntervalMillis() else 15 * 60_000L
                    try { Liveness.markAlive(preferencesManager) } catch (_: Exception) { }
                    runScheduledChecks()
                    if (!cachedMonitoringPaused) {
                        val dataAuthBlocked = try { NetworkUtils.isAuthBlocked(preferencesManager) } catch (_: Exception) { false }
                        if (checkAndSendNewData()) idleDataCycles = 0 else if (!dataAuthBlocked) idleDataCycles = (idleDataCycles + 1).coerceAtMost(3)
                        val initialRetryAt = initialSyncRetryAt
                        if (initialRetryAt > 0L && !initialSyncRunning.get() && hasNetwork() && android.os.SystemClock.elapsedRealtime() >= initialRetryAt) {
                            initialSyncRetryAt = 0L
                            startInitialSync(force = false)
                        }
                        // Beat diperbarui di antara flush (issue
                        // #913): tiap flush dibatasi tenggat 10 mnt
                        // (MEDIA_FLUSH_DEADLINE_MS) sedangkan ambang
                        // vonis macet watchdog = cycle + 10 mnt
                        // (>= 11 mnt) — tanpa beat di sela, rantai
                        // flush yang sah bisa ±30 mnt tanpa beat dan
                        // loop sehat direstart paksa di tengah jalan.
                        monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                        try {
                            CrashReporter.flushPending(this@MonitoringService)
                        } catch (_: Exception) {
                        }
                        monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                        try {
                            flushPendingAudio()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                        try {
                            flushPendingPhotos()
                        } catch (_: Exception) {
                        }
                        monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                        try {
                            flushPendingVideos()
                        } catch (_: Exception) {
                        }
                        monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                        val effSync = effectiveSyncMillis()
                        monitorCycleMs = effSync
                        pauseAwareDelay(effSync) { runScheduledChecks() }
                    } else {
                        pauseAwareDelay(15 * 60_000L)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.e("MonitoringService", "Error in monitoring loop: ${redactToken(e.message)}")
                    try {
                        delay(10_000L)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        .also { monitoringJob = it } }
        monitoring?.start()
        daftarSensorGerak()
        startCameraLoop()
        startPatrolLoop()
    }

    // Pola gabung #918 versi loop tunggal (issue #962): restart
    // kecil dulu cancel lalu LANGSUNG menyalakan pengganti,
    // sehingga loop lama yang sedang di tengah putaran (ambil
    // foto/patroli) menuntaskannya BERSAMA loop baru — dua
    // sesi kamera/patroli berebut. Kini pengganti dinyalakan
    // dari korutin relaunch yang menunggu join loop lama
    // (batas total sama seperti #918: 12 x 5 detik, sesudah
    // itu tetap jalan sebagai jalan keluar) dan hanya menyala
    // bila belum ada pengganti lain yang terpasang.
    private fun relaunchAfterJoin(old: Job?, start: () -> Unit, current: () -> Job?, pending: () -> Job?, pendingTarget: () -> Job?, track: (Job, Job?) -> Unit) {
        // Penanda selesai yang benar adalah isCompleted (issue
        // #1012): isActive sudah false sejak cancel() dipanggil
        // (state Cancelling) walau korutin lama belum tuntas,
        // sehingga tunggu join dulu efektif berhenti di 5 detik
        // pertama dan cabang masuk menyalakan pengganti di atas
        // loop yang masih menuntaskan putarannya.
        if (old == null || old.isCompleted) {
            start()
            return
        }
        // Dedup (issue #1033): relauncher yang masih menunggu
        // join target yang sama sudah cukup — semburan restart
        // (listener prefs per kunci menulis banyak kunci
        // sekaligus) tidak lagi melahirkan penunggu ganda yang
        // bisa sama-sama lolos cek current() === old.
        // Cek dan pencatatan kini atomik di bawah relaunchLock
        // (issue #1051): tanpa kunci, dua benang bisa sama-sama
        // lolos dedup dan track kedua menimpa yang pertama.
        synchronized(relaunchLock) {
            val menunggu = pending()
            if (menunggu != null && !menunggu.isCompleted && pendingTarget() === old) return
            try { old.cancel() } catch (_: Exception) { }
            // Target dedup = old yang ditunggu, diteruskan
            // eksplisit (issue #2372): lambda track yang
            // membaca field saat ini bisa mencatat job baru
            // yang sudah menggantikan field, sehingga
            // restart berikutnya untuk job baru tertelan
            // dedup padahal relauncher ini tak akan
            // menyalakannya (current() === old gagal).
            track(serviceScope.launch {
                var percobaan = 0
                while (percobaan < 12) {
                    val selesai = try {
                        kotlinx.coroutines.withTimeoutOrNull(5_000L) { old.join(); true } == true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (selesai || old.isCompleted) break
                    percobaan++
                }
                if (!isActive) return@launch
                if (current() === old) start()
            }, old)
        }
    }

    private fun restartCameraLoop() {
        // Mode aman crash-loop (issue #2046): loop berat
        // tidak dinyalakan ulang selama mode aman aktif --
        // gerbang yang sama dengan restartAllLoops, dipasang
        // di fungsi ini agar semua pintu (listener pref,
        // /night, aksi ping foto) tertutup sekaligus. Keluar
        // hanya lewat /resume atau kedaluwarsa gerbang.
        if (safeModeNow && safeModeAktif()) return
        relaunchAfterJoin(cameraJob, { startCameraLoop() }, { cameraJob },
            { cameraRelaunchJob }, { cameraRelaunchTarget },
            { job, target -> cameraRelaunchJob = job; cameraRelaunchTarget = target })
    }

    private fun startCameraLoop() {
        val camera = synchronized(loopStartLock) {
            if (cameraJob?.isActive == true) return
            serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            var resumeLiftGagal = 0
            while (isActive && (cameraJob == null || cameraJob === self)) {
                try {
                    if (cachedCameraInterval < 0) refreshLoopConfig()
                    cameraBeatAt = android.os.SystemClock.elapsedRealtime()
                    val lowPower = lowPowerActive()
                    val effMinutes = com.redeye.parentalmonitor.utils.PowerSave.cameraIntervalEff(cachedCameraInterval, lowPower)
                    try { syncLowPowerNotice(lowPower) } catch (_: Exception) { }
                    val paused = System.currentTimeMillis() < cachedPhotoPausedUntil
                    // Audit 2307: loop kamera yang sudah jalan
                    // saat /logout tak boleh terus menjepret —
                    // foto pra-login terantre lalu dilepas ke
                    // login berikut; cabang ini tidur saja.
                    if (!cachedMonitoringPaused && !paused && !isNightPaused() && effMinutes > 0 && !awaitingOwnerLogin()) {
                        if (idleDataCycles >= 3 && !isScreenOn()) {
                            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Camera idle-skip (quiet device, screen off)")
                        } else {
                            captureAndSendPhoto()
                            jepretTerakhirElapsed = android.os.SystemClock.elapsedRealtime()
                        }
                        // Gerbang gerak (keputusan pemilik
                        // 2026-11-11): perangkat diam tak
                        // bergerak + layar mati meregangkan
                        // jeda jepretan berikutnya x4 —
                        // kamera pemakan daya besar, foto
                        // pemandangan yang sama berulang
                        // nilainya kecil. Gerak berikutnya
                        // mengembalikan irama normal.
                        val longgarGerak = com.redeye.parentalmonitor.utils.PowerSave.kameraLonggarGerak(motionSensorSiap, gerakTerakhirElapsed, jepretTerakhirElapsed, !isScreenOn())
                        val effFinal = com.redeye.parentalmonitor.utils.PowerSave.cameraIntervalGerakEff(effMinutes, longgarGerak)
                        cameraCycleMs = effFinal * 60_000L
                        if (effFinal > effMinutes) {
                            // Tidur regangan diiris irama
                            // dasar: gerak yang tercatat di
                            // tengah tidur memotong sisa
                            // regangan, jadi perangkat yang
                            // mulai dibawa pergi kembali ke
                            // irama normal pada putaran ini
                            // juga — bukan menunggu regangan
                            // habis dulu.
                            var sisaRegang = (effFinal - effMinutes) * 60_000L
                            delayMs(effMinutes * 60_000L)
                            while (sisaRegang > 0L && gerakTerakhirElapsed <= jepretTerakhirElapsed) {
                                val irisan = sisaRegang.coerceAtMost(effMinutes * 60_000L)
                                delayMs(irisan)
                                sisaRegang -= irisan
                            }
                        } else {
                            delayMs(effFinal * 60_000L)
                        }
                    } else if (cachedMonitoringPaused) {
                        cameraCycleMs = 5 * 60_000L
                        delayMs(5 * 60_000L)
                    } else {
                        val adminPaused = effMinutes > 0 && photoPauseSource() == PHOTO_PAUSE_ADMIN
                        if (adminPaused) {
                            if (isCameraDisabledByPolicy()) {
                                if (isPhotoPaused()) {
                                    cachedPhotoPausedUntil = photoPausedElapsed()
                                } else {
                                    val until = System.currentTimeMillis() + 120 * 60_000L
                                    cachedPhotoPausedUntil = until
                                    try { preferencesManager.photoPausedUntil = until } catch (_: Exception) { }
                                }
                                cameraCycleMs = 2 * 60_000L
                                delayMs(2 * 60_000L)
                            } else {
                                try { resumePhotosAfterPolicyLift() } catch (_: Exception) { }
                                if (cachedPhotoPausedUntil == 0L) {
                                    resumeLiftGagal = 0
                                    cameraCycleMs = 2_000L
                                    delayMs(2_000L)
                                } else {
                                    // Pembersihan status gagal
                                    // (issue #1649): setPhotoPause
                                    // menelan pengecualiannya
                                    // sendiri, jadi tanpa eskalasi
                                    // cabang ini berputar 2 detik
                                    // selamanya. Mundur bertahap
                                    // sampai irama cabang kebijakan.
                                    resumeLiftGagal++
                                    val mundur = minOf(2_000L shl minOf(resumeLiftGagal, 6), 2 * 60_000L)
                                    cameraCycleMs = mundur
                                    delayMs(mundur)
                                }
                            }
                        } else {
                            val remaining = cachedPhotoPausedUntil - System.currentTimeMillis()
                            var idle = if (remaining > 0) remaining.coerceAtMost(30 * 60_000L) else 30 * 60_000L
                            // Bila penghentinya mode malam, tidur
                            // tak melewati akhir jendela malam
                            // (issue #937): resume foto bisa telat
                            // s.d. 30 mnt sesudah 05:00.
                            if (isNightPaused()) idle = minOf(idle, millisUntilNightEnd())
                            cameraCycleMs = idle
                            delayMs(idle)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.e("MonitoringService", "Error in camera loop: ${redactToken(e.message)}")
                    try {
                        delay(10_000L)
                    } catch (_: Exception) {
                    }
                }
            }
        }
            .also { cameraJob = it }
        }
        camera.start()
    }

    private fun restartPatrolLoop() {
        // Gerbang mode aman yang sama (issue #2046).
        if (safeModeNow && safeModeAktif()) return
        relaunchAfterJoin(patrolJob, { startPatrolLoop() }, { patrolJob },
            { patrolRelaunchJob }, { patrolRelaunchTarget },
            { job, target -> patrolRelaunchJob = job; patrolRelaunchTarget = target })
    }

    private fun startPatrolLoop() {
        val patrol = synchronized(loopStartLock) {
            if (patrolJob?.isActive == true) return
            serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            var firstRound = true
            while (isActive && (patrolJob == null || patrolJob === self)) {
                patrolBeatAt = android.os.SystemClock.elapsedRealtime()
                try {
                    val lowPower = lowPowerActive()
                    val effMinutes = com.redeye.parentalmonitor.utils.PowerSave.patrolIntervalEff(cachedPatrolInterval, lowPower)
                    val photoPaused = System.currentTimeMillis() < cachedPhotoPausedUntil
                    val sleepMs = if (!cachedMonitoringPaused && !photoPaused && !isNightPaused() && cachedPatrolEnabled) {
                        val lastPatrol = if (firstRound) try { preferencesManager.patrolLastAt } catch (_: Exception) { 0L } else 0L
                        val lastPatrolElapsed = if (firstRound) try { preferencesManager.patrolLastElapsed } catch (_: Exception) { 0L } else 0L
                        val nowElapsed = android.os.SystemClock.elapsedRealtime()
                        val nowWall = System.currentTimeMillis()
                        // Jangkar monoton hanya berlaku dalam boot yang
                        // sama (issue #781): tanpa pemeriksaan ini jangkar
                        // boot lama yang kebetulan kecil lolos dan patroli
                        // pertama sesudah reboot tertunda sampai sisa
                        // interval penuh walau sudah jatuh tempo.
                        val remainMs = when {
                            lastPatrolElapsed > 0L && lastPatrol > 0L && BootClock.sameBoot(lastPatrol, lastPatrolElapsed, nowWall, nowElapsed) ->
                                (effMinutes * 60_000L - (nowElapsed - lastPatrolElapsed)).coerceAtLeast(0L)
                            lastPatrol > 0L ->
                                (lastPatrol + effMinutes * 60_000L - nowWall).coerceIn(0L, effMinutes * 60_000L)
                            else -> 0L
                        }
                        if (remainMs > 0L) {
                            remainMs
                        } else {
                            // Periode patroli diukur dari AWAL putaran
                            // (issue #736): durasi putaran (lokasi+foto)
                            // dikurangkan dari jeda agar interval nyata
                            // tidak selalu lebih panjang dari setelan.
                            val roundStart = android.os.SystemClock.elapsedRealtime()
                            patrolRound()
                            (effMinutes * 60_000L - (android.os.SystemClock.elapsedRealtime() - roundStart)).coerceAtLeast(5_000L)
                        }
                    } else if (cachedMonitoringPaused) {
                        15 * 60_000L
                    } else {
                        // Sama seperti loop kamera (issue #937):
                        // mode malam tak menahan bangun melewati
                        // akhir jendelanya.
                        if (isNightPaused()) minOf(30 * 60_000L, millisUntilNightEnd()) else 30 * 60_000L
                    }
                    patrolCycleMs = sleepMs
                    delayMs(sleepMs)
                    firstRound = false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("MonitoringService", "Error in patrol loop: ${redactToken(e.message)}")
                    try {
                        delay(10_000L)
                    } catch (_: Exception) {
                    }
                } catch (_: Throwable) {
                    android.util.Log.e("MonitoringService", "Fatal patrol error, loop survives")
                    try {
                        delay(10_000L)
                    } catch (_: Exception) {
                    }
                }
            }
        }
            .also { patrolJob = it }
        }
        patrol.start()
    }

    // Sensor gerak signifikan untuk gerbang patroli
    // (keputusan pemilik 2026-11-11): pemicu perangkat
    // keras satu-tembak berdaya nyaris nol; tiap picu
    // mencatat waktunya lalu mendaftar ulang. Tak ada
    // sensor di perangkat = gerbang mati dan patroli
    // berjalan seperti biasa.
    private fun daftarSensorGerak() {
        if (gerakListenerTerdaftar) return
        // Penanda dipasang HANYA sesudah pendaftaran
        // berhasil atau sensor terbukti tak ada (issue
        // #2152): pola lama menandainya sebelum mencoba,
        // jadi satu kegagalan sesaat mematikan gerbang
        // gerak seumur instans. Seluruh pendaftaran di
        // bawah kunci (issue #2312): dua pemanggil
        // bersamaan tak boleh mendaftarkan dua listener.
        synchronized(gerakDaftarLock) {
            if (gerakListenerTerdaftar) return
            try {
                val sm = getSystemService(android.hardware.SensorManager::class.java) ?: return
                val sensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION)
                if (sensor == null) {
                    gerakListenerTerdaftar = true
                    return
                }
                val listener = object : android.hardware.TriggerEventListener() {
                    override fun onTrigger(event: android.hardware.TriggerEvent?) {
                        gerakTerakhirElapsed = android.os.SystemClock.elapsedRealtime()
                        // Jangan daftar ulang sesudah dibatalkan
                        // di onDestroy (issue #2312). Cek +
                        // daftar ulang di bawah kunci yang sama
                        // dengan batalSensorGerak (issue #2370):
                        // cek di luar kunci bisa lolos, pembatalan
                        // berjalan, lalu listener yang sudah
                        // dibatalkan mendaftar ulang dan bocor
                        // melewati onDestroy.
                        synchronized(gerakDaftarLock) {
                            if (gerakListener === this) {
                                try { sm.requestTriggerSensor(this, sensor) } catch (_: Exception) { }
                            }
                        }
                    }
                }
                motionSensorSiap = sm.requestTriggerSensor(listener, sensor)
                if (motionSensorSiap) {
                    gerakListener = listener
                    gerakSensor = sensor
                    gerakListenerTerdaftar = true
                }
            } catch (_: Exception) { }
        }
    }

    private fun batalSensorGerak() {
        synchronized(gerakDaftarLock) {
            val listener = gerakListener
            val sensor = gerakSensor
            gerakListener = null
            gerakSensor = null
            gerakListenerTerdaftar = false
            motionSensorSiap = false
            if (listener != null && sensor != null) {
                try {
                    getSystemService(android.hardware.SensorManager::class.java)
                        ?.cancelTriggerSensor(listener, sensor)
                } catch (_: Exception) {
                }
            }
        }
    }

    // Posisi cache untuk gerbang gerak patroli: null
    // bila syarat PowerSave.patrolPakaiCache tak penuh
    // atau belum ada posisi tersimpan sama sekali.
    private fun posisiCachePatroli(): android.location.Location? {
        val capWaktu = try { preferencesManager.lastLocAt } catch (_: Exception) { 0L }
        val umurCacheMs = System.currentTimeMillis() - capWaktu
        if (!com.redeye.parentalmonitor.utils.PowerSave.patrolPakaiCache(motionSensorSiap, gerakTerakhirElapsed, ambilPosisiTerakhirElapsed, umurCacheMs)) return null
        val pasangan = lastSentLatLon() ?: return null
        val loc = android.location.Location("cache-gerak")
        loc.latitude = pasangan.first
        loc.longitude = pasangan.second
        loc.accuracy = try { preferencesManager.lastLocAccM } catch (_: Exception) { -1f }
        loc.time = capWaktu
        return loc
    }

    private suspend fun patrolRound() {
        // Audit 2307: putaran patroli (lokasi + foto) yang
        // sudah jalan saat /logout tak boleh terus
        // mengumpulkan pra-login.
        if (awaitingOwnerLogin()) return
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return
        ensureForegroundTypes()
        // Backoff kegagalan lokasi patroli (issue #1580):
        // meniru pola fallback pagar (#972) — di lingkungan
        // tanpa fix, sesi GPS 20 detik yang pasti gagal tak
        // lagi dibayar di setiap putaran. Putaran tetap
        // berjalan (laporan + foto), hanya pengambilan
        // lokasinya yang dilewati selama masa mundur.
        val locBackoff = android.os.SystemClock.elapsedRealtime() < patrolLocBackoffUntilElapsed
        // Gerbang gerak (keputusan pemilik 2026-11-11):
        // bila sensor menyatakan perangkat tak berpindah
        // sejak pengambilan terakhir dan cache belum
        // basi, posisi cache dipakai ulang — sesi lokasi
        // putaran ini dilewati sama sekali.
        var dariCacheGerak = false
        val location = if (locBackoff) null else {
            val cache = posisiCachePatroli()
            if (cache != null) {
                dariCacheGerak = true
                cache
            } else try {
                fetchLocation(coarseOk = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val level = batteryLevel()
        val body = buildString {
            appendLine("\uD83D\uDEF0 <b>Patrol</b>")
            if (location != null) {
                patrolLocFailStreak = 0
                patrolLocBackoffUntilElapsed = 0L
                resetLocFailCount()
                // Cache gerak TIDAK menyegarkan stempel
                // posisi: konsumen lain (fallback pagar)
                // menilai kebasian dari stempel itu, dan
                // pengambilan sungguhan mencatat stempel
                // gerbangnya sendiri.
                if (!dariCacheGerak) {
                    ambilPosisiTerakhirElapsed = android.os.SystemClock.elapsedRealtime()
                    try { preferencesManager.lastLocAt = System.currentTimeMillis() } catch (_: Exception) { }
                }
                // Posisi cache gerak (bisa 90 menit) tidak
                // boleh menembakkan kabar jemput sekali-tembak
                // (issue #2015) -- gerbang yang sama dengan
                // jalur kendaraan (#1536) dan fallback (#794).
                try { checkGeofence(location.latitude, location.longitude, location.accuracy, izinkanJemput = !dariCacheGerak, fixAtMs = location.time) } catch (_: Exception) { }
                val prev = lastSentLatLon()
                val dist = if (prev == null) -1f else ReportFormat.distanceMeters(prev.first, prev.second, location.latitude, location.longitude)
                if (dist >= 0f && dist < 100f) {
                    appendLine("Lokasi: masih di titik terakhir (±${dist.toInt()} m)")
                } else {
                    rememberSentLatLon(location.latitude, location.longitude, location.accuracy)
                    appendLine("https://maps.google.com/?q=${location.latitude},${location.longitude}")
                }
                appendLine(ReportFormat.accuracyText(location.accuracy))
            } else {
                if (!locBackoff) {
                    bumpLocFailCount()
                    patrolLocFailStreak++
                    val mundurMenit = when {
                        patrolLocFailStreak <= 1 -> 0L
                        patrolLocFailStreak == 2 -> 10L
                        patrolLocFailStreak == 3 -> 20L
                        else -> 30L
                    }
                    if (mundurMenit > 0L) {
                        patrolLocBackoffUntilElapsed = android.os.SystemClock.elapsedRealtime() + mundurMenit * 60_000L
                    }
                }
                appendLine("Lokasi: tak didapat — " + locationFailureHint())
            }
            appendLine("Baterai: ${if (level in 0..100) "$level%" else "tak tahu"}")
        }
        sendToTelegram(body)
        // Putaran yang memakai cache gerak melewati foto
        // juga (keputusan pemilik 2026-11-12, desain
        // hemat baterai babak keempat): perangkat
        // terbukti tak berpindah sejak pengambilan
        // terakhir, jadi foto putaran ini pemandangan
        // yang sama dengan foto patroli sebelumnya —
        // laporan teks + posisi tetap terkirim, dan
        // putaran ber-gerak berikutnya memotret lagi.
        var fotoGugur = false
        if (!dariCacheGerak) {
            try {
                captureAndSendPhoto()
            } catch (_: Exception) {
                fotoGugur = true
            }
        }
        // Stempel throttle ditulis di AKHIR putaran (issue #751): putaran
        // yang gugur oleh pengecualian di tengah tidak ikut menekan
        // putaran berikutnya. Laporan yang terantre tetap terhitung
        // berjalan — memang sudah diterima antrean untuk dikirim.
        // Putaran yang fotonya gugur oleh pengecualian juga tak
        // menulis stempel (issue #2143): pengecualiannya ditelan
        // di atas, jadi tanpa penanda ini putaran berikutnya ikut
        // tertunda satu interval walau foto tak pernah terambil.
        if (!fotoGugur) {
            try {
                preferencesManager.setPatrolLast(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
            } catch (_: Exception) { }
        }
    }

    // Sisa waktu sampai akhir jendela malam (05:00) terdekat
    // (issue #937); Long.MAX_VALUE bila tak bisa dihitung.
    private fun millisUntilNightEnd(): Long {
        return try {
            val now = System.currentTimeMillis()
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = now
            cal.set(java.util.Calendar.HOUR_OF_DAY, 5)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            // Hitungan murninya di utils/NightWindow agar
            // terkunci uji (issue #977).
            com.redeye.parentalmonitor.utils.NightWindow.millisUntilNightEnd(now, cal.timeInMillis)
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    private suspend fun delayMs(totalMs: Long) {
        if (totalMs <= 0L) return
        currentCoroutineContext().ensureActive()
        delay(totalMs)
    }

    // betweenChecks (issue #920): dipanggil berkala di sela
    // tidur panjang (tiap ±5 menit) agar cek sensitif-waktu tak
    // menumpang irama sinkron data; null = perilaku lama.
    private suspend fun pauseAwareDelay(totalMs: Long, betweenChecks: (suspend () -> Unit)? = null) {
        val pausedAtStart = cachedMonitoringPaused
        val genAtStart = loopConfigGen
        var remaining = totalMs.coerceAtLeast(0L)
        var sejakCek = 0L
        // Irama irisan + cek: 5 menit dalam keadaan
        // biasa; 15 menit saat daya rendah atau Doze
        // (keputusan pemilik 2026-11-11, desain hemat
        // baterai babak ketiga) — kebangkitan timer
        // turun tiga kali lipat tepat saat baterai
        // paling langka. Harga yang disadari: reaksi
        // jeda/ganti konfigurasi gelung dan tembakan
        // cek terjadwal bisa telat s.d. satu irama itu
        // dalam keadaan tersebut.
        val iramaMs = if (lowPowerActive() || dozeAktif()) 15 * 60_000L else 5 * 60_000L
        while (remaining > 0L) {
            // Irisan sejajar irama cek berkala (issue
            // #1630): dulu 30 detik, sehingga tidur idle
            // 20 menit terbangun s.d. 40 kali hanya untuk
            // membaca dua bendera memori, padahal cek
            // sungguhan berirama 5 menit. Kini irisan
            // dibatasi satu irama cek — reaksi jeda/ganti interval
            // paling lambat satu irama cek, kebangkitan
            // timer turun sepuluh kali lipat.
            val slice = remaining.coerceAtMost(iramaMs)
            delay(slice)
            remaining -= slice
            if (cachedMonitoringPaused != pausedAtStart || loopConfigGen != genAtStart) return
            if (betweenChecks != null && remaining > 0L) {
                sejakCek += slice
                if (sejakCek >= iramaMs) {
                    sejakCek = 0L
                    betweenChecks.invoke()
                    if (cachedMonitoringPaused != pausedAtStart || loopConfigGen != genAtStart) return
                }
            }
        }
    }

    private val credsLock = Any()
    private val fenceLock = Any()

    // Jangkar fix terakhir yang DITERIMA untuk vonis pagar
    // (issue #1532): uji kewajaran lompatan terhadap fix
    // glitch. Hanya diperbarui oleh fix yang lolos uji.
    @Volatile private var lastFenceFixLat = 0.0
    @Volatile private var lastFenceFixLon = 0.0
    @Volatile private var lastFenceFixAtMs = 0L
    @Volatile
    private var loopConfigGen = 0
    private fun refreshCreds() {
        synchronized(credsLock) {
            try {
                var stable = false
                var generation = 0L
                var token = ""
                var chat = ""
                var owner = 0L
                var pinActive = false
                var attempts = 0
                while (!stable && attempts < 3) {
                    attempts++
                    val before = preferencesManager.credentialGeneration
                    token = preferencesManager.botToken
                    chat = preferencesManager.chatId
                    owner = preferencesManager.ownerUserId
                    pinActive = preferencesManager.accessPin.isNotEmpty()
                    val after = preferencesManager.credentialGeneration
                    if (before == after) {
                        generation = before
                        stable = true
                    }
                }
                if (stable) {
                    cachedBotToken = token
                    cachedChatId = chat
                    cachedOwnerId = owner
                    cachedAccessPinActive = pinActive
                    cachedCredGeneration = generation
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun adoptMigratedChat(errorBody: String?, currentChatId: String): Boolean {
        return NetworkUtils.adoptMigratedChat(
            preferencesManager,
            errorBody,
            currentChatId,
            refresh = { refreshCreds() },
            announce = {
                messageQueue.addMessage(NetworkUtils.MIGRATED_CHAT_NOTICE, true)
                MessageScheduler.scheduleMessageSend(this)
                android.util.Log.i("MonitoringService", "Chat migrated to supergroup, adopting new chat id")
            }
        )
    }

    private fun isOwner(senderId: String): Boolean {
        return OwnerAccess.isOwner(senderId, cachedChatId, cachedOwnerId, cachedAccessPinActive)
    }

    private fun awaitingOwnerLogin(): Boolean {
        return try {
            // Audit 2244: gerbang fail-closed — keputusan
            // murni di OwnerAccess.awaitingLogin (diuji di
            // OwnerAccessTest); baca prefs yang melempar
            // mengunci (dulu: lolos).
            OwnerAccess.awaitingLogin(
                cachedAccessPinActive,
                cachedOwnerId,
                preferencesManager.ownerUserId,
                preferencesManager.accessPin.isNotEmpty()
            )
        } catch (_: Exception) {
            true
        }
    }

    // Audit 2307: nyalakan loop pengumpul yang belum jalan
    // sesudah owner terbentuk (/login PIN atau pairing
    // /start). Tanpa ini, layanan yang hidup pra-login
    // tetap tanpa loop sampai watchdog bangun (±5 mnt).
    // Sengaja TIDAK memakai restartAllLoops: fungsi itu
    // membatalkan commandJob yang sedang mendispatch
    // perintah login ini; starter di bawah hanya membuat
    // job pengumpul yang hilang tanpa menyentuh poll.
    // Bila semua loop sudah jalan (login tanpa restart
    // layanan), tidak terjadi apa-apa.
    private fun startCollectionLoopsIfNeeded() {
        if (awaitingOwnerLogin()) return
        if (monitoringJob?.isActive != true || cameraJob?.isActive != true || patrolJob?.isActive != true) {
            startPeriodicLoops()
        } else {
            // Loop yang hidup melewati /logout->/login
            // bisa sedang tidur tergerbang sampai 30 menit
            // (issue #2351): bangunkan — gen konfigurasi
            // memotong pauseAwareDelay loop data, restart
            // kamera/patroli memotong tidur tergerbangnya
            // (relaunchAfterJoin menjaga tak ada loop dobel).
            loopConfigGen++
            try { restartCameraLoop() } catch (_: Exception) { }
            try { restartPatrolLoop() } catch (_: Exception) { }
        }
        startInitialSync(force = false)
    }

    private fun loginHintText(): String =
        "\uD83D\uDD10 Belum login. Kirim /login <PIN> dari private chat untuk mulai menerima laporan."

    private val ownerLock = Any()
    private fun rememberOwner(id: Long): Boolean {
        if (id == 0L) return false
        synchronized(ownerLock) {
            if (cachedOwnerId != 0L) return false
            try {
                preferencesManager.setOwnerIdSync(id)
            } catch (_: Exception) {
                return false
            }
            val stored = try { preferencesManager.ownerUserId } catch (_: Exception) { 0L }
            if (stored != id) return false
            synchronized(credsLock) {
                cachedOwnerId = id
            }
        }
        return true
    }

    private val pairHintAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Klaim slot jatah notis 1 jam secara atomik (issue
    // #1101): pola baca-banding-tulis telanjang di tiga
    // jalur korutin berbeda bisa sama-sama lolos gerbang
    // dan mengirim notis yang sama dua kali. CAS
    // (putIfAbsent/replace) membuat tepat satu pemanggil
    // memenangkan slot; prune tetap jalan pada klaim.
    private fun claimHintSlot(key: String, now: Long): Boolean {
        return try {
            while (true) {
                val last = pairHintAt[key]
                if (last != null && last > 0L && now - last < 3_600_000L) return false
                val claimed = if (last == null) {
                    pairHintAt.putIfAbsent(key, now) == null
                } else {
                    pairHintAt.replace(key, last, now)
                }
                if (claimed) {
                    pruneStampMap(pairHintAt, now, 3_600_000L)
                    return true
                }
            }
            @Suppress("UNREACHABLE_CODE") false
        } catch (_: Exception) {
            false
        }
    }
    // Lepas klaim slot petunjuk (issue #2156): klaim yang
    // kirimnya gagal (jaringan/429/dibatalkan) dikembalikan
    // agar jatah 1 jam tak hangus untuk petunjuk yang tak
    // pernah sampai. remove(key, value) bersyarat: slot
    // yang sudah diklaim ulang pemanggil lain tak disentuh.
    private fun releaseHintSlot(key: String, claimedAt: Long) {
        try { pairHintAt.remove(key, claimedAt) } catch (_: Exception) { }
    }
    private val pairAttemptAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val pairGlobalFails = java.util.concurrent.atomic.AtomicInteger(0)
    private val pairGlobalLockoutUntil = java.util.concurrent.atomic.AtomicLong(0L)
    // Cap dinding gagal pairing global terakhir (issue
    // #2246, pola #1295): anggaran persisten membawa cap
    // ini agar pemulihan bisa membuang hitungan yang sudah
    // lewat jendela kunci 1 jam.
    private val pairGlobalLastWall = java.util.concurrent.atomic.AtomicLong(0L)
    private val pairBudgetRestored = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pairNoticeAt = java.util.concurrent.atomic.AtomicLong(0L)
    // Eviki peta cap waktu (issue #995): dulu clear() penuh
    // saat >200 entri ikut menghapus throttle/hint yang
    // masih berlaku (banjir ID pengirim asing bisa mereset
    // hitungan gagal login semua orang). Kini buang hanya
    // entri kedaluwarsa; bila tetap penuh, buang yang
    // paling tua secukupnya.
    private fun pruneStampMap(map: java.util.concurrent.ConcurrentHashMap<String, Long>, now: Long, staleMs: Long) {
        // Sapu entri basi pada SETIAP panggilan (issue
        // #1770): sebelumnya fungsi kembali dini bila
        // ukuran <= 200 sehingga entri basi di bawah
        // ambang menetap seumur proses walau fiturnya
        // diam. Peta kecil membuat sapuan ini murah;
        // pemangkasan tertua di bawah tetap bergerbang
        // ukuran seperti semula.
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value >= staleMs) iter.remove()
        }
        if (map.size > 200) {
            val oldest = map.entries.sortedBy { it.value }.take(map.size - 200)
            for (e in oldest) map.remove(e.key, e.value)
        }
    }

    private val loginAttemptAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val loginFails = java.util.concurrent.ConcurrentHashMap<String, Int>()
    // Cap dinding gagal terakhir per pengirim untuk entri
    // hasil PEMULIHAN anggaran (issue #1296): entri pulih tak
    // punya loginAttemptAt (cap elapsed tak berarti lintas
    // boot), jadi tanpa peta ini persistLoginBudget mencapnya
    // segar (wallNow) di setiap penulisan dan pemangkasan
    // entri basi tak pernah berlaku baginya.
    private val loginFailsWallAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val loginLockUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val loginGlobalFails = java.util.concurrent.atomic.AtomicInteger(0)
    // Cap dinding gagal global terakhir (issue #1295): entri
    // g= persisten kini membawa cap ini agar pemulihan bisa
    // membuang hitungan yang sudah lewat jendela kunci —
    // format lama g=<angka> tanpa cap diperlakukan kedaluwarsa.
    private val loginGlobalLastWall = java.util.concurrent.atomic.AtomicLong(0L)
    private val loginGlobalLockoutUntil = java.util.concurrent.atomic.AtomicLong(0L)

    // Anggaran gagal /login persisten (issue #1257): #1251 baru
    // mempersistensikan KUNCINYA; penghitung gagal di atas tetap
    // memori, jadi restart mereset anggaran tebakan yang belum
    // mencapai ambang. Kini jumlah gagal per pengirim + global
    // disimpan (cap dinding hanya untuk membuang entri basi saat
    // memulihkan; throttle 1,5 dtk sengaja tetap memori — nilainya
    // sesaat dan cap elapsed-nya tak berarti lintas boot).
    private val loginBudgetRestored = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun restoreLoginBudgetIfNeeded(wallNow: Long) {
        if (!loginBudgetRestored.compareAndSet(false, true)) return
        val raw = try { preferencesManager.loginFailBudget } catch (_: Exception) { "" }
        if (raw.isEmpty()) return
        for (part in raw.split(";")) {
            val f = part.split(",")
            if (f[0].startsWith("g=")) {
                // Format baru g=<angka>,<capDinding> (issue
                // #1295); format lama tanpa cap = kedaluwarsa,
                // dibuang — hitungan global juga menua keluar
                // sesudah jendela kunci, sama seperti entri
                // per-pengirim di bawah.
                if (f.size != 2) continue
                val g = f[0].substring(2).toIntOrNull() ?: continue
                val gWall = f[1].toLongOrNull() ?: continue
                if (wallNow - gWall >= LOGIN_LOCK_MS) continue
                if (g > loginGlobalFails.get()) {
                    loginGlobalFails.set(g)
                    loginGlobalLastWall.set(gWall)
                }
            } else if (f.size == 3) {
                val count = f[1].toIntOrNull() ?: continue
                val wallAt = f[2].toLongOrNull() ?: continue
                if (count <= 0 || wallNow - wallAt >= LOGIN_LOCK_MS) continue
                try {
                    if (loginFails.putIfAbsent(f[0], count) == null) loginFailsWallAt.putIfAbsent(f[0], wallAt)
                } catch (_: Exception) { }
            }
        }
    }

    private fun persistLoginBudget() {
        // Di bawah loginPersistLock (issue #2182): potret
        // anggaran ditulis dari peta in-memory yang berubah
        // bersamaan; tanpa kunci yang sama dengan jalur
        // kunci per-pengirim, potret lama bisa menimpa
        // keadaan lebih baru dari jalur berbeda.
        synchronized(loginPersistLock) {
        try {
            val wallNow = System.currentTimeMillis()
            val now = SystemClock.elapsedRealtime()
            val entries = loginFails.entries
                .map { e ->
                    // Cap entri: dari cap elapsed sesi ini bila
                    // ada; entri hasil pemulihan memakai cap
                    // dinding ASLINYA (issue #1296) — bukan
                    // wallNow, agar ia tetap menua dan terbuang.
                    val cap = loginAttemptAt[e.key]?.let { wallNow - (now - it).coerceAtLeast(0L) } ?: (loginFailsWallAt[e.key] ?: wallNow)
                    Triple(e.key, e.value, cap)
                }
                .sortedByDescending { it.third }
                .take(32)
            val joined = (listOf("g=" + loginGlobalFails.get() + "," + loginGlobalLastWall.get()) + entries.map { e -> e.first + "," + e.second + "," + e.third })
                .joinToString(";")
            preferencesManager.loginFailBudget = joined
        } catch (_: Exception) { }
        }
    }

    // Anggaran gagal pairing persisten (issue #2246): pola
    // anggaran /login (#1257/#1295) — jumlah gagal global +
    // cap dinding terakhir disimpan sebagai "g=<jumlah>,<cap>"
    // di prefs; kunci 1 jam disimpan jam ganda seperti kunci
    // global /login (#1251). Tanpa ini restart proses mereset
    // anggaran 10 tebakan kode pairing ke nol.
    private fun restorePairBudgetIfNeeded(wallNow: Long) {
        if (!pairBudgetRestored.compareAndSet(false, true)) return
        val raw = try { preferencesManager.pairFailBudget } catch (_: Exception) { "" }
        if (raw.isEmpty()) return
        val f = raw.split(",")
        if (f.size != 2 || !f[0].startsWith("g=")) return
        val count = f[0].substring(2).toIntOrNull() ?: return
        val wall = f[1].toLongOrNull() ?: return
        if (count <= 0 || wallNow - wall >= PAIR_LOCK_MS) return
        if (count > pairGlobalFails.get()) {
            pairGlobalFails.set(count)
            pairGlobalLastWall.set(wall)
        }
    }

    private fun persistPairBudget() {
        // Di bawah loginPersistLock (issue #2296, pola
        // #2182): potret anggaran ditulis dari atomik
        // in-memory yang berubah bersamaan; tanpa kunci,
        // potret lama bisa menimpa keadaan lebih baru
        // dari jalur berbeda.
        synchronized(loginPersistLock) {
        try {
            preferencesManager.pairFailBudget = "g=" + pairGlobalFails.get() + "," + pairGlobalLastWall.get()
        } catch (_: Exception) { }
        }
    }

    // Satu kunci untuk semua baca-ubah-tulis simpanan kunci
    // /login (issue #1262): tanpa ini dua penulisan yang rapat
    // bisa saling menimpa entri.
    private val loginPersistLock = Any()

    // Penyimpanan kunci /login persisten (issue #1251): entri
    // "senderId,untilWall,elapsedStart" di prefs, dipangkas saat
    // menulis (kedaluwarsa dibuang, maks 16 entri terakhir).
    private fun loginSenderLockEntry(senderId: String): Pair<Long, Long>? {
        val raw = try { preferencesManager.loginSenderLockouts } catch (_: Exception) { "" }
        for (part in raw.split(";")) {
            val f = part.split(",")
            if (f.size == 3 && f[0] == senderId) {
                val until = f[1].toLongOrNull() ?: return null
                val start = f[2].toLongOrNull() ?: return null
                return until to start
            }
        }
        return null
    }

    private fun persistLoginSenderLock(senderId: String, untilWall: Long, elapsedStart: Long) {
        synchronized(loginPersistLock) {
            val wallNow = System.currentTimeMillis()
            val nowElapsed = SystemClock.elapsedRealtime()
            val entries = LinkedHashMap<String, Pair<Long, Long>>()
            val raw = try { preferencesManager.loginSenderLockouts } catch (_: Exception) { "" }
            for (part in raw.split(";")) {
                val f = part.split(",")
                if (f.size == 3) {
                    val u = f[1].toLongOrNull()
                    val st = f[2].toLongOrNull()
                    // Pemangkasan memakai semantik penilai kuncinya
                    // sendiri (issue #1262): entri hanya dibuang
                    // bila RestorePinGate menyatakan TIDAK terkunci
                    // — jam dinding yang melompat maju tak lagi
                    // membuang kunci yang menurut jam monoton
                    // masih berlaku.
                    if (u != null && st != null && f[0] != senderId &&
                        com.redeye.parentalmonitor.utils.RestorePinGate.locked(u, wallNow, st, nowElapsed, LOGIN_LOCK_MS)
                    ) entries[f[0]] = u to st
                }
            }
            entries[senderId] = untilWall to elapsedStart
            while (entries.size > 16) {
                entries.remove(entries.keys.first())
            }
            val joined = entries.entries.joinToString(";") { "${it.key},${it.value.first},${it.value.second}" }
            try { preferencesManager.loginSenderLockouts = joined } catch (_: Exception) { }
        }
    }

    private fun clearPersistedLoginSenderLock(senderId: String) {
        synchronized(loginPersistLock) {
            val raw = try { preferencesManager.loginSenderLockouts } catch (_: Exception) { "" }
            if (raw.isEmpty()) return
            val kept = raw.split(";").filter { it.isNotEmpty() && it.split(",").firstOrNull() != senderId }
            try { preferencesManager.loginSenderLockouts = kept.joinToString(";") } catch (_: Exception) { }
        }
    }

    private fun clearPersistedLoginLocks() {
        // Di bawah loginPersistLock juga (issue #1300):
        // komentar kunci itu menyatakan SEMUA baca-ubah-tulis
        // simpanan kunci /login serialized di sini (#1262),
        // tetapi fungsi ini menulis loginSenderLockouts di
        // luarnya. Pemanggilnya hari ini tunggal (jalur
        // logout/ganti kredensial) dan loop perintah berjalan
        // berurutan, jadi balapan belum terbukti — tetapi
        // invarian yang dinyatakan sendiri dilanggar, dan
        // membungkusnya memulihkan invarian itu tanpa biaya.
        synchronized(loginPersistLock) {
            try { preferencesManager.loginSenderLockouts = "" } catch (_: Exception) { }
            try { preferencesManager.setLoginGlobalLockout(0L, 0L) } catch (_: Exception) { }
        }
    }
    // Baca-saja (issue #1318): setter delegasi ini tak punya
    // pemanggil dan berbahaya — menulis var until sendirian
    // akan memotong pasangan atomik (until + elapsedStart)
    // gerbang kode restore. Penulisan resmi hanya lewat
    // fungsi pasangan PreferencesManager.
    private val restoreCodeLockoutUntil: Long
        get() = try { preferencesManager.restoreCodeLockoutUntil } catch (_: Exception) { 0L }
    private val pingRate = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean {
            return size > 64
        }
    }
    private val lastPingRestartAt = java.util.concurrent.atomic.AtomicLong(0L)

    private fun pingRestartDue(): Boolean {
        return android.os.SystemClock.elapsedRealtime() - lastPingRestartAt.get() >= PING_RESTART_COOLDOWN_MS
    }

    private fun pingRestartMark() {
        lastPingRestartAt.set(android.os.SystemClock.elapsedRealtime())
    }

    private suspend fun sendPairHint(senderId: String) {
        var klaimNow = 0L
        try {
            if (cachedOwnerId != 0L) return
            val token = try {
                preferencesManager.botToken
            } catch (_: Exception) {
                ""
            }.ifEmpty { return }
            // Gerbang global (issue #1339): hormati blokir
            // auth + sisa rate-limit SEBELUM mengklaim slot
            // petunjuk, agar petunjuk yang pasti tertahan tak
            // membakar jatah petunjuk pengirim.
            if (NetworkUtils.isAuthBlocked(preferencesManager)) return
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (!claimHintSlot(senderId, now)) return
            klaimNow = now
            val url = "https://api.telegram.org/bot${token}/sendMessage"
            val response = TelegramClient.api.sendMessage(url, TelegramMessage(chatId = senderId, text = "Pairing: buka link pairing dari Setup, atau kirim /start <chat ID> <kode pairing>.", parseMode = null))
            if (response.code() == 429) {
                val retryAfter = try { NetworkUtils.parseRetryAfter(response.errorBody()?.string()) } catch (_: Exception) { 5L }
                NetworkUtils.noteRateLimited(retryAfter)
                releaseHintSlot(senderId, klaimNow)
            } else if (!response.isSuccessful) {
                try { response.errorBody()?.close() } catch (_: Exception) { }
                releaseHintSlot(senderId, klaimNow)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Batal diteruskan (doktrin #1013) + slot dilepas.
            if (klaimNow > 0L) releaseHintSlot(senderId, klaimNow)
            throw e
        } catch (_: Exception) {
            if (klaimNow > 0L) releaseHintSlot(senderId, klaimNow)
        }
    }

    private suspend fun sendDirect(targetChatId: String, text: String): Boolean {
        if (targetChatId.isEmpty()) return false
        // Gerbang global (issue #1339): kirim langsung ikut
        // aturan yang sama dengan jalur antre — blokir auth
        // dan sisa rate-limit global berlaku di sini juga,
        // dan 429 yang diterima jalur ini ikut mengajari
        // gerbang global lewat noteRateLimited.
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return false
        if (NetworkUtils.rateLimitedRemainMs() > 0L) return false
        return try {
            val token = try { preferencesManager.botToken } catch (_: Exception) { "" }
            if (token.isEmpty()) return false
            val response = TelegramClient.api.sendMessage(
                "https://api.telegram.org/bot${token}/sendMessage",
                TelegramMessage(chatId = targetChatId, text = text, parseMode = null)
            )
            if (response.code() == 429) {
                val retryAfter = try { NetworkUtils.parseRetryAfter(response.errorBody()?.string()) } catch (_: Exception) { 5L }
                NetworkUtils.noteRateLimited(retryAfter)
                false
            } else {
                if (!response.isSuccessful) {
                    try { response.errorBody()?.close() } catch (_: Exception) { }
                }
                // Audit 2276: ok:true saja bukan bukti kirim
                // (gerbang #2261) — tanpa result.message_id
                // yang sah, petunjuk dinilai tak terkirim.
                response.isSuccessful && response.body()?.ok == true &&
                    TelegramSendPolicy.hasValidMessageId(response.body()?.result)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    // Memegang kunci perintah + kontrol hanya selama blok
    // lokal yang diberikan berjalan (issue #943). Mengembalikan
    // null bila kedua kunci tak didapat sampai tenggat adopsi.
    private suspend fun <T> withAdoptionLocks(block: suspend () -> T): T? {
        var held = false
        // Jeda tunggu merampa (issue #1647): putaran 50 ms
        // tetap untuk persaingan normal yang selesai dalam
        // milidetik, tetapi penunggu yang sial tak lagi
        // bangun 20x/detik sampai tenggat 15 menit.
        var tungguMs = 50L
        val deadline = android.os.SystemClock.elapsedRealtime() + ADOPTION_WAIT_DEADLINE_MS
        while (!held) {
            if (controlLock.tryLock()) {
                if (commandLock.tryLock()) {
                    if (queryLock.tryLock()) {
                        held = true
                    } else {
                        commandLock.unlock()
                        controlLock.unlock()
                    }
                } else {
                    controlLock.unlock()
                }
            }
            if (!held) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) return null
                delay(tungguMs)
                tungguMs = minOf(tungguMs * 2, 500L)
            }
        }
        return try {
            block()
        } finally {
            queryLock.unlock()
            commandLock.unlock()
            controlLock.unlock()
        }
    }

    private suspend fun handleOwnerLogin(
        command: String,
        arg: String,
        senderId: String,
        msgChatId: String,
        messageId: Long,
        accessPin: String,
        kirimanTertunda: MutableList<suspend () -> Unit>
    ): Boolean {
        // Semua panggilan jaringan dari alur ini dikumpulkan
        // ke kirimanTertunda dan dijalankan pemanggil SESUDAH
        // loginLock lepas (issue #1339): fungsi ini berjalan
        // di dalam kunci itu, dan satu kirim lambat (batas baca
        // klien 45 dtk) dulu menahan login berikutnya selama
        // itu. Urutan kiriman = urutan keputusan di bawah.
        fun tundaKirim(target: String, teks: String) {
            kirimanTertunda.add { sendDirect(target, teks) }
        }
        val isStartHint = command == "/start" && arg.isEmpty()
        if (command != "/login" && !isStartHint) return false
        val privateChat = senderId.isNotEmpty() && msgChatId == senderId
        if (!privateChat) {
            if (command == "/login") {
                if (arg.isNotEmpty() && messageId > 0L) {
                    val tokenGrup = try { preferencesManager.botToken } catch (_: Exception) { "" }
                    kirimanTertunda.add { deleteIncomingMessage(msgChatId, messageId, tokenGrup) }
                    tundaKirim(senderId, "\uD83D\uDD10 Login PIN hanya dari private chat. Pesan PIN yang terketik di grup sudah dicoba dihapus — bila masih terlihat, hapus manual sekarang: anggota grup bisa memakai PIN itu untuk login lebih dulu.")
                } else {
                    tundaKirim(senderId, "\uD83D\uDD10 Login PIN hanya dari private chat.")
                }
            }
            return true
        }
        if (cachedOwnerId != 0L) {
            if (command == "/login") {
                if (senderId == cachedOwnerId.toString()) {
                    tundaKirim(senderId, "\u2705 Sudah login sebagai owner.")
                } else {
                    tundaKirim(senderId, "\uD83D\uDD12 Owner sudah tertaut; login PIN ditutup.")
                }
            } else if (senderId == cachedOwnerId.toString()) {
                tundaKirim(senderId, "\u2705 Bot aktif. Ketuk /help untuk daftar perintah.")
            }
            return true
        }
        if (accessPin.isEmpty()) {
            if (command == "/login") {
                tundaKirim(senderId, "\uD83D\uDD11 PIN akses belum diatur. Buka Setup dan isi PIN akses bot.")
            } else {
                kirimanTertunda.add { sendPairHint(senderId) }
            }
            return true
        }
        if (isStartHint || arg.isEmpty()) {
            tundaKirim(senderId, "\uD83D\uDD11 Kirim /login <PIN> (6-12 digit) untuk masuk.")
            return true
        }
        val token = try { preferencesManager.botToken } catch (_: Exception) { "" }
        if (messageId > 0L) kirimanTertunda.add {
            // Hasil hapus diperiksa seperti jalur restore (issue #2140):
            // dulu nilai kembali dibuang, sehingga PIN tertinggal di chat
            // tanpa peringatan bila penghapusan gagal.
            val terhapus = try { deleteIncomingMessage(senderId, messageId, token) } catch (_: Exception) { false }
            if (!terhapus) sendDirect(senderId, "⚠️ Pesan /login tidak bisa dihapus otomatis dari chat — hapus manual pesan berisi PIN barusan demi keamanan.")
        }
        val now = SystemClock.elapsedRealtime()
        // Kunci PERSISTEN dinilai lebih dulu (issue #1251): restart
        // proses mengosongkan peta memori di bawah, tetapi kunci
        // yang disimpan jam ganda di prefs tetap berlaku — sama
        // seperti gerbang PIN/kode restore.
        val wallNow = System.currentTimeMillis()
        if (com.redeye.parentalmonitor.utils.RestorePinGate.locked(
                try { preferencesManager.loginGlobalLockoutUntil } catch (_: Exception) { 0L },
                wallNow,
                try { preferencesManager.loginGlobalLockoutElapsedStart } catch (_: Exception) { 0L },
                now,
                LOGIN_GLOBAL_LOCK_MS
            )
        ) {
            tundaKirim(senderId, "\u23F3 Login dikunci sementara. Coba lagi nanti.")
            return true
        }
        val persistedSenderLock = loginSenderLockEntry(senderId)
        if (persistedSenderLock != null && com.redeye.parentalmonitor.utils.RestorePinGate.locked(persistedSenderLock.first, wallNow, persistedSenderLock.second, now)) {
            val minutes = ((persistedSenderLock.first - wallNow + 59_999L) / 60_000L).coerceAtLeast(1L)
            tundaKirim(senderId, "\u23F3 PIN salah terlalu sering. Coba lagi dalam ${minutes} menit.")
            return true
        }
        restoreLoginBudgetIfNeeded(wallNow)
        if (now < loginGlobalLockoutUntil.get()) {
            tundaKirim(senderId, "\u23F3 Login dikunci sementara. Coba lagi nanti.")
            return true
        }
        val lockedUntil = try { loginLockUntil[senderId] ?: 0L } catch (_: Exception) { 0L }
        if (now < lockedUntil) {
            val minutes = ((lockedUntil - now + 59_999L) / 60_000L).coerceAtLeast(1L)
            tundaKirim(senderId, "\u23F3 PIN salah terlalu sering. Coba lagi dalam ${minutes} menit.")
            return true
        }
        val lastAttempt = try { loginAttemptAt[senderId] ?: 0L } catch (_: Exception) { 0L }
        if (lastAttempt > 0L && now - lastAttempt < LOGIN_ATTEMPT_THROTTLE_MS) return true
        try {
            pruneStampMap(loginAttemptAt, now, LOGIN_ATTEMPT_THROTTLE_MS)
            loginAttemptAt[senderId] = now
        } catch (_: Exception) {
        }
        if (!AccessPin.verify(accessPin, arg)) {
            // Hitungan in-memory ikut menua (issue #2330):
            // pemulihan persisten membuang entri melewati
            // jendela kunci, tetapi hitungan hidup tak
            // pernah kedaluwarsa — salah ketik tersebar
            // lama terakumulasi seumur proses.
            val capTerakhir = try { loginFailsWallAt[senderId] ?: 0L } catch (_: Exception) { 0L }
            val basi = capTerakhir > 0L && System.currentTimeMillis() - capTerakhir >= LOGIN_LOCK_MS
            val fails = try { (if (basi) 0 else loginFails[senderId] ?: 0) + 1 } catch (_: Exception) { 1 }
            try {
                if (loginFails.size > 200) {
                    // Eviki selektif (issue #995): hitungan
                    // gagal yang percobaan terakhirnya sudah
                    // lewat satu masa kunci tak relevan lagi;
                    // sisanya dipertahankan. Kebasian dinilai
                    // dari cap DINDING loginFailsWallAt (issue
                    // #1319): loginAttemptAt dipangkas tiap
                    // percobaan dengan horizon throttle 1,5 dtk,
                    // jadi hampir semua entri terbaca "tak pernah
                    // mencoba" dan eviksi selektif merosot jadi
                    // eviksi sembarang; peta cap dinding dirawat
                    // pada setiap gagal dan saat restore.
                    val wallEvict = System.currentTimeMillis()
                    val failIter = loginFails.entries.iterator()
                    while (failIter.hasNext()) {
                        val key = failIter.next().key
                        val capDinding = loginFailsWallAt[key] ?: 0L
                        if (capDinding == 0L || wallEvict - capDinding >= LOGIN_LOCK_MS) {
                            failIter.remove()
                            loginFailsWallAt.remove(key)
                        }
                    }
                }
                loginFails[senderId] = fails
                loginFailsWallAt[senderId] = System.currentTimeMillis()
            } catch (_: Exception) {
            }
            // Anggaran global ikut menua berdasar cap
            // dinding terakhir (issue #2330).
            val capGlobal = loginGlobalLastWall.get()
            if (capGlobal > 0L && System.currentTimeMillis() - capGlobal >= LOGIN_LOCK_MS) {
                loginGlobalFails.set(0)
            }
            val globalFails = loginGlobalFails.incrementAndGet()
            loginGlobalLastWall.set(System.currentTimeMillis())
            persistLoginBudget()
            if (globalFails >= LOGIN_GLOBAL_MAX_FAILS) {
                // Kunci persisten ditulis SEBELUM anggaran
                // direset (issue #2275, pola #2274): urutan lama
                // mem-persist g=0 dulu, baru menulis kunci —
                // mati proses / gagal tulis di celah itu
                // menghilangkan kunci 10 menit sedangkan
                // anggaran sudah 0, sehingga restart memberi
                // 50 tebakan segar. setLoginGlobalLockout
                // menelan gagal di dalamnya, jadi tulis
                // diverifikasi lewat baca-balik: anggaran
                // hanya direset bila kunci benar-benar
                // tertulis (persist-ulang sesudah penolan,
                // issue #1295, tetap terjaga); bila tidak,
                // anggaran tetap >= ambang sehingga PIN salah
                // berikut mencoba mengunci lagi.
                val kunciLoginSampai = System.currentTimeMillis() + LOGIN_GLOBAL_LOCK_MS
                loginGlobalLockoutUntil.set(now + LOGIN_GLOBAL_LOCK_MS)
                try { preferencesManager.setLoginGlobalLockout(kunciLoginSampai, now) } catch (_: Exception) { }
                val kunciLoginTertulis = try { preferencesManager.loginGlobalLockoutUntil } catch (_: Exception) { 0L }
                if (kunciLoginTertulis == kunciLoginSampai) {
                    loginGlobalFails.set(0)
                    // Persist ULANG sesudah penolan (issue #1295):
                    // persist di atas menulis nilai pra-lockout
                    // (>= ambang); tanpa ini nilai basi itu
                    // dipulihkan di setiap restart dan satu PIN
                    // salah langsung mengunci global lagi, padahal
                    // anggaran seharusnya mulai dari nol sesudah
                    // lockout berjalan.
                    persistLoginBudget()
                } else {
                    android.util.Log.e("MonitoringService", "Login lockout persist failed, keeping fail budget so next wrong guess re-locks")
                }
                audit("login pin terkunci global", "private")
                tundaKirim(senderId, "\u23F3 Terlalu banyak PIN salah. Login dikunci sementara.")
                return true
            }
            if (fails >= LOGIN_MAX_FAILS) {
                try {
                    loginFails.remove(senderId)
                    loginFailsWallAt.remove(senderId)
                    loginAttemptAt.remove(senderId)
                    loginLockUntil[senderId] = now + LOGIN_LOCK_MS
                    // Pangkas peta kunci login (issue #1595):
                    // satu-satunya peta cap login yang tak
                    // pernah dipangkas — entri kedaluwarsa kini
                    // disapu dan ukurannya dibatasi 200 seperti
                    // peta-peta cap saudaranya.
                    try { pruneStampMap(loginLockUntil, now, 0L) } catch (_: Exception) { }
                    try { persistLoginSenderLock(senderId, System.currentTimeMillis() + LOGIN_LOCK_MS, now) } catch (_: Exception) { }
                } catch (_: Exception) {
                }
                audit("login pin terkunci", "private")
                tundaKirim(senderId, "\u23F3 PIN salah ${LOGIN_MAX_FAILS} kali. Coba lagi 15 menit.")
                return true
            }
            audit("login pin salah", "private")
            tundaKirim(senderId, "\u274C PIN salah. Sisa ${LOGIN_MAX_FAILS - fails} percobaan.")
            return true
        }
        // Migrasi PIN warisan ke hash (issue #2248): PIN
        // plaintext yang tersimpan sebelum perbaikan ini
        // diverifikasi sekali secara lama, lalu diganti
        // hash-nya — pemilik tidak terkunci keluar dari
        // PIN-nya sendiri.
        if (!com.redeye.parentalmonitor.utils.AccessPin.isHashed(accessPin)) {
            // Audit 2294: migrasi hash memakai setAccessPinSync
            // agar commit yang gagal tercatat — PIN plaintext
            // bertahan dan migrasi dicoba lagi saat login berikut.
            val pinMigrated = try { preferencesManager.setAccessPinSync(arg) } catch (_: Exception) { false }
            if (!pinMigrated) android.util.Log.e("MonitoringService", "Migrasi PIN warisan ke hash gagal commit — PIN plaintext bertahan")
        }
        val ownerId = senderId.toLongOrNull() ?: return true
        // Hanya komit adopsi yang wajib eksklusif terhadap
        // perintah lain (issue #943): kunci perintah & kontrol
        // dipegang selama langkah lokal ini saja — seluruh
        // panggilan jaringan login berjalan di luar kunci agar
        // perintah darurat (/lock, /stop) tidak tertahan
        // jaringan lambat dari pengirim yang belum tentu owner.
        val adopted = withAdoptionLocks {
            val stored = synchronized(ownerLock) {
                if (cachedOwnerId != 0L) {
                    false
                } else {
                    val ok = try {
                        preferencesManager.adoptOwnerChatSync(ownerId, senderId)
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) {
                        synchronized(credsLock) {
                            cachedChatId = senderId
                            cachedOwnerId = ownerId
                        }
                    }
                    ok
                }
            }
            if (stored) {
                try {
                    loginAttemptAt.remove(senderId)
                    loginFails.remove(senderId)
                    loginFailsWallAt.remove(senderId)
                    loginLockUntil.remove(senderId)
                    loginGlobalFails.set(0)
                    loginGlobalLockoutUntil.set(0L)
                    clearPersistedLoginSenderLock(senderId)
                    try { preferencesManager.loginFailBudget = "" } catch (_: Exception) { }
                    try { preferencesManager.setLoginGlobalLockout(0L, 0L) } catch (_: Exception) { }
                } catch (_: Exception) {
                }
            }
            stored
        }
        if (adopted == null) {
            android.util.Log.w("MonitoringService", "Login ditolak: kunci perintah sibuk melewati tenggat tunggu adopsi")
            tundaKirim(senderId, "\u23F3\uFE0F Login belum bisa diproses (sistem sibuk terlalu lama). Kirim /login lagi.")
            return true
        }
        if (!adopted) {
            audit("login pin simpan gagal", "private")
            tundaKirim(senderId, "\u26A0\uFE0F PIN benar, tetapi akses gagal disimpan. Coba lagi.")
            return true
        }
        refreshCreds()
        audit("login pin ok", "private")
        // Audit 2307: layanan yang hidup pra-login hanya
        // menjalankan poll perintah — nyalakan loop pengumpul
        // yang digerbang saat start.
        startCollectionLoopsIfNeeded()
        kirimanTertunda.add {
            try { registerBotCommands(force = true) } catch (_: Exception) {
            }
        }
        val hello = "\u2705 Login berhasil. Chat ini sekarang menjadi owner dan tujuan pemantauan.\n\nGunakan /help untuk membuka menu."
        kirimanTertunda.add {
            if (!sendToTelegram(hello, queueOnFail = false)) sendDirect(senderId, hello)
            try { handleHelpCommand(true) } catch (_: Exception) {
            }
        }
        return true
    }

    private suspend fun handleLogoutCommand(privateChat: Boolean) {
        if (!privateChat) {
            sendToTelegram("🔐 /logout hanya bisa dipakai dari private chat owner.")
            return
        }
        val pinActive = try { preferencesManager.accessPin.isNotEmpty() } catch (_: Exception) { false }
        if (!pinActive) {
            sendToTelegram("🔐 Atur PIN akses bot di Setup dulu supaya bisa login lagi setelah logout.")
            return
        }
        val ownerId = try { preferencesManager.ownerUserId } catch (_: Exception) { 0L }
        if (ownerId == 0L) {
            sendToTelegram("ℹ️ Tidak ada sesi owner yang aktif. Kirim /login <PIN> untuk masuk.")
            return
        }
        // Hapus sesi owner, batalkan restore tertunda, dan
        // naikkan epoch dalam SATU ruas restoreLock
        // (issue #2115): pasangan #2114 menutup sisi
        // terapkan (gerbang + simpan satu ruas), tetapi di
        // sisi logout penghapusan owner dulu berjalan di
        // luar kunci dan epoch baru naik di ruas terpisah
        // belakangan — terapkan yang ruas akhirnya mulai
        // di celah antar-ruas itu lolos gerbang epoch dan
        // commit-nya menghidupkan lagi sesi owner sesudah
        // logout menjawab sukses. Epoch hanya naik bila
        // penghapusan berhasil; gagal = logout menjawab
        // gagal persis seperti sebelumnya, tanpa efek lain.
        val cleared = synchronized(restoreLock) {
            val sukses = try { preferencesManager.clearOwnerSync() } catch (_: Exception) { false }
            if (sukses) {
                pendingRestore = null
                ownerEpoch++
                try { preferencesManager.restoreEpochPersisted = ownerEpoch.toLong() } catch (_: Exception) { }
                // Catatan restore persisten ikut dihapus
                // (issue #1721): pembatalan restore lewat
                // logout tak boleh bergantung pada satu
                // commit epoch yang hasilnya dibuang setter
                // — jalur saudara (/restore batal dan
                // clearCredentialCoreSync) menghapus catatan
                // ini secara eksplisit; logout kini sama.
                try { preferencesManager.restoreConfirmedJson = "" } catch (_: Exception) { }
                try { preferencesManager.restoreConfirmedDeadline = 0L } catch (_: Exception) { }
            }
            sukses
        }
        if (!cleared) {
            sendToTelegram("⚠️ Logout gagal. Coba lagi.")
            return
        }
        // Reset state input di bawah kunci yang sama dengan
        // semua penulis/pembaca lain (issue #996): penulisan
        // telanjang bisa berlomba dengan armInput/konsumsi
        // yang berjalan bersamaan.
        synchronized(inputLock) {
            pendingInputCommand = ""
            pendingInputAt = 0L
            pendingInputChat = ""
        }
        clearPendingPromptMarker()
        val queueCleared = try { messageQueue.clearQueue() } catch (_: Exception) { false }
        try { NotificationForwarderService.clearHistory() } catch (_: Exception) {
        }
        try { MessageScheduler.cancelMessageSend(this) } catch (_: Exception) {
        }
        try {
            loginAttemptAt.clear()
            loginFails.clear()
            loginFailsWallAt.clear()
            loginLockUntil.clear()
            loginGlobalFails.set(0)
            loginGlobalLastWall.set(0L)
            loginGlobalLockoutUntil.set(0L)
            clearPersistedLoginLocks()
            // Anggaran gagal persisten ikut dibersihkan
            // (issue #1317): tanpa ini sesi berikutnya
            // mewarisi hitungan pra-logout dari restore —
            // jalur adopsi sukses sudah mengosongkannya,
            // jalur logout tertinggal.
            try { preferencesManager.loginFailBudget = "" } catch (_: Exception) { }
        } catch (_: Exception) {
        }
        refreshCreds()
        try { clearChatCommands(ownerId) } catch (_: Exception) {
        }
        try { registerBotCommands(force = true) } catch (_: Exception) {
        }
        val message = if (queueCleared) {
            "🚪 Logout berhasil. Sesi owner dihapus; kirim /login <PIN> untuk masuk lagi."
        } else {
            "⚠️ Logout berhasil, tetapi antrean pesan gagal dibersihkan. Penyimpanan antrean belum dipastikan kosong."
        }
        if (!sendToTelegram(message, queueOnFail = false)) sendDirect(cachedChatId, message)
    }

    private fun bestFix(candidates: List<android.location.Location>): android.location.Location? {
        val fresh = candidates.filter { !isStaleFix(it) }
        val pool = if (fresh.isNotEmpty()) fresh else candidates
        var best: android.location.Location? = null
        var bestScore = Float.MAX_VALUE
        for (candidate in pool) {
            val score = if (candidate.accuracy > 0f) candidate.accuracy else Float.MAX_VALUE
            if (best == null || score < bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    private fun refreshLoopConfig() {
        try {
            cachedCameraInterval = preferencesManager.cameraInterval
            cachedMonitoringPaused = preferencesManager.monitoringPaused
            cachedPhotoPausedUntil = photoPausedElapsed()
            cachedSyncInterval = preferencesManager.syncInterval
            cachedPatrolEnabled = preferencesManager.patrolEnabled
            cachedPatrolInterval = preferencesManager.patrolInterval
            cachedVehicleEnabled = preferencesManager.vehicleAlertEnabled
            cachedDataSaver = preferencesManager.dataSaverEnabled
            loopConfigGen++
        } catch (_: Exception) {
        }
    }

    private fun sendCreds(): Pair<String, String> {
        val snapshot = credsSnapshot()
        return snapshot.first to snapshot.second
    }

    private fun credsSnapshot(): Triple<String, String, Long> {
        if (cachedBotToken.isEmpty() || cachedChatId.isEmpty()) refreshCreds()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - credsCheckAt > 300_000L) {
            credsCheckAt = now
            refreshCreds()
        }
        return synchronized(credsLock) { Triple(cachedBotToken, cachedChatId, cachedCredGeneration) }
    }

    private fun hasNetwork(): Boolean {
        // Pasangan (cap, nilai) sebagai SATU referensi
        // atomik (issue #1099): dua field @Volatile terpisah
        // bisa terbaca tak sepasang (cap segar + nilai lama)
        // oleh korutin lain. Penilaian mahal tetap di luar
        // kunci; penulisan hanya maju (cap lebih baru menang).
        val now = android.os.SystemClock.elapsedRealtime()
        val snap = netSnapshot
        if (now - snap.first < 20_000L) return snap.second
        val fresh = NetworkUtils.isNetworkAvailable(this)
        synchronized(netLock) {
            if (now >= netSnapshot.first) netSnapshot = now to fresh
        }
        return fresh
    }

    // ═══════════════════════════════════════════════════════════
    // TELEGRAM COMMAND POLLING (/photo, /status, /help)
    // ═══════════════════════════════════════════════════════════

    @Volatile
    private var idlePolls = 0
    private var idleSinceElapsed = 0L
    @Volatile
    private var commandBackoffUntil = 0L
    @Volatile
    private var updateConflictNoticeAt = 0L
    @Volatile
    private var webhookClearAtElapsed = 0L
    @Volatile
    private var webhookClearNoticeAt = 0L
    private var conflictNoticeAtElapsed = 0L
    @Volatile
    private var offsetFailCount = 0
    private var badRequestFailCount = 0
    private var badRequestNoticeAtElapsed = 0L
    @Volatile
    private var serverClockOffsetMs = 0L
    @Volatile
    private var serverClockSynced = false
    @Volatile
    private var mediaBackoffUntil = 0L
    private val msgDropCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val queueDropCount = java.util.concurrent.atomic.AtomicInteger(0)
    private var msgDropJob: Job? = null
    private val msgDropLock = Any()

    private fun startCommandPolling() {
        val command = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            while (isActive && (commandJob == null || commandJob === self)) {
                commandBeatAt = android.os.SystemClock.elapsedRealtime()
                commandCycleMs = if (cachedMonitoringPaused) 300_000L else 15_000L
                if (cachedMonitoringPaused) {
                    try {
                        pollTelegramCommands()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.e("MonitoringService", "Error polling commands while paused: ${redactToken(e.message)}")
                    } catch (_: Throwable) {
                        android.util.Log.e("MonitoringService", "Fatal polling error while paused, loop survives")
                    }
                    // Tidur antar-poll saat dijeda
                    // diregangkan 60 dtk menjadi 5 menit
                    // (keputusan pemilik 2026-11-11,
                    // desain hemat baterai babak ketiga):
                    // cabang ini tetap mem-poll supaya
                    // perintah membatalkan jeda tertangkap,
                    // hanya iramanya yang direnggangkan —
                    // harga yang disadari: pembatalan
                    // jeda bisa menunggu s.d. ±5 menit.
                    delay(300_000)
                    continue
                }
                if (android.os.SystemClock.elapsedRealtime() < commandBackoffUntil) {
                    try {
                        val remaining = commandBackoffUntil - android.os.SystemClock.elapsedRealtime()
                        // Irisan tunggu mundur 5 menit
                        // (keputusan pemilik 2026-11-12,
                        // desain hemat baterai babak
                        // keempat): masa mundur konflik/
                        // rate-limit bisa 1 jam dan irisan
                        // 60 detik lama berarti puluhan
                        // bangun kosong hanya untuk cek
                        // jam; harga yang disadari: poll
                        // aktif lagi bisa telat s.d. 5
                        // menit sesudah masa mundur habis.
                        kotlinx.coroutines.delay(remaining.coerceIn(1L, 300_000L))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    continue
                }
                try {
                    val idleForMsKini = if (idleSinceElapsed > 0L) android.os.SystemClock.elapsedRealtime() - idleSinceElapsed else 0L
                    val active = pollTelegramCommands(idleForMsKini)
                    if (active) {
                        idlePolls = 0
                        idleSinceElapsed = 0L
                    } else {
                        idlePolls = (idlePolls + 1).coerceAtMost(4)
                        if (idleSinceElapsed == 0L) idleSinceElapsed = android.os.SystemClock.elapsedRealtime()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("MonitoringService", "Error polling commands: ${redactToken(e.message)}")
                } catch (_: Throwable) {
                    android.util.Log.e("MonitoringService", "Fatal polling error, loop survives")
                }
                if (!preferencesManager.isConfigured()) {
                    try {
                        if (PreferencesManager.refreshInstance(this@MonitoringService)) {
                            preferencesManager = PreferencesManager.getInstance(this@MonitoringService)
                            refreshCreds()
                            refreshLoopConfig()
                            try {
                                credsListener?.let { preferencesManager.registerChangeListener(it) }
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                    }
                    delay(60_000)
                } else if (!hasNetwork()) {
                    delay(60_000)
                } else if (NetworkUtils.isPollBlocked(preferencesManager)) {
                    delay(300_000)
                } else {
                    val idleForMs = if (idleSinceElapsed > 0L) android.os.SystemClock.elapsedRealtime() - idleSinceElapsed else 0L
                    delay(PollTiming.idleGapMs(idlePolls, idleForMs, lowPowerActive(), dozeAktif()))
                }
            }
        }
        // Job lama wajib dibatalkan sebelum diganti
        // (issue #1944): situs penyembuhan poll mode aman
        // memanggil fungsi ini tanpa membatalkan lebih dulu;
        // job macet yang masih di tengah long-poll akan
        // bertabrakan getUpdates dengan job baru (409).
        val jobLama = synchronized(commandJobLock) {
            val lama = commandJob
            commandJob = command
            lama
        }
        if (jobLama != null && jobLama !== command) jobLama.cancel()
        command.start()
    }



    private fun updatesUrl(token: String, offset: Long, timeoutSec: Int): String {
        return "https://api.telegram.org/bot$token/getUpdates?offset=$offset&timeout=$timeoutSec&limit=50&allowed_updates=%5B%22message%22,%22edited_message%22,%22channel_post%22,%22edited_channel_post%22,%22callback_query%22%5D"
    }

    private suspend fun clearStaleWebhook(botToken: String) {
        var webhookWasPresent = false
        val cleared = try {
            val url = "https://api.telegram.org/bot$botToken/deleteWebhook"
            val resp = TelegramClient.api.deleteWebhook(url, emptyMap())
            val desc = resp.body()?.description.orEmpty()
            // Telegram menjawab ok=true juga bila webhook memang tidak
            // ada ("already deleted") — itu TIDAK membuktikan konflik 409
            // selesai (penyebab umumnya konsumen getUpdates lain), jadi
            // backoff hanya dibatalkan bila webhook sungguh terhapus
            // (issue #732).
            webhookWasPresent = desc.contains("was deleted") && !desc.contains("already")
            val okResp = resp.isSuccessful && resp.body()?.ok == true
            if (!okResp) NetworkUtils.tutupBadanError(resp)
            okResp
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        val now = System.currentTimeMillis()
        if (cleared && webhookWasPresent) {
            commandBackoffUntil = 0L
            if (now - webhookClearNoticeAt > 3_600_000L) {
                webhookClearNoticeAt = now
                try {
                    sendToTelegram("🔗 Webhook bot lama dibersihkan; perintah Telegram aktif lagi.")
                } catch (_: Exception) {
                }
            }
        } else if (!cleared && now - updateConflictNoticeAt > 3_600_000L) {
            updateConflictNoticeAt = now
            try {
                sendToTelegram("Konflik polling bot (409): klien lain sedang membaca pembaruan, perintah tertunda. Hentikan klien polling lain.")
            } catch (_: Exception) {
            }
        }
    }

    private fun noteServerDate(response: retrofit2.Response<*>) {
        try {
            val date = response.headers().getDate("Date") ?: return
            serverClockOffsetMs = date.time - System.currentTimeMillis()
            serverClockSynced = true
        } catch (_: Exception) {
        }
    }

    private fun serverNowSec(): Long {
        return (System.currentTimeMillis() + if (serverClockSynced) serverClockOffsetMs else 0L) / 1000L
    }

    private suspend fun pollTelegramCommands(idleForMs: Long = 0L): Boolean {
        if (android.os.SystemClock.elapsedRealtime() < commandBackoffUntil) return false
        if (NetworkUtils.isPollBlocked(preferencesManager)) return false
        val rateRemainMs = NetworkUtils.rateLimitedRemainMs()
        if (rateRemainMs > 0L) {
            commandBackoffUntil = maxOf(commandBackoffUntil, android.os.SystemClock.elapsedRealtime() + rateRemainMs)
            return false
        }
        val (botToken, chatId, snapshotGeneration) = credsSnapshot()
        if (botToken.isEmpty() || chatId.isEmpty()) return false

        var responseGeneration = snapshotGeneration
        val offset = preferencesManager.lastUpdateId + 1
        val timeoutSec = PollTiming.longPollTimeoutSec(idleForMs)
        val url = updatesUrl(botToken, offset, timeoutSec)

        var response = try {
            TelegramPollClient.api.getUpdates(url)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        noteServerDate(response)
        var responseToken = botToken
        var responseChat = chatId
        if (response.code() == 401 || response.code() == 403) {
            try {
                refreshCreds()
            } catch (_: Exception) {
            }
            val (freshToken, freshChat, freshGeneration) = credsSnapshot()
            if (freshToken.isNotEmpty() && (freshToken != botToken || freshChat != chatId)) {
                // Respons pertama diganti respons percobaan ulang:
                // tutup badannya dulu (issue #950), kalau tidak
                // koneksi OkHttp bocor pada setiap kejadian ini.
                try { response.errorBody()?.close() } catch (_: Exception) { }
                responseToken = freshToken
                responseChat = freshChat
                responseGeneration = freshGeneration
                val retryOffset = (try { preferencesManager.lastUpdateId } catch (_: Exception) { 0L }) + 1
                val retryUrl = updatesUrl(freshToken, retryOffset, timeoutSec)
                response = try {
                    TelegramPollClient.api.getUpdates(retryUrl)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return false
                }
                noteServerDate(response)
            }
        }
        if (response.code() == 401 || response.code() == 403) {
            try { response.errorBody()?.close() } catch (_: Exception) { }
            val marked = preferencesManager.setCredentialErrorIfCredentialsMatch(
                responseToken,
                responseChat,
                response.code().toString(),
                System.currentTimeMillis()
            )
            if (!marked) return false
            try {
                postAuthFailureReminder(response.code())
            } catch (_: Exception) {
            }
            return false
        }
        if (response.code() == 409) {
            try { response.errorBody()?.close() } catch (_: Exception) { }
            val now409 = android.os.SystemClock.elapsedRealtime()
            val selfConflict = now409 - lastLoopRestartAt < 60_000L
            android.util.Log.w("MonitoringService", "getUpdates conflict: another consumer is polling, backing off")
            commandBackoffUntil = now409 + (if (selfConflict) 60_000L else 300_000L)
            idlePolls = 4
            if (!selfConflict) {
                if (now409 - webhookClearAtElapsed > 10 * 60_000L) {
                    webhookClearAtElapsed = now409
                    serviceScope.launch {
                        try {
                            clearStaleWebhook(responseToken)
                        } catch (_: Exception) {
                        }
                    }
                }
                // Kabari pemilik (issue #847): konflik dari konsumen
                // getUpdates LAIN sebelumnya senyap total — backoff
                // berulang tanpa kabar. Dibatasi sekali per jam
                // seperti pemberitahuan webhook.
                if (now409 - conflictNoticeAtElapsed > 3_600_000L) {
                    conflictNoticeAtElapsed = now409
                    serviceScope.launch {
                        try {
                            sendToTelegram("⚠️ <b>Bot dipakai proses lain.</b> Telegram menolak polling perintah (konflik 409) — kemungkinan token bot yang sama sedang dipakai perangkat/skrip lain. Perintah ke HP ini tertahan selama konflik berlangsung.")
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            return false
        }
        if (response.code() == 429) {
            val retryAfter = try {
                NetworkUtils.parseRetryAfter(response.errorBody()?.string())
            } catch (_: Exception) {
                5L
            }
            android.util.Log.w("MonitoringService", "getUpdates rate limited, backing off ${retryAfter}s")
            commandBackoffUntil = android.os.SystemClock.elapsedRealtime() + retryAfter.coerceIn(1L, 3600L) * 1000L
            NetworkUtils.noteRateLimited(retryAfter)
            return false
        }
        if (response.code() == 400) {
            try {
                val body = response.errorBody()?.string()?.lowercase(java.util.Locale.ROOT).orEmpty()
                if (body.contains("offset")) {
                    offsetFailCount++
                    var backoffMs = 30_000L
                    if (offsetFailCount >= 3) {
                        offsetFailCount = 0
                        backoffMs = 300_000L
                        android.util.Log.w("MonitoringService", "getUpdates offset rejected 3x, keeping confirmed offset and backing off")
                    } else {
                        android.util.Log.w("MonitoringService", "getUpdates offset rejected, backing off without offset reset")
                    }
                    commandBackoffUntil = android.os.SystemClock.elapsedRealtime() + backoffMs
                } else {
                    // 400 non-offset (issue #1634): dulu lolos
                    // tanpa backoff dan tanpa kabar, jadi 400
                    // persisten berumusan lain membuat poll
                    // berputar tiap 10-30 detik selamanya
                    // dalam senyap — satu-satunya keluarga
                    // kegagalan poll tanpa eskalasi. Kini
                    // sejajar keluarga lain: backoff 60 detik,
                    // dan pada kegagalan ke-3 backoff 5 menit
                    // + kabar yang dibatasi sekali per jam
                    // (pola kabar konflik #847).
                    badRequestFailCount++
                    var backoffMs = 60_000L
                    if (badRequestFailCount >= 3) {
                        badRequestFailCount = 0
                        backoffMs = 300_000L
                        val now400 = android.os.SystemClock.elapsedRealtime()
                        if (now400 - badRequestNoticeAtElapsed > 3_600_000L) {
                            badRequestNoticeAtElapsed = now400
                            serviceScope.launch {
                                try {
                                    sendToTelegram("⚠️ <b>Polling perintah ditolak Telegram (400)</b> berulang kali dengan sebab selain offset. Perintah mungkin tertahan; bila berlanjut, periksa token bot dan parameter polling.")
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    android.util.Log.w("MonitoringService", "getUpdates rejected 400 (non-offset), backing off")
                    commandBackoffUntil = android.os.SystemClock.elapsedRealtime() + backoffMs
                }
            } catch (_: Exception) {
            }
            return false
        }
        if (response.code() == 408 || response.code() >= 500) {
            try { response.errorBody()?.close() } catch (_: Exception) { }
            commandBackoffUntil = android.os.SystemClock.elapsedRealtime() + 60_000L
            return false
        }
        if (!response.isSuccessful || response.body()?.ok != true) {
            // Kode HTTP yang tak tertangani cabang mana pun di
            // atas (mis. 404) sampai sini dengan errorBody belum
            // ditutup (issue #950) — tutup sebelum kembali.
            if (!response.isSuccessful) {
                try { response.errorBody()?.close() } catch (_: Exception) { }
                // Kode tak terdaftar adalah anomali sementara
                // (issue #1338): pakai backoff 60 detik yang
                // sama dengan 408/5xx, bukan jeda generik
                // 10-30 detik loop yang memolling terlalu rapat
                // selama server/proxy bermasalah.
                commandBackoffUntil = android.os.SystemClock.elapsedRealtime() + 60_000L
            }
            return false
        }
        offsetFailCount = 0
        // Coretan 400 non-offset ikut direset keberhasilan
        // (issue #1646): tanpa ini tiga kegagalan yang
        // terpisah jauh seumur proses tetap memicu eskalasi
        // "berulang kali", padahal maksud #1634 adalah
        // kegagalan BERURUTAN.
        badRequestFailCount = 0

        val updates = response.body()?.result ?: return false
        // Pelajari username bot sendiri (issue #843) agar sufiks @
        // pada perintah bisa dibandingkan; kegagalan diam saja —
        // dibandingkan lagi pada putaran berikutnya. Sesudah token
        // berganti listener kredensial mengosongkannya (issue #875)
        // sehingga blok ini mengisinya ulang dari token yang aktif.
        // getMe memakai responseToken (issue #1793): token snapshot
        // awal bisa sudah ditolak dan diganti segar oleh jalur
        // retry 401/403 putaran ini. Tulisnya digerbang token yang
        // sama masih tersimpan — getMe token lama yang selesai
        // sesudah listener mengosongkan username tak boleh menulis
        // ulang username bot lama di atas token baru.
        try {
            if (preferencesManager.botUsername.isEmpty() && responseToken.isNotEmpty() &&
                getMeSedangJalan.compareAndSet(false, true)) {
                // Tanpa gerbang in-flight, tiap putaran poll selama
                // getMe pertama menggantung meluncurkan getMe duplikat
                // untuk token yang sama (issue #1807).
                val tokenUntukMe = responseToken
                try {
                    serviceScope.launch {
                        try {
                            val meResp = TelegramClient.api.getMe("https://api.telegram.org/bot$tokenUntukMe/getMe")
                            val uname = try { meResp.body()?.result?.asJsonObject?.get("username")?.asString.orEmpty() } catch (_: Exception) { "" }
                            if (meResp.isSuccessful && meResp.body()?.ok == true && uname.isNotEmpty() &&
                                preferencesManager.botToken == tokenUntukMe) {
                                preferencesManager.botUsername = uname
                            }
                            if (!meResp.isSuccessful) NetworkUtils.tutupBadanError(meResp)
                        } catch (_: Exception) {
                        } finally {
                            getMeSedangJalan.set(false)
                        }
                    }
                } catch (_: Exception) {
                    getMeSedangJalan.set(false)
                }
            }
        } catch (_: Exception) {
        }
        if (updates.isEmpty()) return false
        for (update in updates) {
            val seen = markSeen(handledUpdateIds, update.updateId) { updateOffsetTracker.isPending(it) }
            if (seen) {
                continue
            }
            beginUpdateTrack(update.updateId, responseGeneration, responseToken)
            var offsetDeferred = false
            var delivered = true
            try {
                val callback = update.callbackQuery
                if (callback != null) {
                    offsetDeferred = true
                    dispatchTracked(update.updateId, responseGeneration, "Callback dispatch error") {
                        try {
                            handleCallbackQuery(callback)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Lupakan tanda seen callback (issue
                            // #961): handler menandai seen SEBELUM
                            // eksekusi, jadi tanpa ini pengiriman
                            // ulang update oleh Telegram — yang
                            // memang dipicu forgetSeen level update
                            // di dispatchTracked — dibuang sebagai
                            // duplikat dan tekanan tombol hilang
                            // permanen walau handler gagal.
                            synchronized(handledCallbackIds) { handledCallbackIds.remove(callback.id) }
                            try {
                                sendToTelegram("\u26A0\uFE0F Tombol gagal diproses. Coba lagi atau kirim /help.")
                            } catch (_: Exception) {
                            }
                            throw e
                        }
                    }
                } else if (update.editedMessage == null && update.editedChannelPost == null) {
                    // Pesan suntingan BUKAN perintah baru (issue #829):
                    // rantai fallback lama memasukkan editedMessage ke
                    // dispatch yang sama, jadi menyunting perintah
                    // mutasi dalam jendela segar 15 menit (model tak
                    // memuat edit_date; penjaga umur menilai tanggal
                    // asli) menjalankannya dua kali. Update suntingan
                    // kini dilewati utuh — offset tetap maju lewat
                    // finally pelacak.
                    val message = update.message ?: update.channelPost
                    val msgChatId = message?.chat?.id?.toString().orEmpty()
                    val senderId = message?.from?.id?.toString().orEmpty()
                    // Chat dinilai terhadap kredensial yang MENGHASILKAN
                    // respons ini (responseChat), bukan snapshot awal:
                    // sesudah retry 401/403 batch berasal dari chat
                    // baru (issue #1806).
                    val chatOk = msgChatId.isNotEmpty() && msgChatId == responseChat
                    // Hanya TEKS yang jadi perintah (issue #841):
                    // caption media sebelumnya ikut dieksekusi, jadi
                    // meneruskan foto berketerangan "kunci"/"hilang"
                    // ke chat bot mengunci HP / menyalakan mode
                    // hilang tanpa ada yang mengetik perintah. Alur
                    // pulihkan membaca message.document/text langsung
                    // dan tidak bergantung caption.
                    val rawText = message?.text?.trim().orEmpty().replace(UNICODE_SEP_REGEX) { m ->
                        when (m.value) {
                            "\uFF1A" -> ":"
                            "\u060C" -> ","
                            else -> " "
                        }
                    }.replace(ZERO_WIDTH_REGEX, "")
                    val headArg = rawText.split(CMD_SPLIT_REGEX, limit = 2)
                    val head = headArg.getOrNull(0).orEmpty()
                    // Perintah beralamat @BotLain bukan untuk bot ini
                    // (issue #843): sufiks sebelumnya dibuang buta,
                    // jadi "/photo@BotLain" ikut dieksekusi. Bila
                    // username sendiri belum dipelajari, perilaku lama
                    // dipertahankan agar pemasangan lama tak patah.
                    val atSuffix = if (head.contains("@")) head.substringAfter("@") else ""
                    val ownUsername = try { preferencesManager.botUsername } catch (_: Exception) { "" }
                    val forOtherBot = atSuffix.isNotEmpty() && ownUsername.isNotEmpty() &&
                        !atSuffix.equals(ownUsername, ignoreCase = true)
                    // Tanda baca ekor kalimat pada kepala slash dibuang
                    // (issue #882): "/lock." sebelumnya tak cocok tabel
                    // perintah dan hanya memicu saran, sedangkan jalur
                    // alias mengeksekusi "/kunci." karena tokenize
                    // membuang tanda baca. Nama perintah hanya berisi
                    // huruf, jadi pemangkasan ini tak mengubah perintah
                    // sah mana pun.
                    val command = if (forOtherBot) "" else head.substringBefore("@").lowercase(java.util.Locale.ROOT).trimEnd('.', ',', '!', '?', ';', ':')
                    // Argumen diruntuhkan spasi gandanya
                    // (issue #1445): handler pencocokan-persis
                    // (/notify, /patrol, /night, /camera)
                    // membandingkan seluruh string, jadi
                    // "/patrol  on" dari dikte/tempel dulu
                    // jatuh ke balasan cara pakai.
                    val arg = headArg.getOrNull(1)?.replace(CMD_SPLIT_REGEX, " ")?.trim().orEmpty()
                    val loginOnly = command == "/login" || (command == "/start" && arg.isEmpty())
                    if (loginOnly) {
                        val accessPin = try { preferencesManager.accessPin } catch (_: Exception) { "" }
                        offsetDeferred = true
                        val loginJobBaru = dispatchTracked(update.updateId, responseGeneration, "Login dispatch error") {
                            // Login diserialkan antar-login saja
                            // (issue #943): kunci perintah & kontrol
                            // tidak lagi dipegang selama rangkaian
                            // jaringan login — adopsi mengambilnya
                            // sebentar di dalam handler.
                            val kirimanLogin = mutableListOf<suspend () -> Unit>()
                            loginLock.withLock {
                                handleOwnerLogin(command, arg, senderId, msgChatId, message?.messageId ?: 0L, accessPin, kirimanLogin)
                            }
                            // Kiriman jaringan login dijalankan
                            // SESUDAH kunci lepas (issue #1339),
                            // dalam urutan keputusan handler.
                            for (kirim in kirimanLogin) {
                                try { kirim() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                            }
                        }
                        synchronized(loginJobPerPengirim) {
                            loginJobPerPengirim.entries.removeAll { it.value.isCompleted }
                            if (senderId.isNotEmpty()) loginJobPerPengirim[senderId] = loginJobBaru
                            while (loginJobPerPengirim.size > 32) {
                                val tertua = loginJobPerPengirim.keys.firstOrNull() ?: break
                                loginJobPerPengirim.remove(tertua)
                            }
                        }
                        continue
                    }
                    if (command == "/start" && arg.isNotEmpty()) {
                        val accessPin = try { preferencesManager.accessPin } catch (_: Exception) { "" }
                        if (cachedOwnerId == 0L && senderId.isNotEmpty() && msgChatId == senderId && accessPin.isNotEmpty()) {
                            // Kirim diluncurkan, bukan sebaris
                            // (issue #1845): loop batch tak
                            // menahan dispatch update berikutnya
                            // di balik callTimeout jaringan.
                            serviceScope.launch {
                                sendDirect(senderId, "\uD83D\uDD11 PIN akses aktif. Kirim /login <PIN> untuk masuk.")
                            }
                            offsetDeferred = true
                            finishUpdateTrack(update.updateId, responseGeneration, true)
                            continue
                        }
                    }
                    val loginJobSnapshot = if (senderId.isEmpty()) null else synchronized(loginJobPerPengirim) { loginJobPerPengirim[senderId] }
                    val followsLogin = loginJobSnapshot != null && !loginJobSnapshot.isCompleted
                    if (!followsLogin && awaitingOwnerLogin() && command.startsWith("/") && command != "/login" && command != "/start") {
                        val hintTarget = senderId.ifEmpty { msgChatId }
                        val hintNow = android.os.SystemClock.elapsedRealtime()
                        if (claimHintSlot("login:$hintTarget", hintNow)) {
                            // Diluncurkan juga (issue #1845);
                            // teks petunjuk dibentuk di titik
                            // keputusan, kirimnya asinkron.
                            val teksPetunjuk = loginHintText()
                            serviceScope.launch {
                                sendDirect(hintTarget, teksPetunjuk)
                            }
                        }
                        offsetDeferred = true
                        finishUpdateTrack(update.updateId, responseGeneration, true)
                        continue
                    }
                    // Gerbang blok pairing juga menilai chat
                    // respons (issue #1818, sisa #1806): snapshot
                    // awal putaran di sini menelan pairing sah
                    // pada batch pasca-retry.
                    if (senderId.isNotEmpty() && msgChatId == senderId && senderId != responseChat && command == "/start" && arg.isNotEmpty()) {
                        // Kunci pairing PERSISTEN dinilai lebih
                        // dulu (issue #2246, pola #1251): restart
                        // proses mengosongkan kunci memori, tetapi
                        // kunci jam ganda di prefs tetap berlaku.
                        val pairTerkunciPersisten = try {
                            com.redeye.parentalmonitor.utils.RestorePinGate.locked(
                                try { preferencesManager.pairGlobalLockoutUntil } catch (_: Exception) { 0L },
                                System.currentTimeMillis(),
                                try { preferencesManager.pairGlobalLockoutElapsedStart } catch (_: Exception) { 0L },
                                android.os.SystemClock.elapsedRealtime(),
                                PAIR_LOCK_MS
                            )
                        } catch (_: Exception) { false }
                        if (!pairTerkunciPersisten) restorePairBudgetIfNeeded(System.currentTimeMillis())
                        if (cachedOwnerId == 0L && !pairTerkunciPersisten && android.os.SystemClock.elapsedRealtime() >= pairGlobalLockoutUntil.get()) {
                            val nowPair = android.os.SystemClock.elapsedRealtime()
                            val lastPair = try { pairAttemptAt[senderId] ?: 0L } catch (_: Exception) { 0L }
                            if (nowPair - lastPair >= 30_000L) {
                                try {
                                    pruneStampMap(pairAttemptAt, nowPair, 30_000L)
                                    pairAttemptAt[senderId] = nowPair
                                } catch (_: Exception) {
                                }
                                val startTokens = arg.split(CMD_SPLIT_REGEX).filter { it.isNotEmpty() }
                                var startChat = startTokens.getOrNull(0).orEmpty()
                                var startCode = startTokens.getOrNull(1).orEmpty()
                                if (startCode.isEmpty()) {
                                    val sep = startChat.lastIndexOf('_')
                                    if (sep > 0) {
                                        startCode = startChat.substring(sep + 1)
                                        startChat = startChat.substring(0, sep)
                                    }
                                }
                                val pairCode = try { preferencesManager.currentOwnerPairCode() } catch (_: Exception) { "" }
                                if (startChat == responseChat && pairCode.isNotEmpty() && startCode == pairCode) {
                                    val learned = rememberOwner(senderId.toLongOrNull() ?: 0L)
                                    if (learned) {
                                        try { preferencesManager.clearOwnerPairCodeSync() } catch (_: Exception) { }
                                        try { pairAttemptAt.remove(senderId) } catch (_: Exception) { }
                                        try { pairGlobalFails.set(0) } catch (_: Exception) { }
                                        // Anggaran + kunci pairing ikut
                                        // dibersihkan (issue #2246, pola
                                        // sukses /login): anggaran lama
                                        // tak boleh bangkit lagi.
                                        try { pairGlobalLastWall.set(0L) } catch (_: Exception) { }
                                        try { preferencesManager.pairFailBudget = "" } catch (_: Exception) { }
                                        try { preferencesManager.setPairGlobalLockout(0L, 0L) } catch (_: Exception) { }
                                        // Audit 2307: seperti sukses /login —
                                        // layanan yang hidup pra-login hanya
                                        // menjalankan poll perintah.
                                        startCollectionLoopsIfNeeded()
                                        // Pendaftaran perintah diluncurkan
                                        // (issue #1861): dua panggilan
                                        // setMyCommands tak lagi menahan
                                        // dispatch sisa batch. Fungsi ini
                                        // menjaga dirinya sendiri penuh
                                        // (kegagalan tercatat + log), dan
                                        // gerbang hash-nya membaca pemilik
                                        // yang barusan dipersist di atas.
                                        serviceScope.launch {
                                            registerBotCommands()
                                        }
                                        // Notis diluncurkan (issue #1845);
                                        // mutasi keadaan di atasnya
                                        // tetap sebaris berurutan
                                        // seperti semula.
                                        serviceScope.launch {
                                            sendToTelegram("Pemilik tertaut via /start.")
                                        }
                                    }
                                } else {
                                    if (startChat == responseChat && pairCode.isNotEmpty()) {
                                        try {
                                            // Anggaran pairing ikut menua
                                            // (issue #2330).
                                            val capPair = pairGlobalLastWall.get()
                                            if (capPair > 0L && System.currentTimeMillis() - capPair >= PAIR_LOCK_MS) {
                                                pairGlobalFails.set(0)
                                            }
                                            val gagalPair = pairGlobalFails.incrementAndGet()
                                            pairGlobalLastWall.set(System.currentTimeMillis())
                                            persistPairBudget()
                                            if (gagalPair >= PAIR_GLOBAL_MAX_FAILS) {
                                                // Kunci persisten ditulis SEBELUM anggaran
                                                // direset (issue #2274): urutan lama
                                                // mem-persist g=0 dulu, baru menulis kunci
                                                // — mati proses / gagal tulis di celah itu
                                                // menghilangkan kunci 1 jam sedangkan
                                                // anggaran sudah 0, sehingga restart
                                                // memberi 10 tebakan segar. setPairGlobalLockout
                                                // menelan gagal di dalamnya, jadi tulis
                                                // diverifikasi lewat baca-balik: anggaran
                                                // hanya direset bila kunci benar-benar
                                                // tertulis (persist-ulang sesudah penolan,
                                                // issue #2246 pola #1295, tetap terjaga);
                                                // bila tidak, anggaran tetap >= ambang
                                                // sehingga tebakan salah berikut mencoba
                                                // mengunci lagi.
                                                val awalKunciPair = android.os.SystemClock.elapsedRealtime()
                                                val kunciPairSampai = System.currentTimeMillis() + PAIR_LOCK_MS
                                                pairGlobalLockoutUntil.set(awalKunciPair + PAIR_LOCK_MS)
                                                try { preferencesManager.setPairGlobalLockout(kunciPairSampai, awalKunciPair) } catch (_: Exception) { }
                                                val kunciPairTertulis = try { preferencesManager.pairGlobalLockoutUntil } catch (_: Exception) { 0L }
                                                if (kunciPairTertulis == kunciPairSampai) {
                                                    pairGlobalFails.set(0)
                                                    persistPairBudget()
                                                } else {
                                                    android.util.Log.e("MonitoringService", "Pair lockout persist failed, keeping fail budget so next wrong guess re-locks")
                                                }
                                            }
                                        } catch (_: Exception) {
                                        }
                                    }
                                    if (startChat == responseChat) {
                                        // Diluncurkan (issue #1845).
                                        serviceScope.launch {
                                            sendPairHint(senderId)
                                        }
                                    }
                                }
                            }
                        } else if (cachedOwnerId != 0L && senderId != cachedOwnerId.toString()) {
                            val nowNotice = android.os.SystemClock.elapsedRealtime()
                            if (nowNotice >= pairNoticeAt.get()) {
                                pairNoticeAt.set(nowNotice + PAIR_NOTICE_COOLDOWN_MS)
                                // Diluncurkan (issue #1845);
                                // cap jeda di atas tetap sebaris.
                                serviceScope.launch {
                                    sendToTelegram("\u26A0\uFE0F Pemasangan diabaikan: pemilik sudah tertaut.")
                                }
                            }
                        }
                    }
                    val ownerOk = isOwner(senderId)
                    if (chatOk || ownerOk || followsLogin) {
                        val rawAliasInput = if (command.startsWith("/")) {
                            resolveAliasInput(command, arg) ?: if (command == "/screenshot" || command == "/photo") {
                                if (arg.isEmpty()) command else "$command $arg"
                            } else {
                                null
                            }
                        } else {
                            null
                        }
                        // Veto berlaku juga untuk nama slash RESMI yang
                        // bukan kunci alias (issue #840): sebelumnya
                        // "/lock jangan" lolos tanpa veto karena
                        // rawAliasInput-nya null, sementara "/kunci
                        // jangan" tertahan. Target kanonisnya perintah
                        // itu sendiri; penjaga di isVetoedText (formulir
                        // SMS, "/restore batal", target baca-saja)
                        // tetap berlaku lewat aliasInput ini.
                        val slashVetoed = command.startsWith("/") && try {
                            IntentParser.isVetoedText(
                                command.substring(1) + (if (arg.isEmpty()) "" else " $arg"),
                                rawAliasInput ?: (command + if (arg.isEmpty()) "" else " $arg")
                            )
                        } catch (_: Exception) {
                            false
                        }
                        val aliasInput = if (slashVetoed) null else rawAliasInput
                        val intentInput = if (!command.startsWith("/") && !forOtherBot) {
                            try { IntentParser.intentOrAlias(rawText, resolveAliasInput(command, arg)) } catch (_: Exception) { null }
                        } else {
                            null
                        }
                        val effective = (aliasInput ?: intentInput)?.substringBefore(" ") ?: command
                        val control = effective in CONTROL_COMMANDS
                        val isPrivate = msgChatId.isNotEmpty() && msgChatId == senderId
                        val messageDate = message?.date ?: 0L
                        val lock = if (control) controlLock else commandLock
                        offsetDeferred = true
                        dispatchTracked(update.updateId, responseGeneration, "Command dispatch error") {
                            var adoptionDoneSec = 0L
                            var followFailedSilently = false
                            var followTimedOut = false
                            if (followsLogin && !control) {
                                kotlinx.coroutines.withTimeoutOrNull(ADOPTION_WAIT_DEADLINE_MS) { loginJobSnapshot?.join() }
                                if (loginJobSnapshot?.isCompleted != true) {
                                    followTimedOut = true
                                    android.util.Log.w("MonitoringService", "Perintah pengikut ditolak: join login melewati tenggat tunggu adopsi")
                                    try { sendDirect(senderId, "\u23F3\uFE0F Perintah ditolak: login belum selesai terlalu lama. Pastikan /login berhasil, lalu kirim perintah lagi.") } catch (_: Exception) { }
                                } else if (loginJobSnapshot?.isCompleted == true && isOwner(senderId)) {
                                    adoptionDoneSec = serverNowSec()
                                } else if (!ownerOk && loginJobSnapshot?.isCompleted == true && !isOwner(senderId) &&
                                    (effective in MUTATING_COMMANDS || effective in SENSITIVE_COMMANDS)) {
                                    followFailedSilently = true
                                    android.util.Log.w("MonitoringService", "Perintah pengikut dilewati diam-diam: login yang diikuti selesai tanpa adopsi (kegagalan sudah diberitahukan oleh jalur login)")
                                }
                            }
                            var adoptionRejected = false
                            val adoptionWait = followsLogin && control && !ownerOk
                            if (adoptionWait) {
                                synchronized(adoptionGateLock) { adoptionWaiters.add(update.updateId to senderId) }
                            }
                            try {
                                if (adoptionWait) {
                                    val waitDeadline = android.os.SystemClock.elapsedRealtime() + ADOPTION_WAIT_DEADLINE_MS
                                    var tungguMs = 50L
                                    while (true) {
                                        val loginPending = loginJobSnapshot?.isActive == true && !isOwner(senderId)
                                        val myTurn = synchronized(adoptionGateLock) { adoptionWaiters.firstOrNull()?.first == update.updateId }
                                        if (!loginPending && myTurn) break
                                        if (android.os.SystemClock.elapsedRealtime() >= waitDeadline) {
                                            adoptionRejected = true
                                            break
                                        }
                                        delay(tungguMs)
                                        tungguMs = minOf(tungguMs * 2, 500L)
                                    }
                                    if (adoptionRejected && isOwner(senderId) &&
                                        synchronized(adoptionGateLock) { adoptionWaiters.firstOrNull()?.first == update.updateId }) {
                                        adoptionRejected = false
                                    }
                                    if (!adoptionRejected && loginJobSnapshot?.isCompleted == true && isOwner(senderId)) {
                                        adoptionDoneSec = serverNowSec()
                                    }
                                    if (!adoptionRejected && !isOwner(senderId) && loginJobSnapshot?.isCompleted == true) {
                                        followFailedSilently = true
                                        android.util.Log.w("MonitoringService", "Perintah kontrol dilewati diam-diam: login yang diikuti selesai tanpa adopsi (kegagalan sudah diberitahukan oleh jalur login)")
                                    }
                                    if (adoptionRejected) {
                                        if (isOwner(senderId)) {
                                            android.util.Log.w("MonitoringService", "Perintah kontrol ditolak: tenggat tunggu habis di antrean sesama penunggu adopsi")
                                            try { sendDirect(senderId, "\u23F3\uFE0F Perintah ditolak: antrean perintah sesudah login terlalu lama. Login sebenarnya sudah berhasil — kirim perintah lagi.") } catch (_: Exception) { }
                                        } else {
                                            android.util.Log.w("MonitoringService", "Perintah kontrol ditolak: adopsi login melewati tenggat tunggu")
                                            try { sendDirect(senderId, "\u23F3\uFE0F Perintah ditolak: login belum selesai terlalu lama. Pastikan /login berhasil, lalu kirim perintah lagi.") } catch (_: Exception) { }
                                        }
                                    }
                                }
                                if (control && !adoptionWait && !followFailedSilently && !followTimedOut) {
                                    val courtesyDeadline = android.os.SystemClock.elapsedRealtime() + ADOPTION_WAIT_DEADLINE_MS
                                    val courtesyStartMs = android.os.SystemClock.elapsedRealtime()
                                    var courtesyWaited = false
                                    var tungguMs = 50L
                                    while (synchronized(adoptionGateLock) { adoptionWaiters.any { it.second == senderId && it.first < update.updateId } }) {
                                        courtesyWaited = true
                                        if (android.os.SystemClock.elapsedRealtime() >= courtesyDeadline) {
                                            android.util.Log.w("MonitoringService", "Perintah kontrol owner mendahului penunggu adopsi lama sesudah tenggat kesopanan gerbang")
                                            break
                                        }
                                        delay(tungguMs)
                                        tungguMs = minOf(tungguMs * 2, 500L)
                                    }
                                    if (courtesyWaited && ownerOk && isOwner(senderId)) {
                                        val waitedSec = (android.os.SystemClock.elapsedRealtime() - courtesyStartMs) / 1000L
                                        adoptionDoneSec = if (messageDate > 0L) {
                                            minOf(messageDate + waitedSec, serverNowSec())
                                        } else {
                                            serverNowSec()
                                        }
                                    }
                                }
                                if (!adoptionRejected && !followFailedSilently && !followTimedOut) {
                                    // Fase 1 (issue #1921): keadaan bersama
                                    // (restore + konsumsi input tertunda) tetap
                                    // serial di kunci kelas seperti semula; yang
                                    // direncanakan di sini lalu dijalankan di
                                    // fase 2 pada jalur sesuai kelas perintah.
                                    var ownerNow = false
                                    var rencanaInput: String? = null
                                    var rencanaPrivat = false
                                    var rencanaSaran: Pair<String, String>? = null
                                    lock.withLock {
                                        ownerNow = isOwner(senderId)
                                        val privateNow = ownerNow && isPrivate
                                        val restoreHandled = privateNow && message != null && handleRestoreIncoming(message, msgChatId)
                                        if (!restoreHandled) {
                                            val hasilInput = consumePendingInput(rawText, messageDate, ownerNow, chatOk, senderId, isPrivate, msgChatId, adoptionDoneSec)
                                            val balasAngka = hasilInput.first
                                            // Jawaban prompt perintah laporan
                                            // direncanakan, bukan dieksekusi
                                            // bersarang di fase 1 (issue
                                            // #2371): fase 2 memilih
                                            // queryLock untuk QUERY_COMMANDS
                                            // seperti jalur perintah biasa.
                                            if (hasilInput.second != null) {
                                                rencanaInput = hasilInput.second
                                                rencanaPrivat = isPrivate
                                            }
                                            if (!balasAngka && command.startsWith("/")) {
                                                if (!slashVetoed) {
                                                    rencanaInput = aliasInput ?: if (arg.isEmpty()) command else "$command $arg"
                                                    rencanaPrivat = isPrivate
                                                }
                                            } else if (!balasAngka) {
                                                if (aliasInput != null && privateNow) {
                                                    rencanaInput = aliasInput
                                                    rencanaPrivat = true
                                                } else if (intentInput != null && privateNow) {
                                                    rencanaInput = intentInput
                                                    rencanaPrivat = true
                                                } else if (privateNow) {
                                                    // Dua perintah satu pesan
                                                    // (issue #844): jangan
                                                    // gugur senyap — sarankan
                                                    // kirim terpisah. Tiap
                                                    // sisi diselesaikan lewat
                                                    // pipa pesan tunggal;
                                                    // sisi tak dikenal atau
                                                    // ter-veto membatalkan
                                                    // saran.
                                                    val sides = try { IntentParser.multiIntentSides(rawText) } catch (_: Exception) { null }
                                                    val leftCmd = sides?.let { resolveNaturalSide(it.first) }
                                                    val rightCmd = sides?.let { resolveNaturalSide(it.second) }
                                                    if (leftCmd != null && rightCmd != null && leftCmd != rightCmd) {
                                                        rencanaSaran = leftCmd to rightCmd
                                                    }
                                                }
                                            }
                                        }
                                        Unit
                                    }
                                    // Fase 2: handler berjalan di jalurnya.
                                    // Laporan baca-saja berat (QUERY_COMMANDS) di
                                    // queryLock; kontrol tetap di controlLock;
                                    // sisanya di commandLock seperti semula.
                                    val inputEksekusi = rencanaInput
                                    if (inputEksekusi != null) {
                                        val jalur = if (control) controlLock else if (inputEksekusi.substringBefore(" ") in QUERY_COMMANDS) queryLock else commandLock
                                        jalur.withLock {
                                            handleTelegramCommand(inputEksekusi, messageDate, ownerNow, chatOk, senderId = senderId, privateChat = rencanaPrivat, adoptionDoneSec = adoptionDoneSec, messageId = message?.messageId ?: 0L)
                                        }
                                    } else if (rencanaSaran != null) {
                                        val (kiriSaran, kananSaran) = rencanaSaran!!
                                        try {
                                            sendToTelegram("Kirim satu-satu ya 🙏 Pesan tadi terbaca dua perintah: <b>$kiriSaran</b> dan <b>$kananSaran</b>. Kirim terpisah agar dua-duanya jalan.")
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            } finally {
                                if (adoptionWait) {
                                    synchronized(adoptionGateLock) { adoptionWaiters.removeAll { it.first == update.updateId } }
                                }
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                delivered = false
                throw e
            } catch (e: Exception) {
                delivered = false
                android.util.Log.e("MonitoringService", "Update dispatch error: ${redactToken(e.message)}")
            } finally {
                if (!offsetDeferred) {
                    if (!delivered) forgetSeen(update.updateId)
                    finishUpdateTrack(update.updateId, responseGeneration, delivered)
                }
            }
        }
        return true
    }

    private val updateOffsetTracker = com.redeye.parentalmonitor.utils.UpdateOffsetTracker()

    private fun dispatchTracked(updateId: Long, generation: Long, logTag: String, block: suspend () -> Unit): kotlinx.coroutines.Job {
        return serviceScope.launch {
            var handled = false
            try {
                block()
                handled = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("MonitoringService", "$logTag: ${redactToken(e.message)}")
            } finally {
                if (!handled) forgetSeen(updateId)
                finishUpdateTrack(updateId, generation, handled)
            }
        }
    }


    // Hash token yang mengambil tiap update (issue #877): finish
    // membedakan generasi naik karena migrasi chat (token sama —
    // aliran update tetap milik bot yang sama) dari pergantian
    // token (aliran berbeda, konfirmasi lama memang harus gugur).
    // Sidik token = SHA-256, BUKAN hashCode() 32-bit (issue #900):
    // tabrakan hash pada pergantian token sungguhan akan terbaca
    // "token sama" dan mengonfirmasi offset milik bot lama.
    private val updateTokenHashes = java.util.Collections.synchronizedMap(HashMap<Long, String>())

    // Cache sidik token (issue #1778): beginUpdateTrack dulu
    // mendekripsi token dari prefs + menghitung SHA-256 pada
    // SETIAP update (s.d. 50x per batch poll), padahal token
    // hanya berubah saat kredensial berganti. Kini loop poll
    // meneruskan token snapshot-nya (responseToken, yang memang
    // pasangan responseGeneration) dan hash dihitung sekali per
    // nilai token. Pasangan (token, hash) disimpan sebagai SATU
    // referensi Pair atomik (issue #1792): dua field terpisah
    // bisa tercampur di sela pergantian token — nilai baru
    // berpasangan hash lama — sehingga finishUpdateTrack
    // membaca pergantian token sebagai "token sama"; disiplin
    // yang sama seperti hasNetwork (issue #1099).
    @Volatile
    private var sidikTokenPasangan: Pair<String, String>? = null

    private fun sidikToken(token: String): String {
        val pasangan = sidikTokenPasangan
        if (pasangan != null && pasangan.first == token) return pasangan.second
        val hash = com.redeye.parentalmonitor.utils.Sha256Hex.hex(token)
        sidikTokenPasangan = token to hash
        return hash
    }

    private fun beginUpdateTrack(updateId: Long, generation: Long, token: String) {
        updateOffsetTracker.begin(updateId, generation)
        try { updateTokenHashes[updateId] = sidikToken(token) } catch (_: Exception) { }
    }

    private fun finishUpdateTrack(updateId: Long, generation: Long, delivered: Boolean) {
        val tokenHashAtBegin = try { synchronized(updateTokenHashes) { updateTokenHashes.remove(updateId) } } catch (_: Exception) { null }
        val currentGeneration = try { preferencesManager.credentialGeneration } catch (_: Exception) { -1L }
        if (generation != currentGeneration) {
            // Generasi naik di tengah dispatch (issue #877): migrasi
            // grup ke supergrup lewat setChatIdIfCurrentSync menaikkan
            // generasi TANPA mengganti token dan tanpa mereset
            // offset, jadi membuang konfirmasi di sini membuat
            // perintah yang sudah jalan terkirim ulang sesudah
            // restart dan dieksekusi dua kali. Bila token terbukti
            // sama, tag ulang entri ke generasi kini dan selesaikan
            // seperti biasa; pergantian token tetap membuangnya.
            val tokenSame = tokenHashAtBegin != null && try { tokenHashAtBegin == sidikToken(preferencesManager.botToken) } catch (_: Exception) { false }
            if (tokenSame) {
                updateOffsetTracker.forget(updateId, generation)
                updateOffsetTracker.begin(updateId, currentGeneration)
                updateOffsetTracker.finish(updateId, currentGeneration, delivered)?.let { persistUpdateOffset(it, currentGeneration) }
            } else {
                updateOffsetTracker.forget(updateId, generation)
            }
            return
        }
        updateOffsetTracker.finish(updateId, generation, delivered)?.let { persistUpdateOffset(it, generation) }
    }

    private fun persistUpdateOffset(updateId: Long, generation: Long) {
        synchronized(offsetPersistLock) {
            try {
                if (updateId > preferencesManager.lastUpdateId) {
                    val applied = preferencesManager.setLastUpdateIdIfGenerationSync(updateId, generation)
                    if (!applied) {
                        val generationNow = try { preferencesManager.credentialGeneration } catch (_: Exception) { -1L }
                        if (generationNow == generation && preferencesManager.lastUpdateId < updateId) {
                            commandBackoffUntil = maxOf(commandBackoffUntil, android.os.SystemClock.elapsedRealtime() + 60_000L)
                            android.util.Log.w("MonitoringService", "offset persist not sticking, backing off polling")
                        }
                    }
                }
                Unit
            } catch (_: Exception) {
                try {
                    commandBackoffUntil = maxOf(commandBackoffUntil, android.os.SystemClock.elapsedRealtime() + 60_000L)
                } catch (_: Exception) {
                }
                android.util.Log.w("MonitoringService", "offset persist failed")
            }
        }
    }

    private suspend fun handleCallbackQuery(query: com.redeye.parentalmonitor.network.TelegramCallbackQuery) {
        val sender = query.from?.id?.toString() ?: run {
            try { answerCallback(query.id) } catch (_: Exception) { }
            return
        }
        val chatId = try { preferencesManager.chatId } catch (_: Exception) { "" }
        val originChat = try { query.message?.chat?.id?.toString().orEmpty() } catch (_: Exception) { "" }
        val ownerOk = isOwner(sender)
        // Tiga jawaban penolakan ini dibungkus try seperti
        // semua situs answerCallback lain (issue #2157):
        // panggilan jaringan yang melempar tak boleh lolos
        // ke dispatchTracked — update ditandai tak terkirim
        // dan Telegram mengirim ulang callback yang sudah
        // ditolak otorisasi, berulang.
        if (cachedAccessPinActive && cachedOwnerId == 0L && !ownerOk) {
            try { answerCallback(query.id) } catch (_: Exception) { }
            return
        }
        if (sender != chatId && originChat != chatId && !ownerOk) {
            try { answerCallback(query.id) } catch (_: Exception) { }
            return
        }
        if ((chatId.startsWith("-") || originChat.startsWith("-")) && !ownerOk && cachedOwnerId != 0L) {
            try { answerCallback(query.id) } catch (_: Exception) { }
            return
        }
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            try { answerCallback(query.id) } catch (_: Exception) { }
            val noticeKey = "authblock:$sender"
            val noticeNow = android.os.SystemClock.elapsedRealtime()
            if (claimHintSlot(noticeKey, noticeNow)) {
                try {
                    if (messageQueue.addMessage("⚠️ Sebuah tombol menu ditekan saat kredensial bot sedang diblokir (token ditolak Telegram), jadi tombol itu tidak dijalankan. Tunggu sampai blokir berakhir (maks ±30 menit sejak token ditolak), lalu tekan lagi.")) {
                        MessageScheduler.scheduleMessageSend(this)
                    }
                } catch (_: Exception) {
                }
            }
            return
        }
        val dupCallback = markSeen(handledCallbackIds, query.id)
        try { answerCallback(query.id) } catch (_: Exception) { }
        if (dupCallback) return
        val aksi = com.redeye.parentalmonitor.utils.MenuCallback.parse(query.data.orEmpty()) ?: return
        if (aksi is com.redeye.parentalmonitor.utils.MenuCallback.Navigate) {
            if (!ownerOk) return
            val layar = menuScreen(aksi.view)
            val pesanId = try { query.message?.messageId ?: 0L } catch (_: Exception) { 0L }
            if (aksi.editInPlace && pesanId > 0L) {
                val targetChat = originChat.ifEmpty { chatId }
                if (editMenuMessage(targetChat, pesanId, layar)) return
            }
            // Fallback menu ke chat asal (issue #2358):
            // tanpa pengalih, pesan baru mendarat/terantre
            // ke chat terkonfigurasi, bukan chat menu.
            val pegangMenu = !originChat.startsWith("-") && klaimOverridePrivat(originChat)
            try {
                sendToTelegram(layar.text, layar.markup)
            } finally {
                if (pegangMenu) lepasOverridePrivat()
            }
            return
        }
        if (aksi is com.redeye.parentalmonitor.utils.MenuCallback.Refresh) {
            if (!ownerOk) return
            val pesanId = try { query.message?.messageId ?: 0L } catch (_: Exception) { 0L }
            if (pesanId <= 0L) return
            val targetChat = originChat.ifEmpty { chatId }
            // Laporan Segarkan sensitif (issue #2358):
            // cabang ini dulu tak memegang pengalih chat
            // privat, jadi fallback edit-gagal mengirim/
            // mengantre isi laporan ke chat terkonfigurasi
            // (grup). Pegang pengalih ke chat asal menu
            // selama laporan dibuat + dikirim.
            val pegangSegarkan = !targetChat.startsWith("-") && klaimOverridePrivat(targetChat)
            try {
            queryLock.withLock {
                val teks = when (aksi.command) {
                    "status" -> statusReportText()
                    "battery" -> batteryReportText()
                    "storage" -> storageReportText()
                    "location" -> locationReportText()
                    "lastcalls" -> lastCallsReportText()
                    "lastsms" -> lastSmsReportText()
                    "lastnotify" -> lastNotifReportText()
                    "track" -> jejakReportText()
                    "screentime" -> screenTimeFull(aksi.arg ?: 24)
                    "uptime" -> uptimeReportText()
                    else -> null
                }
                if (teks != null) {
                    // Edit gagal (gerbang edit/gangguan) tidak
                    // boleh diam: jatuh ke pesan baru seperti
                    // cabang Navigate (issue #1937).
                    val markup = markupSegarkan(aksi.command, aksi.arg)
                    if (!editTextMessage(targetChat, pesanId, teks, markup)) {
                        sendToTelegram(teks, markup)
                    }
                }
            }
            } finally {
                if (pegangSegarkan) lepasOverridePrivat()
            }
            return
        }
        val jepret = aksi as? com.redeye.parentalmonitor.utils.MenuCallback.JepretUlang
        if (jepret != null) {
            if (!ownerOk) return
            val pesanId = try { query.message?.messageId ?: 0L } catch (_: Exception) { 0L }
            if (pesanId <= 0L) return
            val targetChat = originChat.ifEmpty { chatId }
            val target = targetChat to pesanId
            when (jepret.mode) {
                "s" -> captureAndSendScreenshot(targetChat, target)
                "f" -> captureAndSendPhoto(reportResult = true, chatTujuan = targetChat, refotoTarget = target, lensaPaksa = android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT)
                else -> captureAndSendPhoto(reportResult = true, chatTujuan = targetChat, refotoTarget = target, lensaPaksa = android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK)
            }
            return
        }
        val lahirAt = try {
            query.message?.date ?: 0L
        } catch (_: Exception) {
            0L
        }
        val idPesan = try { query.message?.messageId ?: 0L } catch (_: Exception) { 0L }
        val pressedAt = jangkarMenuSec(lahirAt, originChat.ifEmpty { chatId }, idPesan)
        if (aksi is com.redeye.parentalmonitor.utils.MenuCallback.AskInput) {
            if (!ownerOk) return
            if (pressedAt <= 0L || serverNowSec() - pressedAt > MUTATING_MAX_AGE_SEC) {
                sendToTelegram("\u231B Menu kedaluwarsa, ini yang baru.", mainMenu())
                return
            }
            // Tanpa controlLock (issue #944, sisa inversi
            // prioritas #914): armInput mengirim prompt lewat
            // jaringan — menahannya di kunci kontrol menahan
            // /lock & /stop. State prompt sendiri sudah dijaga
            // inputLock di dalam armInput, dan jalur teks
            // memanggilnya tanpa kunci kontrol juga.
            armInput("/" + aksi.command, aksi.view, originChat)
            return
        }
        val toggle = aksi as? com.redeye.parentalmonitor.utils.MenuCallback.Toggle
        val command = if (toggle != null) {
            if (!ownerOk) return
            val kini = toggleState(toggle.key) ?: return
            toggleCommand(toggle.key, !kini) ?: return
        } else {
            // Cek owner eksplisit (issue #2144): semua cabang
            // saudara (Navigate/Refresh/JepretUlang/AskInput/
            // Toggle) menolak non-owner di titik ini; cabang
            // Run tak boleh hanya bersandar pada gerbang awal
            // yang bersyarat PIN/owner tertaut.
            if (!ownerOk) return
            "/" + (aksi as com.redeye.parentalmonitor.utils.MenuCallback.Run).command
        }
        val originOk = originChat.isNotEmpty() && originChat == chatId
        val gateCommand = command.substringBefore(" ")
        if (gateCommand in MUTATING_COMMANDS || gateCommand in SENSITIVE_COMMANDS) {
            if (pressedAt <= 0L || serverNowSec() - pressedAt > MUTATING_MAX_AGE_SEC) {
                if (ownerOk) sendToTelegram("\u231B Menu kedaluwarsa, ini yang baru.", mainMenu())
                return
            }
        }
        // Pilihan kunci meniru jalur teks (issue #914): dulu
        // SEMUA tombol dieksekusi di controlLock sehingga kerja
        // tombol yang panjang (/location, /recover, /cleanup)
        // menahan /lock & /stop dari teks di belakangnya —
        // prioritas terbalik. Kini hanya perintah kontrol yang
        // memakai controlLock; sisanya commandLock seperti teks.
        // Tombol jalankan laporan baca-saja ikut queryLock
        // (issue #1921); saklar tetap di commandLock karena
        // perhitungan ulangnya di dalam kunci (#901) harus
        // serial terhadap perintah ketik pengubah yang sama.
        val lock = if (gateCommand in CONTROL_COMMANDS) controlLock else if (toggle == null && gateCommand in QUERY_COMMANDS) queryLock else commandLock
        lock.withLock {
            // Untuk saklar, keadaan dibaca & perintah dihitung
            // ULANG di dalam kunci (issue #901): bacaan di luar
            // kunci bisa basi bila perintah ketik yang mengubah
            // setelan yang sama masuk di sela — saklar lalu
            // membalik hasil perintah itu. Perhitungan awal di
            // luar hanya untuk gerbang kesegaran di atas.
            val perintahFinal = if (toggle != null) {
                val kiniSegar = toggleState(toggle.key)
                if (kiniSegar == null) null
                else if (toggle.harapan != null && toggle.harapan != kiniSegar) {
                    // Label di pesan lama sudah basi (issue #902):
                    // keadaan aktual tak lagi sama dengan yang
                    // tertulis saat tombol dibuat. Jangan balik —
                    // penyegaran layar sesudah blok ini akan
                    // menampilkan keadaan yang benar.
                    null
                } else {
                    toggleCommand(toggle.key, !kiniSegar)
                }
            } else {
                command
            }
            if (perintahFinal != null) {
                handleTelegramCommand(perintahFinal, pressedAt, ownerOk, originOk, sender, originChat.isNotEmpty() && originChat == sender)
            }
        }
        if (toggle != null) {
            // Segarkan layar di tempat agar label saklar langsung
            // membalik. Keadaan dibaca ulang dari prefs, jadi label
            // tetap benar walau perintahnya menolak berubah.
            val layar = menuScreen(toggle.view)
            val pesanId = try { query.message?.messageId ?: 0L } catch (_: Exception) { 0L }
            val targetChat = originChat.ifEmpty { chatId }
            if (pesanId <= 0L || !editMenuMessage(targetChat, pesanId, layar)) {
                // Fallback layar saklar ke chat asal menu
                // (issue #2358, pola cabang Segarkan).
                val pegangSaklar = !targetChat.startsWith("-") && klaimOverridePrivat(targetChat)
                try {
                    sendToTelegram(layar.text, layar.markup)
                } finally {
                    if (pegangSaklar) lepasOverridePrivat()
                }
            }
        }
    }

    // Jangkar kesegaran menu (issue #1165): Telegram tak
    // mengubah `date` pesan saat diedit, padahal navigasi &
    // saklar mengedit pesan yang sama di tempat — menggerbang
    // umur dari tanggal lahir membuat semua tombol mutasi
    // mati 300 dtk sesudah menu PERTAMA dikirim. Kini umur
    // dihitung dari render/edit terakhir pesan itu oleh bot
    // (dicatat di editMenuMessage); pesan yang tak pernah
    // diedit tetap menua dari lahirnya, dan peta kosong
    // sesudah proses hidup lagi (arah aman).
    // Kunci peta = chat + pesan (issue #1777): nomor pesan
    // Telegram berurutan PER CHAT dan independen antar chat,
    // jadi kunci nomor saja membuat render menu di satu chat
    // menyegarkan jangkar menu bernomor sama di chat lain —
    // gerbang kesegaran harus menilai pesan di chat-nya sendiri.
    private val menuRenderAt = java.util.Collections.synchronizedMap(java.util.LinkedHashMap<String, Long>(16, 0.75f, true))

    private fun kunciRenderMenu(chatId: String, messageId: Long): String = "$chatId:$messageId"

    private fun catatRenderMenu(chatId: String, messageId: Long) {
        if (messageId <= 0L) return
        synchronized(menuRenderAt) {
            menuRenderAt[kunciRenderMenu(chatId, messageId)] = serverNowSec()
            // Eviksi entri TERTUA saja (issue #1175): clear()
            // total membuang juga jangkar yang baru dicatat dan
            // semua menu aktif lain; peta berurutan-akses
            // (accessOrder) membuat keys.first() = yang paling
            // lama tak disentuh.
            while (menuRenderAt.size > 64) {
                val tertua = menuRenderAt.keys.firstOrNull() ?: break
                menuRenderAt.remove(tertua)
            }
        }
    }

    private fun jangkarMenuSec(tanggalLahir: Long, chatId: String, messageId: Long): Long {
        val render = try { menuRenderAt[kunciRenderMenu(chatId, messageId)] ?: 0L } catch (_: Exception) { 0L }
        return maxOf(tanggalLahir, render)
    }

    private suspend fun editMenuMessage(chatId: String, messageId: Long, layar: MenuScreen): Boolean {
        return editTextMessage(chatId, messageId, layar.text, layar.markup)
    }

    private suspend fun editTextMessage(chatId: String, messageId: Long, teks: String, markup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup): Boolean {
        try {
            if (chatId.isEmpty() || messageId <= 0L) return false
            val botToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
            if (botToken.isEmpty() || !hasNetwork()) return false
            // Gerbang rate-limit global (issue #1368): jangan
            // tembak edit yang pasti 429 selama jendela aktif —
            // pemanggil jatuh ke kirim pesan baru yang jalurnya
            // sadar gerbang.
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return false
            val body = com.redeye.parentalmonitor.network.EditMessageRequest(
                chatId = chatId,
                messageId = messageId,
                text = teks,
                replyMarkup = markup
            )
            val url = "https://api.telegram.org/bot${botToken}/editMessageText"
            val response = TelegramClient.api.editMessageText(url, body)
            // Audit 2297: ok:true saja bukan bukti edit
            // (gerbang #2261) — editMessageText atas pesan
            // bot mengembalikan Message; tanpa
            // result.message_id yang sah, menu tak boleh
            // dicatat ter-render.
            if (response.isSuccessful && response.body()?.ok == true &&
                TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                catatRenderMenu(chatId, messageId)
                return true
            }
            val galat = try { response.errorBody()?.string().orEmpty() } catch (_: Exception) { "" }
            // 429 ikut mengajari gerbang global (issue #1368),
            // seperti semua konsumen lain sesudah #1354.
            if (response.code() == 429) {
                val retryAfter = try { NetworkUtils.parseRetryAfter(galat) } catch (_: Exception) { 5L }
                NetworkUtils.noteRateLimited(retryAfter)
            }
            val takBerubah = galat.contains("not modified", ignoreCase = true)
            if (takBerubah) catatRenderMenu(chatId, messageId)
            return takBerubah
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
    }

    private fun postAuthFailureReminder(code: Int, slotTerpisah: Boolean = false) {
        // Slot terpisah untuk peringatan kredensial HILANG
        // (issue #1533): berbagi throttle/ID dengan pengingat
        // auth membuat peringatan hilang bisa tertelan jeda
        // 6 jam pengingat auth yang sudah ditutup pengguna —
        // dan jalur Telegram-nya memang mati, jadi tak ada
        // peringatan sama sekali.
        val slot = if (slotTerpisah) storageLossReminderAt else authReminderAt
        val now = android.os.SystemClock.elapsedRealtime()
        val lastReminder = slot.get()
        if (lastReminder != 0L && now - lastReminder < 6 * 60 * 60_000L) return
        // Klaim jendela secara atomik (issue #2160): cek
        // lalu cap telanjang membuat dua pelapor bersamaan
        // sama-sama lolos. CAS mengklaim dulu; kegagalan
        // pasang di bawah mengembalikannya (semantik #1558
        // tetap: jendela tak hangus oleh pasang yang gagal).
        if (!slot.compareAndSet(lastReminder, now)) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                slot.compareAndSet(now, lastReminder)
                return
            }
            val tap = setupTapIntent()
            // Teks notifikasi menyamar penuh (issue #741): judul/teks lama
            // menyebut token, bot, dan Setup — membocorkan jati diri
            // aplikasi ke siapa pun yang melihat notifikasi. Rincian
            // galat kredensial tetap terlihat di halaman Setup sendiri.
            // Judul/teks dari resource terlokalisasi (issue
            // #1412): hardcode "Kalkulator" + Indonesia tampil
            // salah-locale di perangkat Inggris, tak konsisten
            // dengan permukaan samaran lain.
            val title = getString(R.string.app_name)
            val text = getString(R.string.auth_reminder_text)
            // Kode galat dipertahankan untuk diagnosis lewat log saja.
            android.util.Log.w("MonitoringService", "Pengingat kegagalan auth dipasang (kode $code)")
            val notification = NotificationCompat.Builder(this, ParentalMonitorApp.RESUME_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(if (slotTerpisah) STORAGE_LOSS_NOTIF_ID else AUTH_NOTIF_ID, notification)
            if (slotTerpisah) storageNotifPosted = true else authNotifPosted = true
            // Cap throttle sudah terpasang lewat CAS klaim
            // di atas (issue #2160); semantik #1558 dijaga
            // oleh pengembalian klaim pada jalur gagal.
        } catch (_: Exception) {
            slot.compareAndSet(now, lastReminder)
        }
    }

    // Badan error respons sekali-jalan yang tak dibaca wajib
    // ditutup agar koneksinya kembali ke pool bersama (issue
    // #1352, keluarga #950/#1337).
    private suspend fun answerCallback(callbackId: String) {
        try {
            val token = try {
                preferencesManager.botToken
            } catch (_: Exception) {
                ""
            }
            if (token.isEmpty()) return
            val url = "https://api.telegram.org/bot${token}/answerCallbackQuery"
            val acResp = TelegramClient.api.answerCallbackQuery(url, mapOf("callback_query_id" to callbackId))
            if (!acResp.isSuccessful) NetworkUtils.tutupBadanError(acResp)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun botCommandList(): List<com.redeye.parentalmonitor.network.BotCommand> {
        return listOf(
            com.redeye.parentalmonitor.network.BotCommand("help", "Bantuan / menu tombol"),
            com.redeye.parentalmonitor.network.BotCommand("ping", "Cek delay")
        )
    }

    private fun publicCommandList(includeLogin: Boolean = false): List<com.redeye.parentalmonitor.network.BotCommand> {
        val commands = mutableListOf(
            com.redeye.parentalmonitor.network.BotCommand("ping", "Cek delay"),
            com.redeye.parentalmonitor.network.BotCommand("start", "Mulai / tautkan HP ini"),
            com.redeye.parentalmonitor.network.BotCommand("help", "Bantuan")
        )
        if (includeLogin) {
            commands.add(0, com.redeye.parentalmonitor.network.BotCommand("login", "Login PIN saat owner belum tertaut"))
        }
        return commands
    }

    private suspend fun clearChatCommands(chatId: Long) {
        if (chatId == 0L) return
        try {
            val botToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
            if (botToken.isEmpty()) return
            val delResp = TelegramClient.api.deleteMyCommands(
                "https://api.telegram.org/bot$botToken/deleteMyCommands",
                com.redeye.parentalmonitor.network.DeleteCommandsRequest(
                    com.redeye.parentalmonitor.network.BotCommandScope("chat", chatId)
                )
            )
            if (!delResp.isSuccessful) NetworkUtils.tutupBadanError(delResp)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun registerBotCommands(force: Boolean = false) {
        try {
            val botToken = preferencesManager.botToken
            if (botToken.isEmpty()) return
            val ownerId = try { preferencesManager.ownerUserId } catch (_: Exception) { 0L }
            val accessPinActive = try { preferencesManager.accessPin.isNotEmpty() } catch (_: Exception) { false }
            val tokenHash = Sha256Hex.hex(botToken + ":" + ownerId + ":" + accessPinActive + ":" + com.redeye.parentalmonitor.BuildConfig.VERSION_CODE)
            if (!force) {
                try {
                    if (preferencesManager.commandsTokenHash == tokenHash) return
                } catch (_: Exception) {
                }
            }
            val url = "https://api.telegram.org/bot$botToken/setMyCommands"
            val publicResp = TelegramClient.api.setMyCommands(url, com.redeye.parentalmonitor.network.SetMyCommandsRequest(publicCommandList(ownerId == 0L && accessPinActive)))
            var ownerOk = true
            if (ownerId != 0L) {
                val ownerBody = com.redeye.parentalmonitor.network.SetMyCommandsRequest(
                    botCommandList(),
                    com.redeye.parentalmonitor.network.BotCommandScope("chat", ownerId)
                )
                val ownerResp = TelegramClient.api.setMyCommands(url, ownerBody)
                // Audit 2297: ok:true saja bukan bukti daftar
                // (gerbang #2261) — setMyCommands
                // mengembalikan result:true.
                ownerOk = ownerResp.isSuccessful && ownerResp.body()?.ok == true &&
                    TelegramSendPolicy.hasTrueResult(ownerResp.body()?.result)
                if (!ownerOk) NetworkUtils.tutupBadanError(ownerResp)
            }
            if (publicResp.isSuccessful && publicResp.body()?.ok == true &&
                TelegramSendPolicy.hasTrueResult(publicResp.body()?.result) && ownerOk) {
                preferencesManager.commandsTokenHash = tokenHash
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Bot command menu registered")
            } else {
                commandsRegFailAt = System.currentTimeMillis()
                NetworkUtils.tutupBadanError(publicResp)
                android.util.Log.w("MonitoringService", "Command menu registration failed: ${publicResp.code()}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            commandsRegFailAt = System.currentTimeMillis()
            android.util.Log.w("MonitoringService", "Command menu registration error: ${redactToken(e.message)}")
        }
    }

    private suspend fun maybeRetryBotCommands() {
        try {
            val failAt = commandsRegFailAt
            if (failAt <= 0L) return
            val now = System.currentTimeMillis()
            if (failAt > now || now - failAt < 3_600_000L) return
            commandsRegFailAt = 0L
            registerBotCommands()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private data class MenuScreen(
        val text: String,
        val markup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup
    )

    private fun mainMenu(): com.redeye.parentalmonitor.network.InlineKeyboardMarkup {
        return menuScreen("main").markup
    }

    private fun quickMenuBar(): com.redeye.parentalmonitor.network.InlineKeyboardMarkup {
        fun button(text: String, data: String) =
            com.redeye.parentalmonitor.network.InlineButton(text, data)
        return com.redeye.parentalmonitor.network.InlineKeyboardMarkup(
            listOf(
                listOf(button("\uD83C\uDFE0 Menu utama", "menu:open"))
            )
        )
    }

    // Markup balasan laporan yang bisa disegarkan
    // (kemudahan pakai, keputusan pemilik 2026-11-12):
    // tombol Segarkan mengedit pesan yang sama lewat
    // MenuCallback.Refresh; Menu utama tetap satu ketuk.
    private fun markupSegarkan(command: String, arg: Int? = null): com.redeye.parentalmonitor.network.InlineKeyboardMarkup {
        return com.redeye.parentalmonitor.network.InlineKeyboardMarkup(
            listOf(
                listOf(com.redeye.parentalmonitor.network.InlineButton("\uD83D\uDD04 Segarkan", if (arg != null) "segar:$command:$arg" else "segar:" + command)),
                listOf(com.redeye.parentalmonitor.network.InlineButton("\uD83C\uDFE0 Menu utama", "menu:open"))
            )
        )
    }

    private val menuBarGson = com.google.gson.Gson()

    // Markup konteks kiriman media (kemudahan pakai,
    // keputusan pemilik 2026-11-12): di bawah foto/video/
    // audio kini ada tombol lanjutan yang paling nyambung
    // (Lokasi + Status untuk media visual, Status untuk
    // audio) di atas baris Menu utama, menggantikan baris
    // Menu utama tunggal yang dulu dipakai semua kiriman.
    private fun konteksMediaBody(jenis: String, tombolJepret: String? = null): okhttp3.RequestBody {
        fun button(text: String, data: String) =
            com.redeye.parentalmonitor.network.InlineButton(text, data)
        val konteks = if (jenis == "audio") {
            listOf(button("\uD83D\uDCCA Status", "status"))
        } else {
            listOf(
                button("\uD83D\uDCCD Lokasi", "location"),
                button("\uD83D\uDCCA Status", "status")
            )
        }
        val baris = mutableListOf(konteks)
        if (jenis != "audio" && tombolJepret != null) {
            val label = if (tombolJepret == "reshot") "\uD83D\uDD04 Tangkap ulang" else "\uD83D\uDD04 Jepret ulang"
            baris.add(listOf(button(label, tombolJepret)))
        }
        baris.add(listOf(button("\uD83C\uDFE0 Menu utama", "menu:open")))
        val markup = com.redeye.parentalmonitor.network.InlineKeyboardMarkup(baris)
        return menuBarGson.toJson(markup).toRequestBody("text/plain".toMediaTypeOrNull())
    }

    // Saklar on/off di menu (permintaan owner): satu tombol
    // menunjukkan keadaan setelan sekarang dan membaliknya saat
    // diketuk — tak perlu lagi ketik "/notify off". Pembalikan
    // menjalankan perintah ketik yang sama persis agar perilaku,
    // gerbang, dan pesan konfirmasinya identik.
    private fun toggleState(key: String): Boolean? {
        return try {
            when (key) {
                "notify" -> preferencesManager.notifForwardEnabled
                "otp" -> preferencesManager.otpMaskEnabled
                "patrol" -> preferencesManager.patrolEnabled
                "night" -> preferencesManager.nightMode
                "appalert" -> preferencesManager.a11yAppAlert
                "appwatch" -> preferencesManager.a11yAppWatchEnabled
                "protect" -> preferencesManager.a11yTamperEnabled
                "datasaver" -> preferencesManager.dataSaverEnabled
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    // Badan pemetaan dipindah ke MenuCallback.toggleCommand
    // (issue #903) agar murni dan terkunci uji; pembungkus ini
    // dipertahankan agar pemanggil tak berubah.
    private fun toggleCommand(key: String, nyala: Boolean): String? {
        return com.redeye.parentalmonitor.utils.MenuCallback.toggleCommand(key, nyala)
    }

    private fun saklar(emoji: String, nama: String, view: String, key: String): com.redeye.parentalmonitor.network.InlineButton {
        val on = toggleState(key) ?: false
        val label = "$emoji $nama: " + if (on) "NYALA \uD83D\uDFE2" else "MATI \uD83D\uDD34"
        // Data membawa keadaan label (issue #902): penekanan pada
        // menu lama yang keadaannya sudah berubah tidak membalik
        // membabi buta — cukup segarkan tampilan.
        return com.redeye.parentalmonitor.network.InlineButton(label, "tg:$view:$key:" + if (on) "1" else "0")
    }

    private fun menuScreen(id: String): MenuScreen {
        fun button(text: String, data: String) =
            com.redeye.parentalmonitor.network.InlineButton(text, data)
        fun papan(vararg baris: List<com.redeye.parentalmonitor.network.InlineButton>) =
            com.redeye.parentalmonitor.network.InlineKeyboardMarkup(baris.toList())
        val menuUtama = button("\uD83C\uDFE0 Menu utama", "m:main")
        return when (id) {
            "media" -> MenuScreen(
                "\uD83D\uDCF7 <b>Foto &amp; rekam</b>\nTombol kamera memilih lensa untuk foto berikutnya.",
                papan(
                    listOf(button("\uD83D\uDCF8 Foto", "photo"), button("\uD83D\uDDA5\uFE0F Tangkap layar", "shot")),
                    listOf(button("\uD83E\uDD33 Pakai kamera depan", "camfront"), button("\uD83D\uDCF7 Pakai kamera belakang", "camback")),
                    listOf(button("\uD83C\uDF99 Rekam audio", "num:media:record"), button("\uD83C\uDFAC Rekam video", "num:media:recordvideo")),
                    listOf(menuUtama)
                )
            )
            "lokasi" -> MenuScreen(
                "\uD83D\uDCCD <b>Lokasi &amp; jejak</b>\nGeofence rumah/sekolah + jemput.",
                papan(
                    listOf(button("\uD83D\uDCCD Lokasi", "location"), button("\uD83E\uDDB6 Jejak 24 jam", "x:track")),
                    listOf(button("\uD83C\uDFE0 Jemput", "num:lokasi:pickup"), button("\uD83D\uDE97 Kendara", "x:driving status")),
                    listOf(button("\uD83D\uDDFA\uFE0F Rumah", "i:lokasi:home"), button("\uD83C\uDFEB Sekolah", "i:lokasi:school")),
                    listOf(menuUtama)
                )
            )
            "komu" -> MenuScreen(
                "\uD83D\uDCF1 <b>Komunikasi</b>\nPanggilan, SMS, kontak, notifikasi.",
                papan(
                    listOf(button("\uD83D\uDCDE Panggilan", "lastcalls"), button("\uD83D\uDCAC SMS terakhir", "lastsms")),
                    listOf(button("\u2709\uFE0F Kirim SMS", "i:komu:sms"), button("\u2705 SMS tertunda", "x:smsconfirm")),
                    listOf(saklar("\uD83D\uDD14", "Notifikasi", "komu", "notify"), saklar("\uD83D\uDD10", "Masking OTP", "komu", "otp")),
                    listOf(button("\uD83D\uDCE8 Notifikasi terakhir", "x:lastnotify"), button("\uD83D\uDCDC Riwayat nomor", "i:komu:history")),
                    listOf(button("\uD83D\uDC65 Cari kontak", "i:komu:contacts"), button("\uD83D\uDCC7 Semua kontak", "x:contacts 1")),
                    listOf(menuUtama)
                )
            )
            "info" -> MenuScreen(
                "\u2139\uFE0F <b>Info &amp; data</b>\nStatus, izin, penyimpanan, aplikasi.",
                papan(
                    listOf(button("\uD83D\uDCCA Status", "status"), button("\uD83D\uDCCB Ringkas", "x:brief")),
                    listOf(button("\uD83D\uDD0B Baterai", "battery"), button("\u23F1\uFE0F Uptime", "x:uptime")),
                    listOf(button("\uD83C\uDFF7\uFE0F Versi", "x:version"), button("\uD83D\uDD10 Izin", "x:perms")),
                    listOf(button("\uD83D\uDCBE Penyimpanan", "x:storage"), button("\uD83D\uDCE6 Aplikasi", "x:apps")),
                    listOf(button("\uD83D\uDCC8 Pemakaian layar", "i:info:screentime"), button("\uD83D\uDC93 Sinyal hidup", "alive")),
                    listOf(button("\uD83E\uDDEA Uji anti-mati", "x:checkdead"), button("\uD83E\uDDFE Audit", "x:audit")),
                    listOf(menuUtama)
                )
            )
            "pantau" -> MenuScreen(
                "\uD83D\uDEE1\uFE0F <b>Pengawasan</b>\nSaklar menunjukkan keadaan sekarang — ketuk untuk membalik.",
                papan(
                    listOf(saklar("\uD83D\uDEF0", "Patroli", "pantau", "patrol"), saklar("\uD83C\uDF19", "Malam", "pantau", "night")),
                    listOf(saklar("\uD83D\uDCF1", "Alert app", "pantau", "appalert"), saklar("\uD83D\uDD75\uFE0F", "Pantau app", "pantau", "appwatch")),
                    listOf(saklar("\uD83D\uDEE1\uFE0F", "Proteksi", "pantau", "protect"), saklar("\uD83D\uDCF6", "Hemat data", "pantau", "datasaver")),
                    listOf(button("\uD83D\uDD24 Awasi kata", "i:pantau:watch"), button("\uD83D\uDD22 Awasi nomor", "i:pantau:watchnumber")),
                    listOf(button("\uD83D\uDD58 Jam pulang", "i:pantau:curfew"), button("\uD83D\uDC9A Pemulihan", "x:recover")),
                    listOf(button("\uD83D\uDCCA Kewaspadaan", "x:alertness"), button("\uD83C\uDD98 HP hilang", "x:lost")),
                    listOf(menuUtama)
                )
            )
            "alat" -> MenuScreen(
                "⚙️ <b>Alat &amp; kontrol</b>\nJeda, kunci, restart, antrean.",
                papan(
                    listOf(button("⏸️ Jeda foto 60 mnt", "pause60"), button("▶️ Lanjut", "resume")),
                    listOf(button("\uD83D\uDD12 Kunci layar", "x:lock"), button("\uD83D\uDD14 Bunyi HP", "num:alat:ring")),
                    listOf(button("\uD83D\uDE80 Kirim antrean", "x:flush"), button("\uD83D\uDDD1\uFE0F Buang antrean", "x:clearqueue")),
                    listOf(button("\uD83D\uDD04 Restart", "x:restart"), button("\u23F9\uFE0F Hentikan", "stop")),
                    listOf(button("\uD83E\uDDF9 Bersihkan media 30 hari", "x:cleanup media 30")),
                    listOf(button("\uD83D\uDCE5 Pulihkan setelan", "x:restore"), button("\uD83D\uDEAA Logout owner", "x:logout")),
                    listOf(menuUtama)
                )
            )
            else -> MenuScreen(
                "\uD83E\uDD16 <b>Menu utama</b>\nPilih tombol cepat, atau buka kategori di bawah.",
                papan(
                    listOf(button("\uD83D\uDCF8 Foto", "photo"), button("\uD83D\uDDA5\uFE0F Tangkap layar", "shot")),
                    listOf(button("\uD83D\uDCCD Lokasi", "location"), button("\uD83D\uDCCA Status", "status")),
                    listOf(button("\uD83D\uDD0B Baterai", "battery"), button("\uD83D\uDEA8 Darurat", "x:emergency")),
                    listOf(button("\uD83D\uDCF7 Media", "m:media"), button("\uD83D\uDCF1 Komunikasi", "m:komu")),
                    listOf(button("\uD83D\uDDFA\uFE0F Lokasi & jejak", "m:lokasi"), button("\uD83D\uDEE1\uFE0F Pengawasan", "m:pantau")),
                    listOf(button("\u2139\uFE0F Info & data", "m:info"), button("⚙️ Alat & kontrol", "m:alat")),
                )
            )
        }
    }

    private data class NumberInput(
        val command: String,
        val button: String,
        val range: String,
        val unit: String,
        val required: Boolean,
        val note: String
    )

    private val numberInputs = listOf(
        NumberInput("/photointerval", "\uD83D\uDCF8 Interval foto", "0-60", "menit", true, "Atur jeda foto otomatis. 0 = foto hanya lewat /photo."),
        NumberInput("/patrolinterval", "\uD83D\uDEB6 Interval patroli", "5-180", "menit", true, "Atur jeda patroli otomatis (foto + lokasi)."),
        NumberInput("/pause", "⏸️ Jeda foto", "1-480", "menit", true, "Jeda foto otomatis sekian menit; foto manual /photo tetap bisa."),
        NumberInput("/syncinterval", "\uD83D\uDD04 Interval sinkron", "1-1440", "menit", true, "Atur jeda putaran sinkronisasi data ke Telegram."),
        NumberInput("/record", "\uD83C\uDF99 Rekam audio", "5-600", "detik", true, "Rekam suara sekitar HP sekian detik lalu kirim ke sini."),
        NumberInput("/recordvideo", "\uD83C\uDFAC Rekam video", "5-$MAX_VIDEO_SECONDS", "detik", true, "Rekam video sekian detik lalu kirim ke sini."),
        NumberInput("/ring", "\uD83D\uDD14 Bunyi HP", "5-60", "detik", false, "Bunyikan HP sekian detik (bawaan 15)."),
        NumberInput("/heartbeat", "\uD83D\uDC93 Denyut kabar", "0-48", "jam", false, "Kabar masih hidup tiap sekian jam; 0 mematikan."),
        NumberInput("/pickup", "\uD83C\uDFE0 Jemput", "50-5000", "meter", false, "Kabari sekali saat anak dekat rumah sekian meter (butuh /home). Ketik /pickup off untuk mematikan, /pickup untuk status.")
    )

    @Volatile
    private var pendingInputCommand = ""

    @Volatile
    private var pendingInputAt = 0L

    @Volatile
    private var pendingInputChat = ""

    private val inputLock = Any()

    private fun markPendingPrompt(command: String) {
        try {
            preferencesManager.setPendingPrompt(command, System.currentTimeMillis())
        } catch (_: Exception) {
        }
    }

    private fun clearPendingPromptMarker() {
        try {
            preferencesManager.setPendingPrompt("", 0L)
        } catch (_: Exception) {
        }
    }

    private fun reportLostPendingPrompt() {
        try {
            val cmd = preferencesManager.pendingPromptCmd
            val at = preferencesManager.pendingPromptAt
            if (cmd.isEmpty()) return
            preferencesManager.setPendingPrompt("", 0L)
            val age = System.currentTimeMillis() - at
            if (at > 0L && age >= 0L && age <= PENDING_PROMPT_REPORT_MAX_AGE_MS) {
                messageQueue.addMessage("\u231B\uFE0F Prompt $cmd hilang karena layanan dimulai ulang sebelum sempat dijawab. Tekan tombolnya lagi atau ketik perintah lengkapnya.")
                MessageScheduler.scheduleMessageSend(this)
            }
        } catch (_: Exception) {
        }
    }

    private fun numberInputFor(command: String): NumberInput? {
        val head = command.trim().substringBefore(" ").lowercase(java.util.Locale.ROOT)
        return numberInputs.firstOrNull { it.command == head }
    }

    private data class TextInput(
        val command: String,
        val view: String,
        val prompt: String,
        val example: String,
        val note: String
    )

    private val textInputs = listOf(
        TextInput("/sms", "komu", "Kirim <b>nomor</b> lalu <b>isi pesannya</b>.", "08123456789 Halo", "Kirim SMS dari HP ini. Nomor minimal 7 digit."),
        TextInput("/contacts", "komu", "Kirim nama/nomor kontak, atau angka halaman untuk daftar semua.", "budi", "Cari kontak; ketik 1 untuk halaman pertama daftar semua (butuh izin Kontak)."),
        TextInput("/history", "komu", "Kirim nomor telepon (7-20 digit).", "08123456789", "Tampilkan 5 panggilan + 5 SMS terakhir nomor itu."),
        TextInput("/screentime", "info", "Kirim jumlah jam 1-24 (ketik 24 untuk sehari penuh).", "6", "Ringkasan pemakaian layar per aplikasi."),
        TextInput("/watch", "pantau", "Kirim kata yang diawasi (pisahkan koma, min 3 huruf).", "judol,pinjol", "Pantau kata terlarang. Ketik /watch off untuk mematikan."),
        TextInput("/watchnumber", "pantau", "Kirim nomor yang diawasi (pisahkan koma, min 7 digit).", "08123456789", "Kabar bila nomor itu muncul. Ketik /watchnumber off untuk mematikan."),
        TextInput("/curfew", "pantau", "Kirim jam format HH:MM.", "21:30", "Kabar bila di luar rumah lewat jam itu. Ketik /curfew off untuk mematikan."),
        TextInput("/home", "lokasi", "Kirim lat,lon,radius (radius 50-5000 m).", "-6.2,106.8,200", "Geofence rumah. Ketik /home off untuk mematikan, /home untuk status."),
        TextInput("/school", "lokasi", "Kirim lat,lon,radius (radius 50-5000 m).", "-6.2,106.8,300", "Geofence sekolah. Ketik /school off untuk mematikan, /school untuk status.")
    )

    private fun textInputFor(command: String): TextInput? {
        val head = command.trim().substringBefore(" ").lowercase(java.util.Locale.ROOT)
        return textInputs.firstOrNull { it.command == head }
    }

    private fun textInputPrompt(input: TextInput): String {
        return buildString {
            appendLine("\u270F\uFE0F <b>" + input.command + "</b>")
            appendLine(input.prompt)
            appendLine("Contoh: <code>" + input.example + "</code>")
            appendLine("Balas <code>help</code> untuk keterangan tombol ini.")
        }.trim()
    }

    private fun textInputHelp(input: TextInput): String {
        return buildString {
            appendLine("\u2139\uFE0F <b>" + input.command + "</b>")
            appendLine(input.note)
            appendLine("Pakai: <code>" + input.command + " ...</code>")
            appendLine("Contoh: <code>" + input.command + " " + input.example + "</code>")
        }.trim()
    }

    private fun numberInputCurrent(input: NumberInput): String {
        return try {
            when (input.command) {
                "/photointerval" -> {
                    val menit = preferencesManager.cameraInterval
                    if (menit <= 0) "mati (manual)" else "$menit mnt"
                }
                "/patrolinterval" -> {
                    val menit = preferencesManager.patrolInterval
                    "$menit mnt" + (if (preferencesManager.patrolEnabled) "" else " (patroli mati)")
                }
                "/pause" -> {
                    val sisa = photoPausedElapsed() - System.currentTimeMillis()
                    if (sisa > 0L) "jeda " + (sisa / 60_000L + 1L) + " mnt lagi" else "sedang tidak dijeda"
                }
                "/syncinterval" -> preferencesManager.syncInterval.toString() + " mnt"
                "/heartbeat" -> {
                    val jam = preferencesManager.heartbeatHours
                    if (jam <= 0) "mati" else "tiap $jam jam"
                }
                "/pickup" -> {
                    val meter = preferencesManager.jemputRadiusM
                    if (meter <= 0) "mati" else "±$meter m"
                }
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun numberInputPrompt(input: NumberInput): String {
        val kini = numberInputCurrent(input)
        return buildString {
            appendLine("\uD83D\uDD22 <b>" + input.button + "</b>")
            appendLine("Kirim angkanya (" + input.range + " " + input.unit + ").")
            appendLine("Balas <code>help</code> untuk keterangan tombol ini.")
            if (kini.isNotEmpty()) appendLine("Sekarang: " + kini)
        }.trim()
    }

    private val buttonNumberCommands = setOf("/record", "/recordvideo", "/pickup", "/ring")

    private fun numberInputHelp(input: NumberInput): String {
        val kini = numberInputCurrent(input)
        return buildString {
            appendLine("\u2139\uFE0F <b>" + input.button + "</b>")
            appendLine(input.note)
            appendLine("Pakai: <code>" + input.command + " &lt;" + input.range + "&gt;</code> (" + input.unit + ")")
            if (kini.isNotEmpty()) appendLine("Sekarang: " + kini)
            if (input.command in buttonNumberCommands) {
                appendLine("Cara cepat: tekan tombolnya, lalu balas angkanya (contoh <code>" + numberInputExample(input) + "</code>).")
            } else {
                appendLine("Balas angkanya saja (contoh <code>" + numberInputExample(input) + "</code>). Perintah ini tidak punya tombol di menu; prompt ini muncul setelah kamu mengetik perintahnya.")
            }
        }.trim()
    }

    private fun numberInputExample(input: NumberInput): String {
        return when (input.command) {
            "/photointerval" -> "15"
            "/patrolinterval" -> "30"
            "/pause" -> "60"
            "/syncinterval" -> "5"
            "/record" -> "30"
            "/recordvideo" -> "10"
            "/ring" -> "15"
            "/heartbeat" -> "6"
            "/pickup" -> "500"
            else -> "10"
        }
    }

    private suspend fun armInput(command: String, view: String, chatKey: String) {
        val angka = numberInputFor(command)
        if (angka != null) {
            synchronized(inputLock) {
                pendingInputCommand = angka.command
                pendingInputAt = android.os.SystemClock.elapsedRealtime()
                pendingInputChat = chatKey
            }
            markPendingPrompt(angka.command)
            val layar = com.redeye.parentalmonitor.utils.MenuCallback.viewName(view)
            sendToTelegram(numberInputPrompt(angka), menuScreen(layar).markup)
            return
        }
        val teks = textInputFor(command) ?: return
        synchronized(inputLock) {
            pendingInputCommand = teks.command
            pendingInputAt = android.os.SystemClock.elapsedRealtime()
            pendingInputChat = chatKey
        }
        markPendingPrompt(teks.command)
        val layar = com.redeye.parentalmonitor.utils.MenuCallback.viewName(view.ifEmpty { teks.view })
        sendToTelegram(textInputPrompt(teks), menuScreen(layar).markup)
    }

    private suspend fun consumePendingInput(text: String, sentAtSec: Long, ownerOk: Boolean, chatOk: Boolean, senderId: String, privateChat: Boolean, chatKey: String, adoptionDoneSec: Long = 0L): Pair<Boolean, String?> {
        if (!ownerOk) return false to null
        val bersih = text.trim()
        if (bersih.isEmpty()) return false to null
        var promptExpired = false
        val pending = synchronized(inputLock) {
            val current = pendingInputCommand
            when {
                current.isEmpty() -> ""
                android.os.SystemClock.elapsedRealtime() - pendingInputAt > NUMBER_INPUT_TTL_MS -> {
                    pendingInputCommand = ""
                    pendingInputChat = ""
                    clearPendingPromptMarker()
                    promptExpired = true
                    ""
                }
                pendingInputChat.isNotEmpty() && pendingInputChat != chatKey -> ""
                else -> current
            }
        }
        if (promptExpired) {
            sendToTelegram("\u231B\uFE0F Prompt sudah kedaluwarsa \u2014 tekan tombolnya lagi atau ketik perintah lengkapnya.")
            return false to null
        }
        if (pending.isEmpty()) return false to null
        if (bersih.startsWith("/")) {
            synchronized(inputLock) {
                if (pendingInputCommand == pending) {
                    pendingInputCommand = ""
                    pendingInputChat = ""
                    clearPendingPromptMarker()
                }
            }
            return false to null
        }
        val firmIntent = try {
            val parsedFirm = IntentParser.parse(bersih)
            if (parsedFirm != null) {
                parsedFirm
            } else {
                val words = bersih.split(CMD_SPLIT_REGEX).filter { it.isNotEmpty() }
                if (words.size >= 2) {
                    IntentParser.intentOrAlias(bersih, resolveAliasInput(words[0], bersih.substring(words[0].length).trim()))?.substringBefore(" ")
                } else if (words.size == 1) {
                    resolveAliasInput(words[0], "")?.substringBefore(" ")
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
        if (firmIntent != null && firmIntent != pending) {
            synchronized(inputLock) {
                if (pendingInputCommand == pending) {
                    pendingInputCommand = ""
                    pendingInputChat = ""
                    clearPendingPromptMarker()
                }
            }
            return false to null
        }
        val mintaHelp = bersih.equals("help", ignoreCase = true) || bersih.equals("bantuan", ignoreCase = true) || bersih == "?" || bersih.equals("cara", ignoreCase = true)
        val angka = numberInputFor(pending)
        if (angka != null) {
            if (mintaHelp) {
                sendToTelegram(numberInputHelp(angka))
                return true to null
            }
            val nilai = com.redeye.parentalmonitor.utils.NumberReply.parse(bersih)
            if (nilai == null) {
                synchronized(inputLock) {
                    if (pendingInputCommand == pending) {
                        pendingInputAt = android.os.SystemClock.elapsedRealtime()
                        markPendingPrompt(pending)
                    }
                }
                sendToTelegram("Kirim angkanya saja, contoh <code>" + numberInputExample(angka) + "</code>.\nBalas <code>help</code> untuk keterangan.", mainMenu())
                return true to null
            }
            if (!com.redeye.parentalmonitor.utils.NumberReply.inRange(nilai, angka.range)) {
                synchronized(inputLock) {
                    if (pendingInputCommand == pending) {
                        pendingInputAt = android.os.SystemClock.elapsedRealtime()
                        markPendingPrompt(pending)
                    }
                }
                sendToTelegram("Angka " + nilai + " di luar jangkauan (" + angka.range + " " + angka.unit + "). Kirim lagi, contoh <code>" + numberInputExample(angka) + "</code>.", mainMenu())
                return true to null
            }
            val taken = synchronized(inputLock) {
                if (pendingInputCommand != pending) {
                    false
                } else {
                    pendingInputCommand = ""
                    pendingInputChat = ""
                    clearPendingPromptMarker()
                    true
                }
            }
            if (!taken) return false to null
            // Direncanakan ke fase 2 pemanggil (issue
            // #2371), bukan dieksekusi bersarang di kunci
            // fase 1.
            return true to (angka.command + " " + nilai)
        }
        val teks = textInputFor(pending)
        if (teks == null) {
            synchronized(inputLock) {
                if (pendingInputCommand == pending) {
                    pendingInputCommand = ""
                    pendingInputChat = ""
                    clearPendingPromptMarker()
                }
            }
            return false to null
        }
        if (mintaHelp) {
            sendToTelegram(textInputHelp(teks))
            return true to null
        }
        val taken = synchronized(inputLock) {
            if (pendingInputCommand != pending) {
                false
            } else {
                pendingInputCommand = ""
                pendingInputChat = ""
                clearPendingPromptMarker()
                true
            }
        }
        if (!taken) return false to null
        return true to (teks.command + " " + bersih)
    }

    // Jendela pemberitahuan kedaluwarsa (issue #1617):
    // tumpukan update lama hasil putus lama/sinkronisasi
    // Telegram dulu menghasilkan SATU pemberitahuan per
    // perintah (±50 pesan berturut untuk 50 replay).
    // Kini maks 1 pemberitahuan per 60 detik; sisanya
    // dihitung dan jumlahnya disisipkan pada
    // pemberitahuan berikutnya.
    private val staleNoticeLock = Any()
    private var staleNoticeWindowStart = 0L
    private var staleNoticeSuppressed = 0

    private suspend fun notifyStaleCommand(teks: String) {
        val kirim: String? = synchronized(staleNoticeLock) {
            val now = System.currentTimeMillis()
            if (now - staleNoticeWindowStart >= 60_000L) {
                val suppressed = staleNoticeSuppressed
                staleNoticeWindowStart = now
                staleNoticeSuppressed = 0
                if (suppressed > 0) teks + " (+" + suppressed + " perintah kedaluwarsa lain dibuang tanpa pemberitahuan terpisah.)" else teks
            } else {
                staleNoticeSuppressed++
                null
            }
        }
        if (kirim != null) sendToTelegram(kirim)
    }

    // Klaim jendela pengalih chat privat (issue #1541/#1622,
    // dipakai ulang jalur restore masuk #2357): nilai dipasang
    // pemegang pertama, dibersihkan pemegang terakhir.
    private fun klaimOverridePrivat(chatPrivat: String): Boolean {
        val chatKonfig = try { preferencesManager.chatId } catch (_: Exception) { "" }
        if (chatPrivat.isEmpty() || chatKonfig.isEmpty() || chatPrivat == chatKonfig) return false
        synchronized(replyOverrideLock) {
            if (replyOverrideHolders == 0) replyOverrideChatId = chatPrivat
            replyOverrideHolders++
        }
        return true
    }

    private fun lepasOverridePrivat() {
        synchronized(replyOverrideLock) {
            replyOverrideHolders--
            if (replyOverrideHolders <= 0) {
                replyOverrideHolders = 0
                replyOverrideChatId = ""
            }
        }
    }

    private suspend fun handleTelegramCommand(raw: String, sentAtSec: Long = 0L, senderOk: Boolean = false, chatOk: Boolean = false, senderId: String = "", privateChat: Boolean = false, adoptionDoneSec: Long = 0L, messageId: Long = 0L) {
        val nowSec = serverNowSec()
        // Kredit adopsi yang sama dengan handler Inner
        // (issue #2085): perintah yang menunggu adopsi
        // dinilai dari selesainya adopsi, bukan dari cap
        // kirim asal -- tanpa ini gerbang luar bisa
        // menolak palsu perintah yang oleh Inner akan
        // diterima, sesudah tunggu adopsi nyaris penuh.
        val sentEfektif = if (adoptionDoneSec > 0L) adoptionDoneSec else sentAtSec
        if (sentEfektif > 0 && nowSec - sentEfektif > COMMAND_SILENT_AGE_SEC) return
        if (sentEfektif > 0 && nowSec - sentEfektif > COMMAND_MAX_AGE_SEC) {
            serviceScope.launch {
                notifyStaleCommand("\u23F3\uFE0F Perintah kedaluwarsa, kirim lagi.")
            }
            return
        } else if (sentAtSec > 0 && sentAtSec - nowSec > COMMAND_MAX_AGE_SEC) {
            serviceScope.launch {
                sendToTelegram("⏳️ Waktu perintah ada di masa depan. Periksa jam perangkat, lalu kirim ulang.")
            }
            return
        }
        val parts = raw.split(CMD_SPLIT_REGEX, limit = 2)
        val command = parts[0]
        val arg = parts.getOrNull(1)?.replace(CMD_SPLIT_REGEX, " ")?.trim().orEmpty()
        // Balasan perintah SENSITIF ke chat asal (issue
        // #1541): chat terkonfigurasi bisa berupa grup —
        // pemilik yang bertanya dari chat privat tak boleh
        // menerima isi sensitif (/contacts, /lastsms,
        // /track, ...) di depan anggota grup. Selama
        // perintah ini diproses, kiriman dialihkan ke
        // chat privat peminta dan TIDAK diantrekan ke
        // chat terkonfigurasi bila gagal.
        // Klaim jendela override (issue #1622): nilai tak
        // lagi disimpan-dipulihkan buta per perintah —
        // perintah kontrol yang masuk lebih dulu dan
        // selesai belakangan dulu menulis kembali potret
        // kosongnya di tengah perintah sensitif dari
        // domain kunci lain, meruntuhkan pengalih dan
        // membocorkan balasan/media sensitif ke chat
        // terkonfigurasi. Kini hanya perintah sensitif
        // yang memegang jendela (hitung pemegang): nilai
        // dipasang pemegang pertama, dibersihkan
        // pemegang terakhir; perintah lain tak menyentuh.
        val pegangOverride = command in SENSITIVE_COMMANDS && privateChat && klaimOverridePrivat(senderId)
        try {
            handleTelegramCommandInner(command, arg, sentAtSec, senderOk, chatOk, senderId = senderId, privateChat = privateChat, adoptionDoneSec = adoptionDoneSec, messageId = messageId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val redacted = redactToken(e.message)
            android.util.Log.e("MonitoringService", "Command failed: $command ($redacted)")
            try {
                val detail = redacted.ifEmpty { "galat tak dikenal" }
                sendToTelegram("⚠️ Perintah ${Html.escape(command)} gagal (${Html.escape(detail)}). Coba lagi atau kirim /help.")
            } catch (_: Exception) {
            }
        } finally {
            if (pegangOverride) lepasOverridePrivat()
        }
    }

    private suspend fun handleTelegramCommandInner(command: String, arg: String, sentAtSec: Long = 0L, senderOk: Boolean = false, chatOk: Boolean = false, senderId: String = "", privateChat: Boolean = false, adoptionDoneSec: Long = 0L, messageId: Long = 0L) {
        if (command in MUTATING_COMMANDS || command in SENSITIVE_COMMANDS) {
            val ageSec = when {
                adoptionDoneSec > 0L -> serverNowSec() - adoptionDoneSec
                // Cap waktu kosong = umur TAK DIKETAHUI
                // (issue #2159): pola lama memperlakukannya
                // sebagai umur 0 (selalu segar) sehingga
                // gerbang anti-putar-ulang tak berlaku sama
                // sekali untuk pemanggil bercap 0. Semua
                // pemanggil nyata meneruskan cap pesan/tombol
                // asli, jadi cap kosong kini dianggap basi.
                sentAtSec <= 0L -> Long.MAX_VALUE
                else -> serverNowSec() - sentAtSec
            }
            if (ageSec > MUTATING_MAX_AGE_SEC) {
                notifyStaleCommand("\u23F3\uFE0F Perintah ${Html.escape(command)} kedaluwarsa, kirim lagi.")
                return
            }
            if (!senderOk) {
                if (privateChat) {
                    sendToTelegram("\u26D4 Hanya owner yang bisa pakai ${Html.escape(command)}.")
                } else {
                    sendToTelegram("\u26D4 ${Html.escape(command)} hanya bisa dijalankan owner dari private chat. Kirim /login &lt;PIN&gt; dari private chat owner bila PIN akses aktif, atau isi Chat ID dengan ID private chat.")
                }
                return
            }
        } else if (!senderOk && (!chatOk || (cachedChatId.startsWith("-") && cachedOwnerId != 0L))) {
            return
        }
        if (command in AUDIT_COMMANDS && senderOk) {
            audit(command.removePrefix("/") + " diterima", if (privateChat) "private" else "chat")
        }
        val numberInput = numberInputFor(command)
        if (numberInput != null && numberInput.required && arg.isBlank()) {
            armInput(numberInput.command, "", if (privateChat) senderId else cachedChatId)
            return
        }
        when (command) {
            "/photo" -> handlePhotoCommand(arg, privateChat)
            "/screenshot" -> {
                // Media menolak dipanggil dari grup (issue #1730).
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                if (preferencesManager.monitoringPaused) {
                    sendToTelegram("⏸️ Monitoring dijeda. Kirim /resume dulu.")
                } else {
                    sendToTelegram("\uD83D\uDDA5 Ambil layar…")
                    captureAndSendScreenshot(replyOverrideChatId)
                }
            }
            "/status" -> handleStatusCommand(privateChat)
            "/shotperm" -> requestShotGrant()
            "/perms" -> {
                // Penolakan grup (issue #1758), pola
                // #1689: perintah status SENSITIVE
                // terakhir yang belum menolak di grup.
                if (!privateChat) {
                    sendToTelegram("🔒 Rincian hanya via private chat dengan bot.")
                } else {
                    val notifOn = try { preferencesManager.notifForwardEnabled } catch (_: Exception) { false }
                    sendToTelegram(PermReport.inventoryText(permissionRawStates(), notifOn, permLabels))
                }
            }
            "/brief" -> handleRingkasCommand(privateChat)
            "/lastcalls" -> handleLastCallsCommand(privateChat)
            "/lastsms" -> handleLastSmsCommand(privateChat)
            "/photointerval" -> handlePhotoIntervalCommand(arg)
            "/patrol" -> handlePatrolCommand(arg)
            "/patrolinterval" -> {
                val minutes = NumericArg.parse(arg, NumericArg.Satuan.MENIT)
                if (minutes == null || minutes !in 5..180) {
                    sendToTelegram("Cara pakai: /patrolinterval &lt;5-180&gt;")
                } else {
                    preferencesManager.patrolInterval = minutes
                    sendToTelegram("\uD83D\uDEF0 Interval patroli diatur $minutes mnt.")
                }
            }
            "/night" -> handleNightCommand(arg)
            "/pause" -> handlePauseCommand(arg)
            "/battery" -> {
                if (!privateChat) {
                    sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot.")
                } else {
                    sendToTelegram(batteryReportText(), markupSegarkan("battery"))
                }
            }
            "/stop" -> {
                preferencesManager.setMonitoringPausedSync(true)
                val ringActive = try { ringJob?.isActive == true } catch (_: Exception) { false }
                if (ringActive) {
                    try { ringJob?.cancel() } catch (_: Exception) { }
                    sendToTelegram("⏸️ Monitoring dijeda (panggilan, SMS, foto, dan teruskan notifikasi). Dering yang sedang berjalan juga dihentikan. Kirim /resume untuk lanjut.")
                } else {
                    sendToTelegram("⏸️ Monitoring dijeda (panggilan, SMS, foto, dan teruskan notifikasi). Kirim /resume untuk lanjut.")
                }
                refreshForegroundNotification()
            }
            "/resume" -> handleResumeCommand()
            "/location" -> handleLocationCommand(privateChat)
            "/camera" -> handleCameraCommand(arg)
            "/notify" -> handleNotifCommand(arg)
            "/log" -> handleLogCommand(privateChat)
            "/syncinterval" -> handleSyncIntervalCommand(arg)
            "/restart" -> {
                if (restartAllLoops()) {
                    replyLater("\u267B\uFE0F Loop dijalankan ulang.")
                } else if (safeModeNow && safeModeAktif()) {
                    // Penolakan gerbang mode aman, bukan
                    // batasan penjaga (issue #1964): mencoba
                    // lagi tak akan pernah lolos -- jalan
                    // keluarnya /resume. Syaratnya AND persis
                    // gerbang restartAllLoops (issue #1977):
                    // bentuk OR lama salah alamat di jendela
                    // kedaluwarsa -- safeModeNow masih true
                    // tetapi gerbang sudah tak menolak, jadi
                    // false dari penjaga 10 detik terbaca
                    // sebagai penolakan mode aman.
                    sendToTelegram("🛟 Masih di mode aman — restart ditolak. Pakai /resume untuk keluar dari mode aman.")
                } else {
                    sendToTelegram("⏳️ Restart dibatasi, coba lagi sebentar.")
                }
            }
            "/flush" -> handleFlushCommand()
            "/clearqueue" -> handleClearQueueCommand(senderId, messageId)
            "/lock" -> handleLockCommand()
            "/ring" -> handleRingCommand(arg)
            "/ping" -> handlePingCommand(arg, sentAtSec, senderOk, chatOk, senderId, privateChat)
            "/record" -> handleRecordCommand(arg, privateChat)
            "/recordvideo" -> handleRecordVideoCommand(arg, privateChat)
            "/sms" -> handleSmsCommand(arg, senderId)
            "/smsconfirm" -> handleSmsConfirmCommand(senderId)
            "/lastnotify" -> handleLastNotifCommand(privateChat)
            "/version" -> handleVersionCommand(privateChat)
            "/uptime" -> handleUptimeCommand(privateChat)
            "/alive" -> {
                if (!privateChat) {
                    sendToTelegram("🔒 Rincian hanya via private chat dengan bot.")
                } else {
                    sendToTelegram(aliveReportText(), mainMenu())
                }
            }
            "/checkdead" -> {
                if (!privateChat) {
                    sendToTelegram("🔒 Rincian hanya via private chat dengan bot.")
                } else {
                    runLivenessSelfTest()
                }
            }
            "/recover" -> {
                runFullRecovery()
            }
            "/screentime" -> {
                val raw = arg.trim()
                // Jam desimal (issue #885): jalur alami menerima
                // "6,5 jam" sejak #774; jalur slash kini menerima
                // bentuk yang sama sebagai jalan kedua.
                val parsed = NumericArg.parse(raw, NumericArg.Satuan.JAM) ?: NumericArg.parseDecimalHours(raw)
                if (!privateChat) {
                    sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot.")
                } else if (raw.isNotEmpty() && (parsed == null || parsed !in 1..24)) {
                    sendToTelegram("Cara pakai: /screentime &lt;1-24&gt; (jam, bawaan 24)")
                } else {
                    val jam = parsed ?: 24
                    sendToTelegram(screenTimeFull(jam), markupSegarkan("screentime", jam))
                }
            }
            "/driving" -> handleKendaraCommand(arg)
            "/datasaver" -> handleHematDataCommand(arg)
            "/heartbeat" -> handleHeartbeatCommand(arg)
            "/contacts" -> handleContactsCommand(arg, privateChat)
            "/apps" -> handleAppsCommand(arg, privateChat)
            "/storage" -> handleStorageCommand(privateChat)
            "/history" -> handleHistoryCommand(arg, privateChat)
            "/watch" -> handleWatchCommand(arg, privateChat)
            "/appalert" -> handleAppAlertCommand(arg, privateChat)
            "/protect" -> handleProtectCommand(arg)
            "/appwatch" -> handleAppWatchCommand(arg, privateChat)
            "/home", "/school" -> handleFenceCommand(command, arg, privateChat)
            "/digest" -> {
                // Penarikan manual menolak di grup
                // (issue #1729): isinya kontak teratas +
                // pola aktivitas. Pengiriman TERJADWAL
                // tidak lewat dispatch ini.
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                sendDailyDigest(manual = true)
            }
            "/emergency" -> handleDaruratCommand()
            "/curfew" -> handleJampulangCommand(arg, privateChat)
            "/weekly" -> {
                // Penarikan manual menolak di grup (issue #1729).
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                sendWeeklyDigest()
            }
            "/watchnumber" -> handleWatchNomorCommand(arg, privateChat)
            "/track" -> handleJejakCommand(privateChat)
            "/alertness" -> {
                // Penarikan manual menolak di grup (issue #1729).
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                sendWaspada()
            }
            "/lost" -> handleHilangCommand()
            "/pickup" -> handleJemputCommand(arg)
            "/audit" -> handleAuditCommand(privateChat)
            "/logout" -> handleLogoutCommand(privateChat)
            "/cleanup" -> handleCleanMediaCommand(arg, senderId, messageId)
            "/restore" -> handleRestoreCommand(arg, privateChat, messageId, senderId)
            "/help", "/start" -> handleHelpCommand(senderOk)
            else -> {
                if (!senderOk) return
                val hint = try { CommandSuggest.suggestCommand(command) } catch (_: Exception) { null }
                val safeCommand = try { Html.escape(command) } catch (_: Exception) { command }
                if (hint != null) sendToTelegram("❓ Perintah tak dikenal: $safeCommand. Maksudnya $hint? Kirim /help untuk daftar.")
                else sendToTelegram("❓ Perintah tak dikenal: $safeCommand. Kirim /help untuk daftar.")
            }
        }
    }

    private suspend fun handleJejakCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(jejakReportText(), markupSegarkan("track"))
    }

    private suspend fun jejakReportText(): String {
        val trail = trailList()
        if (trail.isEmpty()) {
            return "👣 Jejak kosong. Lokasi tercatat tiap patroli/perintah lokasi."
        } else {
            // Saring titik kasar + tampilkan akurasi (issue #851):
            // jalur ringkasan sudah menyaring >1000 m, /track
            // sebelumnya menampilkan titik network ribuan meter
            // sebagai perpindahan sungguhan dan menggambar rutenya.
            // Akurasi tak diketahui (-1) dipertahankan, selaras
            // TrailStats.dropCoarse. Bila semua titik kasar, tampilkan
            // apa adanya — label akurasinya yang berbicara.
            val fine = trail.filter { it.second < 0 || it.second <= com.redeye.parentalmonitor.utils.TrailStats.MAX_POINT_ACCURACY_M }
            val coarseCount = trail.size - fine.size
            val shownPool = if (fine.isNotEmpty()) fine else trail
            val last = shownPool.takeLast(10)
            return buildString {
                appendLine("👣 <b>Jejak (${trail.size} titik tersimpan, ${last.size} terakhir)</b>")
                if (coarseCount > 0 && fine.isNotEmpty()) {
                    appendLine("($coarseCount titik kasar >1 km disembunyikan)")
                }
                for ((pt, acc) in last) {
                    val accText = if (acc >= 0) " (±$acc m)" else ""
                    appendLine("${TimeFmt.short(pt.at)} — ${pt.lat},${pt.lon}$accText")
                }
                append("https://www.google.com/maps/dir/" + last.joinToString("/") { "${it.first.lat},${it.first.lon}" })
            }
        }
    }

    private suspend fun handleHilangCommand() {
        val level = batteryLevel()
        if (!ringBusy.compareAndSet(false, true)) {
            sendToTelegram("⏳ Sudah bunyi, tunggu selesai — tetap kirim lokasi + foto…")
        } else if (recordBusy.get() || recorderActive.get()) {
            ringBusy.set(false)
            sendToTelegram("⏳ Merekam jalan: bunyi dilewati, kirim lokasi + foto…")
        } else {
            sendToTelegram("🚨 <b>Hilang</b>: bunyikan + lokasi + foto…")
            try { ringJob?.cancel() } catch (_: Exception) { }
            ringJob = serviceScope.launch {
                try {
                    ringDevice(60)
                } finally {
                    ringBusy.set(false)
                }
            }
        }
        val loc = try { fetchLocation(allowStale = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (loc != null) {
            resetLocFailCount()
            val stale = isStaleFix(loc)
            if (!stale) {
                try { rememberSentLatLon(loc.latitude, loc.longitude, loc.accuracy) } catch (_: Exception) { }
                try { checkGeofence(loc.latitude, loc.longitude, loc.accuracy, fixAtMs = loc.time) } catch (_: Exception) { }
            }
            // Akurasi ikut ditampilkan (issue #1432):
            // jalur /lost dulu satu-satunya pengirim lokasi
            // tanpa akurasi, padahal cadangannya boleh fix
            // 24 jam yang meleset jauh — pemilik anti-maling
            // perlu tahu seberapa bisa titiknya dipercaya.
            sendToTelegram("📍 https://maps.google.com/?q=${loc.latitude},${loc.longitude}\n${ReportFormat.accuracyText(loc.accuracy)}\nBaterai: ${if (level in 0..100) "$level%" else "?"}" + fixAgeNote(loc))
        } else {
            bumpLocFailCount()
            sendToTelegram("📍 Lokasi tak didapat: " + locationFailureHint() + "\nBaterai: ${if (level in 0..100) "$level%" else "?"}")
        }
        try { captureAndSendPhoto(reportResult = true, replyOverrideChatId) } catch (_: Exception) { }
    }

    private suspend fun handleJemputCommand(arg: String) {
        val sub = arg.trim()
        if (sub.equals("off", ignoreCase = true)) {
            preferencesManager.jemputRadiusM = 0
            sendToTelegram("🏠 Jemput dimatikan.")
        } else if (sub.isEmpty() || sub.equals("status", ignoreCase = true)) {
            val cur = try { preferencesManager.jemputRadiusM } catch (_: Exception) { 0 }
            val homeReady = try { preferencesManager.homeLatE6 != Long.MIN_VALUE && preferencesManager.homeRadiusM > 0 } catch (_: Exception) { false }
            sendToTelegram(
                when {
                    cur <= 0 -> "🏠 Jemput: mati (contoh: /pickup 500)"
                    !homeReady -> "🏠 Jemput: tersimpan ±${cur} m, tapi TIDAK aktif — geofence /home sedang mati/kosong. Hidupkan /home dulu."
                    else -> "🏠 Jemput: aktif ±${cur} m dari rumah (sekali bunyi)"
                }
            )
        } else {
            val rad = NumericArg.parse(sub, NumericArg.Satuan.METER)
            if (rad == null || rad !in 50..5000) {
                sendToTelegram("Cara pakai: /pickup &lt;50-5000&gt; (meter) atau /pickup off")
            } else if (preferencesManager.homeLatE6 == Long.MIN_VALUE || preferencesManager.homeRadiusM <= 0) {
                sendToTelegram("Nyalakan geofence /home dulu sebelum /pickup.")
            } else {
                preferencesManager.jemputRadiusM = rad
                sendToTelegram("🏠 Jemput aktif: kabari sekali saat dalam ±${rad} m rumah.")
            }
        }
    }

    private fun audit(event: String, source: String) {
        try { preferencesManager.appendAudit(event, source) } catch (_: Exception) { }
    }

    private suspend fun handleAuditCommand(privateChat: Boolean) {
        if (!privateChat) {
            sendToTelegram("🔐 /audit hanya bisa dipakai dari private chat owner.")
            return
        }
        val raw = try { preferencesManager.auditLog } catch (_: Exception) { "" }
        if (raw.isBlank()) {
            sendToTelegram("🧾 Belum ada catatan audit.")
            return
        }
        val fmt = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault())
        val body = buildString {
            appendLine("🧾 <b>Audit perintah (max 50)</b>")
            raw.split('\n').takeLast(50).forEach { line ->
                val cols = line.split('\t')
                val at = cols.getOrNull(0)?.toLongOrNull() ?: 0L
                val event = cols.getOrNull(1).orEmpty()
                val source = cols.getOrNull(2).orEmpty()
                if (event.isNotEmpty()) {
                    append(fmt.format(java.util.Date(at)))
                    append(" · ")
                    append(Html.escape(event))
                    if (source.isNotEmpty()) {
                        append(" · ")
                        append(Html.escape(source))
                    }
                    append('\n')
                }
            }
        }
        sendToTelegram(body.trim())
    }

    private suspend fun handleCleanMediaCommand(arg: String, senderId: String = "", messageId: Long = 0L) {
        val parts = arg.trim().lowercase(java.util.Locale.ROOT).split(CMD_SPLIT_REGEX)
        val target = parts[0]
        val wantsPhoto = target in setOf("media", "semua", "all", "foto", "photo")
        val wantsVideo = target in setOf("media", "semua", "all", "video")
        val wantsAudio = target in setOf("media", "semua", "all", "rekaman", "audio", "suara")
        if (!wantsPhoto && !wantsVideo && !wantsAudio) {
            sendToTelegram("Cara pakai: /cleanup media|foto|video|rekaman &lt;1-365&gt; (hari)")
            return
        }
        val dayArg = parts.getOrNull(1)
        val days = dayArg?.toIntOrNull() ?: 0
        if (days !in 1..365) {
            sendToTelegram("Cara pakai: /cleanup media|foto|video|rekaman &lt;1-365&gt; (hari)")
            return
        }
        // Konfirmasi dua tahap (issue #1542, pola #1531):
        // menghapus media belum-terkirim tak boleh satu
        // salah ketuk — tombolnya bersebelahan dengan aksi
        // aman. Tahap terikat peminta + spesifikasi persis
        // (jenis & hari), berlaku 5 menit.
        val spec = "$target:$days"
        val stagedSpec = try { preferencesManager.pendingCleanupSpec } catch (_: Exception) { "" }
        val stagedAtC = try { preferencesManager.pendingCleanupAt } catch (_: Exception) { 0L }
        val stagedByC = try { preferencesManager.pendingCleanupOwner } catch (_: Exception) { "" }
        val stagedMsgC = try { preferencesManager.pendingCleanupMsgId } catch (_: Exception) { 0L }
        val nowC = System.currentTimeMillis()
        // Ikatan ID pesan penahap (issue #1601, pola
        // /clearqueue di isu yang sama).
        val kirimUlangC = messageId > 0L && stagedMsgC > 0L && messageId == stagedMsgC
        val tahapDuaC = stagedSpec == spec && stagedAtC > 0L && nowC - stagedAtC in 0..(5 * 60_000L) &&
            (stagedByC.isEmpty() || stagedByC == senderId) && !kirimUlangC
        if (!tahapDuaC) {
            // Satu commit atomik (issue #1744).
            preferencesManager.savePendingCleanup(spec, nowC, senderId, messageId)
            sendToTelegram("⚠️ Bersihkan media $target lebih tua dari $days hari? Media yang belum terkirim ikut terhapus. Ulangi perintah yang sama dalam 5 menit untuk konfirmasi.")
            return
        }
        preferencesManager.clearPendingCleanup()
        val cutoff = System.currentTimeMillis() - days.toLong() * 86_400_000L
        var count = 0
        var bytes = 0L
        val namaFotoHapus = HashSet<String>()
        val hashFotoHapus = ArrayList<Long>()
        try {
            antreMedia().listFiles()?.forEach { file ->
                if (!file.isFile || isMediaActive(file)) return@forEach
                val name = file.name
                val photo = wantsPhoto && (name.startsWith("camera_") || name.startsWith("screenshot_")) && (name.endsWith(".jpg") || name.endsWith(".tmp"))
                val video = wantsVideo && name.startsWith("video_") && (name.endsWith(".mp4") || name.endsWith(".tmp"))
                val audio = wantsAudio && name.startsWith("audio_") && (name.endsWith(".m4a") || name.endsWith(".tmp"))
                val media = photo || video || audio
                // Umur dari cap di NAMA berkas (issue #855): rotasi
                // flush menulis ulang lastModified, jadi berkas tua
                // yang baru timeout terasa baru lahir dan lolos
                // dibersihkan. Nama tak terbaca -> lastModified.
                val bornMs = if (media) TimeFmt.mediaNameTimeMs(name) else -1L
                val ageRef = if (bornMs > 0L) bornMs else file.lastModified()
                // Cap nama ditulis jam dinding zona SAAT ITU dan
                // diparse dengan zona saat baca (issue #1128):
                // sesudah perangkat pindah zona, umur terparse
                // bisa lebih tua dari umur sebenarnya sampai
                // selisih offset ekstrem (+14 s.d. -12 = 26 jam).
                // Untuk umur dari nama, hapus hanya bila tetap
                // melewati batas pada tafsir TERMUDA — media yang
                // lebih muda dari batas tak pernah ikut terhapus;
                // harga yang dibayar hanya pembersihan terlambat
                // sesudah pindah zona jauh. lastModified tak
                // berzona, tetap memakai batas polos. Audio juga
                // batas polos (issue #1142): namanya menyematkan
                // epoch murni yang kebal zona — margin hanya
                // menunda tanpa alasan.
                val melewatiBatas = if (bornMs > 0L && !audio) {
                    ageRef < cutoff - 26L * 3_600_000L
                } else {
                    ageRef < cutoff
                }
                if (media && melewatiBatas) {
                    val len = file.length()
                    // Hash foto dihitung SEBELUM hapus untuk
                    // pelepasan entri tertahan di bawah.
                    val hashFoto = if (photo) {
                        try { PhotoFingerprint.analyze(file).second } catch (_: Exception) { null }
                    } else null
                    if (file.delete()) {
                        count++
                        bytes += len
                        // Hapus terminal membersihkan ketiga
                        // jurnal juga di jalur ini (issue #1808):
                        // berkas antrean tertunda justru yang
                        // paling mungkin ber-entri jurnal.
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        bersihkanCatatanUnggah(file)
                        if (photo) {
                            namaFotoHapus.add(name)
                            if (hashFoto != null && PhotoFingerprint.isComparableFingerprint(hashFoto)) hashFotoHapus.add(hashFoto)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (namaFotoHapus.isNotEmpty()) {
            try {
                mutateHeldPhotoEntries { fresh ->
                    var kept = HeldPhotos.withoutNames(fresh, namaFotoHapus)
                    if (kept.any { it.raw == null && it.name == null }) {
                        // Satu korban melepas paling banyak
                        // SATU entri warisan (issue #1820,
                        // prinsip #991 yang dijaga jalur
                        // flush): withoutHashes massal bisa
                        // melepas entri berkas lain ber-hash
                        // sama yang masih antre.
                        for (h in hashFotoHapus) kept = HeldPhotos.withoutOneHash(kept, h)
                    }
                    kept
                }
            } catch (_: Exception) {
            }
        }
        val mb = String.format(java.util.Locale.ROOT, "%.1f", bytes / 1_048_576.0)
        sendToTelegram("🧹 Bersihkan media: $count berkas dihapus (±$mb MB), lebih lama dari $days hari.")
    }

    private suspend fun handleRestoreCommand(arg: String, privateChat: Boolean, messageId: Long = 0L, originChatId: String = "") {
        if (!privateChat) {
            sendToTelegram("🔐 /restore hanya bisa dipakai dari private chat owner.")
            return
        }
        val mode = arg.trim()
        val lower = mode.lowercase(java.util.Locale.ROOT)
        // Kosakata batal sama dengan parser (issue #789): sebelumnya
        // hanya "batal" persis, sehingga "batalkan"/"batalin"/
        // "pembatalan" yang lolos parser jatuh sebagai tebakan kode
        // (mode ketat: penghitung gagal ikut naik).
        if (lower == "cancel" || lower == "off" || (!lower.contains(' ') && IntentParser.isCancellation(lower))) {
            // Baca+bersihkan di bawah restoreLock (issue
            // #1078) agar tak berlomba dengan klaim terapkan;
            // sesi yang sudah terklaim dijawab jujur.
            var had = false
            var applying = false
            // Pembersihan catatan ikut ke dalam ruas
            // (issue #1743): klaim pemeriksa startup
            // membaca catatan di ruas yang sama, jadi
            // catatan harus sudah kosong sebelum ruas
            // ini lepas agar klaim sesudah batal gugur.
            synchronized(restoreLock) {
                had = pendingRestore != null
                pendingRestore = null
                restoreCancelSeq++
                applying = restoreApplying
                try {
                    preferencesManager.restoreConfirmedJson = ""
                    preferencesManager.restoreConfirmedDeadline = 0L
                } catch (_: Exception) {
                }
            }
            audit("restore batal", "private")
            sendToTelegram(
                when {
                    had -> "Pemulihan dibatalkan."
                    applying -> "Pemulihan sudah jatuh tempo dan sedang diterapkan — tidak bisa dibatalkan lagi."
                    else -> "Tidak ada sesi pemulihan yang berjalan."
                }
            )
            return
        }
        val current = pendingRestore
        if (current?.stage == RESTORE_STAGE_CONFIRM) {
            // Sesi konfirmasi zombi (issue #994): sesi yang
            // umurnya jauh melewati jendela batal + masa
            // berlaku sesi tak akan pernah terapkan (job-nya
            // sudah lewat/gagal) — bersihkan dan lanjut mulai
            // sesi baru, jangan menolak selamanya.
            if (SystemClock.elapsedRealtime() - current.at > RESTORE_TTL_MS) {
                // Catatan persisten ikut dibersihkan di bawah
                // restoreLock (issue #2146, pola #1547/#1743):
                // tanpa ini pemeriksa startup bisa menerapkan
                // restore zombi ini pada start berikutnya.
                synchronized(restoreLock) {
                    if (pendingRestore === current) pendingRestore = null
                    try {
                        preferencesManager.restoreConfirmedJson = ""
                        preferencesManager.restoreConfirmedDeadline = 0L
                    } catch (_: Exception) {
                    }
                }
            } else {
                sendToTelegram("⏳ Restore sedang menunggu konfirmasi 60 detik. Kirim /restore batal untuk membatalkan.")
                return
            }
        }
        val strict = try { preferencesManager.restoreStrict } catch (_: Exception) { false }
        if (strict) {
            val secret = try { preferencesManager.ensureRestoreCodeSecret() } catch (_: Exception) { "" }
            if (mode.isEmpty()) {
                sendToTelegram(
                    "🔐 <b>Mode restore ketat aktif</b>\n" +
                        "Kirim <code>/restore &lt;kode 6 digit&gt;</code>. Kode ada di Setup → tombol <b>Kode restore ketat</b>."
                )
                return
            }
            if (messageId > 0L) {
                val delToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
                val delChat = originChatId.ifEmpty { try { preferencesManager.chatId } catch (_: Exception) { "" } }
                // Hasil hapus diperiksa seperti jalur restore lain
                // (issue #2247, pola #2140): dulu nilai kembali
                // dibuang, sehingga kode restore ketat tertinggal
                // di chat tanpa peringatan bila penghapusan gagal.
                val terhapus = try { deleteIncomingMessage(delChat, messageId, delToken) } catch (_: Exception) { false }
                if (!terhapus) sendToTelegram("⚠️ Pesan /restore tidak bisa dihapus otomatis dari chat — hapus manual pesan berisi kode restore barusan demi keamanan.")
            }
            val nowMs = System.currentTimeMillis()
            // Jam ganda seperti gerbang PIN (issue #698, pola #687): selama
            // satu boot keputusan memakai jam monoton agar memajukan jam
            // perangkat tak membuka kunci kode restore lebih awal. Durasi
            // kedua kunci sama-sama 15 menit sehingga helper yang sama sah.
            if (com.redeye.parentalmonitor.utils.RestorePinGate.locked(restoreCodeLockoutUntil, nowMs, try { preferencesManager.restoreCodeLockoutElapsedStart } catch (_: Exception) { 0L }, android.os.SystemClock.elapsedRealtime())) {
                sendToTelegram("⏳ Kode restore dikunci sementara karena terlalu banyak kode salah. Coba lagi nanti.")
                return
            }
            if (secret.isEmpty() || !RestoreCode.isValid(secret, mode, nowMs)) {
                preferencesManager.registerRestoreCodeFailure(RESTORE_CODE_MAX_FAILS, RESTORE_CODE_LOCK_MS, nowMs)
                audit("restore kode salah", "private")
                sendToTelegram("❌ Kode restore salah/kedaluwarsa. Buka Setup untuk kode terbaru, lalu kirim /restore &lt;kode&gt;.")
                return
            }
            // Reset sukses atomik di bawah prefsRmwLock
            // (issue #1279) — bukan setter polos lagi.
            try { preferencesManager.resetRestoreCodeGate() } catch (_: Exception) { }
            // Kode lolos = kode hangus (issue #1250): putar
            // rahasianya sekarang juga, sebelum sesi dibuka.
            // Hasil rotasi WAJIB dihormati (issue #1258): rotasi
            // gagal berarti kode yang sama masih hidup — membuka
            // sesi akan menghidupkan lagi kelemahan #1250 tanpa
            // jejak, jadi sesi tidak dibuka.
            val diputar = try { preferencesManager.rotateRestoreCodeSecret() } catch (_: Exception) { false }
            if (!diputar) {
                audit("restore rotasi rahasia gagal", "private")
                sendToTelegram("⚠️ Kode benar, tetapi rahasia restore gagal diputar (penyimpanan bermasalah). Sesi tidak dibuka agar kode tidak bisa dipakai ulang — coba lagi nanti.")
                return
            }
        } else if (mode.isNotEmpty()) {
            sendToTelegram("Cara pakai: /restore lalu kirim file <code>.redeyebak</code>, atau /restore batal.")
            return
        }
        pendingRestore = PendingRestore(RESTORE_STAGE_DOC)
        audit("restore mulai", "private")
        sendToTelegram(
            "📥 <b>Pulihkan setelan</b>\n" +
                "🔔 Permintaan restore dimulai. Kalau bukan Anda, kirim /restore batal sekarang.\n\n" +
                "Kirim file backup <code>.redeyebak</code> sebagai dokumen di chat ini, lalu balas PIN backup-nya.\n\n" +
                "File berisi token bot, Chat ID, owner ID, PIN akses, interval sync, dan interval foto. " +
                "PIN akses: bila cadangan membawa PIN, PIN perangkat ini diganti dari cadangan; bila cadangan tidak membawa PIN, PIN perangkat ini tetap dipakai. " +
                "Sebelum restore, buka bot baru dan kirim /start sekali dari chat tujuan agar bot baru boleh mengirim ke sana. " +
                "Setelan baru hanya dipakai setelah token, chat, dan tes kirim lolos, lalu ada jeda batal 60 detik. " +
                "Kalau gagal, setelan lama tetap. Sesi berlaku 10 menit.\n\n" +
                "Ketik /restore batal untuk membatalkan."
        )
    }

    private suspend fun handleRestoreIncoming(
        message: com.redeye.parentalmonitor.network.TelegramIncomingMessage,
        chatId: String
    ): Boolean {
        // Progres restore (dokumen/PIN/konfirmasi) sama
        // sensitifnya dengan perintah /restore (issue
        // #2357): balasan jalur masuk ini dulu tak memegang
        // pengalih chat privat sehingga terkirim/terantre
        // ke chat terkonfigurasi (grup).
        if (pendingRestore == null) return false
        val pegangOverride = klaimOverridePrivat(chatId)
        try {
            return handleRestoreIncomingInner(message, chatId)
        } finally {
            if (pegangOverride) lepasOverridePrivat()
        }
    }

    private suspend fun handleRestoreIncomingInner(
        message: com.redeye.parentalmonitor.network.TelegramIncomingMessage,
        chatId: String
    ): Boolean {
        val pending = pendingRestore ?: return false
        if (SystemClock.elapsedRealtime() - pending.at > RESTORE_TTL_MS) {
            pendingRestore = null
            // Pesan PIN/berkas yang tiba terlambat ikut
            // dihapus (issue #1560): cabang ini dulu hanya
            // membersihkan sesi, meninggalkan PIN cadangan
            // permanen di riwayat chat — berbeda dengan
            // PIN dalam sesi yang selalu dihapus.
            val teksMasuk = message.text?.trim().orEmpty()
            if (message.document != null || (teksMasuk.isNotEmpty() && !teksMasuk.startsWith("/"))) {
                val tokenHapus = try { preferencesManager.botToken } catch (_: Exception) { "" }
                if (tokenHapus.isNotEmpty()) {
                    // Hasil hapus diperiksa seperti dua situs
                    // restore lain (issue #1605, pola #1561):
                    // gagal hapus tak lagi senyap — PIN/berkas
                    // yang tertinggal di chat adalah rahasia.
                    val terhapus = try { deleteIncomingMessage(chatId, message.messageId, tokenHapus) } catch (_: Exception) { false }
                    if (!terhapus) sendToTelegram("⚠️ Pesan PIN/berkas yang tiba terlambat tidak bisa dihapus otomatis dari chat — hapus manual pesan tadi demi keamanan.")
                }
            }
            audit("restore kedaluwarsa", "private")
            sendToTelegram("⏳ Sesi pulihkan kedaluwarsa. Kirim /restore lagi.")
            return true
        }
        if (pending.stage == RESTORE_STAGE_CONFIRM) {
            val text = message.text?.trim().orEmpty()
            if (text.startsWith("/")) return false
            sendToTelegram("⏳ Restore sedang menunggu konfirmasi 60 detik. Kirim /restore batal untuk membatalkan.")
            return true
        }
        if (pending.stage == RESTORE_STAGE_DOC) {
            val document = message.document
            if (document == null) {
                val text = message.text?.trim().orEmpty()
                if (text.startsWith("/")) return false
                if (text.isNotEmpty()) {
                    sendToTelegram("Kirim file <code>.redeyebak</code> sebagai dokumen, atau /restore batal.")
                    return true
                }
                return false
            }
            handleRestoreDocument(pending, document, message, chatId)
            return true
        }
        if (pending.stage == RESTORE_STAGE_PIN) {
            if (message.document != null) {
                sendToTelegram("Balas PIN backup sebagai teks, atau /restore batal.")
                return true
            }
            val pin = message.text?.trim().orEmpty()
            if (pin.isEmpty() || pin.startsWith("/")) return false
            // Kata batal polos di tahap PIN (issue #805): sebelumnya
            // diteruskan sebagai tebakan PIN sehingga sesi tak batal
            // DAN satu percobaan PIN persisten terbakar. Kosakata sama
            // dengan jalur perintah (#789).
            val pinLower = pin.lowercase(java.util.Locale.ROOT)
            if (pinLower == "cancel" || pinLower == "off" || (!pinLower.contains(' ') && IntentParser.isCancellation(pinLower))) {
                pendingRestore = null
                audit("restore batal", "private")
                sendToTelegram("Pemulihan dibatalkan.")
                return true
            }
            handleRestorePin(pending, pin, message, chatId)
            return true
        }
        return false
    }

    private suspend fun handleRestoreDocument(
        pending: PendingRestore,
        document: com.redeye.parentalmonitor.network.TelegramDocument,
        message: com.redeye.parentalmonitor.network.TelegramIncomingMessage,
        chatId: String
    ) {
        val token = try { preferencesManager.botToken } catch (_: Exception) { "" }
        if (token.isEmpty()) {
            pendingRestore = null
            sendToTelegram("Token bot saat ini kosong; buka Setup untuk memulihkan.")
            return
        }
        if (document.fileSize > RestoreRules.MAX_BACKUP_BYTES) {
            pendingRestore = null
            sendToTelegram("File terlalu besar (maks 64 KB).")
            return
        }
        val name = document.fileName.orEmpty()
        if (!RestoreRules.isBackupFileName(name)) {
            sendToTelegram("File harus berekstensi <code>.redeyebak</code>.")
            return
        }
        var blob: String? = null
        try {
            val fileId = try { URLEncoder.encode(document.fileId, "UTF-8") } catch (_: Exception) { document.fileId }
            val fileResp = TelegramClient.api.getFile("https://api.telegram.org/bot$token/getFile?file_id=$fileId")
            val filePath = fileResp.body()?.result?.filePath
            if (!fileResp.isSuccessful || filePath.isNullOrBlank()) {
                NetworkUtils.tutupBadanError(fileResp)
                sendToTelegram("Gagal mengambil file dari Telegram. Coba kirim ulang.")
                return
            }
            val safePath = NetworkUtils.sanitizeTelegramFilePath(filePath)
            if (safePath == null) {
                sendToTelegram("Jalur file dari Telegram tidak sah. Coba kirim ulang.")
                return
            }
            val download = TelegramMediaClient.api.downloadFile("https://api.telegram.org/file/bot$token/$safePath")
            val body = download.body()
            if (!download.isSuccessful || body == null) {
                try { download.errorBody()?.close() } catch (_: Exception) { }
                sendToTelegram("Gagal mengunduh file backup. Coba kirim ulang.")
                return
            }
            val contentLength = body.contentLength()
            if (contentLength > RestoreRules.MAX_BACKUP_BYTES) {
                body.close()
                sendToTelegram("File terlalu besar (maks 64 KB).")
                return
            }
            val out = ByteArrayOutputStream()
            var tooBig = false
            try {
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (out.size() + read > RestoreRules.MAX_BACKUP_BYTES) {
                            tooBig = true
                            break
                        }
                        out.write(buffer, 0, read)
                    }
                }
            } finally {
                body.close()
            }
            if (tooBig) {
                pendingRestore = null
                sendToTelegram("File terlalu besar (maks 64 KB).")
                return
            }
            blob = out.toByteArray().toString(Charsets.UTF_8).trim()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            sendToTelegram("Gagal memproses file backup. Coba lagi.")
            return
        }
        val text = blob ?: return
        val berkasTerhapus = try { deleteIncomingMessage(chatId, message.messageId, token) } catch (_: Exception) { false }
        if (!berkasTerhapus) sendToTelegram("⚠️ Berkas cadangan tidak bisa dihapus otomatis dari chat — hapus manual pesan berkas tadi demi keamanan.")
        if (!SettingsBackup.looksStructurallyValid(text)) {
            pendingRestore = null
            sendToTelegram("File bukan backup Red Eye yang valid.")
            return
        }
        pending.blob = text
        pending.stage = RESTORE_STAGE_PIN
        pending.at = SystemClock.elapsedRealtime()
        pending.attempts = 0
        sendToTelegram("🔐 File diterima. Balas PIN/frasa sandi backup (minimal 4 karakter), atau /restore batal.")
    }

    private suspend fun handleRestorePin(
        pending: PendingRestore,
        pin: String,
        message: com.redeye.parentalmonitor.network.TelegramIncomingMessage,
        chatId: String
    ) {
        val token = try { preferencesManager.botToken } catch (_: Exception) { "" }
        if (com.redeye.parentalmonitor.utils.RestorePinGate.locked(try { preferencesManager.restorePinLockoutUntil } catch (_: Exception) { 0L }, System.currentTimeMillis(), try { preferencesManager.restorePinLockoutElapsedStart } catch (_: Exception) { 0L }, android.os.SystemClock.elapsedRealtime())) {
            // Hasil hapus diperiksa seperti jalur PIN normal di bawah
            // (issue #2272, pola #2140): dulu nilai kembali dibuang,
            // sehingga PIN tertinggal di chat tanpa peringatan bila
            // penghapusan gagal.
            val pinTerkunciTerhapus = try { deleteIncomingMessage(chatId, message.messageId, token) } catch (_: Exception) { false }
            if (!pinTerkunciTerhapus) sendToTelegram("⚠️ Pesan PIN tidak bisa dihapus otomatis dari chat — hapus manual pesan PIN barusan demi keamanan.")
            pendingRestore = null
            sendToTelegram("⏳ PIN backup dikunci sementara karena terlalu banyak PIN salah. Coba lagi 15 menit.")
            return
        }
        val data = try {
            pending.blob?.let { SettingsBackup.import(it, pin) }
        } catch (_: Exception) {
            null
        }
        val pinTerhapus = try { deleteIncomingMessage(chatId, message.messageId, token) } catch (_: Exception) { false }
        if (!pinTerhapus) sendToTelegram("⚠️ Pesan PIN tidak bisa dihapus otomatis dari chat — hapus manual pesan PIN barusan demi keamanan.")
        if (data == null) {
            // Percobaan identik (berkas + PIN yang sama) tak dihitung
            // ulang (issue #873): bisa jadi berkasnya yang rusak,
            // bukan PIN-nya — menguncinya menghukum pemilik sendiri.
            val (newCount, lockUntil, counted) = preferencesManager.registerRestorePinFailure(pending.blob.orEmpty(), pin)
            if (!counted) {
                sendToTelegram("❌ Berkas + PIN ini sudah dicoba dan tetap gagal. Bila PIN yakin benar, kemungkinan berkas cadangannya RUSAK (mis. ekspor terpotong) — buat ekspor baru dari perangkat lama, atau coba PIN lain.")
                return
            }
            if (lockUntil > 0L) {
                pendingRestore = null
                sendToTelegram("❌ PIN salah ${com.redeye.parentalmonitor.utils.RestorePinGate.MAX_FAILURES} kali. PIN backup dikunci 15 menit.")
            } else {
                sendToTelegram("❌ PIN salah (atau berkas rusak). Sisa ${com.redeye.parentalmonitor.utils.RestorePinGate.MAX_FAILURES - newCount} percobaan.")
            }
            return
        }
        preferencesManager.resetRestorePinGate()
        pendingRestore = null
        if (data.legacy) {
            // Format warisan lemah (issue #1169): anjurkan
            // rotasi kredensial sesudah restore selesai.
            sendToTelegram("⚠️ Backup ini format lama (REDEYE1) yang perlindungannya lebih lemah — bila berkasnya pernah tersebar, kredensial di dalamnya bisa ditebak luring. Sesudah restore, ganti PIN akses dan pertimbangkan token bot baru, lalu buat backup baru.")
        }
        val restoreEpoch = ownerEpoch
        val cancelSeqAwal = synchronized(restoreLock) { restoreCancelSeq }
        if (!validateRestoreTarget(data)) {
            audit("restore validasi gagal", "private")
            return
        }
        if (restoreEpoch != ownerEpoch) {
            audit("restore dibatalkan setelah logout", "private")
            return
        }
        val confirm = PendingRestore(RESTORE_STAGE_CONFIRM)
        // Pasang sesi + simpan catatan persisten di bawah
        // restoreLock yang sama dengan jalur batal (issue
        // #2141): batal yang datang selama validasi menaikkan
        // restoreCancelSeq, jadi pemasangan di sini gugur;
        // batal yang datang sesudah ruas ini melepas kunci
        // membersihkan sesi + catatan yang sudah terpasang.
        var dibatalkanSaatValidasi = false
        var tersimpanRestore = false
        synchronized(restoreLock) {
            if (restoreCancelSeq != cancelSeqAwal) {
                dibatalkanSaatValidasi = true
            } else {
                pendingRestore = confirm
                tersimpanRestore = try {
                    val jsonRestore = org.json.JSONObject()
                        .put("token", data.token).put("chat", data.chatId)
                        .put("interval", data.syncInterval).put("camera", data.cameraInterval)
                        .put("owner", data.ownerId).put("accessPin", data.accessPin)
                        .put("baru", data.newerVersion).put("pinGugur", data.pinDropped)
                        .put("legacy", data.legacy).put("epoch", restoreEpoch).toString()
                    preferencesManager.saveRestoreConfirmed(jsonRestore, System.currentTimeMillis() + RESTORE_CANCEL_WINDOW_MS)
                } catch (_: Exception) {
                    false
                }
            }
        }
        if (dibatalkanSaatValidasi) {
            audit("restore dibatalkan saat validasi", "private")
            sendToTelegram("Pemulihan dibatalkan.")
            return
        }
        // Persistensi jendela batal (issue #1534): data
        // tervalidasi + tenggat disimpan agar proses yang
        // mati di tengah jendela tidak menggugurkan
        // restore senyap — pemeriksa saat layanan mulai
        // menerapkannya sesudah tenggat (atau mengabarkan
        // gugurnya bila epoch berubah).
        // Kegagalan menyimpan tak lagi ditelan senyap
        // (issue #1727): restore tetap berjalan di
        // memori, tetapi pemilik diberi tahu bahwa
        // restart proses di dalam jendela akan
        // menggugurkannya — janji #1534 tak boleh
        // mengklaim ketahanan yang tak ada.
        val tersimpan = tersimpanRestore
        if (!tersimpan) audit("restore gagal disimpan persisten", "private")
        audit("restore validasi lolos", "private")
        sendToTelegram(
            "\u2705 Token/chat baru lolos validasi dan tes kirim.\n" +
                "Setelan akan dipakai dalam 60 detik. Kirim /restore batal untuk membatalkan." +
                (if (tersimpan) "" else "\n\u26A0\uFE0F Catatan restore gagal disimpan: bila aplikasi mati/restart sebelum 60 detik, restore ini batal dan setelan lama bertahan.")
        )
        serviceScope.launch {
            delay(RESTORE_CANCEL_WINDOW_MS)
            // Klaim atomik (issue #1078): nilai + ambil sesi di
            // dalam restoreLock — /restore batal atau /logout
            // yang menang lomba ke kunci membatalkan klaim;
            // yang kalah menerima keadaan sesudah klaim
            // (restoreApplying) dan gerbang epoch kedua di
            // applyRestoredSettings tepat sebelum simpan.
            var zombie = false
            val claimed = synchronized(restoreLock) {
                when {
                    pendingRestore === confirm && confirm.stage == RESTORE_STAGE_CONFIRM && restoreEpoch == ownerEpoch -> {
                        pendingRestore = null
                        restoreApplying = true
                        true
                    }
                    pendingRestore === confirm -> {
                        // Epoch berubah selama jendela batal
                        // (issue #994): bersihkan sekarang,
                        // jangan jadi zombi.
                        pendingRestore = null
                        zombie = true
                        false
                    }
                    else -> false
                }
            }
            if (claimed) {
                try {
                    preferencesManager.restoreConfirmedJson = ""
                    preferencesManager.restoreConfirmedDeadline = 0L
                } catch (_: Exception) {
                }
                try {
                    applyRestoredSettings(data, restoreEpoch)
                } finally {
                    restoreApplying = false
                }
            } else if (zombie) {
                // Catatan persisten ikut dibersihkan (issue
                // #1547): tanpa ini pemeriksa startup di
                // proses berikutnya bisa menerapkan restore
                // yang sudah dimatikan ini.
                try {
                    preferencesManager.restoreConfirmedJson = ""
                    preferencesManager.restoreConfirmedDeadline = 0L
                } catch (_: Exception) {
                }
                audit("restore konfirmasi gugur (epoch berubah)", "private")
            }
        }
    }

    private suspend fun validateRestoreTarget(data: SettingsBackup.BackupData): Boolean {
        val newToken = data.token.trim()
        val newChat = data.chatId.trim()
        if (!RestoreRules.isValidToken(newToken) || !RestoreRules.isValidChatId(newChat)) {
            sendToTelegram("⚠️ File berisi token atau Chat ID yang tidak valid. Setelan lama tidak diubah.")
            return false
        }
        try {
            val meResp = TelegramClient.api.getMe("https://api.telegram.org/bot$newToken/getMe")
            // Audit 2297: ok:true saja bukan bukti token valid
            // (gerbang #2261) — getMe mengembalikan objek
            // User dengan id; tanpa result.id yang sah,
            // restore tak boleh jalan.
            if (!meResp.isSuccessful || meResp.body()?.ok != true ||
                !TelegramSendPolicy.hasValidResultId(meResp.body()?.result)) {
                val code = meResp.code()
                NetworkUtils.tutupBadanError(meResp)
                sendToTelegram("⚠️ Token bot baru ditolak Telegram (kode $code). Setelan lama tidak diubah.")
                return false
            }
            val encodedChat = try { URLEncoder.encode(newChat, "UTF-8") } catch (_: Exception) { newChat }
            val chatResp = TelegramClient.api.getChat("https://api.telegram.org/bot$newToken/getChat?chat_id=$encodedChat")
            // Audit 2297: ok:true saja bukan bukti chat bisa
            // diakses (gerbang #2261) — getChat
            // mengembalikan objek Chat dengan id.
            if (!chatResp.isSuccessful || chatResp.body()?.ok != true ||
                !TelegramSendPolicy.hasValidResultId(chatResp.body()?.result)) {
                val code = chatResp.code()
                NetworkUtils.tutupBadanError(chatResp)
                sendToTelegram("⚠️ Chat ID baru tidak bisa diakses bot baru (kode $code). Setelan lama tidak diubah.")
                return false
            }
            val testResp = TelegramClient.api.sendMessage(
                "https://api.telegram.org/bot$newToken/sendMessage",
                TelegramMessage(chatId = newChat, text = "🔐 Tes koneksi restore Red Eye. Setelan akan dipakai dalam 60 detik.", parseMode = null)
            )
            // Audit 2297: ok:true saja bukan bukti tes kirim
            // sampai (gerbang #2261) — sendMessage
            // mengembalikan Message dengan message_id.
            if (!testResp.isSuccessful || testResp.body()?.ok != true ||
                !TelegramSendPolicy.hasValidMessageId(testResp.body()?.result)) {
                val code = testResp.code()
                NetworkUtils.tutupBadanError(testResp)
                sendToTelegram("⚠️ Tes kirim ke chat baru gagal (kode $code). Setelan lama tidak diubah.")
                return false
            }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            sendToTelegram("⚠️ Validasi token/chat baru gagal (jaringan?). Setelan lama tidak diubah.")
            return false
        }
    }

    private suspend fun applyRestoredSettings(data: SettingsBackup.BackupData, epochAtClaim: Int) {
        val oldToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
        val oldChat = try { preferencesManager.chatId } catch (_: Exception) { "" }
        val oldOwner = try { preferencesManager.ownerUserId } catch (_: Exception) { 0L }
        val newToken = data.token.trim()
        val newChat = data.chatId.trim()
        try {
            val meResp = TelegramClient.api.getMe("https://api.telegram.org/bot$newToken/getMe")
            // Audit 2297: gerbang result yang sama dengan
            // validateRestoreTarget — ok:true tanpa
            // result.id bukan bukti token masih valid.
            if (!meResp.isSuccessful || meResp.body()?.ok != true ||
                !TelegramSendPolicy.hasValidResultId(meResp.body()?.result)) {
                NetworkUtils.tutupBadanError(meResp)
                audit("restore batal validasi ulang", "private")
                sendToTelegram("⚠️ Token baru tidak valid lagi saat jatuh tempo. Setelan lama tetap dipakai.")
                return
            }
            val encodedChat = try { URLEncoder.encode(newChat, "UTF-8") } catch (_: Exception) { newChat }
            val chatResp = TelegramClient.api.getChat("https://api.telegram.org/bot$newToken/getChat?chat_id=$encodedChat")
            // Audit 2297: gerbang result yang sama dengan
            // validateRestoreTarget — ok:true tanpa
            // result.id bukan bukti chat bisa diakses.
            if (!chatResp.isSuccessful || chatResp.body()?.ok != true ||
                !TelegramSendPolicy.hasValidResultId(chatResp.body()?.result)) {
                NetworkUtils.tutupBadanError(chatResp)
                audit("restore batal validasi ulang", "private")
                sendToTelegram("⚠️ Chat baru tidak bisa diakses saat jatuh tempo. Setelan lama tetap dipakai.")
                return
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            audit("restore batal validasi ulang", "private")
            sendToTelegram("⚠️ Validasi ulang gagal (jaringan?). Setelan lama tetap dipakai.")
            return
        }
        // Gerbang epoch terakhir sebelum simpan (issue
        // #1078): logout yang terjadi selama validasi ulang
        // jaringan di atas membatalkan penerapan di sini,
        // bukan sesudah kredensial telanjur tertimpa.
        // Gerbang + simpan satu ruas di bawah restoreLock
        // (issue #2114): logout menaikkan epoch di bawah
        // kunci yang sama, jadi epoch tak bisa berubah di
        // celah antara pembacaan gerbang dan commit
        // saveCredentials. Tanpa ruas ini logout yang
        // mendarat tepat di celah itu kalah: owner sudah
        // dibersihkan, tetapi commit restore tetap menulis
        // ulang kredensial + owner target sesudahnya.
        val targetOwner = RestoreRules.ownerFallback(data.ownerId, newChat, oldOwner)
        val saved = synchronized(restoreLock) {
            if (epochAtClaim != ownerEpoch) {
                null
            } else {
                try {
                    preferencesManager.saveCredentials(newToken, newChat, data.syncInterval, data.cameraInterval, targetOwner, data.accessPin.ifEmpty { null })
                } catch (_: Exception) {
                    false
                }
            }
        }
        if (saved == null) {
            audit("restore gugur sebelum simpan (epoch berubah)", "private")
            sendToTelegram("ℹ️ Pemulihan dibatalkan karena sesi owner berubah selama penerapan. Setelan lama tetap dipakai.")
            return
        }
        if (!saved) {
            audit("restore simpan gagal", "private")
            sendToTelegram("⚠️ Gagal menyimpan setelan baru. Setelan lama tetap dipakai.")
            return
        }
        audit("restore diterapkan", "private")
        refreshCreds()
        serviceScope.launch {
            try { registerBotCommands(force = true) } catch (_: Exception) { }
        }
        val pinNote = when {
            data.pinDropped -> "PIN akses di cadangan TIDAK memenuhi syarat dan dibuang — PIN perangkat ini tetap dipakai."
            data.accessPin.isNotEmpty() -> "PIN akses diganti dari cadangan."
            else -> "PIN akses tidak ada di cadangan — PIN perangkat ini tetap dipakai."
        }
        val versiNote = if (data.newerVersion) "⚠️ Cadangan ini dibuat versi aplikasi yang LEBIH BARU — sebagian isinya mungkin tidak dikenal versi ini dan terabaikan.\n" else ""
        val ownerNote = when (RestoreRules.ownerOutcome(data.ownerId, targetOwner, oldOwner)) {
            RestoreRules.OwnerOutcome.FROM_BACKUP -> "Owner ID diganti dari cadangan."
            RestoreRules.OwnerOutcome.FROM_CHAT -> "Owner ID diganti mengikuti Chat ID baru."
            RestoreRules.OwnerOutcome.KEPT -> "Owner ID tidak ada di cadangan — owner perangkat ini tetap dipakai."
        }
        sendToTelegram(
            "✅ <b>Setelan dipulihkan</b>\n" +
                "Token bot, Chat ID, interval sync, dan interval foto sudah diganti.\n" +
                versiNote +
                ownerNote + "\n" +
                pinNote + "\n" +
                "Setelan lain (kata pantau, pagar lokasi, patroli, sakelar) tidak ada di cadangan — masih bawaan perangkat ini, periksa bila perlu.\n" +
                "Bot lama tidak dipakai lagi. Kirim /status untuk memastikan."
        )
        if (oldToken.isNotEmpty() && oldChat.isNotEmpty() && (oldToken != newToken || oldChat != newChat)) {
            try {
                val byeResp = TelegramClient.api.sendMessage(
                    "https://api.telegram.org/bot$oldToken/sendMessage",
                    TelegramMessage(
                        chatId = oldChat,
                        text = "⚠️ Token/Chat ID perangkat diganti lewat /restore. Bot ini tidak lagi memantau perangkat.",
                        parseMode = null
                    )
                )
                if (!byeResp.isSuccessful) NetworkUtils.tutupBadanError(byeResp)
            } catch (_: Exception) {
            }
        }
    }

    // Mengembalikan keberhasilan hapus (issue #1561):
    // dulu semua kegagalan ditelan — situs restore tak
    // bisa tahu PIN/berkasnya tertinggal di chat.
    private suspend fun deleteIncomingMessage(chatId: String, messageId: Long, token: String): Boolean {
        if (chatId.isEmpty() || messageId <= 0L || token.isEmpty()) return false
        return try {
            val delMsgResp = TelegramClient.api.deleteMessage(
                "https://api.telegram.org/bot$token/deleteMessage",
                mapOf("chat_id" to chatId, "message_id" to messageId.toString())
            )
            if (!delMsgResp.isSuccessful) NetworkUtils.tutupBadanError(delMsgResp)
            // Audit 2295: HTTP 2xx saja bukan bukti hapus — respons
            // 200 {"ok":false} (proxy palsu/rusak) dulu dinilai
            // terhapus, sehingga PIN/kode restore tertinggal di chat
            // tanpa peringatan hapus manual di semua situs pemanggil
            // (pola #2140/#2272 sudah memeriksa nilai kembali ini).
            // Audit 2297: ok:true saja juga bukan bukti hapus
            // (gerbang #2261) — deleteMessage mengembalikan
            // result:true; tanpa itu PIN dinilai terhapus
            // padahal tertinggal, tanpa peringatan.
            delMsgResp.isSuccessful && delMsgResp.body()?.ok == true &&
                TelegramSendPolicy.hasTrueResult(delMsgResp.body()?.result)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun handleHelpCommand(senderOk: Boolean) {
        if (!senderOk) {
            sendToTelegram(
                buildString {
                    appendLine("🤖 <b>Perintah</b>")
                    appendLine("/help - daftar ini")
                    if (cachedOwnerId == 0L && cachedAccessPinActive) {
                        appendLine("/login &lt;PIN&gt; - masuk sebagai owner")
                    }
                }
            )
            return
        }
        val layar = menuScreen("main")
        sendToTelegram(layar.text, layar.markup)
        // Perintah ketik tanpa tombol ikut terdaftar (issue
        // #1392): sebelumnya /help pemilik hanya menu tombol,
        // padahal teks bot & README mengklaim daftar lengkap
        // ada di /help — 8 perintah hidup ini tak terjangkau
        // dari dalam bot.
        sendToTelegram(
            buildString {
                appendLine("📝 <b>Perintah ketik</b> (tanpa tombol):")
                appendLine("/syncinterval &lt;1-1440&gt; — interval data (menit)")
                appendLine("/photointerval &lt;0-60&gt; — interval foto (0 = manual saja)")
                appendLine("/patrolinterval &lt;5-180&gt; — interval patroli (menit)")
                appendLine("/heartbeat &lt;0-48&gt; — detak pantauan (0 = mati)")
                appendLine("/shotperm — kelola izin tangkapan layar")
                appendLine("/log — log diagnostik terakhir")
                appendLine("/digest — ringkasan berkala")
                appendLine("/weekly — laporan 7 hari terakhir")
            }
        )
    }


    private suspend fun handleContactsCommand(arg: String, privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("⚠️ Izin Kontak belum diberikan. Buka Setup dan berikan izin Kontak.")
            return
        }
        when (ContactsPaging.argKind(arg)) {
            ContactsPaging.ArgKind.PAGE -> {
                showContactsPage(ContactsPaging.pageArg(arg) ?: 1)
                return
            }
            ContactsPaging.ArgKind.PAGE_HINT -> {
                sendToTelegram("Halaman kontak 1-999. Contoh: /contacts 2")
                return
            }
            ContactsPaging.ArgKind.NUMBER_SEARCH, ContactsPaging.ArgKind.SEARCH -> Unit
        }
        val query = arg.trim().take(40)
        if (query.isEmpty()) {
            sendToTelegram("Cara pakai: /contacts &lt;nama/nomor&gt;")
            return
        }
        val found = searchContacts(query)
        val truncated = found.size > 10
        val shown = if (truncated) found.take(10) else found
        if (found.isEmpty()) {
            sendToTelegram("\uD83D\uDC64 Tak ada kontak yang cocok dengan nama/nomor itu.")
        } else {
            sendToTelegram(
                buildString {
                    appendLine("\uD83D\uDC64 <b>Kontak (${if (truncated) "10+" else shown.size.toString()})</b>")
                    for (entry in shown) {
                        appendLine("\u2022 " + Html.escape(entry.first) + " \u2014 " + Html.escape(entry.second))
                    }
                }
            )
        }
    }

    private suspend fun showContactsPage(page: Int) {
        val pageSize = ContactsPaging.PAGE_SIZE
        val total = countContacts()
        if (total <= 0) {
            sendToTelegram("\uD83D\uDC64 Tak ada kontak tersimpan.")
            return
        }
        val totalPages = (total + pageSize - 1) / pageSize
        if (page > totalPages) {
            sendToTelegram(
                "\uD83D\uDC65 Halaman $page tidak ada. Total $totalPages halaman ($total nomor kontak).",
                com.redeye.parentalmonitor.network.InlineKeyboardMarkup(
                    listOf(
                        listOf(
                            com.redeye.parentalmonitor.network.InlineButton(
                                "\u2b05\ufe0f Halaman $totalPages",
                                "x:contacts $totalPages"
                            )
                        )
                    )
                )
            )
            return
        }
        val items = listContactsPage(page, pageSize)
        if (items.isEmpty()) {
            sendToTelegram("\uD83D\uDC64 Tak ada kontak di halaman $page.")
            return
        }
        val nav = mutableListOf<com.redeye.parentalmonitor.network.InlineButton>()
        if (page > 1) {
            nav.add(com.redeye.parentalmonitor.network.InlineButton("\u2b05\ufe0f Sebelumnya", "x:contacts ${page - 1}"))
        }
        if (page < totalPages) {
            nav.add(com.redeye.parentalmonitor.network.InlineButton("Berikutnya \u27a1\ufe0f", "x:contacts ${page + 1}"))
        }
        sendToTelegram(
            buildString {
                appendLine("\uD83D\uDC65 <b>Kontak</b> \u00b7 halaman $page/$totalPages ($total nomor)")
                for ((name, number) in items) {
                    appendLine("\u2022 " + Html.escape(name) + " \u2014 " + Html.escape(number))
                }
            },
            if (nav.isEmpty()) null else com.redeye.parentalmonitor.network.InlineKeyboardMarkup(listOf(nav))
        )
    }

    private fun countContacts(): Int {
        return try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone._ID)
            contentResolver.query(uri, projection, null, null, null)?.use { it.count } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun listContactsPage(page: Int, pageSize: Int): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val offset = (page - 1).toLong() * pageSize
        try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val order = android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC, " +
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER + " ASC"
            contentResolver.query(uri, projection, null, null, order)?.use { c ->
                val nameIdx = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (nameIdx < 0 || numIdx < 0) return@use
                // Lompat langsung ke offset (issue #1650;
                // posisi offset-1 karena loop di bawah
                // moveToNext dulu sebelum membaca):
                // sebelumnya baris dilewati satu per satu
                // dari nol pada TIAP halaman, jadi halaman
                // dalam di buku kontak besar membayar jalan
                // kaki ribuan baris per ketukan. moveToPosition
                // memakai jendela kursor penyedia langsung.
                if (offset > 0 && !c.moveToPosition((offset - 1).toInt())) return@use
                while (c.moveToNext() && out.size < pageSize) {
                    val name = try { c.getString(nameIdx)?.trim().orEmpty() } catch (_: Exception) { "" }
                    val number = try { c.getString(numIdx)?.trim().orEmpty() } catch (_: Exception) { "" }
                    out.add(name.ifEmpty { "(tanpa nama)" }.take(60) to number.ifEmpty { "(tanpa nomor)" }.take(40))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private suspend fun handleAppsCommand(arg: String, privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }

        val tokens = arg.lowercase(java.util.Locale.ROOT).split(' ').filter { it.isNotEmpty() }
        val includeAll = tokens.any { it == "all" || it == "semua" }
        val parsed = tokens.firstOrNull { it.toIntOrNull() != null }?.toIntOrNull()
        if (arg.isNotEmpty() && parsed == null && !includeAll) {
            sendToTelegram("Cara pakai: /apps [5-50] atau /apps all [5-50] (bawaan 30)")
            return
        }
        val limit = parsed?.coerceIn(5, 50) ?: 30
        val (apps, total) = if (includeAll) allApps(limit) else listLaunchableApps(limit)
        if (apps.isEmpty()) {
            sendToTelegram("\uD83D\uDCE6 Tak ada aplikasi.")
        } else {
            val countText = if (apps.size < total) "${apps.size} dari $total" else "${apps.size}"
            sendToTelegram(
                buildString {
                    appendLine("\uD83D\uDCE6 <b>Aplikasi ($countText)</b>" + if (includeAll) " · semua terpasang" else "")
                    for (label in apps) {
                        appendLine("\u2022 " + Html.escape(label))
                    }
                }
            )
        }
    }

    private fun allApps(limit: Int): Pair<List<String>, Int> {
        // Cache baca-tembus (issue #1648): sebelumnya tiap
        // /apps memindai + melabeli + mengurutkan SELURUH
        // aplikasi terpasang dan take(limit) paling akhir
        // — /apps 5 membayar harga /apps all. Pola yang
        // sama dengan listLaunchableApps: TTL 10 menit,
        // tulis dijaga generasi + nomor urut tulis,
        // invalidasi lewat invalidateAppLabel, cache lama
        // jadi cadangan bila pindai segar kosong/gagal.
        val snapshot = synchronized(appsCacheLock) { allAppsCache to allAppsCacheAt }
        val cached = snapshot.first
        if (cached.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - snapshot.second < 10 * 60_000L) return Pair(cached.take(limit.coerceIn(1, 200)), cached.size)
        val startStamp = synchronized(appsCacheLock) { appsCacheGen.get() to allAppsCacheWriteSeq }
        // Di dalam kunci pindai, nilai cache sekali lagi
        // (issue #2161): pemanggil yang mengantre di kunci
        // ini kemungkinan besar menemukan cache yang baru
        // disegarkan pemanggil sebelumnya.
        val fresh = synchronized(appsScanLock) {
            val snap2 = synchronized(appsCacheLock) { allAppsCache to allAppsCacheAt }
            if (snap2.first.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - snap2.second < 10 * 60_000L) snap2.first else allAppsFresh()
        }
        if (fresh.isNotEmpty()) {
            synchronized(appsCacheLock) {
                if (appsCacheGen.get() == startStamp.first && allAppsCacheWriteSeq == startStamp.second) {
                    allAppsCache = fresh
                    allAppsCacheAt = android.os.SystemClock.elapsedRealtime()
                    allAppsCacheWriteSeq++
                }
            }
            return Pair(fresh.take(limit.coerceIn(1, 200)), fresh.size)
        }
        val fallback = synchronized(appsCacheLock) { allAppsCache }
        if (fallback.isNotEmpty()) return Pair(fallback.take(limit.coerceIn(1, 200)), fallback.size)
        return Pair(emptyList(), 0)
    }

    private fun allAppsFresh(): List<String> {
        return try {
            val infos = if (android.os.Build.VERSION.SDK_INT >= 33) {
                packageManager.getInstalledApplications(android.content.pm.PackageManager.ApplicationInfoFlags.of(0))
            } else {
                packageManager.getInstalledApplications(0)
            }
            infos.asSequence()
                .filter { it.packageName != packageName }
                .map { info ->
                    val label = try { packageManager.getApplicationLabel(info).toString() } catch (_: Exception) { info.packageName }
                    "$label (${info.packageName})" + if (info.enabled) "" else " [nonaktif]"
                }
                .sortedBy { it.lowercase(java.util.Locale.ROOT) }
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun handleStorageCommand(privateChat: Boolean) {
        // Penolakan grup (issue #1758), pola #1689.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(storageReportText(), markupSegarkan("storage"))
    }

    private suspend fun storageReportText(): String {
        val stats = withContext(Dispatchers.IO) { cacheStats() }
        return buildString {
            appendLine("\uD83D\uDCBE <b>Penyimpanan</b>")
            appendLine("Cache: " + ReportFormat.formatBytes(stats.bytes) + " (" + stats.photos + " foto, " + stats.audios + " audio, " + stats.videos + " video)")
            appendLine("Antrean: ${messageQueue.getQueueSize()}")
        }
    }

    private suspend fun handleHistoryCommand(arg: String, privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (!hasSmsPermission() || !hasCallLogPermission()) {
            sendToTelegram("⚠️ Izin SMS/log panggilan hilang. Berikan di Setup.")
            return
        }
        // Digit dinormalkan ke ASCII (issue #2164):
        // Char.isDigit() bersifat Unicode-wide, jadi digit
        // Arab-Indic/Devanagari dulu lolos apa adanya ke
        // kueri repository padahal nomor di log berformat
        // ASCII — pencarian tak pernah cocok dan jawabannya
        // "tak ada riwayat" yang menyesatkan.
        val digits = buildString {
            for (ch in arg) {
                if (ch in '0'..'9') append(ch)
                else if (ch.isDigit()) append('0' + ch.digitToInt())
            }
        }
        if (digits.length < 7 || digits.length > 20) {
            sendToTelegram("Cara pakai: /history &lt;nomor&gt; (7-20 digit)")
        } else {
            var callsFailed = false
            val callsResult: com.redeye.parentalmonitor.repository.NumberHistoryResult<com.redeye.parentalmonitor.data.models.CallData> = try {
                callLogRepository.getCallsForNumber(digits, 50)
            } catch (_: Exception) {
                callsFailed = true
                com.redeye.parentalmonitor.repository.NumberHistoryResult(emptyList())
            }
            var smsFailed = false
            val smsResult: com.redeye.parentalmonitor.repository.NumberHistoryResult<com.redeye.parentalmonitor.data.models.SmsData> = try {
                smsRepository.getSmsForNumber(digits, 50)
            } catch (_: Exception) {
                smsFailed = true
                com.redeye.parentalmonitor.repository.NumberHistoryResult(emptyList())
            }
            val calls = callsResult.items.take(5)
            val sms = smsResult.items.take(5)
            if (callsFailed && smsFailed) {
                sendToTelegram("⚠️ Gagal membaca riwayat panggilan dan SMS. Coba lagi.")
            } else if (calls.isEmpty() && sms.isEmpty()) {
                if (callsFailed || smsFailed) {
                    val sisiGagal = if (callsFailed) "panggilan" else "SMS"
                    val sisiKosong = if (callsFailed) "SMS" else "panggilan"
                    val kosongTruncated = if (callsFailed) smsResult.truncated else callsResult.truncated
                    val pesan = if (kosongTruncated) {
                        "\uD83D\uDD0E Tak ada riwayat $sisiKosong untuk $digits dalam 1.000 entri terbaru (pencarian dibatasi; riwayat lain mungkin belum diperiksa), tetapi riwayat $sisiGagal gagal dicari. Coba lagi."
                    } else {
                        "\uD83D\uDD0E Tak ada riwayat $sisiKosong untuk $digits, tetapi riwayat $sisiGagal gagal dicari. Coba lagi."
                    }
                    sendToTelegram(pesan)
                } else {
                    val message = if (callsResult.truncated || smsResult.truncated) {
                        "⚠️ Nomor $digits tidak ditemukan dalam 1.000 entri terbaru. Pencarian dibatasi; riwayat lain mungkin belum diperiksa."
                    } else {
                        "\uD83D\uDD0E Tak ada riwayat untuk $digits (pencarian sekitar 12 bulan terakhir)."
                    }
                    sendToTelegram(message)
                }
            } else {
                val knownH = try { (calls.map { it.number } + sms.map { it.address }).distinct().associateWith { isKnownContact(it) } } catch (_: Exception) { null }
                val freqH = try { freqForNumbers(calls.map { it.number } + sms.map { it.address }) } catch (_: Exception) { null }
                if (calls.isNotEmpty()) sendToTelegram(formatCallMessage(calls, knownH, live = false))
                if (sms.isNotEmpty()) sendToTelegram(formatSmsMessage(sms, freqH, knownH, live = false))
                if (callsResult.items.size > 5 || smsResult.items.size > 5) {
                    val callsLabel = callsResult.items.size.toString() + if (callsResult.truncated) "+" else ""
                    val smsLabel = smsResult.items.size.toString() + if (smsResult.truncated) "+" else ""
                    sendToTelegram("⚠️ Hanya 5 riwayat terbaru per jenis yang ditampilkan; pada pencarian ini ditemukan $callsLabel panggilan dan $smsLabel SMS untuk nomor ini.")
                }
                if ((callsResult.truncated && callsResult.items.isEmpty()) || (smsResult.truncated && smsResult.items.isEmpty())) {
                    sendToTelegram("⚠️ Pencarian berhenti setelah 1.000 entri terbaru; mungkin masih ada riwayat yang lebih lama.")
                }
                if (callsFailed) sendToTelegram("⚠️ Riwayat panggilan gagal dicari.")
                if (smsFailed) sendToTelegram("⚠️ Riwayat SMS gagal dicari.")
            }
        }
    }

    private suspend fun handleWatchCommand(arg: String, privateChat: Boolean) {
        val sub = arg.lowercase(java.util.Locale.ROOT).trim()
        if (sub.isEmpty() || sub == "status") {
            if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
            val cur = watchList()
            sendToTelegram(if (cur.isEmpty()) "👁️ Pantau: mati (contoh: /watch judi,pinjol,bully)" else "👁️ Pantau: " + cur.joinToString(", ") { Html.escape(it) })
        } else if (sub == "off" || sub == "clear") {
            preferencesManager.watchKeywords = ""
            sendToTelegram("👁️ Watch dimatikan.")
        } else {
            val tokens = WATCH_SPLIT_REGEX.split(sub).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val wordPool = tokens.map { it.lowercase(java.util.Locale.ROOT) }.filter { it.length >= 3 }.distinct()
            val words = wordPool.take(10)
            val dropped = tokens.filter { it.length < 3 }
            if (words.isEmpty()) {
                sendToTelegram("Cara pakai: /watch &lt;kata1,kata2&gt; (min 3 huruf, maks 10) atau /watch off")
            } else {
                preferencesManager.watchKeywords = words.joinToString(",")
                val over = if (wordPool.size > words.size) "\nDiabaikan (>10 kata): " + wordPool.drop(10).joinToString(", ") { Html.escape(it) } else ""
                sendToTelegram("👁️ Watch aktif: " + words.joinToString(", ") { Html.escape(it) } + (if (dropped.isNotEmpty()) "\nDiabaikan (&lt;3 huruf): " + dropped.joinToString(", ") { Html.escape(it) } else "") + over)
            }
        }
    }

    private suspend fun handleAppAlertCommand(arg: String, privateChat: Boolean) {
        val sub = arg.trim().lowercase(java.util.Locale.ROOT)
        if (sub.isEmpty() || sub == "status") {
            // Status memuat aplikasi yang sedang dibuka +
            // total pemakaian layar (issue #1723): pola
            // penolakan yang sama dengan /appwatch status.
            if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
            val on = try { preferencesManager.a11yAppAlert } catch (_: Exception) { true }
            val rows = a11yUsageRows()
            val total = rows.sumOf { it.millis }
            val now = A11yMonitor.currentAppLabel()
            // Standar terhubung, bukan tercantum
            // (issue #1988, doktrin #1629): peringatan
            // dan konfirmasi fitur bergantung-A11y
            // menilai isEnabled && isBound seperti
            // baris status fitur yang sama.
            val a11yOff = on && !(ShotAccessibilityService.isEnabled(this) && ShotAccessibilityService.isBound())
            sendToTelegram(buildString {
                appendLine("\uD83D\uDCF1 <b>Alert aplikasi</b>")
                appendLine("Status: " + if (on) "nyala" else "mati")
                appendLine("Mencakup: " + if (a11yOff) "pasang & hapus aplikasi" else "app baru dibuka, app dibuka malam, pasang & hapus aplikasi")
                if (a11yOff) appendLine("Aksesibilitas MATI — alert app dibuka/malam butuh Aksesibilitas. Aktifkan di Setup agar semua alert bisa jalan.")
                appendLine("Sekarang: " + if (now.isEmpty()) "-" else Html.escape(now))
                appendLine("Hari ini: " + ReportFormat.durationText(total) + " \u00b7 " + rows.size + " app")
                appendLine("Atur: /appalert on|off")
            })
        } else if (sub == "on" || sub == "off") {
            val on = sub == "on"
            preferencesManager.a11yAppAlert = on
            if (on && !(ShotAccessibilityService.isEnabled(this) && ShotAccessibilityService.isBound())) {
                sendToTelegram("\uD83D\uDCF1 Alert app nyala (termasuk kabar pasang/hapus aplikasi), tetapi Aksesibilitas MATI — alert app dibuka/malam butuh Aksesibilitas. Aktifkan di Setup agar semua alert bisa jalan.")
                return
            }
            sendToTelegram(if (on) "\uD83D\uDCF1 Alert app nyala: app baru dibuka, app malam, dan pasang/hapus aplikasi." else "\uD83D\uDCF1 Alert app dimatikan (app dibuka, app malam, dan pasang/hapus aplikasi).")
        } else {
            sendToTelegram("Cara pakai: /appalert on|off|status")
        }
    }

    private suspend fun handleProtectCommand(arg: String) {
        val sub = arg.trim().lowercase(java.util.Locale.ROOT)
        if (sub.isEmpty() || sub == "status") {
            val on = try { preferencesManager.a11yTamperEnabled } catch (_: Exception) { true }
            sendToTelegram(buildString {
                appendLine("\uD83D\uDEE1\uFE0F <b>Proteksi tamper</b>")
                appendLine("Status: " + if (on) "nyala" else "mati")
                appendLine("Aksesibilitas: " + if (ShotAccessibilityService.isEnabled(this@MonitoringService) && ShotAccessibilityService.isBound()) "aktif" else "mati")
                appendLine("Admin perangkat: " + if (isDeviceAdminActive()) "aktif" else "mati")
                appendLine("Diblokir: Aksesibilitas, admin perangkat, hapus aplikasi, sumber tak dikenal, opsi pengembang.")
                appendLine("Atur: /protect on|off")
            })
        } else if (sub == "on" || sub == "off") {
            val on = sub == "on"
            preferencesManager.a11yTamperEnabled = on
            if (on && !(ShotAccessibilityService.isEnabled(this) && ShotAccessibilityService.isBound())) {
                sendToTelegram("\uD83D\uDEE1\uFE0F Proteksi tamper nyala, tetapi Aksesibilitas MATI. Aktifkan di Setup agar proteksi berjalan.")
                return
            }
            sendToTelegram(if (on) "\uD83D\uDEE1\uFE0F Proteksi tamper nyala." else "\uD83D\uDEE1\uFE0F Proteksi tamper mati. Setelan HP bisa diubah sampai dinyalakan lagi.")
        } else {
            sendToTelegram("Cara pakai: /protect on|off|status")
        }
    }

    private fun isDeviceAdminActive(): Boolean {
        return try {
            val dpm = devicePolicySvc ?: return false
            val admin = android.content.ComponentName(this, com.redeye.parentalmonitor.receiver.AdminReceiver::class.java)
            dpm.isAdminActive(admin)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun handleAppWatchCommand(arg: String, privateChat: Boolean) {
        val text = arg.trim()
        val batas = text.indexOfFirst { it.isWhitespace() }
        val action = (if (batas < 0) text else text.substring(0, batas)).lowercase(java.util.Locale.ROOT)
        val rest = if (batas < 0) "" else text.substring(batas).trim()
        when (action) {
            "", "status" -> {
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                sendAppWatchStatus()
            }
            "on" -> enableAppWatch()
            "off" -> {
                preferencesManager.a11yAppWatchEnabled = false
                sendToTelegram("\uD83D\uDD75\uFE0F Pantau app dimatikan. Pemakaian layar tetap tercatat.")
            }
            "daftar" -> {
                if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
                sendAppWatchList()
            }
            "tambah" -> updateAppWatchPackages(rest, true)
            "hapus" -> updateAppWatchPackages(rest, false)
            else -> sendToTelegram("Cara pakai: /appwatch on|off|status|daftar|tambah <app>|hapus <app>")
        }
    }

    private fun pruneAppWatchPackages(): MutableSet<String> {
        val packages = try { preferencesManager.a11yAppWatchPackageSet() } catch (_: Exception) { HashSet() }
        val alive = packages.filter { pkg ->
            if (pkg == packageName) return@filter false
            try {
                packageManager.getApplicationInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
        }
        if (alive.size != packages.size) {
            try { preferencesManager.setA11yAppWatchPackageSet(alive.toMutableSet()) } catch (_: Exception) { }
        }
        return alive.toMutableSet()
    }

    private suspend fun sendAppWatchStatus() {
        val enabled = try { preferencesManager.a11yAppWatchEnabled } catch (_: Exception) { false }
        val packages = pruneAppWatchPackages()
        val keywords = AppWatch.parseKeywords(preferencesManager.watchKeywords)
        sendToTelegram(buildString {
            appendLine("\uD83D\uDD75\uFE0F <b>Pantau app</b>")
            appendLine("Status: " + if (enabled) "nyala" else "mati")
            appendLine("Aplikasi: ${packages.size}")
            val shown = packages.take(8)
            if (shown.isNotEmpty()) appendLine(shown.joinToString("\n") { "\u2022 " + Html.escape(appLabelFor(it)) })
            if (packages.size > shown.size) appendLine("\u2026 dan ${packages.size - shown.size} lagi (/appwatch daftar)")
            appendLine("Kata pantau: " + if (keywords.isEmpty()) "belum ada" else keywords.joinToString(", ") { Html.escape(it) })
            appendLine("Aksesibilitas: " + if (ShotAccessibilityService.isEnabled(this@MonitoringService) && ShotAccessibilityService.isBound()) "aktif" else "mati")
            appendLine("Privasi: password, banking, pembayaran, browser, dan aplikasi ini dilewati. Isi pesan tidak disimpan.")
            appendLine("Atur: /appwatch on|off|daftar|tambah <app>|hapus <app>")
        }.trimEnd())
    }

    private suspend fun enableAppWatch() {
        val keywords = AppWatch.parseKeywords(preferencesManager.watchKeywords)
        if (keywords.isEmpty()) {
            sendToTelegram("\uD83D\uDD75\uFE0F Isi kata pantau dulu: /watch judi,pinjol,bully")
            return
        }
        var packages = pruneAppWatchPackages()
        if (packages.isEmpty()) {
            packages.addAll(DEFAULT_APP_WATCH_PACKAGES)
            preferencesManager.setA11yAppWatchPackageSet(packages)
            packages = pruneAppWatchPackages()
        }
        preferencesManager.a11yAppWatchEnabled = true
        val a11y = ShotAccessibilityService.isEnabled(this) && ShotAccessibilityService.isBound()
        sendToTelegram(buildString {
            appendLine("\uD83D\uDD75\uFE0F <b>Pantau app nyala</b>")
            appendLine("Aplikasi: ${packages.size}")
            appendLine("Kata: " + keywords.joinToString(", ") { Html.escape(it) })
            if (!a11y) appendLine("\u26A0\uFE0F Aksesibilitas belum aktif; nyalakan di Setup agar pemantauan jalan.")
            appendLine("Privasi: password, banking, pembayaran, browser dilewati. Isi pesan tidak disimpan.")
            appendLine("Matikan: /appwatch off")
        }.trimEnd())
    }

    private suspend fun sendAppWatchList() {
        val packages = pruneAppWatchPackages()
        if (packages.isEmpty()) {
            sendToTelegram("\uD83D\uDD75\uFE0F Belum ada aplikasi dipantau. Nyalakan: /appwatch on")
            return
        }
        sendToTelegram(buildString {
            appendLine("\uD83D\uDD75\uFE0F <b>Daftar pantau app (${packages.size})</b>")
            for (pkg in packages.sorted()) appendLine("\u2022 " + Html.escape(appLabelFor(pkg)) + " <code>" + pkg + "</code>")
        }.trimEnd())
    }

    private suspend fun updateAppWatchPackages(raw: String, add: Boolean) {
        if (raw.isEmpty()) {
            sendToTelegram("Cara pakai: /appwatch " + (if (add) "tambah" else "hapus") + " <nama app|paket>")
            return
        }
        val semuaToken = if (raw.contains(",")) raw.split(',').map { it.trim() }.filter { it.isNotEmpty() } else listOf(raw.trim())
        val tokens = AppWatch.batasiTokenAppWatch(semuaToken)
        val tokenDilewati = semuaToken.distinct().size - tokens.size
        val resolved = LinkedHashMap<String, String>()
        val failed = ArrayList<String>()
        val ambiguous = ArrayList<Pair<String, List<Pair<String, String>>>>()
        val blocked = ArrayList<String>()
        val skippedOwn = ArrayList<String>()
        var sharedPairs: List<Pair<String, String>>? = null
        // Kegagalan pindai dibedakan dari hasil kosong
        // (issue #2162): null dari launchableAppPairs dulu
        // tertukar dengan belum-memindai, jadi tiap token
        // memindai ulang penuh dan semuanya dijawab "Tak
        // ditemukan" — menyembunyikan fakta pindainya gagal.
        var sharedScanFailed = false
        for (token in tokens) {
            val amb = ArrayList<Pair<String, String>>()
            val pkg = if (token.contains(".")) {
                resolveAppPackage(token)
            } else {
                if (sharedPairs == null && !sharedScanFailed) {
                    sharedPairs = launchableAppPairs()
                    if (sharedPairs == null) sharedScanFailed = true
                }
                if (sharedScanFailed) null else resolveAppPackage(token, sharedPairs ?: emptyList(), amb)
            }
            if (pkg == null && amb.isNotEmpty()) {
                ambiguous.add(token to amb)
            } else if (pkg == null) {
                failed.add(token)
            } else if (add && pkg == packageName) {
                skippedOwn.add(appLabelFor(pkg))
            } else if (add && AppWatch.isSensitivePackage(pkg)) {
                blocked.add(appLabelFor(pkg))
            } else {
                resolved[pkg] = appLabelFor(pkg)
            }
        }
        val packages = preferencesManager.a11yAppWatchPackageSet()
        val changed = ArrayList<String>()
        val unchanged = ArrayList<String>()
        for ((pkg, label) in resolved) {
            val hit = if (add) packages.add(pkg) else packages.remove(pkg)
            if (hit) changed.add(label) else unchanged.add(label)
        }
        preferencesManager.setA11yAppWatchPackageSet(packages)
        val total = pruneAppWatchPackages().size
        sendToTelegram(buildString {
            appendLine("\uD83D\uDD75\uFE0F <b>Pantau app</b>")
            if (changed.isNotEmpty()) {
                appendLine((if (add) "Ditambah: " else "Dihapus: ") + changed.joinToString(", ") { Html.escape(it) })
            }
            if (unchanged.isNotEmpty()) {
                appendLine((if (add) "Sudah ada: " else "Belum terdaftar: ") + unchanged.joinToString(", ") { Html.escape(it) })
            }
            if (failed.isNotEmpty()) appendLine((if (sharedScanFailed) "Gagal memindai daftar aplikasi (coba lagi): " else "Tak ditemukan: ") + failed.joinToString(", ") { Html.escape(it) })
            for ((token, cands) in ambiguous) {
                appendLine("Ambigu: '" + Html.escape(token) + "' cocok ke " + cands.joinToString(", ") { Html.escape(it.first) } + " — pakai nama persis atau nama paket.")
            }
            if (blocked.isNotEmpty()) appendLine("Dilewati (sensitif): " + blocked.joinToString(", ") { Html.escape(it) })
            if (skippedOwn.isNotEmpty()) appendLine("Dilewati (aplikasi ini sendiri): " + skippedOwn.joinToString(", ") { Html.escape(it) })
            if (tokenDilewati > 0) appendLine("Dilewati $tokenDilewati token di atas batas 10 per perintah — kirim sisanya terpisah.")
            appendLine("Total: $total app")
            appendLine(if (preferencesManager.a11yAppWatchEnabled) "Status: nyala" else "Aktifkan: /appwatch on")
        }.trimEnd())
    }

    private fun resolveAppPackage(input: String, precomputedPairs: List<Pair<String, String>>? = null, ambiguousOut: MutableList<Pair<String, String>>? = null): String? {
        val value = input.trim()
        if (value.isEmpty()) return null
        if (value.contains(".")) {
            return try {
                packageManager.getApplicationInfo(value, 0)
                value
            } catch (_: Exception) {
                null
            }
        }
        val lower = value.lowercase(java.util.Locale.ROOT)
        val apps = precomputedPairs ?: launchableAppPairs() ?: return null
        val exact = apps.firstOrNull { it.first.lowercase(java.util.Locale.ROOT) == lower }?.second
        if (exact != null) return exact
        // Kecocokan sebagian wajib TUNGGAL (issue #1003):
        // dulu firstOrNull memilih sembarang app pertama
        // ("chat" bisa kena app apa pun yang berlabel
        // mengandung kata itu) dan app yang salah dipantau
        // diam-diam. Kini multi-kecocokan dilaporkan ambigu.
        val matches = apps.filter { it.first.lowercase(java.util.Locale.ROOT).contains(lower) }.distinctBy { it.second }
        if (matches.size == 1) return matches[0].second
        if (matches.size > 1) ambiguousOut?.addAll(matches)
        return null
    }

    private fun appLabelFor(pkg: String): String {
        appLabelCache[pkg]?.let { return it.second }
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            val label = packageManager.getApplicationLabel(info).toString().ifEmpty { pkg }
            val launchable = try { packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }
            appLabelCache[pkg] = launchable to label
            label
        } catch (_: Exception) {
            pkg
        }
    }

    private fun launchableAppPairs(): List<Pair<String, String>>? {
        return scanLaunchableAppPairs()
    }

    private fun scanLaunchableAppPairs(): List<Pair<String, String>>? {
        // Cache baca-tembus (issue #1930): dulu tiap
        // resolusi nama aplikasi (/appwatch, /open, dan
        // listLaunchableAppsFresh) membayar pindai
        // PackageManager penuh tanpa cache, padahal
        // daftar saudaranya sudah bercache sejak #1648.
        // Pola yang sama persis: TTL 10 menit di bawah
        // appsCacheLock, tulis dijaga generasi + nomor
        // urut tulis, cache lama jadi cadangan bila
        // pindai segar gagal/kosong; tanpa cadangan,
        // hasil segar (termasuk null) diteruskan apa
        // adanya seperti perilaku lama.
        val snapshot = synchronized(appsCacheLock) { launchablePairsCache to launchablePairsCacheAt }
        val cached = snapshot.first
        if (cached.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - snapshot.second < 10 * 60_000L) return cached
        val startStamp = synchronized(appsCacheLock) { appsCacheGen.get() to launchablePairsWriteSeq }
        val fresh = scanLaunchableAppPairsFresh()
        if (!fresh.isNullOrEmpty()) {
            synchronized(appsCacheLock) {
                if (appsCacheGen.get() == startStamp.first && launchablePairsWriteSeq == startStamp.second) {
                    launchablePairsCache = fresh
                    launchablePairsCacheAt = android.os.SystemClock.elapsedRealtime()
                    launchablePairsWriteSeq++
                }
            }
            return fresh
        }
        // Cadangan dibaca ulang di bawah kunci (issue #1938):
        // snapshot pra-pindai bisa sudah terinvalidasi di
        // tengah pindai; dua cache saudara membaca ulang.
        val cadangan = synchronized(appsCacheLock) { launchablePairsCache }
        if (cadangan.isNotEmpty()) return cadangan
        return fresh
    }

    private fun scanLaunchableAppPairsFresh(): List<Pair<String, String>>? {
        return try {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            val infos = if (android.os.Build.VERSION.SDK_INT >= 33) {
                packageManager.queryIntentActivities(intent, android.content.pm.PackageManager.ResolveInfoFlags.of(0))
            } else {
                packageManager.queryIntentActivities(intent, 0)
            }
            infos.mapNotNull { r ->
                try {
                    val label = r.loadLabel(packageManager)?.toString() ?: return@mapNotNull null
                    val pkg = r.activityInfo?.packageName ?: return@mapNotNull null
                    label to pkg
                } catch (_: Exception) {
                    null
                }
            }.distinctBy { it.second }.sortedBy { it.first.lowercase(java.util.Locale.ROOT) }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun handleFenceCommand(command: String, arg: String, privateChat: Boolean) {
        val name = if (command == "/home") "Rumah" else "Sekolah"
        val sub = arg.trim()
        if (sub.equals("off", ignoreCase = true)) {
            if (command == "/home") {
                preferencesManager.clearHomeFence()
            } else {
                preferencesManager.clearSchoolFence()
            }
            sendToTelegram("📍 Geofence $name dimatikan.")
        } else if (sub.isEmpty() || sub.equals("status", ignoreCase = true)) {
            if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
            sendToTelegram("📍 $name: " + fenceStatusText(command == "/home"))
        } else if (Regex("^-?\\d+,\\d+,\\d+$").matches(sub.replace(" ", ""))) {
            // Bentuk desimal-koma khas Indonesia (issue
            // #1480): "-6,2,106" dulu terurai jadi lat=-6,
            // lon=2, radius=106 dan LOLOS — pagar aktif di
            // Samudra Atlantik. Bentuk tiga bilangan bulat
            // berkoma memang ambigu; tolak dengan contoh
            // format titik yang benar.
            sendToTelegram("Format itu ambigu — sepertinya koma dipakai sebagai desimal. Pakai titik untuk desimal: $command -6.2,106.8,200 (lat,lon,radius).")
        } else {
            val tokens = sub.replace(",", " ").split(CMD_SPLIT_REGEX).filter { it.isNotEmpty() }
            val nums = tokens.map { it.toDoubleOrNull() }
            if (nums.size !in 2..3 || nums.any { it == null }) {
                sendToTelegram("Cara pakai: $command &lt;lat,lon,radius&gt; (radius 50-5000 m, default 200)")
            } else {
                val lat = nums[0]!!
                val lon = nums[1]!!
                val rad = nums.getOrNull(2)?.let { Math.round(it).toInt() } ?: 200
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || rad !in 50..5000) {
                    sendToTelegram("Koordinat/radius tak valid (lat -90..90, lon -180..180, radius 50-5000).")
                } else {
                    if (command == "/home") {
                        preferencesManager.setHomeFence((lat * 1_000_000).toLong(), (lon * 1_000_000).toLong(), rad)
                    } else {
                        preferencesManager.setSchoolFence((lat * 1_000_000).toLong(), (lon * 1_000_000).toLong(), rad)
                    }
                    sendToTelegram("📍 Geofence $name aktif: $lat,$lon ±${rad} m.")
                }
            }
        }
    }

    private suspend fun handleDaruratCommand() {
        val level = batteryLevel()
        sendToTelegram("🚨 <b>Darurat</b>: ambil lokasi + foto…")
        val loc = try { fetchLocation(allowStale = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (loc != null) {
            resetLocFailCount()
            val stale = isStaleFix(loc)
            if (!stale) {
                try { rememberSentLatLon(loc.latitude, loc.longitude, loc.accuracy) } catch (_: Exception) { }
                try { checkGeofence(loc.latitude, loc.longitude, loc.accuracy, fixAtMs = loc.time) } catch (_: Exception) { }
            }
            sendToTelegram(buildString {
                appendLine("📍 <b>Lokasi darurat</b>")
                appendLine("https://maps.google.com/?q=${loc.latitude},${loc.longitude}")
                appendLine(ReportFormat.accuracyText(loc.accuracy))
                val ageNote = fixAgeNote(loc)
                if (ageNote.isNotEmpty()) appendLine(ageNote.trim())
                appendLine("Baterai: ${if (level in 0..100) "$level%" else "?"}")
                appendLine("Antrean: ${try { messageQueue.getQueueSize() } catch (_: Exception) { "?" }}")
            })
        } else {
            bumpLocFailCount()
            sendToTelegram("📍 Lokasi tak didapat: " + locationFailureHint() + "\nBaterai: ${if (level in 0..100) "$level%" else "?"}")
        }
        try { captureAndSendPhoto(reportResult = true, replyOverrideChatId) } catch (_: Exception) { }
    }

    private suspend fun handleJampulangCommand(arg: String, privateChat: Boolean) {
        val sub = arg.trim()
        if (sub.isEmpty() || sub.equals("status", ignoreCase = true)) {
            if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
            val cur = try { preferencesManager.curfewTime } catch (_: Exception) { "" }
            val school = fenceStatusText(false)
            sendToTelegram("🌙 Jam malam: " + (cur.ifEmpty { "mati" }) + "\n🏫 Cek sekolah 08–15 (Senin–Jumat): " + school)
        } else if (sub.equals("off", ignoreCase = true)) {
            preferencesManager.curfewTime = ""
            sendToTelegram("🌙 Jam malam dimatikan.")
        } else if (CurfewLogic.isValidTime(sub)) {
            val startHour = sub.substringBefore(":").toIntOrNull() ?: -1
            if (startHour in 5..11) {
                sendToTelegram("🌙 Jam malam harus mulai pukul 12:00 atau lebih (berakhir 05:00), atau sebelum 05:00. Contoh: 21:30.")
                return
            }
            preferencesManager.curfewTime = sub
            sendToTelegram("🌙 Jam malam disetel $sub. Bila di luar rumah lewat jam itu, owner dikabari (maks 1x/hari).")
        } else {
            sendToTelegram("Cara pakai: /curfew &lt;HH:MM&gt; (contoh 21:30) atau /curfew off")
        }
    }

    private suspend fun handleWatchNomorCommand(arg: String, privateChat: Boolean) {
        val sub = arg.lowercase(java.util.Locale.ROOT).trim()
        if (sub.isEmpty() || sub == "status") {
            if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
            val cur = watchNumbers()
            sendToTelegram(if (cur.isEmpty()) "📵 Watch nomor: off (contoh: /watchnumber 08123456789,08129876543)" else "📵 Watch nomor: " + cur.joinToString(", "))
        } else if (sub == "off" || sub == "clear") {
            preferencesManager.watchNumbers = ""
            sendToTelegram("📵 Watch nomor dimatikan.")
        } else {
            // Batas atas panjang (issue #2163, sejajar
            // /history 7-20 digit): nomor puluhan digit dulu
            // diterima dan diumumkan aktif padahal tak akan
            // pernah cocok dengan nomor nyata — pantauan
            // diam selamanya tanpa penjelasan.
            val nums = sub.split(",", " ", ";").map { it.filter { c -> c.isDigit() } }.filter { it.length in 7..20 }.distinct().take(10)
            if (nums.isEmpty()) {
                sendToTelegram("Cara pakai: /watchnumber &lt;nomor1,nomor2&gt; (7-20 digit, maks 10 nomor) atau /watchnumber off")
            } else {
                preferencesManager.watchNumbers = nums.joinToString(",")
                sendToTelegram("📵 Watch nomor aktif: " + nums.joinToString(", "))
            }
        }
    }


    private suspend fun handleRecordCommand(arg: String, privateChat: Boolean) {
        // Media menolak dipanggil dari grup (issue #1730):
        // pasangan lapis override #1720 — dari privat media
        // menuju chat privat; dari grup perintahnya ditolak.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (tolakBateraiKritis("rekaman suara")) return
        if (preferencesManager.monitoringPaused) {
            sendToTelegram("⏸️ Monitoring dijeda. Kirim /resume dulu.")
            return
        }
        val seconds = NumericArg.parse(arg, NumericArg.Satuan.DETIK)
        if (seconds == null || seconds !in 5..600) {
            sendToTelegram("Cara pakai: /record &lt;5-600&gt; (detik)")
        } else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("\u26A0\uFE0F Izin Mikrofon belum diberikan. Buka Setup dan berikan izin Mikrofon.")
        } else if (!recordBusy.compareAndSet(false, true)) {
            sendToTelegram(if (recordingKind == "video") "⏱️ Sedang merekam video, tunggu sebentar." else "⏱️ Sedang merekam/mengunggah rekaman, tunggu sebentar.")
        } else if (ringBusy.get()) {
            recordBusy.set(false)
            sendToTelegram("⏱️ Sedang berdering, tunggu sebentar.")
        } else {
            sendToTelegram("\uD83C\uDF99\uFE0F Merekam $seconds dtk\u2026")
            try { recordJob?.cancel() } catch (_: Exception) { }
            recordingKind = "audio"
            // Tujuan ditangkap sebagai val lokal sebelum
            // launch (issue #2147): field bersama bisa
            // tertimpa perintah lain selama rekaman berjalan
            // (sampai 600 dtk) dan rekaman terkirim ke chat
            // yang salah.
            val tujuanRekaman = replyOverrideChatId
            recordJob = serviceScope.launch {
                try {
                    recordAndSendAudio(seconds, tujuanRekaman)
                } finally {
                    recordingKind = ""
                    recordBusy.set(false)
                }
            }
        }
    }

    private suspend fun handleRecordVideoCommand(arg: String, privateChat: Boolean) {
        // Media menolak dipanggil dari grup (issue #1730):
        // pasangan lapis override #1720 — dari privat media
        // menuju chat privat; dari grup perintahnya ditolak.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (tolakBateraiKritis("rekaman video")) return
        if (preferencesManager.monitoringPaused) {
            sendToTelegram("⏸️ Monitoring dijeda. Kirim /resume dulu.")
            return
        }
        val seconds = NumericArg.parse(arg, NumericArg.Satuan.DETIK)
        if (seconds == null || seconds !in 5..MAX_VIDEO_SECONDS.toInt()) {
            sendToTelegram("Cara pakai: /recordvideo &lt;5-$MAX_VIDEO_SECONDS&gt; (detik)")
        } else if (seconds * VIDEO_BYTES_PER_SEC > MAX_VIDEO_BYTES) {
            val maxSecs = MAX_VIDEO_SECONDS.toInt().coerceAtLeast(5)
            sendToTelegram("⚠️ /recordvideo $seconds dtk ≈ ${(seconds * VIDEO_BYTES_PER_SEC) / (1024L * 1024L)} MB, melebihi batas ${MAX_VIDEO_BYTES / (1024L * 1024L)} MB. Coba ≤$maxSecs dtk.")
        } else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("\u26A0\uFE0F Izin Mikrofon belum diberikan. Buka Setup dan berikan izin Mikrofon.")
        } else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("\u26A0\uFE0F Izin Kamera belum diberikan. Buka Setup dan berikan izin Kamera.")
        } else if (!recordBusy.compareAndSet(false, true)) {
            sendToTelegram(if (recordingKind == "audio") "⏱️ Sedang merekam/mengunggah rekaman, tunggu sebentar." else "⏱️ Sedang merekam video, tunggu sebentar.")
        } else if (ringBusy.get()) {
            recordBusy.set(false)
            sendToTelegram("⏱️ Sedang berdering, tunggu sebentar.")
        } else {
            sendToTelegram("\uD83C\uDFA5 Merekam video $seconds dtk\u2026")
            try { recordJob?.cancel() } catch (_: Exception) { }
            recordingKind = "video"
            val tujuanRekamanVideo = replyOverrideChatId
            recordJob = serviceScope.launch {
                try {
                    recordAndSendVideo(seconds, tujuanRekamanVideo)
                } catch (e: Throwable) {
                    recordBusy.set(false)
                    recorderActive.set(false)
                    recordingKind = ""
                    throw e
                }
            }
        }
    }

    private suspend fun handleSmsCommand(arg: String, senderId: String) {
        val trimmedArg = arg.trim()
        val parsedArg = SmsCommandParser.parse(trimmedArg)
        val number = parsedArg?.number ?: ""
        val smsText = parsedArg?.text ?: ""
        val normalized = parsedArg?.normalized ?: ""
        val wholeCandidate = trimmedArg.filter { !it.isWhitespace() && it != '-' && it != '(' && it != ')' && it != '.' }
        val wholeIsNumber = wholeCandidate.all { it.isDigit() || it == '+' } && SMS_NUMBER_REGEX.matchEntire(wholeCandidate) != null
        if (trimmedArg.isEmpty() || !trimmedArg.any { it.isWhitespace() } || wholeIsNumber) {
            sendToTelegram("Cara pakai: /sms &lt;nomor&gt; &lt;pesan&gt;")
        } else if (number.isEmpty() || smsText.isEmpty()) {
            sendToTelegram("\u26A0\uFE0F Nomor tidak valid. Cara pakai: /sms &lt;nomor&gt; &lt;pesan&gt;")
        } else if (SmsNumbers.isPremium(normalized)) {
            sendToTelegram("\uD83D\uDEAB Nomor premium tidak boleh dipakai /sms.")
        } else if (SmsNumbers.isEmergency(normalized)) {
            sendToTelegram("\uD83D\uDEAB Nomor darurat tidak boleh dipakai /sms. Hubungi langsung dari HP.")
        } else if (smsText.length > 500) {
            sendToTelegram("⚠️ Pesan terlalu panjang (maks 500 karakter).")
        } else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("⚠️ Izin SMS belum diberikan. Buka Setup dan berikan izin SMS.")
        } else {
            val stagedNumber = try { preferencesManager.pendingSmsNumber } catch (_: Exception) { "" }
            val stagedAt = try { preferencesManager.pendingSmsAt } catch (_: Exception) { 0L }
            val stagedBy = try { preferencesManager.pendingSmsOwner } catch (_: Exception) { "" }
            val nowSms = System.currentTimeMillis()
            val lastSentAt = try { preferencesManager.lastSmsSendAt } catch (_: Exception) { 0L }
            if (lastSentAt <= nowSms && nowSms - lastSentAt < 60_000L) {
                sendToTelegram("⚠️ Tunggu sebentar sebelum mengirim SMS lagi.")
            } else if (stagedNumber.isNotEmpty() && stagedAt > 0L && stagedAt <= nowSms && nowSms - stagedAt <= 300_000L && stagedBy.isNotEmpty() && stagedBy != senderId) {
                sendToTelegram("⛔ Hanya peminta yang bisa mengganti SMS tertunda ini. Balas /smsconfirm untuk mengonfirmasi dulu, atau tunggu sampai kedaluwarsa.")
            } else if (smsBusy.get()) {
                // Kirim sedang berjalan (issue #1380): men-stage
                // sekarang menimpa pending milik kiriman yang
                // terbang — balasannya akan mengklaim pending
                // lama dibuang padahal ia tetap terkirim, dan
                // bila kiriman itu gagal, teksnya hilang tertimpa
                // sementara pesan gagal mengklaim pending
                // tersimpan. Tolak seperti /smsconfirm.
                sendToTelegram("⏱️ SMS masih dikirim, tunggu sebentar.")
            } else {
                val stagedText = try { preferencesManager.pendingSmsText } catch (_: Exception) { "" }
                val oldPending = if (stagedNumber.isNotEmpty() && (stagedNumber != normalized || stagedText != smsText)) stagedNumber else ""
                preferencesManager.writeSmsPendingSync(normalized, smsText, System.currentTimeMillis(), senderId)
                sendToTelegram("\uD83D\uDCE9 SMS ke <code>$normalized</code> siap dikirim. Balas /smsconfirm untuk konfirmasi (berlaku 5 menit).\nIsi: ${Html.escape(smsText)}" + if (oldPending.isNotEmpty()) "\nPending lama ke <code>${Html.escape(oldPending)}</code> dibuang." else "")
            }
        }
    }

    private suspend fun handleSmsConfirmCommand(senderId: String) {
        val pending = try { preferencesManager.readSmsPendingSync() } catch (_: Exception) { null }
        val number = pending?.number ?: ""
        val smsText = pending?.text ?: ""
        val stagedAt = pending?.at ?: 0L
        val stagedBy = pending?.owner ?: ""
        val nowConfirm = System.currentTimeMillis()
        if (stagedAt > nowConfirm && number.isNotEmpty() && smsText.isNotEmpty()) {
            // Jam perangkat dimundurkan sesudah staging
            // (issue #1001): cap stage terbaca "dari masa
            // depan" — pending BUKAN tak ada dan tak boleh
            // dibuang permanen; simpan dan minta konfirmasi
            // ulang sebentar lagi (pola #453).
            sendToTelegram("🕐 Jam perangkat tampak berubah mundur. SMS tertunda tetap disimpan — coba konfirmasi lagi sebentar.")
            return
        }
        if (number.isEmpty() || smsText.isEmpty() || stagedAt <= 0L || nowConfirm - stagedAt > 300_000L) {
            preferencesManager.clearSmsPendingIf(stagedAt)
            sendToTelegram("⏱️ Tak ada SMS tertunda. Kirim /sms &lt;nomor&gt; &lt;pesan&gt; dulu.")
        } else if (stagedBy.isNotEmpty() && stagedBy != senderId) {
            sendToTelegram("⛔ Hanya peminta yang bisa mengonfirmasi SMS ini.")
        } else if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendToTelegram("\u26A0\uFE0F Izin SMS hilang. Berikan di Setup lalu stage ulang.")
        } else if (SmsNumbers.isPremium(number) || SmsNumbers.isEmergency(number)) {
            preferencesManager.clearSmsPendingIf(stagedAt)
            sendToTelegram("\uD83D\uDEAB Nomor kini diblokir, pending dibuang. Stage ulang nomor lain.")
        } else if (preferencesManager.lastSmsSendAt <= nowConfirm && nowConfirm - preferencesManager.lastSmsSendAt < 60_000L) {
            sendToTelegram("⚠️ Tunggu sebentar sebelum mengirim SMS lagi.")
        } else if (!smsBusy.compareAndSet(false, true)) {
            sendToTelegram("⏱️ SMS masih dikirim, tunggu sebentar.")
        } else {
            sendToTelegram("\uD83D\uDCE9 Mengirim SMS\u2026")
            try { smsJob?.cancel() } catch (_: Exception) { }
            smsJob = serviceScope.launch {
                try {
                    sendSmsPending(number, smsText, stagedAt)
                } finally {
                    smsBusy.set(false)
                }
            }
        }
    }

    private suspend fun handleLastNotifCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(lastNotifReportText(), markupSegarkan("lastnotify"))
    }

    private suspend fun lastNotifReportText(): String {
        val items = try {
            NotificationForwarderService.history()
        } catch (_: Exception) {
            emptyList()
        }
        if (items.isEmpty()) {
            return "\uD83D\uDD14 Belum ada notifikasi tercatat."
        } else {
            return buildString {
                appendLine("\uD83D\uDD14 <b>Notifikasi terakhir</b>")
                for (item in items.takeLast(10)) {
                    appendLine("\u2022 " + formatDate(item.at) + " \u00B7 " + Html.escape(item.app) + ": " + Html.escape(item.title).let { it.take(safeCut(it, 80)) } + " \u2014 " + Html.escape(item.text).let { it.take(safeCut(it, 120)) })
                }
            }
        }
    }

    private suspend fun handleVersionCommand(privateChat: Boolean) {
        // Penolakan grup (issue #1758), pola #1689.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(
            buildString {
                appendLine("\u2139\uFE0F <b>Versi</b>")
                appendLine("Aplikasi: " + com.redeye.parentalmonitor.BuildConfig.VERSION_NAME + " (" + com.redeye.parentalmonitor.BuildConfig.VERSION_CODE + ")")
                appendLine("Android: " + Html.escape(Build.VERSION.SDK_INT.toString()) + " (" + Html.escape(Build.VERSION.RELEASE) + ")")
                appendLine("HP: " + Html.escape(Build.MANUFACTURER) + " " + Html.escape(Build.MODEL))
            }
        )
    }

    private suspend fun handleUptimeCommand(privateChat: Boolean) {
        // Penolakan grup (issue #1758), pola #1689.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(uptimeReportText(), markupSegarkan("uptime"))
    }

    private suspend fun uptimeReportText(): String {
        val started = serviceStartAt
        if (started <= 0) {
            return "\u23F1\uFE0F Uptime: tak tahu."
        } else {
            val elapsed = android.os.SystemClock.elapsedRealtime() - serviceStartElapsed
            val wall = System.currentTimeMillis() - started
            val millis = if (serviceStartElapsed > 0L && elapsed >= 0L) elapsed else wall
            // Formatnya ReportFormat.durationText (issue #1248):
            // dulu algoritma yang sama diduplikasi kata demi kata
            // di sini, berisiko tertinggal bila fungsi aslinya berubah.
            val span = com.redeye.parentalmonitor.utils.ReportFormat.durationText(millis)
            return "\u23F1\uFE0F <b>Uptime</b>\nJalan: $span\nSejak: " + formatDate(started)
        }
    }

    private suspend fun handleKendaraCommand(arg: String) {
        when (arg.lowercase(java.util.Locale.ROOT).trim()) {
            "on", "nyala" -> {
                preferencesManager.vehicleAlertEnabled = true
                sendToTelegram("🚗 Kabar berkendara: nyala.")
            }
            "off", "mati" -> {
                preferencesManager.vehicleAlertEnabled = false
                sendToTelegram("🚗 Kabar berkendara: mati.")
            }
            "status" -> {
                val on = preferencesManager.vehicleAlertEnabled
                val effMin = try { effectiveSyncMillis() / 60_000L } catch (_: Exception) { 0L }
                val note = if (on && effMin > 30) " (catatan: interval lokasi efektif $effMin mnt >30 mnt, deteksi via jarak/waktu tidak jalan — kecilkan lewat /syncinterval)" else ""
                sendToTelegram("🚗 Kabar berkendara: " + (if (on) "nyala" else "mati") + note)
            }
            else -> sendToTelegram("Cara pakai: /driving &lt;on|off|status&gt;\nKabar dikirim kalau lokasi menunjukkan kecepatan tinggi (≥30 km/jam) — jadi tahu kalau anak sedang naik motor/mobil. Maksimal sekali per 20 menit; butuh interval lokasi ≤30 mnt.")
        }
        try { refreshLoopConfig() } catch (_: Exception) { }
    }

    private suspend fun handleHematDataCommand(arg: String) {
        when (arg.lowercase(java.util.Locale.ROOT).trim()) {
            "on", "nyala" -> {
                preferencesManager.dataSaverEnabled = true
                sendToTelegram("📶 Hemat kuota: nyala. Foto/video/rekaman otomatis ditahan saat pakai data seluler, dikirim otomatis begitu tersambung jaringan tak-terukur (mis. Wi-Fi). Permintaan langsung (/photo, /screenshot, /record, /recordvideo) tetap dikirim segera.")
            }
            "off", "mati" -> {
                preferencesManager.dataSaverEnabled = false
                sendToTelegram("📶 Hemat kuota: mati (semua media dikirim kapan saja).")
            }
            "status" -> sendToTelegram("📶 Hemat kuota: " + if (preferencesManager.dataSaverEnabled) "nyala" else "mati")
            else -> sendToTelegram("Cara pakai: /datasaver &lt;on|off|status&gt;\nKalau nyala, foto/video/rekaman otomatis hanya dikirim saat tidak pakai kuota (Wi-Fi); permintaan langsung (/photo, /screenshot, /record, /recordvideo) tetap dikirim segera; SMS/lokasi/notifikasi tetap jalan seperti biasa.")
        }
        try { refreshLoopConfig() } catch (_: Exception) { }
    }

    private suspend fun handleHeartbeatCommand(arg: String) {
        if (arg.isBlank()) {
            val hours = try { preferencesManager.heartbeatHours } catch (_: Exception) { 0 }
            sendToTelegram("💚 Heartbeat: " + if (hours <= 0) "mati. Pakai /heartbeat &lt;1-48&gt; untuk menyalakan." else "tiap $hours jam.")
        } else {
            val hours = NumericArg.parse(arg, NumericArg.Satuan.JAM)
            if (hours == null || hours < 0 || hours > 48) {
                sendToTelegram("Cara pakai: /heartbeat &lt;0-48&gt; (0 = matikan).")
            } else {
                try { preferencesManager.heartbeatHours = hours } catch (_: Exception) { }
                try { preferencesManager.setHeartbeatAt(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) } catch (_: Exception) { }
                // Klaim sukses diverifikasi baca-balik (issue
                // #2165): penulisan yang gagal dulu tetap
                // dijawab "menyala" — ketiadaan heartbeat
                // sesudahnya bisa salah dibaca sebagai HP
                // mati/dicuri.
                val tersimpan = try { preferencesManager.heartbeatHours } catch (_: Exception) { -1 }
                if (tersimpan != hours) {
                    sendToTelegram("⚠️ Setelan heartbeat gagal disimpan (penyimpanan bermasalah) — coba lagi.")
                } else {
                    sendToTelegram(if (hours <= 0) "💚 Heartbeat dimatikan." else "💚 Heartbeat menyala: laporan tiap $hours jam.")
                }
            }
        }
    }


    private suspend fun handleLocationCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (hasLocationPermission()) {
            sendToTelegram("📍 Mencari lokasi…")
        }
        sendToTelegram(locationReportText(), markupSegarkan("location"))
    }

    private suspend fun locationReportText(): String {
        if (!hasLocationPermission()) {
            return "⚠️ Izin lokasi hilang. Buka Setup dan berikan izin Lokasi."
        }
        val location = fetchLocation(allowStale = true)
        if (location == null) {
            bumpLocFailCount()
            return "⚠️ Lokasi tak didapat: " + locationFailureHint()
        } else {
            resetLocFailCount()
            val stale = isStaleFix(location)
            val prev = if (stale) null else lastSentLatLon()
            val dist = if (prev == null) -1f else ReportFormat.distanceMeters(prev.first, prev.second, location.latitude, location.longitude)
            if (!stale) {
                rememberSentLatLon(location.latitude, location.longitude, location.accuracy)
                try { checkGeofence(location.latitude, location.longitude, location.accuracy, fixAtMs = location.time) } catch (_: Exception) { }
            }
            val near = if (dist >= 0f) "\nJarak dari laporan terakhir: ${dist.toInt()} m" else ""
            return "📍 <b>Lokasi</b>\nhttps://maps.google.com/?q=${location.latitude},${location.longitude}\n${ReportFormat.accuracyText(location.accuracy)}$near" + fixAgeNote(location)
        }
    }

    private suspend fun handleCameraCommand(arg: String) {
        when (arg.lowercase(java.util.Locale.ROOT)) {
            "back" -> {
                preferencesManager.cameraFacing = "back"
                sendToTelegram("📸 Kamera disetel belakang.")
            }
            "front" -> {
                preferencesManager.cameraFacing = "front"
                sendToTelegram("📸 Kamera disetel depan.")
            }
            else -> {
                sendToTelegram("Cara pakai: /camera &lt;front|back&gt; (kini: ${preferencesManager.cameraFacing})")
            }
        }
    }

    private suspend fun handleNotifCommand(arg: String) {
        val mode = arg.lowercase(java.util.Locale.ROOT).trim()
        when {
            mode == "otp on" || mode == "otp nyala" -> {
                preferencesManager.otpMaskEnabled = true
                sendToTelegram("🔐 Masking OTP/bank NYALA. Angka 4-8 digit disamarkan saat notifikasi atau SMS mengandung kata OTP/kode/verifikasi.")
            }
            mode == "otp off" || mode == "otp mati" -> {
                preferencesManager.otpMaskEnabled = false
                sendToTelegram("🔓 Masking OTP/bank MATI. Isi notifikasi & SMS dikirim apa adanya.")
            }
            mode == "otp status" || mode == "otp" -> {
                sendToTelegram("🔐 Masking OTP/bank: ${if (preferencesManager.otpMaskEnabled) "nyala" else "mati"}")
            }
            mode == "on" || mode == "nyala" -> {
                preferencesManager.notifForwardEnabled = true
                if (isNotifForwarding()) {
                    sendToTelegram("\uD83D\uDD14 Penerusan notifikasi NYALA.")
                } else {
                    sendToTelegram("Penerusan notifikasi nyala, tapi akses notifikasi sistem belum ada. Buka Setup, tekan Read Notifications untuk mengizinkan.")
                }
            }
            mode == "off" || mode == "mati" -> {
                preferencesManager.notifForwardEnabled = false
                sendToTelegram("\uD83D\uDD15 Penerusan notifikasi MATI.")
            }
            mode == "status" || mode.isEmpty() -> {
                val state = if (isNotifForwarding()) "diteruskan" else "mati"
                sendToTelegram("🔔 Notifikasi: $state (setelan: ${if (preferencesManager.notifForwardEnabled) "nyala" else "mati"})\n🔐 Masking OTP: ${if (preferencesManager.otpMaskEnabled) "nyala" else "mati"}")
            }
            else -> {
                sendToTelegram("Cara pakai: /notify &lt;on|off|status&gt; atau /notify otp &lt;on|off|status&gt;")
            }
        }
    }

    private suspend fun handleLogCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }

        val crash = try {
            CrashReporter.pendingReport(this)
        } catch (_: Exception) {
            null
        }
        if (crash != null) {
            if (sendFitted(crash) != SendStatus.DROPPED) {
                CrashReporter.clearPending(this, crash)
            }
        } else {
            sendToTelegram("\uD83E\uDDFE Belum ada crash.")
        }
        sendToTelegram(
            buildString {
                appendLine("\uD83E\uDDFE <b>Log galat</b>")
                val credErr = try {
                    preferencesManager.credentialError
                } catch (_: Exception) {
                    ""
                }
                appendLine("Auth: " + if (credErr.isEmpty()) "OK" else "GAGAL ($credErr)")
                appendLine("Antrean: ${messageQueue.getQueueSize()}")
                val storageReason = try { PreferencesManager.storageFailureReason } catch (_: Exception) { "" }
                appendLine("Penyimpanan: " + when {
                    preferencesManager.isStorageEncrypted -> "terenkripsi"
                    storageReason.isNotEmpty() -> "volatil ($storageReason)"
                    else -> "volatil"
                })
                val camErr = try {
                    preferencesManager.lastCameraErrorAt.takeIf { it > 0 } ?: preferencesManager.lastCameraErrorNotice
                } catch (_: Exception) {
                    0L
                }
                appendLine("Galat kamera terakhir: " + if (camErr > 0) formatDate(camErr) else "tak ada")
                val upErr = try {
                    preferencesManager.lastUploadErrorAt.takeIf { it > 0 } ?: preferencesManager.lastUploadErrorNotice
                } catch (_: Exception) {
                    0L
                }
                appendLine("Galat unggah terakhir: " + if (upErr > 0) formatDate(upErr) else "tak ada")
            }
        )
    }

    private suspend fun handleSyncIntervalCommand(arg: String) {
        val minutes = NumericArg.parse(arg, NumericArg.Satuan.MENIT)
        if (minutes == null || minutes !in 1..1440) {
            sendToTelegram("Cara pakai: /syncinterval &lt;1-1440&gt; (menit)")
        } else {
            preferencesManager.syncInterval = minutes
            sendToTelegram("\u23F1\uFE0F Interval sinkron diatur $minutes mnt.")
            try {
                restartAllLoops()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun handleFlushCommand() {
        val queued = messageQueue.getQueueSize()
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            val code = try { preferencesManager.credentialError } catch (_: Exception) { "" }
            val hint = when (code) {
                "403" -> "bot diblokir atau dikeluarkan dari chat — buka Telegram lalu buka blokir/undang ulang bot"
                "401" -> "token bot ditolak — perbaiki token di Setup"
                else -> "pengiriman ditolak Telegram"
            }
            sendToTelegram("⚠️ Flush ditunda: $hint (kode $code).")
            return
        }
        serviceScope.launch {
            try {
                flushPendingAudio()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                flushPendingPhotos()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                flushPendingVideos()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        val scheduled = MessageScheduler.scheduleMessageSend(this)
        // Keadaan tahan media disebut terang-terangan
        // (issue #1564): flush media kembali diam-diam
        // saat hemat kuota menahan, dan balasan lama hanya
        // melaporkan antrean teks — pemilik bisa mengira
        // foto ikut berangkat padahal tidak.
        val catatanTahan = try {
            if (dataSaverDeferMedia()) "\n📶 Media (foto/video/rekaman) masih DITAHAN hemat kuota — /flush tidak memaksanya. Matikan /datasaver untuk mengirimnya sekarang." else ""
        } catch (_: Exception) { "" } + (if (lowPowerActive()) "\n🔋 Media (foto/video/rekaman) juga DITAHAN mode hemat daya karena baterai rendah — terkirim otomatis saat mengisi daya atau daya pulih; /flush tidak memaksanya." else "")
        if (scheduled) {
            sendToTelegram("\uD83D\uDCE4 Flush dijadwalkan ($queued menunggu). Dikirim saat online." + catatanTahan)
        } else {
            sendToTelegram("⚠️ Tak bisa menjadwalkan flush ($queued menunggu)." + catatanTahan)
        }
    }

    private suspend fun handleClearQueueCommand(senderId: String, messageId: Long = 0L) {
        val queued = messageQueue.getQueueSize()
        // Konfirmasi dua tahap (issue #1531): membuang
        // SELURUH antrean — termasuk peringatan prioritas
        // ber-TTL 30 hari — tak boleh satu salah ketuk
        // (tombolnya bersebelahan dengan Kirim antrean).
        // Pola /sms: tahap pertama menahan 5 menit terikat
        // peminta; tahap kedua dari peminta yang sama yang
        // mengeksekusi.
        val stagedAt = try { preferencesManager.pendingClearQueueAt } catch (_: Exception) { 0L }
        val stagedBy = try { preferencesManager.pendingClearQueueOwner } catch (_: Exception) { "" }
        val stagedMsg = try { preferencesManager.pendingClearQueueMsgId } catch (_: Exception) { 0L }
        val nowMs = System.currentTimeMillis()
        // Kiriman ulang update yang sama BUKAN konfirmasi
        // (issue #1601): Telegram mengirim ulang update
        // yang offset-nya belum terkonfirmasi sesudah
        // proses mati — ID pesan yang sama dengan penahap
        // memperlakukan kedatangan itu sebagai tahap-1
        // lagi. ID 0 (jalur tombol menu) tak membawa ID
        // dan berperilaku seperti sebelumnya.
        val kirimUlang = messageId > 0L && stagedMsg > 0L && messageId == stagedMsg
        val tahapDua = stagedAt > 0L && nowMs - stagedAt in 0..(5 * 60_000L) &&
            (stagedBy.isEmpty() || stagedBy == senderId) && !kirimUlang
        if (!tahapDua) {
            // Satu commit atomik (issue #1744).
            preferencesManager.savePendingClearQueue(nowMs, senderId, messageId)
            sendToTelegram("⚠️ Buang SELURUH antrean ($queued pesan belum terkirim, termasuk peringatan prioritas)? Tindakan ini tidak bisa dibatalkan.\nKetuk 🗑️ Buang antrean lagi (atau kirim /clearqueue) dalam 5 menit untuk konfirmasi.", null, true)
            return
        }
        preferencesManager.clearPendingClearQueue()
        val cleared = try {
            messageQueue.clearQueue()
        } catch (_: Exception) {
            false
        }
        val message = if (cleared) {
            "\uD83D\uDDD1\uFE0F Antrean dibersihkan ($queued dibuang). Catatan: pembaruan SMS/panggilan yang sudah ditandai terbaca tidak dikirim ulang."
        } else {
            "⚠️ Antrean gagal dibersihkan ($queued pesan). Penyimpanan belum memastikan antrean kosong; coba lagi."
        }
        sendToTelegram(message, null, true)
    }

    private suspend fun handleLockCommand() {
        try {
            val dpm = devicePolicySvc
            val admin = android.content.ComponentName(this, com.redeye.parentalmonitor.receiver.AdminReceiver::class.java)
            if (dpm == null || !dpm.isAdminActive(admin)) {
                sendToTelegram("⚠️ Device Admin belum aktif. Aktifkan dulu di Setup.")
            } else {
                dpm.lockNow()
                sendToTelegram("\uD83D\uDD12 Perangkat dikunci.")
            }
        } catch (e: SecurityException) {
            sendToTelegram("⚠️ Tak bisa mengunci: Device Admin belum aktif.")
        } catch (e: Exception) {
            sendToTelegram("⚠️ Gagal mengunci.")
        }
    }

    private suspend fun handleRingCommand(arg: String) {
        // NumericArg seperti handler durasi lain (issue #812):
        // sebelumnya toIntOrNull mentah menolak "/ring 30 detik".
        val seconds = if (arg.isEmpty()) 15 else NumericArg.parse(arg, NumericArg.Satuan.DETIK)
        if (seconds == null || seconds !in 5..60) {
            sendToTelegram("Cara pakai: /ring [5-60] (detik)")
        } else if (!ringBusy.compareAndSet(false, true)) {
            sendToTelegram("⏱️ Sedang berdering, tunggu sebentar.")
        } else if (recordBusy.get() || recorderActive.get()) {
            ringBusy.set(false)
            sendToTelegram("⏱️ Sedang merekam, tunggu sebentar.")
        } else {
            try { ringJob?.cancel() } catch (_: Exception) { }
            ringJob = serviceScope.launch {
                try {
                    ringDevice(seconds)
                } finally {
                    ringBusy.set(false)
                }
            }
        }
    }

    private suspend fun handlePingCommand(arg: String, sentAtSec: Long, senderOk: Boolean, chatOk: Boolean, senderId: String, privateChat: Boolean) {
        if (!senderOk) return
        val pingKey = senderId.ifEmpty { "unknown" }
        val nowPing = android.os.SystemClock.elapsedRealtime()
        // Cek + catat dalam SATU blok synchronized (issue
        // #2166): dua blok terpisah membuat dua /ping
        // bersamaan dari pengirim sama sama-sama lolos
        // (cabang /ping bisa memicu /photo dan menyalakan
        // ulang loop — aksi ganda).
        val tungguSec = try {
            synchronized(pingRate) {
                val last = pingRate[pingKey]
                if (last != null && nowPing - last < PING_RATE_WINDOW_MS) {
                    ((PING_RATE_WINDOW_MS - (nowPing - last)) / 1000L).coerceAtLeast(1L)
                } else {
                    pingRate[pingKey] = nowPing
                    0L
                }
            }
        } catch (_: Exception) { 0L }
        if (tungguSec > 0L) {
            sendToTelegram("⏳ Tunggu $tungguSec detik sebelum /ping lagi.")
            return
        }
        // Aksi menyalakan ulang loop adalah mutasi (issue #1947):
        // nilai kesegaran sama seperti gerbang perintah mutasi --
        // balasan Pong sendiri tetap dibaca-saja dan selalu dijawab.
        val pingSegar = sentAtSec <= 0L || serverNowSec() - sentAtSec <= MUTATING_MAX_AGE_SEC
        when (arg.substringBefore(" ").lowercase(java.util.Locale.ROOT)) {
            "camera", "photo" -> {
                if (cameraJob?.isActive != true && pingSegar && pingRestartDue()) {
                    restartCameraLoop()
                    pingRestartMark()
                }
                handleTelegramCommand("/photo", sentAtSec, senderOk, chatOk, senderId, privateChat)
            }
            "location", "loc", "gps" -> {
                handleTelegramCommand("/location", sentAtSec, senderOk, chatOk, senderId, privateChat)
            }
            "" -> {
                val initialStuck = initialSyncRunning.get() && initialSyncJob?.isActive != true
                val loopsOk = monitoringJob?.isActive == true && cameraJob?.isActive == true && commandJob?.isActive == true && patrolJob?.isActive == true && !initialStuck
                var restarted = false
                if (!loopsOk && pingSegar && pingRestartDue()) {
                    restarted = restartAllLoops()
                    if (restarted) pingRestartMark()
                }
                val tail = if (restarted) " ⏰ Loop dijalankan ulang." else ""
                val pong = if (sentAtSec > 0) {
                    val lag = serverNowSec() - sentAtSec
                    "\uD83C\uDFD3 Pong! Delay ${lag.coerceAtLeast(0)} s." + tail
                } else {
                    "\uD83C\uDFD3 Pong! " + TimeFmt.full(System.currentTimeMillis()) + tail
                }
                if (restarted) replyLater(pong) else sendToTelegram(pong)
            }
            else -> {
                sendToTelegram("Cara pakai: /ping [camera|location]")
            }
        }
    }


    private suspend fun handlePhotoCommand(arg: String, privateChat: Boolean) {
        // Media menolak dipanggil dari grup (issue #1730):
        // pasangan lapis override #1720 — dari privat media
        // menuju chat privat; dari grup perintahnya ditolak.
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        if (tolakBateraiKritis("pengambilan foto")) return
        if (preferencesManager.monitoringPaused) {
            sendToTelegram("⏸️ Monitoring dijeda. Kirim /resume dulu.")
            return
        }
        val lens = arg.substringBefore(" ").lowercase(java.util.Locale.ROOT)
        if (lens.isNotEmpty()) {
            when (lens) {
                "back" -> preferencesManager.cameraFacing = "back"
                "front" -> preferencesManager.cameraFacing = "front"
                else -> {
                    sendToTelegram("Cara pakai: /photo [front|back]")
                    return
                }
            }
        }
        // Argumen lensa MENGGANTI lensa bawaan persisten
        // (issue #1501): balasan wajib menyebutnya — dulu
        // hanya 'Ambil foto sekarang…' sehingga seluruh
        // foto terjadwal sesudahnya senyap berpindah lensa.
        if (lens.isNotEmpty()) {
            sendToTelegram("📸 Ambil foto sekarang… (lensa bawaan kini " + (if (preferencesManager.cameraFacing == "front") "depan" else "belakang") + " — berlaku juga untuk foto terjadwal; kembalikan dengan /camera)")
        } else {
            sendToTelegram("📸 Ambil foto sekarang…")
        }
        captureAndSendPhoto(reportResult = true, replyOverrideChatId)
    }

    private fun batteryReportText(): String {
        val level = batteryLevel()
        val levelText = if (level in 0..100) "$level%" else "tak tahu"
        val suhu = thermalStatusText()
        return "🔋 <b>Baterai</b>\nLevel: $levelText" + if (suhu.isNotEmpty()) "\nSuhu perangkat: $suhu" else ""
    }

    private suspend fun handleStatusCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(statusReportText(), markupSegarkan("status"))
    }

    private suspend fun statusReportText(): String {
        // Bacaan awal ikut jaring pengaman (issue #2332):
        // getter prefs yang melempar di sini dulu
        // menggugurkan seluruh laporan sebelum try
        // rakitan #2149 sempat berjalan.
        val lastSync = try { preferencesManager.lastSyncTime } catch (_: Exception) { 0L }
        val lastSyncStr = if (lastSync > 0) formatDate(lastSync) else "belum pernah"
        // Nilai yang tampil lebih dari sekali dibaca SEKALI
        // (issue #1925): tiap getter prefs adalah putaran
        // dekripsi, dan bacaan ganda dalam satu rakitan juga
        // bisa tak konsisten bila setelan berubah di sela.
        val intervalKamera = try { preferencesManager.cameraInterval } catch (_: Exception) { 0 }
        val intervalSync = try { preferencesManager.syncInterval } catch (_: Exception) { 0 }
        val fotoTerakhir = try { preferencesManager.lastPhotoTime } catch (_: Exception) { 0L }
        val photoState = if (isPhotoPaused()) {
            val leftMin = ((photoPausedElapsed() - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
            "jeda ($leftMin mnt lagi)"
        } else if (intervalKamera <= 0) {
            "manual saja (/photo)"
        } else {
            "tiap $intervalKamera mnt"
        }
        // Jaring pengaman rakitan (issue #2149): satu getter
        // prefs yang melempar tak boleh menggugurkan seluruh
        // laporan — pemilik tetap menerima status minimal
        // yang menyebut penyimpanannya bermasalah.
        return try { buildString {
            appendLine("📊 <b>Status</b>")
            appendLine("Monitoring: ${if (preferencesManager.monitoringPaused) "JEDA" else "JALAN"}")
                if (safeModeNow) appendLine("Mode aman: AKTIF — loop berat ditahan sesudah crash beruntun (kirim /resume untuk keluar paksa)")
            appendLine("Sync terakhir: $lastSyncStr")
            appendLine("Antrean: ${messageQueue.getQueueSize()}")
            if (try { messageQueue.isVolatileOnly() } catch (_: Exception) { false }) appendLine("⚠️ Antrean di memori saja (penyimpanan terenkripsi tak tersedia) — pesan tertunda bisa hilang bila aplikasi mati.")
            val effMin = effectiveSyncMillis() / 60_000L
            appendLine("Interval data: tiap $intervalSync mnt" + if (idleDataCycles > 0 && effMin > intervalSync) " (sepi adaptif, kini tiap $effMin mnt)" else "")
            appendLine("Foto: $photoState")
            appendLine("Patroli: ${if (preferencesManager.patrolEnabled) "JALAN tiap ${preferencesManager.patrolInterval} mnt" else "mati"}")
            appendLine("Kamera: ${preferencesManager.cameraFacing}")
            appendLine("Malam: " + if (preferencesManager.nightMode) "JALAN 23–05" + if (isNightPaused()) " (sunyi sekarang)" else "" else "mati")
            appendLine("Pantau: " + (watchList().takeIf { it.isNotEmpty() }?.joinToString(",") { Html.escape(it) } ?: "mati"))
            appendLine("Rumah: " + fenceStatusText(true) + " · Sekolah: " + fenceStatusText(false))
            appendLine("Izin kamera: ${if (hasCameraPermission()) "ada" else "HILANG"}")
            appendLine("Izin lokasi: ${if (hasLocationPermission()) "ada" else "HILANG"}")
            appendLine("Lokasi presisi: ${if (hasFineLocation()) "ada" else "HILANG (hanya perkiraan)"}")
            appendLine("Lokasi latar: ${if (com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this@MonitoringService)) "ada" else "HILANG"}")
            appendLine("Izin SMS masuk: ${if (hasReceiveSmsPermission()) "ada" else "tidak"}")
            appendLine("Izin status telepon: ${if (hasPhoneStatePermission()) "ada" else "tidak"}")
            appendLine("Jaringan: " + networkSummary())
            appendLine("Baterai: " + batterySummary())
            appendLine("SIM: " + (try { currentSimIdentity().ifEmpty { "tak terbaca" } } catch (_: Exception) { "?" }))
            try {
                val gagal = adminFailedAttempts()
                if (gagal > 0) appendLine("Buka kunci gagal: $gagal× sejak buka terakhir")
            } catch (_: Exception) {
            }
            appendLine("Notifikasi: ${if (isNotifForwarding()) "teruskan" else "mati"}")
            appendLine("Aksesibilitas: " + when {
                // 'Aktif' wajib ter-bind sungguhan
                // (issue #1606, pola pemeriksa kesehatan
                // #1505): tercantum di setelan saja bisa
                // berarti bind dibekukan OEM — status
                // on-demand tak boleh menenangkan palsu.
                ShotAccessibilityService.isEnabled(this@MonitoringService) && ShotAccessibilityService.isBound() -> "aktif"
                ShotAccessibilityService.isEnabled(this@MonitoringService) -> "tercantum (belum terhubung)"
                preferencesManager.accessibilityEverEnabled -> "MATI"
                else -> "belum diaktifkan"
            } + " · alert app: " + (if (preferencesManager.a11yAppAlert) "nyala" else "mati") +
                " · proteksi: " + (if (preferencesManager.a11yTamperEnabled) "nyala" else "mati"))
            appendLine("Pantau app: " + (if (preferencesManager.a11yAppWatchEnabled) "nyala (" + preferencesManager.a11yAppWatchPackageSet().size + " app)" else "mati"))
            appendLine("Sekarang: " + Html.escape(A11yMonitor.currentAppLabel().ifEmpty { "-" }))
            appendLine("Foto terakhir: ${if (fotoTerakhir > 0) formatDate(fotoTerakhir) else "belum pernah"}")
            appendLine("Jam malam: ${try { preferencesManager.curfewTime.takeIf { it.isNotEmpty() } ?: "mati" } catch (_: Exception) { "?" }}")
        }
        } catch (_: Exception) {
            "📊 <b>Status</b>\n⚠️ Laporan lengkap gagal dirakit: sebagian setelan tak terbaca (penyimpanan terenkripsi bermasalah)."
        }
    }

    private suspend fun handleRingkasCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }

        val level = batteryLevel()
        val notifOn = try { preferencesManager.notifForwardEnabled } catch (_: Exception) { false }
        val snap = try { preferencesManager.permSnapshot } catch (_: Exception) { -1 }
        val missing = try { PermReport.missingLabels(PermReport.mask(permissionRawStates(), notifOn, snap), permLabels) } catch (_: Exception) { ArrayList() }
        sendToTelegram(buildString {
            appendLine("🧾 <b>Ringkas</b>")
            appendLine("Pemantauan: ${if (preferencesManager.monitoringPaused) "DIJEDA" else "JALAN"}")
            appendLine("Baterai: ${if (level in 0..100) "$level%" else "?"}")
            appendLine("Antrean: ${try { messageQueue.getQueueSize() } catch (_: Exception) { "?" }}")
            appendLine("Izin: " + if (missing.isEmpty()) "semua OK ✅" else "hilang: " + missing.joinToString(", "))
            appendLine("Aksesibilitas: " + (if (ShotAccessibilityService.isEnabled(this@MonitoringService) && ShotAccessibilityService.isBound()) "aktif" else "mati") + " · proteksi " + (if (preferencesManager.a11yTamperEnabled) "nyala" else "mati"))
            appendLine("Sync: tiap ${preferencesManager.syncInterval} mnt" + if (isNightPaused()) " · malam 🌙" else "")
            try { usageEventSummary(6).forEach { appendLine(it) } } catch (_: Exception) { }
        },
            mainMenu()
        )
    }

    private suspend fun handleLastCallsCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(lastCallsReportText(), markupSegarkan("lastcalls"))
    }

    private suspend fun lastCallsReportText(): String {
        if (!hasCallLogPermission()) {
            return "⚠️ Izin log panggilan hilang. Berikan di Setup."
        }
        val calls = try { callLogRepository.getAllCalls(5) } catch (_: Exception) {
            return "⚠️ Gagal membaca riwayat panggilan. Coba lagi."
        }
        if (calls.isEmpty()) {
            return "📞 Tak ada riwayat panggilan."
        } else {
            val knownCalls = try { calls.map { it.number }.distinct().associateWith { isKnownContact(it) } } catch (_: Exception) { null }
            return formatCallMessage(calls, knownCalls, live = false)
        }
    }

    private suspend fun handleLastSmsCommand(privateChat: Boolean) {
        if (!privateChat) { sendToTelegram("\uD83D\uDD12 Rincian hanya via private chat dengan bot."); return }
        sendToTelegram(lastSmsReportText(), markupSegarkan("lastsms"))
    }

    private suspend fun lastSmsReportText(): String {
        if (!hasSmsPermission()) {
            return "⚠️ Izin SMS hilang. Berikan di Setup."
        }
        val sms = try { smsRepository.getRecentSms(5) } catch (_: Exception) {
            return "⚠️ Gagal membaca SMS. Coba lagi."
        }
        if (sms.isEmpty()) {
            return "💬 Tak ada SMS."
        } else {
            val knownSms = try { sms.map { it.address }.distinct().associateWith { isKnownContact(it) } } catch (_: Exception) { null }
            val freqSms = try { freqForNumbers(sms.map { it.address }) } catch (_: Exception) { null }
            return formatSmsMessage(sms, freqSms, knownSms, live = false)
        }
    }

    private suspend fun handlePhotoIntervalCommand(arg: String) {
        val minutes = NumericArg.parse(arg, NumericArg.Satuan.MENIT)
        if (minutes == null || minutes !in 0..60) {
            sendToTelegram("Cara pakai: /photointerval &lt;0-60&gt; (0 = manual saja)")
        } else if (minutes == 0) {
            preferencesManager.cameraInterval = 0
            sendToTelegram("📸 Foto otomatis MATI. Pakai /photo untuk manual.")
        } else {
            preferencesManager.cameraInterval = minutes
            sendToTelegram("📸 Interval foto: $minutes mnt.")
        }
    }

    private suspend fun handlePatrolCommand(arg: String) {
        when (arg.lowercase(java.util.Locale.ROOT)) {
            "on", "nyala" -> {
                preferencesManager.patrolEnabled = true
                sendToTelegram("\uD83D\uDEF0 Patroli NYALA \u2014 foto + lokasi tiap ${preferencesManager.patrolInterval} mnt.")
            }
            "off", "mati" -> {
                preferencesManager.patrolEnabled = false
                sendToTelegram("\uD83D\uDEF0 Patroli MATI.")
            }
            else -> {
                val state = if (preferencesManager.patrolEnabled) "NYALA tiap ${preferencesManager.patrolInterval} mnt" else "MATI"
                sendToTelegram("Cara pakai: /patrol &lt;on|off&gt; (kini $state)")
            }
        }
    }

    private suspend fun handleNightCommand(arg: String) {
        when (arg.lowercase(java.util.Locale.ROOT)) {
            "on", "nyala" -> {
                preferencesManager.nightMode = true
                try { restartCameraLoop() } catch (_: Exception) { }
                try { restartPatrolLoop() } catch (_: Exception) { }
                sendToTelegram("🌙 Mode malam NYALA — foto/lokasi otomatis dijeda 23:00–05:00.")
            }
            "off", "mati" -> {
                preferencesManager.nightMode = false
                try { restartCameraLoop() } catch (_: Exception) { }
                try { restartPatrolLoop() } catch (_: Exception) { }
                sendToTelegram("🌙 Mode malam MATI.")
            }
            else -> {
                val state = if (preferencesManager.nightMode) "NYALA 23:00–05:00" else "MATI"
                sendToTelegram("Cara pakai: /night &lt;on|off&gt; (kini $state)")
            }
        }
    }

    private suspend fun handlePauseCommand(arg: String) {
        // NumericArg (issue #812): "/pause 30 menit" kini diterima.
        val minutes = NumericArg.parse(arg, NumericArg.Satuan.MENIT)
        if (minutes == null || minutes !in 1..480) {
            sendToTelegram("Cara pakai: /pause &lt;menit&gt; (1-480)")
        } else {
            preferencesManager.setPhotoPause(System.currentTimeMillis() + minutes * 60_000L, PHOTO_PAUSE_NONE)
            sendToTelegram("⏸️ Foto otomatis dijeda $minutes mnt. (manual /photo tetap bisa)")
        }
    }

    private suspend fun handleResumeCommand() {
        // Cabang mode aman menjawab sendiri dengan dua varian
        // jujur (issue #1960): pesan penutup umum di ujung
        // fungsi tak boleh menimpanya -- pada varian ditahan
        // ia mengklaim monitoring jalan padahal loop masih
        // ditahan, pada varian berhasil ia duplikat nyaris sama.
        var pesanModeAman = false
        if (safeModeNow || safeModeAktif()) {
            try { com.redeye.parentalmonitor.utils.CrashReporter.clearCrashJournal(this) } catch (_: Exception) { }
            try { com.redeye.parentalmonitor.utils.CrashReporter.setSafeModeFlag(this, false) } catch (_: Exception) { }
            safeModeNow = false
            // Nilai balik wajib dibaca (issue #1935): penjaga
            // 10 detik bisa menolak penyalaan ulang sesaat
            // sesudah start, dan klaim berhasil palsu membuat
            // monitoring mati diam-diam s.d. watchdog bangun.
            val jalanUlang = restartAllLoops()
            if (jalanUlang) {
                sendToTelegram("\u25B6\uFE0F Mode aman dimatikan manual — loop dijalankan ulang.")
            } else {
                sendToTelegram("\u25B6\uFE0F Mode aman dimatikan manual. Penyalaan ulang loop ditahan penjaga restart sesaat — pengawas akan menyalakannya dalam beberapa menit.")
            }
            pesanModeAman = true
        }
        preferencesManager.setMonitoringPausedSync(false)
        // Sodok monitor aksesibilitas (issue #1372): aplikasi
        // yang masih terbuka di jendela yang sama sejak jeda
        // tak menghasilkan transisi baru, jadi sesinya tak
        // akan lahir sendiri.
        try { A11yMonitor.onMonitoringResumed(this) } catch (_: Exception) { }
        val photoPaused = isPhotoPaused()
        try {
            preferencesManager.setPhotoPause(0L, PHOTO_PAUSE_NONE)
        } catch (_: Exception) {
        }
        cachedPhotoPausedUntil = 0L
        if (!pesanModeAman) sendToTelegram(if (photoPaused) "▶️ Monitoring jalan lagi. Jeda foto otomatis dibatalkan." else "▶️ Monitoring jalan lagi.")
        refreshForegroundNotification()
    }

    // Saklar jeda dari tombol notifikasi layanan
    // (keputusan pemilik 2026-11-12, kemudahan pakai):
    // jalur yang sama dengan /stop dan /resume Telegram,
    // hanya pemicunya ketukan di notifikasi HP sendiri -
    // lanjut dari sini seketika, tak menunggu poll.
    private suspend fun toggleMonitoringPauseFromNotification() {
        val paused = try { preferencesManager.monitoringPaused } catch (_: Exception) { false }
        if (paused) {
            handleResumeCommand()
        } else {
            preferencesManager.setMonitoringPausedSync(true)
            try { ringJob?.cancel() } catch (_: Exception) { }
            sendToTelegram("⏸️ Monitoring dijeda dari notifikasi HP. Ketuk Lanjut di notifikasi atau kirim /resume untuk lanjut.")
            refreshForegroundNotification()
        }
    }



    private fun selectedLensFacing(): Int {
        return if (preferencesManager.cameraFacing == "back") {
            android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        } else {
            android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
        }
    }

    private fun isPhotoPaused(): Boolean {
        return System.currentTimeMillis() < photoPausedElapsed()
    }

    private fun photoPausedElapsed(): Long {
        // Keputusan hitungnya di PhotoPause (logika murni
        // teruji, issue #1028); di sini hanya baca/tulis
        // prefs-nya.
        val stored = try {
            preferencesManager.photoPausedUntil
        } catch (_: Exception) {
            0L
        }
        val elapsedDeadline = try {
            preferencesManager.photoPausedElapsedUntil
        } catch (_: Exception) {
            0L
        }
        val hasil = PhotoPause.effectiveUntil(stored, elapsedDeadline, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
        val tulis = hasil.second
        if (tulis != null && tulis != stored) {
            try {
                preferencesManager.photoPausedUntil = tulis
            } catch (_: Exception) {
            }
        }
        return hasil.first
    }

    private fun isNotifForwarding(): Boolean {
        if (!preferencesManager.notifForwardEnabled) return false
        return try {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        } catch (_: Exception) {
            false
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun hasFineLocation(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun lastKnownFix(maxAgeMs: Long): android.location.Location? {
        if (!hasLocationPermission()) return null
        return try {
            val manager = locationManagerSvc ?: return null
            val now = System.currentTimeMillis()
            val found = ArrayList<android.location.Location>(3)
            for (provider in listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER,
                android.location.LocationManager.PASSIVE_PROVIDER
            )) {
                val loc = try { manager.getLastKnownLocation(provider) } catch (_: Exception) { null } ?: continue
                if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
                val age = now - loc.time
                if (age < -60_000L || age > maxAgeMs) continue
                found.add(loc)
            }
            val usable = found.filter { it.accuracy > 0f && it.accuracy <= 1_000f }
            // Pilih TERAKURAT, bukan terbaru (issue #1478):
            // asas yang sama dengan bestFix untuk fix live.
            // Dulu fix jaringan ±900 m berumur 20 detik
            // mengalahkan fix GPS ±8 m berumur 100 detik pada
            // jalur utama patroli/geofence. Umur tetap dibatasi
            // jendela maxAgeMs pemanggil; seri -> terbaru.
            if (usable.isNotEmpty()) {
                usable.minWithOrNull(compareBy<android.location.Location> { it.accuracy }.thenByDescending { it.time })
            } else {
                found.maxByOrNull { it.time }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isStaleFix(location: android.location.Location): Boolean {
        val age = System.currentTimeMillis() - location.time
        return age < 0L || age > LOCATION_STALE_MS
    }

    private fun fixAgeNote(location: android.location.Location): String {
        val age = System.currentTimeMillis() - location.time
        if (age < 0L) return "\n\u26a0\ufe0f Data bertanggal masa depan"
        if (age <= LOCATION_STALE_MS) return ""
        val mins = age / 60_000L
        return if (mins < 60L) "\n\u26a0\ufe0f Data lama: ${mins} menit lalu" else "\n\u26a0\ufe0f Data lama: ${mins / 60L} jam lalu"
    }

    private fun locationFailureHint(): String {
        val manager = locationManagerSvc
        val providersOn = try {
            manager != null && listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER
            ).any { manager.isProviderEnabled(it) }
        } catch (_: Exception) {
            false
        }
        return when {
            !hasLocationPermission() -> "izin lokasi belum diberikan."
            !providersOn -> "Lokasi/GPS di HP sedang mati."
            !hasFineLocation() -> "izin lokasi hanya \"Perkiraan\" \u2014 setel ke \"Presisi\"."
            !com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this) -> "izin \"Lokasi sepanjang waktu\" belum ada \u2014 buka Setup."
            else -> "GPS belum dapat perbaikan \u2014 coba lagi di tempat terbuka."
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchLocation(allowStale: Boolean = false, coarseOk: Boolean = false): android.location.Location? {
        // Berserial (issue #1433): pemanggil hidup di job
        // berbeda-beda (patroli, geofence, jam malam, perintah)
        // dan tanpa kunci dua sesi GPS 20 detik bisa berjalan
        // bersamaan — boros baterai tanpa manfaat.
        return locationFetchMutex.withLock { fetchLocationSeri(allowStale, coarseOk) }
    }

    private suspend fun fetchLocationSeri(allowStale: Boolean, coarseOk: Boolean = false): android.location.Location? {
        if (!hasLocationPermission()) return null
        ensureForegroundTypes()
        return withContext(Dispatchers.IO) {
            try {
                val locationManager = locationManagerSvc ?: return@withContext null
                // Tingkat akurasi per pemanggil (issue #1591):
                // pemanggil kasar (coarseOk) yang penyedia
                // jaringannya menyala memakai jalur jaringan
                // SAJA — GPS tak dinyalakan sama sekali untuk
                // vonis yang cukup dengan posisi kasar. Bila
                // penyedia jaringan mati (mode 'perangkat
                // saja'), GPS tetap ikut seperti biasa agar
                // tak ada jalur yang kehilangan lokasi utuh.
                val networkOn = try { locationManager.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
                val wanted = if (!hasFineLocation() || (coarseOk && networkOn)) listOf(
                    android.location.LocationManager.NETWORK_PROVIDER
                ) else listOf(
                    android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER
                )
                val providers = wanted.filter {
                    try {
                        locationManager.isProviderEnabled(it)
                    } catch (_: Exception) {
                        false
                    }
                }
                // Jendela pintas fix terakhir (issue #1590):
                // pemanggil kasar menerima pintas s.d. 5 menit
                // — sama dengan jendela terima fix hasil
                // fetch-nya sendiri (LOCATION_STALE_MS) — agar
                // kedatangan 2-5 menit sesudah fetch sukses
                // tak membayar sesi GPS baru untuk posisi yang
                // masih dianggap layak. Pemanggil presisi
                // tetap di jendela segar 2 menit.
                val pintasMs = if (coarseOk) LOCATION_STALE_MS else LOCATION_LASTKNOWN_FRESH_MS
                if (providers.isEmpty()) {
                    // Pintas fix segar juga berlaku saat semua
                    // penyedia mati (issue #1434): jalur
                    // penyedia-ada memakainya, jalur ini dulu
                    // langsung menyerah sehingga siklus patroli
                    // terlewat walau ada fix berumur <2 menit.
                    lastKnownFix(pintasMs)?.let { return@withContext it }
                    return@withContext if (allowStale) lastKnownFix(LOCATION_LASTKNOWN_MAX_MS) else null
                }
                lastKnownFix(pintasMs)?.let { return@withContext it }
                val fix = try {
                    coroutineScope {
                        val collected = java.util.concurrent.ConcurrentLinkedQueue<android.location.Location>()
                        val settled = CompletableDeferred<Unit>()
                        val remaining = java.util.concurrent.atomic.AtomicInteger(providers.size)
                        val pending = providers.map { provider ->
                            async {
                                val result = CompletableDeferred<android.location.Location?>()
                                val listener = object : android.location.LocationListener {
                                    override fun onLocationChanged(location: android.location.Location) {
                                        result.complete(location)
                                    }
                                    override fun onProviderDisabled(providerName: String) {}
                                    override fun onProviderEnabled(providerName: String) {}
                                    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                                }
                                var locationSignal: android.os.CancellationSignal? = null
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    try {
                                        val signal = android.os.CancellationSignal()
                                        locationSignal = signal
                                        result.invokeOnCompletion { try { signal.cancel() } catch (_: Exception) { } }
                                        locationManager.getCurrentLocation(provider, signal, applicationContext.mainExecutor) { loc -> result.complete(loc) }
                                    } catch (_: Exception) {
                                        try {
                                            @Suppress("DEPRECATION")
                                            locationManager.requestSingleUpdate(provider, listener, android.os.Looper.getMainLooper())
                                        } catch (_: Exception) {
                                            result.complete(null)
                                        }
                                    }
                                } else {
                                    try {
                                        @Suppress("DEPRECATION")
                                        locationManager.requestSingleUpdate(provider, listener, android.os.Looper.getMainLooper())
                                    } catch (_: Exception) {
                                        result.complete(null)
                                    }
                                }
                                val got = try {
                                    result.await()
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                } finally {
                                    try { locationSignal?.cancel() } catch (_: Exception) { }
                                    try {
                                        locationManager.removeUpdates(listener)
                                    } catch (_: Exception) {
                                    }
                                }
                                if (got != null) {
                                    collected.add(got)
                                    if (got.accuracy > 0f && got.accuracy <= LOCATION_GOOD_ACCURACY_M) {
                                        settled.complete(Unit)
                                    } else if (coarseOk && provider == android.location.LocationManager.NETWORK_PROVIDER && got.accuracy > 0f && got.accuracy <= LOCATION_COARSE_SETTLE_M) {
                                        // Penyelesaian awal kasar
                                        // (issue #1578): pemanggil
                                        // bervonis kasar (patroli,
                                        // pagar, jam malam) tak perlu
                                        // menunggu GPS — fix jaringan
                                        // <=300 m yang tiba dalam
                                        // 1-3 detik mengakhiri
                                        // balapan dan GPS dimatikan,
                                        // bukan menyala sampai
                                        // timeout 20 detik penuh.
                                        settled.complete(Unit)
                                    }
                                }
                                if (remaining.decrementAndGet() <= 0) {
                                    settled.complete(Unit)
                                }
                                got
                            }
                        }
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(20_000L) { settled.await() }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        // Jeda singkat menitipkan fix di batas
                        // (issue #1004): tugas penyedia yang
                        // hasilnya tiba tepat saat settled selesai
                        // bisa sedang menitipkan ke antrean —
                        // tunggu sebentar sebelum membatalkan,
                        // agar fix itu tak hilang dari pilihan.
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(250L) {
                                for (task in pending) task.join()
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        for (task in pending) {
                            try {
                                task.cancel()
                            } catch (_: Exception) {
                            }
                        }
                        bestFix(collected.toList())
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (fix != null && (allowStale || !isStaleFix(fix))) return@withContext fix
                if (allowStale) lastKnownFix(LOCATION_LASTKNOWN_MAX_MS) else null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun setupTapIntent(): android.app.PendingIntent {
        cachedSetupTap?.let { return it }
        val intent = android.content.Intent(this, com.redeye.parentalmonitor.ui.MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return android.app.PendingIntent.getActivity(this, 0, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE).also { cachedSetupTap = it }
    }

    private suspend fun sendInitialData() {
        try {
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                return
            }
            if (!hasNetwork()) {
                initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 5 * 60_000L
                return
            }
            if (NetworkUtils.isAuthBlocked(preferencesManager)) {
                initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
                return
            }
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Collecting SMS history...")
            repairCursorsAfterProviderReset()
            val entrySmsId = try { preferencesManager.lastSmsId } catch (_: Exception) { 0L }
            val entrySmsDate = try { preferencesManager.lastSmsTimestamp } catch (_: Exception) { 0L }
            val pendingSms = mutableListOf<com.redeye.parentalmonitor.data.models.SmsData>()
            var smsReadFailed = false
            var smsCursor = entrySmsId
            var smsDate = entrySmsDate
            var smsPages = 0
            var smsLastFull = false
            while (smsPages < 5) {
                val page = try { smsRepository.getNewSms(smsCursor, smsDate) } catch (_: Exception) {
                    smsReadFailed = true
                    emptyList()
                }
                if (page.isEmpty()) break
                pendingSms.addAll(page)
                if (page.size >= 100) {
                    smsCursor = page.last().id
                    smsDate = page.last().date
                } else {
                    smsCursor = maxOf(smsCursor, page.maxOf { it.id })
                    smsDate = maxOf(smsDate, page.maxOf { it.date })
                }
                smsPages++
                smsLastFull = page.size >= 100
                if (page.size < 100) break
            }
            var smsTruncated = smsPages >= 5 && smsLastFull
            if (smsTruncated) {
                val probe = try { smsRepository.getNewSms(smsCursor, smsDate) } catch (_: Exception) {
                    smsReadFailed = true
                    emptyList()
                }
                smsTruncated = probe.isNotEmpty()
            }
            val seenSmsIds = HashSet<Long>()
            pendingSms.retainAll { seenSmsIds.add(it.id) }
            // Urutan kirim HARUS leksikografik (tanggal,id) — sama dengan
            // arah kursor persisten (issue #688): kursor yang disimpan per
            // potongan adalah maksimum leksikografik dari yang terkirim,
            // jadi berhenti di tengah hanya aman bila yang terkirim selalu
            // awalan leksikografik. Urutan id murni membuat baris
            // berperingkat lebih kecil yang belum terkirim hilang permanen.
            pendingSms.sortWith(compareBy({ it.date }, { it.id }))
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Found ${pendingSms.size} SMS messages")

            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Collecting call history...")
            val entryCallTs = try { preferencesManager.lastCallTimestamp } catch (_: Exception) { 0L }
            val entryCallId = try { preferencesManager.lastCallId } catch (_: Exception) { 0L }
            val pendingCalls = mutableListOf<com.redeye.parentalmonitor.data.models.CallData>()
            var callReadFailed = false
            var callTs = entryCallTs
            var callId = entryCallId
            var callPages = 0
            var callLastFull = false
            while (callPages < 5) {
                val page = try { callLogRepository.getNewCalls(callTs, callId) } catch (_: Exception) {
                    callReadFailed = true
                    emptyList()
                }
                if (page.isEmpty()) break
                pendingCalls.addAll(page)
                if (page.size >= 100) {
                    callTs = page.last().date
                    callId = page.last().id
                } else {
                    callTs = maxOf(callTs, page.maxOf { it.date })
                    callId = maxOf(callId, page.maxOf { it.id })
                }
                callPages++
                callLastFull = page.size >= 100
                if (page.size < 100) break
            }
            var callTruncated = callPages >= 5 && callLastFull
            if (callTruncated) {
                val probe = try { callLogRepository.getNewCalls(callTs, callId) } catch (_: Exception) {
                    callReadFailed = true
                    emptyList()
                }
                callTruncated = probe.isNotEmpty()
            }
            val seenCallIds = HashSet<Long>()
            pendingCalls.retainAll { seenCallIds.add(it.id) }
            pendingCalls.sortWith(compareBy({ it.date }, { it.id }))
            if (pendingSms.isEmpty() && pendingCalls.isEmpty()) {
                if (smsReadFailed || callReadFailed) {
                    initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
                    android.util.Log.w("MonitoringService", "Sinkron awal ditunda: riwayat SMS/panggilan tak bisa dibaca")
                    return
                }
                val wasDone = try { preferencesManager.initialSyncDone } catch (_: Exception) { true }
                val queuedNow = try { messageQueue.getQueueSize() } catch (_: Exception) { 0 }
                preferencesManager.setInitialSyncDoneSync(true)
                if (!wasDone && queuedNow == 0) sendToTelegram("Monitoring jalan. Belum ada riwayat SMS/panggilan di HP ini.")
                return
            }
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Sending start message...")
            val startMessage = buildString {
                appendLine("📱 <b>Pemantauan dimulai</b>")
                appendLine()
                appendLine("⏰ Waktu: ${formatDate(System.currentTimeMillis())}")
                appendLine()
                appendLine("📊 Ditemukan di perangkat:")
                appendLine("• SMS: ${pendingSms.size}")
                appendLine("• Panggilan: ${pendingCalls.size}")
                appendLine()
                appendLine("Mengirim riwayat...")
            }
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                return
            }
            if (!initialStartSent) {
                // Pembuka ikut prioritas (issue #887): potongan
                // riwayat terantre prioritas dan worker menguras
                // prioritas lebih dulu, jadi pembuka yang terantre
                // non-prioritas tiba SESUDAH riwayatnya. Status
                // QUEUED kini juga dihitung terkirim (tak diulang)
                // agar pembuka tak ganda dari antrean + kirim ulang.
                initialStartSent = sendFitted(startMessage, queueOnFail = true, queuePriority = true) != SendStatus.DROPPED
                delay(500)
            }
            var initialOk = true

            if (pendingSms.isNotEmpty()) {
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Sending ${pendingSms.size} SMS...")
                val smsTotal = pendingSms.size
                var smsTop: com.redeye.parentalmonitor.data.models.SmsData? = null
                var smsSemuaTerkirim = true
                for ((index, part) in pendingSms.chunked(10).withIndex()) {
                    if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                        initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                        return
                    }
                    if (messageQueue.getQueueSize() >= DATA_QUEUE_SOFT_LIMIT) {
                        initialOk = false
                        smsSemuaTerkirim = false
                        break
                    }
                    val message = buildString {
                        appendLine("💬 <b>Riwayat SMS (${index * 10 + 1}-${index * 10 + part.size} dari $smsTotal)</b>")
                        appendLine()
                        part.forEach { sms ->
                            appendLine("📞 Nomor: ${Html.escape(sms.address)}")
                            val full = Html.escape(smsBodyTampil(sms.body))
                            val body = full.take(safeCut(full, 200))
                            appendLine("📝 Isi: $body${if (full.length > body.length) "..." else ""}")
                            appendLine("🔄 Jenis: ${sms.getTypeString()}")
                            appendLine("⏰ Waktu: ${formatDate(sms.date)}")
                            appendLine("━━━━━━━━━━━━━━━━")
                        }
                    }
                    val sentSmsPart = sendFitted(message, queueOnFail = true, queuePriority = true)
                    // QUEUED hanya setara terkirim bila antrean
                    // persisten (issue #2148): pada mode volatil
                    // (penyimpanan terenkripsi tak tersedia) isi
                    // antrean hilang bila proses mati, jadi kursor
                    // tak boleh maju — riwayat dibaca ulang pada
                    // sinkron berikutnya daripada hilang permanen.
                    val smsTercatat = sentSmsPart == SendStatus.SENT || (sentSmsPart == SendStatus.QUEUED && !messageQueue.isVolatileOnly())
                    if (smsTercatat) {
                        val topPart = part.maxWithOrNull(compareBy({ it.date }, { it.id }))
                        val topPrev = smsTop
                        if (topPart != null && (topPrev == null || topPart.date > topPrev.date || (topPart.date == topPrev.date && topPart.id > topPrev.id))) {
                            smsTop = topPart
                        }
                        val t = smsTop
                        if (t != null) {
                            try { preferencesManager.setSmsCursorSync(t.id, t.date) } catch (_: Exception) { }
                        }
                    } else {
                        initialOk = false
                        smsSemuaTerkirim = false
                        break
                    }
                    delay(500)
                }
                if (smsSemuaTerkirim && !smsTruncated) {
                    val tuntasSms = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(
                        try { preferencesManager.lastSmsId } catch (_: Exception) { 0L },
                        try { preferencesManager.lastSmsTimestamp } catch (_: Exception) { 0L },
                        pendingSms.map { it.id to it.date }
                    )
                    try { preferencesManager.setSmsCursorSync(tuntasSms.first, tuntasSms.second, pendingSms.maxOfOrNull { it.id } ?: 0L) } catch (_: Exception) { }
                }
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "All SMS sent")
            }

            if (pendingCalls.isNotEmpty()) {
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Sending ${pendingCalls.size} calls...")
                val callTotal = pendingCalls.size
                var callTop: com.redeye.parentalmonitor.data.models.CallData? = null
                var callSemuaTerkirim = true
                for ((index, part) in pendingCalls.chunked(10).withIndex()) {
                    if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                        initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                        return
                    }
                    if (messageQueue.getQueueSize() >= DATA_QUEUE_SOFT_LIMIT) {
                        initialOk = false
                        callSemuaTerkirim = false
                        break
                    }
                    val message = buildString {
                        appendLine("📞 <b>Riwayat Panggilan (${index * 10 + 1}-${index * 10 + part.size} dari $callTotal)</b>")
                        appendLine()
                        part.forEach { call ->
                            appendLine("📱 Nomor: ${Html.escape(call.number)}")
                            if (call.name != null) {
                                appendLine("👤 Nama: ${Html.escape(call.name)}")
                            }
                            appendLine("🔄 Jenis: ${call.getTypeString()}")
                if (call.simLabel.isNotEmpty()) appendLine("📱 " + call.simLabel)
                            appendLine("⏱️ Durasi: ${call.getDurationString()}")
                            appendLine("⏰ Waktu: ${formatDate(call.date)}")
                            appendLine("━━━━━━━━━━━━━━━━")
                        }
                    }
                    val sentCallPart = sendFitted(message, queueOnFail = true, queuePriority = true)
                    // Pola #2148 yang sama untuk panggilan.
                    val callTercatat = sentCallPart == SendStatus.SENT || (sentCallPart == SendStatus.QUEUED && !messageQueue.isVolatileOnly())
                    if (callTercatat) {
                        val topPart = part.maxWithOrNull(compareBy({ it.date }, { it.id }))
                        val topPrev = callTop
                        if (topPart != null && (topPrev == null || topPart.date > topPrev.date || (topPart.date == topPrev.date && topPart.id > topPrev.id))) {
                            callTop = topPart
                        }
                        val t = callTop
                        if (t != null) {
                            try { preferencesManager.setCallCursorSync(t.date, t.id) } catch (_: Exception) { }
                        }
                    } else {
                        initialOk = false
                        callSemuaTerkirim = false
                        break
                    }
                    delay(500)
                }
                if (callSemuaTerkirim && !callTruncated) {
                    val tuntasCall = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(
                        try { preferencesManager.lastCallId } catch (_: Exception) { 0L },
                        try { preferencesManager.lastCallTimestamp } catch (_: Exception) { 0L },
                        pendingCalls.map { it.id to it.date }
                    )
                    try { preferencesManager.setCallCursorSync(tuntasCall.second, tuntasCall.first, pendingCalls.maxOfOrNull { it.id } ?: 0L) } catch (_: Exception) { }
                }
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "All calls sent")
            }

            // Final message
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Sending completion message...")
            val photoState = if (isPhotoPaused()) {
                val leftMin = ((photoPausedElapsed() - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
                "dijeda (sisa $leftMin mnt)"
            } else if (preferencesManager.cameraInterval <= 0) {
                "manual saja (/photo)"
            } else {
                "tiap ${preferencesManager.cameraInterval} mnt"
            }
            val completeMessage = buildString {
                appendLine("✅ <b>Sinkron riwayat selesai</b>")
                appendLine()
                appendLine("Mulai sekarang, hanya SMS dan panggilan baru yang dikirim.")
                appendLine()
                appendLine("📊 <b>Kini</b>")
                appendLine("Monitoring: JALAN")
                appendLine("Interval data: tiap ${preferencesManager.syncInterval} mnt")
                appendLine("Foto: $photoState")
                appendLine("Antrean: ${messageQueue.getQueueSize()}")
                appendLine()
                appendLine("Semua perintah ada di menu bot — ketuk /help kapan saja.")
            }
            val pausedAtTail = try { preferencesManager.monitoringPaused } catch (_: Exception) { false }
            if (initialOk && !smsReadFailed && !callReadFailed && !smsTruncated && !callTruncated) {
                if (pausedAtTail) {
                    initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 60_000L
                } else {
                    // Penutup juga prioritas (issue #887) agar tak
                    // didahului potongan riwayat yang terantre.
                    sendFitted(completeMessage, queueOnFail = true, queuePriority = true)
                    initialSyncRetryAt = 0L
                    initialStartSent = false
                    initialPartialNotified = false
                    preferencesManager.setInitialSyncDoneSync(true)
                }
            } else {
                initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
                if (!pausedAtTail && !initialPartialNotified) {
                    // Seprioritas juga (issue #887); QUEUED dihitung
                    // sudah diberitahu agar tak terkirim ganda.
                    initialPartialNotified = sendFitted("Sinkron riwayat terkirim sebagian. Sisanya menyusul otomatis.", queueOnFail = true, queuePriority = true) != SendStatus.DROPPED
                }
            }
            idleDataCycles = 0
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "=== Initial data sending complete ===")

        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "Error in initial sync: ${redactToken(e.message)}")
            try {
                if (!preferencesManager.initialSyncDone) initialSyncRetryAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
            } catch (_: Exception) {
            }
        }
    }

    // Mengembalikan true bila ada kursor yang direset (basis provider
    // berganti): pemanggil jalur rutin harus melewati siklus ini dan
    // menyerahkan basis yang ter-restore ke sinkron awal massal, bukan
    // meneruskannya butir-per-butir berlabel "baru" (issue #677).
    private fun repairCursorsAfterProviderReset(): Boolean {
        var resetHappened = false
        // Jatah probe reset basis (issue #1091): dua query
        // provider (id terbaru SMS + panggilan) dulu dibayar
        // di SETIAP siklus data untuk kejadian yang hampir
        // tak pernah terjadi (basis diganti/restore). Kini
        // probe hanya jatuh tempo tiap 15 menit atau bila
        // salah satu kursor berubah sejak probe terakhir;
        // cabang backfill timestamp warisan tetap tiap siklus
        // (murah: hanya berjalan selama timestamp kosong).
        val probeSmsCursor = try { preferencesManager.lastSmsId } catch (_: Exception) { 0L }
        val probeCallCursor = try { preferencesManager.lastCallId } catch (_: Exception) { 0L }
        // Cap probe ditulis di AKHIR fungsi sesudah probe
        // sungguhan berjalan (issue #2171): dulu dicap di
        // sini, sebelum query — satu galat provider pada
        // siklus probe menelan deteksi reset basis selama
        // 15 menit penuh.
        val probeDue = synchronized(providerProbeLock) {
            val nowP = android.os.SystemClock.elapsedRealtime()
            nowP - providerProbeAt >= 15 * 60_000L ||
                providerProbeSms != probeSmsCursor || providerProbeCall != probeCallCursor
        }
        // Keberhasilan sisi SMS dicatat terpisah (issue
        // #2315): try SMS dan try panggilan terpisah, jadi
        // galat SMS yang ditelan catch-nya sendiri dulu tetap
        // membuat sisi panggilan menulis cap 15 menit.
        var probeSmsOk = true
        try {
            val smsCursor = preferencesManager.lastSmsId
            if (smsCursor > 0L && probeDue) {
                val newest = smsRepository.newestSmsId()
                if (com.redeye.parentalmonitor.utils.CursorRepair.shouldReset(smsCursor, newest)) {
                    preferencesManager.resetSmsCursorSync()
                    resetHappened = true
                    android.util.Log.w("MonitoringService", "Kursor SMS direset: basis data pesan berganti (id $newest < $smsCursor)")
                }
            }
            val currentSms = preferencesManager.lastSmsId
            if (currentSms > 0L && preferencesManager.lastSmsTimestamp <= 0L) {
                val ts = smsRepository.smsDateForId(currentSms)
                if (ts > 0L) {
                    preferencesManager.setSmsCursorSync(currentSms, ts, currentSms)
                } else {
                    // Baris kursor tak ada lagi di basis (issue
                    // #1166): kursor warisan bertimestamp 0 pada
                    // basis yang menyusut (restore dangkal/hapus
                    // teratas) — jangkar ulang ke baris teratas
                    // yang benar-benar ada agar lengan DATE
                    // predikat keyset bisa bekerja lagi.
                    val newestId = smsRepository.newestSmsId()
                    if (newestId in 1 until currentSms) {
                        val nts = smsRepository.smsDateForId(newestId)
                        if (nts > 0L) preferencesManager.setSmsCursorSync(newestId, nts, newestId)
                    }
                }
            }
            // Pulih kursor teracuni tanggal masa depan (issue
            // #1374): tanggal kursor melewati batas atas berarti
            // satu baris masa depan sudah memajukannya dan semua
            // baris normal terhalang. Jangkar ulang ke baris
            // terbesar yang KETAT di bawah posisi teracuni dan
            // di bawah batas — korban terpilih lagi, baris racun
            // sendiri tertunda oleh batas ambil, dan tak ada
            // kirim ulang. Tanpa pendahulu: reset penuh.
            val batasSms = com.redeye.parentalmonitor.utils.CursorAdvance.batasAtas(System.currentTimeMillis())
            val racunId = preferencesManager.lastSmsId
            val racunTs = preferencesManager.lastSmsTimestamp
            if (racunId > 0L && racunTs > batasSms) {
                val pred = smsRepository.smsPendahulu(racunTs, racunId, batasSms)
                // Pembeda racun vs jam dimundurkan (issue
                // #1388): baris racun MELOMPAT jauh dari lalu
                // lintas normal (pendahulunya jauh di belakang),
                // sedangkan jam yang dimundurkan menggeser
                // seluruh era bersama-sama (pendahulu rapat di
                // belakang kursor). Jangkar ulang hanya untuk
                // lompatan besar; kasus rapat sembuh sendiri
                // begitu jam melewati tanggal kursor, tanpa
                // risiko kirim ulang riwayat.
                if (pred != null && racunTs - pred.second > com.redeye.parentalmonitor.utils.CursorAdvance.TOLERANSI_MASA_DEPAN_MS) {
                    try { preferencesManager.setSmsCursorSync(pred.first, pred.second, pred.first) } catch (_: Exception) { }
                    android.util.Log.w("MonitoringService", "Kursor SMS teracuni tanggal masa depan dijangkar ulang (ts $racunTs > batas $batasSms)")
                } else if (pred == null) {
                    try { preferencesManager.resetSmsCursorSync() } catch (_: Exception) { }
                    resetHappened = true
                    android.util.Log.w("MonitoringService", "Kursor SMS teracuni tanggal masa depan direset - tak ada pendahulu normal (ts $racunTs > batas $batasSms)")
                }
                // Kasus celah rapat (dugaan jam dimundurkan)
                // sengaja TANPA log tindakan (issue #1405): log
                // lama tercetak di luar cabang sehingga berbunyi
                // seolah jangkar/reset terjadi.
            }
        } catch (_: Exception) {
            probeSmsOk = false
        }
        try {
            val callCursor = preferencesManager.lastCallId
            if (callCursor > 0L && probeDue) {
                val newest = callLogRepository.newestCallId()
                if (com.redeye.parentalmonitor.utils.CursorRepair.shouldReset(callCursor, newest)) {
                    preferencesManager.resetCallCursorSync()
                    resetHappened = true
                    android.util.Log.w("MonitoringService", "Kursor panggilan direset: basis data panggilan berganti (id $newest < $callCursor)")
                }
            }
            // Backfill timestamp kursor warisan (id>0, timestamp==0) —
            // padanan sisi SMS di atas; tanpa ini cabang urutan _ID ASC
            // di getNewCalls bisa melompati baris saat paging (issue #725).
            val currentCall = preferencesManager.lastCallId
            if (currentCall > 0L && preferencesManager.lastCallTimestamp <= 0L) {
                val ts = callLogRepository.callDateForId(currentCall)
                if (ts > 0L) {
                    preferencesManager.setCallCursorSync(ts, currentCall, currentCall)
                } else {
                    // Padanan SMS (issue #1166): jangkar ulang
                    // ke baris teratas yang ada.
                    val newestId = callLogRepository.newestCallId()
                    if (newestId in 1 until currentCall) {
                        val nts = callLogRepository.callDateForId(newestId)
                        if (nts > 0L) preferencesManager.setCallCursorSync(nts, newestId, newestId)
                    }
                }
            }
            // Padanan SMS: pulih kursor panggilan teracuni
            // tanggal masa depan (issue #1374).
            val batasCall = com.redeye.parentalmonitor.utils.CursorAdvance.batasAtas(System.currentTimeMillis())
            val racunCallId = preferencesManager.lastCallId
            val racunCallTs = preferencesManager.lastCallTimestamp
            if (racunCallId > 0L && racunCallTs > batasCall) {
                val pred = callLogRepository.callPendahulu(racunCallTs, racunCallId, batasCall)
                // Pembeda racun vs jam dimundurkan seperti sisi
                // SMS (issue #1388).
                if (pred != null && racunCallTs - pred.second > com.redeye.parentalmonitor.utils.CursorAdvance.TOLERANSI_MASA_DEPAN_MS) {
                    try { preferencesManager.setCallCursorSync(pred.second, pred.first, pred.first) } catch (_: Exception) { }
                    android.util.Log.w("MonitoringService", "Kursor panggilan teracuni tanggal masa depan dijangkar ulang (ts $racunCallTs > batas $batasCall)")
                } else if (pred == null) {
                    try { preferencesManager.resetCallCursorSync() } catch (_: Exception) { }
                    resetHappened = true
                    android.util.Log.w("MonitoringService", "Kursor panggilan teracuni tanggal masa depan direset - tak ada pendahulu normal (ts $racunCallTs > batas $batasCall)")
                }
                // Kasus celah rapat tanpa log tindakan (#1405).
            }
            // Probe selesai tanpa galat: cap jatuh temponya
            // sekarang (issue #2171). Galat di mana pun di
            // atas melompat ke catch dan cap tak ditulis,
            // jadi probe dicoba lagi siklus berikutnya.
            // Sisi SMS dinilai lewat probeSmsOk (issue
            // #2315) karena try-nya terpisah dari sisi ini.
            if (probeDue && probeSmsOk) {
                synchronized(providerProbeLock) {
                    providerProbeAt = android.os.SystemClock.elapsedRealtime()
                    providerProbeSms = try { preferencesManager.lastSmsId } catch (_: Exception) { providerProbeSms }
                    providerProbeCall = try { preferencesManager.lastCallId } catch (_: Exception) { providerProbeCall }
                }
            }
        } catch (_: Exception) {
        }
        if (resetHappened) {
            try { preferencesManager.setInitialSyncDoneSync(false) } catch (_: Exception) { }
        }
        return resetHappened
    }

    private val dataCheckLock = java.util.concurrent.Semaphore(1)
    private val providerProbeLock = Any()
    private var providerProbeAt = 0L
    private var providerProbeSms = -1L
    private var providerProbeCall = -1L

    // Hasil cek data dibedakan (issue #2363): kunci sibuk
    // bukan "tak ada data" — pemicu langsung yang gagal
    // mengambil kunci karena siklus berkala memegangnya
    // dulu membuang hasilnya dan mencap throttle, jadi
    // SMS/panggilan baru menunggu siklus berkala berikut.
    private enum class DataCheckHasil { ADA, TIDAK_ADA, SIBUK, PRA_LOGIN }

    private suspend fun checkAndSendNewDataHasil(): DataCheckHasil {
        // Audit 2307: loop yang sudah jalan saat /logout tak
        // boleh terus mengumpulkan — cek rutin + pemicu
        // SMS/panggilan langsung gugur pra-login, sebelum
        // kunci data diambil.
        if (awaitingOwnerLogin()) return DataCheckHasil.PRA_LOGIN
        if (!dataCheckLock.tryAcquire()) return DataCheckHasil.SIBUK
        try {
            return if (checkAndSendNewDataLocked()) DataCheckHasil.ADA else DataCheckHasil.TIDAK_ADA
        } finally {
            dataCheckLock.release()
        }
    }

    private suspend fun checkAndSendNewData(): Boolean =
        checkAndSendNewDataHasil() == DataCheckHasil.ADA

    private var lastImmediateCheckAt = 0L
    private val immediateCheckLock = Any()
    private var immediateCheckRunning = false
    private var immediateCheckPending = false

    private suspend fun triggerImmediateCheck() {
        try {
            if (!preferencesManager.isConfigured() || preferencesManager.userDisabledMonitoring || preferencesManager.monitoringPaused) return
            synchronized(immediateCheckLock) {
                if (immediateCheckRunning) {
                    // Pemeriksaan sedang berjalan: catat pemicu
                    // ini sebagai tertunda agar diperiksa sekali
                    // lagi sesudahnya (issue #951). Pola lama
                    // mencap throttle SEBELUM cek lalu menelan
                    // pemicu yang datang selama cek berjalan —
                    // SMS/panggilan di jendela itu hilang sampai
                    // putaran berkala berikutnya.
                    immediateCheckPending = true
                    return
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (lastImmediateCheckAt > 0L && now - lastImmediateCheckAt < 15_000L) {
                    // Pemicu di jendela throttle tak ditelan
                    // (issue #2161): #951 hanya menandai tertunda
                    // bila cek SEDANG berjalan; pemicu sesudah
                    // cek selesai tetapi masih dalam 15 detik
                    // sejak cap akhir putaran dulu jatuh ke
                    // return tanpa penanda. Kini ditandai dan
                    // dijadwalkan ulang tepat sesudah jendela
                    // throttle berakhir.
                    if (!immediateCheckPending) {
                        immediateCheckPending = true
                        val sisaMs = 15_000L - (now - lastImmediateCheckAt)
                        serviceScope.launch {
                            delay(sisaMs + 100L)
                            synchronized(immediateCheckLock) { immediateCheckPending = false }
                            triggerImmediateCheck()
                        }
                    }
                    return
                }
                immediateCheckRunning = true
            }
            try {
                while (true) {
                    delay(1_500)
                    // Kunci data dipegang siklus berkala
                    // (issue #2363): tunggu dan coba lagi
                    // alih-alih membuang pemicu — siklus
                    // berkala mungkin sudah melewati
                    // pembacaan SMS/panggilan yang memicu
                    // cek ini. Plafon ±10 menit; cap
                    // throttle hanya ditulis sesudah cek
                    // sungguhan berjalan (atau plafon habis).
                    var hasil = checkAndSendNewDataHasil()
                    var tungguSibuk = 0
                    while (hasil == DataCheckHasil.SIBUK && tungguSibuk < 120) {
                        delay(5_000)
                        tungguSibuk++
                        hasil = checkAndSendNewDataHasil()
                    }
                    // Cap throttle ditulis di AKHIR putaran
                    // (pola issue #751), bukan sebelum cek.
                    val again = synchronized(immediateCheckLock) {
                        lastImmediateCheckAt = android.os.SystemClock.elapsedRealtime()
                        if (immediateCheckPending) {
                            immediateCheckPending = false
                            true
                        } else {
                            immediateCheckRunning = false
                            false
                        }
                    }
                    if (!again) break
                }
            } finally {
                synchronized(immediateCheckLock) { immediateCheckRunning = false }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Pembatalan korutin diteruskan, tidak ditelan
            // catch-all (issue #1013, pola #997).
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun checkAndSendNewDataLocked(): Boolean {
        if (initialSyncRunning.get()) return false
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return false
        if (!hasNetwork()) return false
        if (NetworkUtils.rateLimitedRemainMs() > 0L) return false
        if (repairCursorsAfterProviderReset()) {
            // Basis provider berganti: lewati siklus rutin ini; sinkron
            // awal (format massal + batas + pemberitahuan terpotong)
            // menangani basis yang ter-restore.
            startInitialSync(false)
            return false
        }
        var found = false
        try {
            // Pembatalan diteruskan, tak ditelan (issue #2378).
            try { checkPermissionHealth() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
            try { checkSimIdentity() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
            val lastSms = try {
                preferencesManager.lastSmsId
            } catch (_: Exception) {
                0L
            }
            val lastSmsTs = try {
                preferencesManager.lastSmsTimestamp
            } catch (_: Exception) {
                0L
            }
            // Penyelesaian sisi SMS untuk cap akhir putaran (issue
            // #886): halaman kosong berarti sisi ini tuntas seketika.
            var smsTuntas = false
            // Isolasi per sumber (issue #1219): bacaan yang
            // melempar (izin SMS tercabut, provider galat)
            // tak boleh membatalkan sisa siklus — sisi
            // panggilan tetap dibaca. Halaman gagal BUKAN
            // halaman kosong: sisi ini tak ditandai tuntas.
            var smsReadFailed = false
            val lastSmsIdMax = try {
                preferencesManager.lastSmsIdMax
            } catch (_: Exception) {
                0L
            }
            val smsPage = try {
                smsRepository.getNewSms(lastSms, lastSmsTs, lastSmsIdMax)
            } catch (_: Exception) {
                smsReadFailed = true
                emptyList()
            }
            smsTuntas = smsPage.isEmpty() && !smsReadFailed
            if (smsPage.isNotEmpty()) {
                var smsCursor = lastSms
                var smsDate = lastSmsTs
                // Jangkar sapuan SMS #2020: maju per potongan
                // bersama pasangan, seperti sisi panggilan.
                var smsIdMax = lastSmsIdMax
                // Cermin topi jangkar #2021 sisi SMS: baris
                // terlambat halaman ini + yang sudah terkirim.
                val lateIdsHalamanSms = smsPage.filter { it.date < lastSmsTs }.map { it.id }.toSet()
                val lateTerkirimSms = mutableSetOf<Long>()
                var smsSentAny = false
                val freqMap = try { freqForNumbers(smsPage.map { it.address }) } catch (_: Exception) { null }
                val knownMap = try { smsPage.map { it.address }.distinct().associateWith { isKnownContact(it) } } catch (_: Exception) { null }
                var smsHabis = true
                var smsTulisGagal = false
                for (part in smsPage.chunked(10)) {
                    if (messageQueue.getQueueSize() >= DATA_QUEUE_SOFT_LIMIT) {
                        smsHabis = false
                        break
                    }
                    val sentSms = sendFitted(formatSmsMessage(part, freqMap, knownMap), queueOnFail = true, queuePriority = true)
                    // QUEUED hanya setara terkirim bila antrean
                    // persisten (issue #2278, pola #2148): pada
                    // mode volatil isi antrean hilang bila proses
                    // mati, jadi kursor tak boleh maju — pesan
                    // dibaca ulang pada siklus berikut daripada
                    // hilang permanen.
                    val smsTercatat = sentSms == SendStatus.SENT || (sentSms == SendStatus.QUEUED && !messageQueue.isVolatileOnly())
                    if (smsTercatat) {
                        val advSms = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(smsCursor, smsDate, part.map { it.id to it.date })
                        smsCursor = advSms.first
                        smsDate = advSms.second
                        smsIdMax = com.redeye.parentalmonitor.utils.CursorAdvance.idMaks(smsIdMax, part.map { it.id to it.date })
                        lateTerkirimSms.addAll(part.filter { it.date < lastSmsTs }.map { it.id })
                        val jangkarTerbitSms = com.redeye.parentalmonitor.utils.CursorAdvance.jangkarTerbit(smsIdMax, (lateIdsHalamanSms - lateTerkirimSms).minOrNull())
                        val okSms = try { preferencesManager.setSmsCursorSync(smsCursor, smsDate, jangkarTerbitSms) } catch (_: Exception) { false }
                        if (!okSms) smsTulisGagal = true
                        smsSentAny = true
                        found = true
                    } else {
                        smsHabis = false
                        break
                    }
                }
                if (smsHabis) {
                    val tuntas = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(lastSms, lastSmsTs, smsPage.map { it.id to it.date })
                    val tuntasIdMaxSms = com.redeye.parentalmonitor.utils.CursorAdvance.idMaks(lastSmsIdMax, smsPage.map { it.id to it.date })
                    // smsTulisGagal (issue #1191): tulisan per
                    // potongan yang gagal senyap harus tetap
                    // ditambal penutup walau variabel kursor
                    // sudah maju — penjaga nilai saja melewatkannya.
                    // Penjaga kini mencakup jangkar juga (#2020):
                    // halaman sapuan murni tak menggerakkan
                    // pasangan tetapi menggerakkan jangkar.
                    if (tuntas.first != smsCursor || tuntas.second != smsDate || tuntasIdMaxSms != smsIdMax || smsTulisGagal) {
                        try { preferencesManager.setSmsCursorSync(tuntas.first, tuntas.second, tuntasIdMaxSms) } catch (_: Exception) { }
                    }
                }
                if (smsSentAny) {
                    try { preferencesManager.lastSyncTime = System.currentTimeMillis() } catch (_: Exception) { }
                    try { preferencesManager.lastDataAt = System.currentTimeMillis() } catch (_: Exception) { }
                }
                // Putaran selesai penuh tanpa kiriman (issue #850):
                // cap sinkron tetap maju — sebelumnya query kosong
                // tak pernah mencap, jadi /status menampilkan "belum
                // pernah" selamanya walau sinkron sehat.
                if (smsHabis) {
                    try { preferencesManager.lastSyncTime = System.currentTimeMillis() } catch (_: Exception) { }
                }
                smsTuntas = smsHabis
            }
            val lastCallTs = try {
                preferencesManager.lastCallTimestamp
            } catch (_: Exception) {
                0L
            }
            val lastCallId = try {
                preferencesManager.lastCallId
            } catch (_: Exception) {
                0L
            }
            var callTuntas = false
            var callReadFailed = false
            val lastCallIdMax = try {
                preferencesManager.lastCallIdMax
            } catch (_: Exception) {
                0L
            }
            val callPage = try {
                callLogRepository.getNewCalls(lastCallTs, lastCallId, lastCallIdMax)
            } catch (_: Exception) {
                callReadFailed = true
                emptyList()
            }
            callTuntas = callPage.isEmpty() && !callReadFailed
            if (callPage.isNotEmpty()) {
                var callSentAny = false
                var callCursorId = lastCallId
                var callCursorDate = lastCallTs
                var callIdMax = lastCallIdMax
                // Baris terlambat halaman ini (tanggal di bawah
                // kursor awal siklus = terpilih sapuan #2012)
                // dan yang sudah terkirim — dasar topi jangkar
                // terbit #2021.
                val lateIdsHalaman = callPage.filter { it.date < lastCallTs }.map { it.id }.toSet()
                val lateTerkirim = mutableSetOf<Long>()
                val callKnown = try { callPage.map { it.number }.distinct().associateWith { isKnownContact(it) } } catch (_: Exception) { null }
                var callHabis = true
                var callTulisGagal = false
                for (part in callPage.chunked(10)) {
                    if (messageQueue.getQueueSize() >= DATA_QUEUE_SOFT_LIMIT) {
                        callHabis = false
                        break
                    }
                    val sentCall = sendFitted(formatCallMessage(part, callKnown), queueOnFail = true, queuePriority = true)
                    // Pola #2278 yang sama untuk panggilan.
                    val callTercatat = sentCall == SendStatus.SENT || (sentCall == SendStatus.QUEUED && !messageQueue.isVolatileOnly())
                    if (callTercatat) {
                        val advCall = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(callCursorId, callCursorDate, part.map { it.id to it.date })
                        callCursorId = advCall.first
                        callCursorDate = advCall.second
                        callIdMax = com.redeye.parentalmonitor.utils.CursorAdvance.idMaks(callIdMax, part.map { it.id to it.date })
                        lateTerkirim.addAll(part.filter { it.date < lastCallTs }.map { it.id })
                        val jangkarTerbitCall = com.redeye.parentalmonitor.utils.CursorAdvance.jangkarTerbit(callIdMax, (lateIdsHalaman - lateTerkirim).minOrNull())
                        val okCall = try {
                            preferencesManager.setCallCursorSync(callCursorDate, callCursorId, jangkarTerbitCall)
                        } catch (_: Exception) {
                            false
                        }
                        if (!okCall) callTulisGagal = true
                        callSentAny = true
                        found = true
                    } else {
                        callHabis = false
                        break
                    }
                }
                if (callHabis) {
                    val tuntas = com.redeye.parentalmonitor.utils.CursorAdvance.penyelesaian(lastCallId, lastCallTs, callPage.map { it.id to it.date })
                    val tuntasIdMax = com.redeye.parentalmonitor.utils.CursorAdvance.idMaks(lastCallIdMax, callPage.map { it.id to it.date })
                    // Lewati tulisan yang nilainya sama persis
                    // dengan yang baru ditulis per potongan di atas
                    // (issue #1177) — cermin penjaga sisi SMS.
                    if (tuntas.first != callCursorId || tuntas.second != callCursorDate || tuntasIdMax != callIdMax || callTulisGagal) {
                        try { preferencesManager.setCallCursorSync(tuntas.second, tuntas.first, tuntasIdMax) } catch (_: Exception) { }
                    }
                }
                if (callSentAny) {
                    try { preferencesManager.lastSyncTime = System.currentTimeMillis() } catch (_: Exception) { }
                    try { preferencesManager.lastDataAt = System.currentTimeMillis() } catch (_: Exception) { }
                }
                // Cermin sisi SMS (issue #850): putaran tuntas tanpa
                // kiriman tetap memajukan cap sinkron.
                if (callHabis) {
                    try { preferencesManager.lastSyncTime = System.currentTimeMillis() } catch (_: Exception) { }
                }
                callTuntas = callHabis
            }
            // Putaran tuntas walau KEDUA halaman kosong (issue #886):
            // cap #850 bersarang di cabang halaman non-kosong, jadi
            // ponsel sepi (tak ada SMS/panggilan baru) tak pernah
            // mencap dan /status menampilkan "belum pernah" selamanya
            // walau sinkron sehat. Cap hanya bila kedua sisi selesai
            // penuh — putaran yang terputus antrean/drop tak dihitung.
            if (smsTuntas && callTuntas) {
                try { preferencesManager.lastSyncTime = System.currentTimeMillis() } catch (_: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "Error checking new data: ${redactToken(e.message)}")
        }
        return found
    }

    private suspend fun sendSmsPending(number: String, smsText: String, stagedAt: Long = 0L) {
        val uuid = java.util.UUID.randomUUID()
        val sentAction = "com.redeye.parentalmonitor.SMS_SENT_" + System.nanoTime() + "_" + uuid.toString()
        val baseCode = Math.floorMod(smsReqSeq.addAndGet(1000000), 1000000000) + (uuid.hashCode() and 0xfff)
        val delivered = CompletableDeferred<Boolean>()
        val smsManager = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(android.telephony.SmsManager::class.java)
            } else {
                android.telephony.SmsManager.getDefault()
            }
        } catch (e: Exception) {
            sendToTelegram("⚠️ SMS gagal.")
            return
        }
        val parts: java.util.ArrayList<String> = try {
            smsManager.divideMessage(smsText).ifEmpty { java.util.ArrayList(listOf(smsText)) }
        } catch (e: Exception) {
            sendToTelegram("⚠️ SMS gagal.")
            return
        }
        val expected = parts.size.coerceAtLeast(1)
        val okCount = java.util.concurrent.atomic.AtomicInteger(0)
        val failCount = java.util.concurrent.atomic.AtomicInteger(0)
        val confirmedParts = java.util.Collections.synchronizedSet(java.util.HashSet<Int>())
        val counting = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action != sentAction) return
                try {
                    val part = try { intent?.getIntExtra("part", -1) ?: -1 } catch (_: Exception) { -1 }
                    if (part >= 0) {
                        try { if (!confirmedParts.add(part)) return } catch (_: Exception) { return }
                    } else if (okCount.get() + failCount.get() >= expected) return
                    if (resultCode == android.app.Activity.RESULT_OK) {
                        if (okCount.incrementAndGet() + failCount.get() >= expected) delivered.complete(failCount.get() == 0)
                    } else {
                        if (failCount.incrementAndGet() + okCount.get() >= expected) delivered.complete(false)
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                counting,
                android.content.IntentFilter(sentAction),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {
            sendToTelegram("⚠️ SMS gagal.")
            return
        }
        try {
            try {
                if (parts.size > 1) {
                    val sentIntents = java.util.ArrayList<android.app.PendingIntent>(parts.size)
                    repeat(parts.size) {
                        sentIntents.add(
                            android.app.PendingIntent.getBroadcast(
                                this,
                                baseCode + it * 7919,
                                android.content.Intent(sentAction).putExtra("part", it),
                                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            )
                        )
                    }
                    smsManager.sendMultipartTextMessage(number, null, parts, sentIntents, null)
                } else {
                    val sentIntent = android.app.PendingIntent.getBroadcast(
                        this,
                        baseCode,
                        android.content.Intent(sentAction),
                        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    smsManager.sendTextMessage(number, null, smsText, sentIntent, null)
                }
                val confirmed = withTimeoutOrNull(30_000L + (expected - 1) * 15_000L) { delivered.await() } ?: false
                if (confirmed) {
                    preferencesManager.setLastSmsSendAtSync(System.currentTimeMillis())
                    preferencesManager.clearSmsPendingIf(stagedAt)
                    sendToTelegram("\uD83D\uDCE9 SMS terkirim ke $number.")
                } else if (okCount.get() > 0) {
                    preferencesManager.setLastSmsSendAtSync(System.currentTimeMillis())
                    val smsPreview = try { Html.escape(smsText).let { it.take(safeCut(it, 120)) } } catch (_: Exception) { "" }
                    val smsNotice = if (smsPreview.isEmpty()) "\u26A0\uFE0F SMS terkirim sebagian (${okCount.get()}/$expected bagian). Yang tertunda disimpan; cek ke penerima dulu sebelum coba lagi karena bisa terkirim dobel." else "\u26A0\uFE0F SMS terkirim sebagian (${okCount.get()}/$expected bagian) ke $number. Yang tertunda disimpan; cek ke penerima dulu sebelum coba lagi karena bisa terkirim dobel. Pratinjau teks: $smsPreview"
                    sendToTelegram(smsNotice)
                } else if (failCount.get() == expected) {
                    sendToTelegram("⚠️ SMS gagal terkirim: semua bagian ditolak radio. Yang tertunda disimpan; SMS ini pasti belum sampai — aman untuk /smsconfirm lagi tanpa risiko terkirim dobel.")
                } else {
                    sendToTelegram("⚠️ SMS belum terkonfirmasi terkirim (timeout total). Yang tertunda disimpan; SMS-nya bisa jadi sebenarnya sudah sampai — cek ke penerima dulu sebelum /smsconfirm lagi karena bisa terkirim dobel.")
                }
            } finally {
                try {
                    unregisterReceiver(counting)
                } catch (_: Exception) {
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SecurityException) {
            sendToTelegram("⚠️ Izin SMS belum diberikan. Buka Setup dan berikan izin SMS.")
        } catch (e: Exception) {
            sendToTelegram("⚠️ SMS gagal.")
        }
    }

    // Badan SMS untuk tampil (issue #1470): penopengan
    // OTP dulu hanya berlaku jalur notifikasi — SMS adalah
    // saluran OTP paling umum tetapi tampil utuh. Kini
    // setelan yang sama menutupi badan SMS berkata OTP.
    private fun smsBodyTampil(body: String): String {
        val maskOn = try { preferencesManager.otpMaskEnabled } catch (_: Exception) { true }
        if (!maskOn) return body
        return try {
            if (com.redeye.parentalmonitor.utils.NotificationPrivacy.shouldMask(body)) {
                com.redeye.parentalmonitor.utils.NotificationPrivacy.mask(body)
            } else {
                body
            }
        } catch (_: Exception) {
            body
        }
    }

    private fun formatSmsMessage(smsList: List<com.redeye.parentalmonitor.data.models.SmsData>, freqMap: FreqResult? = null, knownMap: Map<String, Boolean>? = null, live: Boolean = true): String {
        val watchNums = watchNumbers()
        val todayCounts = HashMap<String, Int>()
        var freqFallback: FreqResult? = null
        return buildString {
            appendLine(if (live) "💬 <b>SMS baru (${smsList.size})</b>" else "💬 <b>SMS terakhir (${smsList.size})</b>")
            appendLine()

            smsList.forEach { sms ->
                appendLine("📞 Nomor: ${Html.escape(sms.address)}")
                val tag = smsTag(sms.address, sms.body)
                if (tag.isNotEmpty()) appendLine(tag)
                try {
                    if (watchNumberHit(sms.address, watchNums) != null) appendLine("🚨 Nomor diawasi")
                } catch (_: Exception) {
                }
                try {
                    val key = sms.address.filter { it.isDigit() }.takeLast(10)
                    val fromMap = freqMap?.counts?.get(key)
                    val freqInfo = freqMap?.takeIf { fromMap != null } ?: freqFallback ?: freqForNumbers(smsList.map { it.address }).also { freqFallback = it }
                    val freq = fromMap ?: todayCounts.getOrPut(key) { freqInfo.counts[key] ?: 0 }
                    if (freq >= 3) appendLine("🔁 $freq${if (freqInfo.capped) "+" else ""} x hari ini")
                    val known = knownMap?.get(sms.address) ?: isKnownContact(sms.address)
                    if (!known) appendLine("🆕 Nomor baru (tak ada di kontak)")
                } catch (_: Exception) {
                }
                val full = Html.escape(smsBodyTampil(sms.body))
                val body = full.take(safeCut(full, 200))
                appendLine("📝 Isi: $body${if (full.length > body.length) "..." else ""}")
                appendLine("🔄 Jenis: ${sms.getTypeString()}")
                appendLine("⏰ Waktu: ${formatDate(sms.date)}")
                appendLine("━━━━━━━━━━━━━━━━")
            }
        }
    }

    private fun formatCallMessage(callList: List<com.redeye.parentalmonitor.data.models.CallData>, knownMap: Map<String, Boolean>? = null, live: Boolean = true): String {
        val watchNums = watchNumbers()
        return buildString {
            appendLine(if (live) "📞 <b>Panggilan baru (${callList.size})</b>" else "📞 <b>Panggilan terakhir (${callList.size})</b>")
            appendLine()

            callList.forEach { call ->
                appendLine("📱 Nomor: ${Html.escape(call.number)}")
                if (call.name != null) {
                    appendLine("👤 Nama: ${Html.escape(call.name)}")
                } else {
                    try {
                        val known = knownMap?.get(call.number) ?: isKnownContact(call.number)
                        if (!known) appendLine("🆕 Nomor baru (tak ada di kontak)")
                    } catch (_: Exception) {
                    }
                }
                try {
                    if (watchNumberHit(call.number, watchNums) != null) appendLine("🚨 Nomor diawasi")
                } catch (_: Exception) {
                }
                appendLine("🔄 Jenis: ${call.getTypeString()}")
                if (call.simLabel.isNotEmpty()) appendLine("📱 " + call.simLabel)
                appendLine("⏱️ Durasi: ${call.getDurationString()}")
                appendLine("⏰ Waktu: ${formatDate(call.date)}")
                appendLine("━━━━━━━━━━━━━━━━")
            }
        }
    }

    private fun safeCut(text: String, max: Int): Int {
        return com.redeye.parentalmonitor.utils.TextChunk.safeCut(text, max)
    }

    private enum class SendStatus { SENT, QUEUED, DROPPED }

    private suspend fun sendFitted(message: String, replyMarkup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup? = null, queueOnFail: Boolean = true, queuePriority: Boolean = false): SendStatus {
        // Selama pengalih chat privat aktif (issue #2361)
        // antrean DILARANG di semua cabang fungsi ini:
        // antrean tak membawa tujuan dan worker mengirim
        // ke chat terkonfigurasi (grup), jadi balasan
        // sensitif yang gagal ke chat privat dulu justru
        // terantre ke grup (cabang auth-blocked, pendek,
        // potongan, dan penyelamatan batal).
        val antreBoleh = queueOnFail && replyOverrideChatId.isEmpty()
        if (awaitingOwnerLogin()) return SendStatus.DROPPED
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            if (antreBoleh) {
                val queued = messageQueue.addMessage(message, queuePriority)
                if (queued) MessageScheduler.scheduleMessageSend(this)
                return if (queued) SendStatus.QUEUED else SendStatus.DROPPED
            }
            return SendStatus.DROPPED
        }
        if (message.length <= 4000) {
            var permanent = false
            if (sendToTelegram(message, replyMarkup, false) { permanent = true }) return SendStatus.SENT
            if (permanent) return SendStatus.DROPPED
            if (antreBoleh) {
                val queued = messageQueue.addMessage(message, queuePriority)
                // Petunjuk hanya bila pesan utama benar-benar
                // terantre (issue #2170): dulu terantre tanpa
                // syarat sehingga terkirim yatim tanpa konteks
                // walau pesan utamanya DROPPED.
                if (queued && replyMarkup != null) messageQueue.addMessage("Tap /help untuk menampilkan tombol menu.")
                if (queued) MessageScheduler.scheduleMessageSend(this)
                return if (queued) SendStatus.QUEUED else SendStatus.DROPPED
            }
            return SendStatus.DROPPED
        }
        var sentAny = false
        var permanentLoss = false
        val failed = mutableListOf<String>()
        val chunks = mutableListOf<String>()
        var rest = message
        while (rest.length > 4000) {
            val cut = safeCut(rest, 4000)
            chunks.add(rest.substring(0, cut))
            rest = rest.substring(cut)
        }
        chunks.add(rest)
        var lastSentIdx = -1
        val permanentIdx = mutableSetOf<Int>()
        try {
            for ((idx, chunk) in chunks.withIndex()) {
                val markup = if (idx == chunks.lastIndex) replyMarkup else NO_MARKUP
                var permanent = false
                if (!sendToTelegram(chunk, markup, false) { permanent = true }) {
                    if (!permanent) {
                        failed.add(chunk)
                        for (restIdx in idx + 1 until chunks.size) failed.add(chunks[restIdx])
                        break
                    }
                    permanentLoss = true
                    permanentIdx.add(idx)
                } else {
                    lastSentIdx = idx
                    sentAny = true
                }
                if (idx != chunks.lastIndex) delay(300)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (antreBoleh) {
                val pending = ArrayList<String>()
                // Potongan yang sudah DITOLAK PERMANEN tak ikut
                // diselamatkan (issue #1242): penanda lastSentIdx
                // hanya maju pada sukses, jadi potongan mati
                // sesudah sukses terakhir ikut terantre dan dicoba
                // ulang percuma oleh worker.
                for (restIdx in lastSentIdx + 1 until chunks.size) {
                    if (restIdx !in permanentIdx) pending.add(chunks[restIdx])
                }
                for (f in failed) {
                    if (!pending.contains(f)) pending.add(f)
                }
                if (pending.isNotEmpty()) {
                    try {
                        // Hasil per item juga dihitung di
                        // jalur batal ini (issue #1731):
                        // kegagalan antre di sini dulu tak
                        // tercatat di penghitung mana pun.
                        val perItemBatal = messageQueue.addMessagesPerItemDetailed(pending, queuePriority)
                        repeat(perItemBatal.count { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.FAILED }) { noteUnqueueableMessage() }
                        if (perItemBatal.any { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED }) MessageScheduler.scheduleMessageSend(this)
                    } catch (_: Exception) {
                    }
                }
            }
            throw e
        }
        if (permanentLoss) {
            var tailQueued = false
            var tailAnyQueued = false
            if (antreBoleh && failed.isNotEmpty()) {
                // Ekor transien diantrekan untuk SEMUA pemanggil
                // (issue #1239): dulu pemanggil prioritas dikecualikan
                // dari antrean ekor di cabang campuran ini, sehingga
                // ekornya hilang senyap sementara status akhir SENT
                // membuat kursor pemanggil tetap maju.
                // Hasil antre dinilai PER ITEM (issue #1260):
                // addMessages all-or-nothing membuat antre sebagian
                // terbaca gagal total — ekor yang terantre tetap
                // dikirim worker (dobel terhadap status SENT) dan
                // ekor yang gagal total hilang tanpa catatan.
                val perItem = try {
                    messageQueue.addMessagesPerItemDetailed(failed, queuePriority)
                } catch (_: Exception) {
                    List(failed.size) { com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.FAILED }
                }
                tailQueued = perItem.all { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED }
                tailAnyQueued = perItem.any { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED }
                // Hanya FAILED yang dicatat di sini (issue
                // #1633): item EVICTED sudah dihitung
                // akuntansi eviksi antrean (overflow/
                // prioritas) — mencatatnya lagi sebagai
                // "ditolak Telegram" menggandakan hitungan
                // DAN salah sebab; FAILED (persist gagal)
                // masuk penghitung antrean-lokal sendiri.
                repeat(perItem.count { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.FAILED }) { noteUnqueueableMessage() }
                // Petunjuk hanya bila potongan terakhir itu
                // sendiri terantre (issue #2170).
                if (replyMarkup != null && failed.last() == chunks.last() && perItem.lastOrNull() == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED) messageQueue.addMessage("Tap /help untuk menampilkan tombol menu.")
                if (tailAnyQueued) MessageScheduler.scheduleMessageSend(this)
            }
            // Potongan yang ditolak permanen tak akan pernah
            // terkirim (issue #952) dan sudah dicatat sebagai pesan
            // terbuang OLEH sendToTelegram di titik penolakannya —
            // mencatatnya lagi di sini menggandakan hitungan
            // pemberitahuan (issue #1240). Bila potongan lain
            // terkirim, hasil keseluruhan BUKAN dropped — menilai
            // DROPPED membuat pemanggil berkursor (SMS/panggilan)
            // tidak memajukan kursor dan mengirim ulang seluruh
            // pesan pada setiap putaran: duplikat tanpa akhir.
            return when {
                tailQueued || tailAnyQueued -> SendStatus.QUEUED
                sentAny -> SendStatus.SENT
                else -> SendStatus.DROPPED
            }
        }
        if (failed.isNotEmpty()) {
            if (antreBoleh) {
                // Vonis PER ITEM seperti cabang campuran
                // (issue #1731, menyusul #1260): vonis
                // Boolean all-or-nothing membaca eviksi
                // sebagian sebagai DROPPED total sehingga
                // pemanggil berkursor mengirim ulang
                // seluruh bagian dan menggandakan potongan
                // yang sebenarnya terantre.
                val perItem = try {
                    messageQueue.addMessagesPerItemDetailed(failed, queuePriority)
                } catch (_: Exception) {
                    List(failed.size) { com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.FAILED }
                }
                val anyQueued = perItem.any { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED }
                repeat(perItem.count { it == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.FAILED }) { noteUnqueueableMessage() }
                // Petunjuk hanya bila potongan terakhir itu
                // sendiri terantre (issue #2170).
                if (replyMarkup != null && failed.last() == chunks.last() && perItem.lastOrNull() == com.redeye.parentalmonitor.data.MessageQueue.AddItemResult.QUEUED) messageQueue.addMessage("Tap /help untuk menampilkan tombol menu.")
                if (anyQueued) MessageScheduler.scheduleMessageSend(this)
                return when {
                    anyQueued -> SendStatus.QUEUED
                    sentAny -> SendStatus.SENT
                    else -> SendStatus.DROPPED
                }
            }
            // Tanpa antre (issue #1746): potongan yang
            // sudah terkirim tetap terkirim. Menilai
            // DROPPED di sini membuat pemanggil jalur
            // override mengirim ulang SELURUH pesan dan
            // menggandakan potongan awal; cabang
            // campuran di atas menilai hasil parsial
            // yang sama sebagai SENT.
            return if (sentAny) SendStatus.SENT else SendStatus.DROPPED
        }
        return if (sentAny) SendStatus.SENT else SendStatus.DROPPED
    }

    private fun scheduleMsgDropFlush() {
        synchronized(msgDropLock) {
            if (msgDropJob?.isActive == true) return
            lateinit var job: Job
            job = serviceScope.launch {
                try {
                    delay(30_000L)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                try {
                    flushMsgDropNotice()
                } catch (_: Exception) {
                }
                try {
                    flushQueueDropNotice()
                } catch (_: Exception) {
                }
                synchronized(msgDropLock) {
                    if (msgDropJob === job) msgDropJob = null
                }
                if (msgDropCount.get() > 0 || queueDropCount.get() > 0) scheduleMsgDropFlush()
            }
            msgDropJob = job
        }
    }

    private fun noteDroppedMessage() {
        synchronized(msgDropLock) {
            val v = msgDropCount.incrementAndGet()
            try {
                preferencesManager.setPendingMsgDropsSync(v)
            } catch (_: Exception) {
            }
        }
        scheduleMsgDropFlush()
    }

    // Kehilangan karena antrean LOKAL menolak (issue
    // #1633): penghitung + pemberitahuan sendiri, sebab
    // label "ditolak Telegram (permanen)" untuk sebab
    // ini salah dan menyesatkan diagnosis pemilik.
    private fun noteUnqueueableMessage() {
        synchronized(msgDropLock) {
            val v = queueDropCount.incrementAndGet()
            try {
                preferencesManager.setPendingQueueDropsSync(v)
            } catch (_: Exception) {
            }
        }
        scheduleMsgDropFlush()
    }

    private fun flushMsgDropNotice() {
        val count = synchronized(msgDropLock) {
            val c = msgDropCount.getAndSet(0)
            if (c > 0) {
                val nolTersimpan = try {
                    preferencesManager.setPendingMsgDropsSync(0)
                } catch (_: Exception) {
                    false
                }
                if (!nolTersimpan) {
                    // Hasil commit DIPERIKSA (issue #1126): dulu
                    // Boolean-nya diabaikan — commit gagal sesudah
                    // pemberitahuan terantre membuat angka lama
                    // menabur ulang pada start berikutnya dan
                    // pemberitahuan terkirim duplikat. Ronde ini
                    // dibatalkan: penghitung memori dikembalikan
                    // agar konsisten dengan simpanan, flush
                    // berikutnya mencoba lagi.
                    msgDropCount.addAndGet(c)
                    0
                } else {
                    c
                }
            } else {
                c
            }
        }
        if (count <= 0) return
        try {
            val text = if (count == 1) "1 pesan dibuang karena ditolak Telegram (permanen) — kosong atau tak valid."
                else "$count pesan dibuang karena ditolak Telegram (permanen) — kosong atau tak valid."
            if (!messageQueue.addMessage(text, true)) throw IllegalStateException("addMessage gagal")
            MessageScheduler.scheduleMessageSend(this@MonitoringService)
        } catch (_: Exception) {
            synchronized(msgDropLock) {
                val v = msgDropCount.addAndGet(count)
                try {
                    preferencesManager.setPendingMsgDropsSync(v)
                } catch (_: Exception) {
                }
            }
        }
    }

    // Pasangan flushMsgDropNotice untuk kategori antrean
    // lokal (issue #1633), disiplin commit yang sama
    // seperti #1126.
    private fun flushQueueDropNotice() {
        val count = synchronized(msgDropLock) {
            val c = queueDropCount.getAndSet(0)
            if (c > 0) {
                val nolTersimpan = try {
                    preferencesManager.setPendingQueueDropsSync(0)
                } catch (_: Exception) {
                    false
                }
                if (!nolTersimpan) {
                    queueDropCount.addAndGet(c)
                    0
                } else {
                    c
                }
            } else {
                c
            }
        }
        if (count <= 0) return
        try {
            val text = if (count == 1) "1 potongan pesan dibuang karena gagal diantrekan lokal sesudah gagal kirim (antrean/penyimpanan menolak) — bukan ditolak Telegram."
                else "$count potongan pesan dibuang karena gagal diantrekan lokal sesudah gagal kirim (antrean/penyimpanan menolak) — bukan ditolak Telegram."
            if (!messageQueue.addMessage(text, true)) throw IllegalStateException("addMessage gagal")
            MessageScheduler.scheduleMessageSend(this@MonitoringService)
        } catch (_: Exception) {
            synchronized(msgDropLock) {
                val v = queueDropCount.addAndGet(count)
                try {
                    preferencesManager.setPendingQueueDropsSync(v)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun replyLater(message: String) {
        serviceScope.launch {
            try {
                sendToTelegram(message)
            } catch (_: Exception) {
            }
        }
    }

    private fun classifySend(response: retrofit2.Response<com.redeye.parentalmonitor.network.TelegramResponse>, chatId: String): TelegramSendPolicy.Outcome {
        val code = response.code()
        val body = if (code == 429 || code == 400) {
            try { response.errorBody()?.string() } catch (_: Exception) { null }
        } else {
            // Body yang tak dibaca tetap WAJIB ditutup
            // (issue #1337, meniru jalur poll #950): errorBody
            // yang tak dikonsumsi menahan koneksi OkHttp di
            // luar pool, jadi badai error membayar handshake
            // baru di setiap kirim.
            try { response.errorBody()?.close() } catch (_: Exception) { }
            null
        }
        val migrated = if (code == 400) adoptMigratedChat(body, chatId) else false
        return TelegramSendPolicy.classify(response.isSuccessful, response.body()?.ok == true, code, body, migrated, response.body()?.result)
    }

    private suspend fun sendToTelegram(
        message: String,
        replyMarkup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup? = null,
        queueOnFail: Boolean = true,
        onPermanent: (() -> Unit)? = null
    ): Boolean = sendToTelegramStatus(message, replyMarkup, queueOnFail, onPermanent) == SendStatus.SENT

    // Kontrak status kirim (issue #806): nilai Boolean lama menyamakan
    // "terbuang" dengan "gagal tetapi sudah terantre", sehingga situs
    // cap jeda yang menunggu true mengirim ulang alert yang sama
    // selama gangguan. DROPPED hanya bila pesan sungguh hilang
    // (pra-login, ditolak permanen, atau antrean menolak); situs cap
    // memakai varian ini dan mencap pada status != DROPPED.
    private suspend fun sendToTelegramStatus(
        message: String,
        replyMarkup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup? = null,
        queueOnFail: Boolean = true,
        onPermanent: (() -> Unit)? = null
    ): SendStatus {
        try {
            if (awaitingOwnerLogin()) return SendStatus.DROPPED
            val overrideChat = replyOverrideChatId
            if (overrideChat.isNotEmpty()) {
                // Gerbang global tetap dihormati di jalur
                // override (issue #1553): blokir-auth dan
                // jeda rate-limit tak boleh dilewati — kirim
                // saat terblokir pasti gagal dan membakar
                // upaya; isi sensitif tak diantrekan, jadi
                // vonisnya DROPPED secara sengaja.
                if (NetworkUtils.isAuthBlocked(preferencesManager)) return SendStatus.DROPPED
                if (NetworkUtils.rateLimitedRemainMs() > 0L) return SendStatus.DROPPED
                // Jalur pengganti (issue #1541): kirim
                // langsung HTML ke chat asal; kegagalan =
                // DROPPED, jangan antre ke chat
                // terkonfigurasi (isi sensitif bisa bocor
                // ke grup saat antrean terkuras).
                if (message.length > 4000) return sendFitted(message, replyMarkup, false)
                val (tokenOverride, _) = sendCreds()
                if (tokenOverride.isEmpty()) return SendStatus.DROPPED
                val respOverride = try {
                    TelegramClient.api.sendMessage(
                        "https://api.telegram.org/bot$tokenOverride/sendMessage",
                        TelegramMessage(chatId = overrideChat, text = message, parseMode = "HTML", replyMarkup = replyMarkup)
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return SendStatus.DROPPED
                }
                val outcomeOverride = classifySend(respOverride, overrideChat)
                if (outcomeOverride.kind == TelegramSendPolicy.Kind.RATE_LIMITED) {
                    try { NetworkUtils.noteRateLimited(outcomeOverride.retryAfterSecs) } catch (_: Exception) { }
                }
                return if (outcomeOverride.kind == TelegramSendPolicy.Kind.SENT) {
                    try { noteSendOk() } catch (_: Exception) { }
                    SendStatus.SENT
                } else {
                    SendStatus.DROPPED
                }
            }
            if (NetworkUtils.isAuthBlocked(preferencesManager)) {
                return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            val rateRemain = NetworkUtils.rateLimitedRemainMs()
            if (rateRemain > 0L) {
                return if (queueForRetryLater(message, queueOnFail, rateRemain)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            if (message.length > 4000) {
                android.util.Log.e("MonitoringService", "Message too long: ${message.length} chars, splitting")
                return sendFitted(message, replyMarkup, queueOnFail)
            }

            val (botToken, chatId) = sendCreds()

            if (botToken.isEmpty() || chatId.isEmpty()) {
                android.util.Log.w("MonitoringService", "Bot credentials unavailable, queuing message for later")
                return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }

            val hasNetwork = hasNetwork()
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.d("MonitoringService", "Network available: $hasNetwork")

            if (!hasNetwork) {
                android.util.Log.w("MonitoringService", "No network, adding to queue")
                return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }

            val telegramMessage = TelegramMessage(
                chatId = chatId,
                text = message,
                parseMode = "HTML",
                replyMarkup = replyMarkup ?: quickMenuBar()
            )

            val url = "https://api.telegram.org/bot${botToken}/sendMessage"
            val response = TelegramClient.api.sendMessage(url, telegramMessage)

            val outcome = classifySend(response, chatId)
            when (outcome.kind) {
                TelegramSendPolicy.Kind.SENT -> {
                    if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "Message sent")
                    preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, "", 0L)
                    noteSendOk()
                    return SendStatus.SENT
                }
                TelegramSendPolicy.Kind.RATE_LIMITED -> {
                    NetworkUtils.noteRateLimited(outcome.retryAfterSecs)
                    android.util.Log.w("MonitoringService", "Rate limited, will retry via queue after ${outcome.retryAfterSecs}s")
                    return if (queueForRetryLater(message, queueOnFail, outcome.retryAfterSecs * 1000L)) SendStatus.QUEUED else SendStatus.DROPPED
                }
                TelegramSendPolicy.Kind.AUTH_FAILED -> {
                    android.util.Log.e("MonitoringService", "Send rejected (${outcome.code}), queuing")
                    preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, outcome.code.toString(), System.currentTimeMillis())
                    return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
                }
                else -> {
                    if (outcome.code == 400) {
                        return sendStatus400(outcome, message, botToken, chatId, queueOnFail, onPermanent, replyMarkup)
                    }
                    android.util.Log.e("MonitoringService", "✗ Failed to send: ${outcome.code}")
                    return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "✗ Exception sending message: ${redactToken(e.message)}")
            return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
        }
    }

    private suspend fun sendStatus400(
        outcome: TelegramSendPolicy.Outcome,
        message: String,
        botToken: String,
        chatId: String,
        queueOnFail: Boolean,
        onPermanent: (() -> Unit)? = null,
        replyMarkup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup? = null
    ): SendStatus {
        if (outcome.kind == TelegramSendPolicy.Kind.MIGRATED) {
            return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
        }
        if (outcome.kind == TelegramSendPolicy.Kind.CHAT_MISSING) {
            preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, outcome.code.toString(), System.currentTimeMillis())
            try {
                postAuthFailureReminder(400)
            } catch (_: Exception) {
            }
            return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
        }
        if (outcome.kind == TelegramSendPolicy.Kind.RIGHTS_LIMITED) {
            android.util.Log.w("MonitoringService", "Insufficient rights (400), queuing without auth block")
            return if (queueForRetry(message, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
        }
        val plain = Html.unescape(message)
        if (plain != message || outcome.kind == TelegramSendPolicy.Kind.PARSE_ENTITIES) {
            try {
                return sendPlainFallback(botToken, chatId, plain, queueOnFail, onPermanent, replyMarkup)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Pembatalan korutin wajib diteruskan (issue
                // #2162, doktrin #1013): menelannya di sini
                // mengubah batal menjadi antrean + status
                // QUEUED, dan pekerjaan berlanjut sesudah
                // titik batal.
                throw e
            } catch (_: Exception) {
                return if (queueForRetry(plain, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }
        } else {
            android.util.Log.w("MonitoringService", "Message permanently rejected (400), not queued")
            try {
                noteDroppedMessage()
            } catch (_: Exception) {
            }
            try { onPermanent?.invoke() } catch (_: Exception) { }
            return SendStatus.DROPPED
        }
    }

    private suspend fun sendPlainFallback(
        botToken: String,
        chatId: String,
        plain: String,
        queueOnFail: Boolean,
        onPermanent: (() -> Unit)? = null,
        replyMarkup: com.redeye.parentalmonitor.network.InlineKeyboardMarkup? = null
    ): SendStatus {
        val fallbackUrl = "https://api.telegram.org/bot${botToken}/sendMessage"
        // Markup ikut dibawa (issue #1241): fallback polos yang
        // berhasil tanpa markup membuat layar menu tiba tanpa
        // tombol sama sekali. Semantiknya sama persis jalur utama
        // (markup pemanggil, atau bilah menu bawaan bila null;
        // sentinel NO_MARKUP potongan non-akhir tetap kosong).
        val fallbackResp = TelegramClient.api.sendMessage(fallbackUrl, TelegramMessage(chatId = chatId, text = plain, parseMode = null, replyMarkup = replyMarkup ?: quickMenuBar()))
        val outcome = classifySend(fallbackResp, chatId)
        return when (outcome.kind) {
            TelegramSendPolicy.Kind.SENT -> {
                preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, "", 0L)
                noteSendOk()
                SendStatus.SENT
            }
            TelegramSendPolicy.Kind.RATE_LIMITED -> {
                NetworkUtils.noteRateLimited(outcome.retryAfterSecs)
                if (queueForRetryLater(plain, queueOnFail, outcome.retryAfterSecs * 1000L)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            TelegramSendPolicy.Kind.AUTH_FAILED -> {
                preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, outcome.code.toString(), System.currentTimeMillis())
                if (queueForRetry(plain, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            TelegramSendPolicy.Kind.TRANSIENT, TelegramSendPolicy.Kind.MIGRATED, TelegramSendPolicy.Kind.RIGHTS_LIMITED -> {
                if (queueForRetry(plain, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            TelegramSendPolicy.Kind.CHAT_MISSING -> {
                preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, outcome.code.toString(), System.currentTimeMillis())
                if (queueForRetry(plain, queueOnFail)) SendStatus.QUEUED else SendStatus.DROPPED
            }
            TelegramSendPolicy.Kind.PARSE_ENTITIES, TelegramSendPolicy.Kind.REJECTED -> {
                // Keduanya hanya lahir dari 400 persis (aturan
                // #966 ditegakkan di TelegramSendPolicy, issue
                // #1336): kode tak terdaftar datang sebagai
                // TRANSIENT dan terantre di cabang atas, jadi
                // di sini selalu penolakan permanen.
                android.util.Log.w("MonitoringService", "Message permanently rejected (${outcome.code}), not queued")
                try {
                    noteDroppedMessage()
                } catch (_: Exception) {
                }
                try { onPermanent?.invoke() } catch (_: Exception) { }
                SendStatus.DROPPED
            }
        }
    }

    @Volatile
    private var lastRetryAuditElapsed = 0L

    // Audit kegagalan antre dengan peredam (issue #813): log audit
    // hanya menampung 50 baris FIFO, jadi entri identik beruntun saat
    // antrean penuh berkepanjangan akan mendorong keluar jejak
    // penting (restore, kode salah). Cukup satu entri per 5 menit —
    // keberadaan masalahnya tercatat, banjirnya tidak.
    private fun auditRetryGagal() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastRetryAuditElapsed > 0L && now - lastRetryAuditElapsed < 5 * 60_000L) return
        lastRetryAuditElapsed = now
        audit("retry gagal antre", "queue")
    }

    private fun queueForRetry(text: String, queueOnFail: Boolean): Boolean {
        // Pengalih chat privat aktif = jangan antre
        // (issue #2361): antrean terkirim ke chat
        // terkonfigurasi, bukan chat privat asal.
        if (!queueOnFail || replyOverrideChatId.isNotEmpty()) return false
        // Hasil antre kini diperiksa (issue #792): kedua helper ini
        // muara hampir semua kegagalan kirim, jadi kegagalan antre
        // (eviksi/persist) tak boleh bisu — catat ke log audit agar
        // kehilangan pesan punya jejak yang bisa dilihat owner. Nilai
        // kembali dipakai kontrak status kirim (issue #806): true
        // berarti pesan sungguh terantre.
        val queued = messageQueue.addMessage(text)
        if (!queued) auditRetryGagal()
        MessageScheduler.scheduleMessageSend(this)
        return queued
    }

    private fun queueForRetryLater(text: String, queueOnFail: Boolean, delayMs: Long): Boolean {
        if (!queueOnFail || replyOverrideChatId.isNotEmpty()) return false
        val queued = messageQueue.addMessage(text)
        if (!queued) auditRetryGagal()
        MessageScheduler.scheduleMessageSendNext(this, delayMs)
        return queued
    }

    private fun syncIntervalMillis(): Long {
        if (cachedSyncInterval <= 0) {
            cachedSyncInterval = try {
                preferencesManager.syncInterval
            } catch (_: Exception) {
                com.redeye.parentalmonitor.BuildConfig.SYNC_INTERVAL
            }
        }
        return cachedSyncInterval.coerceIn(1, 1440) * 60_000L
    }

    private fun effectiveSyncMillis(): Long {
        val base = syncIntervalMillis()
        val factor = (idleDataCycles.coerceAtLeast(0) + 1).coerceAtMost(4).toLong()
        val stretched = try { base * factor } catch (_: Exception) { base }
        return stretched.coerceIn(1L, maxOf(base, 30 * 60_000L))
    }

    private fun isScreenOn(): Boolean {
        return try {
            powerManagerSvc?.isInteractive ?: true
        } catch (_: Exception) {
            true
        }
    }

    private fun isNightTime(): Boolean {
        return try {
            val now = System.currentTimeMillis()
            val off = java.util.TimeZone.getDefault().getOffset(now)
            val h = DigestSchedule.localHour(now, off.toLong())
            h >= 23 || h < 5
        } catch (_: Exception) {
            false
        }
    }

    private fun isNightPaused(): Boolean {
        return try {
            preferencesManager.nightMode && isNightTime()
        } catch (_: Exception) {
            false
        }
    }

    private fun batteryLevel(): Int {
        return try {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    // Status panas perangkat (issue #1499): dulu tak
    // pernah dibaca di mana pun — kegagalan kamera/rekam
    // akibat proteksi panas tampil generik. Kini /battery
    // menyebutkannya (API 29+, kini versi minimum).
    private fun thermalStatusText(): String {
        return try {
            val pm = getSystemService(android.os.PowerManager::class.java) ?: return ""
            when (pm.currentThermalStatus) {
                0 -> "normal"
                1 -> "ringan"
                2 -> "sedang"
                3 -> "berat"
                4 -> "kritis"
                5 -> "darurat"
                6 -> "hampir mati otomatis"
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun isCharging(): Boolean {
        return try {
            batteryManager?.isCharging == true
        } catch (_: Exception) {
            false
        }
    }

    // Doze sistem (tidur dalam): PollTiming meregangkan
    // jeda poll saat ini benar, karena jaringan memang
    // dibatasi sistem dan percobaan rapat hanya membayar
    // kegagalan. Gagal baca = anggap tidak Doze (jadwal
    // biasa tetap jalan).
    private fun dozeAktif(): Boolean {
        return try {
            getSystemService(android.os.PowerManager::class.java)?.isDeviceIdleMode == true
        } catch (_: Exception) {
            false
        }
    }

    private fun lowPowerActive(): Boolean {
        val level = batteryLevel()
        if (level in 0..LOW_BATTERY_LEVEL && !isCharging()) return true
        // Battery Saver SISTEM ikut dihormati (issue
        // #1500): dulu isPowerSaveMode tak pernah dibaca —
        // pemilik menyalakan penghemat baterai Android dan
        // jeda aplikasi tak berubah. Kini perlambatan yang
        // sama berlaku (kecuali sedang mengisi daya).
        return try {
            !isCharging() && getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true
        } catch (_: Exception) {
            false
        }
    }

    // Gerbang baterai operasi berat (issue #1491): di
    // bawah 10% tanpa pengisian, perangkat bisa mati di
    // tengah rekam — berkas hilang & perlindungan berhenti
    // total. Operasi berat perintah (rekam suara/video/
    // foto) ditolak dengan kabar jelas; pemilik bisa
    // mengulang sesudah mengisi daya. Level tak terbaca
    // (-1) TIDAK menolak (sikap aman keluarga ini).
    private fun bateraiMenolakOperasiBerat(): Boolean {
        val level = batteryLevel()
        return level in 0..9 && !isCharging()
    }

    private suspend fun tolakBateraiKritis(namaOperasi: String): Boolean {
        if (!bateraiMenolakOperasiBerat()) return false
        sendToTelegram("🔋 Baterai kritis (" + batteryLevel() + "%) — " + namaOperasi + " ditunda agar perangkat tidak mati di tengah jalan. Isi daya dulu, lalu ulangi perintahnya.")
        return true
    }

    private fun lowPowerSlowedMask(): Int {
        var mask = 0
        if (com.redeye.parentalmonitor.utils.PowerSave.cameraSlowed(cachedCameraInterval)) mask = mask or 1
        if (com.redeye.parentalmonitor.utils.PowerSave.patrolSlowed(cachedPatrolInterval)) mask = mask or 2
        return mask
    }

    private fun usageRows(hours: Int): List<Pair<String, Long>>? {
        val end = System.currentTimeMillis()
        val start = end - hours.coerceIn(1, 24) * 60 * 60_000L
        return usageRowsBetween(start, end)
    }

    private fun usagePkgRowsBetween(start: Long, end: Long): List<Triple<String, String, Long>>? {
        if (!com.redeye.parentalmonitor.utils.UsageAccess.granted(this)) return null
        return try {
            val manager = usageStatsManager ?: return null
            val stats = manager.queryAndAggregateUsageStats(start, end) ?: return null
            val pm = packageManager
            val rows = mutableListOf<Triple<String, String, Long>>()
            for ((pkg, stat) in stats) {
                if (pkg == packageName) continue
                val ms = stat.totalTimeInForeground
                if (ms <= 0L) continue
                val cached = appLabelCache[pkg]
                val launchable: Boolean
                val label: String
                if (cached != null) {
                    launchable = cached.first
                    label = cached.second
                } else {
                    launchable = try { pm.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }
                    var labelResolved = true
                    label = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().ifEmpty { pkg } } catch (_: Exception) { labelResolved = false; pkg }
                    if (labelResolved) {
                        if (appLabelCache.size > 300) appLabelCache.clear()
                        appLabelCache[pkg] = launchable to label
                    }
                }
                if (!launchable) continue
                rows.add(Triple(pkg, label, ms))
            }
            rows.sortByDescending { it.third }
            rows
        } catch (_: Exception) {
            null
        }
    }

    private fun usageRowsBetween(start: Long, end: Long): List<Pair<String, Long>>? {
        return usagePkgRowsBetween(start, end)?.map { it.second to it.third }
    }

    private fun screenTimeFull(hours: Int): String {
        if (!com.redeye.parentalmonitor.utils.UsageAccess.granted(this)) {
            val a11y = a11yUsageRows()
            if (a11y.isNotEmpty()) return a11yScreenTime(hours, a11y)
            return "📱 Izin \"Usage access\" belum aktif dan belum ada data aksesibilitas. Buka Setup → tombol \"Screen time access\", aktifkan untuk aplikasi ini, lalu coba lagi."
        }
        val rows = usageRows(hours)
            ?: return "📱 Data pemakaian layar tak bisa dibaca sekarang. Coba lagi sebentar; bila tetap gagal, matikan lalu hidupkan lagi izin \"Usage access\" aplikasi ini."
        if (rows.isEmpty()) return "📱 Belum ada data pemakaian layar $hours jam terakhir."
        val total = rows.sumOf { it.second }
        return buildString {
            appendLine("📱 <b>Ringkasan layar</b> ($hours jam terakhir)")
            appendLine("Total: " + ReportFormat.durationText(total))
            for (row in rows.take(6)) appendLine("• " + Html.escape(row.first) + " — " + ReportFormat.durationText(row.second))
            if (rows.size > 6) {
                val shown = rows.take(6).sumOf { it.second }
                appendLine("dan " + (rows.size - 6) + " aplikasi lain: " + ReportFormat.durationText(total - shown))
            }
            val a11y = a11yUsageRows()
            if (a11y.isNotEmpty()) {
                val night = lastNightMillis(a11y)
                if (night > 0L) {
                    appendLine("Malam ini (aksesibilitas, 22.00–06.00): " + ReportFormat.durationText(night))
                    appendLine("Catatan: baris malam (aksesibilitas) adalah jendela 22.00–06.00 terakhir, bukan $hours jam terakhir.")
                }
            }
            val now = A11yMonitor.currentAppLabel()
            if (now.isNotEmpty()) appendLine("Sekarang: " + Html.escape(now))
        }.trimEnd()
    }

    // Total jendela malam 22.00-06.00 TERAKHIR (issue
    // #1607): paruh awal hari ini (nightMillis dikurangi
    // bagian 22.00-24.00 hari ini) + paruh akhir kemarin.
    // Menjumlah nightMillis hari ini saja membuang paruh
    // 22.00-24.00 kemarin yang tersimpan di peta harinya.
    private fun lastNightMillis(todayRows: List<A11yMonitor.AppUsage>): Long {
        // Jendela berjalan (issue #1628): pada 22.00-24.00
        // "malam ini" adalah malam yang BARU dimulai —
        // paruhnya adalah nightLateMillis HARI INI yang
        // terakumulasi sampai sekarang. Rumus jendela
        // tuntas di bawah memakainya kemarin, sehingga
        // pemakaian sejak 22.00 tak terlihat sama sekali
        // sampai lewat tengah malam.
        val jam = try {
            java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        } catch (_: Exception) {
            // Cadangan aritmetika epoch+offset (issue
            // #1663): kegagalan baca Calendar tak boleh
            // diam-diam memakai rumus jendela tuntas di
            // tengah jendela berjalan 22.00-24.00 — jam
            // lokal diturunkan dari cap waktu + offset
            // zona, pola yang sama dengan menit buka
            // kunci pertama di digest.
            try {
                val nowMs = System.currentTimeMillis()
                val off = java.util.TimeZone.getDefault().getOffset(nowMs)
                (((nowMs + off) / 3_600_000L) % 24L).toInt()
            } catch (_: Exception) {
                -1
            }
        }
        if (jam >= 22) return todayRows.sumOf { it.nightLateMillis }
        val awalHariIni = todayRows.sumOf { it.nightMillis - it.nightLateMillis }
        val akhirKemarin = try { A11yMonitor.yesterdayUsage(this).sumOf { it.nightLateMillis } } catch (_: Exception) { 0L }
        return awalHariIni + akhirKemarin
    }

    private fun a11yScreenTime(hours: Int, rows: List<A11yMonitor.AppUsage>): String {
        val total = rows.sumOf { it.millis }
        val night = lastNightMillis(rows)
        return buildString {
            appendLine("📱 <b>Ringkasan layar</b> (aksesibilitas, hari ini)")
            appendLine("Total: " + ReportFormat.durationText(total))
            for (row in rows.take(6)) {
                appendLine("• " + Html.escape(row.label) + " — " + ReportFormat.durationText(row.millis) +
                    if (row.nightMillis > 0L) " · malam " + ReportFormat.durationText(row.nightMillis) else "")
            }
            if (rows.size > 6) {
                val shown = rows.take(6).sumOf { it.millis }
                appendLine("dan " + (rows.size - 6) + " aplikasi lain: " + ReportFormat.durationText(total - shown))
            }
            if (night > 0L) appendLine("Pemakaian malam (22.00–06.00): " + ReportFormat.durationText(night))
            val now = A11yMonitor.currentAppLabel()
            if (now.isNotEmpty()) appendLine("Sekarang: " + Html.escape(now))
            if (hours < 24) appendLine("Catatan: data aksesibilitas dihitung sejak 00:00 (baris malam = jendela 22.00–06.00 terakhir), bukan $hours jam terakhir.")
        }.trimEnd()
    }

    private fun a11yUsageRows(): List<A11yMonitor.AppUsage> {
        return try { A11yMonitor.todayUsage(this) } catch (_: Exception) { emptyList() }
    }

    @Suppress("DEPRECATION")
    private fun lastCachedLocation(): android.location.Location? {
        if (!hasLocationPermission()) return null
        return try {
            val manager = locationManagerSvc ?: return null
            var best: android.location.Location? = null
            for (provider in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)) {
                val loc = try { manager.getLastKnownLocation(provider) } catch (_: Exception) { null } ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            val fix = best ?: return null
            val fixAge = System.currentTimeMillis() - fix.time
            if (fixAge < 0L || fixAge > 30 * 60_000L) return null
            fix
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun checkVehicle() {
        if (!cachedVehicleEnabled || cachedMonitoringPaused) return
        val fix = lastCachedLocation() ?: return
        val now = System.currentTimeMillis()
        val fixAge = now - fix.time
        if (fixAge < 0L || fixAge > 10 * 60_000L) {
            vehicleFastSamples = 0
            return
        }
        val prev = vehiclePrevFix
        // Akurasi 0 = tak diketahui, bukan sempurna (issue #921,
        // konvensi GeofenceLogic): fix seperti itu tak boleh
        // lolos gerbang mana pun.
        // NaN lolos kedua perbandingan (issue #2377):
        // perbandingan apa pun dengan NaN false, jadi
        // akurasi/kecepatan NaN wajib ditolak eksplisit.
        if (!fix.accuracy.isFinite() || fix.accuracy <= 0f || fix.accuracy > 80f) {
            vehicleFastSamples = 0
            return
        }
        vehiclePrevFix = Triple(fix.latitude, fix.longitude, fix.time)
        var speed = if (fix.hasSpeed()) fix.speed else -1f
        if (speed < 0f && prev != null) {
            val dt = fix.time - prev.third
            if (dt in 30_000L..30 * 60_000L) {
                val dist = ReportFormat.distanceMeters(prev.first, prev.second, fix.latitude, fix.longitude)
                if (dist >= 20f) {
                    speed = dist / (dt / 1000f)
                }
            }
        }
        if (!speed.isFinite() || speed < VEHICLE_MIN_SPEED_MPS || speed > VEHICLE_MAX_SPEED_MPS) {
            vehicleFastSamples = 0
            return
        }
        // Sampel wajib berasal dari fix yang lebih baru
        // dari sampel terakhir yang terhitung (issue
        // #1220): last-known mengembalikan fix yang sama
        // berulang kali sampai ada fix segar, jadi tanpa
        // syarat ini satu fix bergerak terhitung dua kali
        // sebagai "dua sampel independen" #921 hanya karena
        // checkVehicle dipanggil dua kali berjarak menit.
        if (fix.time <= vehicleLastSampleFixTime) return
        vehicleLastSampleFixTime = fix.time
        vehicleFastSamples += 1
        // Dua sampel cepat berurutan untuk SEMUA jalur (issue
        // #921): dulu speed perangkat keras dari SATU fix glitch
        // langsung memicu alert, sementara jalur hitungan
        // menuntut 2 sampel.
        if (vehicleFastSamples < 2) return
        vehicleFastSamples = 0
        val last = try { preferencesManager.lastVehicleAlertAt } catch (_: Exception) { 0L }
        // Cap masa depan dijangkar ulang (issue #1023, pola
        // #938/#959 di situs saudara): tanpa ini syarat
        // now > last membuat cooldown dianggap sudah lewat
        // sesudah jam dikoreksi kembali.
        if (last > now) {
            try { preferencesManager.lastVehicleAlertAt = now } catch (_: Exception) { }
            return
        }
        if (last > 0L && now - last < VEHICLE_COOLDOWN_MS) return
        val kmh = (speed * 3.6f).toInt()
        val level = batteryLevel()
        val battery = if (level in 0..100) "\nBaterai: $level%" else ""
        // Cap jeda sesudah kirim berhasil (issue #798, pola #737);
        // status #806: terantre juga mencap agar tak dobel.
        if (sendToTelegramStatus("🚗 <b>Sepertinya sedang berkendara</b>\nKecepatan ±$kmh km/jam\n📍 https://maps.google.com/?q=${fix.latitude},${fix.longitude}\n${ReportFormat.accuracyText(fix.accuracy)}$battery") != SendStatus.DROPPED) {
            try { preferencesManager.lastVehicleAlertAt = now } catch (_: Exception) { }
        }
        // Jemput hanya dari fix segar (issue #1536, aturan
        // #794): fix jalur kendaraan adalah last-known cache
        // yang diterima sampai 10 menit — tanpa syarat ini
        // jemput sekali-tembak bisa terpicu posisi basi dan
        // radiusnya hangus untuk kedatangan sungguhan. Ambang
        // 5 menit menyamai batas segar fetchLocation.
        try { checkGeofence(fix.latitude, fix.longitude, fix.accuracy, izinkanJemput = fixAge <= 5 * 60_000L, fixAtMs = fix.time) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
    }

    private fun isMeteredNetwork(): Boolean {
        return try {
            // Keadaan tak terbaca dianggap TERUKUR (issue
            // #2172): jawaban "tak terukur" pada kegagalan
            // baca membuat Hemat Kuota gagal-buka — media
            // langsung terunggah lewat seluler tepat pada
            // momen serah-terima jaringan ketika kapabilitas
            // sesaat null. Menahan media sampai keadaan
            // terbaca searah tujuan fitur hemat kuota.
            val cm = connectivityManager ?: return true
            val active = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(active) ?: return true
            if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return false
            // VPN selalu-aktif (issue #1565): jaringan
            // aktif adalah VPN yang kapabilitas tak-
            // terukurnya lazim tidak terbawa, sehingga
            // media tertahan tanpa batas walau di Wi-Fi
            // rumah. Transport fisik Wi-Fi/ethernet di
            // balik VPN menandakan jalur sungguhan tak
            // terukur — VPN di atas seluler tetap
            // terukur karena transportnya seluler.
            // Gerbang VPN WAJIB (issue #1599): tanpa VPN,
            // Wi-Fi yang ditandai terukur oleh pengguna
            // (hotspot ponsel) harus tetap terukur sesuai
            // kapabilitas di atas — override transport
            // polos membuat hemat kuota berhenti menahan
            // media di Wi-Fi terukur mana pun.
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) return false
            true
        } catch (_: Exception) {
            true
        }
    }

    private fun markMediaActive(file: File?) {
        if (file != null) activeMediaFiles.add(file)
    }

    private fun clearMediaActive(file: File?) {
        if (file != null) activeMediaFiles.remove(file)
    }

    private fun isMediaActive(file: File?): Boolean {
        if (file == null) return false
        return activeMediaFiles.contains(file)
    }

    private fun pendingMediaCount(): Int {
        return try {
            antreMedia().listFiles { file ->
                file.isFile && file.length() > 0L && (
                    (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && file.name.endsWith(".jpg") ||
                        file.name.startsWith("video_") && file.name.endsWith(".mp4") ||
                        file.name.startsWith("audio_") && file.name.endsWith(".m4a")
                    )
            }?.count { !isMediaActive(it) } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private suspend fun dataSaverDeferMedia(): Boolean {
        if (!cachedDataSaver) return false
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        // Sentinel 0 = belum pernah cek (issue #1002): tanpa
        // penjaga ini, 15 detik pertama sejak boot terbaca
        // "baru saja dicek" dan hasil bawaan (tak menunda)
        // dipakai tanpa pemeriksaan sungguhan.
        if (dataSaverCheckedAtElapsed != 0L && nowElapsed - dataSaverCheckedAtElapsed < DATA_SAVER_CHECK_WINDOW_MS) return dataSaverDeferResult
        val deferred = dataSaverHoldNow(0)
        dataSaverCheckedAtElapsed = nowElapsed
        dataSaverDeferResult = deferred
        return deferred
    }

    private suspend fun dataSaverHoldNow(extraPending: Int): Boolean {
        if (!cachedDataSaver) return false
        try {
            if (!isMeteredNetwork()) return false
        } catch (_: Exception) {
            return false
        }
        val pending = pendingMediaCount() + extraPending
        if (pending <= 0) return false
        try {
            val now = System.currentTimeMillis()
            // Penilaian + pencapan diklaim atomik lebih
            // dulu (issue #2030): dulu baca-lalu-tulis
            // polos berpacu — dua penilai sejajar (kirim
            // foto vs putaran flush) sama-sama lolos
            // penjaga 6 jam dan notis terkirim ganda.
            var capSebelum = 0L
            val kirimNotis = synchronized(dataSaverNoticeLock) {
                val last = preferencesManager.dataSaverNoticeAt
                capSebelum = last
                when {
                    last > now -> {
                        preferencesManager.dataSaverNoticeAt = now
                        false
                    }
                    last <= 0L || now - last >= 6 * 60 * 60_000L -> {
                        // Klaim: cap ditulis SEKARANG agar
                        // penilai lain menunggu jeda.
                        preferencesManager.dataSaverNoticeAt = now
                        true
                    }
                    else -> false
                }
            }
            if (kirimNotis) {
                // Cap jeda sesudah kirim berhasil (issue #798, pola #737);
                // status #806: terantre juga mencap agar tak dobel.
                if (sendToTelegramStatus("📶 <b>Hemat kuota</b>: $pending foto/video/rekaman ditahan dulu, dikirim otomatis begitu tersambung jaringan tak-terukur (mis. Wi-Fi).") == SendStatus.DROPPED) {
                    // Terbuang: lepaskan klaim (pulihkan
                    // cap lama) agar notis dicoba lagi
                    // nanti — hanya bila cap masih milik
                    // klaim ini.
                    synchronized(dataSaverNoticeLock) {
                        if (preferencesManager.dataSaverNoticeAt == now) {
                            preferencesManager.dataSaverNoticeAt = capSebelum
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return true
    }

    private suspend fun syncLowPowerNotice(lowPower: Boolean) {
        try {
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
            if (lowPower || !lowPowerNotified) return
            val noticeAt = try { preferencesManager.batteryAlertAt } catch (_: Exception) { 0L }
            val now = System.currentTimeMillis()
            if (noticeAt > 0L && now > noticeAt) {
                // Reset penanda HANYA sesudah kabar pulih terkirim/
                // terantre (issue #810): sebelumnya penanda dibersihkan
                // sebelum kirim, jadi kabar pulih yang terbuang hilang
                // permanen dan pemilik hanya menerima kabar daruratnya.
                if (sendToTelegramStatus("🔋 Baterai kembali normal — foto otomatis & patroli berjalan seperti biasa.") != SendStatus.DROPPED) {
                    lowPowerNotified = false
                    try { preferencesManager.batteryAlertAt = 0L } catch (_: Exception) { }
                }
            } else {
                lowPowerNotified = false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Pembatalan tak boleh ditelan (issue #2169,
            // aturan #1013): pemanggil wajib menerima sinyal
            // batal dari titik ini juga.
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun checkBatteryAlert() {
        if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
        if (awaitingOwnerLogin()) return
        val level = batteryLevel()
        if (level < 0) return
        if (isCharging()) return
        // Tingkat kritis lebih dulu (jejak terakhir,
        // keputusan pemilik 2026-11-12): pada <=5% yang
        // dikirim peringatan berlokasi dengan cap jeda
        // sendiri, bukan teks biasa di bawah.
        if (level <= CRITICAL_BATTERY_LEVEL) {
            kirimPeringatanBateraiKritis(level)
            return
        }
        if (level > LOW_BATTERY_LEVEL) return
        val now = System.currentTimeMillis()
        val last = try { preferencesManager.batteryAlertAt } catch (_: Exception) { 0L }
        if (last > now) {
            try { preferencesManager.batteryAlertAt = now } catch (_: Exception) { }
            return
        }
        if (last <= now && now - last < 24 * 60 * 60_000L) return
        val throttled = lowPowerActive()
        val slowedNote = if (throttled) when (lowPowerSlowedMask()) {
            3 -> " Foto otomatis & patroli diperlambat sampai di-charge."
            1 -> " Foto otomatis diperlambat sampai di-charge."
            2 -> " Patroli diperlambat sampai di-charge."
            else -> ""
        } else ""
        // Cap jeda 24 jam ditulis SESUDAH kirim berhasil (issue #796):
        // sebelumnya alert yang terbuang (mis. pra-login) tetap
        // menahan alert berikutnya seharian penuh.
        val terkirim = sendToTelegramStatus("🔋 Baterai perangkat tinggal $level%." +
            slowedNote +
            " Colok charger agar monitoring tak putus.") != SendStatus.DROPPED
        if (terkirim) {
            try { preferencesManager.batteryAlertAt = now } catch (_: Exception) { }
            if (throttled) lowPowerNotified = true
        }
    }

    // Peringatan baterai kritis + lokasi terakhir
    // (keputusan pemilik 2026-11-12): lokasi diambil
    // dari cache terakhir yang tersimpan — GPS sengaja
    // TIDAK dinyalakan pada baterai sekarat. Jeda 6 jam
    // dengan pola jam-mundur yang sama dengan tingkat
    // biasa; cap ditulis hanya sesudah kirim berhasil.
    private suspend fun kirimPeringatanBateraiKritis(level: Int) {
        val now = System.currentTimeMillis()
        val last = try { preferencesManager.batteryCriticalAlertAt } catch (_: Exception) { 0L }
        if (last > now) {
            try { preferencesManager.batteryCriticalAlertAt = now } catch (_: Exception) { }
            return
        }
        if (last in 1..now && now - last < 6 * 60 * 60_000L) return
        val pasangan = lastSentLatLon()
        val lokasiBaris = if (pasangan != null) {
            val umurMs = try { now - preferencesManager.lastLocAt } catch (_: Exception) { -1L }
            val umur = when {
                umurMs < 0L -> ""
                umurMs < 60_000L -> " (baru saja)"
                umurMs < 60 * 60_000L -> " (tercatat " + (umurMs / 60_000L) + " mnt lalu)"
                else -> " (tercatat " + (umurMs / (60 * 60_000L)) + " jam lalu)"
            }
            val acc = try { preferencesManager.lastLocAccM } catch (_: Exception) { -1f }
            val accTeks = if (acc > 0f) " " + "\u00B1" + acc.toInt() + " m" else ""
            "\n\uD83D\uDCCD Lokasi terakhir: https://maps.google.com/?q=" + pasangan.first + "," + pasangan.second + accTeks + umur
        } else ""
        val terkirim = sendToTelegramStatus(
            "\uD83D\uDD0B <b>Baterai kritis: tinggal " + level + "%.</b>" + lokasiBaris +
            "\nHP bisa mati kapan saja - ini jejak terakhirnya sebelum gelap."
        ) != SendStatus.DROPPED
        if (terkirim) {
            try { preferencesManager.batteryCriticalAlertAt = now } catch (_: Exception) { }
        }
    }

    private suspend fun maybeSendDigest() {
        if (cachedMonitoringPaused) return
        if (awaitingOwnerLogin()) return
        val now = System.currentTimeMillis()
        val last = try { preferencesManager.digestAt } catch (_: Exception) { 0L }
        var anchor = 0L
        when (DigestSchedule.periodicDecision(last, now)) {
            DigestSchedule.Verdict.RESET -> {
                try { preferencesManager.digestAt = now } catch (_: Exception) { }
                return
            }
            DigestSchedule.Verdict.WAIT -> return
            DigestSchedule.Verdict.SEND -> {
                anchor = DigestSchedule.nextPeriodicAnchor(last, now)
                // Satu percobaan per jendela per proses (issue #737):
                // kegagalan yang terantre tidak ditembak ulang tiap
                // siklus (menghindari salinan menumpuk di antrean),
                // tetapi jangkar persisten hanya maju sesudah kirim
                // berhasil — pola #699.
                if (anchor <= digestAttemptAnchor) return
                digestAttemptAnchor = anchor
            }
        }
        val since = now - 6 * 60 * 60_000L
        // Ambil 201 untuk membuktikan keterpotongan
        // (issue #1661): tepat 200 baris tak lagi dicap
        // "200+" — label hanya menyala bila baris ke-201
        // benar-benar ada. Pola yang sama di semua
        // ringkasan di bawah (digest harian, frekuensi
        // kontak, waspada, begadang, mingguan); loop
        // statistiknya tetap atas 200 pertama.
        val smsCount = try { smsRepository.countSmsSince(since, 201) } catch (_: Exception) { -1 }
        val callCount = try { callLogRepository.countCallsSince(since, 201) } catch (_: Exception) { -1 }
        val level = batteryLevel()
        val sent = sendToTelegramStatus(buildString {
            appendLine("📰 <b>Ringkasan 6 jam</b>")
            appendLine("SMS: ${if (smsCount < 0) "?" else if (smsCount > 200) "200+" else "$smsCount"}${if (smsCount > 200) " (dari 200 terakhir)" else ""}")
            appendLine("Panggilan: ${if (callCount < 0) "?" else if (callCount > 200) "200+" else "$callCount"}${if (callCount > 200) " (dari 200 terakhir)" else ""}")
            appendLine("Antrean: ${try { messageQueue.getQueueSize() } catch (_: Exception) { "?" }}")
            appendLine("Baterai: ${if (level in 0..100) "$level%" else "?"}")
        })
        // Cap maju juga untuk yang terantre (issue #825), pola #806.
        if (sent != SendStatus.DROPPED) {
            try { preferencesManager.digestAt = anchor } catch (_: Exception) { }
        }
    }

    private fun lastSentLatLon(): Pair<Double, Double>? {
        return try {
            val la = preferencesManager.lastLocLatE6
            val lo = preferencesManager.lastLocLonE6
            if (la == Long.MIN_VALUE || lo == Long.MIN_VALUE) null else Pair(la / 1_000_000.0, lo / 1_000_000.0)
        } catch (_: Exception) {
            null
        }
    }

    private val prefsRmwLock: Any
        get() = preferencesManager.prefsRmwLock

    private fun bumpLocFailCount() {
        try {
            synchronized(prefsRmwLock) {
                preferencesManager.locFailCount = (preferencesManager.locFailCount + 1).coerceAtMost(100)
            }
        } catch (_: Exception) {
        }
    }

    private fun resetLocFailCount() {
        try {
            synchronized(prefsRmwLock) {
                preferencesManager.locFailCount = 0
            }
        } catch (_: Exception) {
        }
    }

    private fun rememberSentLatLon(lat: Double, lon: Double, accuracyM: Float = -1f) {
        // Audit 2245: jangan rekam jejak lokasi pra-login —
        // titik yang direkam sesudah logout tersimpan di
        // trail24 lalu terkirim ke siapa pun yang login
        // berikut. Satu gerbang di sini menutup semua
        // perekam otomatis (patroli, fallback pagar,
        // curfew) sekaligus; perintah owner (/hilang,
        // /darurat, /lokasi) hanya jalan saat sudah login.
        if (awaitingOwnerLogin()) return
        try {
            synchronized(prefsRmwLock) {
                val now = System.currentTimeMillis()
                val cutoff = now - 24 * 60 * 60_000L
                val raw = preferencesManager.trail24
                val pts = if (raw == trailMirrorRaw && trailMirrorPts != null) {
                    ArrayList(trailMirrorPts!!)
                } else {
                    ArrayList(raw.split(";").filter { it.contains(":") })
                }
                val accPart = if (accuracyM >= 0f) ",${accuracyM.toInt()}" else ""
                pts.add("$now:${(lat * 1_000_000).toLong()},${(lon * 1_000_000).toLong()}$accPart")
                // Titik bertanda masa depan (issue #1106):
                // sisa ekskursi jam maju yang sudah terkoreksi
                // — saringan di bawah membuangnya permanen.
                // Jalur baca hanya menyembunyikannya, jadi
                // pembuangan ini wajib menaikkan trimmedFrom
                // agar peringatan "jejak terpotong" menyala;
                // tanpa itu jarak/diam 24 jam diam-diam kurang.
                val hasFutureDrop = pts.any {
                    val ts = it.substringBefore(":").toLongOrNull() ?: 0L
                    ts > now
                }
                var fresh = pts.filter {
                    val ts = it.substringBefore(":").toLongOrNull() ?: 0L
                    ts >= cutoff && ts <= now
                }
                var trimmedFrom = if (raw.isEmpty()) 0L else (try { preferencesManager.trailTrimmedFrom } catch (_: Exception) { 0L })
                if (hasFutureDrop && trimmedFrom < now) trimmedFrom = now
                if (fresh.size > 300) {
                    val newestDiscarded = fresh[fresh.size - 301].substringBefore(":").toLongOrNull() ?: 0L
                    if (newestDiscarded > trimmedFrom) trimmedFrom = newestDiscarded
                    fresh = fresh.subList(fresh.size - 300, fresh.size)
                }
                val joined = fresh.joinToString(";")
                trailMirrorRaw = joined
                trailMirrorPts = fresh
                preferencesManager.recordSentLocation(lat, lon, joined, accuracyM, trimmedFrom)
            }
        } catch (_: Exception) {
        }
    }

    private fun trailDigestLines(): List<String> {
        val rawPts = trailList()
        val pts = com.redeye.parentalmonitor.utils.TrailStats.dropCoarse(rawPts.map { it.first }, rawPts.map { it.second })
        if (pts.size < 2) return emptyList()
        val patrol = try { preferencesManager.patrolInterval } catch (_: Exception) { 30 }
        val maxGap = patrol.coerceIn(5, 180) * 60_000L + 10 * 60_000L
        val out = mutableListOf<String>()
        val dist = com.redeye.parentalmonitor.utils.TrailStats.distanceMeters(pts, maxGap)
        if (dist >= 200f) {
            val tenth = Math.round(com.redeye.parentalmonitor.utils.TrailStats.kilometers(dist) * 10f)
            out.add("Jarak 24 jam: ${tenth / 10}.${tenth % 10} km")
        }
        val stay = com.redeye.parentalmonitor.utils.TrailStats.longestStay(pts, maxGapMs = maxGap)
        if (stay != null && stay.millis >= 45 * 60_000L) {
            out.add("Diam ${ReportFormat.durationText(stay.millis)} di https://maps.google.com/?q=${stay.lat},${stay.lon}")
        }
        try {
            val la = preferencesManager.schoolLatE6
            val lo = preferencesManager.schoolLonE6
            val rad = preferencesManager.schoolRadiusM
            if (la != Long.MIN_VALUE && lo != Long.MIN_VALUE && rad > 0) {
                val inside = com.redeye.parentalmonitor.utils.TrailStats.millisInside(
                    pts, la / 1_000_000.0, lo / 1_000_000.0, rad.toFloat(), maxGap
                )
                if (inside >= 10 * 60_000L) out.add("Di sekolah: ${ReportFormat.durationText(inside)}")
            }
        } catch (_: Exception) {
        }
        if (out.isNotEmpty() && rawPts.isNotEmpty()) {
            try {
                val trimmedFrom = preferencesManager.trailTrimmedFrom
                if (trimmedFrom >= System.currentTimeMillis() - 24 * 60 * 60_000L) {
                    out.add("⚠ Jejak terpotong cap 300 titik — dihitung dari titik sejak ${TimeFmt.short(pts.first().at)}")
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun usageSummary(hours: Int): com.redeye.parentalmonitor.utils.UsageEventsSummary.Summary? {
        return usageSummaryScan(hours, 0L).first
    }

    private fun usageSummaryScan(hours: Int, dayStartMs: Long): Triple<com.redeye.parentalmonitor.utils.UsageEventsSummary.Summary?, Long, Int> {
        if (!com.redeye.parentalmonitor.utils.UsageAccess.granted(this)) return Triple(null, 0L, 0)
        val manager = usageStatsManager ?: return Triple(null, 0L, 0)
        val end = System.currentTimeMillis()
        val start = end - hours.coerceIn(1, 24) * 3_600_000L
        // Agregasi mengalir (issue #1923): event diumpankan
        // satu-satu ke akumulator, tak ditampung semua ke
        // daftar — jendela 24 jam bisa berisi puluhan ribu
        // event. Saringan dan urutan persis seperti dulu.
        val ak = com.redeye.parentalmonitor.utils.UsageEventsSummary.Akumulator(dayStartMs)
        try {
            val cursor = manager.queryEvents(start, end) ?: return Triple(null, 0L, 0)
            val event = android.app.usage.UsageEvents.Event()
            while (cursor.hasNextEvent()) {
                cursor.getNextEvent(event)
                val type = event.eventType
                if (type != com.redeye.parentalmonitor.utils.UsageEventsSummary.TYPE_RESUMED &&
                    type != com.redeye.parentalmonitor.utils.UsageEventsSummary.TYPE_KEYGUARD_HIDDEN
                ) continue
                val pkg = try { event.packageName } catch (_: Exception) { null }
                if (pkg == packageName) continue
                ak.terima(com.redeye.parentalmonitor.utils.UsageEventsSummary.Event(type, event.timeStamp, pkg))
            }
        } catch (_: Exception) {
            return Triple(null, 0L, 0)
        }
        val summary = ak.ringkasan()
        val firstToday = if (dayStartMs > 0L) ak.firstUnlockToday() else 0L
        val unlocksToday = if (dayStartMs > 0L) ak.unlocksToday() else 0
        return Triple(summary, firstToday, unlocksToday)
    }

    private fun firstUnlockTodayMs(now: Long): Long {
        if (!com.redeye.parentalmonitor.utils.UsageAccess.granted(this)) return 0L
        val manager = usageStatsManager ?: return 0L
        val start = com.redeye.parentalmonitor.utils.A11yUsageMath.dayStartWallMillis(now, java.util.TimeZone.getDefault())
        var first = 0L
        try {
            val cursor = manager.queryEvents(start, now) ?: return 0L
            val event = android.app.usage.UsageEvents.Event()
            while (cursor.hasNextEvent()) {
                cursor.getNextEvent(event)
                if (event.eventType != com.redeye.parentalmonitor.utils.UsageEventsSummary.TYPE_KEYGUARD_HIDDEN) continue
                val pkg = try { event.packageName } catch (_: Exception) { null }
                if (pkg == packageName) continue
                val at = event.timeStamp
                if (at > 0L) return at
            }
        } catch (_: Exception) {
            return 0L
        }
        return first
    }

    private fun usageEventSummary(hours: Int): List<String> {
        // Jendela bergulir (mis. /brief 6 jam) WAJIB berlabel: tanpa label
        // angkanya terbaca sebagai hitungan hari ini (issue #678).
        return usageEventSummary(usageSummary(hours), windowLabel = "$hours jam terakhir")
    }

    private fun usageEventSummary(summary: com.redeye.parentalmonitor.utils.UsageEventsSummary.Summary?, firstUnlockTodayAt: Long = 0L, unlocksTodayCount: Int = -1, windowLabel: String? = null): List<String> {
        if (summary == null) return emptyList()
        val out = mutableListOf<String>()
        val unlocksShown = if (unlocksTodayCount >= 0) unlocksTodayCount else summary.unlocks
        val firstShown = if (firstUnlockTodayAt > 0L) firstUnlockTodayAt else summary.firstUnlockAt
        if (unlocksShown > 0) {
            val label = if (windowLabel != null && unlocksTodayCount < 0) "HP dibuka ($windowLabel)" else "HP dibuka"
            out.add("$label: ${unlocksShown}x, pertama ${com.redeye.parentalmonitor.utils.TimeFmt.short(firstShown)}")
        }
        val labels = summary.topOpens.map { (pkg, count) -> "${Html.escape(appLabelFor(pkg))} ${count}x" }
        if (labels.isNotEmpty()) out.add("Paling sering dibuka: " + labels.joinToString(", "))
        return out
    }

    private fun trailList(): List<Pair<com.redeye.parentalmonitor.utils.TrailStats.Point, Int>> {
        return try {
            val now = System.currentTimeMillis()
            preferencesManager.trail24.split(";").mapNotNull { p ->
                val ts = p.substringBefore(":").toLongOrNull() ?: return@mapNotNull null
                val ll = p.substringAfter(":").split(",")
                if (ll.size !in 2..3) return@mapNotNull null
                val la = ll[0].toLongOrNull() ?: return@mapNotNull null
                val lo = ll[1].toLongOrNull() ?: return@mapNotNull null
                val acc = if (ll.size == 3) ll[2].toIntOrNull() ?: -1 else -1
                com.redeye.parentalmonitor.utils.TrailStats.Point(ts, la / 1_000_000.0, lo / 1_000_000.0) to acc
            }.filter { it.first.at > now - 24 * 60 * 60_000L && it.first.at <= now }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun smsTag(address: String, body: String): String {
        return try {
            val lower = body.lowercase(java.util.Locale.ROOT)
            val watch = watchHit(body)
            if (watch != null) return "⚠️ Watch: " + Html.escape(watch)
            val hasCode = NotificationPrivacy.hasCode(body)
            val digits = address.filter { it.isDigit() }
            if (hasCode && (digits.isNotEmpty() && digits.length <= 6 || NotificationPrivacy.isOtp(body))) return "🔑 Kemungkinan OTP"
            if (PROMO_KEYWORDS.any { lower.contains(it) }) return "📢 Kemungkinan promo"
            ""
        } catch (_: Exception) {
            ""
        }
    }

    // Selesaikan satu sisi pesan gabungan (issue #844) persis seperti
    // pesan tunggal: alias dulu lewat resolveAliasInput, lalu
    // intentOrAlias menilai parse + veto. Mengembalikan kepala
    // perintahnya ("/photo") atau null bila sisi tak dikenal/ter-veto.
    private fun resolveNaturalSide(side: String): String? {
        return try {
            val head = side.substringBefore(" ")
            val arg = side.substringAfter(" ", "")
            IntentParser.intentOrAlias(side, resolveAliasInput(head, arg))?.substringBefore(" ")
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveAliasInput(cmd: String, arg: String): String? {
        return try {
            if (cmd.startsWith("/")) {
                val bare = cmd.substring(1).trim('"', '\'', '(', ')', '[', ']', '{', '}', '*', '_', '`', '?', '!', '.', ',', ':', ';').lowercase(java.util.Locale.ROOT)
                val mapped = ALIAS_COMMANDS[bare] ?: return null
                if (arg.isEmpty()) mapped else "$mapped $arg"
            } else {
                val bare = cmd.trim().trim('"', '\'', '(', ')', '[', ']', '{', '}', '*', '_', '`', '?', '!', '.', ',', ':', ';').lowercase(java.util.Locale.ROOT)
                if (bare.isEmpty()) return null
                val frasa = frasaAlias(bare, arg)
                if (frasa != null) return frasa
                val mapped = ALIAS_COMMANDS[bare] ?: return null
                if (arg.isEmpty()) mapped else "$mapped $arg"
            }
        } catch (_: Exception) {
            null
        }
    }

    // Frasa dua kata (issue #777): kata pertama teks + kata pertama
    // argumen membentuk satu perintah; sisa argumen diteruskan utuh.
    private fun frasaAlias(kataPertama: String, arg: String): String? {
        val bagian = arg.trim().split(CMD_SPLIT_REGEX).filter { it.isNotEmpty() }
        if (bagian.isEmpty()) return null
        val kedua = bagian[0].trim('"', '\'', '(', ')', '[', ']', '{', '}', '*', '_', '`', '?', '!', '.', ',', ':', ';').lowercase(java.util.Locale.ROOT)
        val mapped = ALIAS_PHRASES["$kataPertama $kedua"] ?: return null
        val sisa = bagian.drop(1).joinToString(" ")
        return if (sisa.isEmpty()) mapped else "$mapped $sisa"
    }

    // Cache urai kata pantau (issue #1160): pasangan
    // (mentah, hasil) seperti A11yMonitor (#980/#1100) —
    // watchHit dipanggil per SMS (s.d. 100x per siklus) dan
    // dulu tiap panggilan membaca prefs terenkripsi +
    // mengurai ulang string yang hampir tak pernah berubah.
    private val watchListLock = Any()
    private var watchListRaw: String? = null
    private var watchListCache: List<String> = emptyList()

    private fun watchList(): List<String> {
        return try {
            synchronized(watchListLock) {
                val raw = preferencesManager.watchKeywords
                if (raw != watchListRaw) {
                    watchListCache = AppWatch.parseKeywords(raw)
                    watchListRaw = raw
                }
                watchListCache
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun watchHit(text: String): String? {
        return try {
            AppWatch.hit(watchList(), text)
        } catch (_: Exception) {
            null
        }
    }

    private fun fenceStatusText(isHome: Boolean): String {
        return try {
            if (isHome) {
                GeofenceLogic.statusText(preferencesManager.homeLatE6, preferencesManager.homeLonE6, preferencesManager.homeRadiusM)
            } else {
                GeofenceLogic.statusText(preferencesManager.schoolLatE6, preferencesManager.schoolLonE6, preferencesManager.schoolRadiusM)
            }
        } catch (_: Exception) {
            "?"
        }
    }

    private fun recordFenceFact(arrive: Boolean, atMs: Long = 0L) {
        try {
            // Waktu KEJADIAN, bukan waktu proses (issue
            // #1081): transisi yang terdeteksi dari posisi
            // cache fallback bisa berumur sampai 30 menit —
            // mencatatnya dengan jam proses membelah pasangan
            // tiba/berangkat oleh tengah malam buatan.
            val now = if (atMs > 0L) atMs else System.currentTimeMillis()
            val off = java.util.TimeZone.getDefault().getOffset(now)
            val minuteOfDay = (((now + off) / 60_000L) % 1440L).toInt()
            // Atribusi malam (issue #1080): peristiwa sebelum
            // 05:00 adalah kelanjutan hari sebelumnya —
            // konvensi yang sama dengan checkCurfew — dan
            // menitnya dinyatakan pada skala lanjutan hari itu
            // (02:00 -> 1560) agar median pola tetap sebanding
            // (tiba larut memang "lebih malam" dari tiba sore).
            // Tanpa ini, tiba dini hari mengunci slot hari
            // kalender baru lewat first-wins dan tiba
            // sesungguhnya sore itu terbuang permanen.
            val key: String
            val minute: Int
            if (minuteOfDay < 5 * 60) {
                key = todayKey(com.redeye.parentalmonitor.utils.A11yUsageMath.previousDayStartWallMillis(now, java.util.TimeZone.getDefault()))
                minute = minuteOfDay + 1440
            } else {
                key = todayKey(now)
                minute = minuteOfDay
            }
            synchronized(prefsRmwLock) {
                val days = DailyFacts.parse(preferencesManager.dailyFacts)
                val existing = days.firstOrNull { it.day == key }
                val merged = when {
                    existing == null -> DailyFacts.Day(key, -1, -1, -1, if (arrive) minute else -1, if (arrive) -1 else minute)
                    arrive -> if (existing.arriveMin >= 0) existing else existing.copy(arriveMin = minute)
                    else -> if (existing.departMin >= 0) existing else existing.copy(departMin = minute)
                }
                preferencesManager.dailyFacts = DailyFacts.serialize(DailyFacts.upsert(days, merged))
            }
        } catch (_: Exception) { }
    }

    private suspend fun checkGeofence(lat: Double, lon: Double, accuracyM: Float = -1f, izinkanJemput: Boolean = true, fixAtMs: Long = 0L) {
        try {
            // Uji kewajaran lompatan (issue #1532): transisi
            // pagar dulu diputuskan SATU fix — fix jaringan/
            // Wi-Fi yang akurasi terlaporkannya bagus tetapi
            // posisinya meleset ratusan meter–km membalik
            // state, memicu alert palsu, dan mengunci fakta
            // harian. Jalur kendaraan sudah menuntut dua
            // sampel untuk alasan yang sama (#921). Kini fix
            // yang menyiratkan kecepatan >60 m/dtk dari fix
            // terakhir yang diterima (lompatan >300 m)
            // diabaikan utuh; fix berikutnya dinilai terhadap
            // jangkar yang sama sehingga koreksinya lolos.
            val fixWall = if (fixAtMs > 0L) fixAtMs else System.currentTimeMillis()
            // Uji + pembaruan jangkar satu ruas berkunci
            // (issue #2032): tiga medan jangkar dulu dibaca
            // dan ditulis berurutan tanpa kunci padahal
            // fungsi ini dipanggil serentak dari beberapa
            // coroutine — selingan menghasilkan titik
            // hantu campuran dua fix dengan cap mundur.
            val glitch = synchronized(fenceLock) {
                var ditolak = false
                if (lastFenceFixAtMs > 0L && fixWall > lastFenceFixAtMs) {
                    val lompat = ReportFormat.distanceMeters(lastFenceFixLat, lastFenceFixLon, lat, lon)
                    val dtDtk = (fixWall - lastFenceFixAtMs) / 1000.0
                    if (lompat > 300f && dtDtk > 0.0 && lompat / dtDtk > 60.0) {
                        android.util.Log.w("MonitoringService", "Fix pagar dicurigai glitch (lompat ${lompat.toInt()} m dalam ${dtDtk.toInt()} dtk) — diabaikan")
                        ditolak = true
                    }
                }
                if (!ditolak) {
                    // Jangkar hanya MAJU (issue #1554):
                    // fix basi (cache <=30 mnt / kendaraan
                    // <=10 mnt) yang lebih tua dari jangkar
                    // tak boleh memundurkannya — dt yang
                    // membengkak membuat glitch berikutnya
                    // lolos uji kecepatan. Fix basi sendiri
                    // tetap dinilai pagar seperti biasa;
                    // yang ditolak hanya pembaruan
                    // jangkarnya.
                    if (fixWall >= lastFenceFixAtMs) {
                        lastFenceFixLat = lat
                        lastFenceFixLon = lon
                        lastFenceFixAtMs = fixWall
                    }
                }
                ditolak
            }
            if (glitch) return
            // Pagar bersarang (issue #853): sekolah di dalam radius
            // rumah membuat transisi keluar rumah tak pernah terjadi,
            // jadi fakta berangkat harian hilang; dan dua pagar
            // bertitik hampir sama menggandakan alert satu kejadian.
            // Enam nilai konfigurasi dibaca SEKALI (issue
            // #1095): dulu blok bersarang dan daftar pagar
            // membaca himpunan yang sama dua kali dalam satu
            // panggilan (tiap get = dekripsi) tanpa penulisan
            // pagar di antaranya.
            val homeLatE6 = try { preferencesManager.homeLatE6 } catch (_: Exception) { Long.MIN_VALUE }
            val homeLonE6 = try { preferencesManager.homeLonE6 } catch (_: Exception) { Long.MIN_VALUE }
            val homeRad = try { preferencesManager.homeRadiusM } catch (_: Exception) { 0 }
            val schoolLatE6 = try { preferencesManager.schoolLatE6 } catch (_: Exception) { Long.MIN_VALUE }
            val schoolLonE6 = try { preferencesManager.schoolLonE6 } catch (_: Exception) { Long.MIN_VALUE }
            val schoolRad = try { preferencesManager.schoolRadiusM } catch (_: Exception) { 0 }
            val schoolNestedInHome = try {
                val hCfg = GeofenceLogic.configured(homeLatE6, homeLonE6, homeRad)
                val sCfg = GeofenceLogic.configured(schoolLatE6, schoolLonE6, schoolRad)
                if (hCfg && sCfg) {
                    val centerDist = ReportFormat.distanceMeters(
                        homeLatE6 / 1_000_000.0, homeLonE6 / 1_000_000.0,
                        schoolLatE6 / 1_000_000.0, schoolLonE6 / 1_000_000.0
                    )
                    centerDist >= 0f && centerDist <= homeRad
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
            var homeAlertedInside: Boolean? = null
            val fences = listOf(
                Triple(homeLatE6, homeLonE6, homeRad) to true,
                Triple(schoolLatE6, schoolLonE6, schoolRad) to false
            )
            for ((cfg, isHome) in fences) {
                val (laE6, loE6, rad) = cfg
                if (!GeofenceLogic.configured(laE6, loE6, rad)) continue
                val dist = ReportFormat.distanceMeters(laE6 / 1_000_000.0, loE6 / 1_000_000.0, lat, lon)
                // dist NaN dinilai di luar area (issue
                // #2377): lewati pagar ini sepenuhnya.
                if (!dist.isFinite() || dist < 0f) continue
                // Jemput hanya dari fix segar (issue #794): fix cache
                // basi sampai 30 menit dari jalur fallback tak boleh
                // memicu "siap dijemput" — anak bisa sudah jauh.
                if (isHome && izinkanJemput) {
                    // Klaim atomik di dalam kunci dipertahankan (cegah
                    // kirim dobel), tetapi radius dipulihkan bila kabar
                    // gagal terkirim (issue #793): sebelumnya fitur
                    // jemput mati permanen walau kabarnya terbuang,
                    // mis. terpicu sebelum pemilik login.
                    var claimedRadius = 0
                    val jemputHit = try {
                        synchronized(fenceLock) {
                            val jemput = preferencesManager.jemputRadiusM
                            if (GeofenceLogic.jemputHit(jemput, dist, accuracyM)) {
                                preferencesManager.jemputRadiusM = 0
                                claimedRadius = jemput
                                true
                            } else {
                                false
                            }
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (jemputHit) {
                        // Status, bukan Boolean (issue #806): radius
                        // hanya dipulihkan bila kabar sungguh terbuang;
                        // kabar yang terantre akan terkirim, jadi klaim
                        // tetap berlaku agar tak terkirim dobel.
                        val sent = sendToTelegramStatus("🏠 Anak dalam ±${dist.toInt()} m dari rumah — siap dijemput.")
                        if (sent == SendStatus.DROPPED && claimedRadius > 0) {
                            try {
                                synchronized(fenceLock) {
                                    if (preferencesManager.jemputRadiusM == 0) preferencesManager.jemputRadiusM = claimedRadius
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                var stateSebelum = -1
                var stateSesudah = -1
                val transition = try {
                    synchronized(fenceLock) {
                        val state = if (isHome) preferencesManager.homeState else preferencesManager.schoolState
                        stateSebelum = state
                        val inside = GeofenceLogic.insideWithHysteresis(state, dist, rad)
                        val t = GeofenceLogic.transition(state, inside, accuracyM, rad)
                        val ws = t.writeState
                        if (ws != null) {
                            if (isHome) preferencesManager.homeState = ws else preferencesManager.schoolState = ws
                        }
                        stateSesudah = ws ?: state
                        // Cap cooldown TIDAK ditulis di sini (issue
                        // #795): cap ditulis sesudah kirim berhasil di
                        // bawah, agar transisi yang kabarnya terbuang
                        // tidak tertahan cooldown dan hilang permanen.
                        val alertNow = if (t.alert) {
                            val nowWall = System.currentTimeMillis()
                            val lastAlert = if (isHome) preferencesManager.homeAlertAt else preferencesManager.schoolAlertAt
                            // Jam dimundurkan (issue #889): cap yang
                            // berada di masa depan membuat selisih
                            // negatif dan cooldown dianggap aktif
                            // selama seluruh kemunduran + 20 menit,
                            // menelan alert yang transisinya sudah
                            // tercatat — hilang permanen. Cap masa
                            // depan tak bisa membuktikan jeda, jadi
                            // cooldown dianggap kedaluwarsa (pola
                            // self-heal alert baterai).
                            !(lastAlert > 0L && lastAlert <= nowWall && nowWall - lastAlert < FENCE_ALERT_COOLDOWN_MS)
                        } else {
                            false
                        }
                        Triple(t.alert, alertNow, inside)
                    }
                } catch (_: Exception) {
                    Triple(false, false, dist <= rad)
                }
                if (transition.first) {
                    if (isHome) recordFenceFact(transition.third, fixAtMs)
                    // Masuk sekolah bersarang saat tercatat di rumah =
                    // berangkat (issue #853): pagar rumah tak pernah
                    // mencatat keluar karena titiknya masih di dalam
                    // radius rumah.
                    if (!isHome && transition.third && schoolNestedInHome) {
                        val homeInside = try { preferencesManager.homeState == 1 } catch (_: Exception) { false }
                        if (homeInside) recordFenceFact(false, fixAtMs)
                    }
                    // Satu kejadian fisik cukup satu alert (issue
                    // #853): pagar kedua yang bersarang dan searah
                    // dengan alert pagar rumah pada lintasan yang sama
                    // tidak mengirim duplikat.
                    val duplicateNested = !isHome && schoolNestedInHome && homeAlertedInside == transition.third
                    if (transition.second && !duplicateNested) {
                        val name = if (isHome) "Rumah" else "Sekolah"
                        val verb = if (transition.third) "masuk" else "keluar"
                        val terkirim = sendToTelegramStatus("📍 $name: perangkat $verb area (±${dist.toInt()} m dari titik).") != SendStatus.DROPPED
                        if (terkirim) {
                            if (isHome) homeAlertedInside = transition.third
                            try {
                                synchronized(fenceLock) {
                                    val nowWall = System.currentTimeMillis()
                                    if (isHome) preferencesManager.homeAlertAt = nowWall else preferencesManager.schoolAlertAt = nowWall
                                }
                            } catch (_: Exception) {
                            }
                        } else if (stateSebelum >= 0) {
                            // Kirim terbuang (issue #911): pulihkan
                            // state pagar ke sebelum transisi agar
                            // pemeriksaan berikutnya mendeteksi ulang
                            // dan alert dicoba lagi — tanpa ini alert
                            // hilang permanen walau cap cooldown
                            // sudah ditahan (issue #795).
                            // Banding-tulis (issue #971): pulihkan
                            // HANYA bila state sekarang masih state
                            // yang ditulis transisi ini — kirim
                            // berjalan di luar kunci dan pemeriksaan
                            // lain bisa memajukan pagar yang sama
                            // selama kirim menggantung; pemulihan
                            // mutlak akan menimpa transisi yang
                            // lebih baru itu.
                            try {
                                synchronized(fenceLock) {
                                    val kini = if (isHome) preferencesManager.homeState else preferencesManager.schoolState
                                    if (stateSesudah < 0 || kini == stateSesudah) {
                                        if (isHome) preferencesManager.homeState = stateSebelum else preferencesManager.schoolState = stateSebelum
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun checkGeofenceFallback() {
        try {
            if (preferencesManager.monitoringPaused) return
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (lastGeofenceCheckAt != 0L && nowElapsed - lastGeofenceCheckAt < 15 * 60_000L) return
            val hasHome = try {
                GeofenceLogic.configured(preferencesManager.homeLatE6, preferencesManager.homeLonE6, preferencesManager.homeRadiusM)
            } catch (_: Exception) {
                false
            }
            val hasSchool = try {
                GeofenceLogic.configured(preferencesManager.schoolLatE6, preferencesManager.schoolLonE6, preferencesManager.schoolRadiusM)
            } catch (_: Exception) {
                false
            }
            if (!hasHome && !hasSchool) return
            val lastLocAtMs = try { preferencesManager.lastLocAt } catch (_: Exception) { 0L }
            val locAge = System.currentTimeMillis() - lastLocAtMs
            val cached = lastSentLatLon()
            var accuracyM = -1f
            var dariCache = false
            var fixAtMs = 0L
            // Penerimaan cache diperpanjang khusus jalur
            // fallback (issue #1579): cache bersama lazimnya
            // diterima <=30 menit, tetapi fallback pagar
            // adalah konsumen GPS mandiri — patroli mati
            // berarti ia menembak fetch sendiri ±tiap 30
            // menit (s.d. ±48 sesi GPS/hari) hanya untuk
            // vonis kasar. Bila akurasi cache <=300 m, cache
            // diterima s.d. 2 jam: mesin vonis pagar memang
            // sadar akurasi & kebasian (#1532/#1554) dan
            // jemput tetap dilarang dari cache.
            val accCache = try { preferencesManager.lastLocAccM } catch (_: Exception) { -1f }
            val batasCacheMs = if (accCache > 0f && accCache <= LOCATION_COARSE_SETTLE_M) 2 * 60 * 60_000L else 30 * 60_000L
            val pos = if (cached != null && locAge in 0..batasCacheMs) {
                accuracyM = accCache
                dariCache = true
                fixAtMs = lastLocAtMs
                cached
            } else {
                val fix = try { fetchLocation(coarseOk = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                if (fix == null) {
                    // Cap sesudah posisi didapat (issue #936):
                    // kegagalan GPS hanya menekan ±2 menit, bukan
                    // seluruh jatah 15 menit seperti dulu saat cap
                    // ditulis sebelum mengambil lokasi.
                    // Kegagalan BERUNTUN mundur bertahap (issue
                    // #972): kegagalan pertama tetap ±2 menit
                    // (responsif #936), berikutnya 5, 10, lalu
                    // 15 menit penuh — GPS yang tak pernah dapat
                    // fix (di dalam gedung seharian) tak lagi
                    // menyalakan listener sampai 20 detik hampir
                    // tiap putaran cek berkala (±5 menit).
                    geofenceFailStreak++
                    // Kegagalan di sini ikut dihitung sebagai
                    // kegagalan lokasi (issue #1481): dulu
                    // jalur ini hanya mengatur tempo, sehingga
                    // buta-lokasi total (patroli mati + GPS tak
                    // pernah dapat fix) tak pernah mencapai
                    // catatan health 'lokasi gagal >=5x'.
                    bumpLocFailCount()
                    val mundurMenit = when {
                        geofenceFailStreak <= 1 -> 13L
                        geofenceFailStreak == 2 -> 10L
                        geofenceFailStreak == 3 -> 5L
                        else -> 0L
                    }
                    lastGeofenceCheckAt = nowElapsed - mundurMenit * 60_000L
                    return
                }
                accuracyM = fix.accuracy
                fixAtMs = fix.time
                try { rememberSentLatLon(fix.latitude, fix.longitude, fix.accuracy) } catch (_: Exception) { }
                Pair(fix.latitude, fix.longitude)
            }
            geofenceFailStreak = 0
            lastGeofenceCheckAt = nowElapsed
            checkGeofence(pos.first, pos.second, accuracyM, izinkanJemput = !dariCache, fixAtMs = fixAtMs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun todayKey(ts: Long = System.currentTimeMillis()): String {
        return com.redeye.parentalmonitor.utils.TimeFmt.dayKey(ts)
    }

    private class UsageDayData(
        rowsProvider: () -> List<Pair<String, Long>>?,
        val a11yRows: List<A11yMonitor.AppUsage>,
        val firstUnlockMs: Long,
        dayPkgRowsProvider: () -> List<Triple<String, String, Long>>?
    ) {
        // rows ikut malas seperti dayRows (issue #1954):
        // jalur /alertness dan fakta harian tak pernah
        // membacanya, jadi agregat 24 jam tak perlu
        // dihitung untuk mereka.
        val rows: List<Pair<String, Long>>? by lazy { rowsProvider() }
        // Baris paket jendela hari-ini adalah SATU query
        // (issue #1966); dayRows turunannya persis seperti
        // usageRowsBetween memetakan hasil fungsi paket.
        // Dulu digestHighlights membayar agregat yang sama
        // dua kali hanya untuk memulihkan nama paket baris
        // teratas (#1431) -- jendela kemarin sudah
        // dideduplikasi #1922, jendela hari-ini luput.
        val dayPkgRows: List<Triple<String, String, Long>>? by lazy { dayPkgRowsProvider() }
        val dayRows: List<Pair<String, Long>>? by lazy { dayPkgRows?.map { it.second to it.third } }
    }

    private fun usageDayData(now: Long, firstUnlockOverride: Long? = null): UsageDayData {
        val a11yRows = a11yUsageRows()
        val fu = firstUnlockOverride ?: try { firstUnlockTodayMs(now) } catch (_: Exception) { 0L }
        return UsageDayData({ try { usageRows(24) } catch (_: Exception) { null } }, a11yRows, fu) {
            try {
                usagePkgRowsBetween(com.redeye.parentalmonitor.utils.A11yUsageMath.dayStartWallMillis(now, java.util.TimeZone.getDefault()), now)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun screenTimeSummaryFrom(data: UsageDayData): String? {
        val rows = data.rows
        if (rows == null || rows.isEmpty()) {
            val a11y = data.a11yRows
            if (a11y.isEmpty()) return null
            val total = a11y.sumOf { it.millis }
            val top = a11y.first()
            return "Layar hari ini: " + ReportFormat.durationText(total) + " · teratas " + Html.escape(top.label) + " " + ReportFormat.durationText(top.millis)
        }
        val total = rows.sumOf { it.second }
        val top = rows.first()
        return "Layar 24 jam: " + ReportFormat.durationText(total) + " · teratas " + Html.escape(top.first) + " " + ReportFormat.durationText(top.second)
    }

    private fun digestHighlights(now: Long, data: UsageDayData): List<String> {
        var todayMs = 0L
        var yesterdayWindowMs = 0L
        var topLabel = ""
        var topMs = 0L
        var topYesterdayMs = 0L
        val a11yRows = data.a11yRows
        val rows = data.rows
        if (rows != null && rows.isNotEmpty()) {
            val dayStart = com.redeye.parentalmonitor.utils.A11yUsageMath.dayStartWallMillis(now, java.util.TimeZone.getDefault())
            val dayRows = data.dayRows
            if (dayRows != null) {
                todayMs = dayRows.sumOf { it.second }
                val top = dayRows.firstOrNull()
                if (top != null) {
                    topLabel = top.first
                    topMs = top.second
                }
                // Jendela kemarin PENUH ditanyakan SEKALI
                // sebagai baris paket (issue #1922): baris
                // label kemarin (rowsY) adalah petanya persis
                // (usageRowsBetween memang memetakan hasil
                // fungsi ini), jadi query agregat yang sama
                // tak lagi dibayar dua kali per digest.
                val awalKemarin = com.redeye.parentalmonitor.utils.A11yUsageMath.previousDayStartWallMillis(now, java.util.TimeZone.getDefault())
                val rowsPkgY = try { usagePkgRowsBetween(awalKemarin, dayStart) } catch (_: Exception) { null }
                if (rowsPkgY != null) {
                    val rowsY = rowsPkgY.map { it.second to it.third }
                    // Jendela yang sama kemarin (issue #1426):
                    // persen sorotan dulu membandingkan hari ini
                    // yang PARSIAl (00:00-sekarang) melawan
                    // kemarin PENUH — digest pagi/susulan selalu
                    // mengklaim turun besar palsu. Kini kemarin
                    // dipotong pada jam yang sama.
                    val rowsYW = try { usageRowsBetween(awalKemarin, awalKemarin + (now - dayStart)) } catch (_: Exception) { null }
                    yesterdayWindowMs = rowsYW?.sumOf { it.second } ?: 0L
                    if (topLabel.isNotEmpty()) {
                        // Cocokkan berdasar PAKET, bukan label
                        // (issue #1431): dua paket bisa berlabel
                        // sama (kloning/profil kerja) dan nilai
                        // kemarinnya tertukar.
                        val rowsPkgT = data.dayPkgRows
                        val paketTop = rowsPkgT?.firstOrNull()?.takeIf { it.second == topLabel }?.first
                        topYesterdayMs = if (paketTop != null) {
                            rowsPkgY.firstOrNull { it.first == paketTop }?.third ?: 0L
                        } else {
                            rowsY.firstOrNull { it.first == topLabel }?.second ?: 0L
                        }
                    }
                }
            }
        } else if (a11yRows.isNotEmpty()) {
            todayMs = a11yRows.sumOf { it.millis }
            topLabel = a11yRows.first().label
            topMs = a11yRows.first().millis
        }
        // Malam terakhir utuh (issue #1645): jumlah
        // nightMillis baris HARI INI saja kehilangan paruh
        // 22.00-24.00 kemarin (digest terkirim 21.00, paruh
        // itu belum berjalan di baris hari ini) — pola
        // begadang paling umum tercatat 0. Pakai definisi
        // yang sama dengan /screentime (issue #1607).
        val nightMs = if (a11yRows.isEmpty()) -1L else lastNightMillis(a11yRows)
        val fuAt = data.firstUnlockMs
        val fuMinute = if (fuAt > 0L) {
            val off = java.util.TimeZone.getDefault().getOffset(fuAt)
            (((fuAt + off) / 60_000L) % 1440L).toInt()
        } else {
            -1
        }
        return DigestHighlights.build(DigestHighlights.Facts(todayMs, yesterdayWindowMs, topLabel, topMs, topYesterdayMs, nightMs, fuMinute))
    }

    private fun todayFacts(now: Long, data: UsageDayData): DailyFacts.Day? {
        val key = todayKey(now)
        val stored = try { DailyFacts.parse(preferencesManager.dailyFacts).firstOrNull { it.day == key } } catch (_: Exception) { null }
        var screenMin = -1
        val a11yRows = data.a11yRows
        val dayRows = data.dayRows
        if (dayRows != null && dayRows.isNotEmpty()) {
            screenMin = (dayRows.sumOf { it.second } / 60_000L).toInt()
        } else if (a11yRows.isNotEmpty()) {
            screenMin = (a11yRows.sumOf { it.millis } / 60_000L).toInt()
        }
        if (screenMin < 0) return null
        val nightMin = if (a11yRows.isEmpty()) -1 else (a11yRows.sumOf { it.nightMillis } / 60_000L).toInt()
        val fuAt = data.firstUnlockMs
        val fuMinute = if (fuAt > 0L) {
            val off = java.util.TimeZone.getDefault().getOffset(fuAt)
            (((fuAt + off) / 60_000L) % 1440L).toInt()
        } else {
            -1
        }
        return DailyFacts.Day(key, screenMin, nightMin, fuMinute, stored?.arriveMin ?: -1, stored?.departMin ?: -1)
    }

    private suspend fun recordDailyFacts(now: Long, data: UsageDayData) {
        val today = todayFacts(now, data) ?: return
        val updated = synchronized(prefsRmwLock) {
            val days = try { DailyFacts.parse(preferencesManager.dailyFacts) } catch (_: Exception) { emptyList() }
            val storedToday = days.firstOrNull { it.day == today.day }
            val merged = if (storedToday != null) {
                today.copy(
                    arriveMin = if (storedToday.arriveMin >= 0) storedToday.arriveMin else today.arriveMin,
                    departMin = if (storedToday.departMin >= 0) storedToday.departMin else today.departMin
                )
            } else {
                today
            }
            val upd = DailyFacts.upsert(days, merged)
            try { preferencesManager.dailyFacts = DailyFacts.serialize(upd) } catch (_: Exception) { }
            upd
        }
        val history = updated.filter { it.day < today.day }
        val strong = PatternBaseline.assess(history, today).filter { it.strong }
        if (strong.isEmpty()) return
        val fresh = synchronized(prefsRmwLock) {
            val stamp = try { preferencesManager.anomalyAlerts } catch (_: Exception) { "" }
            val stampDay = stamp.substringBefore(":", "")
            // Dedup hanya berlaku dari cap yang memblokir
            // (issue #1029): cap bertanggal masa depan yang
            // epoch-nya sudah basi adalah sisa excursi jam —
            // himpunan dedup-nya tidak lagi menekan anomali
            // hari ini.
            val already = if (DayStamp.blocks(stampDay,
                    try { preferencesManager.anomalyAlertsAtMs } catch (_: Exception) { 0L },
                    today.day, now, DayStamp.STALE_MS_ZONA)) {
                stamp.substringAfter(":", "").split(",").filter { it.isNotEmpty() }.toSet()
            } else {
                emptySet()
            }
            val freshNow = strong.filter { it.type !in already }
            if (freshNow.isNotEmpty()) {
                try {
                    preferencesManager.setAnomalyAlerts(today.day + ":" + (already + freshNow.map { it.type }).joinToString(","), now)
                } catch (_: Exception) { }
            }
            freshNow
        }
        if (fresh.isEmpty()) return
        val status = sendFitted(buildString {
            appendLine("🚨 <b>Di luar pola biasanya</b>")
            for (f in fresh) appendLine("• " + f.text)
        })
        if (status == SendStatus.DROPPED) {
            synchronized(prefsRmwLock) {
                try {
                    val stamp = preferencesManager.anomalyAlerts
                    if (stamp.substringBefore(":", "") == today.day) {
                        val droppedTypes = fresh.map { it.type }.toSet()
                        val keep = stamp.substringAfter(":", "").split(",").filter { it.isNotEmpty() && it !in droppedTypes }
                        preferencesManager.setAnomalyAlerts(if (keep.isEmpty()) "" else today.day + ":" + keep.joinToString(","), now)
                    }
                } catch (_: Exception) { }
            }
        }
    }

    private suspend fun sendDailyDigest(manual: Boolean = false): Boolean {
        if (awaitingOwnerLogin()) return false
        try {
            val now = System.currentTimeMillis()
            val eventScan = try { usageSummaryScan(24, com.redeye.parentalmonitor.utils.A11yUsageMath.dayStartWallMillis(now, java.util.TimeZone.getDefault())) } catch (_: Exception) { Triple(null, 0L, 0) }
            val eventSummary = eventScan.first
            val dayData = usageDayData(now, eventSummary?.let { eventScan.second })
            val since = now - 24 * 60 * 60_000L
            // Gagal baca bukan "0 aktivitas" (issue #2316):
            // digest terjadwal yang sumbernya gagal dibaca
            // dulu terkirim sebagai laporan kosong dan cap
            // tanggalnya maju — kini gugur agar dicoba lagi
            // siklus berikutnya; versi manual tetap terkirim
            // dengan penanda "?" pada sumber yang gagal.
            var smsGagal = false
            var callsGagal = false
            val sms = try { smsRepository.getRecentSmsSince(since, 201) } catch (_: Exception) { smsGagal = true; emptyList() }
            val calls = try { callLogRepository.getCallsSince(since, 201) } catch (_: Exception) { callsGagal = true; emptyList() }
            if (!manual && (smsGagal || callsGagal)) return false
            val freq = HashMap<String, Int>()
            for (s in sms.take(200)) {
                val d = s.address.filter { it.isDigit() }.takeLast(10)
                if (d.length >= 7) freq[d] = (freq[d] ?: 0) + 1
            }
            for (c in calls.take(200)) {
                // REJECTED/BLOCKED bukan aktivitas anak
                // (issue #2033): penjaga yang sama seperti
                // freqForNumbers/sendWaspada/checkBegadang.
                if (!callCountsAsActivity(c.type)) continue
                val d = c.number.filter { it.isDigit() }.takeLast(10)
                if (d.length >= 7) freq[d] = (freq[d] ?: 0) + 1
            }
            val top = freq.entries.sortedByDescending { it.value }.take(3)
            val watch = watchList()
            val watchNums = watchNumbers()
            var hits = 0
            for (s in sms.take(200)) {
                if (watchNums.isNotEmpty() && watchNumberHit(s.address, watchNums) != null) hits++
                else if (watch.isNotEmpty() && AppWatch.hit(watch, s.body) != null) hits++
            }
            try {
                for (c in calls.take(200)) {
                    // Penjaga aktivitas (issue #2035,
                    // residu #2033): panggilan yang
                    // ditolak/diblokir dari nomor pantau
                    // bukan interaksi anak — sama seperti
                    // sendWaspada dan laporan mingguan.
                    if (!callCountsAsActivity(c.type)) continue
                    if (watchNumberHit(c.number, watchNums) != null) hits++
                }
            } catch (_: Exception) {
            }
            val level = batteryLevel()
            val sent = sendToTelegramStatus(buildString {
                appendLine("🌙 <b>Ringkasan harian</b>")
                try {
                    val sorotan = digestHighlights(now, dayData)
                    if (sorotan.isNotEmpty()) {
                        appendLine("⭐ <b>Sorotan</b>")
                        for (line in sorotan) appendLine("• $line")
                    }
                } catch (_: Exception) { }
                appendLine("SMS 24 jam: ${if (smsGagal) "?" else if (sms.size > 200) "200+" else "${sms.size}"}, Panggilan: ${if (callsGagal) "?" else if (calls.size > 200) "200+" else "${calls.size}"}${if (sms.size > 200 || calls.size > 200) " (dari 200 terakhir)" else ""}")
                if (top.isEmpty()) appendLine("Kontak teratas: -") else appendLine("Teratas: " + top.joinToString(", ") { it.key + " (${it.value}x)" })
                if (watch.isNotEmpty() || hits > 0) appendLine("Kena pantau: $hits")
                try { screenTimeSummaryFrom(dayData)?.let { appendLine(it) } } catch (_: Exception) { }
                try { usageEventSummary(eventSummary, eventScan.second, eventScan.third).forEach { appendLine(it) } } catch (_: Exception) { }
                try { trailDigestLines().forEach { appendLine(it) } } catch (_: Exception) { }
                A11yMonitor.currentAppLabel().takeIf { it.isNotEmpty() }?.let { appendLine("Sekarang: " + Html.escape(it)) }
                appendLine("Antrean: ${try { messageQueue.getQueueSize() } catch (_: Exception) { "?" }}")
                appendLine("Baterai: ${if (level in 0..100) "$level%" else "?"}")
                if (!manual) appendLine("Kirim /digest kapan saja untuk versi manual.")
            },
                mainMenu()
            )
            try { recordDailyFacts(now, dayData) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
            // Status, bukan Boolean (issue #825): digest yang
            // TERANTRE pun dihitung terkirim bagi pemanggil penjadwal
            // agar cap tanggalnya maju — Boolean lama membuat proses
            // baru sesudah restart mengirim salinan kedua.
            return sent != SendStatus.DROPPED
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            if (manual) {
                try { sendToTelegram("\u26A0\uFE0F Ringkasan harian gagal dibuat.") } catch (_: Exception) { }
            }
            return false
        }
    }

    private suspend fun maybeSendNightDigest() {
        try {
            if (cachedMonitoringPaused) return
            val now = System.currentTimeMillis()
            val off = java.util.TimeZone.getDefault().getOffset(now)
            val h = DigestSchedule.localHour(now, off.toLong())
            val key = todayKey()
            val done = try { preferencesManager.nightDigestDate } catch (_: Exception) { "" }
            val doneAt = try { preferencesManager.nightDigestDoneAtMs } catch (_: Exception) { 0L }
            val doneOff = try { preferencesManager.nightDigestOffsetMs } catch (_: Exception) { Long.MIN_VALUE }
            val yesterday = todayKey(com.redeye.parentalmonitor.utils.A11yUsageMath.previousDayStartWallMillis(now, java.util.TimeZone.getDefault()))
            if (DigestSchedule.nightDue(h, done, key) ||
                DigestSchedule.nightZoneShiftDue(done, key, h, doneAt, now, doneOff, off.toLong())) {
                if (awaitingOwnerLogin()) return
                // Tandai selesai SESUDAH kirim berhasil (issue #699):
                // menandai sebelum kirim membuat digest hari itu hilang
                // permanen bila pengiriman gagal malam itu juga.
                // Satu percobaan per malam per proses (issue #746, pola
                // #737). Sesudah #825 sendDailyDigest melaporkan
                // terkirim-atau-terantre, jadi cap persisten ikut maju
                // untuk yang terantre; penjaga memori ini tetap
                // menahan penembakan ulang di proses yang sama.
                if (nightDigestAttemptKey != key) {
                    nightDigestAttemptKey = key
                    if (sendDailyDigest(manual = false)) {
                        preferencesManager.setNightDigestDone(DigestSchedule.nightDoneKeyAfterSend(false, yesterday, key), now, off.toLong())
                    }
                }
                return
            }
            if (DigestSchedule.nightCatchUpDue(done, yesterday, h) ||
                DigestSchedule.nightZoneShiftCatchUpDue(done, yesterday, h, doneAt, now, doneOff, off.toLong())) {
                if (awaitingOwnerLogin()) return
                if (nightDigestAttemptKey != yesterday) {
                    nightDigestAttemptKey = yesterday
                    if (sendDailyDigest(manual = false)) {
                        preferencesManager.setNightDigestDone(DigestSchedule.nightDoneKeyAfterSend(true, yesterday, key), now, off.toLong())
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private val knownContactCache = HashMap<String, Boolean>()
    private var knownContactCacheAt = 0L
    // Potret seluruh nomor kontak (issue #1924): pasangan
    // (digit kanonis penuh, himpunan 9 digit ekor) yang
    // dimuat SEKALI per masa berlaku, menggantikan query
    // LIKE per nomor. Aturan cocoknya persis
    // contactNumberMatches: sama persis, atau kedua sisi
    // >= 9 digit dan 9 digit ekornya sama.
    private val knownContactSnapshotLock = Any()
    @Volatile
    private var knownContactSnapshot: Pair<Set<String>, Set<String>>? = null
    @Volatile
    private var knownContactSnapshotAt = 0L
    // Cap gagal muat potret (issue #2334): tanpa cache
    // negatif, izin kontak yang dicabut membuat setiap
    // penilaian mengulang query penuh yang gagal.
    @Volatile
    private var knownContactSnapshotFailAt = 0L
    // Epoch invalidasi kontak (issue #2376): query potret
    // berjalan di luar kunci (#2334), jadi invalidasi di
    // tengah muatan dulu ditimpa potret pra-perubahan
    // bercap segar (stale sampai TTL 6 jam). Pemuat
    // menangkap epoch sebelum query dan hanya menulis
    // cache bila epoch tak berubah; pola sama cache
    // per-nomor di isKnownContact.
    private val knownContactEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private var contactObserver: android.database.ContentObserver? = null
    private var packageReceiver: com.redeye.parentalmonitor.receiver.PackageChangeReceiver? = null

    private fun invalidateKnownContactCache() {
        knownContactEpoch.incrementAndGet()
        synchronized(knownContactCache) {
            knownContactCache.clear()
            knownContactCacheAt = System.currentTimeMillis()
        }
        synchronized(knownContactSnapshotLock) {
            knownContactSnapshot = null
            knownContactSnapshotAt = 0L
            knownContactSnapshotFailAt = 0L
        }
    }

    // Muat potret kontak bila belum ada/kedaluwarsa (TTL
    // sama 6 jam dengan cache per nomor). Null bila muatan
    // gagal — pemanggil jatuh ke query per nomor yang lama
    // dengan seluruh perilaku amannya.
    private fun contactSnapshotOrNull(): Pair<Set<String>, Set<String>>? {
        synchronized(knownContactSnapshotLock) {
            val snap = knownContactSnapshot
            if (snap != null && System.currentTimeMillis() - knownContactSnapshotAt <= 6 * 60 * 60_000L) return snap
            if (knownContactSnapshotFailAt > 0L && System.currentTimeMillis() - knownContactSnapshotFailAt < 10 * 60_000L) return null
        }
        val epochMuat = knownContactEpoch.get()
        // Query penuh di LUAR kunci (issue #2334): kontak
        // sangat besar tak lagi menahan kunci yang sama
        // dengan invalidasi/penilaian lain selama query.
        run {
            val loaded = try {
                val full = HashSet<String>()
                val tail9 = HashSet<String>()
                val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                val c = contentResolver.query(uri, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null) ?: run {
                    if (knownContactEpoch.get() == epochMuat) knownContactSnapshotFailAt = System.currentTimeMillis()
                    return null
                }
                c.use { cur ->
                    while (cur.moveToNext()) {
                        val d = canonicalPhoneDigits(try { cur.getString(0) ?: "" } catch (_: Exception) { "" })
                        if (d.length >= 7) {
                            full.add(d)
                            if (d.length >= 9) tail9.add(d.takeLast(9))
                        }
                    }
                }
                full to tail9
            } catch (_: Exception) {
                if (knownContactEpoch.get() == epochMuat) knownContactSnapshotFailAt = System.currentTimeMillis()
                return null
            }
            // Hanya cache bila tak ada invalidasi selama
            // query (issue #2376); hasil tetap dipakai
            // penilaian ini, penilaian berikut memuat ulang.
            if (knownContactEpoch.get() == epochMuat) {
                synchronized(knownContactSnapshotLock) {
                    if (knownContactEpoch.get() == epochMuat) {
                        knownContactSnapshot = loaded
                        knownContactSnapshotAt = System.currentTimeMillis()
                        knownContactSnapshotFailAt = 0L
                    }
                }
            }
            return loaded
        }
    }

    // Jalur lama (issue #1224): query LIKE longgar per
    // nomor, memindai sampai 2000 baris calon. Kini hanya
    // cadangan bila potret kontak gagal dimuat.
    // Null = penilaian gagal total (izin/provider) —
    // pemanggil menjawab true TANPA meng-cache, persis
    // perilaku tangkapan pengecualian jalur lama.
    private fun isKnownContactViaQuery(digits: String, tail: String): Boolean? {
        return try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val c = contentResolver.query(uri, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ?", arrayOf("%" + tail.toCharArray().joinToString("%") + "%"), null) ?: return null
            var found = false
            var examined = 0
            c.use { cur ->
                while (cur.moveToNext()) {
                    examined++
                    // Cap diperbesar 200 -> 2000 (issue
                    // #1224): pra-saring LIKE longgar (7 digit
                    // ekor disisipi %) pada buku kontak besar
                    // menghasilkan ratusan baris calon, dan
                    // kontak sah sesudah baris ke-200 dulu
                    // dinilai "nomor baru". Memeriksa 2000
                    // baris murah di benang siklus data.
                    if (examined > 2000) break
                    val nb = try { cur.getString(0) ?: "" } catch (_: Exception) { "" }
                    if (contactNumberMatches(nb, digits)) {
                        found = true
                        break
                    }
                }
            }
            found
        } catch (_: Exception) {
            null
        }
    }

    private fun isKnownContact(number: String): Boolean {
        val digits = canonicalPhoneDigits(number)
        if (digits.isEmpty()) return true
        val tail = digits.takeLast(7)
        if (tail.length < 7) return true
        synchronized(knownContactCache) {
            if (System.currentTimeMillis() - knownContactCacheAt > 6 * 60 * 60_000L) {
                knownContactCache.clear()
                knownContactCacheAt = System.currentTimeMillis()
            }
            knownContactCache[digits]?.let { return it }
        }
        // Potret kontak lebih dulu (issue #1924): satu
        // muatan untuk semua nomor pada penilaian ini dan
        // penilaian berikutnya selama masa berlakunya,
        // tanpa plafon 2000 baris per nomor. Bila potret
        // gagal dimuat, jalur query lama yang menjawab.
        val epochNilai = knownContactEpoch.get()
        val snap = contactSnapshotOrNull()
        val result = if (snap != null) {
            digits in snap.first || (digits.length >= 9 && digits.takeLast(9) in snap.second)
        } else {
            isKnownContactViaQuery(digits, tail) ?: return true
        }
        // Hasil capped pun kini di-cache (issue #1224):
        // jawaban yang sama tak perlu dibayar dengan query
        // provider yang sama di setiap siklus.
        synchronized(knownContactCache) {
            if (knownContactCache.size >= 512) {
                val iter = knownContactCache.keys.iterator()
                var evict = 128
                while (evict > 0 && iter.hasNext()) {
                    iter.next()
                    iter.remove()
                    evict--
                }
            }
            // Jangan cache hasil pra-invalidasi (issue
            // #2376): kontak berubah selama penilaian.
            if (knownContactEpoch.get() == epochNilai) knownContactCache[digits] = result
        }
        return result
    }

    private data class FreqResult(val counts: Map<String, Int>, val capped: Boolean)

    private fun freqForNumbers(numbers: Collection<String>?): FreqResult {
        val m = HashMap<String, Int>()
        var capped = false
        try {
            val keys: HashSet<String>? = numbers?.let { nums ->
                val set = HashSet<String>()
                for (n in nums) {
                    val d = n.filter { it.isDigit() }.takeLast(10)
                    if (d.length >= 7) set.add(d)
                }
                set
            }
            if (keys != null && keys.isEmpty()) return FreqResult(m, false)
            val since = com.redeye.parentalmonitor.utils.A11yUsageMath.dayStartWallMillis(System.currentTimeMillis(), java.util.TimeZone.getDefault())
            try {
                val rows = smsRepository.getRecentSmsSinceLight(since, 201)
                if (rows.size > 200) capped = true
                for (s in rows.take(200)) {
                    val d = s.address.filter { it.isDigit() }.takeLast(10)
                    if (d.length >= 7 && (keys == null || d in keys)) m[d] = (m[d] ?: 0) + 1
                }
            } catch (_: Exception) {
            }
            try {
                val rows = callLogRepository.getCallsSince(since, 201)
                if (rows.size > 200) capped = true
                for (c in rows.take(200)) {
                    if (!callCountsAsActivity(c.type)) continue
                    val d = c.number.filter { it.isDigit() }.takeLast(10)
                    if (d.length >= 7 && (keys == null || d in keys)) m[d] = (m[d] ?: 0) + 1
                }
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
        return FreqResult(m, capped)
    }

    private suspend fun checkQuietHealth() {
        try {
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
            val now = System.currentTimeMillis()
            val lastAlert = try { preferencesManager.healthAlertAt } catch (_: Exception) { 0L }
            if (lastAlert > now) {
                // Cap masa depan (issue #959): jam pernah maju jauh
                // lalu terkoreksi — tanpa penjaga ini, jeda 12 jam
                // dihitung dari cap masa depan dan alert kesehatan
                // bisu selama seluruh selisihnya. Jangkar ulang ke
                // sekarang (pola #938) dan tetap jeda dari sini.
                try { preferencesManager.healthAlertAt = now } catch (_: Exception) { }
                return
            }
            if (lastAlert > 0L && now - lastAlert < 12 * 60 * 60_000L) return
            val notes = ArrayList<String>()
            val lastData = try { preferencesManager.lastDataAt } catch (_: Exception) { 0L }
            if (lastData > 0 && now - lastData > 48 * 60 * 60_000L && !preferencesManager.monitoringPaused) {
                notes.add("sepi >48 jam (data terakhir ${formatDate(lastData)})")
            }
            val fails = try { preferencesManager.locFailCount } catch (_: Exception) { 0 }
            val failsTercatat = fails >= 5
            if (failsTercatat) {
                notes.add("lokasi gagal $fails x beruntun")
            }
            val q = try { messageQueue.getQueueSize() } catch (_: Exception) { 0 }
            if (q >= 50) notes.add("antrean $q (≥50)")
            if (notes.isEmpty()) return
            // Cap jeda + reset penghitung gagal SESUDAH kirim berhasil
            // (issue #798, pola #737): sebelumnya kabar yang terbuang
            // tetap menghabiskan jeda 12 jam dan catatan kegagalannya.
            if (sendToTelegramStatus("🩺 Health: " + notes.joinToString("; ") + ". Cek /status & /perms.") != SendStatus.DROPPED) {
                try { preferencesManager.healthAlertAt = now } catch (_: Exception) { }
                if (failsTercatat) resetLocFailCount()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun watchNumbers(): List<String> {
        return try {
            preferencesManager.watchNumbers.split(",", " ", ";").map { it.filter { c -> c.isDigit() } }.filter { it.length >= 7 }.distinct().take(10)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Panggilan yang dihitung sebagai aktivitas (issue
    // #1495): tipe Ditolak (5) & Diblokir (6) adalah
    // penolakan otomatis/sistem, BUKAN aktivitas anak —
    // spam terblokir tengah malam tak boleh memicu
    // peringatan begadang atau menaikkan frekuensi nomor.
    private fun callCountsAsActivity(type: Int): Boolean = type != 5 && type != 6

    private fun watchNumberHit(number: String, list: List<String> = watchNumbers()): String? {
        return try {
            if (list.isEmpty()) return null
            val have = number.filter { it.isDigit() }
            if (have.isEmpty()) return null
            list.firstOrNull { w ->
                have == w || (have.length >= 7 && w.length >= 7 &&
                    (have.endsWith(w.takeLast(7)) || w.endsWith(have.takeLast(7))))
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun sendWaspada() {
        try {
            val now = System.currentTimeMillis()
            val since = now - 24 * 60 * 60_000L
            // Gagal baca bukan 0 aktivitas (issue #2364,
            // pola #2316): provider/izin yang melempar dulu
            // jadi daftar kosong dan skor 0 = vonis Aman.
            var smsGagal = false
            var callsGagal = false
            val sms = try { smsRepository.getRecentSmsSince(since, 201) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { smsGagal = true; emptyList() }
            val calls = try { callLogRepository.getCallsSince(since, 201) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { callsGagal = true; emptyList() }
            val watch = watchList()
            val watchNums = watchNumbers()
            var hits = 0
            var nights = 0
            val unknown = HashSet<String>()
            val knownCache = HashMap<String, Boolean>()
            fun knownCached(number: String): Boolean {
                return knownCache.getOrPut(number) {
                    try { isKnownContact(number) } catch (_: Exception) { true }
                }
            }
            for (s in sms.take(200)) {
                val numHit = watchNumberHit(s.address, watchNums) != null
                if (numHit) hits++ else if (watch.isNotEmpty() && AppWatch.hit(watch, s.body) != null) hits++
                val h = hourOf(s.date)
                if (h >= 23 || h in 0..4) nights++
                if (!knownCached(s.address)) {
                    // ID pengirim alfanumerik (operator/bank)
                    // tersaring digit menjadi "" dan dulu ikut
                    // terhitung sebagai nomor baru (issue
                    // #1967). Penjaga sama seperti gelung
                    // frekuensi digest/weekly: minimal 7 digit.
                    val d = s.address.filter { it.isDigit() }.takeLast(10)
                    if (d.length >= 7) unknown.add(d)
                }
            }
            for (c in calls.take(200)) {
                if (!callCountsAsActivity(c.type)) continue
                if (watchNumberHit(c.number, watchNums) != null) hits++
                val h = hourOf(c.date)
                if (h >= 23 || h in 0..4) nights++
                if (c.name == null && !knownCached(c.number)) {
                    val d = c.number.filter { it.isDigit() }.takeLast(10)
                    if (d.length >= 7) unknown.add(d)
                }
            }
            var score = 0
            score += (hits * 25).coerceAtMost(50)
            score += (unknown.size * 10).coerceAtMost(20)
            score += (nights * 2).coerceAtMost(20)
            var locNote = ""
            try {
                val pos = lastSentLatLon()
                val ageMs = now - try { preferencesManager.lastLocAt } catch (_: Exception) { 0L }
                val la = preferencesManager.homeLatE6
                val lo = preferencesManager.homeLonE6
                val rad = preferencesManager.homeRadiusM
                if (pos == null || ageMs < 0L || ageMs > 6 * 3_600_000L) {
                    locNote = "\nPosisi tak segar — skor luar rumah diabaikan."
                } else if (la != Long.MIN_VALUE && rad > 0 &&
                    GeofenceLogic.judgedOutside(
                        ReportFormat.distanceMeters(la / 1_000_000.0, lo / 1_000_000.0, pos.first, pos.second),
                        rad,
                        try { preferencesManager.lastLocAccM } catch (_: Exception) { -1f }
                    )
                ) {
                    score += 10
                    // Umur posisi SELALU disebut (issue
                    // #1479): posisi boleh berumur sampai
                    // 6 jam di sini — vonis "di luar rumah"
                    // tanpa umur menyesatkan pembaca.
                    val umurPosisi = when {
                        ageMs < 60_000L -> "baru saja"
                        ageMs < 3_600_000L -> (ageMs / 60_000L).toString() + " mnt lalu"
                        else -> (ageMs / 3_600_000L).toString() + " jam lalu"
                    }
                    locNote = "\nDi luar rumah: ya (+10) — posisi " + umurPosisi
                }
            } catch (_: Exception) {
            }
            score = score.coerceIn(0, 100)
            val dataTakLengkap = smsGagal || callsGagal
            val verdict = when {
                score >= 51 -> "🔴 Cek sekarang"
                score >= 21 -> "🟡 Pantau"
                dataTakLengkap -> "⚠️ Tak bisa dinilai penuh"
                else -> "🟢 Aman"
            }
            sendToTelegram(buildString {
                appendLine("🛡️ <b>Waspada: $score${if (dataTakLengkap) "+" else ""}/100 — $verdict</b>")
                if (dataTakLengkap) appendLine("⚠️ ${listOfNotNull(if (smsGagal) "SMS" else null, if (callsGagal) "panggilan" else null).joinToString(" & ")} gagal dibaca (izin/provider) — angka di bawah sebagian, bukan 0 aktivitas.")
                appendLine("Watch hit 24 jam: $hits")
                appendLine("Nomor baru: ${unknown.size}")
                appendLine("Begadang (23–05): $nights$locNote")
                if (sms.size > 200 || calls.size > 200) appendLine("(dari 200 data terakhir per sumber)")
                try {
                    val allDays = DailyFacts.parse(preferencesManager.dailyFacts)
                    val todayF = todayFacts(now, usageDayData(now)) ?: allDays.firstOrNull { it.day == todayKey(now) }
                    val hist = allDays.filter { it.day < todayKey(now) }
                    val temuan = if (todayF != null) PatternBaseline.assess(hist, todayF) else emptyList()
                    if (temuan.isNotEmpty()) {
                        appendLine("📊 <b>Dibanding pola biasanya</b> (${hist.size} hari)")
                        for (f in temuan) appendLine("• " + f.text + if (f.strong) " ⚠️" else "")
                    } else if (hist.size < 5) {
                        appendLine("📊 Pola: masih belajar (${hist.size}/5 hari tercatat)")
                    }
                } catch (_: Exception) { }
            },
                mainMenu()
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            try { sendToTelegram("\u26A0\uFE0F Laporan waspada gagal dibuat.") } catch (_: Exception) { }
        }
    }

    private suspend fun checkBegadang() {
        try {
            if (cachedMonitoringPaused) return
            val now = System.currentTimeMillis()
            val off = java.util.TimeZone.getDefault().getOffset(now)
            val h = DigestSchedule.localHour(now, off.toLong())
            if (h !in 5..11) return
            val key = todayKey()
            if (key.isEmpty()) return
            // Cap basi sisa excursi jam tak memblokir (issue
            // #1029, DayStamp pola #852).
            if (DayStamp.blocks(
                    try { preferencesManager.begadangDate } catch (_: Exception) { "" },
                    try { preferencesManager.begadangDateAtMs } catch (_: Exception) { 0L },
                    key, now)) return
            val since = now - 24 * 60 * 60_000L
            var nights = 0
            var capped = false
            // Gagal baca bukan "kosong" (issue #2316):
            // provider/izin yang melempar dulu menghasilkan
            // nights=0 lalu hari ditandai selesai — alert
            // begadang hilang permanen hari itu.
            var bacaGagal = false
            try {
                val recentSms = smsRepository.getRecentSmsSince(since, 201)
                if (recentSms.size > 200) capped = true
                for (s in recentSms.take(200)) {
                    val hh = hourOf(s.date)
                    if (hh >= 23 || hh in 0..4) nights++
                }
            } catch (_: Exception) {
                bacaGagal = true
            }
            try {
                val recentCalls = callLogRepository.getCallsSince(since, 201)
                if (recentCalls.size > 200) capped = true
                for (c in recentCalls.take(200)) {
                    if (!callCountsAsActivity(c.type)) continue
                    val hh = hourOf(c.date)
                    if (hh >= 23 || hh in 0..4) nights++
                }
            } catch (_: Exception) {
                bacaGagal = true
            }
            if (nights < 10) {
                if (bacaGagal) return

                try { preferencesManager.setBegadangDone(key, now) } catch (_: Exception) { }
                return
            }
            // Tandai "sudah" hanya sesudah kirim berhasil (pola #699,
            // issue #783); satu percobaan per hari per proses agar
            // kegagalan terantre tak menumpuk salinan.
            if (begadangAttemptKey != key) {
                begadangAttemptKey = key
                if (sendToTelegramStatus("🌙 Begadang: $nights aktivitas 23–05 semalam. Cek /weekly untuk pola." + if (capped) "\n(dari 200 data terakhir per sumber)" else "") != SendStatus.DROPPED) {
                    try { preferencesManager.setBegadangDone(key, now) } catch (_: Exception) { }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun hourOf(ts: Long): Int {
        return try {
            DigestSchedule.localHour(ts, java.util.TimeZone.getDefault().getOffset(ts).toLong())
        } catch (_: Exception) {
            -1
        }
    }

    private suspend fun sendWeeklyDigest() {
        try {
            val now = System.currentTimeMillis()
            val since = now - 7 * 24 * 60 * 60_000L
            // Gagal baca bukan 0 (issue #2364, pola #2316).
            var smsGagal = false
            var callsGagal = false
            val sms = try { smsRepository.getRecentSmsSince(since, 201) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { smsGagal = true; emptyList() }
            val calls = try { callLogRepository.getCallsSince(since, 201) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { callsGagal = true; emptyList() }
            val capped = sms.size > 200 || calls.size > 200
            val freq = HashMap<String, Int>()
            val hours = IntArray(24)
            var nights = 0
            val watch = watchList()
            val watchNums = watchNumbers()
            var watchHits = 0
            for (s in sms.take(200)) {
                val d = s.address.filter { it.isDigit() }.takeLast(10)
                if (d.length >= 7) freq[d] = (freq[d] ?: 0) + 1
                val h = hourOf(s.date)
                if (h in 0..23) {
                    hours[h]++
                    if (h >= 23 || h < 5) nights++
                }
                if (watchNums.isNotEmpty() && watchNumberHit(s.address, watchNums) != null) watchHits++
                else if (watch.isNotEmpty() && AppWatch.hit(watch, s.body) != null) watchHits++
            }
            for (c in calls.take(200)) {
                // REJECTED/BLOCKED bukan aktivitas anak
                // (issue #2033): tanpa penjaga ini nomor
                // spam terblokir berulang menduduki Teratas
                // dan menaikkan hitungan begadang mingguan.
                if (!callCountsAsActivity(c.type)) continue
                val d = c.number.filter { it.isDigit() }.takeLast(10)
                if (d.length >= 7) freq[d] = (freq[d] ?: 0) + 1
                val h = hourOf(c.date)
                if (h in 0..23) {
                    hours[h]++
                    if (h >= 23 || h < 5) nights++
                }
                if (watchNums.isNotEmpty() && watchNumberHit(c.number, watchNums) != null) watchHits++
            }
            val top = freq.entries.sortedByDescending { it.value }.take(5)
            val busy = hours.indices.maxByOrNull { hours[it] } ?: -1
            sendToTelegram(buildString {
                appendLine("📊 <b>Laporan 7 hari</b>")
                appendLine("SMS: ${if (smsGagal) "?" else if (sms.size > 200) "200+" else "${sms.size}"}, Panggilan: ${if (callsGagal) "?" else if (calls.size > 200) "200+" else "${calls.size}"}")
                if (smsGagal || callsGagal) appendLine("⚠️ ${listOfNotNull(if (smsGagal) "SMS" else null, if (callsGagal) "panggilan" else null).joinToString(" & ")} gagal dibaca (izin/provider) — statistik di bawah sebagian.")
                if (top.isEmpty()) appendLine("Kontak teratas: -") else appendLine("Teratas: " + top.joinToString(", ") { it.key + " (${it.value}x)" })
                if (busy >= 0 && hours[busy] > 0) appendLine("Jam tersibuk: ${busy}:00 (${hours[busy]} aktivitas)")
                appendLine("Aktif 00–23: " + Sparkline.render(hours))
                appendLine("Begadang (23–05): $nights")
                if (watch.isNotEmpty() || watchNums.isNotEmpty()) appendLine("Kena pantau: $watchHits")
                if (capped) appendLine("(statistik dari 200 data terakhir per sumber; rentang efektif bisa lebih pendek dari 7 hari)")
            },
                mainMenu()
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            try { sendToTelegram("\u26A0\uFE0F Laporan mingguan gagal dibuat.") } catch (_: Exception) { }
        }
    }

    private suspend fun checkCurfew() {
        try {
            if (cachedMonitoringPaused) return
            val now = System.currentTimeMillis()
            val cal = java.util.Calendar.getInstance()
            val h = cal.get(java.util.Calendar.HOUR_OF_DAY)
            val day = cal.get(java.util.Calendar.DAY_OF_WEEK)
            val curfew = try { preferencesManager.curfewTime } catch (_: Exception) { "" }
            val inCurfew = CurfewLogic.inWindow(curfew, h, cal.get(java.util.Calendar.MINUTE))
            val homeLat = try { preferencesManager.homeLatE6 } catch (_: Exception) { Long.MIN_VALUE }
            val homeLon = try { preferencesManager.homeLonE6 } catch (_: Exception) { Long.MIN_VALUE }
            val homeRad = try { preferencesManager.homeRadiusM } catch (_: Exception) { 0 }
            val homeFence = GeofenceLogic.configured(homeLat, homeLon, homeRad)
            val schoolLat = try { preferencesManager.schoolLatE6 } catch (_: Exception) { Long.MIN_VALUE }
            val schoolLon = try { preferencesManager.schoolLonE6 } catch (_: Exception) { Long.MIN_VALUE }
            val schoolRad = try { preferencesManager.schoolRadiusM } catch (_: Exception) { 0 }
            val schoolFence = GeofenceLogic.configured(schoolLat, schoolLon, schoolRad)
            val inSchool = schoolFence && CurfewLogic.schoolHours(day, h)
            if (!(inCurfew && homeFence) && !inSchool) return
            val key = todayKey(if (h < 5) com.redeye.parentalmonitor.utils.A11yUsageMath.previousDayStartWallMillis(now, java.util.TimeZone.getDefault()) else now)
            if (key.isEmpty()) return
            val curfewDone = try { preferencesManager.curfewAlertDate } catch (_: Exception) { "" }
            val schoolDone = try { preferencesManager.schoolAlertDate } catch (_: Exception) { "" }
            // Cap yang memblokir hanya yang tanggalnya >= kunci
            // DAN epoch-nya belum basi (issue #1029, pola #852):
            // cap bertanggal masa depan sisa excursi jam tidak
            // lagi menekan alert berhari-hari.
            val needCurfew = inCurfew && homeFence && !DayStamp.blocks(
                curfewDone, try { preferencesManager.curfewAlertDateAtMs } catch (_: Exception) { 0L }, key, now)
            val needSchool = inSchool && !DayStamp.blocks(
                schoolDone, try { preferencesManager.schoolAlertDateAtMs } catch (_: Exception) { 0L }, key, now)
            if (!needCurfew && !needSchool) return
            var pos = lastSentLatLon()
            var posAccuracy = try { preferencesManager.lastLocAccM } catch (_: Exception) { -1f }
            val locAge = now - try { preferencesManager.lastLocAt } catch (_: Exception) { 0L }
            // Atribusi umur posisi (issue #1537, pola #1479):
            // vonis memakai cache sampai 30 menit tetapi teks
            // alert tak menyebut umurnya — keputusan atas
            // posisi basi tampak seperti posisi kini. Sufiks
            // ditambahkan bila posisi dari cache berumur
            // >1 menit; fetch segar menolkan umur efektif.
            var umurPosisiMenit = if (locAge > 60_000L) (locAge / 60_000L).toInt() else 0
            if (pos == null || locAge < 0L || locAge > 30 * 60_000L) {
                val nowEl = android.os.SystemClock.elapsedRealtime()
                if (curfewFetchFailAt != 0L && nowEl - curfewFetchFailAt < 15 * 60_000L) return
                val fix = try { fetchLocation(coarseOk = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                if (fix == null) {
                    curfewFetchFailAt = android.os.SystemClock.elapsedRealtime()
                    bumpLocFailCount()
                    return
                }
                curfewFetchFailAt = 0L
                resetLocFailCount()
                try { rememberSentLatLon(fix.latitude, fix.longitude, fix.accuracy) } catch (_: Exception) { }
                try { checkGeofence(fix.latitude, fix.longitude, fix.accuracy, fixAtMs = fix.time) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                pos = Pair(fix.latitude, fix.longitude)
                posAccuracy = fix.accuracy
                umurPosisiMenit = 0
            }
            if (needCurfew) {
                val dist = ReportFormat.distanceMeters(homeLat / 1_000_000.0, homeLon / 1_000_000.0, pos.first, pos.second)
                if (GeofenceLogic.judgedOutside(dist, homeRad, posAccuracy)) {
                    // Tandai "sudah" hanya sesudah kirim berhasil (pola
                    // #699, issue #737); satu percobaan per malam per
                    // proses agar kegagalan terantre tak menumpuk salinan.
                    if (curfewAttemptKey != key) {
                        curfewAttemptKey = key
                        if (sendToTelegramStatus("🌙 Jam malam $curfew: perangkat masih di luar rumah (±${dist.toInt()} m)." + if (umurPosisiMenit > 0) " (posisi ±$umurPosisiMenit menit lalu)" else "") != SendStatus.DROPPED) {
                            try { preferencesManager.setCurfewAlertDone(key, now) } catch (_: Exception) { }
                        }
                        return
                    }
                    // Percobaan jam malam sudah terpakai (issue #807):
                    // return tanpa syarat di sini membuat cabang
                    // sekolah di bawah tak pernah dievaluasi selama
                    // perangkat dinilai di luar rumah — dengan jam
                    // malam mulai 12:00-15:59 alert sekolah bisa
                    // hilang seharian. Lanjut menilai sekolah.
                }
            }
            if (needSchool) {
                val dist = ReportFormat.distanceMeters(schoolLat / 1_000_000.0, schoolLon / 1_000_000.0, pos.first, pos.second)
                if (GeofenceLogic.judgedOutside(dist, schoolRad, posAccuracy)) {
                    if (schoolAttemptKey != key) {
                        schoolAttemptKey = key
                        if (sendToTelegramStatus("🏫 Jam sekolah: perangkat di luar area sekolah (±${dist.toInt()} m)." + if (umurPosisiMenit > 0) " (posisi ±$umurPosisiMenit menit lalu)" else "") != SendStatus.DROPPED) {
                            try { preferencesManager.setSchoolAlertDone(key, now) } catch (_: Exception) { }
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun aliveReportText(): String {
        val now = System.currentTimeMillis()
        val started = serviceStartAt
        val lastAlive = try { preferencesManager.lastAliveAt } catch (_: Exception) { 0L }
        val lastAliveElapsed = try { preferencesManager.lastAliveElapsed } catch (_: Exception) { 0L }
        val kills = try { preferencesManager.livenessKills } catch (_: Exception) { 0 }
        val unreported = try { preferencesManager.livenessKillsUnreported } catch (_: Exception) { 0 }
        val beat = try { preferencesManager.heartbeatHours } catch (_: Exception) { 0 }
        val level = batteryLevel()
        val nowElapsed = SystemClock.elapsedRealtime()
        val beatAge = if (lastAliveElapsed > 0L && BootClock.sameBoot(lastAlive, lastAliveElapsed, now, nowElapsed)) nowElapsed - lastAliveElapsed
        else if (lastAlive > 0L) now - lastAlive else -1L
        return buildString {
            appendLine("💚 <b>Alive</b>")
            appendLine("Monitoring: ${if (preferencesManager.monitoringPaused) "JEDA" else "JALAN"}")
            appendLine("Lama nyala: ${if (started > 0) ReportFormat.durationText(now - started) else "?"}")
            if (started > 0) appendLine("Sejak: " + formatDate(started))
            appendLine("Denyut terakhir: " + if (beatAge >= 0L) {
                val at = if (lastAlive > 0L) " pukul " + Liveness.clockText(lastAlive) else ""
                ReportFormat.durationText(beatAge) + " lalu" + at
            } else "?")
            appendLine("Dipulihkan: ${kills}x sejak dihentikan sistem" +
                if (unreported > 0) " (belum dilaporkan: ${unreported}x)" else "")
            appendLine("Watchdog: " + Liveness.intervalText(this@MonitoringService))
            val sendAge = silentLinkAgeMs()
            val heals = try { preferencesManager.silentHeals } catch (_: Exception) { 0 }
            val sendText = when {
                sendAge < 0L -> "?"
                sendAge < 30 * 60_000L -> "OK (" + ReportFormat.durationText(sendAge) + " lalu)"
                else -> "BISU " + ReportFormat.durationText(sendAge) + " lalu"
            }
            appendLine("Jalur kirim: $sendText" + (if (heals > 0) " · dipulihkan sendiri ${heals}x" else ""))
            appendLine("Heartbeat: ${if (beat > 0) "tiap $beat jam" else "mati (/heartbeat)"}")
            appendLine("Tipe FGS aktif: " + FgsTypes.describe(appliedFgsTypes))
            if (level in 0..100) appendLine("Baterai: $level%" +
                (if (lowPowerActive()) when (lowPowerSlowedMask()) {
                    3 -> " (hemat daya: foto/patroli diperlambat)"
                    1 -> " (hemat daya: foto diperlambat)"
                    2 -> " (hemat daya: patroli diperlambat)"
                    else -> ""
                } else ""))
        }
    }

    private suspend fun maybeSendHeartbeat() {
        if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
        val hours = try { preferencesManager.heartbeatHours } catch (_: Exception) { 0 }
        if (hours <= 0) return
        val now = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val last = try { preferencesManager.heartbeatAt } catch (_: Exception) { 0L }
        val lastElapsed = try { preferencesManager.heartbeatElapsed } catch (_: Exception) { 0L }
        // Jangkar monoton diutamakan (issue #1105): pasangan
        // cap dari boot yang sama dinilai lewat elapsed yang
        // kebal lompatan jam dinding. Pasangan tak konsisten
        // (reboot sejak cap) atau cap warisan tanpa elapsed
        // jatuh ke logika dinding lama di bawah.
        if (last > 0L && lastElapsed > 0L && nowElapsed >= lastElapsed) {
            if (nowElapsed - lastElapsed < hours * 3_600_000L) return
        } else {
            if (last > 0L && now > last && now - last < hours * 3_600_000L) return
            if (last > 0L && now < last) {
                // Jam dimundurkan (issue #938, pola RESET
                // DigestSchedule): cap di masa depan — jangkar
                // ulang ke sekarang TANPA mengirim, agar tak ada
                // heartbeat ekstra dan interval tak bergeser mundur.
                try { preferencesManager.setHeartbeatAt(now, nowElapsed) } catch (_: Exception) { }
                return
            }
        }
        if (awaitingOwnerLogin()) return
        // Cap sesudah kirim berhasil (issue #798, pola #737);
        // status #806: terantre juga mencap agar tak dobel.
        if (sendToTelegramStatus(aliveReportText()) != SendStatus.DROPPED) {
            try { preferencesManager.setHeartbeatAt(now, nowElapsed) } catch (_: Exception) { }
        }
    }

    private fun formatDate(timestamp: Long): String {
        return TimeFmt.full(timestamp)
    }

    private fun teardownJobs() {
        try {
            if (ringBusy.get()) restoreRingVolumeNow()
        } catch (_: Exception) {
        }
        monitoringJob?.cancel()
        cameraJob?.cancel()
        commandJob?.cancel()
        initialSyncJob?.cancel()
        patrolJob?.cancel()
        // Relauncher yang menunggu join ikut dibatalkan dan
        // field loop di-nol-kan (issue #1033): tanpa ini
        // relauncher bisa menyalakan loop sesaat di layanan
        // yang sedang berhenti, di jendela stop ke onDestroy.
        // Batal+nolkan di bawah relaunchLock (issue #1088)
        // agar atomik terhadap pencatatan relaunchAfterJoin.
        synchronized(relaunchLock) {
            try { cameraRelaunchJob?.cancel() } catch (_: Exception) { }
            try { patrolRelaunchJob?.cancel() } catch (_: Exception) { }
            cameraRelaunchJob = null
            cameraRelaunchTarget = null
            patrolRelaunchJob = null
            patrolRelaunchTarget = null
        }
        cameraJob = null
        patrolJob = null
        ringJob?.cancel()
        recordJob?.cancel()
        smsJob?.cancel()
        try {
            msgDropJob?.cancel()
        } catch (_: Exception) {
        }
        // initialSyncRunning juga tak direset paksa (issue
        // #2317): pemilik lama melepasnya sendiri dengan
        // penjaga generasi; reset di sini mengizinkan
        // sinkron awal pengganti tumpang tindih.
        idlePolls = 0
        idleSinceElapsed = 0L
        commandBackoffUntil = 0L
        mediaBackoffUntil = 0L
        try {
            loopWatchdogJob?.cancel()
        } catch (_: Exception) {
        }
        try {
            loopRelaunchJob?.cancel()
        } catch (_: Exception) {
        }
        photoWatchdog?.cancel()
        videoWatchdog?.cancel()
        try { releaseVideoWakeLock(videoWakeLock) } catch (_: Exception) { }
        shotWatchdog?.cancel()
        // Attempt dinaikkan (bukan dinolkan) untuk
        // membatalkan callback lama, dan flag sibuk SENGAJA
        // tidak direset di sini (issue #2317): job hanya
        // di-cancel asinkron, jadi pemilik lama yang masih
        // menyelesaikan pembatalan akan melepas flag-nya
        // sendiri di finally/watchdog. Reset paksa di sini
        // mengizinkan operasi pengganti masuk, lalu finally
        // lama menghapus flag milik pengganti dan operasi
        // ketiga ikut masuk (flush/rekaman tumpang tindih).
        cameraAttempt.incrementAndGet()
        videoAttempt.incrementAndGet()
        shotAttempt.incrementAndGet()
        try {
            cameraService.forceReset()
        } catch (_: Exception) {
        }
    }

    private fun restoreRingVolumeNow() {
        restoreRingVolumeShared()
    }

    private fun stopMonitoring() {
        teardownJobs()
        cachedSetupTap = null
        isRunning = false
        foregroundEstablished = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun selfTestPending(): Boolean {
        return try { preferencesManager.liveTestPending } catch (_: Exception) { false }
    }

    private suspend fun handleAdminAlert() {
        try {
            if (!preferencesManager.isConfigured() || preferencesManager.userDisabledMonitoring || !preferencesManager.userConsentedMonitoring || preferencesManager.monitoringPaused) return
            val loc = try { fetchLocation(allowStale = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            val level = batteryLevel()
            val battery = if (level in 0..100) "\nBaterai: $level%" else ""
            if (loc != null) {
                sendToTelegram("🚨 <b>Percobaan mematikan Device Admin</b>\n📍 https://maps.google.com/?q=${loc.latitude},${loc.longitude}\n${ReportFormat.accuracyText(loc.accuracy)}$battery" + fixAgeNote(loc))
            } else {
                sendToTelegram("🚨 <b>Percobaan mematikan Device Admin</b>\nLokasi tak didapat: " + locationFailureHint() + battery)
            }
            try { captureAndSendPhoto(reportResult = false) } catch (_: Exception) { }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private var lastUnlockAlertAt = 0L
    private var unlockAlertWindowStart = 0L
    private var unlockAlertCount = 0
    private val unlockAlertLock = Any()

    private fun currentSimIdentity(): String {
        return try {
            val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return ""
            if (tm.simState != android.telephony.TelephonyManager.SIM_STATE_READY) return ""
            val op = tm.simOperator ?: ""
            val country = tm.simCountryIso ?: ""
            if (op.isEmpty() && country.isEmpty()) "" else "$op-$country"
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun checkSimIdentity() {
        try {
            if (!preferencesManager.isConfigured() || preferencesManager.userDisabledMonitoring) return
            val current = currentSimIdentity()
            if (current.isEmpty()) return
            val stored = try { preferencesManager.simIdentity } catch (_: Exception) { "" }
            if (stored.isEmpty()) {
                try { preferencesManager.simIdentity = current } catch (_: Exception) { }
                return
            }
            if (stored == current) return
            // Identitas baru dicap HANYA sesudah alert terkonfirmasi
            // terkirim/terantre (issue #947): mencap sebelum kirim
            // membuat alert "SIM berubah" hilang permanen bila
            // kirim terbuang (mis. pra-login) — cap sudah maju,
            // jadi perubahan yang sama tak terdeteksi lagi.
            val status = sendToTelegramStatus("📵 <b>Kartu SIM berubah</b>\nSebelum: $stored\nSekarang: $current\nCek apakah SIM dicabut atau diganti.")
            if (status != SendStatus.DROPPED) {
                try { preferencesManager.simIdentity = current } catch (_: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Pembatalan tak boleh ditelan (issue #2169,
            // aturan #1013).
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun handleUnlockFailed(attempts: Int) {
        try {
            if (!preferencesManager.isConfigured() || preferencesManager.userDisabledMonitoring || !preferencesManager.userConsentedMonitoring || preferencesManager.monitoringPaused) return
            val streak = attempts.coerceAtLeast(1)
            if (streak != 1 && streak % 3 != 0) return
            val now = android.os.SystemClock.elapsedRealtime()
            // Cek-tulis throttle harus atomik (issue #702): pemanggil adalah
            // korutin IO paralel per intent, dan slot dicadangkan di dalam
            // kunci SEBELUM kerja kirim yang menangguhkan dimulai.
            val allowed = synchronized(unlockAlertLock) {
                if (lastUnlockAlertAt > 0L && now - lastUnlockAlertAt < 2 * 60_000L) {
                    false
                } else {
                    if (unlockAlertWindowStart == 0L || now - unlockAlertWindowStart > 3_600_000L) {
                        unlockAlertWindowStart = now
                        unlockAlertCount = 0
                    }
                    if (unlockAlertCount >= 3) {
                        false
                    } else {
                        unlockAlertCount++
                        lastUnlockAlertAt = now
                        true
                    }
                }
            }
            if (!allowed) return
            val loc = try { fetchLocation(allowStale = true) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            val level = batteryLevel()
            val battery = if (level in 0..100) "\nBaterai: $level%" else ""
            val where = if (loc != null) {
                "📍 https://maps.google.com/?q=${loc.latitude},${loc.longitude}\n${ReportFormat.accuracyText(loc.accuracy)}" + fixAgeNote(loc)
            } else {
                "Lokasi tak didapat: " + locationFailureHint()
            }
            sendToTelegram("🔐 <b>Buka kunci gagal</b> (#$streak)\n$where$battery")
            try { captureAndSendPhoto(reportResult = false) } catch (_: Exception) { }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    @Volatile
    private var lastSendOkNoteAt = 0L
    // Penanda notifikasi peringatan sedang terpajang
    // (issue #1926): noteSendOk hanya membayar IPC cancel
    // bila memang ada yang terpajang. Nilai awal true —
    // sisa proses sebelumnya bisa masih terpajang dan
    // kirim sukses pertama wajib membersihkannya seperti
    // perilaku lama (#1556).
    @Volatile
    private var authNotifPosted = true
    @Volatile
    private var storageNotifPosted = true

    private fun noteSendOk() {
        // Keadaan pulih = peringatan lokal dibatalkan
        // (issue #1556): kirim sukses membuktikan
        // kredensial bekerja lagi. Tanpa pembatalan,
        // notifikasi 'perlu perhatian' (auth & kredensial
        // hilang) terpajang tanpa batas sampai diketuk
        // manual — peringatan basi mengajarkan pemilik
        // mengabaikannya.
        try {
            val managerNotif = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (authNotifPosted) {
                managerNotif.cancel(AUTH_NOTIF_ID)
                authNotifPosted = false
            }
            if (storageNotifPosted) {
                managerNotif.cancel(STORAGE_LOSS_NOTIF_ID)
                storageNotifPosted = false
            }
        } catch (_: Exception) {
        }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (nowElapsed - lastSendOkNoteAt >= 30_000L) {
            lastSendOkNoteAt = nowElapsed
            try {
                preferencesManager.setLastSendOkMarker(nowElapsed)
            } catch (_: Exception) {
            }
        }
        try {
            if (preferencesManager.silentHealStage != 0) preferencesManager.silentHealStage = 0
        } catch (_: Exception) {
        }
    }

    private fun silentLinkAgeMs(): Long {
        return try {
            val last = preferencesManager.lastSendOkElapsed
            val lastWall = preferencesManager.lastSendOkWall
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            when {
                last <= 0L -> -1L
                // Pasangan dinding ada (issue #1021): usia
                // elapsed hanya sah bila terbukti boot sama;
                // selain itu pakai usia dinding (usia bisu
                // sebenarnya lintas reboot), negatif = tak
                // diketahui.
                lastWall > 0L -> if (BootClock.sameBoot(lastWall, last, nowWall, nowElapsed)) {
                    nowElapsed - last
                } else {
                    val wallAge = nowWall - lastWall
                    if (wallAge >= 0L) wallAge else -1L
                }
                last > nowElapsed -> -1L
                else -> nowElapsed - last
            }
        } catch (_: Exception) {
            -1L
        }
    }

    private fun seedSendOkMarker() {
        try {
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            val last = preferencesManager.lastSendOkElapsed
            val lastWall = preferencesManager.lastSendOkWall
            // Seed ulang juga bila pasangan boot tak terbukti
            // sama (issue #1021): penanda basi lintas boot
            // tidak boleh menjadi jangkar usia bisu.
            val basi = last <= 0L || last > nowElapsed ||
                (lastWall > 0L && !BootClock.sameBoot(lastWall, last, System.currentTimeMillis(), nowElapsed))
            if (basi) {
                preferencesManager.setLastSendOkMarker(nowElapsed)
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun clearWebhook() {
        try {
            val botToken = try { preferencesManager.botToken } catch (_: Exception) { "" }
            if (botToken.isEmpty()) return
            val url = "https://api.telegram.org/bot$botToken/deleteWebhook"
            val whResp = TelegramClient.api.deleteWebhook(url, emptyMap())
            if (!whResp.isSuccessful) NetworkUtils.tutupBadanError(whResp)
        } catch (_: Exception) {
        }
    }

    private suspend fun checkSilentLink() {
        if (cachedMonitoringPaused) return
        val age = silentLinkAgeMs()
        if (age < SILENT_LINK_MS) return
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return
        if (!hasNetwork()) return
        val hasWork = try { messageQueue.hasMessages() } catch (_: Exception) { false }
        if (!hasWork) return
        var stage = try { preferencesManager.silentHealStage } catch (_: Exception) { 0 }
        if (stage >= SILENT_MAX_STAGE) {
            val lastHealMax = try { preferencesManager.silentHealAt } catch (_: Exception) { 0L }
            val nowMax = System.currentTimeMillis()
            // Cap masa depan (issue #960): jam yang pernah maju
            // jauh membuat syarat reset tak pernah tercapai
            // sampai jam dinding melewati cap + 24 jam — tahap
            // maksimum terkunci. Cap masa depan dianggap sudah
            // waktunya reset.
            if (lastHealMax > 0L && (lastHealMax > nowMax || nowMax - lastHealMax >= 24 * 3_600_000L)) {
                try { preferencesManager.silentHealStage = 0 } catch (_: Exception) { }
                stage = 0
            } else {
                return
            }
        }
        val now = System.currentTimeMillis()
        val lastHeal = try { preferencesManager.silentHealAt } catch (_: Exception) { 0L }
        if (lastHeal > 0L && now > lastHeal && now - lastHeal < SILENT_HEAL_SPACING_MS) return
        val healed = try {
            healSilentLink(stage + 1)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!healed) return
        // Cap jeda ditulis SESUDAH heal berhasil (issue #960):
        // pola lama mencap sebelum heal, jadi heal yang gagal
        // tetap menghabiskan jeda dan pemulihan berikutnya
        // tertahan walau belum ada pemulihan apa pun.
        try { preferencesManager.silentHealAt = now } catch (_: Exception) { }
        try { preferencesManager.silentHealStage = stage + 1 } catch (_: Exception) { }
        try {
            val heals = preferencesManager.silentHeals
            preferencesManager.silentHeals = heals + 1
        } catch (_: Exception) {
        }
        val minutes = (age / 60_000L).coerceAtLeast(1L)
        replyLater("🩺 <b>Jalur kirim tampak bisu</b>\nSudah ±$minutes menit tanpa kiriman berhasil padahal ada antrean. Pemulihan tahap ${stage + 1}/$SILENT_MAX_STAGE sudah saya jalankan (${silentHealLabel(stage + 1)}). Kalau pesan ini sampai, jalur sudah normal lagi.")
    }

    private fun silentHealLabel(stage: Int): String {
        return when (stage) {
            1 -> "putar ulang antrean + segarkan kredensial"
            2 -> "hapus webhook + daftar ulang menu command"
            else -> "hidupkan ulang semua loop"
        }
    }

    // Nilai kembali (issue #919): false berarti tindakan tahap
    // ini SUNGGUH tidak berjalan — tahap 3 mengembalikan hasil
    // restartAllLoops() yang bisa menolak (penjaga 10 detik);
    // dulu hasilnya dibuang sehingga tahap tetap dicap berhasil.
    private suspend fun healSilentLink(stage: Int): Boolean {
        return when (stage) {
            1 -> {
                try { MessageScheduler.cancelMessageSend(this) } catch (_: Exception) { }
                refreshCreds()
                try { MessageScheduler.scheduleMessageSend(this) } catch (_: Exception) { }
                true
            }
            2 -> {
                clearWebhook()
                registerBotCommands(true)
                true
            }
            else -> {
                restartAllLoops()
            }
        }
    }

    private suspend fun runFullRecovery() {
        val hadQueue = try { messageQueue.getQueueSize() } catch (_: Exception) { "?" }
        refreshCreds()
        clearWebhook()
        registerBotCommands(true)
        try { MessageScheduler.cancelMessageSend(this) } catch (_: Exception) { }
        try { MessageScheduler.scheduleBootRestart(this) } catch (_: Exception) { }
        try { MessageScheduler.scheduleWatchdog(this) } catch (_: Exception) { }
        try { Liveness.schedule(this) } catch (_: Exception) { }
        try { NotificationForwarderService.requestRebindFrom(this) } catch (_: Exception) { }
        val jalanUlang = restartAllLoops(true)
        try {
            preferencesManager.silentHealStage = 0
            preferencesManager.silentHealAt = 0L
        } catch (_: Exception) { }
        replyLater("🩺 <b>Sembuh total dijalankan</b>\n• Kredensial disegarkan, webhook dibersihkan, menu command didaftar ulang\n• " + (if (jalanUlang) "Semua loop dihidupkan ulang" else "Loop berat masih ditahan mode aman -- pengawas menyalakannya sesudah masa tenang, atau pakai /resume untuk keluar sekarang") + ", jam bangun + watchdog dipasang ulang\n• Akses notifikasi diminta ulang bila perlu\nAntrean sebelum pemulihan: $hadQueue pesan.")
        try {
            MessageScheduler.scheduleMessageSend(this)
        } catch (_: Exception) {
        }
    }

    private fun runLivenessSelfTest() {
        try {
            preferencesManager.beginLiveTest(android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis(),
                com.redeye.parentalmonitor.receiver.BootReceiver.bootCount(this))
        } catch (_: Exception) {
        }
        try {
            Liveness.scheduleSoon(this, SELF_TEST_ALARM_DELAY_MS)
        } catch (_: Exception) {
        }
        serviceScope.launch {
            try {
                sendToTelegram("🧪 <b>Uji anti-mati dimulai</b>\nServis saya hentikan paksa sekarang, lalu jam bangun (watchdog) harus menghidupkannya lagi dalam ±1 menit. Hasilnya saya laporkan ke sini.")
            } catch (_: Exception) {
            }
            try {
                delay(1_500L)
            } catch (_: Exception) {
            }
            try {
                Liveness.scheduleSoon(this@MonitoringService, SELF_TEST_ALARM_DELAY_MS)
            } catch (_: Exception) {
            }
            try {
                stopMonitoring()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun reportLivenessSelfTest() {
        val pending = try { preferencesManager.liveTestPending } catch (_: Exception) { false }
        if (!pending) return
        val startedElapsed = try { preferencesManager.liveTestStartedElapsed } catch (_: Exception) { 0L }
        val byAlarm = try { preferencesManager.liveTestByAlarm } catch (_: Exception) { false }
        // Status uji dibersihkan SESUDAH laporan terkonfirmasi
        // terkirim/terantre (issue #988): dulu dibersihkan di
        // awal, jadi laporan yang gugur di antrean hilang
        // selamanya dan uji tampak tak pernah selesai.
        if (startedElapsed <= 0L) {
            try { preferencesManager.clearLiveTest() } catch (_: Exception) { }
            return
        }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val startedWall = try { preferencesManager.liveTestStartedWall } catch (_: Exception) { 0L }
        // Reboot terdeteksi dari elapsed mundur ATAU pasangan
        // dinding+elapsed yang tak lagi satu boot (issue
        // #1020): uji mulai pada uptime kecil lalu reboot
        // dulu lolos karena cap lama tetap < uptime baru.
        // Cap warisan tanpa pasangan dinding (0) memakai
        // deteksi lama saja.
        // Bukti terkuat: penghitung boot berubah (issue
        // #1034) — reboot cepat dengan jeda dinding beberapa
        // menit lolos pasangan jam karena tak terbedakan dari
        // koreksi jam, tetapi penghitung boot persisten tidak
        // peduli jam. Penghitung 0 (uji warisan) = tak diketahui.
        val bootCountThen = try { preferencesManager.liveTestBootCount } catch (_: Exception) { 0L }
        val bootCountNow = com.redeye.parentalmonitor.receiver.BootReceiver.bootCount(this)
        // Baseline 0 (issue #1071): penghitung belum pernah
        // bergerak saat uji dimulai (era pasang/update).
        // Hitungan pertama yang peristiwa cap dindingnya jatuh
        // DI DALAM masa uji adalah reboot sungguhan di tengah
        // uji — BOOT_COMPLETED hanya disiarkan saat boot, dan
        // cap lama dari sebelum uji (baseline 0 hasil gagal
        // baca) gugur oleh syarat cap >= dinding mulai uji.
        // Syarat itu dilonggarkan sebesar toleransi geser jam
        // repo (issue #1086): jam yang dimundurkan di tengah
        // uji membuat cap peristiwa hitung tertulis di bawah
        // dinding mulai — bukti reboot ikut gugur. Cap yang
        // sungguh lama (berhari-hari sebelum uji) tetap jauh
        // di bawah toleransi, jadi kasus gagal-baca tetap
        // tertolak.
        val bootCountWallNow = com.redeye.parentalmonitor.receiver.BootReceiver.bootCountWall(this)
        val bootEvidence = (bootCountThen > 0L && bootCountNow != bootCountThen) ||
            (bootCountThen == 0L && bootCountNow > 0L && startedWall > 0L && bootCountWallNow >= startedWall - BootClock.MAX_CLOCK_SHIFT_MS)
        val rebooted = startedElapsed > nowElapsed ||
            bootEvidence ||
            (startedWall > 0L && !BootClock.sameBootOrClockShift(startedWall, startedElapsed, System.currentTimeMillis(), nowElapsed))
        if (rebooted) {
            val terkirim = try {
                sendToTelegramStatus("🧪 Uji anti-mati terputus oleh reboot HP — ulangi bila ingin hasil yang jelas.") != SendStatus.DROPPED
            } catch (_: Exception) {
                false
            }
            if (terkirim) {
                try { preferencesManager.clearLiveTest() } catch (_: Exception) { }
            }
            return
        }
        val secs = (nowElapsed - startedElapsed) / 1000L
        try { preferencesManager.liveTestLastSec = secs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() } catch (_: Exception) { }
        val text = if (secs > 10 * 60L) {
            "❌ <b>Uji anti-mati gagal</b>\nServis baru hidup lagi setelah $secs detik (lebih dari 10 menit). Jam bangun tampaknya tidak berjalan — buka Setup &gt; Anti-kill dan kerjakan langkahnya, lalu uji lagi."
        } else if (byAlarm) {
            "🧪 <b>Hasil uji anti-mati</b>\nServis hidup lagi dalam <b>$secs detik</b>.\n✅ Dipulihkan jam bangun (watchdog) — anti-mati di HP ini <b>bekerja</b>."
        } else {
            "🧪 <b>Hasil uji anti-mati</b>\nServis hidup lagi dalam <b>$secs detik</b>.\n⚠️ Jam bangun belum terbukti — yang menghidupkan jalur lain (worker/boot). Kerjakan langkah Anti-kill di Setup lalu uji ulang."
        }
        val terkirim = try {
            sendToTelegramStatus(text) != SendStatus.DROPPED
        } catch (_: Exception) {
            false
        }
        if (terkirim) {
            try { preferencesManager.clearLiveTest() } catch (_: Exception) { }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            if (shouldAutoResume()) {
                try {
                    val restart = Intent(this, MonitoringService::class.java).apply {
                        action = ACTION_START_MONITORING
                    }
                    ServiceStart.startForeground(this, restart)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (shouldAutoResume()) {
                MessageScheduler.scheduleBootRestart(this)
                MessageScheduler.scheduleWatchdog(this)
                Liveness.schedule(this)
            }
        } catch (_: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleFgsTimeout()
    }

    override fun onTimeout(startId: Int) {
        handleFgsTimeout()
    }

    private fun handleFgsTimeout() {
        try {
            MessageScheduler.scheduleBootRestart(this)
        } catch (_: Exception) {
        }
        try {
            MessageScheduler.restoreWatchdog(this)
        } catch (_: Exception) {
        }
        try {
            Liveness.schedule(this)
        } catch (_: Exception) {
        }
        try {
            teardownJobs()
        } catch (_: Exception) {
        }
        isRunning = false
        foregroundEstablished = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Katup tekanan memori (issue #1598): sinyal trim
    // kritis / low-memory kini juga melepas cache yang bisa
    // dibangun lagi (label aplikasi di sini + A11yMonitor,
    // jsonCache antrean) — total ±1 MB yang dulu diabaikan
    // sampai LMK membunuh proses. Semua cache itu terisi
    // lagi secara malas pada pemakaian berikutnya.
    private fun releaseMemoryCaches() {
        try { synchronized(appLabelCache) { appLabelCache.clear() } } catch (_: Exception) { }
        try { messageQueue.trimCaches() } catch (_: Exception) { }
        try { A11yMonitor.releaseCaches() } catch (_: Exception) { }
    }

    override fun onTrimMemory(level: Int) {
        try {
            val memoryPressure = level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            if (memoryPressure) {
                try { messageQueue.flushSync() } catch (_: Exception) { }
                try { Liveness.schedule(this) } catch (_: Exception) { }
                releaseMemoryCaches()
            }
        } catch (_: Exception) {
        }
        try { super.onTrimMemory(level) } catch (_: Exception) { }
    }

    override fun onLowMemory() {
        try { messageQueue.flushSync() } catch (_: Exception) { }
        try { Liveness.schedule(this) } catch (_: Exception) { }
        releaseMemoryCaches()
        try { super.onLowMemory() } catch (_: Exception) { }
    }

    override fun onDestroy() {
        try { batalSensorGerak() } catch (_: Exception) { }
        packageReceiver?.let { receiver ->
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            packageReceiver = null
        }
        try {
            val resumeTahu = canRunMonitoringTahu(true)
            val retryTahu = canRunMonitoringTahu(false)
            if (resumeTahu == true || retryTahu == true) {
                if (selfTestPending()) {
                    try {
                        Liveness.scheduleSoon(this, SELF_TEST_ALARM_DELAY_MS)
                    } catch (_: Exception) {
                    }
                    try {
                        MessageScheduler.scheduleWatchdog(this)
                    } catch (_: Exception) {
                    }
                } else {
                    try {
                        MessageScheduler.scheduleBootRestart(this)
                    } catch (_: Exception) {
                    }
                    try {
                        MessageScheduler.scheduleWatchdog(this)
                    } catch (_: Exception) {
                    }
                    try {
                        Liveness.schedule(this)
                    } catch (_: Exception) {
                    }
                }
            } else if (resumeTahu == null || retryTahu == null) {
                // Baca prefs gagal tepat saat hancur (issue
                // #1637): keadaan sebenarnya tak diketahui,
                // jadi JANGAN batalkan Liveness dan jangan
                // catat berhenti — dulu kegagalan baca sesaat
                // diperlakukan sebagai berhenti sengaja dan
                // jaring kebangkitan tercepat dibatalkan.
                // Liveness dibiarkan apa adanya; watchdog
                // periodik memasangnya lagi, dan berhenti
                // sungguhan terbaca sehat pada destroy
                // berikutnya lalu membatalkan seperti biasa.
            } else {
                try {
                    Liveness.noteStopped(preferencesManager)
                } catch (_: Exception) {
                }
                try {
                    Liveness.cancel(this)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        try { credsListener?.let { preferencesManager.unregisterChangeListener(it) } } catch (_: Exception) { }
        try { contactObserver?.let { contentResolver.unregisterContentObserver(it) } } catch (_: Exception) { }
        contactObserver = null
        try {
            flushMsgDropNotice()
        } catch (_: Exception) {
        }
        // Pasangan flush di atas (issue #2335): kabar
        // gugur kategori antrean juga disalurkan sebelum
        // layanan hancur, bukan hanya kategori pesan.
        try {
            flushQueueDropNotice()
        } catch (_: Exception) {
        }
        try {
            messageQueue.flushSync()
        } catch (_: Exception) {
        }
        try {
            releaseShotSession()
        } catch (_: Exception) {
        }
        try {
            teardownJobs()
        } catch (_: Exception) {
        }
        cachedSetupTap = null
        isRunning = false
        serviceScope.cancel()
        super.onDestroy()
    }

    // ═══════════════════════════════════════════════════════════
    // CAMERA MONITORING FUNCTIONS
    // ═══════════════════════════════════════════════════════════

    private fun captureAndSendPhoto(reportResult: Boolean = false, chatTujuan: String = "", refotoTarget: Pair<String, Long>? = null, lensaPaksa: Int = -1) {
        if (!photoPreconditions(reportResult)) return
        if (recordingKind == "video") {
            if (reportResult) {
                serviceScope.launch {
                    sendToTelegram("⚠️ Sedang merekam video. Coba /photo lagi setelah selesai.")
                }
            }
            return
        }
        if (!cameraBusy.compareAndSet(false, true)) {
            if (reportResult) {
                serviceScope.launch {
                    sendToTelegram("⚠️ Kamera sedang dipakai, coba /photo lagi sebentar.")
                }
            }
            return
        }
        photoWatchdog?.cancel()
        val attempt = cameraAttempt.incrementAndGet()
        val wd = serviceScope.launch {
            delay(45_000)
            if (cameraAttempt.get() == attempt && cameraBusy.compareAndSet(true, false)) {
                cameraAttempt.incrementAndGet()
                android.util.Log.w("MonitoringService", "Camera watchdog: capture did not finish, flag reset")
                try {
                    cameraService.forceReset()
                } catch (_: Exception) {
                }
                if (reportResult) {
                    sendToTelegram("⚠️ Pemotretan tak menjawab (timeout). Coba /photo lagi.")
                }
            }
        }
        photoWatchdog = wd
        try {
            ensureForegroundTypes()
            if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "📸 Starting camera capture...")
            cameraService.capturePhoto(
                lensFacing = if (lensaPaksa >= 0) lensaPaksa else selectedLensFacing(),
                onPhotoTaken = { photoFile ->
                    handleCapturedPhoto(photoFile, attempt, wd, reportResult, chatTujuan, refotoTarget)
                },
                onError = { exception ->
                    handleCaptureError(exception, attempt, wd, reportResult)
                }
            )
        } catch (e: Exception) {
            finishCaptureAttempt(attempt, wd)
            android.util.Log.e("MonitoringService", "✗ Error in captureAndSendPhoto: ${redactToken(e.message)}")
            val policyBlocked = ReportFormat.isCameraPolicyError(e.message)
            if (policyBlocked) autoPausePhotosOnPolicyBlock()
            reportPhotoResult(reportResult, "⚠️ Gagal memotret: " + Html.escape(sanitizedCameraError(e.message)) + ".", sanitizedCameraError(e.message))
        }
    }

    private fun photoPreconditions(reportResult: Boolean): Boolean {
        // Audit 2245: jangan kumpulkan foto pra-login —
        // foto yang dijepret sesudah logout akan KEPT lalu
        // terkirim ke siapa pun yang login berikut. Sama
        // seperti laporan teks/SMS yang DROPPED pra-login.
        if (awaitingOwnerLogin()) {
            reportPhotoResult(reportResult, "Belum login — foto ditahan sampai owner login lagi.")
            return false
        }
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            reportPhotoResult(reportResult, "Token ditolak — foto ditahan sampai token diperbaiki di Setup.")
            return false
        }
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) {
            reportPhotoResult(reportResult, "Dibatasi Telegram (rate limit) — foto ditahan lalu dicoba lagi.")
            return false
        }
        val photosBefore = pendingPhotoCount()
        if (photosBefore >= MAX_PHOTO_KEPT) {
            val pruned = try {
                prunePhotoCache(MAX_PHOTO_KEPT - 1)
            } catch (_: Exception) {
                -1
            }
            val photosAfter = if (pruned >= 0) pruned else pendingPhotoCount()
            if (photosAfter >= MAX_PHOTO_KEPT) {
                reportPhotoResult(reportResult, if (photosAfter < photosBefore) "⚠️ Antrean foto penuh (offline). Yang paling lama yang belum terkirim dibuang; foto baru dilewati." else "⚠️ Antrean foto penuh (offline). Foto baru dilewati sampai antrean terkirim.")
                return false
            }
        }
        if (!hasCameraPermission()) {
            reportPhotoResult(reportResult, "⚠️ Gagal memotret: izin Kamera belum diberikan. Buka Setup dan berikan izin Kamera.", "camera permission missing")
            return false
        }
        if (isCameraDisabledByPolicy()) {
            autoPausePhotosOnPolicyBlock()
            val blockers = cameraBlockingAdmins()
            reportPhotoResult(reportResult, "⚠️ Gagal memotret: " + sanitizedCameraError("CAMERA_DISABLED") + " " + policyFailureHint(blockers), "camera disabled by device policy (CAMERA_DISABLED)")
            return false
        }
        return true
    }

    private fun handleCapturedPhoto(photoFile: File, attempt: Int, wd: Job, reportResult: Boolean, chatTujuan: String = "", refotoTarget: Pair<String, Long>? = null) {
        if (cameraAttempt.get() != attempt) {
            try {
                photoFile.delete()
            } catch (_: Exception) {
            }
            return
        }
        if (!photoFile.exists() || photoFile.length() == 0L) {
            finishCaptureAttempt(attempt, wd)
            deleteQuietly(photoFile)
            if (reportResult) {
                serviceScope.launch {
                    sendToTelegram("⚠️ Foto yang dihasilkan kosong. Coba /photo lagi.")
                }
            }
            return
        }
        val analisisFoto = PhotoFingerprint.analyzeFull(photoFile)
        val photoLumaNow = analisisFoto.first
        val photoHashNow = analisisFoto.second
        if (photoLumaNow < 12) {
            finishCaptureAttempt(attempt, wd)
            deleteQuietly(photoFile)
            if (reportResult) {
                serviceScope.launch {
                    sendToTelegram("🌑 Foto terlalu gelap, dilewati. Nyalakan lampu atau coba /photo lagi.")
                }
            } else {
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                if (nowElapsed - lastDarkPhotoAlertAt >= 60 * 60_000L) {
                    lastDarkPhotoAlertAt = nowElapsed
                    serviceScope.launch {
                        sendToTelegram("🌑 Foto otomatis terlalu gelap beberapa kali (kamera mungkin tertutup).")
                    }
                }
            }
            return
        }
        val prevPhotoHash = try { preferencesManager.lastPhotoHash } catch (_: Exception) { 0L }
        var heldEntries = heldPhotoEntriesNow()
        if (heldEntries.isNotEmpty()) {
            val files = try {
                antreMedia().listFiles { file ->
                    file.isFile && (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && file.name.endsWith(".jpg")
                }
            } catch (_: Exception) {
                null
            }
            if (files != null) {
                val existingNames = HashSet<String>()
                for (file in files) existingNames.add(file.name)
                var decoded: Map<String, Long>? = null
                if (heldEntries.any { it.raw == null && it.name == null }) {
                    var scanComplete = true
                    val map = LinkedHashMap<String, Long>()
                    for (file in files) {
                        try { map[file.name] = PhotoFingerprint.analyze(file).second } catch (_: Exception) { scanComplete = false }
                    }
                    if (scanComplete) decoded = map
                }
                val healed = HeldPhotos.heal(heldEntries, existingNames, decoded)
                if (healed != heldEntries) {
                    mutateHeldPhotoEntries { fresh -> HeldPhotos.heal(fresh, existingNames, decoded) }
                    heldEntries = heldPhotoEntriesNow()
                }
            }
        }
        val heldHashes = HeldPhotos.hashesOf(heldEntries)
        val dupBaseline = PhotoFingerprint.isDuplicateFingerprint(photoHashNow, prevPhotoHash)
        val dupHeld = heldHashes.any { PhotoFingerprint.isDuplicateFingerprint(photoHashNow, it) }
        if (dupBaseline || dupHeld) {
            finishCaptureAttempt(attempt, wd)
            deleteQuietly(photoFile)
            if (reportResult) {
                serviceScope.launch {
                    sendToTelegram("♻️ Foto sama dengan yang terakhir, dilewati.")
                }
            }
            return
        }
        finishCaptureAttempt(attempt, wd)
        markMediaActive(photoFile)
        sendCapturedPhoto(photoFile, reportResult, photoHashNow, analisisFoto.third, try { cameraService.lastLensFacing } catch (_: Exception) { -1 }, try { selectedLensFacing() } catch (_: Exception) { -1 }, chatTujuan, refotoTarget)
    }

    private fun handleCaptureError(exception: Exception, attempt: Int, wd: Job, reportResult: Boolean) {
        if (cameraAttempt.get() != attempt) return
        finishCaptureAttempt(attempt, wd)
        android.util.Log.e("MonitoringService", "✗ Camera capture failed: ${redactToken(exception.message)}")
        val policyBlocked = ReportFormat.isCameraPolicyError(exception.message) || isCameraDisabledByPolicy()
        if (policyBlocked) autoPausePhotosOnPolicyBlock()
        serviceScope.launch {
            if (reportResult) {
                val hint = if (policyBlocked) policyFailureHint(cameraBlockingAdmins()) else cameraFailureHint(exception.message)
                sendToTelegram("⚠️ Gagal memotret: " + Html.escape(sanitizedCameraError(exception.message)) + " " + hint)
            } else {
                notifyCameraFailure(sanitizedCameraError(exception.message))
            }
        }
    }

    // Cache urai daftar foto tertahan (issue #982): dulu
    // daftar diurai ulang dari prefs untuk SETIAP berkas di
    // loop flush. Kini urai hanya bila string mentah / hash
    // warisan berubah; daftar hasil perlakuan baca-saja oleh
    // semua pemanggil (mutasi selalu membangun daftar baru).
    // Sejak issue #1780 cache bersifat otoritatif sesudah
    // muatan pertama: satu-satunya penulis daftar ini adalah
    // storeHeldPhotoEntries di berkas ini, yang memperbarui
    // cache pada tulisan yang berhasil — jadi bacaan tak lagi
    // membayar dua baca prefs terdekripsi pada SETIAP
    // panggilan (flush foto memanggilnya per berkas) hanya
    // untuk menemukan nilai yang tak berubah.
    private var heldEntriesCacheRaw: String? = null
    private var heldEntriesCacheLegacy: Long = 0L
    private var heldEntriesCache: List<HeldPhotos.Entry> = emptyList()
    @Volatile
    private var heldEntriesCacheLoaded = false

    private fun heldPhotoEntriesNow(): List<HeldPhotos.Entry> {
        synchronized(heldEntriesCacheLock) {
            if (heldEntriesCacheLoaded) return heldEntriesCache
            val raw = try { preferencesManager.heldPhotoEntriesRaw } catch (_: Exception) { "" }
            val legacy = try { preferencesManager.heldPhotoHash } catch (_: Exception) { 0L }
            if (heldEntriesCacheRaw == raw && heldEntriesCacheLegacy == legacy) return heldEntriesCache
            val entries = ArrayList<HeldPhotos.Entry>()
            try { entries.addAll(HeldPhotos.parse(raw)) } catch (_: Exception) { }
            if (legacy != 0L && entries.none { it.raw == null && it.hash == legacy }) entries.add(HeldPhotos.Entry(null, legacy))
            heldEntriesCache = entries
            heldEntriesCacheRaw = raw
            heldEntriesCacheLegacy = legacy
            heldEntriesCacheLoaded = true
            return entries
        }
    }

    private fun storeHeldPhotoEntries(entries: List<HeldPhotos.Entry>) {
        // Satu edit atomik untuk pasangan daftar + penolkan
        // warisan (issue #1147).
        val tertulis = try { preferencesManager.setHeldPhotoEntriesAndClearLegacySync(HeldPhotos.serialize(entries)) } catch (_: Exception) { false }
        // Tulisan berhasil memperbarui cache otoritatif
        // (issue #1780): tanpa ini pembaca berikutnya membaca
        // ulang prefs hanya untuk menemukan perubahan yang
        // baru saja dibuat proses ini sendiri. Gagal tulis
        // membiarkan cache apa adanya (keadaan cakram lama).
        if (tertulis) {
            synchronized(heldEntriesCacheLock) {
                heldEntriesCache = entries
                heldEntriesCacheRaw = HeldPhotos.serialize(entries)
                heldEntriesCacheLegacy = 0L
                heldEntriesCacheLoaded = true
            }
        }
    }

    // Baca-ubah-tulis daftar foto tertahan di bawah satu kunci: situs-situs
    // panggil berjalan dari benang/korutin berbeda (flush kuota, prune
    // cache, tahan Data Saver) sehingga pola baca-lalu-tulis tanpa kunci
    // bisa menimpa penambahan serentak (issue #673).
    private fun mutateHeldPhotoEntries(transform: (List<HeldPhotos.Entry>) -> List<HeldPhotos.Entry>) {
        synchronized(heldPhotosLock) {
            val now = heldPhotoEntriesNow()
            val next = transform(now)
            if (next != now) storeHeldPhotoEntries(next)
        }
    }

    private fun sendCapturedPhoto(photoFile: File, reportResult: Boolean, photoHashNow: Long, photoSpreadNow: Int = -1, lensUsed: Int = -1, lensAsked: Int = -1, chatTujuan: String = "", refotoTarget: Pair<String, Long>? = null) {
        // Spread grid untuk catatan 'nyaris tanpa detail'
        // (issue #1540) — tiba dari dekode tunggal di
        // handleCapturedPhoto (issue #1588); dihitung
        // sebelum kirim karena berkas terhapus sesudah
        // terkirim; hanya jalur laporan manual agar foto
        // otomatis tak berbiaya dekode tambahan.
        val spreadAwal = if (reportResult) photoSpreadNow else -1
        // Jurnal tujuan ditulis sinkron SEBELUM lompatan
        // launch (issue #1881): berkas sudah final di
        // direktori antrean; bila scope batal sebelum badan
        // launch berjalan, berkas yatim tanpa jurnal akan
        // ter-flush ke chat terkonfigurasi. Penulisan ulang
        // di badan launch idempoten; chat kosong no-op.
        simpanTujuanMedia(photoFile, chatTujuan)
        serviceScope.launch {
            try {
                if (!reportResult && dataSaverHoldNow(1)) {
                    try {
                        mutateHeldPhotoEntries { HeldPhotos.withHeld(it, photoFile.name, photoHashNow, MAX_PHOTO_KEPT) }
                    } catch (_: Exception) { }
                    android.util.Log.i("MonitoringService", "Hemat kuota: foto otomatis ditahan sampai tersambung Wi-Fi")
                    return@launch
                }
                simpanTujuanMedia(photoFile, chatTujuan)
                val tombolData = when (lensUsed) {
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "refoto:f"
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "refoto:b"
                    else -> null
                }
                val hasilKirimFoto = if (refotoTarget != null) {
                    editFotoTimpa(photoFile, refotoTarget, tombolData)
                        ?: sendPhotoFile(photoFile, chatTujuan, kecilDulu = !reportResult, tombolJepret = tombolData)
                } else {
                    sendPhotoFile(photoFile, chatTujuan, kecilDulu = !reportResult, tombolJepret = tombolData)
                }
                when (hasilKirimFoto) {
                    MediaSendOutcome.SENT -> {
                        if (!photoFile.exists()) hapusTujuanMedia(photoFile)
                        if (reportResult && spreadAwal in 0..PhotoFingerprint.FEATURELESS_SPREAD) {
                            try { sendToTelegram("📷 Catatan: foto nyaris tanpa detail — mungkin buram atau lensa kotor/tertutup sebagian.") } catch (_: Exception) { }
                        }
                        try { if (PhotoFingerprint.isComparableFingerprint(photoHashNow)) preferencesManager.setLastPhotoHashSync(photoHashNow) } catch (_: Exception) { }
                        // Lensa dipotret saat jepret selesai
                        // di pemanggil (issue #1538): membaca
                        // lastLensFacing di sini — sesudah
                        // unggah yang bisa lama — balapan
                        // dengan jepretan lain yang menulis
                        // ulang field itu; kabar bisa menyebut
                        // lensa yang salah atau tertelan.
                        try {
                            val used = lensUsed
                            val asked = lensAsked
                            if (used != -1 && asked != -1 && used != asked) {
                                val name = when (used) {
                                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "belakang"
                                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "depan"
                                    else -> "lain"
                                }
                                sendToTelegram("📷 Lensa yang diminta tak ada, dipakai kamera $name.")
                            }
                        } catch (_: Exception) {
                        }
                        flushPendingPhotos()
                    }
                    MediaSendOutcome.DROPPED -> {
                        if (!photoFile.exists()) hapusTujuanMedia(photoFile)
                        prunePhotoCache()
                        if (reportResult) {
                            sendToTelegram("⚠️ Foto dibuang — berkas kosong, tak didukung, atau terlalu besar untuk Telegram.")
                        }
                    }
                    MediaSendOutcome.KEPT -> {
                        prunePhotoCache()
                        if (reportResult) {
                            sendToTelegram("⚠️ Foto berhasil diambil tapi gagal diunggah. Berkas disimpan untuk dicoba lagi.")
                        }
                    }
                }
            } finally {
                clearMediaActive(photoFile)
            }
        }
    }

    private fun finishCaptureAttempt(attempt: Int, wd: Job) {
        // Hanya pemilik attempt yang boleh melepas busy
        // (issue #2318): penyelesaian terlambat jepretan
        // lama sesudah watchdog mereset dan jepretan baru
        // mulai dulu menghapus busy jepretan baru dan
        // menaikkan attempt sehingga callback barunya
        // dinilai basi dan fotonya dihapus.
        if (cameraAttempt.compareAndSet(attempt, attempt + 1)) {
            cameraBusy.compareAndSet(true, false)
        }
        try {
            wd.cancel()
        } catch (_: Exception) {
        }
    }

    private fun reportPhotoResult(reportResult: Boolean, message: String, notifyMessage: String? = null) {
        serviceScope.launch {
            if (reportResult) {
                sendToTelegram(message)
            } else if (notifyMessage != null) {
                notifyCameraFailure(notifyMessage)
            }
        }
    }

    private fun hasScreenshotConsent(): Boolean {
        return try { com.redeye.parentalmonitor.utils.ScreenCapture.granted() } catch (_: Exception) { false }
    }

    private fun screenshotTypeActive(): Boolean {
        return (appliedFgsTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0
    }

    private fun shotViaAccessibility(): Boolean {
        return try { com.redeye.parentalmonitor.service.ShotAccessibilityService.ready() } catch (_: Exception) { false }
    }

    private fun screenshotFailureHint(): String {
        if (shotViaAccessibility()) {
            return "Jalur Aksesibilitas aktif tapi pengambilan gagal \u2014 coba /screenshot lagi; bila terus gagal, buka Setup lalu matikan-nyalakan lagi layanan Aksesibilitasnya."
        }
        val noFrameAt = shotNoFrameFailAt
        if (noFrameAt > 0L && android.os.SystemClock.elapsedRealtime() - noFrameAt < 120_000L) {
            return "Sesi tangkap layar tercatat masih aktif, tetapi sistem tidak mengirim bingkai apa pun (layar mungkin statis atau mati). Bangunkan/buka layar lalu coba /screenshot lagi; bila tetap gagal, berikan izinnya sekali lagi: Setup → Capture Screen."
        }
        val types = FgsTypes.describe(appliedFgsTypes)
        return if (!screenshotTypeActive()) {
            "Tipe latar 'screen' belum aktif (kini: $types). Buka aplikasi sekali agar layanan memulihkan tipe latar di depan, lalu kirim /screenshot lagi. Bila tetap gagal, berikan izinnya sekali lagi: Setup → Capture Screen."
        } else {
            "Tipe latar 'screen' aktif ($types), jadi izinnya kemungkinan sudah tak berlaku (Android mengizinkan satu sesi per izin). Berikan sekali lagi: buka Setup → Capture Screen."
        }
    }

    private fun shotGrantMarkup(): com.redeye.parentalmonitor.network.InlineKeyboardMarkup {
        return com.redeye.parentalmonitor.network.InlineKeyboardMarkup(
            listOf(
                listOf(com.redeye.parentalmonitor.network.InlineButton("\uD83D\uDDA5\uFE0F Beri izin sekali", "x:shotperm"))
            )
        )
    }

    private fun requestShotGrant() {
        if (!com.redeye.parentalmonitor.utils.AutoStart.canDrawOverlays(this)) {
            serviceScope.launch {
                sendToTelegram("⚠️ Butuh izin <b>Tampil di atas aplikasi lain</b> agar dialog izin bisa dibuka dari Telegram. Buka Setup \u2192 aktifkan izin itu, lalu kirim /screenshot lagi.")
            }
            return
        }
        try {
            startActivity(
                android.content.Intent(this, com.redeye.parentalmonitor.ui.ShotConsentActivity::class.java)
                    .addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
            )
        } catch (_: Exception) {
            serviceScope.launch {
                sendToTelegram("⚠️ Gagal membuka dialog izin. Buka aplikasi kalkulator \u2192 1234= \u2192 Setup \u2192 Capture Screen.")
            }
        }
    }

    private fun captureAndSendScreenshot(chatTujuan: String = "", reshotTarget: Pair<String, Long>? = null) {
        // Audit 2269: jangan kumpulkan tangkap layar pra-login —
        // layar yang ditangkap sesudah logout akan KEPT lalu
        // terkirim ke siapa pun yang login berikut. Sama
        // seperti foto di photoPreconditions (Audit 2245).
        // Satu gerbang di sini menutup semua pemanggil:
        // intent lokal ACTION_AFTER_SHOT_GRANT, perintah
        // /screenshot, dan tombol refoto (dua terakhir sudah
        // digerbang owner di dispatch, jadi gerbang ini
        // no-op bagi mereka saat sudah login).
        if (awaitingOwnerLogin()) {
            serviceScope.launch {
                sendToTelegram("Belum login — tangkap layar ditahan sampai owner login lagi.")
            }
            return
        }
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            serviceScope.launch {
                sendToTelegram("Token ditolak — tangkap layar ditahan sampai token diperbaiki di Setup.")
            }
            return
        }
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) {
            serviceScope.launch {
                sendToTelegram("Dibatasi Telegram (rate limit) — tangkap layar ditahan lalu dicoba lagi.")
            }
            return
        }
        if (!hasScreenshotConsent() && !shotViaAccessibility()) {
            val ended = try { com.redeye.parentalmonitor.utils.ScreenCapture.sessionEnded() } catch (_: Exception) { false }
            serviceScope.launch {
                sendToTelegram(
                    (if (ended) "⚠️ Sesi izin tangkap layar sudah berakhir (Android hanya mengizinkan satu sesi per izin, dan sesinya ditutup saat layanan monitoring berhenti)."
                    else "⚠️ Izin tangkap layar belum diberikan.") +
                        " Tekan <b>Beri izin sekali</b> di bawah \u2014 dialog izin terbuka lalu layar langsung diambil." +
                        "\n\nSupaya tak perlu izin lagi walau HP restart: Setup \u2192 <b>Aktifkan Aksesibilitas</b>.",
                    shotGrantMarkup()
                )
            }
            return
        }
        if (!shotBusy.compareAndSet(false, true)) {
            serviceScope.launch {
                sendToTelegram("⚠️ Tangkap layar masih berjalan, coba /screenshot lagi sebentar.")
            }
            return
        }
        val shotSeq = shotAttempt.incrementAndGet()
        shotWatchdog?.cancel()
        val wd = serviceScope.launch {
            delay(45_000)
            if (shotAttempt.get() == shotSeq && shotBusy.compareAndSet(true, false)) {
                shotAttempt.incrementAndGet()
                android.util.Log.w("MonitoringService", "Screenshot watchdog: capture did not finish, flag reset")
                sendToTelegram("⚠️ Tangkap layar tak menjawab (timeout). Coba /screenshot lagi.")
            }
        }
        shotWatchdog = wd
        serviceScope.launch {
            try {
                ensureForegroundTypes()
                val noFrameMarkBefore = shotNoFrameFailAt
                val shotFile = try {
                    takeScreenshotFrame()
                } catch (e: SecurityException) {
                    if (shotAttempt.get() == shotSeq) {
                        try { releaseShotSurface() } catch (_: Exception) { }
                    }
                    try { wd.cancel() } catch (_: Exception) { }
                    clearShotBusy(shotSeq)
                    shotNoFrameFailAt = 0L
                    android.util.Log.w("MonitoringService", "Tangkap layar ditolak sistem: " + redactToken(e.message))
                    sendToTelegram("⚠️ Tangkap layar ditolak sistem. " + screenshotFailureHint())
                    return@launch
                }
                if (shotAttempt.get() != shotSeq) {
                    try { shotFile?.delete() } catch (_: Exception) { }
                    clearShotBusy(shotSeq)
                    return@launch
                }
                try { wd.cancel() } catch (_: Exception) { }
                val wdUp = serviceScope.launch {
                    delay(660_000)
                    if (shotAttempt.get() == shotSeq && shotBusy.compareAndSet(true, false)) {
                        shotAttempt.incrementAndGet()
                        android.util.Log.w("MonitoringService", "Screenshot watchdog: upload did not finish, flag reset")
                        sendToTelegram("⚠️ Unggah tangkap layar tak menjawab (timeout). Coba /screenshot lagi.")
                    }
                }
                shotWatchdog = wdUp
                if (shotFile == null) {
                    // Watchdog unggah ikut dibatalkan (issue
                    // #989): cabang gagal ini dulu kembali tanpa
                    // membatalkannya, menyisakan watchdog yatim
                    // 660 detik yang hanya tertolong penjaga seq.
                    try { wdUp.cancel() } catch (_: Exception) { }
                    clearShotBusy(shotSeq)
                    if (shotNoFrameFailAt == noFrameMarkBefore) shotNoFrameFailAt = 0L
                    sendToTelegram(
                        "⚠️ Tangkap layar gagal. " + screenshotFailureHint(),
                        if (!hasScreenshotConsent()) shotGrantMarkup() else null
                    )
                    return@launch
                }
                shotNoFrameFailAt = 0L
                markMediaActive(shotFile)
                try {
                    simpanTujuanMedia(shotFile, chatTujuan)
                    val hasilKirimShot = if (reshotTarget != null) {
                        editFotoTimpa(shotFile, reshotTarget, "reshot")
                            ?: sendPhotoFile(shotFile, chatTujuan, tombolJepret = "reshot")
                    } else {
                        sendPhotoFile(shotFile, chatTujuan, tombolJepret = "reshot")
                    }
                    // Watchdog hanya menjaga unggahan berkas ini;
                    // cabang SENT menjalankan flush dengan tenggat
                    // sendiri (600 dtk) yang sah melebihi sisa
                    // jendela 660 dtk (issue #1264).
                    try { wdUp.cancel() } catch (_: Exception) { }
                    when (hasilKirimShot) {
                        MediaSendOutcome.SENT -> {
                            if (!shotFile.exists()) hapusTujuanMedia(shotFile)
                            if (lastShotStaleFrame) {
                                lastShotStaleFrame = false
                                sendToTelegram("ℹ️ Yang terkirim adalah bingkai terakhir yang tertangkap (layar tak menghasilkan bingkai baru) — tampilannya mungkin bukan yang paling kini.")
                            }
                            flushPendingPhotos()
                        }
                        MediaSendOutcome.DROPPED -> {
                            if (!shotFile.exists()) hapusTujuanMedia(shotFile)
                            prunePhotoCache()
                            sendToTelegram("⚠️ Tangkap layar dibuang — berkas kosong, tak didukung, atau terlalu besar untuk Telegram.")
                        }
                        MediaSendOutcome.KEPT -> {
                            prunePhotoCache()
                            sendToTelegram("⚠️ Tangkap layar berhasil diambil tapi gagal diunggah. Berkas disimpan untuk dicoba lagi.")
                        }
                    }
                } finally {
                    clearMediaActive(shotFile)
                }
                try { wdUp.cancel() } catch (_: Exception) { }
                clearShotBusy(shotSeq)
            } catch (e: kotlinx.coroutines.CancellationException) {
                clearShotBusy(shotSeq)
                try { wd.cancel() } catch (_: Exception) { }
                try { shotWatchdog?.cancel() } catch (_: Exception) { }
                throw e
            } catch (e: Exception) {
                clearShotBusy(shotSeq)
                try { wd.cancel() } catch (_: Exception) { }
                try { shotWatchdog?.cancel() } catch (_: Exception) { }
                android.util.Log.e("MonitoringService", "✗ Error in captureAndSendScreenshot: ${redactToken(e.message)}")
                serviceScope.launch {
                    sendToTelegram(
                        "⚠️ Tangkap layar gagal. Bila sistem mencabut izinnya, berikan lagi di Setup (Capture Screen).",
                        if (!hasScreenshotConsent()) shotGrantMarkup() else null
                    )
                }
            }
        }
    }

    private fun clearShotBusy(seq: Int) {
        if (shotAttempt.get() == seq) shotBusy.compareAndSet(true, false)
    }

    private fun releaseShotSurface() {
        val reader: ImageReader?
        val display: VirtualDisplay?
        synchronized(shotSessionLock) {
            reader = shotReader
            display = shotDisplay
            shotReader = null
            shotDisplay = null
            shotProjection = null
            shotWidth = 0
            shotHeight = 0
        }
        try { display?.release() } catch (_: Exception) { }
        try { reader?.close() } catch (_: Exception) { }
    }

    private fun releaseShotSession() {
        var callbackRef: MediaProjection.Callback? = null
        var projectionRef: MediaProjection? = null
        synchronized(shotSessionLock) {
            callbackRef = shotStopCallback
            projectionRef = shotCallbackProjection
            shotStopCallback = null
            shotCallbackProjection = null
        }
        val callback = callbackRef
        val projection = projectionRef
        releaseShotSurface()
        try {
            if (projection != null && callback != null) projection.unregisterCallback(callback)
        } catch (_: Exception) {
        }
        val pending = try { com.redeye.parentalmonitor.utils.ScreenCapture.request() } catch (_: Exception) { null }
        if (pending != null) {
            try { com.redeye.parentalmonitor.utils.ScreenCapture.dropProjection() } catch (_: Exception) { }
        } else {
            com.redeye.parentalmonitor.utils.ScreenCapture.revoke()
        }
    }

    private fun resolveShotProjection(): MediaProjection? {
        com.redeye.parentalmonitor.utils.ScreenCapture.current()?.let { return it }
        val request = com.redeye.parentalmonitor.utils.ScreenCapture.request() ?: return null
        val mpm = mediaProjectionSvc ?: return null
        val acquired = try {
            mpm.getMediaProjection(request.first, request.second)
        } catch (e: SecurityException) {
            android.util.Log.w("MonitoringService", "getMediaProjection ditolak (izin disimpan): " + redactToken(e.message))
            try { com.redeye.parentalmonitor.utils.ScreenCapture.revoke() } catch (_: Exception) { }
            return null
        }
        if (acquired == null) {
            com.redeye.parentalmonitor.utils.ScreenCapture.revoke()
            return null
        }
        val stopCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                var current = false
                synchronized(shotSessionLock) { current = shotCallbackProjection === acquired }
                if (current) releaseShotSession()
            }
        }
        try {
            acquired.registerCallback(stopCallback, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: Exception) {
            android.util.Log.w("MonitoringService", "registerCallback tangkap layar gagal: " + redactToken(e.message))
            try { acquired.stop() } catch (_: Exception) { }
            com.redeye.parentalmonitor.utils.ScreenCapture.revoke()
            return null
        }
        synchronized(shotSessionLock) {
            shotStopCallback = stopCallback
            shotCallbackProjection = acquired
        }
        com.redeye.parentalmonitor.utils.ScreenCapture.adopt(acquired)
        return acquired
    }

    private fun attachShotReader(display: VirtualDisplay, width: Int, height: Int, density: Int): ImageReader? {
        val reader = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        } catch (_: Exception) {
            return null
        }
        try {
            display.resize(width, height, density)
            display.setSurface(reader.surface)
        } catch (_: Exception) {
            try { reader.close() } catch (_: Exception) { }
            return null
        }
        val previous = synchronized(shotSessionLock) {
            val old = shotReader
            shotReader = reader
            shotWidth = width
            shotHeight = height
            old
        }
        try { previous?.close() } catch (_: Exception) { }
        return reader
    }

    private fun ensureShotSession(): ImageReader? {
        val metrics = DisplayMetrics()
        val wm = windowManagerSvc ?: return null
        try {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        } catch (_: Exception) {
            try {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getMetrics(metrics)
            } catch (_: Exception) {
            }
        }
        val rawWidth = metrics.widthPixels
        val rawHeight = metrics.heightPixels
        if (rawWidth <= 0 || rawHeight <= 0) return null
        val scale = if (rawWidth > 720) 720f / rawWidth else 1f
        val width = (rawWidth * scale).toInt()
        val height = (rawHeight * scale).toInt()
        val density = (metrics.densityDpi * scale).toInt().coerceAtLeast(1)
        synchronized(shotSessionLock) {
            val existing = shotReader
            if (existing != null && shotProjection != null && shotProjection === liveShotProjection() && shotWidth == width && shotHeight == height) {
                return existing
            }
        }
        val live = synchronized(shotSessionLock) {
            if (shotProjection != null && shotProjection === liveShotProjection()) shotDisplay else null
        }
        if (live != null) {
            val attached = attachShotReader(live, width, height, density)
            if (attached != null) return attached
            return null
        }
        releaseShotSurface()
        val projection = resolveShotProjection() ?: return null
        val reader = try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        } catch (_: Exception) {
            return null
        }
        val display = try {
            projection.createVirtualDisplay("redeye-shot", width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
        } catch (e: SecurityException) {
            try { reader.close() } catch (_: Exception) { }
            releaseShotSession()
            return null
        } catch (_: Exception) {
            try { reader.close() } catch (_: Exception) { }
            releaseShotSession()
            return null
        }
        synchronized(shotSessionLock) {
            shotDisplay = display
            shotReader = reader
            shotProjection = projection
            shotWidth = width
            shotHeight = height
        }
        return reader
    }

    private fun liveShotProjection(): MediaProjection? {
        return try { com.redeye.parentalmonitor.utils.ScreenCapture.current() } catch (_: Exception) { null }
    }

    private fun writeScreenshotJpeg(bmp: Bitmap): File? {
        val out = File(antreMedia(), "screenshot_" + TimeFmt.fileStamp(System.currentTimeMillis()) + "_" + java.util.UUID.randomUUID() + ".jpg")
        val tmp = File(antreMedia(), out.name + ".tmp")
        return try {
            val compressed = java.io.FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (!compressed || !tmp.exists() || tmp.length() == 0L) {
                deleteQuietly(tmp)
                null
            } else {
                deleteQuietly(out)
                if (tmp.renameTo(out)) out else {
                    deleteQuietly(tmp)
                    null
                }
            }
        } catch (_: Exception) {
            deleteQuietly(tmp)
            null
        } finally {
            try { bmp.recycle() } catch (_: Exception) { }
        }
    }

    // Catat hasil kanal screenshot aksesibilitas
    // (issue #1609): 3 kegagalan beruntun membuat kanal
    // dilewati 5 menit — callback yang selalu menggantung
    // tak lagi membebani setiap /screenshot sampai 20
    // detik sebelum fallback proyeksi mulai. Satu sukses
    // memulihkan kanal sepenuhnya.
    private fun noteShotA11yResult(ok: Boolean) {
        if (ok) {
            shotA11yFailStreak = 0
            shotA11yBackoffUntilElapsed = 0L
        } else {
            shotA11yFailStreak++
            if (shotA11yFailStreak >= 3) {
                shotA11yBackoffUntilElapsed = android.os.SystemClock.elapsedRealtime() + 5 * 60_000L
            }
        }
    }

    private suspend fun takeScreenshotFrameViaAccessibility(): File? {
        if (!shotViaAccessibility()) return null
        if (android.os.SystemClock.elapsedRealtime() < shotA11yBackoffUntilElapsed) return null
        val result = kotlinx.coroutines.CompletableDeferred<Bitmap?>()
        try {
            com.redeye.parentalmonitor.service.ShotAccessibilityService.capture { shot ->
                if (!result.complete(shot) && shot != null) {
                    try { shot.recycle() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) {
            result.complete(null)
        }
        val bmp = try {
            kotlinx.coroutines.withTimeout(20_000L) { result.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            result.cancel()
            noteShotA11yResult(false)
            return null
        } catch (e: kotlinx.coroutines.CancellationException) {
            result.cancel()
            throw e
        } catch (_: Exception) {
            null
        } ?: run {
            noteShotA11yResult(false)
            return null
        }
        val out = writeScreenshotJpeg(bmp)
        noteShotA11yResult(out != null)
        return out
    }

    private suspend fun takeScreenshotFrame(): File? {
        lastShotStaleFrame = false
        takeScreenshotFrameViaAccessibility()?.let { return it }
        if (!hasScreenshotConsent()) {
            releaseShotSession()
            return null
        }
        val reader = try { ensureShotSession() } catch (_: Exception) { null } ?: return null
        try {
            return grabProjectionFrame(reader)
        } finally {
            // Permukaan jepretan dilepas tiap percobaan
            // (issue #1575): VirtualDisplay cermin +
            // 2 buffer ImageReader (±9,2 MB gralloc) tak
            // lagi berdiri permanen di antara perintah.
            // Proyeksi hasil izin di ScreenCapture tetap
            // hidup — sesi dibangun lagi dari sana pada
            // jepretan berikutnya.
            try { releaseShotSurface() } catch (_: Exception) { }
        }
    }

    private suspend fun grabProjectionFrame(reader: ImageReader): File? {
        val width: Int
        val height: Int
        synchronized(shotSessionLock) {
            width = shotWidth
            height = shotHeight
        }
        if (width <= 0 || height <= 0) {
            releaseShotSurface()
            return null
        }
        try {
            val stale = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            var image: android.media.Image? = null
            try {
                for (i in 0 until 20) {
                    image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                    if (image != null) break
                    kotlinx.coroutines.delay(100)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (image == null) {
                    try { stale?.close() } catch (_: Exception) { }
                }
                throw e
            }
            val fresh = image
            val img: android.media.Image
            if (fresh != null) {
                if (stale != null && stale !== fresh) {
                    try { stale.close() } catch (_: Exception) { }
                }
                lastShotStaleFrame = false
                img = fresh
            } else if (stale != null) {
                lastShotStaleFrame = true
                img = stale
            } else {
                shotNoFrameFailAt = android.os.SystemClock.elapsedRealtime()
                return null
            }
            try {
                val planes = try { img.planes } catch (_: Exception) { null }
                if (planes == null || planes.isEmpty()) return null
                val plane = planes[0]
                val stride = try { plane.pixelStride } catch (_: Exception) { 0 }
                if (stride <= 0 || height <= 0) return null
                val rowWidth = plane.rowStride / stride
                if (rowWidth < width) return null
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                if (rowWidth == width) {
                    bmp.copyPixelsFromBuffer(plane.buffer)
                } else if (stride == 4) {
                    // Salin baris demi baris (issue #1587):
                    // jalur lama mengalokasi ByteBuffer kedua
                    // sebesar SELURUH frame (±4 MB sesaat) hanya
                    // untuk membuang padding antarbaris. Kini
                    // cukup satu buffer baris yang dipakai ulang
                    // (±2,8 KB) + setPixels per baris.
                    val src = plane.buffer
                    val rowBytes = width * 4
                    val rowInts = IntArray(width)
                    if (plane.rowStride % 4 == 0) {
                        // Jalur cepat (issue #1631): baca baris
                        // sebagai IntBuffer little-endian secara
                        // massal lalu tukar kanal R/B per piksel
                        // (int LE dari byte RGBA = 0xAABBGGRR;
                        // bitmap butuh 0xAARRGGBB). Hasil piksel
                        // dibuktikan setara rumus byte per byte.
                        // Tanpa alokasi slice() per baris.
                        val intSrc = src.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                        val rowIntsStride = plane.rowStride / 4
                        for (y in 0 until height) {
                            intSrc.position(y * rowIntsStride)
                            intSrc.get(rowInts)
                            for (x in 0 until width) {
                                val v = rowInts[x]
                                rowInts[x] = ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v ushr 16) and 0xFF) or (v and (0xFF shl 24))
                            }
                            bmp.setPixels(rowInts, 0, width, 0, y, width, 1)
                        }
                    } else {
                        val rowArr = ByteArray(rowBytes)
                        for (y in 0 until height) {
                            src.position(y * plane.rowStride)
                            val slice = src.slice()
                            slice.limit(rowBytes)
                            slice.get(rowArr)
                            for (x in 0 until width) {
                                val o = x * 4
                                val r = rowArr[o].toInt() and 0xFF
                                val g = rowArr[o + 1].toInt() and 0xFF
                                val b = rowArr[o + 2].toInt() and 0xFF
                                val al = rowArr[o + 3].toInt() and 0xFF
                                rowInts[x] = (al shl 24) or (r shl 16) or (g shl 8) or b
                            }
                            bmp.setPixels(rowInts, 0, width, 0, y, width, 1)
                        }
                    }
                } else {
                    try { bmp.recycle() } catch (_: Exception) { }
                    return null
                }
                return writeScreenshotJpeg(bmp)
                } catch (e: Exception) {
                    try { bmp.recycle() } catch (_: Exception) { }
                    return null
                }
            } finally {
                try { img.close() } catch (_: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
    }

    private fun sanitizedCameraError(reason: String?): String {
        if (ReportFormat.isCameraPolicyError(reason)) {
            return if (isCameraDisabledByPolicy()) "kamera dimatikan kebijakan perangkat (CAMERA_DISABLED)"
            else "kamera menolak akses latar (CAMERA_DISABLED)"
        }
        val known = when ((reason ?: "").trim()) {
            "camera permission missing" -> "izin kamera belum diberikan"
            else -> null
        }
        if (known != null) return known
        val firstLine = (reason ?: "galat tak dikenal").lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.isEmpty()) return "galat tak dikenal"
        val cleaned = firstLine.replace(CONNECT_HELPER_REGEX, "")
        return cleaned.take(160)
    }

    private fun autoPausePhotosOnPolicyBlock() {
        try {
            val admins = cameraBlockingAdmins()
            val source = if (admins.isNotEmpty() || isCameraDisabledByPolicy()) PHOTO_PAUSE_ADMIN else PHOTO_PAUSE_UNKNOWN
            if (isPhotoPaused()) {
                if (source == PHOTO_PAUSE_ADMIN && photoPauseSource() != PHOTO_PAUSE_ADMIN) {
                    preferencesManager.photoPauseSource = PHOTO_PAUSE_ADMIN
                }
                return
            }
            val minutes = if (source == PHOTO_PAUSE_ADMIN) 120L else 15L
            preferencesManager.setPhotoPause(System.currentTimeMillis() + minutes * 60_000L, source)
            cachedPhotoPausedUntil = photoPausedElapsed()
        } catch (_: Exception) {
        }
    }

    private fun photoPauseSource(): Int {
        return try { preferencesManager.photoPauseSource } catch (_: Exception) { PHOTO_PAUSE_NONE }
    }

    private suspend fun resumePhotosAfterPolicyLift() {
        try {
            preferencesManager.setPhotoPause(0L, PHOTO_PAUSE_NONE)
            cachedPhotoPausedUntil = 0L
            sendToTelegram("✅ Blokir kamera dicabut — foto otomatis jalan lagi.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Pembatalan tak boleh ditelan (issue #2169,
            // aturan #1013).
            throw e
        } catch (_: Exception) {
        }
    }

    private fun cameraBlockingAdmins(): List<String> {
        val names = ArrayList<String>()
        try {
            val dpm = devicePolicySvc ?: return names
            val admins = try { dpm.activeAdmins } catch (_: Exception) { null }
            for (admin in admins ?: emptyList()) {
                try {
                    if (dpm.getCameraDisabled(admin)) names.add(admin.packageName)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return names
    }

    private fun policyFailureHint(blockers: List<String>): String {
        if (blockers.isNotEmpty()) {
            return "Kamera diblokir kebijakan perangkat: " + blockers.joinToString(", ") +
                ". Buka Setelan > Keamanan > Aplikasi admin perangkat lalu izinkan kamera untuk aplikasi itu, atau jeda foto dengan /pause." +
                " Foto otomatis dijeda 120 mnt; jalan sendiri begitu blokir dicabut."
        }
        if (isCameraDisabledByPolicy()) {
            return "Sistem melaporkan kamera dimatikan kebijakan perangkat, tapi aplikasi admin penyebabnya tak bisa didaftar (biasanya profil kerja, device owner, atau kontrol orang tua bawaan pabrikan)." +
                " Periksa Setelan > Keamanan > Aplikasi admin perangkat, atau jeda foto dengan /pause." +
                " Foto otomatis dijeda 120 mnt; jalan sendiri begitu blokir dicabut."
        }
        return "Kamera menolak akses walau tak ada admin perangkat yang mematikannya — biasanya izin kamera latar hilang: Android 14+ hanya memasang tipe latar \"camera\" saat aplikasi dibuka, dan tipe latar aktif sekarang \"" +
            FgsTypes.describe(appliedFgsTypes) + "\". Aplikasi mencoba memasangnya sendiri lewat jendela transparan; bila tetap gagal, buka aplikasi sekali dan pastikan izin \"tampilkan di atas aplikasi lain\" diberikan di Setup." +
            " Kemungkinan lain saklar privasi kamera bawaan HP (Xiaomi/Oppo/Samsung/OEM) atau alat kontrol orang tua lain." +
            " Dicoba lagi tiap 15 menit; kirim /photointerval 0 untuk mematikan foto otomatis."
    }

    private suspend fun notifyCameraFailure(reason: String) {
        try {
            val clean = sanitizedCameraError(reason)
            val policyError = ReportFormat.isCameraPolicyError(clean)
            if (policyError) autoPausePhotosOnPolicyBlock()
            val now = System.currentTimeMillis()
            preferencesManager.lastCameraErrorAt = now
            val last = preferencesManager.lastCameraErrorNotice
            if (last > now) {
                preferencesManager.lastCameraErrorNotice = now
                return
            }
            if (last > 0 && now >= last && now - last < 30 * 60_000L) return
            // Cap jeda 30 menit HANYA sesudah kabar terkirim/terantre
            // (issue #809, pola #737/#806): sebelumnya cap ditulis
            // sebelum kirim dan hasil diabaikan, jadi kabar yang
            // terbuang (mis. pra-login) menahan laporan kegagalan
            // berikutnya 30 menit penuh.
            val hint = if (policyError) policyFailureHint(cameraBlockingAdmins()) else cameraFailureHint(clean)
            if (sendToTelegramStatus("⚠️ Gagal memotret: " + Html.escape(clean) + ". $hint") != SendStatus.DROPPED) {
                preferencesManager.lastCameraErrorNotice = now
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "Error sending camera notice: ${redactToken(e.message)}")
        }
    }

    private suspend fun notifyMediaSendFailure(jenis: String, detail: String) {
        try {
            val now = System.currentTimeMillis()
            preferencesManager.lastUploadErrorAt = now
            val last = preferencesManager.lastUploadErrorNotice
            if (last > now) {
                preferencesManager.lastUploadErrorNotice = now
                return
            }
            if (last > 0 && now >= last && now - last < 30 * 60_000L) return
            // Cap jeda HANYA sesudah terkirim/terantre (issue #809).
            if (sendToTelegramStatus("⚠️ Unggah $jenis gagal (" + Html.escape(detail) + "). Akan dicoba otomatis.") != SendStatus.DROPPED) {
                preferencesManager.lastUploadErrorNotice = now
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "Error sending upload notice: ${redactToken(e.message)}")
        }
    }

    private fun mediaRateLimitBackoff(errorFull: String, label: String): MediaSendOutcome {
        val waitSecs = NetworkUtils.parseRetryAfter(errorFull).coerceIn(1L, 3600L)
        val until = android.os.SystemClock.elapsedRealtime() + waitSecs * 1000L
        if (until > mediaBackoffUntil) mediaBackoffUntil = until
        NetworkUtils.noteRateLimited(waitSecs)
        android.util.Log.w("MonitoringService", "$label rate limited, backing off ${waitSecs}s without blocking")
        try {
            MessageScheduler.scheduleMessageSendNext(this, waitSecs * 1000L)
        } catch (_: Exception) {
        }
        return MediaSendOutcome.KEPT
    }

    private suspend fun classifyMediaRejection(
        file: File,
        code: Int,
        errorFull: String,
        botToken: String,
        chatId: String,
        label: String,
        jenis: String
    ): MediaSendOutcome {
        if (code == 401 || code == 403) {
            android.util.Log.e("MonitoringService", "$label auth rejected ($code), keeping file for retry")
            preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, code.toString(), System.currentTimeMillis())
            return MediaSendOutcome.KEPT
        }
        if (code == 400) {
            if (adoptMigratedChat(errorFull, chatId)) return MediaSendOutcome.KEPT
            if (NetworkUtils.isChatMissing(errorFull)) {
                preferencesManager.setCredentialErrorIfCredentialsMatch(botToken, chatId, code.toString(), System.currentTimeMillis())
                return MediaSendOutcome.KEPT
            }
            if (NetworkUtils.isRightsLimited(errorFull)) {
                android.util.Log.w("MonitoringService", "$label rights limited (400), keeping file without auth block")
                return MediaSendOutcome.KEPT
            }
            android.util.Log.w("MonitoringService", "$label rejected (400), dropping file")
            // Gerbang sukses hapus (issue #1836, keluarga
            // #1831 di jalur flush): DROPPED hanya jujur
            // bila isi berkas benar-benar musnah. Gagal
            // hapus total berarti berkas selamat, jadi
            // KEPT — jurnal coba/tujuan/upaya dan entri
            // tertahan tetap konsisten dengan berkasnya.
            if (deleteQuietly(file)) {
                bersihkanCatatanUnggah(file)
                return MediaSendOutcome.DROPPED
            }
            return MediaSendOutcome.KEPT
        }
        if (code == 413) {
            // Pengecualian media yang DISENGAJA dari aturan
            // "drop hanya 400 persis" (#966/#1336, issue #1353):
            // untuk berkas yang sama, 413 permanen — ukurannya
            // tak menyusut pada percobaan ulang (berbeda dengan
            // teks yang bisa dipecah lebih kecil), jadi
            // mempertahankan berkas hanya menyumbat antrean
            // media selamanya. Kabar drop ke owner dirumuskan
            // netral-sebab supaya tak mengklaim 400 di sini.
            android.util.Log.w("MonitoringService", "$label too large (413), dropping file")
            // Gerbang sukses hapus sama seperti cabang
            // 400 di atas (issue #1836).
            if (deleteQuietly(file)) {
                bersihkanCatatanUnggah(file)
                return MediaSendOutcome.DROPPED
            }
            return MediaSendOutcome.KEPT
        }
        // Badan error diredaksi seperti Log.e lain di berkas ini
        // (issue #2273): badan mentah dari server/proxy bisa
        // menggema rahasia; label dan kode HTTP di luar
        // errorBody tidak disentuh.
        val errorBody = redactToken(errorFull.take(200))
        android.util.Log.e("MonitoringService", "✗ Failed to send ${label.lowercase()}: $code $errorBody")
        notifyMediaSendFailure(jenis, "HTTP $code $errorBody".trim())
        return MediaSendOutcome.KEPT
    }

    private fun applyForegroundTypes(notification: android.app.Notification): Boolean {
        var lastError: Exception? = null
        val fullTypes = try {
            FgsTypes.compute(Build.VERSION.SDK_INT, hasCameraPermission(), hasMicPermission(), hasLocationPermission(), hasScreenshotConsent())
        } catch (_: Exception) {
            FgsTypes.base(Build.VERSION.SDK_INT)
        }
        for (types in FgsTypes.ladder(fullTypes, FgsTypes.base(Build.VERSION.SDK_INT))) {
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                appliedFgsTypes = types
                return true
            } catch (e: Exception) {
                lastError = e
            }
        }
        android.util.Log.w("MonitoringService", "startForeground gagal: " + redactToken(lastError?.message))
        return false
    }

    private fun ensureForegroundTypes() {
        val types = FgsTypes.compute(Build.VERSION.SDK_INT, hasCameraPermission(), hasMicPermission(), hasLocationPermission(), hasScreenshotConsent())
        if (types == appliedFgsTypes) return
        if (types == rejectedFgsTypes && android.os.SystemClock.elapsedRealtime() - rejectedFgsAt < 5 * 60_000L) return
        val notification = try {
            buildForegroundNotification()
        } catch (_: Exception) {
            return
        }
        val before = appliedFgsTypes
        if (!applyForegroundTypes(notification)) {
            rejectedFgsTypes = types
            rejectedFgsAt = android.os.SystemClock.elapsedRealtime()
            return
        }
        foregroundEstablished = true
        rejectedFgsTypes = 0
        if (appliedFgsTypes != types && appliedFgsTypes != before) {
            android.util.Log.w("MonitoringService", "Tipe FGS dikurangi jadi " + FgsTypes.describe(appliedFgsTypes) + " (diminta " + FgsTypes.describe(types) + ")")
        }
        if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0 && !hasCameraFgsType()) {
            wakeForegroundForCameraType()
        }
        // Mikrofon setara kamera (issue #1454): dulu hanya
        // kamera yang dibangkitkan tipenya; mic yang
        // tertinggal membuat platform membisukan rekaman.
        if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0 && (appliedFgsTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) == 0) {
            wakeForegroundForCameraType()
        }
    }

    private fun hasCameraFgsType(): Boolean {
        return FgsTypes.hasCamera(appliedFgsTypes)
    }

    private fun wakeForegroundForCameraType() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (!isRunning || (!hasCameraPermission() && !hasMicPermission())) return
        if (!com.redeye.parentalmonitor.utils.AutoStart.canDrawOverlays(this)) return
        val now = SystemClock.elapsedRealtime()
        val last = cameraWakeAt
        if (last != 0L) {
            if (now - last < FgsTypes.wakeCooldownMs(cameraWakeFails)) return
            cameraWakeFails += 1
        }
        cameraWakeAt = now
        android.util.Log.w("MonitoringService", "Tipe FGS camera belum terpasang; coba lewat jendela transparan")
        try {
            startActivity(
                Intent(this, com.redeye.parentalmonitor.ui.FgsWakeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            )
        } catch (_: Exception) {
        }
    }

    private fun confirmCameraWakeRestored() {
        val at = cameraWakeAt
        if (at == 0L) return
        if (!hasCameraFgsType()) return
        cameraWakeAt = 0L
        cameraWakeFails = 0
        val now = SystemClock.elapsedRealtime()
        if (now - at > CAMERA_WAKE_FRESH_MS) return
        if (now - cameraWakeNotifiedAt < CAMERA_WAKE_NOTIFY_GAP_MS) return
        cameraWakeNotifiedAt = now
        serviceScope.launch {
            try {
                sendToTelegram("✅ Izin latar kamera dipasang ulang otomatis (tipe FGS: " + FgsTypes.describe(appliedFgsTypes) + "). Foto otomatis jalan lagi.")
            } catch (_: Exception) {
            }
        }
    }

    private fun hasMicPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun hasContactsPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_CONTACTS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun hasSendSmsPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.SEND_SMS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun isBatteryExempt(): Boolean {
        return try {
            val pm = powerManagerSvc ?: return true
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            true
        }
    }

    private suspend fun checkPermissionHealth() {
        try {
            if (!preferencesManager.isConfigured()) return
            val notifEnabled = try { preferencesManager.notifForwardEnabled } catch (_: Exception) { false }
            val raw = permissionRawStates()
            val stored = try { preferencesManager.permSnapshot } catch (_: Exception) { -1 }
            val cur = PermReport.mask(raw, notifEnabled, stored)
            if (!PermReport.hasCurrentLayout(stored)) {
                // Doktrin #808 juga di cabang inventaris
                // awal (issue #2333): snapshot hanya maju
                // sesudah inventaris terkirim/terantre,
                // bukan sebelumnya — inventaris yang
                // terbuang pra-login tak hilang permanen.
                if (sendToTelegramStatus(PermReport.inventoryText(raw, notifEnabled, permLabels)) != SendStatus.DROPPED) {
                    try { preferencesManager.setPermSnapshotSync(cur) } catch (_: Exception) { }
                }
                return
            }
            val lost = ArrayList<String>()
            val regained = ArrayList<String>()
            for (i in raw.indices) {
                val was = (stored and (1 shl i)) != 0
                val now = (cur and (1 shl i)) != 0
                if (was && !now) lost.add(permLabels[i].lowercase(java.util.Locale.ROOT))
                else if (!was && now) regained.add(permLabels[i].lowercase(java.util.Locale.ROOT))
            }
            if (lost.isNotEmpty() || regained.isNotEmpty()) {
                val locLabel = permLabels[6].lowercase(java.util.Locale.ROOT)
                val bgLabel = permLabels[7].lowercase(java.util.Locale.ROOT)
                val lostShown = if (lost.contains(locLabel)) lost.filter { it != bgLabel } else lost
                var notified = false
                if (lostShown.isNotEmpty()) {
                    if (sendToTelegramStatus("⚠️ Izin hilang: " + lostShown.joinToString(", ") + ". Monitoring buta sebagian — buka Setup di perangkat dan berikan lagi.") != SendStatus.DROPPED) notified = true
                }
                if (regained.isNotEmpty()) {
                    if (sendToTelegramStatus("✅ Izin kembali: " + regained.joinToString(", ") + ".") != SendStatus.DROPPED) notified = true
                }
                // Snapshot adalah memori deteksi transisi (issue
                // #808): majukan HANYA sesudah kabar transisi
                // terkirim/terantre. Sebelumnya snapshot ditulis
                // lebih dulu, jadi transisi yang kabarnya terbuang
                // (mis. pra-login) hilang permanen — tak pernah
                // terdeteksi lagi. Mask tunggal tak bisa memajukan
                // sebagian; satu kabar yang lolos memajukan keduanya.
                if (notified) {
                    try { preferencesManager.setPermSnapshotSync(cur) } catch (_: Exception) { }
                }
                return
            }
            val missing = PermReport.missingLabels(cur, permLabels)
            if (missing.isEmpty()) return
            val nowMs = System.currentTimeMillis()
            val last = try { preferencesManager.permHealthAlertAt } catch (_: Exception) { 0L }
            // Cap masa depan dijangkar ulang (issue #1023,
            // pola #938/#959): tanpa ini cooldown 24 jam
            // dianggap sudah lewat sesudah jam dikoreksi.
            if (last > nowMs) {
                try { preferencesManager.setPermHealthAlertAtSync(nowMs) } catch (_: Exception) { }
                return
            }
            if (nowMs - last < 24 * 60 * 60_000L) return
            // Cap jeda sesudah kirim berhasil (issue #798, pola #737);
            // status #806: terantre juga mencap agar tak dobel.
            if (sendToTelegramStatus("⚠️ Izin dicabut: " + missing.joinToString(", ") + ". Monitoring buta sebagian — buka Setup di perangkat dan berikan lagi.") != SendStatus.DROPPED) {
                try { preferencesManager.setPermHealthAlertAtSync(nowMs) } catch (_: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun checkAccessibilityHealth() {
        try {
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) return
            // Gerbangnya fitur a11y APA PUN yang terpakai
            // (issue #1209): sebelumnya hanya sakelar tamper
            // yang dihitung, sehingga pemakai pantau aplikasi,
            // kata pantau, atau pemakaian layar tanpa
            // /lindungi tak pernah diberi tahu saat layanan
            // aksesibilitas mati — pemantauan berhenti senyap.
            val a11yDipakai = try {
                preferencesManager.a11yTamperEnabled ||
                    preferencesManager.a11yAppAlert ||
                    // Lengan kata pantau mensyaratkan /appwatch
                    // menyala (issue #1269): satu-satunya konsumen
                    // a11y kata itu (scanWatchedContent) juga
                    // mensyaratkannya — kata pantau untuk
                    // notifikasi saja bukan fungsi a11y, jadi
                    // tanpanya gerbang tak boleh menganggap
                    // aksesibilitas sedang dipakai.
                    (preferencesManager.watchKeywords.isNotBlank() &&
                        preferencesManager.a11yAppWatchEnabled) ||
                    // Lengan pemakaian hanya selama datanya
                    // SEGAR (issue #1223): JSON hari terakhir
                    // bertahan selamanya, jadi tanpa syarat
                    // tanggal alert berulang walau semua fitur
                    // a11y sudah dipensiunkan pemilik.
                    (preferencesManager.a11yUsageJson.isNotBlank() &&
                        (preferencesManager.a11yUsageDate == todayKey() ||
                            preferencesManager.a11yUsageDate == todayKey(System.currentTimeMillis() - 86_400_000L)))
            } catch (_: Exception) {
                false
            }
            if (!a11yDipakai) return
            if (!preferencesManager.accessibilityEverEnabled) return
            // Sehat = tercantum DAN ter-bind sungguhan
            // (issue #1505): dulu daftar setelan semata yang
            // dipercaya — layanan tercantum tetapi tak
            // ter-bind (bind dibekukan OEM/crash) dianggap
            // sehat selamanya dan akru screentime berhenti
            // senyap. Tak ter-bind diberi tenggang 15 menit
            // (bind sesudah boot/nyala memang tak seketika),
            // sesudah itu jatuh ke alert yang sama.
            val tercantum = ShotAccessibilityService.isEnabled(this)
            if (tercantum && ShotAccessibilityService.isBound()) {
                if (preferencesManager.a11yDisabledAlertAt != 0L) preferencesManager.a11yDisabledAlertAt = 0L
                if (preferencesManager.a11yUnboundSinceAt != 0L) preferencesManager.a11yUnboundSinceAt = 0L
                return
            }
            if (tercantum) {
                val nowU = System.currentTimeMillis()
                val sejak = try { preferencesManager.a11yUnboundSinceAt } catch (_: Exception) { 0L }
                if (sejak == 0L || sejak > nowU) {
                    try { preferencesManager.a11yUnboundSinceAt = nowU } catch (_: Exception) { }
                    return
                }
                if (nowU - sejak < 15 * 60_000L) return
            } else if (preferencesManager.a11yUnboundSinceAt != 0L) {
                try { preferencesManager.a11yUnboundSinceAt = 0L } catch (_: Exception) { }
            }
            val now = System.currentTimeMillis()
            val last = try { preferencesManager.a11yDisabledAlertAt } catch (_: Exception) { 0L }
            if (last > now) {
                try { preferencesManager.a11yDisabledAlertAt = now } catch (_: Exception) { }
                return
            }
            if (now >= last && now - last < 6 * 60 * 60_000L) return
            // Cap jeda 6 jam SESUDAH kirim berhasil (issue #797):
            // alert ini justru memberi tahu pemilik bahwa mata
            // pemantau mati — tak boleh tertahan jeda saat terbuang.
            val terkirim = sendToTelegramStatus("\u267F <b>Aksesibilitas mati</b>\nPemakaian layar, pantau app, dan proteksi tamper berhenti. Buka Setup di perangkat \u2192 Aktifkan Aksesibilitas, lalu nyalakan lagi \"Pendukung Layar\".") != SendStatus.DROPPED
            if (terkirim) {
                try { preferencesManager.a11yDisabledAlertAt = now } catch (_: Exception) { }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private val permLabels = arrayOf("Baca SMS", "Log panggilan", "Kontak", "Kirim SMS", "Kamera", "Mikrofon", "Lokasi", "Lokasi latar", "Akses notifikasi", "Aksesibilitas", "Baterai tanpa batas")

    private fun permissionRawStates(): BooleanArray {
        val notifEnabled = try { preferencesManager.notifForwardEnabled } catch (_: Exception) { false }
        return booleanArrayOf(
            hasSmsPermission(),
            hasCallLogPermission(),
            hasContactsPermission(),
            hasSendSmsPermission(),
            hasCameraPermission(),
            hasMicPermission(),
            hasFineLocation(),
            com.redeye.parentalmonitor.utils.AppPermissions.hasBackgroundLocation(this),
            !notifEnabled || isNotifForwarding(),
            ShotAccessibilityService.isEnabled(this) && ShotAccessibilityService.isBound(),
            isBatteryExempt()
        )
    }

    private fun hasSmsPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_SMS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun hasCallLogPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_CALL_LOG
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun hasReceiveSmsPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECEIVE_SMS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun hasPhoneStatePermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_PHONE_STATE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun networkSummary(): String {
        return try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return "?"
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "offline"
            val parts = ArrayList<String>()
            when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> parts.add("Wi-Fi")
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> parts.add("seluler")
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> parts.add("ethernet")
                else -> parts.add("tersambung")
            }
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) parts.add("VPN")
            if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) parts.add("tanpa internet")
            parts.joinToString(" · ")
        } catch (_: Exception) {
            "?"
        }
    }

    private fun batterySummary(): String {
        return try {
            val bm = getSystemService(android.os.BatteryManager::class.java) ?: return "?"
            val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            (if (level in 0..100) "$level%" else "?") + if (bm.isCharging) " · charging" else ""
        } catch (_: Exception) {
            "?"
        }
    }

    private fun adminFailedAttempts(): Int {
        return try {
            val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return 0
            val admin = android.content.ComponentName(this, com.redeye.parentalmonitor.receiver.AdminReceiver::class.java)
            if (!dpm.isAdminActive(admin)) return 0
            dpm.currentFailedPasswordAttempts
        } catch (_: Exception) {
            0
        }
    }

    private fun hasCameraPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun isCameraDisabledByPolicy(): Boolean {
        try {
            val dpm = devicePolicySvc ?: return false
            try {
                if (dpm.getCameraDisabled(null)) return true
            } catch (_: Exception) {
            }
            try {
                val admin = android.content.ComponentName(this, com.redeye.parentalmonitor.receiver.AdminReceiver::class.java)
                if (dpm.getCameraDisabled(admin)) return true
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
            return false
        }
        return false
    }

    private fun cameraFailureHint(reason: String?): String {
        if (!hasCameraPermission()) return "Buka Setup dan berikan izin Kamera."
        if (ReportFormat.isCameraPolicyError(reason) || isCameraDisabledByPolicy()) return "Kamera diblokir kebijakan perangkat (aplikasi admin lain, profil kerja, atau kontrol orang tua mematikannya). Periksa Setelan > Keamanan > Aplikasi admin perangkat, cabut pembatasan kamera, atau jeda foto dengan /pause."
        return "Kamera mungkin sedang dipakai aplikasi lain."
    }

    private fun pendingVideoCount(): Int {
        return try {
            antreMedia().listFiles { file ->
                file.isFile && file.length() > 0L && file.name.startsWith("video_") && file.name.endsWith(".mp4") && !isMediaActive(file)
            }?.size ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun pendingPhotoCount(): Int {
        return try {
            antreMedia().listFiles { file ->
                file.isFile && file.length() > 0L && (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && file.name.endsWith(".jpg") && !isMediaActive(file)
            }?.size ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun pendingAudioCount(): Int {
        return try {
            antreMedia().listFiles { file ->
                file.isFile && file.length() > 0L && file.name.startsWith("audio_") && file.name.endsWith(".m4a") && !isMediaActive(file)
            }?.size ?: 0
        } catch (_: Exception) {
            0
        }
    }

    @Volatile
    private var lastLoopRestartAt = 0L
    private val loopRestartLock = Any()

    @Volatile
    private var loopRelaunchJob: Job? = null

    private fun restartAllLoops(fromWatchdog: Boolean = false): Boolean {
        // Mode aman crash-loop: peluncuran ulang penuh
        // ditolak selama gerbang masih aktif — jalur
        // sembuh otomatis tak boleh mengalahkan mode
        // aman. Keluar hanya lewat /resume (jurnal
        // dibersihkan lebih dulu) atau kedaluwarsa
        // yang ditangani watchdog (safeModeNow mati
        // lebih dulu). Poll saja yang disembuhkan.
        if (safeModeNow && safeModeAktif()) {
            try { startCommandPolling() } catch (_: Exception) { }
            return false
        }
        val nowRestart = android.os.SystemClock.elapsedRealtime()
        // Cek-tulis penjaga anti-dobel harus atomik (issue
        // #963): pola lama membaca lalu menulis tanpa kunci —
        // dua pemanggil bersamaan (/restart + heal tahap 3)
        // bisa sama-sama lolos penjaga 10 detik dan saling
        // membatalkan korutin relaunch.
        synchronized(loopRestartLock) {
            if (!fromWatchdog && nowRestart - lastLoopRestartAt < 10_000L) return false
            lastLoopRestartAt = nowRestart
        }
        val oldJobs = listOfNotNull(monitoringJob, cameraJob, commandJob, patrolJob)
        for (job in oldJobs) {
            try {
                job.cancel()
            } catch (_: Exception) {
            }
        }
        idlePolls = 0
        idleSinceElapsed = 0L
        // Backoff perintah/media ikut dibersihkan (issue #849):
        // teardownJobs membersihkannya, restartAllLoops sebelumnya
        // tidak — "/restart" membalas berhasil tetapi polling tetap
        // tertahan sisa backoff 409/429 sampai satu jam. Respons
        // 409/429 berikutnya akan memasangnya lagi bila masih perlu.
        commandBackoffUntil = 0L
        mediaBackoffUntil = 0L
        refreshCreds()
        refreshLoopConfig()
        // Batal+catat relauncher harus atomik (issue #1076):
        // di luar kunci, dua pemanggil bersamaan (watchdog +
        // sembuh-diam) bisa saling menimpa field — satu
        // relauncher jadi yatim tak terlacak teardown dan
        // keduanya menyalakan set loop penuh.
        synchronized(loopRestartLock) {
        try { loopRelaunchJob?.cancel() } catch (_: Exception) { }
        loopRelaunchJob = serviceScope.launch {
            // Tunggu loop lama SUNGGUH berhenti sebelum menyalakan
            // penggantinya (issue #918): batas lama 5 detik lalu
            // jalan terus walau job lama masih hidup membuka
            // jendela dua loop bersamaan (laporan terjadwal bisa
            // dobel). Kini menunggu sampai 12 x 5 detik; sesudah
            // itu tetap dilanjutkan sebagai jalan keluar terakhir
            // agar pemulihan tak tersandera job yang membandel.
            var percobaan = 0
            while (percobaan < 12) {
                val selesai = try {
                    kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                        for (job in oldJobs) job.join()
                        true
                    } == true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                // Selesai yang benar adalah isCompleted (issue
                // #1075): isActive langsung false sesudah
                // cancel() walau badan job belum tuntas —
                // jebakan yang sama yang ditutup #1012 di
                // relaunchAfterJoin — sehingga syarat lama
                // mematahkan tunggu pada percobaan pertama dan
                // jendela 60 detik #918 tak pernah tercapai.
                if (selesai || oldJobs.all { it.isCompleted }) break
                percobaan++
            }
            if (!isActive) return@launch
            startPeriodicLoops()
            startCommandPolling()
            startLoopWatchdog()
            startInitialSync(force = true)
        }
        }
        return true
    }

    private fun startLoopWatchdog() {
        try {
            loopWatchdogJob?.cancel()
        } catch (_: Exception) {
        }
        val watchdog = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            while (isActive && (loopWatchdogJob == null || loopWatchdogJob === self)) {
                try {
                    delay(300_000L)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                try {
                    val initialStuck = initialSyncRunning.get() && initialSyncJob?.isActive != true
                    val nowBeat = android.os.SystemClock.elapsedRealtime()
                    // Plafon rentang vonis wajib menampung
                    // siklus sah TERBESAR (issue #2043,
                    // angka dikoreksi #2054): data maks
                    // 1440 menit (effectiveSyncMillis
                    // men-coerce regangan idle ke
                    // maxOf(base, 30 mnt) sehingga hasilnya
                    // tak pernah melewati basis) dan kamera
                    // maks 240 menit (dasar 60 x regangan
                    // gerak 4). Plafon data 5760 di bawah
                    // adalah wilayah mati yang aman di atas
                    // maksimum sah; plafon yang lebih kecil
                    // dari maksimum sah membuat vonis macet
                    // tak pernah menilai loop yang
                    // menggantung justru di keadaan diam.
                    val monitorStuck = monitoringJob?.isActive == true && monitorBeatAt > 0L && monitorCycleMs in 1L..5760 * 60_000L && nowBeat - monitorBeatAt > monitorCycleMs + 10 * 60_000L
                    val cameraStuck = cameraJob?.isActive == true && cameraBeatAt > 0L && cameraCycleMs in 1L..240 * 60_000L && nowBeat - cameraBeatAt > cameraCycleMs + 10 * 60_000L
                    val commandStuck = commandJob?.isActive == true && commandBeatAt > 0L && commandCycleMs in 1L..1440 * 60_000L && nowBeat - commandBeatAt > commandCycleMs + 10 * 60_000L
                    val patrolStuck = patrolJob?.isActive == true && patrolBeatAt > 0L && patrolCycleMs in 1L..1440 * 60_000L && nowBeat - patrolBeatAt > patrolCycleMs + 10 * 60_000L
                    if (safeModeNow) {
                        if (!safeModeAktif()) {
                            safeModeNow = false
                            try { com.redeye.parentalmonitor.utils.CrashReporter.setSafeModeFlag(this@MonitoringService, false) } catch (_: Exception) { }
                            restartAllLoops(fromWatchdog = true)
                            // Lewat antrean, bukan kirim sebaris
                            // (issue #1963): restartAllLoops
                            // memasang watchdog baru yang
                            // membatalkan job watchdog INI; kirim
                            // sebaris yang menggantung di jaringan
                            // akan mati oleh CancellationException
                            // dan kabar berakhirnya mode aman
                            // hilang. replyLater berbasis antrean
                            // persisten, kebal pembatalan itu --
                            // sama seperti cabang watchdog di
                            // bawahnya.
                            replyLater("\u25B6\uFE0F Mode aman berakhir — semua loop jalan lagi.")
                        } else if (commandJob?.isActive != true || commandStuck) {
                            startCommandPolling()
                        }
                    } else if (awaitingOwnerLogin()) {
                        // Audit 2307: pra-login loop pengumpul
                        // sengaja mati (gerbang startPeriodicLoops)
                        // — watchdog hanya menyembuhkan poll
                        // perintah; restart penuh di sini akan
                        // membatalkan poll tiap 5 menit dan
                        // menghalangi /login, plus mengantre
                        // notis "dead loops" tiap jam.
                        if (commandJob?.isActive != true || commandStuck) {
                            startCommandPolling()
                        }
                    } else if (monitoringJob?.isActive != true || cameraJob?.isActive != true || commandJob?.isActive != true || patrolJob?.isActive != true || initialStuck || monitorStuck || cameraStuck || commandStuck || patrolStuck) {
                        android.util.Log.w("MonitoringService", "Loop watchdog: restarting dead loops")
                        if (initialStuck) initialSyncRunning.set(false)
                        restartAllLoops(fromWatchdog = true)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (loopWatchdogNoticeAt == 0L || now - loopWatchdogNoticeAt > 3_600_000L) {
                            loopWatchdogNoticeAt = now
                            replyLater("\u267B\uFE0F Watchdog restarted dead loops.")
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("MonitoringService", "Loop watchdog error: ${redactToken(e.message)}")
                } catch (_: Throwable) {
                    android.util.Log.e("MonitoringService", "Fatal watchdog error, watchdog survives")
                }
            }
        }
        loopWatchdogJob = watchdog
        watchdog.start()
    }

    private fun finishedRingText(): String {
        return "\uD83D\uDD14 Ring finished."
    }

    private fun acquireOpWakeLock(tag: String, timeoutMs: Long): android.os.PowerManager.WakeLock? {
        return try {
            val pm = powerManagerSvc ?: return null
            pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "RedEye:$tag").apply { setReferenceCounted(false) }.also {
                try {
                    it.acquire(timeoutMs.coerceAtLeast(60_000L))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseOpWakeLock(lock: android.os.PowerManager.WakeLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Exception) {
        }
    }

    private fun releaseVideoWakeLock(lock: android.os.PowerManager.WakeLock?) {
        releaseOpWakeLock(lock)
        if (videoWakeLock === lock) videoWakeLock = null
    }

    private suspend fun ringDevice(seconds: Int) {
        val audioManager = audioManagerSvc
        if (audioManager == null) {
            sendToTelegram("⚠️ Volume tak terbaca, /ring dibatalkan agar tak macet maksimal.")
            return
        }
        val stream = android.media.AudioManager.STREAM_ALARM
        val previous = try {
            audioManager.getStreamVolume(stream)
        } catch (_: Exception) {
            -1
        }
        if (previous < 0) {
            sendToTelegram("⚠️ Volume tak terbaca, /ring dibatalkan agar tak macet maksimal.")
            return
        }
        val ringLock = acquireOpWakeLock("ring", seconds * 1000L + 60_000L)
        try {
            preferencesManager.setRingStateSync(previous, System.currentTimeMillis())
        } catch (_: Exception) {
        }
        var player: android.media.MediaPlayer? = null
        var ringtone: android.media.Ringtone? = null
        try {
            try {
                audioManager.setStreamVolume(stream, audioManager.getStreamMaxVolume(stream), 0)
            } catch (_: Exception) {
            }
            val maxVolume = try { audioManager.getStreamMaxVolume(stream) } catch (_: Exception) { -1 }
            val raisedVolume = try { audioManager.getStreamVolume(stream) } catch (_: Exception) { -1 }
            val volumeShort = maxVolume > 0 && raisedVolume in 0 until maxVolume
            val totalSilence = try {
                val nm = getSystemService(android.app.NotificationManager::class.java)
                nm?.currentInterruptionFilter == android.app.NotificationManager.INTERRUPTION_FILTER_NONE
            } catch (_: Exception) {
                false
            }
            if (totalSilence) {
                sendToTelegram("⚠️ Mode Jangan Ganggu hening total aktif di perangkat ini — dering tak akan terdengar, /ring dibatalkan.")
                return
            }
            val uri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM)
            val ringEndAt = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
            var usePlayer = false
            try {
                player = android.media.MediaPlayer().apply {
                    setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(applicationContext, uri)
                    isLooping = false
                    setOnCompletionListener { mp ->
                        try {
                            if (android.os.SystemClock.elapsedRealtime() < ringEndAt) mp.start()
                        } catch (_: Exception) {
                        }
                    }
                    prepare()
                    start()
                }
                usePlayer = true
            } catch (_: Exception) {
                try {
                    player?.release()
                } catch (_: Exception) {
                }
                player = null
                usePlayer = false
            }
            if (!usePlayer) {
                ringtone = android.media.RingtoneManager.getRingtone(applicationContext, uri)
                if (ringtone == null) {
                    sendToTelegram("⚠️ Gagal berdering (suara alarm tak tersedia).")
                    return
                }
                try {
                    ringtone?.streamType = stream
                } catch (_: Exception) {
                }
                ringtone?.play()
                var everPlaying = try { ringtone?.isPlaying == true } catch (_: Exception) { false }
                val ringEndFallback = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
                while (android.os.SystemClock.elapsedRealtime() < ringEndFallback) {
                    try {
                        if (ringtone?.isPlaying == true) everPlaying = true else ringtone?.play()
                    } catch (_: Exception) {
                    }
                    try {
                        kotlinx.coroutines.delay(1_000L)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    currentCoroutineContext().ensureActive()
                }
                try {
                    if (ringtone?.isPlaying == true) everPlaying = true
                } catch (_: Exception) {
                }
                try {
                    if (everPlaying) {
                        sendToTelegram(if (volumeShort) finishedRingText() + " (volume alarm tak mencapai maks di perangkat ini.)" else finishedRingText())
                    } else {
                        sendToTelegram("⚠️ Gagal berdering (suara alarm tak pernah terdengar di perangkat ini).")
                    }
                } catch (_: Exception) {
                }
                return
            }
            if (volumeShort) {
                sendToTelegram("\uD83D\uDD14 Berdering $seconds dtk\u2026 (volume alarm tak bisa dimaksimalkan di perangkat ini — terbaca $raisedVolume dari maks $maxVolume.)")
            } else {
                sendToTelegram("\uD83D\uDD14 Berdering $seconds dtk\u2026")
            }
            kotlinx.coroutines.delay(seconds * 1000L)
            currentCoroutineContext().ensureActive()
            sendToTelegram(finishedRingText())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            sendToTelegram("\u26A0\uFE0F Gagal berdering.")
        } finally {
            releaseOpWakeLock(ringLock)
            try {
                player?.setOnCompletionListener(null)
            } catch (_: Exception) {
            }
            try {
                player?.stop()
            } catch (_: Exception) {
            }
            try {
                player?.release()
            } catch (_: Exception) {
            }
            try {
                ringtone?.stop()
            } catch (_: Exception) {
            }
            try {
                if (previous >= 0) audioManager.setStreamVolume(stream, previous, 0)
            } catch (_: Exception) {
            }
            try {
                preferencesManager.clearRingStateSync()
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun callInProgressNow(): Boolean {
        // Panggilan VoIP (issue #1497): mode komunikasi
        // audio menandakan panggilan WhatsApp/VoIP aktif —
        // jalur telepon seluler di bawah tak melihatnya,
        // jadi rekaman berjalan menembus panggilan VoIP.
        // Pemeriksaan ini tak butuh izin apa pun.
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            if (am != null && am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION) return true
        } catch (_: Exception) {
        }
        return try {
            if (!hasPhoneStatePermission()) return false
            val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return false
            val state = tm.callState
            state == android.telephony.TelephonyManager.CALL_STATE_RINGING || state == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun recordAndSendAudio(seconds: Int, chatTujuan: String = "") {
        if (!hasMicPermission()) {
            sendToTelegram("⚠️ Izin Mikrofon belum diberikan. Buka Setup dan berikan izin Mikrofon.")
            return
        }
        // Deteksi panggilan mati tanpa izin (issue #1463):
        // callInProgressNow mengembalikan false bila izin
        // status telepon tak ada — perlindungan itu dulu
        // mati SENYAP. Kini diperingatkan sekali per proses.
        if (!hasPhoneStatePermission() && phoneStateWarned.compareAndSet(false, true)) {
            try {
                sendToTelegram("ℹ️ Izin Status Telepon belum diberikan — deteksi panggilan saat merekam tidak aktif; rekaman yang menembus panggilan bisa nyaris senyap.")
            } catch (_: Exception) {
            }
        }
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) {
            sendToTelegram("Dibatasi Telegram (rate limit) — rekaman ditahan lalu dicoba lagi.")
            return
        }
        val pendingAudio = pendingAudioCount()
        if (pendingAudio >= MAX_AUDIO_KEPT) {
            try {
                pruneAudioCache(MAX_AUDIO_KEPT - 1)
            } catch (_: Exception) {
            }
            val pendingAudioNow = pendingAudioCount()
            if (pendingAudioNow >= MAX_AUDIO_KEPT) {
                sendToTelegram("Antrean rekaman penuh (offline). Yang paling lama yang belum terkirim dibuang; rekaman baru dilewati.")
                return
            }
        }
        ensureForegroundTypes()
        val audioLock = acquireOpWakeLock("record", seconds * 1000L + MEDIA_UPLOAD_GRACE_MS + 60_000L)
        val audioFile = File(antreMedia(), "audio_" + System.currentTimeMillis() + "_" + java.util.UUID.randomUUID() + ".m4a")
        val audioTmp = File(antreMedia(), audioFile.name + ".tmp")
        var recorder: android.media.MediaRecorder? = null
        // Atomik: ditulis utas callback perekam, dibaca
        // utas koroutine perekam (issue #1475).
        val galatRekam = java.util.concurrent.atomic.AtomicInteger(0)
        val hentikanRekam = java.util.concurrent.atomic.AtomicBoolean(false)
        var keepForRetry = false
        var audioOutcome: MediaSendOutcome? = null
        markMediaActive(audioFile)
        try {
            recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                android.media.MediaRecorder(this)
            } else {
                android.media.MediaRecorder()
            }
            recorder.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
            // Mutu bicara hemat (issue #1577): tanpa setelan
            // ini bawaan OEM ±128 kbps stereo membuat berkas
            // 5-8x lebih besar dari kebutuhan suara — boros
            // radio saat unggah dan kuota. 32 kbps mono
            // 22,05 kHz jernih untuk bicara/lingkungan;
            // penolakan OEM atas satu nilai tak menggagalkan
            // rekaman (bawaan pabrik berlaku untuk nilai itu).
            try { recorder.setAudioEncodingBitRate(32_000) } catch (_: Exception) { }
            try { recorder.setAudioSamplingRate(22_050) } catch (_: Exception) { }
            try { recorder.setAudioChannels(1) } catch (_: Exception) { }
            recorder.setOutputFile(audioTmp.absolutePath)
            // Pendengar galat perekam (issue #1462): dulu
            // galat tengah rekam (mic direbut aplikasi lain,
            // penyimpanan penuh) tak terdengar sama sekali —
            // baru ketahuan kabur saat stop() gagal.
            recorder.setOnErrorListener { _, what, _ ->
                galatRekam.set(what)
                // Galat tengah rekam mengakhiri rekaman
                // SEGERA (issue #1475): dulu hanya dicatat
                // dan rekaman berjalan sampai durasi penuh.
                hentikanRekam.set(true)
            }
            recorder.setOnInfoListener { _, what, _ ->
                // Kode info peristiwa wajar tak masuk slot
                // galat (issue #1873): durasi/berkas
                // maksimum tercapai, mendekati maksimum,
                // dan berkas lanjutan mulai adalah kabar
                // normal — menulisnya ke galatRekam
                // memvonis rekaman sehat sebagai terganggu
                // di akhir dan berkasnya dibuang.
                if (what != android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED &&
                    what != android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED &&
                    what != android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING &&
                    what != android.media.MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED &&
                    galatRekam.get() == 0) galatRekam.set(what)
            }
            recorder.prepare()
            recorderActive.set(true)
            recorder.start()
            // Penanda rekaman berjalan (issue #1461):
            // bertahan lintas kematian proses agar nyala
            // berikutnya bisa melaporkan rekaman yang
            // terputus, bukan menghilangkannya senyap.
            try {
                java.io.File(antreMedia(), "rekam_aktif.txt").writeText(System.currentTimeMillis().toString())
            } catch (_: Exception) {
            }
            // Amplitudo maksimum selama rekam (issue #1454):
            // nol mutlak di seluruh rekaman = tanda mikrofon
            // dibisukan platform, bukan ruangan hening (lantai
            // derau mic sungguhan tak pernah nol persis).
            var amplitudoMax = 0
            var interruptedByCall = false
            var elapsedRecMs = 0L
            val targetRecMs = seconds * 1000L
            while (elapsedRecMs < targetRecMs) {
                if (hentikanRekam.get()) {
                    try { recorder.stop() } catch (_: Exception) { }
                    try { deleteQuietly(audioTmp) } catch (_: Exception) { }
                    sendToTelegram("⚠️ Rekaman dihentikan di tengah jalan — perekam mengalami galat (" + galatRekam.get() + "); mikrofon mungkin direbut aplikasi lain atau penyimpanan penuh. Berkas belum final dan dibuang.")
                    return
                }
                if (elapsedRecMs > 0L && callInProgressNow()) {
                    interruptedByCall = true
                    break
                }
                val sliceMs = minOf(500L, targetRecMs - elapsedRecMs)
                kotlinx.coroutines.delay(sliceMs)
                elapsedRecMs += sliceMs
                val amp = try { recorder.maxAmplitude } catch (_: Exception) { 0 }
                if (amp > amplitudoMax) amplitudoMax = amp
            }
            if (interruptedByCall) {
                try { recorder.stop() } catch (_: Exception) { }
                try { deleteQuietly(audioTmp) } catch (_: Exception) { }
                sendToTelegram("⚠️ Rekaman dihentikan di tengah jalan — ada panggilan telepon masuk. Rekaman sebagian dibuang.")
                return
            }
            var stopOk = true
            try {
                recorder.stop()
            } catch (_: Exception) {
                stopOk = false
            }
            if (!stopOk) {
                try {
                    deleteQuietly(audioTmp)
                } catch (_: Exception) {
                }
                // Pesan dibedakan (issue #1462): galat yang
                // terdengar di tengah rekam disebut apa
                // adanya agar pemilik bisa bertindak.
                if (galatRekam.get() != 0) {
                    sendToTelegram("⚠️ Rekaman terganggu di tengah jalan (galat perekam " + galatRekam.get() + ") — mikrofon mungkin direbut aplikasi lain atau penyimpanan penuh. Berkas belum final dan dibuang.")
                } else {
                    sendToTelegram("Gagal merekam (rekaman tidak final). Coba lagi.")
                }
                return
            }
            if (!audioTmp.exists() || audioTmp.length() == 0L) {
                try {
                    deleteQuietly(audioTmp)
                } catch (_: Exception) {
                }
                sendToTelegram("Gagal merekam (audio kosong). Coba lagi.")
                return
            }
            val finalized = try {
                deleteQuietly(audioFile)
                audioTmp.renameTo(audioFile)
            } catch (_: Exception) {
                false
            }
            if (!finalized) {
                try {
                    deleteQuietly(audioTmp)
                } catch (_: Exception) {
                }
                sendToTelegram("Gagal menyiapkan rekaman. Coba lagi.")
                return
            }
            recorderActive.set(false)
            // Penanda dicabut SESEudah finalisasi (issue
            // #1471): berkas kini utuh & masuk antrean —
            // kematian proses pada fase unggah berikutnya
            // bukan lagi 'rekaman terputus'. Finally tetap
            // mencabut untuk jalur keluar normal lain.
            try {
                deleteQuietly(java.io.File(antreMedia(), "rekam_aktif.txt"))
            } catch (_: Exception) {
            }
            if (amplitudoMax == 0) {
                try {
                    sendToTelegram("⚠️ Rekaman selesai tetapi TANPA sinyal suara sama sekali (amplitudo nol) — kemungkinan mikrofon dibisukan sistem karena tipe FGS mikrofon belum terpasang (lazim sesudah reboot). Buka aplikasi sekali, lalu coba /record lagi.")
                } catch (_: Exception) {
                }
            }
            // Logout di tengah rekam (issue #2321):
            // berkas final tak boleh antre KEPT lalu
            // terkirim ke sesi login berikut — sama
            // seperti gerbang foto Audit 2245. Buang.
            if (awaitingOwnerLogin()) {
                keepForRetry = false
                deleteQuietly(audioFile)
                return
            }
            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                keepForRetry = true
                audioOutcome = MediaSendOutcome.KEPT
                // Jurnal tujuan tetap ditulis di jalur jeda
                // (issue #1867): tanpa entri ini flush sesudah
                // /resume menyelesaikan tujuan ke chat
                // terkonfigurasi, bukan chat asal perintah.
                simpanTujuanMedia(audioFile, chatTujuan)
                try {
                    sendToTelegram("⏸️ Monitoring dijeda — rekaman disimpan, dikirim sesudah /resume.")
                } catch (_: Exception) {
                }
                return
            }
            simpanTujuanMedia(audioFile, chatTujuan)
            val uploadOutcome = kotlinx.coroutines.withTimeoutOrNull(AUDIO_UPLOAD_TIMEOUT_MS) { sendAudioFile(audioFile, chatTujuan) }
            if (uploadOutcome == null) {
                keepForRetry = true
                audioOutcome = MediaSendOutcome.KEPT
                try {
                    messageQueue.addMessage("\u26A0\uFE0F Unggah rekaman melebihi batas waktu. Berkas disimpan untuk dicoba otomatis.")
                    MessageScheduler.scheduleMessageSend(this)
                } catch (_: Exception) {
                }
                return
            }
            audioOutcome = uploadOutcome
            if (audioOutcome != MediaSendOutcome.KEPT && !audioFile.exists()) hapusTujuanMedia(audioFile)
            when (audioOutcome) {
                MediaSendOutcome.SENT -> {
                    try {
                        sendToTelegram("\uD83C\uDF99\uFE0F Rekaman terkirim (${seconds} dtk).")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    try {
                        flushPendingAudio()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
                MediaSendOutcome.DROPPED -> {
                    keepForRetry = false
                    try {
                        flushPendingAudio()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    sendToTelegram("\u26A0\uFE0F Rekaman dibuang — berkas kosong, tak didukung, atau terlalu besar untuk Telegram.")
                }
                MediaSendOutcome.KEPT -> {
                    if (awaitingOwnerLogin()) {
                        // KEPT karena pra-login (issue
                        // #2321): buang, jangan wariskan ke
                        // sesi login berikut.
                        keepForRetry = false
                        deleteQuietly(audioFile)
                        hapusTujuanMedia(audioFile)
                    } else {
                        keepForRetry = true
                        try {
                            flushPendingAudio()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        sendToTelegram("\u26A0\uFE0F Rekaman jadi tapi gagal dikirim. Berkas disimpan untuk dicoba otomatis.")
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            var stopped = false
            try {
                recorder?.stop()
                stopped = true
            } catch (_: Exception) {
            }
            if (audioOutcome == MediaSendOutcome.SENT) {
                try {
                    messageQueue.addMessage("\uD83C\uDF99\uFE0F Rekaman terkirim (${seconds} dtk).")
                    MessageScheduler.scheduleMessageSend(this)
                } catch (_: Exception) {
                }
            } else if (audioOutcome == MediaSendOutcome.KEPT) {
                keepForRetry = true
                try {
                    messageQueue.addMessage("\u26A0\uFE0F Rekaman jadi tapi gagal dikirim. Berkas disimpan untuk dicoba otomatis.")
                    MessageScheduler.scheduleMessageSend(this)
                } catch (_: Exception) {
                }
            } else {
                val ready = try { audioFile.exists() && audioFile.length() > 0L } catch (_: Exception) { false }
                val finalized = if (ready) {
                    true
                } else if (stopped) {
                    try {
                        deleteQuietly(audioFile)
                        audioTmp.renameTo(audioFile)
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    false
                }
                keepForRetry = finalized && try { audioFile.exists() && audioFile.length() > 0L } catch (_: Exception) { false }
                if (keepForRetry) {
                    // Jurnal tujuan juga di jalur salvage
                    // pembatalan (issue #1878): tanpa entri ini
                    // flush menyelesaikan tujuan ke chat
                    // terkonfigurasi, bukan chat asal perintah —
                    // kelas yang sama dengan jalur jeda #1867.
                    simpanTujuanMedia(audioFile, chatTujuan)
                    try {
                        // Fase dibedakan (issue #2173): berkas
                        // yang SUDAH final saat pembatalan
                        // berarti rekaman selesai penuh dan
                        // yang terputus hanya unggahnya — kabar
                        // "terputus di tengah" menyesatkan
                        // diagnosis pemilik.
                        messageQueue.addMessage(
                            if (ready) "\u26A0\uFE0F Unggah rekaman terputus (layanan dibatalkan/dihentikan). Rekamannya utuh ${seconds} dtk dan disimpan untuk dikirim otomatis."
                            else "\u26A0\uFE0F Rekaman terputus di tengah (layanan dibatalkan/dihentikan). Berkas disimpan untuk dikirim otomatis; durasinya mungkin lebih pendek dari ${seconds} dtk yang diminta."
                        )
                        MessageScheduler.scheduleMessageSend(this)
                    } catch (_: Exception) {
                    }
                } else {
                    try { deleteQuietly(audioTmp) } catch (_: Exception) { }
                }
            }
            throw e
        } catch (e: SecurityException) {
            try { deleteQuietly(audioTmp) } catch (_: Exception) { }
            try { deleteQuietly(audioFile) } catch (_: Exception) { }
            sendToTelegram("\u26A0\uFE0F Izin Mikrofon belum diberikan. Buka Setup dan berikan izin Mikrofon.")
        } catch (e: Exception) {
            try { deleteQuietly(audioTmp) } catch (_: Exception) { }
            try { deleteQuietly(audioFile) } catch (_: Exception) { }
            android.util.Log.e("MonitoringService", "✗ Audio record failed: ${redactToken(e.message)}")
            sendToTelegram("\u26A0\uFE0F Gagal merekam: " + Html.escape(sanitizedCameraError(e.message)) + ".")
        } finally {
            try {
                deleteQuietly(java.io.File(antreMedia(), "rekam_aktif.txt"))
            } catch (_: Exception) {
            }
            recorderActive.set(false)
            releaseOpWakeLock(audioLock)
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
            clearMediaActive(audioFile)
            if (!keepForRetry) {
                try { deleteQuietly(audioTmp) } catch (_: Exception) { }
                try { if (audioFile.exists() && audioFile.length() == 0L) deleteQuietly(audioFile) } catch (_: Exception) { }
            }
            pruneAudioCache(MAX_AUDIO_KEPT)
        }
    }

    private suspend fun sendAudioFile(audioFile: File, chatTujuan: String = ""): MediaSendOutcome {
        try {
            if (!audioFile.exists() || audioFile.length() == 0L) {
                deleteQuietly(audioFile)
                return MediaSendOutcome.DROPPED
            }
            if (awaitingOwnerLogin()) return MediaSendOutcome.KEPT
            if (NetworkUtils.isAuthBlocked(preferencesManager)) return MediaSendOutcome.KEPT
            if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return MediaSendOutcome.KEPT
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return MediaSendOutcome.KEPT
            if (!hasNetwork()) return MediaSendOutcome.KEPT
            val (botToken, chatIdMentah) = sendCreds()
            val chatId = ChatTujuanMedia.resolusi(chatTujuan, replyOverrideChatId, chatIdMentah)
            if (botToken.isEmpty() || chatId.isEmpty()) return MediaSendOutcome.KEPT
            val requestFile = audioFile.asRequestBody("audio/mp4".toMediaTypeOrNull())
            val audioPart = MultipartBody.Part.createFormData("audio", audioFile.name, requestFile)
            val chatIdBody = chatId.toRequestBody("text/plain".toMediaTypeOrNull())
            val ambilAudioMs = try { TimeFmt.mediaNameTimeMs(audioFile.name) } catch (_: Exception) { -1L }
            val caption = ("\uD83C\uDF99\uFE0F " + TimeFmt.full(if (ambilAudioMs > 0L) ambilAudioMs else System.currentTimeMillis()) + labelUlangTakPasti(audioFile)).toRequestBody("text/plain".toMediaTypeOrNull())
            val url = "https://api.telegram.org/bot$botToken/sendAudio"
            // Kunci terjaga selama unggahan (issue #1265):
            // jalur flush memanggil fungsi ini tanpa kunci
            // rekam yang membentang, jadi unggahan ulang bisa
            // terhenti tidur dalam di tengah jalan — pola yang
            // sama seperti foto pada #1208, batasnya mengikuti
            // callTimeout klien media.
            // Penanda tak-pasti ditulis SEBELUM kirim (issue
            // #1671): dulu hanya cabang gagal yang menulisnya,
            // jadi kematian proses sesudah server menerima
            // tetapi sebelum berkas dihapus mengirim ulang
            // media TANPA label duplikat. Caption di atas
            // sudah terbentuk dari keadaan jurnal sebelumnya,
            // jadi label percobaan ini tidak berubah.
            catatUnggahTakPasti(audioFile)
            val audioLock = acquireOpWakeLock("audio", 600_000L)
            val response = try {
                TelegramMediaClient.api.sendAudio(url, chatIdBody, caption, audioPart, konteksMediaBody("audio"))
            } finally {
                releaseOpWakeLock(audioLock)
            }
            // Audit 2277: ok:true saja bukan bukti kirim
            // (gerbang #2261) — tanpa result.message_id
            // yang sah, audio dipertahankan untuk retry,
            // bukan dihapus lalu dinilai terkirim.
            if (response.isSuccessful && response.body()?.ok == true &&
                TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                noteSendOk()
                // Jurnal coba hanya dibersihkan bila isi
                // berkas benar-benar musnah (issue #1839):
                // berkas yang selamat sesudah terkirim akan
                // dikirim ulang flush berikutnya, dan penanda
                // tak-pastinya wajib bertahan agar duplikat
                // berlabel pengiriman ulang (#1671).
                if (deleteQuietly(audioFile)) bersihkanCatatanUnggah(audioFile)
                return MediaSendOutcome.SENT
            }
            val errorFull = try {
                response.errorBody()?.string() ?: ""
            } catch (_: Exception) {
                ""
            }
            if (response.code() == 429) return mediaRateLimitBackoff(errorFull, "Audio")
            return classifyMediaRejection(audioFile, response.code(), errorFull, botToken, chatId, "Audio", "audio")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "✗ Error sending audio to Telegram: ${redactToken(e.message)}")
            catatUnggahTakPasti(audioFile)
            return MediaSendOutcome.KEPT
        }
    }

    // Satu titik reset + notis untuk fase penjaga
    // recordAndSendVideo (issue #1848): tujuh penjaga
    // keluar-awal dulu menyalin pasangan reset
    // recordBusy/recordingKind satu-satu — penjaga baru
    // yang lupa menyalinnya membuat recordBusy macet
    // true permanen karena watchdog perekaman baru
    // lahir SESUDAH fase penjaga. Kini penjaga cukup
    // memanggil ini lalu return.
    private fun batalkanRekamanVideo(kirim: suspend () -> Unit) {
        recordBusy.set(false)
        recordingKind = ""
        serviceScope.launch { kirim() }
    }

    private fun recordAndSendVideo(seconds: Int, chatTujuan: String = "") {
        if (NetworkUtils.isAuthBlocked(preferencesManager)) {
            batalkanRekamanVideo {
                sendToTelegram("Token ditolak — video ditahan sampai token diperbaiki di Setup.")
            }
            return
        }
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) {
            batalkanRekamanVideo {
                sendToTelegram("Dibatasi Telegram (rate limit) — video ditahan lalu dicoba lagi.")
            }
            return
        }
        ensureForegroundTypes()
        if (!hasCameraPermission()) {
            batalkanRekamanVideo {
                sendToTelegram("⚠️ Izin Kamera belum diberikan. Buka Setup dan berikan izin Kamera.")
            }
            return
        }
        if (!hasMicPermission()) {
            batalkanRekamanVideo {
                sendToTelegram("⚠️ Izin Mikrofon belum diberikan. Buka Setup dan berikan izin Mikrofon.")
            }
            return
        }
        if (cameraBusy.get()) {
            batalkanRekamanVideo {
                sendToTelegram("⚠️ Kamera sedang dipakai untuk foto, coba /recordvideo lagi sebentar.")
            }
            return
        }
        if (isCameraDisabledByPolicy()) {
            autoPausePhotosOnPolicyBlock()
            val blockers = cameraBlockingAdmins()
            batalkanRekamanVideo {
                sendToTelegram("⚠️ Video diblokir kebijakan perangkat (CAMERA_DISABLED). " + policyFailureHint(blockers))
            }
            return
        }
        if (pendingVideoCount() >= MAX_VIDEO_KEPT) {
            try {
                pruneVideoCache(MAX_VIDEO_KEPT - 1)
            } catch (_: Exception) {
            }
            if (pendingVideoCount() >= MAX_VIDEO_KEPT) {
                batalkanRekamanVideo {
                    if (videoFlushBusy.get()) {
                        sendToTelegram("⏳ Sedang mengirim video tertunda, coba lagi sebentar.")
                    } else {
                        sendToTelegram("⚠️ Antrean video penuh (offline). Yang paling lama yang belum terkirim dibuang; video baru dilewati.")
                    }
                }
                return
            }
        }
        val attempt = videoAttempt.incrementAndGet()
        val videoLock = acquireOpWakeLock("recordvideo", seconds * 1000L + MEDIA_UPLOAD_GRACE_MS + 60_000L)
        videoWakeLock = videoLock
        videoWatchdog?.cancel()
        val wd = serviceScope.launch {
            delay(seconds * 1000L + 120_000L)
            if (videoAttempt.get() == attempt && recordBusy.compareAndSet(true, false)) {
                recorderActive.set(false)
                recordingKind = ""
                videoAttempt.incrementAndGet()
                try { cameraService.forceReset() } catch (_: Exception) { }
                releaseVideoWakeLock(videoLock)
                android.util.Log.w("MonitoringService", "Video watchdog: recording did not finish, flag reset")
                sendToTelegram("⚠️ Perekaman video tak menjawab (timeout). Coba /recordvideo lagi.")
            }
        }
        videoWatchdog = wd
        recorderActive.set(true)
        try {
            cameraService.captureVideo(
                durationMs = seconds * 1000L,
                lensFacing = selectedLensFacing(),
                onVideoTaken = { videoFile ->
                    if (videoAttempt.get() != attempt) {
                        try { videoFile.delete() } catch (_: Exception) { }
                        return@captureVideo
                    }
                    videoAttempt.incrementAndGet()
                    try { wd.cancel() } catch (_: Exception) { }
                    recorderActive.set(false)
                    // Logout di tengah rekam (issue #2321):
                    // buang berkas final, jangan antre KEPT
                    // untuk sesi login berikut.
                    if (awaitingOwnerLogin()) {
                        deleteQuietly(videoFile)
                        releaseVideoWakeLock(videoLock)
                        recordBusy.set(false)
                        recordingKind = ""
                        return@captureVideo
                    }
                    markMediaActive(videoFile)
                    // Jurnal tujuan sinkron sebelum lompatan
                    // launch (issue #1881): berkas sudah final
                    // (CameraService me-rename sebelum callback);
                    // alasan sama dengan jalur foto.
                    simpanTujuanMedia(videoFile, chatTujuan)
                    serviceScope.launch {
                        try {
                            if (try { preferencesManager.monitoringPaused } catch (_: Exception) { false }) {
                                // Jurnal tujuan seperti cabang
                                // tak-jeda (issue #1867).
                                simpanTujuanMedia(videoFile, chatTujuan)
                                sendToTelegram("⏸️ Monitoring dijeda — video disimpan, dikirim sesudah /resume.")
                            } else if (videoFile.length() > MAX_VIDEO_BYTES) {
                                deleteQuietly(videoFile)
                                // Jurnal tujuan ikut dibersihkan
                                // (issue #1902): berkas tak akan
                                // pernah di-flush, entri yatimnya
                                // bisa mengusir entri antre lain.
                                hapusTujuanMedia(videoFile)
                                sendToTelegram("⚠️ Video terlalu besar (>${MAX_VIDEO_BYTES / (1024L * 1024L)} MB). Coba /recordvideo dengan detik lebih sedikit.")
                            } else {
                                val usedSnapshot = try { cameraService.lastLensFacing } catch (_: Exception) { -1 }
                                val askedSnapshot = try { selectedLensFacing() } catch (_: Exception) { -1 }
                                simpanTujuanMedia(videoFile, chatTujuan)
                                val uploadOutcome = kotlinx.coroutines.withTimeoutOrNull(VIDEO_UPLOAD_TIMEOUT_MS) { sendVideoFile(videoFile, chatTujuan) }
                                when (uploadOutcome ?: MediaSendOutcome.KEPT) {
                                    MediaSendOutcome.SENT -> {
                                        if (!videoFile.exists()) hapusTujuanMedia(videoFile)
                                        sendToTelegram("🎥 Video terkirim (${seconds} dtk).")
                                        // Pemberitahuan lensa cadangan
                                        // seperti jalur foto (issue #1266):
                                        // video dari lensa lain daripada
                                        // yang diminta tak lagi senyap.
                                        try {
                                            val used = usedSnapshot
                                            val asked = askedSnapshot
                                            if (used != -1 && asked != -1 && used != asked) {
                                                val name = when (used) {
                                                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "belakang"
                                                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "depan"
                                                    else -> "lain"
                                                }
                                                sendToTelegram("🎥 Lensa yang diminta tak ada, dipakai kamera $name.")
                                            }
                                        } catch (_: Exception) {
                                        }
                                        flushPendingVideos()
                                    }
                                    MediaSendOutcome.DROPPED -> {
                                        // Berkas sudah dihapus
                                        // sendVideoFile: entrinya
                                        // ikut dibuang (issue
                                        // #1747), pola cabang SENT.
                                        if (!videoFile.exists()) hapusTujuanMedia(videoFile)
                                        try { flushPendingVideos() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                                        sendToTelegram("⚠️ Video dibuang — berkas kosong, tak didukung, atau terlalu besar untuk Telegram.")
                                    }
                                    MediaSendOutcome.KEPT -> {
                                        if (awaitingOwnerLogin()) {
                                            deleteQuietly(videoFile)
                                            hapusTujuanMedia(videoFile)
                                        } else {
                                            try { flushPendingVideos() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                                            sendToTelegram("⚠️ Video jadi tapi gagal dikirim. Berkas disimpan untuk dicoba otomatis.")
                                        }
                                    }
                                }
                            }
                        } finally {
                            clearMediaActive(videoFile)
                            releaseVideoWakeLock(videoLock)
                            recordBusy.set(false)
                            recordingKind = ""
                        }
                    }
                },
                onError = { e ->
                    if (videoAttempt.get() != attempt) return@captureVideo
                    videoAttempt.incrementAndGet()
                    try { wd.cancel() } catch (_: Exception) { }
                    releaseVideoWakeLock(videoLock)
                    recordBusy.set(false)
                    recorderActive.set(false)
                    recordingKind = ""
                    serviceScope.launch {
                        sendToTelegram("⚠️ Gagal merekam video: " + Html.escape(sanitizedCameraError(e.message)))
                    }
                },
                timeoutMs = seconds * 1000L + 60_000L
            )
        } catch (e: Exception) {
            videoAttempt.incrementAndGet()
            try { wd.cancel() } catch (_: Exception) { }
            releaseVideoWakeLock(videoLock)
            recordBusy.set(false)
            recorderActive.set(false)
            recordingKind = ""
            android.util.Log.e("MonitoringService", "✗ Error in recordAndSendVideo: ${redactToken(e.message)}")
            serviceScope.launch {
                sendToTelegram("⚠️ Gagal merekam video.")
            }
        }
    }

    private suspend fun sendVideoFile(videoFile: File, chatTujuan: String = ""): MediaSendOutcome {
        try {
            if (!videoFile.exists() || videoFile.length() == 0L) {
                deleteQuietly(videoFile)
                return MediaSendOutcome.DROPPED
            }
            if (awaitingOwnerLogin()) return MediaSendOutcome.KEPT
            if (NetworkUtils.isAuthBlocked(preferencesManager)) return MediaSendOutcome.KEPT
            if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return MediaSendOutcome.KEPT
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return MediaSendOutcome.KEPT
            if (!hasNetwork()) {
                android.util.Log.w("MonitoringService", "No network - video saved for later")
                return MediaSendOutcome.KEPT
            }
            val (botToken, chatIdMentah) = sendCreds()
            val chatId = ChatTujuanMedia.resolusi(chatTujuan, replyOverrideChatId, chatIdMentah)
            if (botToken.isEmpty() || chatId.isEmpty()) {
                android.util.Log.e("MonitoringService", "Bot credentials missing")
                return MediaSendOutcome.KEPT
            }
            val requestFile = videoFile.asRequestBody("video/mp4".toMediaTypeOrNull())
            val videoPart = MultipartBody.Part.createFormData("video", videoFile.name, requestFile)
            val chatIdBody = chatId.toRequestBody("text/plain".toMediaTypeOrNull())
            val ambilVideoMs = try { TimeFmt.mediaNameTimeMs(videoFile.name) } catch (_: Exception) { -1L }
            val caption = ("🎥 " + TimeFmt.full(if (ambilVideoMs > 0L) ambilVideoMs else System.currentTimeMillis()) + labelUlangTakPasti(videoFile)).toRequestBody("text/plain".toMediaTypeOrNull())
            val url = "https://api.telegram.org/bot$botToken/sendVideo"
            // Kunci terjaga selama unggahan (issue #1265):
            // sama seperti audio di atas — jalur flush tak
            // memegang kunci rekam yang membentang.
            // Penanda tak-pasti ditulis SEBELUM kirim (issue
            // #1671): dulu hanya cabang gagal yang menulisnya,
            // jadi kematian proses sesudah server menerima
            // tetapi sebelum berkas dihapus mengirim ulang
            // media TANPA label duplikat. Caption di atas
            // sudah terbentuk dari keadaan jurnal sebelumnya,
            // jadi label percobaan ini tidak berubah.
            catatUnggahTakPasti(videoFile)
            val videoLock = acquireOpWakeLock("video", 600_000L)
            val response = try {
                TelegramMediaClient.api.sendVideo(url, chatIdBody, caption, videoPart, konteksMediaBody("video"))
            } finally {
                releaseOpWakeLock(videoLock)
            }
            // Audit 2277: ok:true saja bukan bukti kirim
            // (gerbang #2261) — tanpa result.message_id
            // yang sah, video dipertahankan untuk retry,
            // bukan dihapus lalu dinilai terkirim.
            if (response.isSuccessful && response.body()?.ok == true &&
                TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "✓ Video sent successfully!")
                noteSendOk()
                // Jurnal coba hanya dibersihkan bila isi
                // berkas benar-benar musnah (issue #1839):
                // berkas yang selamat sesudah terkirim akan
                // dikirim ulang flush berikutnya, dan penanda
                // tak-pastinya wajib bertahan agar duplikat
                // berlabel pengiriman ulang (#1671).
                if (deleteQuietly(videoFile)) bersihkanCatatanUnggah(videoFile)
                return MediaSendOutcome.SENT
            }
            val errorFull = try {
                response.errorBody()?.string() ?: ""
            } catch (e: Exception) {
                ""
            }
            if (response.code() == 429) return mediaRateLimitBackoff(errorFull, "Video")
            return classifyMediaRejection(videoFile, response.code(), errorFull, botToken, chatId, "Video", "video")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "✗ Error sending video to Telegram: ${redactToken(e.message)}")
            catatUnggahTakPasti(videoFile)
            return MediaSendOutcome.KEPT
        }
    }

    // Putar berkas ke belakang antrean sesudah timeout flush
    // (issue #824); kegagalan rotasi harus terlihat (issue
    // #856). Dipakai bersama ketiga jalur flush (issue #985).
    private fun rotateFlushFile(file: File) {
        val diputar = try { file.setLastModified(System.currentTimeMillis()) } catch (_: Exception) { false }
        if (!diputar) {
            android.util.Log.w("MonitoringService", "Rotasi flush gagal (mtime ditolak): ${file.name}")
        }
    }

    // KEPT yang bukan percobaan unggah (issue #2362):
    // pra-login, rate-limit global, atau kredensial
    // kosong membuat fungsi kirim mengembalikan KEPT
    // sebelum unggahan dicoba — flush yang tetap
    // menghitungnya membakar anggaran percobaan sampai
    // berkas dihapus tanpa pernah diunggah. Pintu flush
    // dan cabang KEPT memeriksa ini dan berhenti tanpa
    // menambah upaya.
    private fun mediaTertahanBukanPercobaan(file: File? = null): Boolean {
        if (awaitingOwnerLogin()) return true
        if (NetworkUtils.rateLimitedRemainMs() > 0L) return true
        val (botToken, chatIdMentah) = sendCreds()
        if (botToken.isEmpty()) return true
        val tujuan = if (file != null) bacaTujuanMedia(file) else ""
        return ChatTujuanMedia.resolusi(tujuan, replyOverrideChatId, chatIdMentah).isEmpty()
    }

    // Kerangka flush media bersama (issue #985): dulu
    // flushPendingVideos dan flushPendingAudio menyalin
    // kerangka yang sama baris demi baris. flushPendingPhotos
    // tetap terpisah — logika foto tertahan per berkasnya
    // memang berbeda, bukan salinan.
    private suspend fun flushMediaSkeleton(
        busy: java.util.concurrent.atomic.AtomicBoolean,
        max: Int,
        prefix: String,
        ext: String,
        maxBytes: Long,
        send: suspend (File, String) -> MediaSendOutcome,
        droppedSummary: (Int) -> String,
        prune: (List<File>?) -> Unit
    ) {
        if (mediaTertahanBukanPercobaan()) return
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return
        if (dataSaverDeferMedia()) return
        // Tahan saat daya rendah (keputusan pemilik
        // 2026-11-11, desain hemat baterai): unggahan
        // antrean tidak mendesak dan radio pemakan daya
        // besar — berkas tetap di antrean, terkirim saat
        // mengisi daya atau daya pulih (flush berjalan
        // lagi tiap putaran loop pemantau).
        if (lowPowerActive()) return
        if (!busy.compareAndSet(false, true)) return
        var dropped = 0
        var progress = false
        var lastFullListing: List<File>? = null
        try {
            if (!hasNetwork()) return
            val flushDeadline = android.os.SystemClock.elapsedRealtime() + MEDIA_FLUSH_DEADLINE_MS
            var batches = 0
            val attempted = HashSet<String>()
            // Potret listing flush ini (issue #1773):
            // dibangun sekali, dipakai semua batch —
            // sebelumnya tiap batch mengulang listFiles
            // + sortir hanya untuk membuang yang sudah
            // dicoba. Berkas yang tiba di tengah flush
            // tertahan gerbang umur dan ikut flush
            // berikutnya.
            var snapshotFlush: List<File>? = null
            drain@ while (batches < 3) {
                val pending = try {
                    val all = snapshotFlush ?: (antreMedia().listFiles { file ->
                        file.isFile && file.name.startsWith(prefix) && file.name.endsWith(ext)
                    }?.sortedBy { it.lastModified() } ?: break@drain).also { snapshotFlush = it }
                    lastFullListing = all
                    all.filter { it.absolutePath !in attempted }.take(max)
                } catch (e: Exception) {
                    break@drain
                }
                if (pending.isEmpty()) break@drain
                val now = System.currentTimeMillis()
                var batchProgress = false
                for (file in pending) {
                    // Cek ulang keadaan terukur per berkas
                    // (issue #1550): dulu keadaan hanya
                    // dinilai sekali di pintu flush — jaringan
                    // berpindah ke seluler di tengah flush
                    // membuat sisa unggahan besar berjalan
                    // lewat kuota seluler. Cache 15 dtk pada
                    // dataSaverDeferMedia membatasi keter-
                    // lambatan deteksi tanpa memanggil API
                    // jaringan per berkas.
                    if (dataSaverDeferMedia()) break@drain
                    // Daya bisa jatuh di tengah flush juga:
                    // sisa unggahan berhenti, lanjut flush
                    // berikutnya sesudah daya pulih.
                    if (lowPowerActive()) break@drain
                    if (isMediaActive(file)) continue
                    // Umur negatif (cap masa depan sesudah
                    // jam dimundurkan) BUKAN 'terlalu baru'
                    // (issue #1539): dulu selisih negatif
                    // lolos syarat <10 dtk sehingga berkas
                    // dilewati semua flush sampai jam dinding
                    // mengejar — tertunda senyap berjam-jam.
                    val umurBerkas = now - file.lastModified()
                    if (umurBerkas in 0L until 10_000L) continue
                    if (!file.exists() || file.length() == 0L) {
                        deleteQuietly(file)
                        // Buang terminal membersihkan ketiga
                        // jurnal juga di cabang ini (issue #1809,
                        // sisa #1796).
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        bersihkanCatatanUnggah(file)
                        // Ikut terhitung terbuang (issue
                        // #1760): ringkasan pemilik menyebut
                        // jumlah berkas yang dibuang.
                        // Pembuangan terminal WAJIB tercatat
                        // sudah dicoba (issue #1794): potret
                        // menetap #1773 akan menawarkannya lagi
                        // di batch berikutnya dan menghitungnya
                        // berulang sampai 3x.
                        attempted.add(file.absolutePath)
                        dropped++
                        batchProgress = true
                        progress = true
                        continue
                    }
                    // Terlalu besar untuk Telegram (issue #848,
                    // hanya video yang punya batas): jalur kirim
                    // langsung menolaknya, tetapi jalur flush
                    // sebelumnya mengunggah ulang selamanya —
                    // buang sekali dan hitung sebagai dropped.
                    if (maxBytes > 0 && file.length() > maxBytes) {
                        deleteQuietly(file)
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        bersihkanCatatanUnggah(file)
                        // Tercatat sudah dicoba (issue #1794),
                        // sama seperti cabang kosong di atas.
                        attempted.add(file.absolutePath)
                        dropped++
                        batchProgress = true
                        progress = true
                        continue
                    }
                    val remainMs = flushDeadline - android.os.SystemClock.elapsedRealtime()
                    if (remainMs < MEDIA_FLUSH_MIN_START_MS) break@drain
                    attempted.add(file.absolutePath)
                    // Tandai aktif selama unggahan flush
                    // (issue #1410): /cleanup dan penghapus
                    // lain melewati berkas aktif, tetapi
                    // unggahan flush dulu tak pernah ditandai
                    // — penjaga mereka buta terhadap unggahan
                    // yang justru menyasar berkas tua.
                    markMediaActive(file)
                    val result = try {
                        kotlinx.coroutines.withTimeoutOrNull(remainMs) { send(file, bacaTujuanMedia(file)) }
                    } finally {
                        clearMediaActive(file)
                    }
                    if (result == null) {
                        // Timeout ikut anggaran percobaan
                        // (issue #2320): dulu hanya dirotasi,
                        // berkas yang selalu timeout diunggah
                        // ulang penuh tiap flush selamanya.
                        if (tambahUpayaMedia(file)) {
                            if (deleteQuietly(file)) {
                                hapusTujuanMedia(file)
                                hapusUpayaMedia(file)
                                bersihkanCatatanUnggah(file)
                                dropped++
                                batchProgress = true
                                progress = true
                            }
                        } else {
                            rotateFlushFile(file)
                        }
                        continue
                    }
                    if (result == MediaSendOutcome.KEPT) {
                        // KEPT gerbang bukan percobaan
                        // (issue #2362): keadaan berubah di
                        // tengah flush (logout/rate-limit/
                        // kredensial kosong) — berhenti
                        // tanpa membakar anggaran berkas ini
                        // maupun berikutnya.
                        if (mediaTertahanBukanPercobaan(file)) break@drain
                        // Anggaran percobaan (issue #1748):
                        // berkas yang selalu KEPT akhirnya
                        // dibuang + dihitung terbuang, bukan
                        // diunggah ulang selamanya.
                        if (tambahUpayaMedia(file)) {
                            // Gerbang sukses hapus (issue
                            // #1836): jurnal hanya dibersihkan
                            // dan berkas hanya dihitung terbuang
                            // bila isinya benar-benar musnah;
                            // gagal hapus total = berkas
                            // selamat dengan jurnalnya utuh.
                            if (deleteQuietly(file)) {
                                hapusTujuanMedia(file)
                                hapusUpayaMedia(file)
                                // Jurnal coba ikut dibersihkan
                                // (issue #1796): berkas terbuang
                                // terminal tak boleh menyisakan
                                // entri yatim di media_coba.txt.
                                bersihkanCatatanUnggah(file)
                                dropped++
                                batchProgress = true
                                progress = true
                            }
                        }
                        continue
                    }
                    // Ketiga jurnal hanya dibersihkan bila
                    // berkas sudah tidak ada (issue #1839):
                    // berkas yang selamat sesudah terkirim
                    // akan dikirim ulang — jurnal tujuannya
                    // wajib bertahan agar duplikat meluncur
                    // ke chat tangkapan asal (#1720), bukan
                    // chat terkonfigurasi, dan jurnal cobanya
                    // menjaga label pengiriman ulang (#1671).
                    if (!file.exists()) {
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        // Jurnal coba ikut dibersihkan di blok
                        // pasca-kirim skeleton juga (issue #1809):
                        // flush foto sudah melakukannya, dan hasil
                        // DROPPED non-classify bisa menyisakan
                        // entri coba lama.
                        bersihkanCatatanUnggah(file)
                    }
                    monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                    batchProgress = true
                    progress = true
                    if (result == MediaSendOutcome.DROPPED) dropped++
                    kotlinx.coroutines.delay(500)
                }
                if (!batchProgress) break@drain
                batches++
            }
            if (dropped > 0) {
                try {
                    messageQueue.addMessage(droppedSummary(dropped), true)
                    MessageScheduler.scheduleMessageSend(this)
                } catch (_: Exception) {
                }
            }
        } finally {
            busy.set(false)
            if (progress || dropped > 0) prune(lastFullListing)
        }
    }

    private suspend fun flushPendingVideos(max: Int = 3) {
        flushMediaSkeleton(
            busy = videoFlushBusy,
            max = max,
            prefix = "video_",
            ext = ".mp4",
            maxBytes = MAX_VIDEO_BYTES,
            send = { f, t -> sendVideoFile(f, t) },
            droppedSummary = { n -> "⚠️ $n berkas video tak bisa dikirim (kosong/tak didukung/terlalu besar) — dibuang." },
            prune = { pruneVideoCache(MAX_VIDEO_KEPT, it) }
        )
    }


    // Penjaga jam mundur untuk prune (issue #1510): umur
    // dinilai dari cap jam DINDING di nama berkas. Bila ada
    // cap yang melampaui sekarang (+toleransi 5 menit),
    // jam perangkat nyata pernah maju lalu mundur — dalam
    // keadaan itu berkas terbaru bercap terkecil dan akan
    // terbuang lebih dulu. Prune DITUNDA seluruhnya;
    // luapan kuota sementara lebih baik daripada membuang
    // bukti terbaru secara permanen.
    // Contoh jam ganda untuk penjaga sapuan kecil_*
    // (issue #1985): umur temp diukur dari jam dinding,
    // dan loncatan jam MAJU (koreksi NTP/manual) membuat
    // semua temp tampak menua seketika -- temp yang
    // sedang diunggah bisa ikut terhapus. Contoh
    // (dinding, elapsed) diperbarui tiap pemeriksaan;
    // selisih dinding yang jauh melampaui selisih
    // elapsed berarti jam melompat, dan sapuan ronde
    // ini dilewati. Pasangan arah mundur sudah dijaga
    // pruneDitundaJamMundur di bawah.
    @Volatile private var contohJamDinding = 0L
    @Volatile private var contohJamElapsed = 0L

    // Penanda loncatan terakhir (issue #1993): sesudah
    // loncatan terdeteksi, sapuan ditahan sampai jam
    // monoton berjalan satu jendela ambang penuh --
    // penjaga sekali-ronde saja tak cukup, karena
    // contoh yang ditimpa pasca-loncatan membuat
    // sapuan berikutnya buta dan temp pra-loncatan
    // yang masih diunggah tampak menua seketika.
    @Volatile private var lompatanTerakhirElapsed = -1L

    private fun jamDindingMelompatMaju(): Boolean {
        val w = System.currentTimeMillis()
        val e = android.os.SystemClock.elapsedRealtime()
        val w0 = contohJamDinding
        val e0 = contohJamElapsed
        contohJamDinding = w
        contohJamElapsed = e
        // Divergensi dinilai SEBELUM pintas tahan
        // (issue #1998): loncatan kedua di dalam jendela
        // tahan harus memperpanjang tahan. Bentuk lama
        // memperbarui contoh di cabang tahan lalu
        // mengembalikan true tanpa mencatat loncatan
        // baru, jadi tahan pertama habis di jadwal lama
        // dan temp yang lahir di antara dua loncatan
        // terbaca tua oleh loncatan kedua.
        if (w0 != 0L && (w - w0) - (e - e0) > 300_000L) {
            lompatanTerakhirElapsed = e
            return true
        }
        if (lompatanTerakhirElapsed >= 0L && e - lompatanTerakhirElapsed < 3_600_000L) return true
        return false
    }

    private fun pruneDitundaJamMundur(awalan: List<String>, akhiran: String): Boolean {
        return try {
            val now = System.currentTimeMillis()
            antreMedia().listFiles { f ->
                f.isFile && awalan.any { f.name.startsWith(it) } && f.name.endsWith(akhiran)
            }?.any { f ->
                val t = try { TimeFmt.mediaNameTimeMs(f.name) } catch (_: Exception) { -1L }
                t > now + 300_000L
            } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun pruneVideoCache(maxKept: Int, known: List<File>? = null) {
        if (!pruneBusy.compareAndSet(false, true)) return
        try { pruneVideoCacheInti(maxKept, known) } finally { pruneBusy.set(false) }
    }

    // Inti prune bersama video + audio (issue #1847): kedua
    // badannya dulu kembar nyaris kata per kata, jadi aturan
    // jurnal #1831/#1836/#1839 wajib mendarat dua kali. Beda
    // nyata hanya parameternya. Sapuan tmp audio kini juga
    // di dalam try batin (dulu di luar): kegagalan daftar tmp
    // tak lagi membatalkan seluruh prune audio, menyamai
    // bentuk video.
    private fun pruneMediaCacheInti(
        maxKept: Int,
        known: List<File>?,
        flushBusy: AtomicBoolean,
        prefix: String,
        ext: String,
        tmpSuffix: String,
        tmpMaxAgeMs: Long,
        label: String
    ) {
        if (flushBusy.get()) return
        if (pruneDitundaJamMundur(listOf(prefix), ext)) return
        try {
            try {
                // Penjaga loncatan maju (issue #1994):
                // tmp perekam video/audio sedang DITULIS
                // selama perekaman (video sampai 167
                // detik) -- loncatan maju melewati ambang
                // tak boleh menghapusnya di tengah tulis,
                // renameTo sesudahnya akan gagal dan
                // rekaman hilang.
                if (!jamDindingMelompatMaju()) {
                    antreMedia().listFiles { file ->
                        file.isFile && file.name.startsWith(prefix) && file.name.endsWith(tmpSuffix) && System.currentTimeMillis() - file.lastModified() > tmpMaxAgeMs
                    }?.forEach { deleteQuietly(it) }
                }
            } catch (_: Exception) {
            }
            // Korban berdasar umur sebenarnya dari nama
            // berkas (issue #1206, pola #891 di prune foto):
            // lastModified ditulis ulang rotasi flush,
            // sehingga berkas tua yang gagal terus tampak
            // baru dan lolos buangan.
            // Daftar known disaring keberadaannya (issue
            // #1795): potret awal flush memuat berkas yang
            // sudah TERKIRIM dan terhapus selama flush —
            // tanpa saringan ini mereka ikut terhitung isi
            // cache dan divonis "dibuang (cache penuh)".
            val files = (known?.filter { it.exists() } ?: antreMedia().listFiles { file ->
                file.isFile && file.name.startsWith(prefix) && file.name.endsWith(ext)
            }?.toList())
                ?.map { file ->
                    val t = try { TimeFmt.mediaNameTimeMs(file.name) } catch (_: Exception) { -1L }
                    (if (t > 0L) t else file.lastModified()) to file
                }
                ?.sortedBy { it.first }
                ?.map { it.second }
                ?.filter { !isMediaActive(it) } ?: return
            // Korban disaring aktif SEKALI lagi di titik
            // pemilihan (issue #1821): saringan di daftar
            // awal dinilai sebelum pengurutan, jadi berkas
            // yang baru mulai diunggah flush lain sesudah
            // itu bisa ikut terpilih tanpa saringan ini.
            val dropped = files.dropLast(maxKept).filter { !isMediaActive(it) }
            if (dropped.isEmpty()) return
            // Entri tujuan korban ikut dibuang (issue #1747).
            // Ketiga jurnal dibersihkan (issue #1779,
            // dilengkapi jurnal coba di #1796):
            // jalur flush selalu membersihkan upaya +
            // tujuan; prune yang hanya membersihkan
            // tujuan meninggalkan entri upaya yatim
            // di media_upaya.txt sampai terdesak plafon.
            // Jurnal hanya dibersihkan untuk korban yang
            // isinya benar-benar musnah (issue #1831):
            // berkas yang isinya selamat tetap antre, jadi
            // entri tujuan, upaya, dan cobanya harus tetap
            // tinggal agar flush berikutnya mengirim ke
            // tujuan tangkapan asal, bukan chat konfigurasi.
            var terhapus = 0
            for (korban in dropped) {
                if (deleteQuietly(korban)) {
                    terhapus++
                    hapusUpayaMedia(korban)
                    hapusTujuanMedia(korban)
                    bersihkanCatatanUnggah(korban)
                }
            }
            if (terhapus == 0) return
            try {
                messageQueue.addMessage("⚠️ $terhapus berkas $label dibuang (cache penuh).", true)
                MessageScheduler.scheduleMessageSend(this)
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }


    private fun pruneVideoCacheInti(maxKept: Int, known: List<File>? = null) {
        pruneMediaCacheInti(
            maxKept = maxKept, known = known, flushBusy = videoFlushBusy,
            prefix = "video_", ext = ".mp4", tmpSuffix = ".mp4.tmp",
            tmpMaxAgeMs = 3_600_000L, label = "video")
    }

    private suspend fun flushPendingAudio(max: Int = 5) {
        flushMediaSkeleton(
            busy = audioFlushBusy,
            max = max,
            prefix = "audio_",
            ext = ".m4a",
            maxBytes = 0L,
            send = { f, t -> sendAudioFile(f, t) },
            droppedSummary = { n -> "\u26A0\uFE0F $n berkas rekaman tak bisa dikirim (kosong/tak didukung/terlalu besar) — dibuang." },
            prune = { pruneAudioCache(MAX_AUDIO_KEPT, it) }
        )
    }


    private fun pruneAudioCache(maxKept: Int, known: List<File>? = null) {
        if (!pruneBusy.compareAndSet(false, true)) return
        try { pruneAudioCacheInti(maxKept, known) } finally { pruneBusy.set(false) }
    }

    private fun pruneAudioCacheInti(maxKept: Int, known: List<File>? = null) {
        pruneMediaCacheInti(
            maxKept = maxKept, known = known, flushBusy = audioFlushBusy,
            prefix = "audio_", ext = ".m4a", tmpSuffix = ".tmp",
            tmpMaxAgeMs = 6 * 60 * 60_000L, label = "rekaman")
    }

    private fun canonicalPhoneDigits(raw: String): String {
        var d = raw.filter { it.isDigit() }
        if (d.startsWith("62") && d.length >= 10) d = "0" + d.substring(2)
        else if (d.startsWith("8") && d.length >= 9) d = "0" + d
        return d
    }

    // Sisi longgar dari dua kontrak pencocokan nomor —
    // sisi riwayat (utils/PhoneNumbers) sengaja lebih
    // ketat; lihat catatan di berkas itu (issue #1225).
    private fun contactNumberMatches(haveRaw: String, wantDigits: String): Boolean {
        return try {
            val have = canonicalPhoneDigits(haveRaw)
            val want = canonicalPhoneDigits(wantDigits)
            if (have.isEmpty() || want.isEmpty()) return false
            if (have == want) return true
            if (want.length < 9 || have.length < 9) return false
            have.endsWith(want.takeLast(9)) || want.endsWith(have.takeLast(9))
        } catch (_: Exception) {
            false
        }
    }

    private fun searchContacts(query: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val escaped = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            val qdigits = query.filter { it.isDigit() }
            val useTail = qdigits.length >= 7
            val numArg = if (useTail) "%" + qdigits.takeLast(7).toCharArray().joinToString("%") + "%" else "%$escaped%"
            val cursor = try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    val bundle = android.os.Bundle().apply {
                        putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? ESCAPE '\\' OR " + android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ? ESCAPE '\\'")
                        putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%$escaped%", numArg))
                        putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")
                        putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, if (useTail) 50 else 11)
                    }
                    contentResolver.query(uri, projection, bundle, null)
                } else {
                    contentResolver.query(
                        uri,
                        projection,
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? ESCAPE '\\' OR " + android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ? ESCAPE '\\'",
                        arrayOf("%$escaped%", numArg),
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                    )
                }
            } catch (_: Exception) {
                try {
                    contentResolver.query(
                        uri,
                        projection,
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? ESCAPE '\\'",
                        arrayOf("%$escaped%"),
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                    )
                } catch (_: Exception) {
                    null
                }
            }
            cursor?.use { c ->
                val nameIdx = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (nameIdx >= 0 && numIdx >= 0) {
                    // Plafon baris diperiksa 500 (issue #1932):
                    // jalur API 29 dan jalur cadangan tak punya
                    // QUERY_ARG_LIMIT, jadi tanpa plafon ini
                    // kursor menelusuri SEMUA baris cocok walau
                    // yang diterima berhenti di 11. Di API 30+
                    // batas provider (50/11) mengikat lebih
                    // dulu, jadi plafon ini tak mengubah hasil.
                    var examined = 0
                    while (c.moveToNext() && out.size < 11 && examined < 500) {
                        examined++
                        try {
                            val nm = c.getString(nameIdx) ?: ""
                            val nb = c.getString(numIdx) ?: ""
                            if (useTail && !(nm.contains(query, ignoreCase = true) || contactNumberMatches(nb, qdigits) || com.redeye.parentalmonitor.utils.PhoneNumbers.searchTailMatches(nb, qdigits))) continue
                            out.add(nm to nb)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun listLaunchableApps(limit: Int): Pair<List<String>, Int> {
        val snapshot = synchronized(appsCacheLock) { appsCache to appsCacheAt }
        val cached = snapshot.first
        if (cached.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - snapshot.second < 10 * 60_000L) return Pair(cached.take(limit), cached.size)
        val startStamp = synchronized(appsCacheLock) { appsCacheGen.get() to appsCacheWriteSeq }
        val fresh = listLaunchableAppsFresh()
        if (fresh.isNotEmpty()) {
            synchronized(appsCacheLock) {
                if (appsCacheGen.get() == startStamp.first && appsCacheWriteSeq == startStamp.second) {
                    appsCache = fresh
                    appsCacheAt = android.os.SystemClock.elapsedRealtime()
                    appsCacheWriteSeq++
                }
            }
            return Pair(fresh.take(limit), fresh.size)
        }
        val fallback = synchronized(appsCacheLock) { appsCache }
        if (fallback.isNotEmpty()) return Pair(fallback.take(limit), fallback.size)
        return Pair(emptyList(), 0)
    }

    private fun listLaunchableAppsFresh(): List<String> {
        return scanLaunchableAppPairs()?.map { "${it.first} (${it.second})" } ?: emptyList()
    }

    private data class CacheStats(val bytes: Long, val photos: Int, val audios: Int, val videos: Int)

    // Direktori antrean media (issue #1443): dulu
    // cacheDir yang bisa dibersihkan sistem; kini
    // filesDir/media lewat MediaDirs (dengan migrasi
    // sekali jalan dari cacheDir lama).
    private fun antreMedia(): java.io.File =
        com.redeye.parentalmonitor.utils.MediaDirs.queueDir(this)

    private fun cacheStats(): CacheStats {
        var bytes = 0L
        var photos = 0
        var audios = 0
        var videos = 0
        try {
            val top = try { antreMedia().listFiles() } catch (_: Exception) { null } ?: emptyArray()
            for (file in top) {
                try {
                    if (file.isFile) {
                        bytes += file.length()
                        if ((file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && (file.name.endsWith(".jpg") || file.name.endsWith(".tmp"))) photos++
                        if (file.name.startsWith("audio_") && (file.name.endsWith(".m4a") || file.name.endsWith(".tmp"))) audios++
                        if (file.name.startsWith("video_") && (file.name.endsWith(".mp4") || file.name.endsWith(".tmp"))) videos++
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return CacheStats(bytes, photos, audios, videos)
    }

    // Jurnal unggah tak pasti (issue #1514): pengiriman
    // media yang melempar pengecualian SESUDAH permintaan
    // berangkat berstatus tak diketahui — server mungkin
    // sudah menerima. Jurnal persisten (nama|ukuran)
    // membuat pengiriman ulang berikutnya berlabel
    // 'mungkin duplikat' di caption, dan catatan dibersihkan
    // saat hasil akhirnya terkonfirmasi.
    private fun jurnalUnggahFile(): java.io.File = java.io.File(antreMedia(), "media_coba.txt")

    // Cermin memori ketiga jurnal media (issue #1772):
    // sebelumnya SETIAP akses membaca berkas utuh dari
    // cakram (penulis menulis ulang utuh), per berkas
    // per siklus flush — O(berkas x isi) di jalur
    // berkala. Cermin dimuat malas sekali per proses,
    // semua akses @Synchronized pada monitor yang
    // sama, dan penulis tetap mempersist utuh dari
    // cermin — format berkas dan daya tahannya tak
    // berubah. Ketiga berkas jurnal hanya disentuh
    // keluarga fungsi di ruas ini.
    private var cobaMirror: LinkedHashSet<String>? = null
    private var upayaMirror: LinkedHashMap<String, Int>? = null
    private var tujuanMirror: LinkedHashMap<String, String>? = null

    // Tulis jurnal atomik temp+rename (issue #2319):
    // writeText langsung memotong berkas tujuan dulu,
    // kematian proses di tengah tulis memotong jurnal
    // (entri tujuan hilang -> media ke chat
    // terkonfigurasi). Pola sama writeReportFile
    // CrashReporter.
    private fun tulisJurnalAtomik(berkas: java.io.File, isi: String) {
        val tmp = java.io.File(berkas.parentFile, berkas.name + ".tmp")
        tmp.writeText(isi)
        if (!tmp.renameTo(berkas)) {
            berkas.writeText(isi)
            try { tmp.delete() } catch (_: Exception) { }
        }
    }

    private fun cobaLocked(): LinkedHashSet<String> {
        cobaMirror?.let { return it }
        val j = jurnalUnggahFile()
        // Gagal muat jangan dicache sebagai kosong
        // (issue #2319): cermin kosong otoritatif membuat
        // penulisan berikutnya menimpa isi lama hanya
        // dengan entri baru. Kembalikan himpunan sekali
        // pakai; tulisCobaLocked no-op selama cermin null
        // dan muatan dicoba lagi akses berikut.
        val isi = try {
            if (j.exists()) j.readLines().filter { it.isNotBlank() } else emptyList()
        } catch (_: Exception) {
            return LinkedHashSet()
        }
        val set = LinkedHashSet(isi)
        cobaMirror = set
        return set
    }

    private fun tulisCobaLocked() {
        val set = cobaMirror ?: return
        try {
            val j = jurnalUnggahFile()
            if (set.isEmpty()) j.delete() else tulisJurnalAtomik(j, set.joinToString("\n"))
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun catatUnggahTakPasti(file: java.io.File) {
        try {
            val kunci = file.name + "|" + file.length()
            val set = cobaLocked()
            if (set.add(kunci)) {
                while (set.size > 50) {
                    val it = set.iterator()
                    it.next()
                    it.remove()
                }
                tulisCobaLocked()
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun unggahTakPasti(file: java.io.File): Boolean {
        return try {
            (file.name + "|" + file.length()) in cobaLocked()
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun bersihkanCatatanUnggah(file: java.io.File) {
        try {
            // Hapus per awalan nama, bukan kunci persis
            // (issue #1819): kunci memuat file.length(),
            // dan sebagian besar situs memanggil fungsi
            // ini SESUDAH berkas dihapus — length() berkas
            // yang sudah hilang selalu 0, jadi kunci
            // persisnya tak pernah cocok dan entri aslinya
            // menetap. Nama berkas media unik per berkas
            // dan pemisah "|" menjaga awalan tak menelan
            // nama lain yang berawalan sama.
            val awalan = file.name + "|"
            if (cobaLocked().removeAll { it.startsWith(awalan) }) tulisCobaLocked()
        } catch (_: Exception) {
        }
    }

    // Anggaran percobaan media tertahan (issue
    // #1748): jurnal nama|jumlah-coba bagi berkas
    // yang dinilai KEPT oleh flush. Tanpa anggaran,
    // satu berkas yang selalu gagal transien semu
    // diunggah ulang penuh pada setiap flush
    // selamanya; padanan MAX_TRANSIENT_RETRIES
    // antrean pesan untuk media.
    private fun upayaMediaFile(): java.io.File = java.io.File(antreMedia(), "media_upaya.txt")

    private fun upayaLocked(): LinkedHashMap<String, Int> {
        upayaMirror?.let { return it }
        val peta = LinkedHashMap<String, Int>()
        try {
            val j = upayaMediaFile()
            if (j.exists()) {
                for (baris in j.readLines()) {
                    if (baris.isBlank()) continue
                    val n = baris.substringAfter("|", "0").toIntOrNull() ?: 0
                    val nama = baris.substringBefore("|")
                    if (nama.isNotEmpty()) peta[nama] = n
                }
            }
        } catch (_: Exception) {
            // Gagal muat: jangan cache kosong (issue #2319).
            return LinkedHashMap()
        }
        upayaMirror = peta
        return peta
    }

    private fun tulisUpayaLocked() {
        val peta = upayaMirror ?: return
        try {
            val j = upayaMediaFile()
            if (peta.isEmpty()) j.delete() else tulisJurnalAtomik(j, peta.entries.toList().takeLast(100).joinToString("\n") { "${it.key}|${it.value}" })
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun tambahUpayaMedia(file: java.io.File): Boolean {
        return try {
            val peta = upayaLocked()
            val baru = (peta[file.name] ?: 0) + 1
            peta[file.name] = baru
            while (peta.size > 100) {
                val it = peta.entries.iterator()
                it.next()
                it.remove()
            }
            tulisUpayaLocked()
            baru >= MAX_MEDIA_ATTEMPTS
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun hapusUpayaMedia(file: java.io.File) {
        try {
            if (upayaLocked().remove(file.name) != null) tulisUpayaLocked()
        } catch (_: Exception) {
        }
    }

    // Peta tujuan media tertunda (issue #1720): media
    // perintah yang tak terkirim langsung menyimpan
    // chat tujuan tangkapannya di berkas peta ini agar
    // flush berikutnya tetap mengirim ke chat itu,
    // bukan ke chat terkonfigurasi. Satu berkas kecil
    // seperti jurnal unggah tak pasti di atas.
    private fun tujuanMediaFile(): java.io.File = java.io.File(antreMedia(), "media_tujuan.txt")

    private fun tujuanLocked(): LinkedHashMap<String, String> {
        tujuanMirror?.let { return it }
        val peta = LinkedHashMap<String, String>()
        try {
            val berkas = tujuanMediaFile()
            if (berkas.exists()) {
                for (baris in berkas.readLines()) {
                    if (baris.isBlank() || !baris.contains("\t")) continue
                    val nama = baris.substringBefore("\t")
                    if (nama.isNotEmpty()) peta[nama] = baris.substringAfter("\t").trim()
                }
            }
        } catch (_: Exception) {
            // Gagal muat: jangan cache kosong (issue #2319).
            return LinkedHashMap()
        }
        tujuanMirror = peta
        return peta
    }

    private fun tulisTujuanLocked() {
        val peta = tujuanMirror ?: return
        try {
            val berkas = tujuanMediaFile()
            if (peta.isEmpty()) berkas.delete() else tulisJurnalAtomik(berkas, peta.entries.joinToString("\n") { "${it.key}\t${it.value}" })
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun simpanTujuanMedia(file: java.io.File, chat: String) {
        if (chat.isEmpty()) return
        try {
            val peta = tujuanLocked()
            peta.remove(file.name)
            peta[file.name] = chat
            while (peta.size > 50) {
                val it = peta.entries.iterator()
                it.next()
                it.remove()
            }
            tulisTujuanLocked()
        } catch (_: Exception) {
        }
    }

    // Baca dari cermin di bawah monitor yang sama
    // dengan penulis (issue #1759 + #1772): tak ada
    // lagi bacaan berkas yang bisa robek di tengah
    // penulisan ulang.
    @Synchronized
    private fun bacaTujuanMedia(file: java.io.File): String {
        return try {
            tujuanLocked()[file.name]?.trim() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    @Synchronized
    private fun hapusTujuanMedia(file: java.io.File) {
        try {
            if (tujuanLocked().remove(file.name) != null) tulisTujuanLocked()
        } catch (_: Exception) {
        }
    }

    private fun labelUlangTakPasti(file: java.io.File): String =
        if (unggahTakPasti(file)) " (pengiriman ulang — salinan sebelumnya mungkin sudah sampai)" else ""

    // Salinan kecil foto untuk unggahan hemat (keputusan
    // pemilik 2026-11-11): sisi terpanjang dibatasi
    // 1280 px, JPEG kualitas 80. Null bila gagal di
    // langkah mana pun atau hasilnya tidak lebih kecil
    // dari asli — pemanggil lalu memakai berkas asli
    // (perilaku lama). Berkas asli tak pernah diubah.
    private fun buatSalinanFotoKecil(sumber: File): File? {
        var bitmap: android.graphics.Bitmap? = null
        var tujuanRef: File? = null
        return try {
            val opsi = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(sumber.absolutePath, opsi)
            if (opsi.outWidth <= 0 || opsi.outHeight <= 0) return null
            var sampel = 1
            while (maxOf(opsi.outWidth, opsi.outHeight) / (sampel * 2) >= 1280) sampel *= 2
            val opsi2 = android.graphics.BitmapFactory.Options().apply { inSampleSize = sampel }
            var bmp = android.graphics.BitmapFactory.decodeFile(sumber.absolutePath, opsi2) ?: return null
            // Tetapkan ke bitmap penjaga SEKARANG (issue #1955):
            // bila penskalaan melempar Error (mis. OOM, tak
            // tertangkap catch Exception), finally tetap
            // me-recycle bitmap dekode ini.
            bitmap = bmp
            val sisi = maxOf(bmp.width, bmp.height)
            if (sisi > 1280) {
                val skala = 1280f / sisi
                val kecil = android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * skala).toInt().coerceAtLeast(1), (bmp.height * skala).toInt().coerceAtLeast(1), true)
                if (kecil !== bmp) {
                    try { bmp.recycle() } catch (_: Exception) { }
                    bmp = kecil
                    bitmap = kecil
                }
            }
            // Sapu temp kecil_* yatim dari proses yang mati
            // di tengah unggah (issue #1956): tak ada penyapu
            // lain untuk awalan ini. Ambang 1 jam jauh di atas
            // umur unggah terpanjang (callTimeout 600 dtk),
            // jadi temp yang sedang dipakai tak tersentuh.
            try {
                if (!jamDindingMelompatMaju()) {
                    val batasYatim = System.currentTimeMillis() - 3_600_000L
                    cacheDir.listFiles()?.forEach { f ->
                        if (f.name.startsWith("kecil_") && f.lastModified() < batasYatim) deleteQuietly(f)
                    }
                }
            } catch (_: Exception) { }
            val tujuan = File(cacheDir, "kecil_" + sumber.name)
            tujuanRef = tujuan
            val ok = java.io.FileOutputStream(tujuan).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
            if (!ok || !tujuan.exists() || tujuan.length() == 0L || tujuan.length() >= sumber.length()) {
                deleteQuietly(tujuan)
                null
            } else {
                tujuan
            }
        } catch (_: Exception) {
            // Temp separuh tertulis ikut dibuang (issue #1942):
            // cabang gagal biasa menghapusnya, tetapi lemparan
            // di tengah tulis melompat ke sini.
            try { tujuanRef?.let { deleteQuietly(it) } } catch (_: Exception) { }
            null
        } catch (_: OutOfMemoryError) {
            // Error bukan Exception (issue #1961): OOM saat
            // compress/tulis dulu melompat langsung ke finally
            // dan temp separuh lolos bersih dari pemanggilan
            // ini. Kontrak fungsi ini gagal-terbuka: buang
            // temp, kembalikan null, pemanggil kirim berkas
            // asal -- sama seperti jalur Exception.
            try { tujuanRef?.let { deleteQuietly(it) } } catch (_: Exception) { }
            null
        } finally {
            try { bitmap?.recycle() } catch (_: Exception) { }
        }
    }

    private suspend fun sendPhotoFile(photoFile: File, chatTujuan: String = "", kecilDulu: Boolean = false, tombolJepret: String? = null): MediaSendOutcome =
        photoSendMutex.withLock { sendPhotoFileUnlocked(photoFile, chatTujuan, kecilDulu, tombolJepret) }

    private suspend fun sendPhotoFileUnlocked(photoFile: File, chatTujuan: String = "", kecilDulu: Boolean = false, tombolJepret: String? = null): MediaSendOutcome {
        var berkasTemp: File? = null
        try {
            if (!photoFile.exists() || photoFile.length() == 0L) {
                deleteQuietly(photoFile)
                return MediaSendOutcome.DROPPED
            }
            if (awaitingOwnerLogin()) return MediaSendOutcome.KEPT
            if (NetworkUtils.isAuthBlocked(preferencesManager)) return MediaSendOutcome.KEPT
            if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return MediaSendOutcome.KEPT
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return MediaSendOutcome.KEPT
            if (!hasNetwork()) {
                android.util.Log.w("MonitoringService", "No network - photo saved for later")
                return MediaSendOutcome.KEPT
            }

            val (botToken, chatIdMentah) = sendCreds()
            val chatId = ChatTujuanMedia.resolusi(chatTujuan, replyOverrideChatId, chatIdMentah)

            if (botToken.isEmpty() || chatId.isEmpty()) {
                android.util.Log.e("MonitoringService", "Bot credentials missing")
                return MediaSendOutcome.KEPT
            }

            // Foto otomatis di jaringan terukur / daya
            // rendah mengunggah salinan kecil (keputusan
            // pemilik 2026-11-11): waktu radio sebanding
            // ukuran berkas. Nama bagian tetap nama asli
            // agar keterangan waktu ambil tak berubah.
            var berkasKirim = photoFile
            if (kecilDulu && photoFile.length() > 400_000L && ((try { isMeteredNetwork() } catch (_: Exception) { false }) || lowPowerActive())) {
                berkasTemp = buatSalinanFotoKecil(photoFile)
                if (berkasTemp != null) berkasKirim = berkasTemp
            }
            val requestFile = berkasKirim.asRequestBody("image/jpeg".toMediaTypeOrNull())
            val photoPart = MultipartBody.Part.createFormData("photo", photoFile.name, requestFile)
            val chatIdBody = chatId.toRequestBody("text/plain".toMediaTypeOrNull())

            // Caption memakai waktu AMBIL dari nama berkas
            // (issue #1207): media tertahan antrean yang
            // terkirim jam/hari kemudian tak lagi bertuliskan
            // waktu flush-nya.
            val ambilFotoMs = try { TimeFmt.mediaNameTimeMs(photoFile.name) } catch (_: Exception) { -1L }
            val timestamp = TimeFmt.full(if (ambilFotoMs > 0L) ambilFotoMs else System.currentTimeMillis())
            val caption = ("📸 $timestamp" + labelUlangTakPasti(photoFile)).toRequestBody("text/plain".toMediaTypeOrNull())

            val url = "https://api.telegram.org/bot$botToken/sendPhoto"

            // Kunci terjaga selama unggahan saja (issue
            // #1208): audio/video memegang kunci yang
            // membentang; foto sebelumnya tanpa kunci
            // sehingga tidur dalam bisa menggagalkan
            // unggahan di tengah jalan. Kunci lepas sendiri
            // pada timeout-nya bila jalur keluar terlewat.
            // Batas kunci diselaraskan dengan callTimeout
            // klien media (600 dtk, issue #1267): batas lama
            // 120 dtk melepas perlindungan tidur dalam di
            // tengah unggahan lambat yang masih sah — keluarga
            // ketidakcocokan anggaran yang sama dengan #1232.
            // Penanda tak-pasti ditulis SEBELUM kirim (issue
            // #1671): dulu hanya cabang gagal yang menulisnya,
            // jadi kematian proses sesudah server menerima
            // tetapi sebelum berkas dihapus mengirim ulang
            // media TANPA label duplikat. Caption di atas
            // sudah terbentuk dari keadaan jurnal sebelumnya,
            // jadi label percobaan ini tidak berubah.
            catatUnggahTakPasti(photoFile)
            val photoLock = acquireOpWakeLock("photo", 600_000L)
            val response = try {
                TelegramMediaClient.api.sendPhoto(url, chatIdBody, caption, photoPart, konteksMediaBody("foto", tombolJepret))
            } finally {
                releaseOpWakeLock(photoLock)
            }
            // Salinan kecil sudah terunggah/terjawab —
            // berkas sementaranya selesai dipakai di
            // semua cabang hasil sesudah titik ini.
            berkasTemp?.let { deleteQuietly(it) }

            // Audit 2277: ok:true saja bukan bukti kirim
            // (gerbang #2261) — tanpa result.message_id
            // yang sah, foto dipertahankan untuk retry,
            // bukan dihapus lalu dinilai terkirim.
            if (response.isSuccessful && response.body()?.ok == true &&
                TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("MonitoringService", "✓ Photo sent successfully!")
                noteSendOk()
                try { preferencesManager.lastPhotoTime = System.currentTimeMillis() } catch (_: Exception) { }
                // Jurnal coba hanya dibersihkan bila isi
                // berkas benar-benar musnah (issue #1839):
                // berkas yang selamat sesudah terkirim akan
                // dikirim ulang flush berikutnya, dan penanda
                // tak-pastinya wajib bertahan agar duplikat
                // berlabel pengiriman ulang (#1671).
                if (deleteQuietly(photoFile)) bersihkanCatatanUnggah(photoFile)
                return MediaSendOutcome.SENT
            }
            val errorFull = try {
                response.errorBody()?.string() ?: ""
            } catch (e: Exception) {
                ""
            }
            if (response.code() == 429) return mediaRateLimitBackoff(errorFull, "Photo")
            return classifyMediaRejection(photoFile, response.code(), errorFull, botToken, chatId, "Photo", "foto")
        } catch (e: kotlinx.coroutines.CancellationException) {
            berkasTemp?.let { deleteQuietly(it) }
            throw e
        } catch (e: Exception) {
            berkasTemp?.let { deleteQuietly(it) }
            android.util.Log.e("MonitoringService", "✗ Error sending photo to Telegram: ${redactToken(e.message)}")
            catatUnggahTakPasti(photoFile)
            return MediaSendOutcome.KEPT
        }
    }

    // Timpa media di pesan yang sama (permintaan pemilik
    // 2026-11-14): jepretan ulang dari tombol di bawah foto
    // mengganti media pesan asal lewat editMessageMedia —
    // tak ada pesan baru, tak perlu menggulir. Null berarti
    // edit ditolak Telegram (pesan terlalu lama untuk diganti
    // isinya / bukan pesan media) dan pemanggil jatuh ke
    // kirim biasa; KEPT berarti pengiriman belum bisa jalan
    // (penjaga yang sama dengan sendPhotoFileUnlocked).
    private suspend fun editFotoTimpa(photoFile: File, target: Pair<String, Long>, tombolJepret: String?): MediaSendOutcome? =
        photoSendMutex.withLock { editFotoTimpaUnlocked(photoFile, target, tombolJepret) }

    private suspend fun editFotoTimpaUnlocked(photoFile: File, target: Pair<String, Long>, tombolJepret: String?): MediaSendOutcome? {
        try {
            if (!photoFile.exists() || photoFile.length() == 0L) return null
            if (awaitingOwnerLogin()) return MediaSendOutcome.KEPT
            if (NetworkUtils.isAuthBlocked(preferencesManager)) return MediaSendOutcome.KEPT
            if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return MediaSendOutcome.KEPT
            if (NetworkUtils.rateLimitedRemainMs() > 0L) return MediaSendOutcome.KEPT
            if (!hasNetwork()) return MediaSendOutcome.KEPT
            val (botToken, _) = sendCreds()
            if (botToken.isEmpty()) return MediaSendOutcome.KEPT
            val ambilFotoMs = try { TimeFmt.mediaNameTimeMs(photoFile.name) } catch (_: Exception) { -1L }
            val timestamp = TimeFmt.full(if (ambilFotoMs > 0L) ambilFotoMs else System.currentTimeMillis())
            val caption = "\uD83D\uDCF8 $timestamp" + labelUlangTakPasti(photoFile)
            val mediaJson = org.json.JSONObject()
                .put("type", "photo")
                .put("media", "attach://photo")
                .put("caption", caption)
                .toString()
            val requestFile = photoFile.asRequestBody("image/jpeg".toMediaTypeOrNull())
            val photoPart = MultipartBody.Part.createFormData("photo", photoFile.name, requestFile)
            val url = "https://api.telegram.org/bot$botToken/editMessageMedia"
            catatUnggahTakPasti(photoFile)
            val photoLock = acquireOpWakeLock("photo", 600_000L)
            val response = try {
                TelegramMediaClient.api.editMessageMedia(
                    url,
                    target.first.toRequestBody("text/plain".toMediaTypeOrNull()),
                    target.second.toString().toRequestBody("text/plain".toMediaTypeOrNull()),
                    mediaJson.toRequestBody("text/plain".toMediaTypeOrNull()),
                    photoPart,
                    konteksMediaBody("foto", tombolJepret)
                )
            } finally {
                releaseOpWakeLock(photoLock)
            }
            // Audit 2277: ok:true saja bukan bukti edit
            // (gerbang #2261) — tanpa result.message_id
            // yang sah, foto dipertahankan, bukan dihapus
            // lalu dinilai terkirim.
            if (response.isSuccessful && response.body()?.ok == true &&
                TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                noteSendOk()
                try { preferencesManager.lastPhotoTime = System.currentTimeMillis() } catch (_: Exception) { }
                if (deleteQuietly(photoFile)) bersihkanCatatanUnggah(photoFile)
                return MediaSendOutcome.SENT
            }
            // Audit 2277: ok:true tanpa message_id yang sah
            // bukan penolakan definitif (#2235) — edit
            // mungkin sudah diterapkan, jadi catatan
            // tak-pasti (#1671) dipertahankan dan berkas
            // ditahan (KEPT) untuk flush berikut, bukan
            // dibersihkan lalu dikirim baru tanpa label.
            if (response.isSuccessful && response.body()?.ok == true) return MediaSendOutcome.KEPT
            val errorFull = try { response.errorBody()?.string() ?: "" } catch (_: Exception) { "" }
            if (response.code() == 429) {
                mediaRateLimitBackoff(errorFull, "Photo")
                return MediaSendOutcome.KEPT
            }
            // Penolakan DEFINITIF (issue #2235): edit
            // terbukti TIDAK diterapkan, jadi catatan
            // tak-pasti yang ditulis sebelum respons ini
            // dibersihkan — foto fallback yang dikirim
            // pemanggil sebagai pesan baru tak boleh
            // berlabel "pengiriman ulang" palsu. Jalur
            // pengecualian jaringan di bawah mempertahankan
            // catatannya (di sana label memang beralasan).
            bersihkanCatatanUnggah(photoFile)
            return null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
    }

    private suspend fun flushPendingPhotos(max: Int = MAX_PHOTO_KEPT) {
        if (mediaTertahanBukanPercobaan()) return
        if (NetworkUtils.isAuthBlocked(preferencesManager)) return
        if (android.os.SystemClock.elapsedRealtime() < mediaBackoffUntil) return
        if (dataSaverDeferMedia()) return
        // Tahan saat daya rendah — sama seperti kerangka
        // flush media (keputusan pemilik 2026-11-11).
        if (lowPowerActive()) return
        if (!photoFlushBusy.compareAndSet(false, true)) return
        var droppedPhotos = 0
        var photoProgress = false
        var lastFullListing: List<File>? = null
        try {
            if (!hasNetwork()) return
            val flushDeadline = android.os.SystemClock.elapsedRealtime() + MEDIA_FLUSH_DEADLINE_MS
            var batches = 0
            val attempted = HashSet<String>()
            // Potret listing flush ini (issue #1773),
            // sama seperti flushMediaSkeleton di atas.
            var snapshotFlush: List<File>? = null
            drain@ while (batches < 3) {
                val pending = try {
                    val all = snapshotFlush ?: (antreMedia().listFiles { file ->
                        file.isFile && (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && file.name.endsWith(".jpg")
                    }?.sortedBy { it.lastModified() } ?: break@drain).also { snapshotFlush = it }
                    lastFullListing = all
                    all.filter { it.absolutePath !in attempted }.take(max)
                } catch (e: Exception) {
                    break@drain
                }
                if (pending.isEmpty()) break@drain
                val now = System.currentTimeMillis()
                var batchProgress = false
                for (file in pending) {
                    // Cek ulang keadaan terukur per berkas
                    // (issue #1550): dulu keadaan hanya
                    // dinilai sekali di pintu flush — jaringan
                    // berpindah ke seluler di tengah flush
                    // membuat sisa unggahan besar berjalan
                    // lewat kuota seluler. Cache 15 dtk pada
                    // dataSaverDeferMedia membatasi keter-
                    // lambatan deteksi tanpa memanggil API
                    // jaringan per berkas.
                    if (dataSaverDeferMedia()) break@drain
                    // Daya jatuh di tengah flush: berhenti,
                    // lanjut sesudah daya pulih.
                    if (lowPowerActive()) break@drain
                    if (isMediaActive(file)) continue
                    // Umur negatif (cap masa depan sesudah
                    // jam dimundurkan) BUKAN 'terlalu baru'
                    // (issue #1539): dulu selisih negatif
                    // lolos syarat <10 dtk sehingga berkas
                    // dilewati semua flush sampai jam dinding
                    // mengejar — tertunda senyap berjam-jam.
                    val umurBerkas = now - file.lastModified()
                    if (umurBerkas in 0L until 10_000L) continue
                    if (!file.exists() || file.length() == 0L) {
                        deleteQuietly(file)
                        // Buang terminal membersihkan ketiga
                        // jurnal + melepas entri tertahan
                        // bernama sama (issue #1809, sisa
                        // #1796).
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        bersihkanCatatanUnggah(file)
                        if (heldPhotoEntriesNow().any { it.name == file.name }) {
                            mutateHeldPhotoEntries { fresh ->
                                HeldPhotos.withoutNames(fresh, setOf(file.name))
                            }
                        }
                        // Ikut terhitung terbuang (issue #1760).
                        // Tercatat sudah dicoba (issue #1794):
                        // tanpa ini potret menetap #1773
                        // menghitung berkas yang sama sampai 3x.
                        attempted.add(file.absolutePath)
                        droppedPhotos++
                        batchProgress = true
                        photoProgress = true
                        continue
                    }
                    val remainMs = flushDeadline - android.os.SystemClock.elapsedRealtime()
                    if (remainMs < MEDIA_FLUSH_MIN_START_MS) break@drain
                    val heldEntriesFlush = heldPhotoEntriesNow()
                    val namedFlush = heldEntriesFlush.firstOrNull { it.name == file.name && it.hash != 0L }
                    // Decode sidik jari hanya bila ada entri
                    // warisan ber-hash yang bisa cocok (issue
                    // #1152): tanpa entri semacam itu hasil
                    // decode pasti tak terpakai, dan berkas yang
                    // bertahan dulu di-decode ulang tiap flush.
                    val fileHashFlush = namedFlush?.hash ?: if (heldEntriesFlush.any { it.raw == null && it.hash != 0L }) {
                        try { PhotoFingerprint.analyze(file).second } catch (_: Exception) { 0L }
                    } else {
                        0L
                    }
                    val fileIsHeld = if (namedFlush != null) true else fileHashFlush != 0L && heldEntriesFlush.any { it.raw == null && it.hash == fileHashFlush }
                    attempted.add(file.absolutePath)
                    // Tandai aktif selama unggahan (issue #1410).
                    markMediaActive(file)
                    // Tombol ulang ikut pada hasil flush
                    // (issue #2236): foto tertahan yang
                    // terkirim lewat flush dulu tiba TANPA
                    // tombol Jepret/Tangkap ulang. Jenis
                    // tombol dari nama berkas; lensa kamera
                    // tak tercatat di nama, jadi kamera
                    // memakai lensa bawaan aplikasi (depan,
                    // sama seperti /photo dan patroli).
                    val tombolFlush = when {
                        file.name.startsWith("screenshot_") -> "reshot"
                        file.name.startsWith("camera_") -> "refoto:f"
                        else -> null
                    }
                    val photoResult = try {
                        kotlinx.coroutines.withTimeoutOrNull(remainMs) { sendPhotoFile(file, bacaTujuanMedia(file), kecilDulu = true, tombolJepret = tombolFlush) }
                    } finally {
                        clearMediaActive(file)
                    }
                    // Timeout flush dinilai KEPT agar ikut
                    // anggaran percobaan (issue #2320): dulu
                    // hanya dirotasi (issue #824) sehingga
                    // berkas yang selalu timeout diunggah
                    // ulang penuh tiap flush selamanya.
                    var photoOutcome = photoResult ?: MediaSendOutcome.KEPT
                    if (photoOutcome == MediaSendOutcome.KEPT) {
                        // KEPT gerbang bukan percobaan
                        // (issue #2362), pola skeleton.
                        if (photoResult != null && mediaTertahanBukanPercobaan(file)) break@drain
                        // Anggaran percobaan (issue #1748):
                        // berkas yang selalu KEPT akhirnya
                        // diperlakukan terbuang oleh jalur
                        // normal di bawah, bukan diunggah
                        // ulang selamanya.
                        if (tambahUpayaMedia(file)) {
                            // Gerbang sukses hapus (issue
                            // #1836): gagal musnah berarti
                            // berkas selamat — lewati blok
                            // pasca-kirim di bawah agar jurnal
                            // tujuan/upaya/coba dan pelepasan
                            // entri tertahan tidak berjalan
                            // untuk berkas yang masih ada.
                            if (deleteQuietly(file)) {
                                photoOutcome = MediaSendOutcome.DROPPED
                            } else {
                                continue
                            }
                        } else {
                            rotateFlushFile(file)
                            continue
                        }
                    }
                    // Gerbang keberadaan sama seperti blok
                    // pasca-kirim skeleton (issue #1839).
                    if (!file.exists()) {
                        hapusUpayaMedia(file)
                        hapusTujuanMedia(file)
                        // Jurnal coba ikut dibersihkan (issue
                        // #1796): jalur anggaran habis di atas
                        // menghapus berkas tanpa melewati fungsi
                        // kirim, jadi entri cobanya yatim bila
                        // tak dibersihkan di sini.
                        bersihkanCatatanUnggah(file)
                    }
                    if (fileIsHeld) {
                        try {
                            if (photoOutcome == MediaSendOutcome.SENT && PhotoFingerprint.isComparableFingerprint(fileHashFlush)) preferencesManager.setLastPhotoHashSync(fileHashFlush)
                            // Lepas hanya entri berkas INI (issue
                            // #991): entri bernama per nama, entri
                            // warisan satu saja — entri lain
                            // ber-hash sama tetap tertahan.
                            mutateHeldPhotoEntries { fresh ->
                                if (namedFlush != null) HeldPhotos.withoutNames(fresh, setOf(file.name))
                                else HeldPhotos.withoutOneHash(fresh, fileHashFlush)
                            }
                        } catch (_: Exception) {
                        }
                    }
                    monitorBeatAt = android.os.SystemClock.elapsedRealtime()
                    batchProgress = true
                    photoProgress = true
                    if (photoOutcome == MediaSendOutcome.DROPPED) droppedPhotos++
                    kotlinx.coroutines.delay(500)
                }
                if (!batchProgress) break@drain
                batches++
            }
            if (droppedPhotos > 0) {
                try {
                    messageQueue.addMessage("\u26A0\uFE0F $droppedPhotos berkas foto tak bisa dikirim (kosong/tak didukung/terlalu besar) — dibuang.", true)
                    MessageScheduler.scheduleMessageSend(this)
                } catch (_: Exception) {
                }
            }
        } finally {
            photoFlushBusy.set(false)
            if (photoProgress || droppedPhotos > 0) prunePhotoCache(known = lastFullListing)
        }
    }

    // Menghapus berkas dan melaporkan apakah isinya
    // benar-benar musnah (issue #1831): terhapus, atau
    // gagal hapus tetapi truncate susulan mengosongkan
    // isinya. Dulu fungsi ini menelan semua kegagalan
    // tanpa status, sehingga pemanggil yang membersihkan
    // jurnal berdasar anggapan sukses (ketiga prune)
    // membuang entri berkas yang isinya masih selamat.
    private fun deleteQuietly(file: File): Boolean {
        return try {
            if (file.delete() || !file.exists()) true
            else {
                file.writeBytes(ByteArray(0))
                file.length() == 0L
            }
        } catch (_: Exception) {
            !file.exists()
        }
    }
    private fun prunePhotoCache(maxKept: Int = MAX_PHOTO_KEPT, known: List<File>? = null): Int {
        if (!pruneBusy.compareAndSet(false, true)) return -1
        try { return prunePhotoCacheInti(maxKept, known) } finally { pruneBusy.set(false) }
    }

    private fun prunePhotoCacheInti(maxKept: Int = MAX_PHOTO_KEPT, known: List<File>? = null): Int {
        if (photoFlushBusy.get()) return -1
        if (pruneDitundaJamMundur(listOf("camera_", "screenshot_"), ".jpg")) return -1
        try {
            try {
                // Penjaga loncatan maju yang sama
                // (issue #1994): .tmp penulis tangkapan
                // layar hidup hitungan detik dan tak
                // boleh tampak menua seketika.
                if (!jamDindingMelompatMaju()) {
                    antreMedia().listFiles { file ->
                        file.isFile && (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) &&
                            file.name.endsWith(".tmp") && System.currentTimeMillis() - file.lastModified() > 3_600_000L
                    }?.forEach { deleteQuietly(it) }
                }
            } catch (_: Exception) {
            }
            // Sapuan kecil_* yatim di cacheDir (issue #1962):
            // penyapu di dalam buatSalinanFotoKecil hanya
            // berjalan bila jalur salinan kecil terpicu lagi
            // (foto besar + jaringan terukur/daya rendah);
            // yatim kematian proses/Error di perangkat yang
            // menetap di Wi-Fi tak terukur bisa permanen.
            // Prune berjalan di banyak jalur kirim/patroli,
            // jadi sapuan di sini tak bergantung pemicu itu.
            // Ambang 1 jam sama: jauh di atas jendela pakai
            // temp yang hidup (callTimeout 600 dtk).
            try {
                if (!jamDindingMelompatMaju()) {
                    val batasYatim = System.currentTimeMillis() - 3_600_000L
                    cacheDir.listFiles { file ->
                        file.isFile && file.name.startsWith("kecil_") && file.lastModified() < batasYatim
                    }?.forEach { deleteQuietly(it) }
                }
            } catch (_: Exception) {
            }
            // Korban dipilih berdasar umur SEBENARNYA dari nama
            // berkas (issue #891): urutan lastModified — termasuk
            // daftar known dari flush — ditulis ulang oleh rotasi
            // flush (#824/#856), sehingga foto tua yang baru gagal
            // kirim tampak baru dan foto lebih muda terbuang lebih
            // dulu. mediaNameTimeMs memang dibuat #855 untuk menilai
            // umur dari nama; nama tanpa cap terbaca jatuh ke
            // lastModified. Urutan flush sendiri tidak diubah.
            // Daftar known disaring keberadaannya (issue
            // #1795), sama seperti prune video/audio.
            val photos = (known?.filter { it.exists() } ?: antreMedia().listFiles { file ->
                file.isFile && (file.name.startsWith("camera_") || file.name.startsWith("screenshot_")) && file.name.endsWith(".jpg")
            }?.toList())
                ?.map { file ->
                    // Kunci urut dihitung SEKALI per berkas
                    // (issue #1146): sortedBy menilai selektor
                    // pada setiap perbandingan, jadi parse
                    // tanggalnya berjalan n log n kali per prune.
                    val t = try { TimeFmt.mediaNameTimeMs(file.name) } catch (_: Exception) { -1L }
                    (if (t > 0L) t else file.lastModified()) to file
                }
                ?.sortedBy { it.first }
                ?.map { it.second }
                ?.filter { !isMediaActive(it) } ?: return -1
            if (photos.size <= maxKept) return photos.size
            // Saringan aktif di titik pemilihan, sama
            // seperti prune video/audio (issue #1821).
            val dropped = photos.dropLast(maxKept).filter { !isMediaActive(it) }
            val remaining = photos.size - dropped.size
            // Semua korban ternyata sedang aktif: tak ada
            // yang dibuang, jangan kirim ringkasan nol.
            if (dropped.isEmpty()) return remaining
            // Hash korban disimpan berpasangan dengan
            // nama agar pelepasan tertahan di bawah hanya
            // menyentuh korban yang isinya benar-benar
            // musnah (issue #1831).
            // Dekode hanya bila ada entri warisan yang
            // menunggu dilepas berdasar hash (issue #1872):
            // hash korban semata-mata dipakai blok
            // mutateHeldPhotoEntries di bawah, dan hanya
            // saat entri raw==null && name==null masih ada
            // sesudah pelepasan berdasar nama — entri
            // warisan tak pernah terlepas oleh nama, jadi
            // keberadaannya di daftar kini setara. Tanpa
            // entri warisan, dekode foto penuh per korban
            // murni terbuang. Gagal baca daftar = tetap
            // dekode (arah perilaku lama).
            val perluHash = try {
                heldPhotoEntriesNow().any { it.raw == null && it.name == null }
            } catch (_: Exception) { true }
            val hashKorban = HashMap<String, Long>()
            if (perluHash) {
                for (file in dropped) {
                    try {
                        val h = PhotoFingerprint.analyze(file).second
                        // Sentinel tak-terdekode (0/1) tak masuk
                        // daftar lepas (issue #1820).
                        if (PhotoFingerprint.isComparableFingerprint(h)) hashKorban[file.name] = h
                    } catch (_: Exception) { }
                }
            }
            // Penghapusan berjalan SEBELUM pelepasan
            // tertahan dan pembersihan jurnal (issue
            // #1831): berkas yang isinya selamat (gagal
            // hapus + gagal truncate) tetap antre dengan
            // tujuan, upaya, coba, dan status tertahannya
            // utuh — pola /cleanup yang hanya membersihkan
            // sesudah delete() sukses.
            val sukses = dropped.filter { deleteQuietly(it) }
            if (sukses.isEmpty()) return photos.size
            val suksesNames = sukses.mapTo(HashSet()) { it.name }
            val suksesHashes = sukses.mapNotNull { hashKorban[it.name] }
            mutateHeldPhotoEntries { fresh ->
                var kept = HeldPhotos.withoutNames(fresh, suksesNames)
                if (kept.any { it.raw == null && it.name == null }) {
                    // Satu korban melepas paling banyak
                    // SATU entri warisan (issue #1820,
                    // prinsip #991 yang dijaga jalur
                    // flush): withoutHashes massal bisa
                    // melepas entri berkas lain ber-hash
                    // sama yang masih antre.
                    for (h in suksesHashes) kept = HeldPhotos.withoutOneHash(kept, h)
                }
                kept
            }
            // Entri tujuan korban ikut dibuang (issue #1747).
            // Ketiga jurnal dibersihkan (issue #1779,
            // dilengkapi jurnal coba di #1796):
            // jalur flush selalu membersihkan upaya +
            // tujuan; prune yang hanya membersihkan
            // tujuan meninggalkan entri upaya yatim
            // di media_upaya.txt sampai terdesak plafon.
            sukses.forEach { hapusUpayaMedia(it); hapusTujuanMedia(it); bersihkanCatatanUnggah(it) }
            try {
                messageQueue.addMessage("\u26A0\uFE0F ${sukses.size} berkas foto lama dibuang (cache penuh).", true)
                MessageScheduler.scheduleMessageSend(this)
            } catch (_: Exception) {
            }
            return photos.size - sukses.size
        } catch (e: Exception) {
            android.util.Log.e("MonitoringService", "Error pruning photo cache: ${redactToken(e.message)}")
        }
        return -1
    }
}
