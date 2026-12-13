package com.redeye.parentalmonitor.utils

// Kontrak pencocokan nomor SISI RIWAYAT (/history) —
// SENGAJA lebih ketat dari sisi kontak-dikenal
// (canonicalPhoneDigits/contactNumberMatches di
// MonitoringService, ekor-9 longgar): pencarian riwayat
// yang mengklaim "ada riwayat" atas kecocokan longgar
// menyesatkan pemilik, sedangkan tag kontak-dikenal yang
// longgar hanya soal label. Perbedaan ini keputusan, bukan
// kebetulan (issue #1225, DUGAAN audit-107 — ditutup
// terdokumentasi).
object PhoneNumbers {
    fun fuzzyLikePattern(digits: String): String = buildString(digits.length * 2 + 2) {
        append('%')
        for (digit in digits) append(digit).append('%')
    }

    fun altVariant(digits: String): String? {
        if (digits.isEmpty()) return null
        if (digits.startsWith("628") && digits.length in 10..15) return "0" + digits.substring(2)
        if (digits.startsWith("08") && digits.length in 10..14) return "62" + digits.substring(1)
        return null
    }

    fun numbersEqualFast(have: String, want: String, wantAlt: String?): Boolean {
        if (have == want) return true
        if (wantAlt != null && have == wantAlt) return true
        val haveAlt = altVariant(have)
        if (haveAlt != null) {
            if (haveAlt == want) return true
            if (wantAlt != null && haveAlt == wantAlt) return true
        }
        if (want.length >= 10 && suffixMatch(have, want)) return true
        if (wantAlt != null && wantAlt.length >= 10 && suffixMatch(have, wantAlt)) return true
        if (haveAlt != null) {
            if (want.length >= 10 && suffixMatch(haveAlt, want)) return true
            if (wantAlt != null && wantAlt.length >= 10 && suffixMatch(haveAlt, wantAlt)) return true
        }
        return false
    }

    private fun suffixMatch(a: String, b: String): Boolean {
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        if (short.length < 10) return false
        return long.endsWith(short)
    }

    // Pencarian kontak ekor 7-8 digit (issue #2375):
    // query LIKE ekor-7 menemukan calon, tetapi saringan
    // contactNumberMatches menolak sisi < 9 digit kecuali
    // sama persis — pencarian 7-8 digit selalu kosong.
    // Khusus jalur pencarian (bukan label kontak-dikenal):
    // nomor kontak yang berakhiran persis digit query
    // 7-8 digit adalah cocok.
    fun searchTailMatches(haveRaw: String, wantDigits: String): Boolean {
        val have = haveRaw.filter { it.isDigit() }
        val want = wantDigits.filter { it.isDigit() }
        if (want.length !in 7..8 || have.length < want.length) return false
        return have.endsWith(want)
    }

    fun matchesPrecomputed(haveRaw: String, wantDigits: String, wantAlt: String?): Boolean {
        val have = haveRaw.filter { it.isDigit() }
        if (have.isEmpty() || wantDigits.isEmpty()) return false
        if (wantDigits.length < 10) return have == wantDigits
        return numbersEqualFast(have, wantDigits, wantAlt)
    }
}
