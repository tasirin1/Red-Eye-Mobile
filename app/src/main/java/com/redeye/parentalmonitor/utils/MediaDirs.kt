package com.redeye.parentalmonitor.utils

import android.content.Context
import java.io.File

// Direktori antrean media (foto/video/audio belum terkirim).
//
// Issue #1443: antrean dulu tinggal di cacheDir, yang boleh
// dihapus Android kapan pun penyimpanan menipis — tanpa kabar
// ke aplikasi — sehingga foto tertahan/antrean offline lenyap
// senyap (flush tak pernah melihatnya, tak ada penghitung
// kehilangan, pemilik tak pernah tahu). Kini di filesDir
// subdir "media", yang tak pernah dibersihkan sistem.
// Berkas lama di cacheDir dipindah sekali (terbaik-upaya)
// pada pemakaian pertama.
object MediaDirs {

    @Volatile
    private var sudahMigrasi = false

    fun queueDir(context: Context): File {
        val dir = File(context.filesDir, "media")
        try {
            dir.mkdirs()
        } catch (_: Exception) {
        }
        if (!sudahMigrasi) {
            sudahMigrasi = true
            migrasi(context, dir)
        }
        return dir
    }

    private fun migrasi(context: Context, tujuan: File) {
        try {
            // Sapu sisa .mig yatim (issue #2232): proses
            // mati di tengah penyalinan migrasi meninggalkan
            // camera_*.mig yang tak ditengok siapa pun
            // selamanya. Yang berumur >1 jam pasti sisa —
            // migrasi aktif menuliskannya baru saja.
            try {
                val batasMig = System.currentTimeMillis() - 60 * 60_000L
                tujuan.listFiles { f -> f.isFile && f.name.endsWith(".mig") && f.lastModified() in 1 until batasMig }?.forEach {
                    try { it.delete() } catch (_: Exception) { }
                }
            } catch (_: Exception) {
            }
            val lama = context.cacheDir ?: return
            if (lama.absolutePath == tujuan.absolutePath) return
            lama.listFiles()?.forEach { f ->
                try {
                    if (!f.isFile) return@forEach
                    val n = f.name
                    val media = n.startsWith("camera_") || n.startsWith("screenshot_") ||
                        n.startsWith("video_") || n.startsWith("audio_")
                    if (!media) return@forEach
                    val dst = File(tujuan, n)
                    // Tujuan yang ada BERSAMA sumbernya hanya
                    // bisa sisa salinan parsial gagal lampau
                    // (migrasi utuh menghapus sumber) — buang
                    // agar tak menghalangi selamanya (issue
                    // #1455).
                    if (dst.exists()) {
                        try { dst.delete() } catch (_: Exception) { }
                    }
                    if (!f.renameTo(dst)) {
                        // Salin ke nama sementara; ganti nama
                        // hanya sesudah utuh. Gagal di tengah
                        // tak lagi meninggalkan berkas terpotong
                        // di antrean (issue #1455).
                        val tmp = File(tujuan, n + ".mig")
                        try {
                            f.copyTo(tmp, overwrite = true)
                            if (tmp.renameTo(dst)) {
                                f.delete()
                            } else {
                                tmp.delete()
                            }
                        } catch (_: Exception) {
                            try { tmp.delete() } catch (_: Exception) { }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }
}
