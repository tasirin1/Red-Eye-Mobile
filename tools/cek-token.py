#!/usr/bin/env python3
"""Pemindai token bot untuk gerbang repo (issue #765).

Mengenali bentuk-bentuk token:
  1. literal utuh satu baris (pola lama),
  2. terbelah antar baris / antar literal string / oleh pemisah kode
     lain (".", "${...}", pasangan tanda kurung antar fragmen) —
     dipadatkan dulu (issue #772, pasangan kurung #1814),
  3. ter-encode base64 (kandidat panjang didekode lalu dicocokkan),
     termasuk base64 yang terbelah lalu tersambung lagi sesudah
     pemadatan (issue #772),
  4. ter-encode hex (kandidat hex panjang didekode lalu dicocokkan,
     issue #784).

Dipakai tools/verifikasi-path.py (diimpor) dan scripts/cek-cepat.sh:
    cek-token.py --teks     : baca teks dari stdin; cetak DITEMUKAN bila ada
    cek-token.py --teks-pesan: sama, varian permukaan pesan (tanpa pemadatan)
    cek-token.py --berkas   : baca daftar path NUL-separated dari stdin;
                              cetak path pertama yang mengandung token
Kode keluar selalu 0; keputusan dibaca dari keluaran stdout.
"""
import base64
import hashlib
import html
import json
import os
import re
import sys
import urllib.parse

POLA = re.compile(r"[0-9]{6,}:[A-Za-z0-9_-]{35,}")
# Aksara format tak kasatmata (issue #1800): ZWSP/ZWNJ/ZWJ,
# penggabung kata, BOM, tanda hubung lunak, kontrol bidi,
# dan operator tak kasatmata. Tak pernah bermakna di teks
# sumber/pesan, tetapi satu sisipan di tengah token
# memutus pola DAN tak terlihat pada diff.
POLA_FORMAT = re.compile(r"[\u00ad\u200b-\u200f\u202a-\u202e\u2060-\u2064\ufeff]+")
_POLA_HEX = re.compile(r"[0-9a-fA-F]+\Z")
# Penanda contoh eksplisit (issue #1530): teks di antara
# dua penanda ini adalah CONTOH token terdokumentasi dan
# disamarkan sebelum pemindaian, di kedua permukaan.
# Tanpa penanda, contoh kanonis BotFather hanya selamat
# karena ekornya 34 aksara (satu di bawah ambang) —
# kebetulan aritmetika, bukan kebijakan. Penanda tampil
# mencolok saat peninjauan, jadi bukan jalur sembunyi.
_POLA_CONTOH = re.compile(r"CONTOH-TOKEN-MULAI.*?CONTOH-TOKEN-SELESAI", re.S)


def _samarkan_contoh(teks):
    return _POLA_CONTOH.sub("[contoh-token]", teks)


def _pola_mentah_cocok(teks):
    """Kecocokan POLA mentah pada teks, dengan satu
    pengecualian terbukti (issue #1529): ekor yang MURNI
    heksadesimal sepanjang tepat 40/64 adalah bentuk hash
    SHA-1/SHA-256 — pesan sah yang mengutip 'run
    41960463603:<sha40 rapat>' tertuduh token bot.
    Peluang token bot asli berekor heksadesimal murni
    40 aksara ≈ (16/64)^40 — dapat diabaikan; token yang
    sama tetap tertangkap lewat jalur dekode hex/base64
    bila disamarkan, dan ekor hex panjang lain (35, 48,
    ...) tetap tertuduh."""
    for m in POLA.finditer(teks):
        ekor = m.group(0).split(":", 1)[1]
        if len(ekor) in (40, 64) and _POLA_HEX.match(ekor):
            continue
        # Kelanjutan #1529 (issue #1543): pada teks
        # TERPADATKAN, kata sesudah hash tersambung
        # menjadi ekor campuran ('<sha40>gagal') sehingga
        # pengecualian di atas kalah di permukaan berkas.
        # Ekor yang 40/64 aksara pertamanya hex murni dan
        # dilanjutkan kata prosa adalah hash + kata
        # berikutnya, bukan token (ekor token asli 35
        # aksara campuran entropi tinggi).
        lolos_hash_kata = False
        for n in (40, 64):
            if len(ekor) > n and _POLA_HEX.match(ekor[:n]):
                sisa = ekor[n:]
                # Kata pertama sesudah hash (issue #1568):
                # syarat lama (seluruh sisa huruf kecil)
                # terlalu sempit — 'GagalTotal', 'Gagal
                # total', 'gagal_total', 'gagal 2 kali',
                # 'gagal2x' tetap tertuduh padahal permukaan
                # pesan bersih untuk teks yang sama. Nilai
                # deret huruf PEMBUKA sisa saja (huruf apa
                # pun) sepanjang wajar sebuah kata (<=30):
                # gerbang hex 40/64 di atas sudah menying-
                # kirkan token asli secara praktis, sisanya
                # adalah prosa yang terpadatkan.
                kata = 0
                for c in sisa:
                    if c.isalpha():
                        kata += 1
                    else:
                        break
                # Plafon panjang sisa (issue #1602): sisa
                # yang panjangnya mencapai ekor token
                # minimum (35) bisa memuat ekor token ASLI
                # utuh yang menempel rapat sesudah hash —
                # kata pembukanya saja lolos sebagai
                # 'prosa' padahal digit + entropi
                # sesudahnya tak pernah dinilai. Sisa
                # di bawah 35 tak mungkin memuat ekor
                # token utuh, jadi pengecualian prosa
                # hanya berlaku di bawah plafon itu.
                if 1 <= kata <= 30 and len(sisa) < 35:
                    lolos_hash_kata = True
                    break
        if lolos_hash_kata:
            continue
        return True
    return False
POLA_BYTE = re.compile(rb"[0-9]{6,}:[A-Za-z0-9_-]{35,}")
POLA_KANDIDAT_B64 = re.compile(r"[A-Za-z0-9+/=_-]{48,}")
POLA_KANDIDAT_HEX = re.compile(r"[0-9a-fA-F]{80,}")


# Memoisasi penilai dekoder (issue #1830): ketiga
# penilai murni adalah fungsi murni dari (kandidat,
# kedalaman), tetapi kandidat yang sama dinilai
# berulang kali — berkas besar menghasilkan ribuan
# kandidat dengan >80% duplikat (kandidat yang sama
# muncul di teks mentah, varian tanpa-spasi, varian
# terpadatkan, dan varian terbuka). Cache proses
# berbatas 100rb entri meruntuhkan kerja duplikat
# itu tanpa mengubah satu pun vonis.
_cache_cocok = {}


def _cocok_b64(kandidat, kedalaman=0):
    kunci = ("b", kandidat, kedalaman)
    if kunci in _cache_cocok:
        return _cache_cocok[kunci]
    hasil = _cocok_b64_murni(kandidat, kedalaman)
    if len(_cache_cocok) < 100000:
        _cache_cocok[kunci] = hasil
    return hasil


def _cocok_hex(kandidat, kedalaman=0):
    kunci = ("h", kandidat, kedalaman)
    if kunci in _cache_cocok:
        return _cache_cocok[kunci]
    hasil = _cocok_hex_murni(kandidat, kedalaman)
    if len(_cache_cocok) < 100000:
        _cache_cocok[kunci] = hasil
    return hasil


def _cocok_b32(kandidat, kedalaman=0):
    kunci = ("3", kandidat, kedalaman)
    if kunci in _cache_cocok:
        return _cache_cocok[kunci]
    hasil = _cocok_b32_murni(kandidat, kedalaman)
    if len(_cache_cocok) < 100000:
        _cache_cocok[kunci] = hasil
    return hasil


def _cocok_b64_murni(kandidat, kedalaman=0):
    teks = kandidat.replace("-", "+").replace("_", "/")
    for awal in range(0, min(4, len(teks))):
        inti = teks[awal:].rstrip("=")
        if len(inti) < 48:
            continue
        for potong in range(0, 4):
            s = inti[:len(inti) - potong] if potong else inti
            s += "=" * (-len(s) % 4)
            try:
                hasil = base64.b64decode(s, validate=True)
            except Exception:
                continue
            if _pola_atau_terbuka(hasil):
                return True
            if kedalaman < 1:
                # Base64 dua lapis (issue #1802): hasil
                # lapis pertama yang masih berupa base64
                # dinilai ulang satu tingkat — log/konfig
                # bersarang lazim meng-encode dua kali.
                # Kedalaman dibatasi tepat dua lapis.
                # Penilaian lapis bawah kini mencakup
                # ketiga encoding (issue #1813).
                if _nilai_lapis_bawah(hasil):
                    return True
    return False


def _cocok_hex_murni(kandidat, kedalaman=0):
    s = kandidat
    if len(s) % 2 == 1:
        s = s[:-1]
    try:
        hasil = bytes.fromhex(s)
    except Exception:
        return False
    if _pola_atau_terbuka(hasil):
        return True
    if kedalaman < 1:
        return _nilai_lapis_bawah(hasil)
    return False


def _cocok_b32_murni(kandidat, kedalaman=0):
    s32 = kandidat.upper()
    s32 += "=" * ((8 - len(s32) % 8) % 8)
    try:
        hasil = base64.b32decode(s32)
    except Exception:
        return False
    if _pola_atau_terbuka(hasil):
        return True
    if kedalaman < 1:
        return _nilai_lapis_bawah(hasil)
    return False


def _nilai_lapis_bawah(hasil):
    """Penilaian satu tingkat atas hasil dekode
    (issue #1813): teks ASCII hasil dekode dipindai
    kandidat base64/hex/base32 dan dinilai dekoder
    masing-masing pada kedalaman 1 (pola saja, tanpa
    rekursi lanjutan) — total tepat dua lapis untuk
    semua pasangan encoding, menyelaraskan hex dan
    base32 dengan base64 #1802. Hasil dekode juga
    dinilai dalam bentuk TERBUKANYA (issue #1823):
    lapisan persen/entitas/escape di sisi DALAM
    dekoder (b64(persen(token)) dan kawan-kawan)
    sebelumnya lolos karena penilai lapis bawah tak
    pernah membuka varian — cermin arah #1812.
    Pembukaan bukan lapis dekode tambahan, jadi
    batas dua lapis tak berubah. Varian terbuka
    hanya dihitung bila ada penanda lapisan terbuka
    di teksnya, agar jalur panas tak melambat."""
    lapis = hasil.decode("ascii", "ignore")
    sumber = [lapis]
    if "%" in lapis or "&" in lapis or "\\" in lapis:
        sumber += _varian_terbuka(lapis)
    for teks in sumber:
        if POLA_BYTE.search(teks.encode("ascii", "ignore")):
            return True
        for m in POLA_KANDIDAT_B64.finditer(teks):
            if _cocok_b64(m.group(0), 1):
                return True
        for m in POLA_KANDIDAT_HEX.finditer(teks):
            if _cocok_hex(m.group(0), 1):
                return True
        for m in re.finditer(r"[A-Za-z2-7]{40,}={0,6}", teks):
            if _cocok_b32(m.group(0), 1):
                return True
    return False


def _pola_atau_terbuka(hasil):
    """Vonis terminal atas satu hasil dekode (issue
    #1832): pola byte langsung, atau pola pada varian
    TERBUKA teksnya. Dipakai ketiga penilai dekoder
    agar hasil dekode lapis KEDUA yang masih ter-persen/
    entitas/escape ikut tertuduh: sebelumnya hanya
    _nilai_lapis_bawah yang membuka varian, dan ia tak
    dipanggil lagi dari kedalaman 1, jadi komposisi
    dua dekoder berakhir varian terbuka (mis.
    b64(b64(persen(token)))) lolos total. Pembukaan
    bukan lapis dekode tambahan; batas dua lapis tak
    berubah. Gerbang penanda sama seperti #1823 agar
    jalur panas tak melambat."""
    if POLA_BYTE.search(hasil):
        return True
    lapis = hasil.decode("ascii", "ignore")
    if "%" in lapis or "&" in lapis or "\\" in lapis:
        for teks in _varian_terbuka(lapis):
            if POLA_BYTE.search(
                    teks.encode("ascii", "ignore")):
                return True
    return False

def _lewati_interpolasi_rapat(isi, i):
    """Indeks sesudah '}' penutup interpolasi ${...} yang
    mulai di i (posisi '$'). Meniru pemindai saudara di
    verifikasi-path (issue #1289 + rekursi #1906): literal
    string/char bersarang dilompati utuh dan interpolasi
    di dalam string bersarang dilewati secara rekursif,
    jadi '}' isi string tak menutup interpolasi lebih
    awal dan petik string terdalam tak menutup string
    tengah."""
    n = len(isi)
    j = i + 2
    kedalaman = 1
    while j < n and kedalaman > 0:
        c = isi[j]
        tiga = isi[j:j + 3]
        if tiga == chr(34) * 3:
            akhir = isi.find(tiga, j + 3)
            j = n if akhir < 0 else akhir + 3
            continue
        if c == chr(34) or c == chr(39):
            kutip = c
            j += 1
            while j < n:
                if isi[j] == chr(92):
                    j += 2
                    continue
                if kutip == chr(34) and isi[j] == "$" \
                        and isi[j + 1:j + 2] == "{":
                    j = _lewati_interpolasi_rapat(isi, j)
                    continue
                if isi[j] == kutip:
                    j += 1
                    break
                if kutip == chr(34) and isi[j] == chr(10):
                    break
                j += 1
            continue
        if isi[j:j + 2] == "//":
            while j < n and isi[j] != chr(10):
                j += 1
            continue
        if isi[j:j + 2] == "/*":
            dalam = 1
            j += 2
            while j < n and dalam > 0:
                if isi[j:j + 2] == "/*":
                    dalam += 1
                    j += 2
                elif isi[j:j + 2] == "*/":
                    dalam -= 1
                    j += 2
                else:
                    j += 1
            continue
        if c == "{":
            kedalaman += 1
        elif c == "}":
            kedalaman -= 1
            if kedalaman == 0:
                return j + 1
        j += 1
    return j


# Pola lompatan potong mesin leksikal (issue #2353):
# _pindai_komentar/_peta_kurung/_buang_interpolasi dulu
# berjalan aksara demi aksara atas seluruh teks — blob
# kandidat megabita (CHANGELOG.md) dipindai belasan detik
# per commit dan job verifikasi run tag maraton membengkak
# 36 menit. Kini tiap keadaan melompat langsung ke aksara
# khusus berikutnya; potong di antaranya disalin/diganti
# persis seperti lintasan per aksara, jadi keluaran dan
# keadaan akhir identik (dibuktikan uji diferensial atas
# seluruh berkas repo + suite tools/tests).
_KHUSUS_KODE = re.compile(r'/\*|//|"""|"|' + "'")
_KHUSUS_TEMPLAT = re.compile(r'/\*|//|"""|"|' + "'|[{}]")
_KHUSUS_KODE_KURUNG = re.compile(r'/\*|//|"""|"|' + "'|[()]")
_KHUSUS_TEMPLAT_KURUNG = re.compile(r'/\*|//|"""|"|' + "'|[{}()]")
_KHUSUS_BARIS = re.compile(r"[\r\n]")
_KHUSUS_BLOK = re.compile(r"/\*|\*/")
_KHUSUS_STRING = re.compile(r'\\|\$\{|"|\n')
_KHUSUS_STRING_MENTAH = re.compile(r'\$\{|"""')
_KHUSUS_HURUF = re.compile(r"\\|'|\n")
_BUKAN_BARU = re.compile(r"[^\n]")


def _buang_interpolasi(teks):
    """Buang sisipan templat dari teks yang dipadatkan
    (issue #1909): ${...} dibuang utuh dengan kurung
    seimbang sadar string — bentuk bersarang seperti
    ${ run { "" } } sebelumnya hanya terbuang sampai }
    pertama sehingga paruh token tak tersambung — dan
    templat nama sederhana $ident ikut dibuang (nama
    adalah runtunan pengenal persis seperti parse
    Kotlin; belahan yang terbukti merakit memakai
    pemisah bukan-pengenal sesudah nama)."""
    out = []
    i, n = 0, len(teks)
    while i < n:
        # Lompatan potong (issue #2353): hanya '$' yang
        # khusus; rentang sebelum '$' berikutnya disalin
        # utuh persis seperti lintasan per aksara.
        j = teks.find("$", i)
        if j < 0:
            out.append(teks[i:])
            break
        if j > i:
            out.append(teks[i:j])
            i = j
        if teks[i + 1:i + 2] == "{":
            i = _lewati_interpolasi_rapat(teks, i)
            continue
        if teks[i + 1:i + 2].isalpha() or teks[i + 1:i + 2] == "_":
            j = i + 1
            while j < n and (teks[j].isalnum() or teks[j] == "_"):
                j += 1
            i = j
            continue
        out.append(teks[i])
        i += 1
    return "".join(out)


def _padatkan(teks):
    # Sisipan interpolasi "${...}" dibuang utuh lebih dulu (menyamai
    # semantik gabung string saat jalan), lalu pemisah belah yang lazim
    # (spasi, kutip, +) dirapatkan seperti sebelumnya, dan terakhir titik
    # yang diapit dua karakter alfabet token dibuang — token terbelah
    # "." tersambung lagi (issue #772). Titik yang lebih luas TIDAK
    # dibuang: merapatkan semua tanda baca kode terbukti menyambung
    # kata-kata kode biasa (fixture uji "A".repeat(35) dsb.) menjadi
    # ekor pola palsu.
    # Komentar ditanggalkan lebih dulu secara leksikal
    # (issue #1908): di Kotlin komentar adalah spasi,
    # jadi belahan yang dipisah komentar — "paruh1" +
    # // baris baru "paruh2", + /**/, /* */ + — sungguh
    # merakit token utuh saat jalan, sementara isi
    # komentar sendiri bukan kode dan tak boleh ikut
    # tersambung (contoh format angka di komentar prosa
    # adalah positif palsu bila isi komentar diperlakukan
    # kode). Pemindai yang sama seperti kanal byteArrayOf
    # (sadar string: // di dalam string URL utuh).
    teks = _tanggal_komentar_blok(teks, copot_baris=True)
    return _rapatkan(teks)


def _rapatkan(teks):
    """Tahap pemadatan sesudah penanggalan komentar:
    buang aksara format, interpolasi, dan pemisah belah
    yang lazim. Dipisah dari _padatkan agar penilaian per
    potong dapat memadatkan HANYA wilayah segar potong
    berjalan dari teks yang sudah ditanggalkan dengan
    keadaan awal yang benar (issue #1919/#1920)."""
    # Aksara format dibuang lebih dulu (issue #1800),
    # sebelum pemisah lain dirapatkan.
    rapat = POLA_FORMAT.sub("", teks)
    rapat = _buang_interpolasi(rapat)
    rapat = re.sub(r"[\s\"'\\+]+", "", rapat)
    rapat = re.sub(r"(?<=[A-Za-z0-9_-])\.(?=[A-Za-z0-9_-])", "", rapat)
    # Koma yang diapit karakter token juga pemisah belah (issue #802):
    # base64/hex yang dipecah elemen arrayOf("...", "...") tersambung
    # lagi. Sempit seperti titik di atas — koma berkawan spasi/kurung
    # (pemisah argumen biasa) tidak ikut terhapus karena sesudah
    # langkah sebelumnya spasi sudah hilang; yang tersisa berkoma
    # rapat memang bentuk pecahan literal.
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-]),(?=[A-Za-z0-9+/=_-])", "", rapat)
    # Koma/titik yang menempel TEPAT di titik-dua (issue #1642):
    # titik-dua adalah satu-satunya karakter yang wajib utuh
    # agar pola token cocok, tetapi ia tidak termasuk kelas
    # karakter kedua aturan di atas — jadi belahan
    # listOf("123456789:", "AAE…") atau ("123456789", ":AAE…")
    # tak pernah tersambung lagi dan lolos di semua permukaan.
    # Dua aturan sempit ini hanya melepas pemisah yang salah
    # satu sisinya persis titik-dua token.
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-]),(?=:)", "", rapat)
    rapat = re.sub(r"(?<=:),(?=[A-Za-z0-9+/=_-])", "", rapat)
    rapat = re.sub(r"(?<=[A-Za-z0-9_-])\.(?=:)", "", rapat)
    rapat = re.sub(r"(?<=:)\.(?=[A-Za-z0-9_-])", "", rapat)
    # Titik koma yang diapit karakter token juga pemisah
    # belah (issue #1754): pemisah pernyataan baku
    # Kotlin/Java — sempit seperti koma di atas, plus
    # varian menempel titik dua seperti #1642.
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-]);(?=[A-Za-z0-9+/=_-])", "", rapat)
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-]);(?=:)", "", rapat)
    rapat = re.sub(r"(?<=:);(?=[A-Za-z0-9+/=_-])", "", rapat)
    # (Penanda komentar sebagai pemisah ditangani di
    # kepala fungsi lewat penanggalan leksikal — lihat
    # issue #1908 di sana. Runtunan / dan * mentah TIDAK
    # dibuang di sini: contoh format "123/456" di dalam
    # komentar prosa NotificationPrivacy.kt terbukti
    # tersambung dengan baris komentar berikutnya menjadi
    # pola palsu begitu / diperlakukan pemisah biasa.)
    # Pasangan kurung di antara fragmen (issue #1814):
    # bentuk ("paruh1") + ("paruh2") menyisakan runtunan
    # )( di sambungan sesudah pemisah lain dibuang.
    # HANYA pasangan tutup-buka yang dibuang — kurung
    # tunggal di antara aksara token TIDAK: contoh format
    # angka di CHANGELOG ("456.123:456) yang sebelumnya
    # tampil polos...") membuktikan kurung tunggal yang
    # dibuang menyambung contoh angka + prosa menjadi
    # ekor pola palsu (positif palsu nyata di repo ini).
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-])\)+\(+(?=[A-Za-z0-9+/=_-])", "", rapat)
    rapat = re.sub(r"(?<=[A-Za-z0-9+/=_-])\)+\(+(?=:)", "", rapat)
    rapat = re.sub(r"(?<=:)\)+\(+(?=[A-Za-z0-9+/=_-])", "", rapat)
    # Byte kontrol non-spasi (issue #1754): tak pernah
    # bermakna di teks sumber; di permukaan terpadatkan
    # ia hanya bisa menjadi pemisah belah.
    rapat = re.sub(r"[\x00-\x08\x0e-\x1f\x7f]+", "", rapat)
    return rapat


def _varian_terbuka(teks):
    """Varian teks sesudah pengkodean lazim dibuka,
    sampai DUA lintasan (issue #1810): teks yang
    ter-encode dua kali (persen ganda %253A, entitas
    bertingkat &#38;#58;) baru terbuka di lintasan
    kedua. Hanya varian yang BERBEDA dari teks asal
    yang dikembalikan; penilaian atas varian tetap
    menuntut pola token persis, jadi teks jinak yang
    kebetulan memuat kode tak ikut tertuduh."""
    lapis1 = _varian_terbuka_satu(teks)
    hasil = list(lapis1)
    for varian in lapis1:
        for varian2 in _varian_terbuka_satu(varian):
            if varian2 != teks and varian2 not in hasil:
                hasil.append(varian2)
    return hasil


def _varian_terbuka_satu(teks):
    """Satu lintasan pembuka encode persen/entitas/
    escape atas teks."""
    hasil = []
    # Escape string (issue #1801, memperluas #1765):
    # urutan \uXXXX dan \xNN di string Kotlin/Java/
    # JSON/Python dibuka ke aksara aslinya. Escape
    # \UXXXXXXXX Python ditambahkan di issue #1811;
    # escape dua lapis terbuka oleh dua lintasan
    # _varian_terbuka (#1810).
    if "\\u" in teks or "\\x" in teks or "\\U" in teks:
        dibuka = re.sub(r"\\U([0-9A-Fa-f]{8})",
                        lambda m: chr(int(m.group(1), 16)), teks)
        dibuka = re.sub(r"\\u([0-9A-Fa-f]{4})",
                        lambda m: chr(int(m.group(1), 16)), dibuka)
        dibuka = re.sub(r"\\x([0-9A-Fa-f]{2})",
                        lambda m: chr(int(m.group(1), 16)), dibuka)
        if dibuka != teks:
            hasil.append(dibuka)
    # Encode persen URL + entitas HTML (issue #1799):
    # titik-dua token tertulis %3A atau &#58; saat token
    # tertempel di dalam URL/log/berkas HTML.
    if "%" in teks:
        try:
            dibuka = urllib.parse.unquote(teks)
        except Exception:
            dibuka = teks
        if dibuka != teks:
            hasil.append(dibuka)
    if "&" in teks:
        dibuka = html.unescape(teks)
        if dibuka != teks:
            hasil.append(dibuka)
    return hasil


def _utf16_tanpa_bom(data):
    # Tebak UTF-16 tanpa BOM (issue #817): teks yang didominasi ASCII
    # tersimpan UTF-16LE punya NUL di semua posisi ganjil; UTF-16BE
    # sebaliknya. Ambang 90% dua arah agar berkas biner biasa tidak
    # ikut terdekode sebagai UTF-16.
    contoh = data[:512]
    if len(contoh) < 8:
        return None
    genap = contoh[0::2]
    ganjil = contoh[1::2]

    def dominan_nul(bs):
        return bs.count(0) >= max(1, int(len(bs) * 0.9))

    def dominan_ascii(bs):
        cocok = sum(1 for b in bs if b in (9, 10, 13) or 32 <= b < 127)
        return cocok >= int(len(bs) * 0.9)

    if dominan_nul(ganjil) and dominan_ascii(genap):
        return "utf-16-le"
    if dominan_nul(genap) and dominan_ascii(ganjil):
        return "utf-16-be"
    # Skor dekode untuk teks non-Latin (issue #836): UTF-16 Kiril/
    # CJK tak didominasi NUL maupun ASCII (byte tingginya 0x04,
    # 0x4E, ...), jadi dua syarat 90% di atas gugur begitu >10% isi
    # non-ASCII. Nilai hasil dekodenya langsung: teks sungguhan
    # terdekode hampir seluruhnya menjadi karakter tercetak.
    # Hanya dinilai bila contoh tak terbaca sebagai teks UTF-8
    # bersih (3 byte ekor dibuang agar potongan di tengah urutan
    # multi-byte tak mengotori penilaian), supaya berkas UTF-8
    # non-Latin tak salah terdekode. Sisa yang diakui: UTF-16 CJK
    # murni yang seluruh bytenya kebetulan ASCII tercetak.
    # Coba utuh lalu mundur 1-3 byte: potongan 512 byte bisa
    # membelah urutan multi-byte UTF-8 di ekornya. Prefiks parsial
    # TIDAK diterima — byte UTF-16 CJK terbaca sebagai UTF-8 sah
    # pada prefiks panjang, jadi kebersihan harus atas contoh utuh
    # (sesudah mundur ekor itu).
    teks8 = None
    for mundur in (0, 1, 2, 3):
        try:
            teks8 = contoh[: len(contoh) - mundur].decode("utf-8")
            break
        except Exception:
            teks8 = None
    utf8_bersih = teks8 is not None and all(
        c in "\t\n\r" or ord(c) >= 32 for c in teks8)
    if not utf8_bersih:
        # Penjaga teks-mentah (issue #1551): berkas yang
        # sesungguhnya teks biasa (UTF-8) kecuali satu-dua
        # byte kontrol/rusak gugur uji kebersihan di atas,
        # lalu dekode UTF-16 yang salah atas berkas PENDEK
        # menghasilkan CJK tercetak-koheren yang menang
        # skor -> isi jadi sampah dan pola token hancur
        # sebelum pemindaian (fail-open). Bila bacaan
        # mentah UTF-8 (errors=replace) sudah >=95%
        # tercetak dengan sedikit aksara pengganti, teks
        # itu memang teks biasa: jangan tebak UTF-16.
        # UTF-16 asli tanpa BOM terbaca mentah penuh NUL /
        # aksara pengganti sehingga tak kena penjaga ini.
        # Sisa yang diakui: berkas UTF-16 aksara yang
        # seluruh byte-nya kebetulan ASCII tercetak murni
        # (kelas sisa #836).
        mentah = contoh.decode("utf-8", errors="replace")
        if mentah:
            tercetak_m = sum(1 for c in mentah if c == " " or c.isprintable() or c in "\t\n\r")
            if tercetak_m >= int(len(mentah) * 0.95) and mentah.count("\ufffd") <= max(1, int(len(mentah) * 0.02)):
                return None
        genap512 = contoh[:510] if len(contoh) >= 510 else contoh[: len(contoh) // 2 * 2]
        # Nilai KEDUA endian lalu pilih yang terbaik (issue #860):
        # urutan coba lama (LE dulu) salah menebak UTF-16BE aksara
        # Thai/Lao/Khmer — dekode byte-tertukarnya tetap >= 95%
        # tercetak. Dekode yang benar unggul di rasio tercetak dan
        # koherensi aksara (karakter non-ASCII terkumpul di SATU
        # blok aksara; hasil tertukar menyebar antar blok).
        blok_aksara = ((0x00C0, 0x024F), (0x0370, 0x03FF), (0x0400, 0x04FF),
                       (0x0590, 0x05FF), (0x0600, 0x06FF), (0x0900, 0x097F),
                       (0x0E00, 0x0E7F), (0x0E80, 0x0EFF), (0x1780, 0x17FF),
                       (0x1100, 0x11FF), (0x3040, 0x309F), (0x30A0, 0x30FF),
                       (0x4E00, 0x9FFF), (0xAC00, 0xD7AF), (0xFF00, 0xFF60))

        def koherensi(teks):
            hitung = {}
            total = 0
            for c in teks:
                cp = ord(c)
                if cp <= 0x7F:
                    continue
                total += 1
                kunci = -1
                for i, (a, b) in enumerate(blok_aksara):
                    if a <= cp <= b:
                        kunci = i
                        break
                hitung[kunci] = hitung.get(kunci, 0) + 1
            if total == 0:
                return 0.0
            return max(hitung.values()) / total

        terbaik = None
        for enc in ("utf-16-le", "utf-16-be"):
            teks = genap512.decode(enc, errors="replace").rstrip("\ufffd")
            if len(teks) < 8 or "\ufffd" in teks:
                continue
            tercetak = sum(1 for c in teks if c == " " or c.isprintable() or c in "\t\n\r")
            if tercetak < int(len(teks) * 0.95):
                continue
            skor = (tercetak / len(teks), koherensi(teks))
            if terbaik is None or skor > terbaik[0]:
                terbaik = (skor, enc)
        if terbaik is not None:
            return terbaik[1]
    return None


def nama_anggota_arsip(data):
    """Nama anggota arsip TAR (issue #1827): nama anggota
    zip terbaca polos di direktori pusatnya sehingga
    pindaian byte mentah sudah menangkapnya, tetapi
    tar terkompresi (gz/bz2/xz) menyembunyikan nama
    anggotanya dari semua permukaan. Nama dibaca via
    tarfile pustaka standar (hanya header, tanpa
    ekstrak). Arsip 7z belum tercakup: pustaka standar
    tak punya pembacanya. Cerminan persis fungsi ini
    ada di verifikasi-path.py (_nama_anggota_arsip)."""
    if not data or len(data) > 64 * 1024 * 1024:
        return ""
    awal = data[:6]
    terkompresi = (awal.startswith(b"\x1f\x8b")
                   or awal.startswith(b"BZh")
                   or awal.startswith(b"\xfd7zXZ\x00"))
    polos = len(data) > 262 and data[257:262] == b"ustar"
    if not (terkompresi or polos):
        return ""
    try:
        import io
        import tarfile
        nama = []
        with tarfile.open(fileobj=io.BytesIO(data),
                          mode="r:*") as tf:
            for anggota in tf.getmembers():
                nama.append(anggota.name)
                if len(nama) >= 10000:
                    break
        return "\n".join(nama)
    except Exception:
        return ""


def dekode_berkas(data):
    # Berkas UTF-16 (lazim dari editor Windows / ekspor log) membawa
    # BOM; dekode sesuai BOM agar byte NUL antar karakter tidak
    # memutus pola (issue #785). Tanpa BOM: tebak UTF-16 dari pola
    # NUL (issue #817), sisanya UTF-8 seperti sebelumnya.
    if data.startswith(b"\xff\xfe") or data.startswith(b"\xfe\xff"):
        teks = data.decode("utf-16", errors="replace")
    elif data.startswith(b"\xef\xbb\xbf"):
        teks = data.decode("utf-8-sig", errors="replace")
    else:
        enc = _utf16_tanpa_bom(data)
        if enc:
            teks = data.decode(enc, errors="replace")
            # Vonis gabungan (issue #1912): tebak endian yang SALAH
            # atas byte terstruktur (biner campuran) bisa menang skor
            # dan menghancurkan token ASCII polos sebelum dipindai.
            # Bacaan UTF-8/replace ikut dinilai sebagai teks tambahan
            # — tertuduh bila salah satu bacaan menuduh.
            teks += "\n" + data.decode("utf-8", errors="replace")
        else:
            teks = data.decode("utf-8", errors="replace")
    # Nama anggota arsip ikut dinilai (issue #1827).
    nama_arsip = nama_anggota_arsip(data)
    if nama_arsip:
        teks += "\n" + nama_arsip
    return teks


def mengandung_token_pesan(teks):
    """Varian permukaan PESAN commit (issue #1425): TANPA
    pemadatan. Pemadatan menyambung prosa biasa yang memuat
    deret angka + titik dua (id run CI, kutipan galat) menjadi
    ekor pola token palsu — kejadian nyata: pesan perbaikan
    yang mengutip galat kompiler terblokir sebagai 'token
    asli'. Pesan tetap tertangkap untuk token tertempel
    utuh dan bentuk ter-encode (base64/hex); penyelundupan
    terbelah di pesan tak punya preseden dan pesan mudah
    ditulis ulang, jadi permukaan ini diselaraskan lebih
    sempit daripada isi berkas. Kanal base32 ditambahkan
    di issue #1785: #1765 dulu hanya memasangnya di
    permukaan berkas, jadi token ter-base32 di pesan
    lolos dari kedua kanal pesan."""
    if not teks:
        return False
    teks = _samarkan_contoh(teks)
    # Aksara format tak kasatmata dibuang (issue #1800):
    # ini BUKAN pemadatan #1425 — aksara ini tak pernah
    # bermakna di pesan dan hanya bisa menjadi sisipan
    # pemutus pola yang tak terlihat peninjau.
    teks = POLA_FORMAT.sub("", teks)
    if _pola_mentah_cocok(teks):
        return True
    tanpa_spasi = re.sub(r"\s+", "", teks)
    # Varian tanpa spasi juga dinilai pola mentah
    # (issue #1764): satu spasi sesudah titik dua
    # atau di tengah ekor sebelumnya memutus token
    # dari permukaan ini, padahal teks yang sama di
    # permukaan berkas tertangkap lewat pemadatan.
    # Ini BUKAN pemadatan #1425 — hanya spasi yang
    # dibuang; prosa yang rapat oleh tanda baca
    # tetap tidak tersambung.
    if _pola_mentah_cocok(tanpa_spasi):
        return True
    # Bentuk ter-encode web (issue #1799) dan escape
    # string (\xNN #1801): dekode BUKAN pemadatan
    # #1425 — hanya aksara yang memang ter-encode
    # yang dibuka, prosa tetap tak tersambung.
    # Varian terbuka dihitung SEKALI (issue #1853):
    # komposisi silang di bawah dulu memanggilnya lagi
    # untuk teks yang sama.
    varian_semua = _varian_terbuka(teks)
    for varian in varian_semua:
        if _pola_mentah_cocok(varian) or \
                _pola_mentah_cocok(re.sub(r"\s+", "", varian)):
            return True
    # Komposisi silang (issue #1812): varian terbuka
    # juga diteruskan ke dekoder di bawah — token yang
    # di-base64 lalu hasil base64-nya di-persen/escape/
    # entitas-kan lolos bila varian hanya dinilai pola
    # mentah. Sumber dekoder kini teks + tanpa spasi +
    # semua varian terbuka.
    sumber_semua = [teks, tanpa_spasi] + varian_semua
    for sumber in sumber_semua:
        for m in POLA_KANDIDAT_B64.finditer(sumber):
            if _cocok_b64(m.group(0)):
                return True
    for sumber in sumber_semua:
        for m in POLA_KANDIDAT_HEX.finditer(sumber):
            if _cocok_hex(m.group(0)):
                return True
    # Bentuk base32 (issue #1785): kanal yang sama
    # dengan permukaan berkas (#1765 + huruf kecil
    # #1784) — hasil dekode tetap harus cocok pola
    # byte token persis.
    for sumber in sumber_semua:
        for m in re.finditer(r"[A-Za-z2-7]{40,}={0,6}", sumber):
            if _cocok_b32(m.group(0)):
                return True
    return False


def mengandung_fragmen_pesan(teks):
    """Fragmen token di pesan commit (issue #1719:
    paritas dengan penilai fragmen verifikasi-path).

    Permukaan pesan TANPA pemadatan (#1425) membuat
    token yang dipecah beberapa aksara per baris lolos
    dari mengandung_token_pesan — dan langkah pesan
    cek-cepat hanya memakai penilai itu, jadi pola
    yang ditangkap vonis rentang CI lolos diam-diam
    di lokal. Blok baris murni alfabet token tak
    mirip prosa: sambung bloknya lalu nilai dengan
    mengandung_token yang sama.
    """
    if not teks:
        return False

    # Aturan gabungan (issue #1736): SATU sapuan blok
    # baris murni alfabet token (tiap baris <=64
    # aksara); blok >=2 baris yang sambungannya >=42
    # aksara (panjang token minimum) dinilai
    # tersambung. Menggantikan dua pita lama — kecil
    # >=6 baris <=8 aksara (#1698) dan sedang >=3
    # baris 9..40 aksara (#1716) — yang menyisakan
    # pita buta bersama: belahan 2 baris, campuran
    # ukuran 8/9, dan campuran sedang+kecil; semuanya
    # kini membentuk satu blok yang sama. Prosa tak
    # membentuk blok seperti ini: baris prosa memuat
    # spasi atau tanda baca di luar alfabet token
    # sehingga bloknya putus, dan sambungan yang
    # dinilai tetap harus lolos mengandung_token.
    def nilai(blok):
        if len(blok) < 2 or sum(len(b) for b in blok) < 42:
            return False
        if mengandung_token("".join(blok)):
            return True
        # Baris pemisah murni (issue #1750): baris yang
        # isinya hanya '=', '/', atau ':' ikut tergabung
        # ke blok (aksaranya anggota alfabet blok) tetapi
        # tidak dibuang _padatkan dan bukan alfabet ekor
        # token, jadi gabungan polosnya tak pernah cocok
        # — blok dinilai ulang tanpa baris-baris itu.
        # Baris ':' yang ASLI milik token (belahan tepat
        # di titik dua awalan) tetap tertangkap gabungan
        # polos di atas, jadi membuangnya di varian ini
        # tidak membuka lubang.
        inti = [b for b in blok if not re.fullmatch(r"[=\/:]+", b)]
        if inti == blok:
            return False
        gabung = "".join(inti)
        return len(gabung) >= 42 and mengandung_token(gabung)

    # Satu baris penyela (issue #1749): dua blok
    # yang terpisah TEPAT satu baris non-anggota
    # (kosong, atau >64 aksara) juga dinilai
    # tersambung. Sebelumnya penyela mengosongkan
    # blok berjalan, jadi dua paruh token yang
    # masing-masing menjadi blok satu baris tak
    # pernah bertemu — padahal bentuk belahan per
    # baris persis kelas yang dijaga penilai ini.
    blok = []
    blok_lalu = []
    celah = 0

    def tutup(blok_ini):
        if nilai(blok_ini):
            return True
        return (celah == 1 and bool(blok_lalu)
                and nilai(blok_lalu + blok_ini))

    for baris in teks.splitlines():
        b = baris.strip()
        if b and len(b) <= 64 and re.fullmatch(r"[A-Za-z0-9_+\/=.\:-]+", b):
            blok.append(b)
        elif blok:
            if tutup(blok):
                return True
            blok_lalu = blok
            blok = []
            celah = 1
        else:
            celah += 1
    return bool(blok) and tutup(blok)
def _tanggal_komentar_blok(teks, copot_baris=False):
    """Tanggalkan komentar blok Kotlin (issue #1879), sadar leksikal (issue #1884).

    Dengan copot_baris=True komentar baris ikut dicopot
    oleh pemindai yang sama (issue #1895): regex //...
    terpisah buta string — // di dalam string URL
    menelan kode asli sebasisnya, termasuk literal
    byteArrayOf bercelah yang sedang diburu lintasan
    kedua _rakit_bytearray.

    Komentar blok Kotlin boleh BERSARANG, jadi regex
    non-greedy berhenti di */ pertama dan menyisakan ekor
    komentar di tengah kode. Pemindai ini satu lintasan
    dengan tumpukan keadaan: komentar blok (bersarang)
    diganti spasi dengan baris baru dipertahankan, sedangkan
    komentar baris, string (biasa, mentah, dan templat
    ${...}), serta literal huruf disalin apa adanya — urutan
    /* di dalamnya BUKAN pembuka komentar, dan membukanya
    sebagai blok hantu menelan kode asli sampai */ berikutnya.
    """
    return _pindai_komentar(teks, copot_baris)[0]


def _pindai_komentar(teks, copot_baris=False, tumpukan=None):
    """Mesin penanggal komentar berkembalian keadaan akhir.

    _tanggal_komentar_blok membungkus fungsi ini; keadaan
    akhir (tumpukan) dipakai penilaian per potong untuk
    memulihkan keadaan leksikal di jahitan potong (issue
    #1917)."""
    hasil = []
    i = 0
    n = len(teks)
    # Keadaan: "kode", "baris", "huruf", ("blok", dalam),
    # ("string", mentah), ("templat", dalam kurung).
    if tumpukan is None:
        tumpukan = ["kode"]
    else:
        tumpukan = list(tumpukan)
    while i < n:
        keadaan = tumpukan[-1]
        c = teks[i]
        dua = teks[i:i + 2]
        if keadaan == "kode" or (isinstance(keadaan, tuple)
                                 and keadaan[0] == "templat"):
            pola_khusus = _KHUSUS_TEMPLAT if keadaan != "kode" \
                else _KHUSUS_KODE
            cocok = pola_khusus.search(teks, i)
            if cocok is None:
                hasil.append(teks[i:])
                break
            if cocok.start() > i:
                hasil.append(teks[i:cocok.start()])
                i = cocok.start()
                continue
            if dua == "/*":
                tumpukan.append(("blok", 1))
                hasil.append(" ")
                i += 2
            elif dua == "//":
                tumpukan.append("baris")
                hasil.append(" " if copot_baris else dua)
                i += 2
            elif teks[i:i + 3] == '"""':
                tumpukan.append(("string", True))
                hasil.append('"""')
                i += 3
            elif c == '"':
                tumpukan.append(("string", False))
                hasil.append(c)
                i += 1
            elif c == "'":
                tumpukan.append("huruf")
                hasil.append(c)
                i += 1
            elif keadaan != "kode" and c == "{":
                tumpukan[-1] = ("templat", keadaan[1] + 1)
                hasil.append(c)
                i += 1
            elif keadaan != "kode" and c == "}":
                if keadaan[1] == 0:
                    tumpukan.pop()
                else:
                    tumpukan[-1] = ("templat", keadaan[1] - 1)
                hasil.append(c)
                i += 1
            else:
                hasil.append(c)
                i += 1
        elif keadaan == "baris":
            cocok = _KHUSUS_BARIS.search(teks, i)
            if cocok is None:
                hasil.append(" " * (n - i) if copot_baris else teks[i:])
                break
            if cocok.start() > i:
                hasil.append(" " * (cocok.start() - i)
                             if copot_baris else teks[i:cocok.start()])
                i = cocok.start()
                continue
            hasil.append(c if c in "\r\n" or not copot_baris else " ")
            i += 1
            if c in "\r\n":
                tumpukan.pop()
        elif isinstance(keadaan, tuple) and keadaan[0] == "blok":
            cocok = _KHUSUS_BLOK.search(teks, i)
            if cocok is None:
                hasil.append(_BUKAN_BARU.sub(" ", teks[i:]))
                break
            if cocok.start() > i:
                hasil.append(_BUKAN_BARU.sub(" ", teks[i:cocok.start()]))
                i = cocok.start()
                continue
            if dua == "/*":
                tumpukan[-1] = ("blok", keadaan[1] + 1)
                hasil.append(" ")
                i += 2
            elif dua == "*/":
                if keadaan[1] == 1:
                    tumpukan.pop()
                else:
                    tumpukan[-1] = ("blok", keadaan[1] - 1)
                hasil.append(" ")
                i += 2
            else:
                hasil.append("\n" if c == "\n" else " ")
                i += 1
        elif isinstance(keadaan, tuple) and keadaan[0] == "string":
            pola_khusus = _KHUSUS_STRING_MENTAH if keadaan[1] \
                else _KHUSUS_STRING
            cocok = pola_khusus.search(teks, i)
            if cocok is None:
                hasil.append(teks[i:])
                break
            if cocok.start() > i:
                hasil.append(teks[i:cocok.start()])
                i = cocok.start()
                continue
            if c == "\\" and not keadaan[1]:
                hasil.append(teks[i:i + 2])
                i += 2
            elif dua == "${":
                tumpukan.append(("templat", 0))
                hasil.append(dua)
                i += 2
            elif keadaan[1] and teks[i:i + 3] == '"""':
                tumpukan.pop()
                hasil.append('"""')
                i += 3
            elif not keadaan[1] and c == '"':
                tumpukan.pop()
                hasil.append(c)
                i += 1
            elif not keadaan[1] and c == "\n":
                # String tak tertutup (teks bukan Kotlin sah):
                # tutup paksa agar keadaan tidak bocor.
                tumpukan.pop()
                hasil.append(c)
                i += 1
            else:
                hasil.append(c)
                i += 1
        elif keadaan == "huruf":
            cocok = _KHUSUS_HURUF.search(teks, i)
            if cocok is None:
                hasil.append(teks[i:])
                break
            if cocok.start() > i:
                hasil.append(teks[i:cocok.start()])
                i = cocok.start()
                continue
            if c == "\\":
                hasil.append(teks[i:i + 2])
                i += 2
            elif c == "'":
                tumpukan.pop()
                hasil.append(c)
                i += 1
            elif c == "\n":
                tumpukan.pop()
                hasil.append(c)
                i += 1
            else:
                hasil.append(c)
                i += 1
    return "".join(hasil), tumpukan


def _peta_kurung(teks):
    """Peta indeks kurung buka -> indeks kurung tutup pasangannya.

    Satu lintasan sadar leksikal (tumpukan keadaan yang sama
    dengan _tanggal_komentar_blok): kurung di dalam komentar,
    string, dan literal huruf tidak dihitung; ekspresi
    templat ${...} dihitung sebagai kode. Kurung tak
    berpasangan tidak masuk peta. Menggantikan pemindaian
    kedalaman ulang per literal yang kuadratik bila banyak
    literal tak tertutup (issue #1887): tiap kecocokan
    byteArrayOf yang tak seimbang dulu memindai ulang sampai
    akhir teks — dan pemindaian lama yang mulai sesudah nama
    literal tak pernah melihat string di depannya, sedangkan
    peta memindai seluruh teks, jadi kesadaran leksikalnya
    wajib penuh.
    """
    peta = {}
    tumpukan_kurung = []
    keadaan = ["kode"]
    i = 0
    n = len(teks)
    while i < n:
        mode = keadaan[-1]
        c = teks[i]
        dua = teks[i:i + 2]
        if mode == "kode" or (isinstance(mode, tuple)
                              and mode[0] == "templat"):
            pola_khusus = _KHUSUS_TEMPLAT_KURUNG if mode != "kode" \
                else _KHUSUS_KODE_KURUNG
            cocok = pola_khusus.search(teks, i)
            if cocok is None:
                break
            if cocok.start() > i:
                i = cocok.start()
                continue
            if dua == "/*":
                keadaan.append(("blok", 1))
                i += 2
            elif dua == "//":
                keadaan.append("baris")
                i += 2
            elif teks[i:i + 3] == '"""':
                keadaan.append(("string", True))
                i += 3
            elif c == '"':
                keadaan.append(("string", False))
                i += 1
            elif c == "'":
                keadaan.append("huruf")
                i += 1
            elif mode != "kode" and c == "{":
                keadaan[-1] = ("templat", mode[1] + 1)
                i += 1
            elif mode != "kode" and c == "}":
                if mode[1] == 0:
                    keadaan.pop()
                else:
                    keadaan[-1] = ("templat", mode[1] - 1)
                i += 1
            else:
                if c == "(":
                    tumpukan_kurung.append(i)
                elif c == ")" and tumpukan_kurung:
                    peta[tumpukan_kurung.pop()] = i
                i += 1
        elif mode == "baris":
            cocok = _KHUSUS_BARIS.search(teks, i)
            if cocok is None:
                break
            if cocok.start() > i:
                i = cocok.start()
                continue
            i += 1
            if c in "\r\n":
                keadaan.pop()
        elif isinstance(mode, tuple) and mode[0] == "blok":
            cocok = _KHUSUS_BLOK.search(teks, i)
            if cocok is None:
                break
            if cocok.start() > i:
                i = cocok.start()
                continue
            if dua == "/*":
                keadaan[-1] = ("blok", mode[1] + 1)
                i += 2
            elif dua == "*/":
                if mode[1] == 1:
                    keadaan.pop()
                else:
                    keadaan[-1] = ("blok", mode[1] - 1)
                i += 2
            else:
                i += 1
        elif isinstance(mode, tuple) and mode[0] == "string":
            pola_khusus = _KHUSUS_STRING_MENTAH if mode[1] \
                else _KHUSUS_STRING
            cocok = pola_khusus.search(teks, i)
            if cocok is None:
                break
            if cocok.start() > i:
                i = cocok.start()
                continue
            if c == "\\" and not mode[1]:
                i += 2
            elif dua == "${":
                keadaan.append(("templat", 0))
                i += 2
            elif mode[1] and teks[i:i + 3] == '"""':
                keadaan.pop()
                i += 3
            elif not mode[1] and c == '"':
                keadaan.pop()
                i += 1
            elif not mode[1] and c == "\n":
                keadaan.pop()
                i += 1
            else:
                i += 1
        elif mode == "huruf":
            cocok = _KHUSUS_HURUF.search(teks, i)
            if cocok is None:
                break
            if cocok.start() > i:
                i = cocok.start()
                continue
            if c == "\\":
                i += 2
            elif c == "'":
                keadaan.pop()
                i += 1
            elif c == "\n":
                keadaan.pop()
                i += 1
            else:
                i += 1
    return peta


def _rakit_bytearray(teks):
    """Rakitan byte dari literal byteArrayOf(...) (issue #1842).

    Pembungkus dua lintasan: lintasan pertama atas teks apa
    adanya; bila terdeteksi celah komentar di antara nama dan
    kurung buka (issue #1880), lintasan kedua berjalan atas
    salinan yang komentarnya sudah ditanggalkan — pencari
    inti hanya toleran whitespace, sedangkan komentar adalah
    whitespace sah di Kotlin.
    """
    yield from _rakit_bytearray_inti(teks)
    if re.search(r"byteArrayOf\s*/", teks):
        bersih = _tanggal_komentar_blok(teks, copot_baris=True)
        yield from _rakit_bytearray_inti(bersih)


def _rakit_bytearray_inti(teks):
    """Satu lintasan penguraian atas teks yang diberikan.

    Dua pola larian lama (hex murni, desimal murni) masing-masing
    menuntut >=40 elemen sejenis, jadi literal yang membelah token
    antara ejaan hex dan desimal tak pernah terakit utuh. Pengurai
    ini membaca daftar argumen literalnya langsung — elemen hex
    (0xNN) maupun desimal dibaca sebagai satu deretan berurutan.
    Menghasilkan bytes tiap literal yang elemennya >=40 dan semua
    nilainya muat sebagai byte.
    """
    peta = _peta_kurung(teks)
    for m in re.finditer(r"byteArrayOf\s*\(", teks):
        tutup = peta.get(m.end() - 1)
        if tutup is None:
            continue
        dalam = teks[m.end():tutup]
        # Segmentasi di dalam kurung (issue #1843): komentar
        # blok/baris yang menyela deretan dilewati, dan
        # sufiks .toByte() dinormalkan ke nilai byte-nya
        # (nilai negatif atau >127 dibungkus & 0xFF, sesuai
        # semantik konversi Kotlin).
        dalam = _tanggal_komentar_blok(dalam, copot_baris=True)
        # Ejaan literal sah lain (issue #1863): garis bawah
        # pemisah digit (0x3_1, 4_9), literal biner (0b...),
        # dan literal huruf ('1'.code.toByte(), termasuk
        # ejaan \\uXXXX) — semuanya mengkompilasi ke byte
        # yang sama, jadi pengurai menormalkan ketiganya.
        # Kurung di tengah rantai huruf ikut diterima
        # (issue #1869): ('1'.code).toByte(),
        # ('1').code.toByte(), dan bungkus penuh —
        # kurung ekspresi tak mengubah nilai byte.
        # Kurungnya boleh berlapis/bersarang (issue
        # #1876): deretan kurung buka sebelum literal
        # dan deretan kurung tutup di kedua sisi .code
        # dan sesudah .toByte() — (('1'.code)).toByte()
        # dan (( '1' ).code).toByte() byte yang sama.
        # Celah antara tanda minus dan digit ikut diterima
        # (issue #1885): komentar di argumen sudah menjadi
        # spasi pada tahap ini, jadi -/*x*/207 dan - 207
        # sama-sama bermuara ke celah whitespace; tanpa \s*
        # minus terlepas dan 207 terbaca telanjang (byte
        # salah, rakitan rusak). Celah HANYA menempel pada
        # cabang minus: \s* pada cabang polos membuat
        # kecocokan bisa mulai di spasi sebelum literal hex
        # dan mencuri angka 0-nya (0x32 terurai jadi 0 + 32).
        # Minus juga menempel pada cabang hex/biner (issue
        # #1888): -0xCF dan -0b11001111 adalah ejaan negatif
        # sah yang byte-nya sama dengan pembungkus desimal.
        # Sisipan sah antara angka dan .toByte() ikut
        # dikenal (issue #1892): akhiran tipe L/u/uL, kurung
        # pembungkus elemen, dan rantai konversi
        # .toLong()/.toInt()/.toShort(). Tanpa itu elemen
        # >255 terbaca telanjang, bytes() melempar
        # ValueError, dan SELURUH rakitan dibuang — satu
        # elemen beracun membunuh semua elemen sah.
        # Rantai huruf juga boleh melewati konversi
        # perantara (issue #1893): 'x'.code.toLong()
        # .toByte() adalah ejaan sah bernilai sama.
        # Daftar nama konversi lengkap (issue #1897):
        # toChar/toDouble/toFloat/toULong/toUInt/
        # toUShort/toUByte ikut sah, dan langkah .code
        # diterima di rantai angka (toChar().code).
        # Ejaan Double/Float ikut diterima (issue
        # #1898): 305.0 dan 305f mengkompilasi ke byte
        # yang sama lewat pemotongan toByte().
        elemen = list(re.finditer(
            r"(?:\(\s*)*(?P<angka>-?\s*0[xX][0-9A-Fa-f_]+|-?\s*0[bB][01_]+|-\s*[0-9][0-9_]*(?:(?:\.[0-9_]+)?(?:[eE][+-]?[0-9][0-9_]*)?)[fF]?|[0-9][0-9_]*(?:(?:\.[0-9_]+)?(?:[eE][+-]?[0-9][0-9_]*)?)[fF]?)"
            r"(?P<sufiks>\s*(?:[uU][lL]|[uU]|[lL])?(?:\s*\)|\s*\.\s*(?:toLong|toInt|toShort|toChar|toDouble|toFloat|toULong|toUInt|toUShort|toUByte)\s*\(\s*\)|\s*\.\s*code)*\s*\.\s*toByte\s*\(\s*\)(?:\s*\))*)?"
            r"|(?P<negkar>-\s*)?(?:\(\s*)*(?P<negkar2>-\s*)?(?P<kar>'(?:\\u[0-9A-Fa-f]{4}|\\.|[^'\\])')"
            r"(?:\s*\))*\s*\.\s*code(?:\s*\)|\s*\.\s*(?:toLong|toInt|toShort|toChar|toDouble|toFloat|toULong|toUInt|toUShort|toUByte)\s*\(\s*\)|\s*\.\s*code)*"
            r"\s*\.\s*toByte\s*\(\s*\)(?:\s*\))*", dalam))
        if len(elemen) < 40:
            continue
        try:
            nilai = []
            for m in elemen:
                if m.group("kar") is not None:
                    isi_kar = m.group("kar")[1:-1]
                    if isi_kar.startswith("\\u"):
                        v = int(isi_kar[2:], 16)
                    elif isi_kar.startswith("\\"):
                        v = ord(isi_kar[1])
                    else:
                        v = ord(isi_kar)
                    # Rantai huruf dinegasikan (issue
                    # #1894): minus di depan kurung atau
                    # di dalam kurung membungkus nilai
                    # kode seperti cabang angka bertanda.
                    if m.group("negkar") or m.group("negkar2"):
                        v = -v
                    nilai.append(v & 0xFF)
                    continue
                mentah = re.sub(r"[\s_]", "", m.group("angka"))
                # Tanda minus dibaca terpisah (issue #1888):
                # awalan 0x/0b pada nilai bertanda ada di
                # posisi kedua, jadi deteksi awalan wajib
                # sesudah tanda ditanggalkan.
                negatif = mentah.startswith("-")
                inti = mentah[1:] if negatif else mentah
                awalan = inti[:2].lower()
                if awalan == "0x":
                    v = int(inti, 16)
                elif awalan == "0b":
                    v = int(inti, 2)
                elif "." in inti or "e" in inti.lower() or inti[-1] in "fF":
                    # Ejaan Double/Float (issue #1898) dan
                    # eksponen (issue #1901): toByte()
                    # memotong ke arah nol lalu membungkus,
                    # sama seperti int(float).
                    v = int(float(inti.rstrip("fF")))
                else:
                    v = int(inti)
                if negatif:
                    v = -v
                if m.group("sufiks") or v < 0:
                    v &= 0xFF
                nilai.append(v)
            hasil = bytes(nilai)
        except ValueError:
            continue
        yield hasil


def mengandung_token(teks):
    if not teks:
        return False
    teks = _samarkan_contoh(teks)
    if _pola_mentah_cocok(teks):
        return True
    rapat = _padatkan(teks)
    if rapat != teks and _pola_mentah_cocok(rapat):
        return True
    tanpa_spasi = re.sub(r"\s+", "", teks)
    # Komposisi silang (issue #1812): varian terbuka
    # (mentah + terpadatkan) ikut menjadi sumber
    # dekoder, sama seperti di permukaan pesan.
    sumber_semua = [teks, tanpa_spasi, rapat]
    # Varian terbuka + padatannya dihitung SEKALI
    # (issue #1853): putaran bentuk web di bawah dulu
    # menghitung ulang keduanya dari nol untuk teks
    # yang sama — sekitar seperempat waktu vonis
    # berkas besar adalah hitungan ulang identik.
    pasangan_varian = [(v, _padatkan(v)) for v in _varian_terbuka(teks)]
    for varian, padat in pasangan_varian:
        sumber_semua.append(varian)
        sumber_semua.append(padat)
    for sumber in sumber_semua:
        for m in POLA_KANDIDAT_B64.finditer(sumber):
            if _cocok_b64(m.group(0)):
                return True
    # Bentuk hex (issue #784): token ASCII 42+ karakter menjadi 84+
    # karakter hex; ambang 80 memberi ruang. Hasil dekode tetap harus
    # cocok pola token persis, jadi hash panjang biasa tidak tertuduh.
    # Sumber kini termasuk teks terpadatkan (issue #802): hex yang
    # terbelah gabung-string/koma tersambung lagi di sana.
    for sumber in sumber_semua:
        for m in POLA_KANDIDAT_HEX.finditer(sumber):
            if _cocok_hex(m.group(0)):
                return True
    # Bentuk byteArrayOf(0xNN, ...) (issue #802): urutan panjang
    # literal byte hex berkoma adalah bentuk tempelan hex yang lazim
    # di kode Kotlin/Java; kumpulkan pasangan hex-nya dan uji dekode.
    for m in re.finditer(r"(?:0[xX][0-9A-Fa-f]{2}[\s,]*)+", teks):
        pasangan = re.findall(r"0[xX]([0-9A-Fa-f]{2})", m.group(0))
        if len(pasangan) < 40:
            continue
        try:
            hasil = bytes.fromhex("".join(pasangan))
        except Exception:
            continue
        # Byte rakitan dinilai seperti hasil dekode lain
        # (issue #1837): pola/varian terbuka plus satu
        # lapis bawah — sebelumnya hanya pola mentah,
        # jadi ejaan persen/base64/hex dari token lolos
        # sebagai literal byte padahal isi yang sama
        # tertuduh sebagai teks.
        if _pola_atau_terbuka(hasil) or _nilai_lapis_bawah(hasil):
            return True
    # Bentuk byteArrayOf DESIMAL (issue #1840): deretan
    # angka 0-255 berkoma adalah ejaan lain dari kanal
    # yang sama — semua aksara token ASCII < 128, jadi
    # token dapat ditempel utuh sebagai desimal tanpa
    # pernah terakit oleh pola hex di atas. Vonisnya
    # sama seperti rakitan hex.
    for m in re.finditer(
            r"(?:\b(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])\b[\s,]*)+",
            teks):
        angka = re.findall(r"[0-9]+", m.group(0))
        if len(angka) < 40:
            continue
        hasil = bytes(int(a) for a in angka)
        if _pola_atau_terbuka(hasil) or _nilai_lapis_bawah(hasil):
            return True
    # Rakitan campuran lintas ejaan (issue #1842): daftar
    # argumen byteArrayOf dibaca utuh oleh pengurai, jadi
    # belahan hex+desimal dalam satu literal tetap terakit.
    for hasil in _rakit_bytearray(teks):
        if _pola_atau_terbuka(hasil) or _nilai_lapis_bawah(hasil):
            return True
    # Bentuk ter-encode web (issue #1799) dan escape
    # string (\uXXXX #1765, \xNN #1801): varian
    # terbukanya dinilai seperti teks biasa.
    for varian, padat in pasangan_varian:
        if _pola_mentah_cocok(varian) \
                or _pola_mentah_cocok(padat):
            return True
    # Bentuk base32 (issue #1765): padanan kanal
    # base64 untuk alfabet base32 — hasil dekode
    # tetap harus cocok pola byte token persis.
    # Huruf kecil ikut dinilai (issue #1784):
    # encoder lazim mengeluarkan base32 huruf
    # kecil; kandidat dinormalkan ke huruf besar
    # sebelum dekode.
    for sumber in sumber_semua:
        for m in re.finditer(r"[A-Za-z2-7]{40,}={0,6}", sumber):
            if _cocok_b32(m.group(0)):
                return True
    return False


# Cache vonis lintas lari (issue #1854), HANYA untuk
# mode --berkas: langkah 5d cek-cepat menilai ulang
# seluruh pohon dari nol pada setiap lari, padahal
# hampir semua berkas tak berubah antar-lari (6 berkas
# teratas = 89% waktu vonis terukur). Kunci entri =
# hash ISI yang dinilai; kop cache = hash SUMBER berkas
# hakim ini, jadi perubahan logika penilai mana pun
# mengosongkan cache secara otomatis. Cache tinggal di
# direktori cache pengguna (di luar pohon terlacak);
# jalur uji/fuzzer menilai fungsi mentahnya langsung
# dan tak pernah menyentuh cache ini. Matikan dengan
# CEK_TOKEN_TANPA_CACHE=1.
def _path_cache_vonis():
    dasar = os.environ.get("XDG_CACHE_HOME") or os.path.join(
        os.path.expanduser("~"), ".cache")
    return os.path.join(dasar, "redeye-gerbang", "vonis-cek-token.json")


def _muat_cache_vonis():
    if os.environ.get("CEK_TOKEN_TANPA_CACHE"):
        return None
    try:
        with open(__file__, "rb") as f:
            versi = hashlib.sha256(f.read()).hexdigest()[:16]
    except OSError:
        return None
    try:
        with open(_path_cache_vonis(), encoding="utf-8") as f:
            data = json.load(f)
        if data.get("versi") != versi or not isinstance(
                data.get("entri"), dict):
            return {"versi": versi, "entri": {}}
        return data
    except Exception:
        return {"versi": versi, "entri": {}}


def _simpan_cache_vonis(data):
    if data is None:
        return
    try:
        tujuan = _path_cache_vonis()
        os.makedirs(os.path.dirname(tujuan), exist_ok=True)
        sementara = tujuan + ".tmp"
        with open(sementara, "w", encoding="utf-8") as f:
            json.dump(data, f)
        os.replace(sementara, tujuan)
    except Exception:
        pass


_POTONG = 1024 * 1024
_TUMPANG = 256
_AMBANG_POTONG = 2 * 1024 * 1024


def _potong_mengandung_token(nama):
    """Nilai berkas besar per potong (issue #1915): membaca
    utuh melipatgandakan memori lewat dekode berlapis sampai
    proses terbunuh OOM tanpa vonis — dan satu proses
    --berkas menilai seluruh daftar, jadi sisa daftar ikut
    tertelan diam-diam. Potongan 1 MiB + tumpang-tindih 256
    byte (keduanya genap agar pelurusan UTF-16 terjaga)
    membuat token yang terbelah di batas potong tetap utuh
    di potong berikutnya; memori datar berapa pun ukuran
    berkas. Jembatan PADAT (issue #1916): pemadatan jalur
    utuh menyambung belahan melintasi pengisi yang menyusut
    (jutaan newline -> nyaris nol), jadi jembatan byte
    mentah saja tak cukup — ekor terpadatkan 512 aksara
    dari potong-potong sebelumnya ikut dinilai bersama
    padatan potong berjalan, sejajar semantik jalur utuh.
    Keadaan leksikal diteruskan antar-potong (issue #1917):
    tumpukan penanggal komentar dijalankan atas tiap potong
    dan potong berikutnya diawali pembuka sintetis yang
    memulihkan keadaannya — tanpa itu potong yang mulai di
    tengah komentar blok membaca penutup yatim sebagai kode
    dan belahan berkomentar panjang tak pernah tersambung.
    Kemajuan keadaan memindai teks GABUNGAN dari potret di
    awal wilayah tumpang-tindih (issue #1918): memindai byte
    segar saja melewatkan pembuka dua-aksara yang terbelah
    persis di jahitan (`/` di ujung potong, `*` di awal
    potong berikutnya). Penilaian potong memakai potret di
    AWAL teks gabungannya sendiri, bukan keadaan jahitan
    (issue #1919/#1920): awalan dari keadaan jahitan menilai
    wilayah tumpang-tindih dua kali di bawah dua keadaan —
    pembuka di dalamnya terhitung ganda sampai menelan
    paruh token, dan pemadatan ulangnya membuang pembatas
    string sampai mensintesis token yang tak ada. Belahan
    multi-aksara tepat di titik potret dibawa sebagai sisa
    tekstual ke potong berikutnya (_potret_keadaan). Aliran
    jembatan pun hanya memancarkan padatan wilayah SEGAR
    tiap potong: memancarkan seluruh gabung menggandakan
    wilayah tumpang-tindih di aliran, dan salinan gandanya
    bisa menyambung fragmen yang di jalur utuh terpisah."""
    ekor = b""
    jembatan = ""
    tumpukan_mundur = ["kode"]
    sisa = ""
    akhir_segar_sebelumnya = None
    with open(nama, "rb") as f:
        while True:
            mentah = f.read(_POTONG)
            if not mentah:
                return False
            gabung = ekor + mentah
            dasar = dekode_berkas(gabung)
            teks = _awalan_keadaan(tumpukan_mundur) + sisa + dasar
            if mengandung_token(teks):
                return True
            # Jembatan hanya menyambung padatan wilayah
            # SEGAR potong ini (issue #1919/#1920): padatan
            # seluruh gabung akan memancarkan wilayah
            # tumpang-tindih dua kali di aliran jembatan —
            # salinan keduanya berpindah ke belakang belahan
            # dan bisa mensintesis pola yang di jalur utuh
            # terputus. Wilayah segar ditanggalkan dari
            # keadaan tepat di jahitan (keadaan sesudah
            # wilayah tumpang-tindih dipindai dari potret
            # awal gabung), lalu dirapatkan.
            j = len(dasar) - len(dekode_berkas(mentah))
            j = min(max(j, 0), len(dasar))
            keadaan_jahitan, sisa_jahitan = _potret_keadaan(
                tumpukan_mundur, sisa + dasar[:j])
            segar, akhir_segar = _pindai_komentar(
                sisa_jahitan + dekode_berkas(mentah), copot_baris=True,
                tumpukan=keadaan_jahitan)
            # Belahan yang dinyatakan sisa_jahitan sudah
            # terpancar di ekor jembatan oleh potong
            # sebelumnya sebagai aksara polos; potong ini
            # memancarkannya ulang di kepala wilayah segar
            # sebagai bagian konstruksi — cabut salinan
            # lamanya dari ekor jembatan (hanya aksara yang
            # selamat dari pemadatan, dan hanya bila potong
            # sebelumnya tidak mengakhiri di dalam komentar,
            # tempat aksara itu tak terpancar).
            jem = jembatan
            atas_lama = akhir_segar_sebelumnya
            di_komentar = atas_lama == "baris" or (
                isinstance(atas_lama, tuple) and atas_lama[0] == "blok")
            if sisa_jahitan and atas_lama is not None and not di_komentar:
                cabut = sum(1 for c in sisa_jahitan if c in "/*$")
                if cabut:
                    jem = jem[:-cabut] if cabut <= len(jem) else ""
            calon = jem + _rapatkan(segar)
            # Aliran jembatan dinilai dengan kecocokan pola
            # mentah saja: ia sudah terpadatkan, dan vonis
            # penuh akan menanggalkan ulang aksara isi
            # string yang selamat sebagai pembatas (isi
            # string "/*...*/" terbaca komentar) — di jalur
            # utuh aksara itu terlindung keadaan string.
            if _pola_mentah_cocok(calon):
                return True
            akhir_segar_sebelumnya = akhir_segar[-1] if akhir_segar else None
            jembatan = calon[-512:]
            ekor = gabung[-_TUMPANG:]
            pangkal = gabung[:-_TUMPANG] if len(gabung) > _TUMPANG else b""
            tumpukan_mundur, sisa = _potret_keadaan(
                tumpukan_mundur, sisa + dekode_berkas(pangkal))


def _awalan_keadaan(tumpukan):
    """Pembuka sintetis yang memulihkan keadaan leksikal
    tumpukan penanggal komentar (issue #1917): urutan
    pembuka yang membawa mesin segar ke keadaan yang sama
    dengan akhir potong sebelumnya."""
    bagian = []
    for keadaan in tumpukan[1:]:
        if isinstance(keadaan, tuple) and keadaan[0] == "blok":
            bagian.append("/*" * keadaan[1])
        elif keadaan == "baris":
            bagian.append("//")
        elif isinstance(keadaan, tuple) and keadaan[0] == "string":
            bagian.append('"""' if keadaan[1] else '"')
        elif keadaan == "huruf":
            bagian.append("'")
        elif isinstance(keadaan, tuple) and keadaan[0] == "templat":
            bagian.append("${" + "{" * keadaan[1])
    return "".join(bagian)


def _potret_keadaan(tumpukan, teks):
    """Potret keadaan leksikal di ujung teks (issue
    #1919/#1920). Mengembalikan (tumpukan, sisa): tumpukan
    penanggal komentar sesudah teks, dan sisa = belahan
    multi-aksara di ujung teks yang maknanya baru ditentukan
    aksara pertama potong berikutnya (pembuka/penutup yang
    terbelah tepat di titik potret, atau escape ganjil yang
    pasangannya menyeberang). Bila ada sisa, tumpukan
    dipotret SEBELUM belahannya dan sisa didahulukan ke
    teks penilaian potong berikutnya."""
    _, akhir = _pindai_komentar(teks, copot_baris=True, tumpukan=tumpukan)
    if not teks or not akhir:
        return akhir, ""
    atas = akhir[-1]
    calon = ""
    if atas == "kode" or (isinstance(atas, tuple) and atas[0] == "templat"):
        for belah in ('""', "/", '"', "$"):
            if teks.endswith(belah):
                calon = belah
                break
    elif isinstance(atas, tuple) and atas[0] == "blok":
        for belah in ("*", "/"):
            if teks.endswith(belah):
                calon = belah
                break
    elif isinstance(atas, tuple) and atas[0] == "string":
        if atas[1]:
            for belah in ('""', '"', "$"):
                if teks.endswith(belah):
                    calon = belah
                    break
        elif teks.endswith('"') or teks.endswith("$"):
            calon = teks[-1]
        elif _escape_ganjil(teks):
            calon = "\\"
    elif atas == "huruf" and _escape_ganjil(teks):
        calon = "\\"
    if not calon:
        return akhir, ""
    _, sebelum = _pindai_komentar(
        teks[:-len(calon)], copot_baris=True, tumpukan=tumpukan)
    # Sahkan belahan ambigu dari potret sebelumnya: petikan
    # penutup string mentah hanya belahan bila stringnya
    # memang masih terbuka sebelumnya (bila tidak, petikan
    # itu ekor pembuka yang rampung tepat di ujung dan
    # keadaannya sudah benar di akhir); petikan string biasa
    # hanya belahan bila ia pembuka string itu.
    if isinstance(atas, tuple) and atas[0] == "string" and calon in ('"', '""'):
        if atas[1]:
            if not sebelum or sebelum[-1] != atas:
                return akhir, ""
        elif sebelum and isinstance(sebelum[-1], tuple) \
                and sebelum[-1][0] == "string":
            return akhir, ""
    return sebelum, calon


def _escape_ganjil(teks):
    """True bila teks berakhir dengan rentetan backslash
    ganjil — escape yang aksara lolosnya menyeberang ke
    potong berikutnya."""
    n = 0
    for c in reversed(teks):
        if c != "\\":
            break
        n += 1
    return n % 2 == 1


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "--teks":
        if mengandung_token(sys.stdin.read()):
            print("DITEMUKAN")
        return 0
    if mode == "--teks-pesan":
        data = sys.stdin.read()
        if mengandung_token_pesan(data) or mengandung_fragmen_pesan(data):
            print("DITEMUKAN")
        return 0
    if mode == "--padatkan":
        # Mode bukti gabungan (issue #1644): cetak stdin
        # SESUDAH pemadatan, tanpa penilaian. Dipakai
        # konfirmasi lintas berkas cek-cepat agar bahan
        # pengisi besar (mis. jutaan baris kosong) menyusut
        # sampai nyaris nol dan tak bisa mengusir paruh
        # token dari jendela gabungan; penilaian akhir
        # tetap mengandung_token atas hasil gabungannya.
        mentah = sys.stdin.buffer.read()
        teks = mentah.decode("utf-8", "surrogateescape")
        sys.stdout.buffer.write(
            _padatkan(teks).encode("utf-8", "surrogateescape"))
        return 0
    if mode == "--berkas":
        cache = _muat_cache_vonis()
        kotor = False
        for path in sys.stdin.buffer.read().split(b"\0"):
            if not path:
                continue
            nama = path.decode("utf-8", "replace")
            try:
                if os.path.getsize(nama) > _AMBANG_POTONG:
                    # Berkas besar dinilai per potong (issue
                    # #1915), tanpa cache vonis isi utuh.
                    if _potong_mengandung_token(nama):
                        if kotor:
                            _simpan_cache_vonis(cache)
                        print(nama)
                        return 0
                    continue
                with open(nama, "rb") as f:
                    isi = dekode_berkas(f.read())
            except OSError:
                continue
            vonis = None
            kunci = None
            if cache is not None:
                kunci = hashlib.sha256(
                    isi.encode("utf-8", "replace")).hexdigest()
                vonis = cache["entri"].get(kunci)
            if vonis is None:
                vonis = mengandung_token(isi)
                if cache is not None and kunci is not None:
                    if len(cache["entri"]) > 10000:
                        cache["entri"] = {}
                    cache["entri"][kunci] = vonis
                    kotor = True
            if vonis:
                if kotor:
                    _simpan_cache_vonis(cache)
                print(nama)
                return 0
        if kotor:
            _simpan_cache_vonis(cache)
        return 0
    print("pemakaian: cek-token.py --teks | --teks-pesan | --berkas | --padatkan", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
