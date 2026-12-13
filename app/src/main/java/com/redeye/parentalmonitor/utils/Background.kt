package com.redeye.parentalmonitor.utils

object Background {
    // Antrean kedua pool ini kini TERBATAS 64 (issue #1596,
    // menyelaraskan pola pool receivers di bawah): antrean
    // tak terbatas membuat CallerRunsPolicy tak pernah
    // terpicu dan satu tugas menggantung bisa menumpuk
    // tugas tanpa batas di memori. Pada batasnya tugas
    // kritis berjalan di benang pemanggil (tekanan balik,
    // bukan hilang) — sesuai makna CallerRuns.
    private val critical: java.util.concurrent.ExecutorService = java.util.concurrent.ThreadPoolExecutor(
        0, 1, 60L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(64),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "RedEyeCrit").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    )

    // Pool luapan receiver khusus (issue #1089): satu benang
    // tersendiri agar pekerjaan receiver berat yang meluap
    // tidak mengantre di depan tugas kritis (laporan
    // kebangkitan Liveness, dll.) di pool critical — badai
    // siaran dulu membuat jalur kritis ikut tertahan di
    // belakang handleBoot luapan. Tetap satu benang agar
    // luapan terserial seperti rancangan #1069.
    // Penolakannya BUKAN CallerRuns (issue #1708): handler
    // penolakan pool receivers berjalan sinkron di benang
    // pemanggil (benang utama broadcast), jadi CallerRuns
    // di sini menjalankan pekerjaan receiver berat DI
    // BENANG UTAMA saat saturasi ganda — ANR yang justru
    // dicegah #1069. Jalan terakhirnya benang daemon lepas
    // satu kali pakai: tugas tetap jalan (pembungkusnya
    // tetap memanggil finish() pendingResult), tak pernah
    // di benang pemanggil.
    // Plafon benang jalan-terakhir luapan (issue #1726):
    // tanpa plafon, badai siaran saat antrean macet
    // membuat satu benang daemon baru per penolakan
    // tanpa batas. Di atas plafon tugas dijalankan di
    // tempat dengan penjaga (jalan terakhir #1725) —
    // jumlah benang tetap berpagar, tugas tetap jalan.
    private val benangLuapanAktif = java.util.concurrent.atomic.AtomicInteger(0)
    private const val MAX_BENANG_LUAPAN = 16

    // Keputusan murni plafon benang luapan (issue #2369):
    // benang penguras baru hanya bila yang aktif di bawah
    // plafon — termasuk benang serah terima lama, yang
    // kini tak ada lagi.
    fun perluBenangLuapanBaru(aktif: Int, maks: Int = MAX_BENANG_LUAPAN): Boolean = aktif < maks

    // Antrean luapan + penguras berpagar (issue #2369):
    // bentuk lama (pool luapan 1 benang antrean 64 +
    // benang handoff per penolakan #1745 + jalan-terakhir
    // di tempat di atas plafon #1726) membuat plafon 16
    // hanya menghitung benang RedEyeRecvOvfX — benang
    // handoff tak terbatas jumlahnya dan masing-masing
    // menjalankan pekerjaan berat saat plafon terlampaui.
    // Kini penolakan receivers cukup menawarkan tugas ke
    // antrean ini (tak pernah menjalankan kerja berat di
    // benang broadcast) dan penguras daemon yang aktif
    // dibatasi plafon yang sama; tugas di atas plafon
    // MENUNGGU di antrean, bukan berjalan di benang baru
    // dan bukan hilang — finish() pendingResult tetap
    // terpanggil saat tugas akhirnya jalan. Penguras
    // keluar sesudah 60 detik antrean kosong.
    private val antreLuapan = java.util.concurrent.LinkedBlockingQueue<Runnable>()

    private fun serahkanLuapan(r: Runnable) {
        antreLuapan.offer(r)
        if (!perluBenangLuapanBaru(benangLuapanAktif.incrementAndGet() - 1)) {
            benangLuapanAktif.decrementAndGet()
            return
        }
        try {
            Thread({
                try {
                    while (true) {
                        val tugas = antreLuapan.poll(60L, java.util.concurrent.TimeUnit.SECONDS) ?: break
                        try { tugas.run() } catch (_: Throwable) {
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    benangLuapanAktif.decrementAndGet()
                    // Tugas yang mendarat tepat saat penguras
                    // terakhir keluar tak boleh yatim:
                    // serahkan ulang penanda kosong untuk
                    // memicu penguras pengganti bila antrean
                    // ternyata tak kosong.
                    if (antreLuapan.isNotEmpty() && benangLuapanAktif.get() == 0) {
                        val sisa = antreLuapan.poll()
                        if (sisa != null) serahkanLuapan(sisa)
                    }
                }
            }, "RedEyeRecvOvfX").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
            // Pembuatan benang gagal (kelas Error, pola
            // #1725): tugas tetap di antrean dan penguras
            // berikutnya (penyerahan selanjutnya) akan
            // mengambilnya — tak dijalankan di benang
            // pemanggil broadcast dan tak hilang.
            benangLuapanAktif.decrementAndGet()
        }
    }

    // Maks 3 benang (issue #1016, diperbaiki #1032): dulu
    // SATU benang bersama untuk semua receiver — pekerjaan
    // berat BootReceiver (I/O keystore + retry) membuat
    // receiver lain (alarm liveness, ganti paket, jam
    // berubah) mengantre di belakangnya dan
    // pendingResult.finish() mereka ikut tertunda melewati
    // jendela goAsync. PERINGATAN #1032: corePoolSize TIDAK
    // BOLEH 0 dengan antrean tak terbatas — ThreadPoolExecutor
    // hanya membuat pekerja di atas core bila antrean PENUH,
    // jadi bentuk (0, 3, LinkedBlockingQueue()) tetap efektif
    // SATU benang dan patch #1016 dulu mati. Bentuk yang benar:
    // core = maks = 3 + antrean TERBATAS. Handler receiver
    // menjaga state bersamanya dengan kunci masing-masing;
    // BootReceiver men-serial handleBoot-nya sendiri lewat
    // handleLock karena rantai dedup cap boot_meta-nya
    // cek-lalu-tulis (issue #1032).
    private val receivers: java.util.concurrent.ExecutorService = java.util.concurrent.ThreadPoolExecutor(
        3, 3, 60L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(64),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "RedEyeRecv").apply { isDaemon = true } },
        // Penolakan BUKAN CallerRuns (issue #1069): badai
        // siaran yang memenuhi 3 pekerja + antrean 64 membuat
        // CallerRuns menjalankan handleBoot/handle paket DI
        // BENANG PEMANGGIL (benang utama broadcast) — risiko
        // ANR dan jatah broadcast terlewati. Tugas luapan
        // diserahkan ke pool luapan khusus satu benang
        // (issue #1089): tetap jalan (tidak hilang),
        // terserial, tidak pernah di benang pemanggil, dan
        // tidak lagi mencuri jalur pool kritis.
        java.util.concurrent.RejectedExecutionHandler { r, _ ->
            // Serah ke antrean luapan berpagar (issue
            // #2369, menggantikan benang handoff #1745):
            // offer() tak menjalankan kerja apa pun di
            // benang broadcast ini, dan jumlah penguras
            // yang menjalankan tugas luapan dibatasi
            // plafon 16 termasuk semua jalur.
            serahkanLuapan(r)
        }
    )

    // Rahasia untuk redaksi log (issue #2251):
    // pool ini generik tanpa Context, jadi rahasia
    // diambil dari PreferencesManager yang sudah ada
    // (peekInstance — tanpa membuat baru) agar pesan
    // exception dari blok kritis ikut tertutup
    // token/chat/PIN/rahasia restore, seperti
    // CrashReporter. Sebelum PreferencesManager ada,
    // redaksi memakai fallback seperti dulu.
    // Daftar disamakan dengan CrashReporter (issue
    // #2286, pola #2252): kode pairing, owner user ID,
    // dan chat ID migrasi yang diekstrak dari teks yang
    // diredaksi — pra-adopsi ia hanya hidup di teks
    // pengecualian, bukan di prefs. Owner ID 0 (belum
    // login) sengaja dikosongkan: "0" sebagai rahasia
    // akan menutupi setiap angka 0 di laporan.
    private fun secretsUntukRedaksi(teks: String?): Array<String> {
        return try {
            val prefs = com.redeye.parentalmonitor.data.PreferencesManager.peekInstance() ?: return emptyArray()
            val ownerId = prefs.ownerUserId
            arrayOf(
                prefs.botToken,
                prefs.chatId,
                prefs.accessPin,
                prefs.peekRestoreCodeSecret(),
                prefs.peekOwnerPairCode(),
                if (ownerId != 0L) ownerId.toString() else "",
                NetworkUtils.extractMigratedChatIdForRedaction(teks) ?: ""
            )
        } catch (_: Exception) {
            emptyArray()
        }
    }

    fun runCritical(block: () -> Unit) {
        critical.execute {
            try {
                block()
            } catch (e: Throwable) {
                // Throwable, bukan hanya Exception (issue
                // #2163, pola #1725): Error yang lolos dari
                // pool kritis naik ke handler crash fatal dan
                // ikut terhitung menuju mode aman, padahal
                // Exception yang setara hanya menggagalkan
                // tugas itu sendiri.
                // Jejak diredaksi sebagai teks (issue #2285):
                // argumen throwable mentah mencetak
                // e.toString() tanpa redaksi sebagai baris
                // pertama jejak di logcat.
                // Jejak mentah diambil dulu agar chat ID
                // migrasi di dalamnya ikut masuk daftar
                // rahasia (issue #2286): jejak memuat
                // e.toString() sehingga pesan pengecualian
                // sudah tercakup di dalamnya.
                val mentah = android.util.Log.getStackTraceString(e)
                val rahasia = secretsUntukRedaksi(mentah)
                val jejak = com.redeye.parentalmonitor.utils.Redact.token(mentah, *rahasia)
                android.util.Log.e("Background", "runCritical block failed (${e.javaClass.simpleName}): ${com.redeye.parentalmonitor.utils.Redact.token(e.message, *rahasia)}\n$jejak")
            }
        }
    }

    fun runReceiver(pendingResult: android.content.BroadcastReceiver.PendingResult?, block: () -> Unit) {
        try {
            receivers.execute {
                try {
                    block()
                } catch (_: Throwable) {
                    // Throwable (issue #2163): Error dari
                    // tugas receiver tak boleh naik ke handler
                    // fatal; finish() di finally tetap jalan.
                } finally {
                    try {
                        pendingResult?.finish()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            try {
                pendingResult?.finish()
            } catch (_: Exception) {
            }
        }
    }
}
