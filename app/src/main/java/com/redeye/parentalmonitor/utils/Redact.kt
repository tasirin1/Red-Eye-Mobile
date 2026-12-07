package com.redeye.parentalmonitor.utils

object Redact {
    // Bentuk kanonik dan bentuk ter-encode URL (%3A, huruf besar/kecil) —
    // pesan galat yang memuat URL ber-token sebelumnya lolos fallback
    // (issue #707, sisa #724).
    private val TOKEN_FALLBACK = Regex("[0-9]{5,15}(?::|(?i:%3A))[A-Za-z0-9_-]{35,}")
    // Bentuk chat ID Telegram untuk pemanggil yang tak memegang
    // rahasia (issue #1176): grup super "-100" + 9-10 digit, atau
    // deret 9-10 digit berdiri sendiri (ID pengguna/bot). Deret
    // 11+ digit (stempel epoch milidetik, nomor telepon) sengaja
    // dibiarkan agar log tetap bisa didiagnosis.
    private val CHAT_ID_FALLBACK = Regex("-100[0-9]{9,10}(?![0-9])|(?<![0-9])[0-9]{9,10}(?![0-9])")
    private val LINE_SPLIT = Regex("(?<=[A-Za-z0-9_:-])\r?\n(?=[A-Za-z0-9_:-])")
    // Token terbelah SATU spasi/tab (issue #2289, residu pola
    // #724): belahan baris-baru sudah ditutup LINE_SPLIT di atas,
    // tapi belahan spasi/tab lolos kedua lintasan — kepala dan
    // ekor tampil terpisah. Alternatif pertama menutup belahan
    // ekor sesudah ':' (termasuk tepat sesudah ':'), alternatif
    // kedua belahan tepat sebelum ':', alternatif ketiga belahan
    // di kepala digit. Hanya DUA
    // belahan yang ditutup (issue #2302): kalimat jinak "12345: kata kata ..."
    // yang dirampatkan mencapai 35 aksara sengaja dibiarkan agar
    // teks diagnosis tak ikut tertutup, dan token terbelah tiga
    // kali atau lebih tetap menjadi residu.
    private val TOKEN_BELAH_SPASI = Regex("[0-9]{5,15}[ \t]*(?::|(?i:%3A))[ \t]*[A-Za-z0-9_-]{0,34}(?:[ \t]+[A-Za-z0-9_-]+){1,2}|[0-9]{5,15}[ \t]+(?::|(?i:%3A))[A-Za-z0-9_-]{35,}|[0-9]+[ \t]+[0-9]+(?::|(?i:%3A))[A-Za-z0-9_-]{35,}")
    private val SPASI_TAB = Regex("[ \t]+")
    // PIN plaintext berlabel (issue #2287): accessPin tersimpan
    // sejak #2248 berupa hash PBKDF2, jadi replace literal
    // tak pernah cocok dengan PIN plaintext 6-12 digit — PIN
    // yang digemakan pesan (mis. JSON restore "accessPin":
    // "123456" dari cadangan lama, atau "PIN 123456") tak
    // punya jalur redaksi. Hash sendiri tetap diserahkan
    // sebagai rahasia dan menutup literal hash; pola ini
    // menutup bentuk berlabelnya. Deret tanpa label sengaja
    // TIDAK ditutup (doktrin #1190: epoch detik, update_id).
    // Batas kata mengecualikan "mapping"/"pinDropped".
    private val PIN_BERLABEL = Regex("(?i)(?<![A-Za-z])(accessPin|pin)(?![A-Za-z])[^0-9A-Za-z]{0,4}[0-9]+(?![0-9])")

    // Audit 2287: hanya deret 6-12 digit (panjang PIN sah,
    // AccessPin.MIN/MAX_LENGTH) yang ditopeng; deret lebih
    // pendek/panjang sesudah label dibiarkan utuh.
    private fun samarkanPinBerlabel(teks: String): String {
        return PIN_BERLABEL.replace(teks) { cocok ->
            val utuh = cocok.value
            val awalDigit = utuh.indexOfFirst { it.isDigit() }
            if (awalDigit < 0) utuh else {
                val digit = utuh.substring(awalDigit)
                if (digit.length in 6..12) utuh.substring(0, awalDigit) + "***" else utuh
            }
        }
    }

    // Audit 2289: rapatkan calon token terbelah spasi/tab lalu
    // cocokkan ulang ke TOKEN_FALLBACK — hanya ditopeng bila
    // bentuk rapatnya memang token (ekor 35+ aksara), bila tidak
    // teks asli dikembalikan utuh.
    // Audit 2302: pola di atas merapatkan sampai DUA belahan
    // tambahan, tetapi penggantinya HANYA menutup awalan
    // tersingkat (per segmen) yang rapatnya sudah token —
    // segmen terakhir yang tak diperlukan (mis. kata "ok"
    // sesudah token, tes #2289) dibiarkan utuh. Menutup
    // seluruh match sekaligus terbukti memakan kata itu
    // (CI merah: tokenTerbelahSpasiAtauTabDitopeng :62).
    private fun samarkanTokenBelahSpasi(teks: String): String {
        return TOKEN_BELAH_SPASI.replace(teks) { cocok ->
            val utuh = cocok.value
            val rapat = StringBuilder()
            var ujung = 0
            var ketemu = false
            for (segmen in SPASI_TAB.split(utuh)) {
                val awal = utuh.indexOf(segmen, ujung)
                if (awal < 0) break
                rapat.append(segmen)
                ujung = awal + segmen.length
                if (TOKEN_FALLBACK.containsMatchIn(rapat.toString())) {
                    ketemu = true
                    break
                }
            }
            if (!ketemu) utuh else "***" + utuh.substring(ujung)
        }
    }

    fun token(value: String?, vararg secrets: String): String {
        val src: String = value ?: ""
        if (src.isEmpty()) return ""
        // Fallback bentuk chat hanya untuk pemanggil TANPA
        // rahasia (issue #1190): pemanggil ber-rahasia sudah
        // menutup chat ID-nya sendiri secara eksplisit, dan
        // penerapan buta menelan deret 9-10 digit sah lain
        // (epoch detik, update_id) yang dibutuhkan diagnosis.
        // Audit 2288: array berisi string kosong semua
        // dianggap tanpa rahasia — CrashReporter selalu
        // menyerahkan 7 elemen yang saat belum terkonfigurasi
        // semuanya "".
        val samarkanBentukChat = secrets.none { it.isNotEmpty() }
        var out = src
        for (secret in secrets) {
            if (secret.isEmpty()) continue
            out = if (secret.length < 10 && secret.all { it.isDigit() }) replaceDigitBounded(out, secret) else out.replace(secret, "***")
        }
        // Audit 2287: PIN plaintext berlabel ditopeng di sini
        // agar ikut terbawa lintasan tanpa ':' di bawah.
        out = samarkanPinBerlabel(out)
        if (!out.contains(':') && !out.contains("%3a", ignoreCase = true)) return if (samarkanBentukChat) out.replace(CHAT_ID_FALLBACK, "***") else out
        val direct = samarkanTokenBelahSpasi(out.replace(TOKEN_FALLBACK, "***"))
        // Token terbelah baris: satukan baris di antara karakter token lalu
        // coba lagi — dijalankan juga sesudah penggantian langsung berhasil,
        // agar token terbelah kedua dalam string yang sama tidak lolos
        // (issue #724). Teks hanya diubah bila pola token benar-benar cocok.
        val joined = direct.replace(LINE_SPLIT, "")
        val rejoined = joined.replace(TOKEN_FALLBACK, "***")
        // Audit 2287: diterapkan lagi sesudah penyatuan baris —
        // PIN yang terbelah baris ("PIN 123\n456") baru utuh
        // di sini, jadi lintasan pertama di atas tak melihatnya.
        // Bentuk gabungan hanya dipakai bila di sana memang ada
        // PIN berlabel; bila tidak, teks asli (direct) yang
        // dipakai agar baris-baris jinak tak ikut tersambung
        // (pola #724 di atas).
        val hasil = if (rejoined != joined) samarkanPinBerlabel(rejoined) else {
            val gabungPin = samarkanPinBerlabel(joined)
            if (gabungPin != joined) gabungPin else direct
        }
        // Fallback chat ID diterapkan PALING AKHIR (perbaikan
        // urutan): menerapkannya sebelum pola token membuat
        // kepala digit token tertutup lebih dulu sehingga pola
        // token tak lagi cocok dan token terbelah lolos utuh —
        // terbukti oleh CI merah v1.6.609 (2 uji RedactTest).
        return if (samarkanBentukChat) hasil.replace(CHAT_ID_FALLBACK, "***") else hasil
    }

    private fun replaceDigitBounded(src: String, secret: String): String {
        var idx = src.indexOf(secret)
        if (idx < 0) return src
        val out = StringBuilder(src.length)
        var pos = 0
        while (idx >= 0) {
            val beforeOk = idx == 0 || !src[idx - 1].isDigit()
            val end = idx + secret.length
            val afterOk = end >= src.length || !src[end].isDigit()
            out.append(src, pos, idx)
            if (beforeOk && afterOk) out.append("***") else out.append(src, idx, end)
            pos = end
            idx = src.indexOf(secret, pos)
        }
        out.append(src, pos, src.length)
        return out.toString()
    }
}
