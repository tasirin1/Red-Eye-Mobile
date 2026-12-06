package com.redeye.parentalmonitor.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.redeye.parentalmonitor.R
import com.redeye.parentalmonitor.utils.ServiceStart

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
                    if (prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring) {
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
            try {
                val prefs = com.redeye.parentalmonitor.data.PreferencesManager.getInstance(appContext)
                if (prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring) {
                    com.redeye.parentalmonitor.data.MessageQueue.getInstance(appContext).addMessage("\u26A0\uFE0F Admin perangkat dimatikan di HP ini. Proteksi hapus aplikasi MATI.", true)
                    com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(appContext)
                }
            } catch (e: Exception) {
                android.util.Log.e("AdminReceiver", "Admin disabled alert failed", e)
            }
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
                val prefs = com.redeye.parentalmonitor.data.PreferencesManager.getInstance(appContext)
                if (prefs.isConfigured() && !prefs.userDisabledMonitoring && prefs.userConsentedMonitoring) {
                    com.redeye.parentalmonitor.data.MessageQueue.getInstance(appContext).addMessage(
                        "🚨 <b>Ada percobaan mematikan Device Admin</b>\nProteksi hapus aplikasi sebentar lagi mati. Foto + lokasi saya siapkan.",
                        true
                    )
                    com.redeye.parentalmonitor.utils.MessageScheduler.scheduleMessageSend(appContext)
                }
            } catch (_: Exception) {
            }
        }
        return try {
            context.getString(R.string.admin_disable_warning)
        } catch (_: Exception) {
            "Mematikan admin akan mematikan proteksi hapus aplikasi."
        }
    }
}

