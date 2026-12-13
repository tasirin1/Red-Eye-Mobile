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
    // residu #2290 yang terbukti probe.
    // Keluarga zero-width dilengkapi pada issue #2309:
    // "123\u200C456" (dan \u200D/\uFEFF/\u00AD) dulu lolos
    // karena dari keluarga ini hanya \u200B yang dikenal —
    // klaim lama "himpunan lengkap mengikuti #845" salah
    // untuk keluarga ini. Kini keempatnya masuk, menyamai
    // ZERO_WIDTH_REGEX di MonitoringService.
    private val DIGIT_GROUPS = Regex("(?<!\\d)\\d(?:[ ,\\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\u200C\\u200D\\uFEFF\\u00AD\\uFF1A\\u060C./:\\n\\r_-]*\\d){3,}(?![ ,\\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\u200C\\u200D\\uFEFF\\u00AD\\uFF1A\\u060C./:\\n\\r_-]*\\d)")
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
    // Titik dua lebar penuh dan koma Arab ditambahkan pada
    // issue #2308: "AB12：CD34：EF56" dulu lolos dari mask()
    // sekalipun karena kedua pemisah #2301 ini belum dikenal
    // pola grup — residu #2301 di level pola grup.
    // Grup lebih panjang, pemisah / dan ,, dan grup lebih
    // banyak (issue #2346): grup pertama 10 aksara
    // ("AB12CD34EF-GH56-IJ78"), pemisah garis-miring/koma
    // yang dikenal DIGIT_GROUPS, dan kode 9 grup dulu
    // lolos gerbang atau bocor grup ekornya.
    private val GROUPED_CODES = Regex("(?<![\\p{L}\\p{N}])[\\p{L}\\p{N}]{2,16}(?:[-._:/,\\uFF1A\\u060C][\\p{L}\\p{N}]{2,16}){2,15}(?![\\p{L}\\p{N}])")
    // Kode bergrup DUA segmen dengan pemisah lebar penuh /
    // koma Arab saja (issue #2308): "AB12：CD34" hanya punya
    // 2 grup sehingga GROUPED_CODES ({2,7} pengulangan =
    // minimal 3 grup) tak pernah cocok — lolos dari mask()
    // sekalipun. Dua grup dengan pemisah biasa sengaja tetap
    // bukan kode ("HEMAT-50", "AB-12" — kontrol #660): yang
    // dibuka di sini hanya pemisah yang praktis tak pernah
    // muncul di teks biasa, dan saringan campuran huruf+angka
    // di mask()/hasGroupedCode() tetap berlaku.
    private val GROUPED_CODES_TWO = Regex("(?<![\\p{L}\\p{N}])[\\p{L}\\p{N}]{2,16}[\\uFF1A\\u060C][\\p{L}\\p{N}]{2,16}(?![\\p{L}\\p{N}])")
    // Varian pemisah spasi hanya untuk grup yang SETIAP grupnya campuran
    // huruf+angka (AB12 CD34 EF56) — grup murni berspasi (alamat
    // "RT 04 RW 05", "AB 12 CD 34") sengaja tidak ditopeng (issue #694).
    // Pemisah diperluas ke spasi Unicode/tab/NBSP (issue #2290).
    // Keluarga zero-width dilengkapi pada issue #2309:
    // grup campuran berpisah \u200C/\u200D/\uFEFF/\u00AD
    // dulu lolos gerbang karena hanya \u200B yang dikenal — residu #2309
    // yang sama seperti DIGIT_GROUPS; kini menyamai ZERO_WIDTH_REGEX.
    private val GROUPED_CODES_SPACED = Regex("(?<![\\p{L}\\p{N}])(?:(?=[\\p{L}\\p{N}]*\\p{L})(?=[\\p{L}\\p{N}]*\\p{N})[\\p{L}\\p{N}]{2,16})(?:[ \\t\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\u200B\\u200C\\u200D\\uFEFF\\u00AD](?:(?=[\\p{L}\\p{N}]*\\p{L})(?=[\\p{L}\\p{N}]*\\p{N})[\\p{L}\\p{N}]{2,16})){2,15}(?![\\p{L}\\p{N}])")

    fun isOtp(text: String): Boolean = OTP_PATTERN.containsMatchIn(text)

    // Saringan yang sama dengan lambda di mask(): pola grup
    // hanya dihitung kode bila gabungan alfanumeriknya
    // campuran huruf+angka — grup huruf-saja ("AB-CD-EF")
    // atau digit-saja ("12-34-56", sudah ditutup
    // DIGIT_GROUPS) bukan kode bergrup di sini.
    private fun isMixedCode(matchValue: String, minLength: Int): Boolean {
        val alnum = matchValue.filter { it.isLetterOrDigit() }
        return alnum.length >= minLength && alnum.any { it.isLetter() } && alnum.any { it.isDigit() }
    }

    // Kode alfanumerik bergrup (issue #2308): GROUPED_CODES /
    // GROUPED_CODES_SPACED / GROUPED_CODES_TWO hanya dipakai
    // di dalam mask() sehingga kode bergrup tanpa kata kunci
    // tak pernah memicu gerbang shouldMask — kini gerbang
    // ikut mengenalnya, dengan saringan yang sama seperti
    // mask() supaya kalimat jinak tak ikut tertutup.
    private fun hasGroupedCode(text: String): Boolean =
        GROUPED_CODES.findAll(text).any { isMixedCode(it.value, 6) } ||
            GROUPED_CODES_SPACED.containsMatchIn(text) ||
            GROUPED_CODES_TWO.findAll(text).any { isMixedCode(it.value, 4) }

    fun hasCode(text: String): Boolean = DIGIT_GROUPS.containsMatchIn(text) || hasGroupedCode(text)

    // Keputusan penopengan (issue #2136): dulu hanya kata kunci OTP yang
    // memicu penopengan, sehingga kode bank tanpa kata kunci (mis.
    // "Transfer berhasil, ref 123456") terkirim utuh. Kini pola kode
    // (grup digit) pun memicu — konsekuensi yang diterima: angka mirip
    // kode di pesan biasa ikut tertopeng (arah aman privasi).
    // Issue #2308: kode alfanumerik bergrup tanpa kata kunci
    // ("AB-12-CD-34", "AB12 CD34 EF56") kini ikut memicu
    // lewat hasGroupedCode() — mask() sudah menutupnya sejak
    // #660/#694, hanya gerbangnya yang belum mengenalnya.
    fun shouldMask(text: String): Boolean = isOtp(text) || hasCode(text)

    private val MASK_TOKEN = "••••"

    fun mask(text: String): String {
        // Urutan sengaja: GROUPED_CODES (3+ grup) dulu supaya
        // "AB12：CD34：EF56" tertutup satu token utuh — bila
        // GROUPED_CODES_TWO jalan duluan, ia menutup dua grup
        // pertama dan sisanya jadi token kedua ("••••：••••").
        val groupedMasked = GROUPED_CODES_SPACED.replace(
            GROUPED_CODES_TWO.replace(
                GROUPED_CODES.replace(text) { match ->
                    if (isMixedCode(match.value, 6)) MASK_TOKEN else match.value
                }
            ) { match ->
                if (isMixedCode(match.value, 4)) MASK_TOKEN else match.value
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
