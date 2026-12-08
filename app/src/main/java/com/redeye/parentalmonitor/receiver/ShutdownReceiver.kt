package com.redeye.parentalmonitor.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.redeye.parentalmonitor.network.TelegramClient
import com.redeye.parentalmonitor.network.TelegramMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

// Pesan terakhir saat perangkat dimatikan (keputusan
// pemilik 2026-11-12, paket jejak terakhir): pencuri
// biasanya langsung mematikan HP curian, jadi momen
// ACTION_SHUTDOWN dipakai mengantrekan pesan prioritas
// berisi lokasi terakhir yang tersimpan. Pengiriman
// adalah upaya terbaik yang balapan dengan proses mati
// sistem: pesan dicoba kirim langsung dulu (pola
// #2239), gagal = masuk antrean persisten dan
// dijadwalkan lewat MessageScheduler — bila jaringan
// keburu putus, pesan terkirim pada nyala berikutnya
// sebagai penanda kapan dan di mana perangkat terakhir
// terlihat.
class ShutdownReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_SHUTDOWN) return
        val appContext = context.applicationContext
        // Sinkron di onReceive (issue #2159): ACTION_SHUTDOWN
        // tak memberi waktu tambahan dan goAsync tak menunda
        // power-off, jadi pekerjaan di sini terbatas dan
        // langsung. Audit 2259: instans prefs disegarkan
        // dulu seperti AdminReceiver/BootReceiver — tanpa
        // ini, instans volatile (MemoryPrefs saat KeyStore
        // gagal) bisa memegang nilai basi dan alert tetap
        // terkirim sesudah pemilik mematikan monitoring.
        try {
            try { com.redeye.parentalmonitor.data.PreferencesManager.refreshInstance(appContext) } catch (_: Exception) { }
            val prefs = com.redeye.parentalmonitor.data.PreferencesManager.getInstance(appContext)
            // Audit 2279: jangan kumpulkan/kirim alert perangkat-mati pra-login —
            // sesudah /logout, lokasi terakhir pemegang HP saat ini terkirim ke chat
            // owner lama lewat kirimLangsung, atau terantre lalu dilepas ke siapa
            // pun yang login berikut. Satu gerbang di sini menutup kirim langsung
            // dan antrean sekaligus; alert saat login tak berubah.
            if (prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring && !awaitingOwnerLogin(prefs)) {
                kirimAlertMati(appContext, prefs)
            }
        } catch (e: Exception) {
            val jejak = com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))
            android.util.Log.e("ShutdownReceiver", "Alert perangkat-mati gagal: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n$jejak")
        }
    }

    // Audit 2279: gerbang pra-login jalur alert perangkat-mati — keputusan
    // murni di OwnerAccess.awaitingLoginNoCache (diuji di OwnerAccessTest),
    // sama seperti ownerLoginPending() di SendMessageWorker (#675) dan
    // sendAlert A11yMonitor (#2271): PIN aktif tanpa owner berarti owner
    // belum /login. Receiver ini tak punya cache kredensial seperti
    // MonitoringService, jadi baca prefs langsung; gagal baca mengembalikan
    // false (pola worker yang sama) — kirim langsung tetap mustahil saat itu
    // karena token/chat ikut terbaca default kosong, dan antrean yang sempat
    // ditulis ditahan worker sampai login berikut.
    private fun awaitingOwnerLogin(prefs: com.redeye.parentalmonitor.data.PreferencesManager): Boolean {
        return try {
            com.redeye.parentalmonitor.utils.OwnerAccess.awaitingLoginNoCache(
                prefs.ownerUserId, prefs.accessPin.isNotEmpty()
            )
        } catch (_: Exception) {
            false
        }
    }

    // Audit 2259: kirim langsung dulu (pola #2239) —
    // antrean + jadwal saja berarti pesan baru sampai
    // pada boot berikut, atau hilang total bila perangkat
    // di-wipe sebelum boot itu. Berhasil langsung = tak
    // diantrekan (hindari duplikat); gagal = antre +
    // jadwalkan seperti sebelumnya, dan kegagalan
    // penjadwalan dicatat, bukan hilang senyap. Audit
    // 2283: hasil TAK_PASTI (habis waktu, nasib kirim
    // tak diketahui) tetap diantre agar alert tak hilang
    // — arah gagal aman — tapi salinan antreannya
    // dilabeli kiriman ulang supaya pemilik tahu salinan
    // langsung mungkin sudah sampai.
    private fun kirimAlertMati(appContext: Context, prefs: com.redeye.parentalmonitor.data.PreferencesManager) {
        val teks = susunPesan(appContext, prefs)
        val hasil = kirimLangsung(appContext, prefs, teks)
        if (hasil == com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TERKIRIM) return
        // Audit 2283: TAK_PASTI diantre dengan label kiriman
        // ulang (pola #1671); GAGAL diantre apa adanya.
        val teksAntre = if (hasil == com.redeye.parentalmonitor.utils.TelegramSendPolicy.HasilKirimLangsung.TAK_PASTI) {
            com.redeye.parentalmonitor.utils.TelegramSendPolicy.labelKirimanUlang(teks)
        } else {
            teks
        }
        // Audit 2239: nilai kembali addMessage dulu
        // diabaikan — bila persist antrean gagal,
        // alert perangkat-mati hilang tanpa log.
        val masukAntrean = try {
            com.redeye.parentalmonitor.data.MessageQueue.getInstance(appContext)
                .addMessage(teksAntre, true)
        } catch (_: Exception) {
            false
        }
        if (!masukAntrean) {
            android.util.Log.w("ShutdownReceiver", "Alert perangkat-mati hilang: antrean gagal persist")
            return
        }
        try {
            com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(appContext)
        } catch (e: Exception) {
            val jejak = com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))
            android.util.Log.w("ShutdownReceiver", "Alert perangkat-mati terantre tapi gagal dijadwalkan: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n$jejak")
        }
    }

    // Audit 2259: kirim sinkron best-effort via TelegramClient
    // langsung — salinan pola AdminReceiver.kirimLangsung
    // (#2239: gerbang blokir-auth + rate-limit global tetap
    // berlaku; 429 ikut mengajari gerbang). Batas 10 dtk:
    // gagal = GAGAL dan pemanggil jatuh ke antrean. Audit
    // 2283: hasil tiga keadaan
    // (TelegramSendPolicy.HasilKirimLangsung), bukan
    // Boolean — habis waktu (null dari withTimeoutOrNull)
    // adalah TAK_PASTI, bukan GAGAL: server mungkin sudah
    // memproses POST sebelum pembatalan sampai, dan
    // pemanggil yang mengantre buta mengirim duplikat.
    // Audit 2299: IOException dari sendMessage juga
    // TAK_PASTI — OkHttp bisa gagal di tengah
    // tukar-menukar sesudah server menerima, jadi hanya
    // kegagalan pra-kirim (DNS/connect/handshake,
    // TelegramSendPolicy.klasifikasiGagalKirim) yang
    // dinilai GAGAL; IOException lain dilabeli pemanggil
    // sebagai kiriman ulang.
    // Jujur batasnya: proses bisa mati di tengah kirim langsung
    // sebelum antrean sempat ditulis — itu risiko sisa
    // power-off yang tak bisa dihapus, hanya diperkecil
    // karena kirim langsung yang berhasil tak butuh antrean.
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

    private fun susunPesan(context: Context, prefs: com.redeye.parentalmonitor.data.PreferencesManager): String {
        val teks = StringBuilder()
        teks.append("\u26A0\uFE0F <b>Perangkat dimatikan.</b>")
        try {
            val la = prefs.lastLocLatE6
            val lo = prefs.lastLocLonE6
            if (la != Long.MIN_VALUE && lo != Long.MIN_VALUE) {
                teks.append("\n\uD83D\uDCCD Lokasi terakhir: https://maps.google.com/?q=")
                teks.append(la / 1_000_000.0).append(",").append(lo / 1_000_000.0)
                val at = try { prefs.lastLocAt } catch (_: Exception) { 0L }
                val umurMs = System.currentTimeMillis() - at
                if (at > 0L && umurMs >= 0L) {
                    when {
                        umurMs < 60_000L -> teks.append(" (baru saja)")
                        umurMs < 60 * 60_000L -> teks.append(" (tercatat ").append(umurMs / 60_000L).append(" mnt lalu)")
                        else -> teks.append(" (tercatat ").append(umurMs / (60 * 60_000L)).append(" jam lalu)")
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                teks.append("\nBaterai saat dimatikan: ").append(level * 100 / scale).append("%")
            }
        } catch (_: Exception) {
        }
        return teks.toString()
    }
}
