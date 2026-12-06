package com.redeye.parentalmonitor.utils

object RestorePinGate {
    const val MAX_FAILURES = 3
    const val LOCK_MS = 15 * 60_000L

    fun locked(lockoutUntil: Long, now: Long): Boolean = now < lockoutUntil

    // Kunci ganda jam dinding + jam monoton (issue #687). elapsedRealtime
    // monoton selama satu boot dan hanya mengulang saat reboot, jadi:
    // selama boot yang sama keputusan memakai jam monoton — memajukan
    // jam dinding tidak membuka kunci lebih awal. Sesudah reboot
    // keputusan memakai jam dinding seperti semula.
    // Boot yang sama WAJIB dibuktikan lewat pasangan jam (issue
    // #957): syarat lama elapsedNow >= elapsedAtLock terpenuhi
    // lagi sesudah reboot begitu uptime baru melewati jangkar
    // lama, dan jendela 15 menit dihitung ulang dari sana —
    // kunci palsu padahal tenggat dinding sudah lama lewat.
    // BootClock.sameBootOrClockShift membuktikan boot yang sama
    // sambil tetap menoleransi koreksi jam di tengah kunci.
    fun locked(lockoutUntilWall: Long, wallNow: Long, elapsedAtLock: Long, elapsedNow: Long): Boolean {
        return locked(lockoutUntilWall, wallNow, elapsedAtLock, elapsedNow, LOCK_MS)
    }

    // Varian berdurasian bebas (issue #1251): gerbang lain yang
    // masa kuncinya bukan 15 menit (kunci global /login = 10
    // menit) memakai semantik jam ganda yang sama.
    fun locked(lockoutUntilWall: Long, wallNow: Long, elapsedAtLock: Long, elapsedNow: Long, lockMs: Long): Boolean {
        if (elapsedAtLock > 0L && elapsedNow >= elapsedAtLock) {
            val wallAtLock = lockoutUntilWall - lockMs
            if (BootClock.sameBootOrClockShift(wallAtLock, elapsedAtLock, wallNow, elapsedNow)) {
                return elapsedNow - elapsedAtLock < lockMs
            }
        }
        return wallNow < lockoutUntilWall
    }

    fun registerFailure(failCount: Int, now: Long): Pair<Int, Long> {
        val next = failCount.coerceAtLeast(0) + 1
        return if (next >= MAX_FAILURES) 0 to (now + LOCK_MS) else next to 0L
    }

    // Biaya derivasi kunci percobaan (issue #2250):
    // sama dengan hash PIN akses #2248 — 100 ribu
    // iterasi PBKDF2, garam 16 byte. Probe independen
    // (hashlib): satu kunci ~52 ms vs SHA-256 sekali
    // jalan ~0,001 ms, jadi ~50.000x lebih lambat
    // per tebakan.
    private const val ATTEMPT_KEY_ITERATIONS = 100_000
    private const val ATTEMPT_KEY_SALT_BYTES = 16

    // Kunci percobaan = pasangan (berkas, PIN) (issue #873): kegagalan
    // dekripsi tak bisa membedakan PIN salah dari berkas RUSAK —
    // keduanya gagal di tag AES-GCM yang sama. Menghitung percobaan
    // yang PERSIS sama berulang kali menghukum pemilik yang mencoba
    // lagi berkas rusak yang sama dengan PIN yang benar (3x -> kunci
    // 15 menit). Percobaan identik tak membawa tebakan baru, jadi
    // hanya percobaan BERBEDA yang dihitung; tebakan PIN berbeda atas
    // berkas yang sama tetap terhitung satu per satu.
    //
    // Kunci percobaan BUKAN lagi SHA-256 polos tanpa garam
    // (issue #2250): hash sekali jalan atas PIN backup
    // numerik bisa di-brute-force offline dalam hitungan
    // menit dari prefs terdekripsi (root/backup) — lalu
    // PIN yang bocor membuka SEMUA blob cadangan pemilik.
    // Kini PBKDF2-HMAC-SHA256 100.000 iterasi dengan garam
    // deterministik dari berkas (16 byte pertama SHA-256
    // isi blob): garam acak tak bisa dipakai karena kunci
    // harus deterministik — percobaan (berkas, PIN) yang
    // sama di proses/restart berbeda wajib menghasilkan
    // kunci yang sama agar dedup #873 tetap jalan, dan
    // tak ada tempat menyimpan garam per-berkas selain
    // kunci terakhir ini sendiri. Garam yang terikat
    // berkas membuat kunci berbeda antar-berkas walau
    // PIN-nya sama, dan penyerang tetap membayar
    // 100 ribu iterasi per tebakan per berkas. Format
    // keluaran tetap hex 64 aksara seperti dulu, jadi
    // perbandingan di registerFailure tak berubah;
    // kunci lama (SHA-256) tak pernah sama dengan kunci
    // baru, jadi percobaan pertama sesudah upgrade
    // selalu terhitung — arah fail-closed yang aman
    // (satu hitungan ekstra, bukan satu tebakan gratis).
    fun attemptKey(blob: String, pin: String): String {
        return try {
            val salt = java.security.MessageDigest.getInstance("SHA-256")
                .digest(blob.toByteArray(Charsets.UTF_8)).copyOf(ATTEMPT_KEY_SALT_BYTES)
            // Derivasi pabrik-dulu seperti AccessPin #2248
            // (SettingsBackup.deriveKey jatuh ke PBKDF2
            // tulisan tangan bila pabrik gagal).
            val key = SettingsBackup.deriveKey(pin, salt, true, ATTEMPT_KEY_ITERATIONS).encoded
            if (key == null || key.isEmpty()) "" else key.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    // Hasil: (jumlah gagal baru, kunci sampai, terhitung?). Bila tak
    // terhitung, jumlah dan kunci tak berubah.
    fun registerFailure(failCount: Int, now: Long, prevKey: String, newKey: String): Triple<Int, Long, Boolean> {
        if (prevKey.isNotEmpty() && newKey.isNotEmpty() && prevKey == newKey) {
            return Triple(failCount.coerceAtLeast(0), 0L, false)
        }
        val (count, lock) = registerFailure(failCount, now)
        return Triple(count, lock, true)
    }
}
