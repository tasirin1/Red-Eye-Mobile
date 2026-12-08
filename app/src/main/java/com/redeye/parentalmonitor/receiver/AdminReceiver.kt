package com.redeye.parentalmonitor.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.network.TelegramMessage
import com.redeye.parentalmonitor.utils.ServiceStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class AdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.i("AdminReceiver", "Device Admin enabled")
    }

    override fun onPasswordFailed(context: Context, intent: Intent) {
        super.onPasswordFailed(context, intent)
        val appContext = context.applicationContext
        // Gagal baca DPM = TAK DIKETAHUI, bukan 0 (issue
        // #2214): melaporkan "0 percobaan" pada peristiwa
        // gagal-buka-kunci sungguhan adalah laporan faktual
        // yang salah untuk aplikasi anti-maling. -1 menjadi
        // penanda tak-diketahui bagi layanan.
        val attempts = try {
            val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            dpm.currentFailedPasswordAttempts
        } catch (_: Exception) {
            -1
        }
        var mulaiGagal = false
        try {
            val alert = Intent(appContext, com.redeye.parentalmonitor.service.MonitoringService::class.java).apply {
                action = com.redeye.parentalmonitor.service.MonitoringService.ACTION_UNLOCK_FAILED
                putExtra(com.redeye.parentalmonitor.service.MonitoringService.EXTRA_UNLOCK_ATTEMPTS, attempts)
            }
            ServiceStart.startForeground(appContext, alert)
        } catch (_: Exception) {
            mulaiGagal = true
        }
        if (mulaiGagal) {
            val pending = try { goAsync() } catch (_: Exception) { null }
            com.redeye.parentalmonitor.utils.Background.runReceiver(pending) {
                try { com.redeye.parentalmonitor.data.PreferencesManager.refreshInstance(appContext) } catch (_: Exception) { }
                try {
                    val prefs = com.redeye.parentalmonitor.data.PreferencesManager.getInstance(appContext)
                    // Audit 2281: jangan antre hitungan gagal buka-kunci pra-login —
                    // sesudah /logout, hitungan pemegang HP saat ini terantre lalu
                    // dilepas ke siapa pun yang login berikut (pola #2270). Jalur
                    // utama ke layanan sudah digerbang kirim pra-login di
                    // sendToTelegramStatus, jadi hanya jalur darurat antrean ini
                    // yang bocor; alert saat login tak berubah.
                    if (prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring && !awaitingOwnerLogin(prefs)) {
                        com.redeye.parentalmonitor.data.MessageQueue.getInstance(appContext).addMessage(
                            if (attempts >= 0) "🔐 <b>Percobaan buka kunci gagal</b>\nAda $attempts percobaan PIN salah tercatat di HP ini."
                            else "🔐 <b>Percobaan buka kunci gagal</b>\nAda percobaan PIN salah di HP ini (jumlah pastinya tak terbaca).",
                            true
                        )
                        com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(appContext)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.w("AdminReceiver", "Device Admin disabled!")
        try {
            Toast.makeText(context, context.getString(R.string.admin_disabled), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
        val pending = try { goAsync() } catch (_: Exception) { null }
        // appContext ditangkap DULU (issue #2215): lambda
        // berjalan asinkron sesudah receiver selesai -
        // memakai context receiver mentah di dalamnya
        // tak konsisten dengan onPasswordFailed dan
        // onDisableRequested di berkas ini.
        val appContext = context.applicationContext
        com.redeye.parentalmonitor.utils.Background.runReceiver(pending) {
            try { com.redeye.parentalmonitor.data.PreferencesManager.refreshInstance(appContext) } catch (_: Exception) { }
            kirimAlertAdmin(appContext, "\u26A0\uFE0F Admin perangkat dimatikan di HP ini. Proteksi hapus aplikasi MATI.")
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        if (com.redeye.parentalmonitor.BuildConfig.DEBUG) android.util.Log.w("AdminReceiver", "Attempting to disable Device Admin!")
        val appContext = context.applicationContext
        try {
            val alert = Intent(appContext, com.redeye.parentalmonitor.service.MonitoringService::class.java).apply {
                action = com.redeye.parentalmonitor.service.MonitoringService.ACTION_ADMIN_ALERT
            }
            ServiceStart.startForeground(appContext, alert)
        } catch (_: Exception) {
        }
        // goAsync + runReceiver seperti onDisabled/onPasswordFailed
        // (issue #964): pola lama melempar pekerjaan ke executor
        // bersama lalu return tanpa goAsync — proses boleh dibunuh
        // sistem sesudah callback kembali, dan alert prioritas
        // "proteksi mau mati" hilang sebelum sempat terantre.
        val pending = try { goAsync() } catch (_: Exception) { null }
        com.redeye.parentalmonitor.utils.Background.runReceiver(pending) {
            try {
                com.redeye.parentalmonitor.data.PreferencesManager.refreshInstance(appContext)
            } catch (_: Exception) {
            }
            kirimAlertAdmin(appContext, "🚨 <b>Ada percobaan mematikan Device Admin</b>\nProteksi hapus aplikasi sebentar lagi mati. Foto + lokasi saya siapkan.")
        }
        return try {
            context.getString(R.string.admin_disable_warning)
        } catch (_: Exception) {
            "Mematikan admin akan mematikan proteksi hapus aplikasi."
        }
    }

    // Audit 2239: alert admin dikirim langsung best-effort,
    // bukan hanya antrean — antrean async kalah balapan
    // dengan uninstall sesudah admin dimatikan. Berhasil
    // langsung = tak perlu antre (hindari duplikat); gagal
    // = antre + jadwalkan seperti sebelumnya. Audit 2283:
    // hasil TAK_PASTI (habis waktu, nasib kirim tak
    // diketahui) tetap diantre agar alert tak hilang —
    // arah gagal aman — tapi salinan antreannya dilabeli
    // kiriman ulang supaya pemilik tahu salinan langsung
    // mungkin sudah sampai. Dijalankan di
    // benang Background.runReceiver, bukan benang utama (ANR).
    private fun kirimAlertAdmin(appContext: Context, teks: String) {
        try {
            val prefs = com.redeye.parentalmonitor.data.PreferencesManager.getInstance(appContext)
            // Audit 2280: jangan kumpulkan/kirim alert admin pra-login —
            // sesudah /logout, "Admin perangkat dimatikan" / "percobaan
            // mematikan Device Admin" terkirim langsung ke chat owner lama
            // lewat kirimLangsung, atau terantre lalu dilepas ke siapa pun
            // yang login berikut. Satu gerbang di sini menutup kirim langsung
            // dan antrean sekaligus, pola yang sama dengan ShutdownReceiver
            // (#2279); alert saat login tak berubah.
            if (!prefs.isConfigured() || prefs.userDisabledMonitoring || !prefs.userConsentedMonitoring || awaitingOwnerLogin(prefs)) return
            val hasil = kirimLangsung(appContext, prefs, teks)
            if (hasil == com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TERKIRIM) return
            // Audit 2283: TAK_PASTI diantre dengan label kiriman
            // ulang (pola #1671); GAGAL diantre apa adanya.
            val teksAntre = if (hasil == com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TAK_PASTI) {
                com.redeye.parentalmonitor.utils.TelegramSendPolicy.labelKirimanUlang(teks)
            } else {
                teks
            }
            val masukAntrean = try {
                com.redeye.parentalmonitor.data.MessageQueue.getInstance(appContext).addMessage(teksAntre, true)
            } catch (_: Exception) {
                false
            }
            if (!masukAntrean) {
                android.util.Log.e("AdminReceiver", "Alert admin hilang: antrean gagal persist sesudah kirim langsung gagal")
            }
            com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(appContext)
        } catch (e: Exception) {
            val jejak = com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))
            android.util.Log.e("AdminReceiver", "Admin alert failed: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n$jejak")
        }
    }

    // Audit 2280: gerbang pra-login jalur alert admin — keputusan
    // murni di OwnerAccess.awaitingLoginNoCache (diuji di OwnerAccessTest,
    // #2279), salinan pola ShutdownReceiver: PIN aktif tanpa owner berarti
    // owner belum /login. Gagal baca mengembalikan false — kirim langsung
    // tetap mustahil saat itu karena token/chat ikut terbaca default kosong,
    // dan antrean yang sempat ditulis ditahan worker sampai login berikut.
    private fun awaitingOwnerLogin(prefs: com.redeye.parentalmonitor.data.PreferencesManager): Boolean {
        return try {
            com.redeye.parentalmonitor.utils.OwnerAccess.awaitingLoginNoCache(
                prefs.ownerUserId, prefs.accessPin.isNotEmpty()
            )
        } catch (_: Exception) {
            false
        }
    }

    // Audit 2239: kirim sinkron best-effort via TelegramClient
    // langsung — pola MonitoringService.sendDirect (gerbang
    // blokir-auth + rate-limit global tetap berlaku; 429 ikut
    // mengajari gerbang). Batas 10 dtk: jendela goAsync
    // receiver tak memberi waktu lebih. Audit 2283: hasil
    // tiga keadaan (TelegramSendPolicy.HasilKirimLangsung),
    // bukan Boolean — habis waktu (null dari
    // withTimeoutOrNull) adalah TAK_PASTI, bukan GAGAL:
    // respons yang tiba sesudah 10 dtk berarti server
    // mungkin sudah memproses POST sebelum pembatalan
    // sampai, dan pemanggil yang mengantre buta mengirim
    // duplikat. Audit 2299: IOException dari sendMessage
    // juga TAK_PASTI, bukan GAGAL — OkHttp bisa gagal di
    // tengah tukar-menukar sesudah server menerima, jadi
    // hanya kegagalan pra-kirim (DNS/connect/handshake,
    // TelegramSendPolicy.klasifikasiGagalKirim) yang
    // dinilai GAGAL; IOException lain dilabeli pemanggil
    // sebagai kiriman ulang. Hanya penolakan yang terlihat
    // (respons error, 429) dan kegagalan pra-kirim yang
    // dinilai GAGAL.
    private fun kirimLangsung(appContext: Context, prefs: com.redeye.parentalmonitor.data.PreferencesManager, teks: String): com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung {
        return try {
            if (com.redeye.parentalmonitor.utils.NetworkUtils.isAuthBlocked(prefs)) return com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
            if (com.redeye.parentalmonitor.utils.NetworkUtils.rateLimitedRemainMs() > 0L) return com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
            val token = try { prefs.botToken } catch (_: Exception) { "" }
            val chatId = try { prefs.chatId } catch (_: Exception) { "" }
            if (token.isEmpty() || chatId.isEmpty()) return com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
            runBlocking {
                withTimeoutOrNull(10_000L) {
                    // Audit 2299: IOException dari sendMessage
                    // belum tentu berarti server belum memproses
                    // POST (OkHttp: jaringan bisa gagal di tengah
                    // tukar-menukar sesudah server menerima) —
                    // hanya yang terbukti pra-kirim yang GAGAL,
                    // sisanya TAK_PASTI agar pemanggil melabeli
                    // salinan antrean. Hanya IOException yang
                    // ditangkap di sini: CancellationException
                    // dari habis waktu harus lolos ke
                    // withTimeoutOrNull (null -> TAK_PASTI),
                    // dan pengecualian lain tetap GAGAL lewat
                    // catch-all luar seperti sebelumnya.
                    val response = try {
                        TelegramClient.api.sendMessage(
                            "https://api.telegram.org/bot${token}/sendMessage",
                            TelegramMessage(chatId = chatId, text = teks, parseMode = "HTML")
                        )
                    } catch (e: java.io.IOException) {
                        return@withTimeoutOrNull com.redeye.parentalmonitor.utils.TelegramSendPolicy.klasifikasiGagalKirim(e)
                    }
                    if (response.code() == 429) {
                        val retryAfter = try { com.redeye.parentalmonitor.utils.NetworkUtils.parseRetryAfter(response.errorBody()?.string()) } catch (_: Exception) { 5L }
                        com.redeye.parentalmonitor.utils.NetworkUtils.noteRateLimited(retryAfter)
                        com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
                    } else {
                        if (!response.isSuccessful) {
                            try { response.errorBody()?.close() } catch (_: Exception) { }
                        }
                        // Audit 2263: ok:true saja bukan bukti kirim — wajib ada
                        // result.message_id sah (gerbang #2261); tanpa itu
                        // GAGAL agar pemanggil jatuh ke antrean.
                        if (response.isSuccessful && response.body()?.ok == true &&
                            com.redeye.parentalmonitor.utils.TelegramSendPolicy.hasValidMessageId(response.body()?.result)) {
                            com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TERKIRIM
                        } else {
                            com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
                        }
                    }
                } ?: com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TAK_PASTI
            }
        } catch (_: Exception) {
            com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.GAGAL
        }
    }
}

