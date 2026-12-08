package com.redeye.parentalmonitor.utils

// Aturan gabung upgrade penyimpanan (issue #2253), diekstrak dari
// PreferencesManager.attemptUpgradeToPersistent agar terkunci uji
// (pola #977/#1673): isi store persisten lama selamat per kunci,
// jepretan volatile menang per kunci yang sama, dan kunci yang
// eksplisit dihapus selama sesi volatile ikut dibuang — kecuali
// ditulis lagi sesudah dihapus (tulis ulang membatalkan hapus).
// Tanpa aturan terakhir, rahasia restore yang dihapus saat
// volatile bangkit dari store lama.
object UpgradeMerge {
    fun merge(target: Map<String, Any?>, current: Map<String, Any?>, removed: Set<String>): Map<String, Any?> {
        val gabungan = HashMap(target)
        gabungan.putAll(current)
        gabungan.keys.removeAll(removed - current.keys)
        return gabungan
    }
}
