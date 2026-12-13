package com.redeye.parentalmonitor.network

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Url
import java.util.concurrent.TimeUnit

data class TelegramMessage(
    @SerializedName("chat_id") val chatId: String,
    @SerializedName("text") val text: String,
    @SerializedName("parse_mode") val parseMode: String? = "HTML",
    @SerializedName("reply_markup") val replyMarkup: InlineKeyboardMarkup? = null
)

data class InlineButton(
    @SerializedName("text") val text: String,
    @SerializedName("callback_data") val callbackData: String
)

data class InlineKeyboardMarkup(
    @SerializedName("inline_keyboard") val inlineKeyboard: List<List<InlineButton>>
)

data class TelegramResponse(
    @SerializedName("ok") val ok: Boolean,
    @SerializedName("result") val result: JsonElement?,
    @SerializedName("description") val description: String? = null
)

data class EditMessageRequest(
    @SerializedName("chat_id") val chatId: String,
    @SerializedName("message_id") val messageId: Long,
    @SerializedName("text") val text: String,
    @SerializedName("parse_mode") val parseMode: String? = "HTML",
    @SerializedName("reply_markup") val replyMarkup: InlineKeyboardMarkup? = null
)

data class TelegramChat(
    @SerializedName("id") val id: Long
)

data class TelegramIncomingMessage(
    @SerializedName("chat") val chat: TelegramChat,
    @SerializedName("message_id") val messageId: Long = 0,
    @SerializedName("from") val from: TelegramUser? = null,
    @SerializedName("text") val text: String?,
    @SerializedName("caption") val caption: String? = null,
    @SerializedName("document") val document: TelegramDocument? = null,
    @SerializedName("date") val date: Long = 0
)

data class TelegramDocument(
    @SerializedName("file_id") val fileId: String,
    @SerializedName("file_name") val fileName: String? = null,
    @SerializedName("file_size") val fileSize: Long = 0L
)

data class TelegramFile(
    @SerializedName("file_path") val filePath: String? = null
)

data class TelegramFileResponse(
    @SerializedName("result") val result: TelegramFile?
)

data class TelegramUpdate(
    @SerializedName("update_id") val updateId: Long,
    @SerializedName("message") val message: TelegramIncomingMessage?,
    @SerializedName("edited_message") val editedMessage: TelegramIncomingMessage? = null,
    @SerializedName("channel_post") val channelPost: TelegramIncomingMessage? = null,
    @SerializedName("edited_channel_post") val editedChannelPost: TelegramIncomingMessage? = null,
    @SerializedName("callback_query") val callbackQuery: TelegramCallbackQuery? = null
)

data class TelegramUser(
    @SerializedName("id") val id: Long
)

data class TelegramCallbackQuery(
    @SerializedName("id") val id: String,
    @SerializedName("from") val from: TelegramUser?,
    @SerializedName("data") val data: String?,
    @SerializedName("message") val message: TelegramIncomingMessage?
)

data class TelegramUpdatesResponse(
    @SerializedName("ok") val ok: Boolean,
    @SerializedName("result") val result: List<TelegramUpdate>?
)

data class BotCommand(
    @SerializedName("command") val command: String,
    @SerializedName("description") val description: String
)

data class BotCommandScope(
    @SerializedName("type") val type: String,
    @SerializedName("chat_id") val chatId: Long? = null
)

data class SetMyCommandsRequest(
    @SerializedName("commands") val commands: List<BotCommand>,
    @SerializedName("scope") val scope: BotCommandScope? = null
)

data class DeleteCommandsRequest(
    @SerializedName("scope") val scope: BotCommandScope? = null
)

interface TelegramApi {
    @GET
    suspend fun getUpdates(
        @Url url: String
    ): Response<TelegramUpdatesResponse>

    @GET
    suspend fun getMe(
        @Url url: String
    ): Response<TelegramResponse>

    @GET
    suspend fun getChat(
        @Url url: String
    ): Response<TelegramResponse>

    @GET
    suspend fun getChatMember(
        @Url url: String
    ): Response<TelegramResponse>

    @GET
    suspend fun getFile(
        @Url url: String
    ): Response<TelegramFileResponse>

    @GET
    suspend fun downloadFile(
        @Url url: String
    ): Response<okhttp3.ResponseBody>

    @POST
    suspend fun deleteMessage(
        @Url url: String,
        @Body body: Map<String, String>
    ): Response<TelegramResponse>

    @POST
    suspend fun sendMessage(
        @Url url: String,
        @Body message: TelegramMessage
    ): Response<TelegramResponse>

    @POST
    suspend fun answerCallbackQuery(
        @Url url: String,
        @Body body: Map<String, String>
    ): Response<TelegramResponse>

    @POST
    suspend fun editMessageText(
        @Url url: String,
        @Body body: EditMessageRequest
    ): Response<TelegramResponse>

    @POST
    suspend fun setMyCommands(
        @Url url: String,
        @Body body: SetMyCommandsRequest
    ): Response<TelegramResponse>

    @POST
    suspend fun deleteMyCommands(
        @Url url: String,
        @Body body: DeleteCommandsRequest
    ): Response<TelegramResponse>

    @POST
    suspend fun deleteWebhook(
        @Url url: String,
        @Body body: Map<String, String>
    ): Response<TelegramResponse>

    @Multipart
    @POST
    suspend fun sendAudio(
        @Url url: String,
        @Part("chat_id") chatId: RequestBody,
        @Part("caption") caption: RequestBody?,
        @Part audio: MultipartBody.Part,
        @Part("reply_markup") replyMarkup: RequestBody?
    ): Response<TelegramResponse>

    @Multipart
    @POST
    suspend fun sendPhoto(
        @Url url: String,
        @Part("chat_id") chatId: RequestBody,
        @Part("caption") caption: RequestBody?,
        @Part photo: MultipartBody.Part,
        @Part("reply_markup") replyMarkup: RequestBody?
    ): Response<TelegramResponse>

    @Multipart
    @POST
    suspend fun editMessageMedia(
        @Url url: String,
        @Part("chat_id") chatId: RequestBody,
        @Part("message_id") messageId: RequestBody,
        @Part("media") media: RequestBody,
        @Part photo: MultipartBody.Part,
        @Part("reply_markup") replyMarkup: RequestBody?
    ): Response<TelegramResponse>

    @Multipart
    @POST
    suspend fun sendVideo(
        @Url url: String,
        @Part("chat_id") chatId: RequestBody,
        @Part("caption") caption: RequestBody?,
        @Part video: MultipartBody.Part,
        @Part("reply_markup") replyMarkup: RequestBody?
    ): Response<TelegramResponse>
}

private object SharedNet {
    const val BASE_URL = "https://api.telegram.org/"
    val pool = ConnectionPool(4, 1, TimeUnit.MINUTES)
}

// Audit 2262: @Url arbitrer dibatasi di ketiga
// klien — tiap request wajib https ke api.telegram.org
// dengan jalur /bot<token>/... atau
// /file/bot<token>/... . Pemanggil masa depan yang
// keliru memakai URL dari input luar ditolak di sini
// (IOException → gagal sementara di pemanggil),
// bukan terkirim ke host lain. Semua ~50 situs
// panggil saat ini memakai prefix tetap itu.
// Audit 2238: certificate pinning untuk api.telegram.org
// di ketiga klien. Tanpa pin, siapa pun yang memegang CA
// yang dipercaya sistem (CA kompromi, MDM korporat yang
// memasang CA sistem, perangkat ter-root) bisa memutus TLS
// dan membaca/mengubah semua data monitoring serta mencuri
// token bot dari URL. Pin adalah SHA-256 SPKI (SubjectPublicKeyInfo)
// dari rantai live 2026-12-07, dicek dua cara independen
// (ekstraksi DER + openssl dgst):
// - PRIMER: intermediate GoDaddy TLS Intermediate CA DV - R1v1
//   (berlaku s.d. 2040) — leaf api.telegram.org berganti tiap
//   ~6 bulan di bawah intermediate yang sama, jadi perpanjangan
//   leaf TIDAK mematahkan pin ini.
// - CADANGAN: GoDaddy TLS Root CA - R1 (s.d. 2037) + Go Daddy Root
//   Certificate Authority - G2 (s.d. 2037) — bila intermediate
//   dirotasi di bawah root yang sama, rantai baru tetap cocok.
// Leaf TIDAK di-pin (berakhir 2027-05-29): mem-pin leaf hanya
// menambah beban rilis darurat tiap perpanjangan, tanpa menambah
// keamanan di atas pin intermediate.
// Fail-closed (bawaan OkHttp): rantai yang tak cocok → koneksi
// gagal, tanpa fallback ke TLS tanpa pin. Rotasi di luar rantai
// ini (GoDaddy ganti root) butuh rilis baru dengan pin baru —
// itu disengaja: pin yang bisa diubah dari jarak jauh justru
// mengalahkan tujuan pinning.
private object TelegramPins {
    val pinner = CertificatePinner.Builder()
        .add("api.telegram.org", "sha256/Y1e/3DqsL/yWI4RIaJ4OfhLEW5JiJoNKFVF1AxFqkiA=")
        .add("api.telegram.org", "sha256/gKjJIacZSuY6bbDnu13WF/rufps/FKwGIaqxRb5nKZA=")
        .add("api.telegram.org", "sha256/Ko8tivDrEjiY90yGasP6ZpBU4jwXvHqVvQI0GS3GNdA=")
        .build()
}

// Guard URL sebagai interceptor JARINGAN (issue #2380):
// interceptor aplikasi hanya berjalan sekali untuk
// request awal — FollowUpInterceptor mengikuti redirect
// Location ke host lain tanpa melewati guard dan tanpa
// pin (pin hanya api.telegram.org), sehingga respons
// host tujuan dinilai seperti Telegram. Interceptor
// jaringan berjalan untuk SETIAP request jaringan
// termasuk hasil redirect; ketiga klien juga mematikan
// followRedirects agar 3xx dinilai gagal, bukan diikuti.
private object TelegramUrlGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val url = chain.request().url
        val segments = url.pathSegments
        val pathOk = (segments.size >= 2 && segments[0].startsWith("bot")) ||
            (segments.size >= 3 && segments[0] == "file" && segments[1].startsWith("bot"))
        if (url.scheme != "https" || url.host != "api.telegram.org" || !pathOk) {
            throw java.io.IOException("URL Telegram di luar jalur sah ditolak")
        }
        return chain.proceed(chain.request())
    }
}

object TelegramClient {

    private val okHttpClient = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .certificatePinner(TelegramPins.pinner)
        .dispatcher(Dispatcher().apply {
            maxRequests = 6
            maxRequestsPerHost = 4
        })
        .connectionPool(SharedNet.pool)
        .addNetworkInterceptor(TelegramUrlGuard)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // 60 dtk (issue #935): klien ini khusus panggilan teks
        // kecil (unggahan media memakai TelegramMediaClient
        // 600 dtk). Dispatcher pengiriman bersifat serial demi
        // urutan & kesopanan laju — satu panggilan menggantung
        // menahan semua kiriman di belakangnya, jadi batas
        // totalnya dipangkas dari 90 ke 60 dtk.
        // Tanpa ulangan senyap OkHttp (issue #1231): Bot API tak
        // punya idempotensi — respons yang hilang sesudah Telegram
        // memproses POST membuat ulangan otomatis mengirim duplikat.
        // Kegagalan koneksi diserahkan ke antrean/backoff aplikasi.
        .retryOnConnectionFailure(false)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val retrofit = Retrofit.Builder()
        .baseUrl(SharedNet.BASE_URL)
        .client(okHttpClient)
        .addConverterFactory(GsonConverterFactory.create())
        .build()

    val api: TelegramApi = retrofit.create(TelegramApi::class.java)
}

object TelegramMediaClient {

    private val mediaOkHttp = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .certificatePinner(TelegramPins.pinner)
        .dispatcher(Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        })
        .connectionPool(SharedNet.pool)
        .addNetworkInterceptor(TelegramUrlGuard)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        // 300 dtk, BUKAN 45 dtk klien teks (issue #1232): sesudah
        // unggahan video besar selesai, pemrosesan sisi server bisa
        // lama sebelum respons tiba — readTimeout 45 dtk memutus
        // tepat di situ, kiriman dinilai gagal, berkas terantre dan
        // diunggah ULANG penuh pada sapuan berikutnya. Diselaraskan
        // dengan writeTimeout-nya, di dalam callTimeout 600 dtk.
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        // Tanpa ulangan senyap OkHttp (issue #1231): Bot API tak
        // punya idempotensi — respons yang hilang sesudah Telegram
        // memproses POST membuat ulangan otomatis mengirim duplikat.
        // Kegagalan koneksi diserahkan ke antrean/backoff aplikasi.
        .retryOnConnectionFailure(false)
        .callTimeout(600, TimeUnit.SECONDS)
        .build()

    private val mediaRetrofit = Retrofit.Builder()
        .baseUrl(SharedNet.BASE_URL)
        .client(mediaOkHttp)
        .addConverterFactory(GsonConverterFactory.create())
        .build()

    val api: TelegramApi = mediaRetrofit.create(TelegramApi::class.java)
}
object TelegramPollClient {
    private val pollOkHttp = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .certificatePinner(TelegramPins.pinner)
        .dispatcher(Dispatcher().apply {
            maxRequests = 2
            maxRequestsPerHost = 2
        })
        .connectionPool(SharedNet.pool)
        .addNetworkInterceptor(TelegramUrlGuard)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        // readTimeout wajib melebihi tahan long-poll server
        // terpanjang (50 dtk, PollTiming): 45 dtk lama memutus
        // SETIAP getUpdates diam di tengah jalan (issue #1953).
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // Ulangan koneksi bawaan DIMATIKAN di klien ini juga
        // (issue #2189, memperluas #1231): perlindungan
        // anti-duplikat kini struktural di ketiga klien.
        // Antarmuka yang diekspos klien poll adalah seluruh
        // TelegramApi — satu situs panggilan masa depan yang
        // keliru memakai klien ini untuk POST akan mewarisi
        // ulangan senyap OkHttp dan menduplikat kiriman.
        // getUpdates sendiri aman tanpa ulangan OkHttp:
        // kegagalan koneksinya ditangani putaran poll +
        // dedup offset di lapisan aplikasi.
        .retryOnConnectionFailure(false)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    private val pollRetrofit = Retrofit.Builder()
        .baseUrl(SharedNet.BASE_URL)
        .client(pollOkHttp)
        .addConverterFactory(GsonConverterFactory.create())
        .build()

    val api: TelegramApi = pollRetrofit.create(TelegramApi::class.java)
}
