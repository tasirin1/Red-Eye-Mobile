package com.redeye.parentalmonitor.utils

object NotificationPrivacy {
    private val OTP_WORDS = arrayOf(
        "otp", "kode", "verifikasi", "verification", "otentikasi", "aktivasi", "konfirmasi",
        "token", "password", "kata sandi", "pin", "kode akses", "one time", "one-time",
        "code", "verify"
    )
    private val OTP_PATTERN = Regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            OTP_WORDS.joinToString("|") { Regex.escape(it) } +
            ")(?:(?![\\p{L}\\p{N}])|(?=\\d)|(?:" +
            OTP_WORDS.joinToString("|") { Regex.escape(it) } +
            ")(?:(?![\\p{L}\\p{N}])|(?=\\d)))"
    )
    // Pemisah grup mencakup koma/garis-miring/titik-dua (issue
    // #912): format "123,456", "123/456", "123:456" dari bank/
    // aplikasi dulu lolos karena kelas hanya [ .-]. Garis-bawah
    // ditambahkan pada issue #955: "123_456" juga format OTP
    // nyata yang dulu lolos utuh. Baris-baru/CR ditambahkan
    // pada issue #2240: "123\n456" dulu terbelah jadi dua
    // potong 3 digit yang masing-masing di bawah ambang.
    // Tab/spasi non-breaking ditambahkan pada issue #2267:
    // "123\t456" dan "123\u00A0456" tanpa kata kunci dulu lolos
    // karena pemisahnya tak dikenal.
    // Konsekuensi yang diterima:
    // jam "12:30"/tanggal "12/05/2026" di dalam notifikasi
    // konteks-OTP ikut tertopeng (arah aman privasi).
    // Spasi Unicode lain ditambahkan pada issue #2290:
    // "123\\u2003456" (en/em/thin space \\u2000-\\u200A, narrow
    // no-break \\u202F, medium math \\u205F, ideographic \\u3000,
    // ogham \\u1680, zero-width \\u200B) dulu terbelah jadi dua
    // grup 3 digit yang masing-masing di bawah ambang {3,} —
    // himpunan pemisah mengikuti #845 di MonitoringService.
    // Titik dua lebar penuh dan koma Arab ditambahkan pada
    // issue #2301: "123\uFF1A456" dan "123\u060C456" dulu
    // lolos karena kedua pemisah #845 ini belum dikenal —
    // residu #2290 yang terbukti probe. Kini himpunan
    // pemisah DIGIT_GROUPS lengkap mengikuti #845.
    private val DIGIT_GROUPS = Regex("(?<!\\d)\\d(?:[ ,\\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\uFF1A\\u060C./:\\n\\r_-]*\\d){3,}(?![ ,\\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\uFF1A\\u060C./:\\n\\r_-]*\\d)")
    // Batas atas diperlonggar ke 64 (issue #2229):
    // {4,16} lama meloloskan token campuran 17+ aksara
    // UTUH karena lookahead melarang kecocokan parsial.
    private val CODE_TOKENS = Regex("(?<![\\p{L}\\p{N}])[\\p{L}\\p{N}]{4,64}(?![\\p{L}\\p{N}])")
    // Kode 3 digit berdiri sendiri (issue #2240): DIGIT_GROUPS
    // butuh >=4 digit sehingga "Kode: 123" lolos utuh. Aturan
    // ini hanya jalan di mask() — bukan di hasCode() — supaya
    // angka 3 digit di pesan biasa ("antrian 123 di loket")
    // tetap tidak memicu penopengan.
    private val SHORT_DIGIT_CODE = Regex("(?<!\\d)\\d{3}(?!\\d)")
    // Kode alfanumerik bergrup-strip (AB-12-CD-34): potongan per grup terlalu
    // pendek untuk kedua pola di atas sehingga kode lolos utuh (issue #660).
    // Pemisah diperluas ke titik/garis-bawah/titik-dua/campuran (issue #694).
    // Pengulangan hingga 7 (issue #2228): batas {2,3}
    // lama hanya menutup 3-4 grup — kode 5+ segmen
    // (AB-12-CD-34-EF-56) tertopeng sebagian dan ekornya
    // bocor utuh karena lookahead akhir tak melarang
    // tanda hubung sesudah grup ke-4.
    private val GROUPED_CODES = Regex("(?<![\\p{L}\\p{N}])[\\p{L}\\p{N}]{2,8}(?:[-._:][\\p{L}\\p{N}]{2,8}){2,7}(?![\\p{L}\\p{N}])")
    // Varian pemisah spasi hanya untuk grup yang SETIAP grupnya campuran
    // huruf+angka (AB12 CD34 EF56) — grup murni berspasi (alamat
    // "RT 04 RW 05", "AB 12 CD 34") sengaja tidak ditopeng (issue #694).
    // Pemisah diperluas ke spasi Unicode/tab/NBSP (issue #2290).
    private val GROUPED_CODES_SPACED = Regex("(?<![\\p{L}\\p{N}])(?:(?=[\\p{L}\\p{N}]*\\p{L})(?=[\\p{L}\\p{N}]*\\p{N})[\\p{L}\\p{N}]{2,8})(?:[ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B](?:(?=[\\p{L}\\p{N}]*\\p{L})(?=[\\p{L}\\p{N}]*\\p{N})[\\p{L}\\p{N}]{2,8})){2,7}(?![\\p{L}\\p{N}])")

    fun isOtp(text: String): Boolean = OTP_PATTERN.containsMatchIn(text)

    fun hasCode(text: String): Boolean = DIGIT_GROUPS.containsMatchIn(text)

    // Keputusan penopengan (issue #2136): dulu hanya kata kunci OTP yang
    // memicu penopengan, sehingga kode bank tanpa kata kunci (mis.
    // "Transfer berhasil, ref 123456") terkirim utuh. Kini pola kode
    // (grup digit) pun memicu — konsekuensi yang diterima: angka mirip
    // kode di pesan biasa ikut tertopeng (arah aman privasi).
    fun shouldMask(text: String): Boolean = isOtp(text) || hasCode(text)

    private val MASK_TOKEN = "••••"

    fun mask(text: String): String {
        val groupedMasked = GROUPED_CODES_SPACED.replace(
            GROUPED_CODES.replace(text) { match ->
                val alnum = match.value.filter { it.isLetterOrDigit() }
                if (alnum.length >= 6 && alnum.any { it.isLetter() } && alnum.any { it.isDigit() }) MASK_TOKEN else match.value
            },
            MASK_TOKEN
        )
        val digitsMasked = DIGIT_GROUPS.replace(groupedMasked, MASK_TOKEN)
        val tokensMasked = CODE_TOKENS.replace(digitsMasked) { match ->
            val token = match.value
            // Campuran huruf+angka selalu ditopeng; kode
            // HURUF-SAJA kini ikut (issue #2229) bila
            // panjangnya khas kode verifikasi (6-8 aksara)
            // — kata biasa bahasa terhindar lewat konteks
            // OTP yang sudah menggerbang fungsi ini.
            // Tindak lanjut #2240: huruf-saja hanya dihitung
            // kode bila ada huruf BESAR setelah huruf pertama
            // (CamelCase/UPPERCASE, mis. "AbCdEf", "ABCDEF") —
            // aturan tanpa syarat ini terbukti menelan kata
            // biasa ("rekening", "panjang", "minutes",
            // "Alamat") dan memerahkan 4 tes lama di CI.
            // Kode huruf-saja huruf kecil semua ("abcdef")
            // atau kapital awal kalimat saja ("Abcdef")
            // tak terbedakan dari kata biasa — tetap lolos
            // (batas yang diterima, dicatat di README).
            if (token.any { it.isLetter() } && token.any { it.isDigit() }) MASK_TOKEN
            else if (token.length in 6..8 && token.all { it.isLetter() } && token.drop(1).any { it.isUpperCase() }) MASK_TOKEN
            else token
        }
        // Kode 3 digit berdiri sendiri (issue #2240) — sengaja
        // TERAKHIR: bila jalan sebelum CODE_TOKENS, "123" di
        // dalam token campuran "AB123CD" tertopeng duluan dan
        // sisa hurufnya bocor utuh.
        return SHORT_DIGIT_CODE.replace(tokensMasked, MASK_TOKEN)
    }
}
