package com.redeye.parentalmonitor.utils

import android.content.Context
import com.redeye.parentalmonitor.data.PreferencesManager

object RingVolume {
    private const val MAX_AGE_MS = 12 * 60 * 60_000L

    // Plafon umur mutlak untuk klausul kedua (issue
    // #2231): klausul volume-maksimum dulu mengabaikan
    // umur simpanan sama sekali, jadi keadaan tertinggal
    // berhari-hari (jalur gagal yang tak membersihkan)
    // bisa memulihkan volume lama senyap hanya karena
    // volume saat ini sedang maksimum.
    private const val MAX_AGE_ABSOLUTE_MS = 7 * 24 * 60 * 60_000L

    fun isRestorable(previous: Int, savedAt: Long, now: Long, currentVolume: Int, maxVolume: Int): Boolean {
        if (previous < 0 || savedAt <= 0L) return false
        val age = now - savedAt
        // Klausul kedua: umur NEGATIF (jam dimundurkan,
        // savedAt tampak masa depan) tetap lolos — itu
        // memang kasus yang klausul ini layani — tetapi
        // umur positif kini berplafon mutlak (issue #2231).
        return age in 0..MAX_AGE_MS || (maxVolume > 0 && currentVolume >= maxVolume && age <= MAX_AGE_ABSOLUTE_MS)
    }

    fun restoreStuck(context: Context, prefs: PreferencesManager): Boolean {
        val previous = try { prefs.ringPrevVolume } catch (_: Exception) { -1 }
        val savedAt = try { prefs.ringSavedAt } catch (_: Exception) { 0L }
        val now = System.currentTimeMillis()
        var restored = false
        val audioManager = try {
            context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        } catch (_: Exception) {
            null
        }
        val maxVolume = try {
            audioManager?.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM) ?: -1
        } catch (_: Exception) {
            -1
        }
        val currentVolume = try {
            audioManager?.getStreamVolume(android.media.AudioManager.STREAM_ALARM) ?: -1
        } catch (_: Exception) {
            -1
        }
        val usable = isRestorable(previous, savedAt, now, currentVolume, maxVolume)
        if (usable && audioManager != null) {
            try {
                audioManager.setStreamVolume(android.media.AudioManager.STREAM_ALARM, previous, 0)
                restored = true
            } catch (_: Exception) {
            }
        }
        if (restored || !usable) {
            try {
                prefs.clearRingStateSync()
            } catch (_: Exception) {
            }
        }
        return restored
    }
}
