package com.redeye.parentalmonitor.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.redeye.parentalmonitor.data.PreferencesManager
import com.redeye.parentalmonitor.service.MonitoringService
import com.redeye.parentalmonitor.utils.Background
import com.redeye.parentalmonitor.utils.ServiceStart

class InstantEventReceiver : BroadcastReceiver() {

    companion object {
        // Antrean TERBATAS (issue #925): executor lama memakai
        // antrean tak terbatas sehingga rentetan SMS/panggilan
        // bisa menumpuk pekerjaan tanpa batas. Bila penuh,
        // execute() melempar dan penangkap di onReceive
        // menyelesaikan goAsync sebagaimana mestinya.
        // Tiga benang (issue #2158): satu benang membuat
        // tugas ke-N mengantre di belakang refreshInstance
        // (I/O prefs terenkripsi) tugas-tugas sebelumnya,
        // sehingga pendingResult.finish()-nya bisa selesai
        // jauh melewati jendela goAsync (±10 dtk) dan proses
        // boleh dibunuh sebelum tugasnya jalan — peristiwa
        // hilang senyap. Tugas-tugas ini independen (mulai
        // layanan + jaring BootRestart; data berbasis kursor
        // dan layanan menyerialkan sendiri), jadi paralel
        // aman dan jendela antre menyusut besar.
        private val executor = java.util.concurrent.ThreadPoolExecutor(
            3,
            3,
            0L,
            java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(32),
            { runnable ->
                Thread(runnable, "redeye-instant").apply { isDaemon = true }
            }
        )

        // Serah-terima jaring luapan dibatasi laju
        // (issue #2389): rentetan peristiwa tertolak
        // berikutnya cukup menyelesaikan goAsync-nya —
        // satu pemeriksaan pra-login + jadwal
        // BootRestart (unique work KEEP) sudah mewakili
        // semuanya, antrean luapan tak tumbuh per
        // peristiwa. Berbasis cap waktu, bukan bendera
        // berjalan: serah-terima yang gagal antre tak
        // mengunci jaring selamanya.
        private val jaringLuapanTerakhirMs = java.util.concurrent.atomic.AtomicLong(-30_000L)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val target = when (intent.action) {
            "android.provider.Telephony.SMS_RECEIVED" -> MonitoringService.ACTION_SMS_RECEIVED
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (state != TelephonyManager.EXTRA_STATE_IDLE) return
                MonitoringService.ACTION_CALL_STATE
            }
            else -> return
        }
        val appContext = context.applicationContext
        val pending = try { goAsync() } catch (_: Exception) { null }
        // PDU SMS diurai SEKARANG, sinkron (issue #2209):
        // Intent siaran asli tak dijamin utuh sesudah
        // onReceive kembali di sebagian OEM — mengurainya
        // di executor membuat SMS flash kelas-0 bisa
        // hilang tanpa jejak. Hasil urai (pasangan
        // pengirim/isi) yang diteruskan ke executor.
        var flashPairsAwal: java.util.ArrayList<String>? = null
        if (target == MonitoringService.ACTION_SMS_RECEIVED) {
            try {
                val msgs = android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent)
                val perPengirim = LinkedHashMap<String, StringBuilder>()
                if (msgs != null) {
                    for (m in msgs) {
                        if (m != null && m.messageClass == android.telephony.SmsMessage.MessageClass.CLASS_0) {
                            val addr = m.originatingAddress ?: "?"
                            val sb = perPengirim.getOrPut(addr) { StringBuilder() }
                            val b = m.messageBody ?: m.displayMessageBody
                            if (b != null) sb.append(b)
                        }
                    }
                }
                if (perPengirim.isNotEmpty()) {
                    flashPairsAwal = java.util.ArrayList()
                    for ((a, sb) in perPengirim) {
                        flashPairsAwal.add(a)
                        flashPairsAwal.add(sb.toString())
                    }
                }
            } catch (_: Exception) {
            }
        }
        val flashSiap = flashPairsAwal
        try {
            executor.execute {
                try {
                    try { PreferencesManager.refreshInstance(appContext) } catch (_: Exception) { }
                    // Audit 2282: jangan teruskan peristiwa ke layanan pra-login —
                    // sesudah /logout, SMS flash kelas-0 pemegang HP saat ini
                    // diteruskan ke MonitoringService dan hanya ditahan oleh satu
                    // gerbang di layanan (sendFitted DROPPED pra-login); satu
                    // gerbang di sini menambah lapis kedua, pola #2279/#2281.
                    // PDU tetap diurai sinkron di onReceive (#2209) — itu hanya
                    // urai di memori, bukan kirim — dan pasangan yang terurai
                    // dibuang bila gerbang ini menutup.
                    val active = try {
                        val prefs = PreferencesManager.getInstance(appContext)
                        prefs.isConfigured() && prefs.isMonitoringEnabled && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring && !prefs.monitoringPaused && !awaitingOwnerLogin(prefs)
                    } catch (_: Exception) {
                        false
                    }
                    if (active) {
                        try {
                            // SMS flash kelas-0 (issue #1476):
                            // PDU sudah diurai sinkron di
                            // onReceive (issue #2209) — di sini
                            // tinggal memakai hasilnya.
                            val flashPairs = flashSiap
                            val service = Intent(appContext, MonitoringService::class.java).apply {
                                action = target
                                if (flashPairs != null) putStringArrayListExtra(MonitoringService.EXTRA_SMS_FLASH, flashPairs)
                            }
                            ServiceStart.startForeground(appContext, service)
                        } catch (_: Exception) {
                            try {
                                com.redeye.parentalmonitor.utils.MessageScheduler.scheduleBootRestart(appContext)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    // Keadaan tak aktif SENGAJA (belum diatur,
                    // dimatikan owner, belum setuju, dijeda) TIDAK
                    // lagi menjadwalkan BootRestart (issue #925):
                    // dulu semua keadaan else menjadwalkannya —
                    // bangun berkala yang sia-sia untuk layanan
                    // yang memang diminta berhenti. Penjadwalan
                    // pemulihan hanya tinggal di cabang gagal-mulai
                    // di atas, tempat ia memang berguna.
                } finally {
                    try { pending?.finish() } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            // Antrean executor penuh = peristiwa terbuang (issue
            // #969): cabang ini dulu hanya menyelesaikan
            // goAsync, tanpa jaring apa pun — berbeda dari
            // cabang gagal-mulai layanan di atas. Jadwalkan
            // BootRestart sebagai jaring pengaman (unique work
            // KEEP: tak menumpuk walau rentetan peristiwa
            // tertolak) agar layanan yang mati tetap dibangunkan
            // untuk memeriksa data terbaru; worker-nya sendiri
            // yang menilai apakah layanan memang harus jalan.
            // Audit 2300: jaring ini tak boleh menghidupkan
            // layanan pra-login — gerbang #2282 di tugas
            // executor tak pernah jalan bila executor penuh,
            // jadi jadwalkan BootRestart hanya bila owner
            // sudah login; gagal baca = jadwalkan seperti
            // dulu, worker kini menggerbang sendiri (#2300)
            // sebelum menghidupkan layanan.
            // Pemeriksaan itu membaca prefs terenkripsi,
            // jadi diserahkan ke jalur async receiver
            // (issue #2389, pola #999): sinkron di benang
            // broadcast justru saat sistem paling sibuk
            // berisiko broadcast timeout sebelum jaring
            // terpasang. runReceiver tetap memanggil
            // finish() pending (termasuk jalur luapannya)
            // dan jaring BootRestart tetap terpasang.
            val kiniMs = android.os.SystemClock.elapsedRealtime()
            val terakhirMs = jaringLuapanTerakhirMs.get()
            if (kiniMs - terakhirMs >= 30_000L && jaringLuapanTerakhirMs.compareAndSet(terakhirMs, kiniMs)) {
                Background.runReceiver(pending) {
                    val praLogin = try {
                        PreferencesManager.refreshInstance(appContext)
                        awaitingOwnerLogin(PreferencesManager.getInstance(appContext))
                    } catch (_: Exception) {
                        false
                    }
                    if (!praLogin) {
                        try {
                            com.redeye.parentalmonitor.utils.MessageScheduler.scheduleBootRestart(appContext)
                        } catch (_: Exception) {
                        }
                    }
                }
            } else {
                try { pending?.finish() } catch (_: Exception) {
                }
            }
        }
    }

    // Audit 2282: gerbang pra-login jalur peristiwa instan — keputusan
    // murni di OwnerAccess.awaitingLoginNoCache (diuji di OwnerAccessTest,
    // #2279), salinan pola ShutdownReceiver/AdminReceiver/PackageChangeReceiver:
    // PIN aktif tanpa owner berarti owner belum /login. Gagal baca
    // mengembalikan false — layanan tetap menahan lewat gerbang kirim
    // pra-login di sendFitted, jadi ini lapis kedua, bukan satu-satunya.
    private fun awaitingOwnerLogin(prefs: PreferencesManager): Boolean {
        return try {
            com.redeye.parentalmonitor.utils.OwnerAccess.awaitingLoginNoCache(
                prefs.ownerUserId, prefs.accessPin.isNotEmpty()
            )
        } catch (_: Exception) {
            false
        }
    }
}
