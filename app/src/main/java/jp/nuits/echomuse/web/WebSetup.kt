package jp.nuits.echomuse.web

import jp.nuits.echomuse.board.CropAnchor
import jp.nuits.echomuse.board.DestinationPolicy
import jp.nuits.echomuse.board.IcsFeedPolicy
import jp.nuits.echomuse.board.IcsUrlReject
import jp.nuits.echomuse.board.IcsUrlsValidation
import jp.nuits.echomuse.board.SlideAddResult
import jp.nuits.echomuse.board.SlideshowPolicy
import jp.nuits.echomuse.board.ipv4LiteralBytes
import jp.nuits.echomuse.board.isPublicIpBytes
import jp.nuits.echomuse.board.isPublicInetAddress
import jp.nuits.echomuse.board.validateCalendarUrlsText
import jp.nuits.echomuse.camera.PhotoQuality
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The web setup page: a tiny, short-lived HTTP server the device
 * itself hosts on the home LAN so the user can paste the standby
 * calendar's ICS addresses from a phone or PC browser instead of
 * typing them on the device. It exists only while the settings
 * screen's Web設定ページ is open, and the device screen shows the
 * PIN, a QR code and the access URL for that one session.
 *
 * Security shape (the page is an input path for secret URLs, so
 * it is treated as hostile-input surface):
 * - The session lasts at most SESSION_MS and is started only
 *   from the on-device settings screen; the standby screen never
 *   shows the PIN.
 * - A fresh 6-digit PIN per session gates the form; wrong PINs
 *   are counted and the session dies at MAX_PIN_ATTEMPTS. The QR
 *   code carries the URL only, never the PIN.
 * - Each form carries a random session token (CSRF); the save
 *   form's token is issued only after PIN authentication, is
 *   rotated on every render, and is single-use. Saving works
 *   only via POST, and a successful save closes the session.
 * - The stored addresses are never served before authentication:
 *   the PIN form does not contain them.
 * - Responses forbid scripts and framing (CSP default-src
 *   'none', nosniff, no-store); every value reflected into the
 *   HTML is escaped; the page loads no external resource and
 *   contains no script at all.
 * - Saving goes through the same IcsFeedPolicy validation as the
 *   settings dialog and the adb receiver (validateCalendarUrlsText
 *   + EchoMuseRuntime.setCalendarIcsUrls), so no surface can
 *   store an address the policy rejects.
 * - The socket accepts only LAN (non-public) source addresses.
 *
 * The request-handling core (WebSetupCore) is pure and unit
 * tested; WebSetupServer is the thin socket shell around it.
 */

object WebSetupPolicy {
    /** Fixed listen port, so the URL shown on the device is the
     *  same every session: http://<device-lan-ip>:18080/ */
    const val PORT = 18080

    /** A session lives at most this long (5 minutes). */
    const val SESSION_MS = 300_000L

    /** Once photo work (upload / delete / pin) starts, the
     *  session may live this long instead (10 minutes): picking
     *  and uploading several photos does not fit the plain
     *  5-minute window. Every other rule (LAN only, PIN, CSRF
     *  tokens) is unchanged; see WebSetupSession.extendForPhotoWork. */
    const val PHOTO_SESSION_MS = 600_000L

    /** Wrong PIN entries tolerated before the session dies. */
    const val MAX_PIN_ATTEMPTS = 5

    /** Request body cap (the ICS text itself is capped at 8000
     *  characters by IcsFeedPolicy; this leaves form overhead). */
    const val MAX_REQUEST_BYTES = 32_768

    /** Request body cap for the photo upload route only: one
     *  photo may be up to SlideshowPolicy.MAX_UPLOAD_BYTES, plus
     *  multipart framing overhead. */
    const val MAX_PHOTO_REQUEST_BYTES = 12 * 1024 * 1024
    const val MAX_HEADER_BYTES = 8_192
}

/** Escapes a string for inclusion in the served HTML. Applied to
 *  every value the pages reflect (submitted text, stored text). */
fun escapeHtml(s: String): String {
    val sb = StringBuilder(s.length + 16)
    for (c in s) {
        when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            '\'' -> sb.append("&#39;")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

/** Decodes one application/x-www-form-urlencoded component
 *  (%XX as UTF-8 bytes, '+' as space; a malformed % is literal). */
internal fun formDecode(s: String): String {
    val bytes = ArrayList<Byte>()
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '+' -> bytes.add(0x20)
            c == '%' && i + 2 < s.length -> {
                val hex = s.substring(i + 1, i + 3)
                val v = hex.toIntOrNull(16)
                if (v != null) {
                    bytes.add(v.toByte())
                    i += 2
                } else {
                    for (b in c.toString().toByteArray(Charsets.UTF_8)) bytes.add(b)
                }
            }
            else -> for (b in c.toString().toByteArray(Charsets.UTF_8)) bytes.add(b)
        }
        i++
    }
    return bytes.toByteArray().toString(Charsets.UTF_8)
}

/** Parses a form-urlencoded request body into name/value pairs. */
fun parseFormUrlEncoded(body: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    if (body.isEmpty()) return out
    for (pair in body.split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        if (eq < 0) {
            out[formDecode(pair)] = ""
        } else {
            out[formDecode(pair.substring(0, eq))] = formDecode(pair.substring(eq + 1))
        }
    }
    return out
}

/** Parses a form-urlencoded body keeping every value of a
 *  repeated name (the photo-delete form's checkboxes share one
 *  name). Order of appearance is preserved per name. */
fun parseFormMultiUrlEncoded(body: String): Map<String, List<String>> {
    val out = LinkedHashMap<String, MutableList<String>>()
    if (body.isNotEmpty()) {
        for (pair in body.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val name: String
            val value: String
            if (eq < 0) {
                name = formDecode(pair)
                value = ""
            } else {
                name = formDecode(pair.substring(0, eq))
                value = formDecode(pair.substring(eq + 1))
            }
            out.getOrPut(name) { mutableListOf() } += value
        }
    }
    return out
}

/** Constant-time string comparison for PINs and tokens. */
internal fun tokensEqual(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/** Japanese explanation of an ICS policy rejection, for display
 *  on the web form (the same wording as the settings dialog). */
fun icsRejectMessage(reason: IcsUrlReject): String = when (reason) {
    IcsUrlReject.NOT_HTTPS -> "https のアドレスだけ使えます"
    IcsUrlReject.HAS_USER_INFO -> "認証情報を含むアドレスは使えません"
    IcsUrlReject.MALFORMED -> "アドレスの形式が正しくありません"
    IcsUrlReject.NON_PUBLIC_HOST -> "プライベートなアドレスは使えません"
    IcsUrlReject.TOO_MANY_LINES -> "最大 ${IcsFeedPolicy.MAX_URL_LINES} 件までです"
    IcsUrlReject.LINE_TOO_LONG -> "1件は ${IcsFeedPolicy.MAX_URL_LINE_CHARS} 文字までです"
    IcsUrlReject.TOTAL_TOO_LONG -> "合計 ${IcsFeedPolicy.MAX_URL_TOTAL_CHARS} 文字までです"
}

/**
 * Picks the device's LAN IPv4 address from (interface name,
 * address) candidates: a wlan interface wins, loopback and
 * public addresses are never used (the page is LAN-only).
 */
fun pickLanIpv4(candidates: List<Pair<String, String>>): String? {
    val usable = candidates.filter { (_, addr) ->
        val bytes = ipv4LiteralBytes(addr) ?: return@filter false
        !isPublicIpBytes(bytes) && !addr.startsWith("127.") && addr != "0.0.0.0"
    }
    return usable.firstOrNull { (name, _) -> name.startsWith("wlan") }?.second
        ?: usable.firstOrNull()?.second
}

/** One web setup session: PIN, form token, expiry, attempt and
 *  lifecycle state. Created by the runtime when the user opens
 *  the Web設定ページ on the device. */
class WebSetupSession private constructor(
    val pin: String,
    val formToken: String,
    val expiresAtMs: Long,
    /** Random per-session token for the detection-log
     *  download URL (…/detection-log?t=…). The device screen
     *  shows it as a QR code, so a phone can fetch the log
     *  with that one scan — no PIN round-trip. It authorizes
     *  nothing else (no settings access), travels only on
     *  the LAN, and dies with the session. */
    val downloadToken: String,
) {
    var pinAttempts: Int = 0
        private set
    var authenticated: Boolean = false
        private set
    var saveToken: String? = null
        private set
    var closed: Boolean = false
        private set
    var closeReason: String = ""
        private set
    var savedFeedCount: Int = -1
        private set

    /** Extended expiry once photo work has begun (see
     *  [extendForPhotoWork]); 0 while never extended. */
    var extendedExpiresAtMs: Long = 0L
        private set

    /** The expiry that actually applies: the plain one, or the
     *  photo-work extension when it reaches further. */
    val effectiveExpiresAtMs: Long
        get() = maxOf(expiresAtMs, extendedExpiresAtMs)

    /** Destination values carried in by a value-filled link
     *  (GET /?dest_id=...&dest_label=...), stashed before PIN
     *  authentication and prefilled into the destination form
     *  after it. They are never applied on their own — saving
     *  still needs the authenticated form's explicit POST — and
     *  they are never logged. */
    var pendingDestId: String? = null
    var pendingDestLabel: String? = null

    /** Extends the session for photo work: from the first
     *  photo operation on, the session may run until
     *  [WebSetupPolicy.PHOTO_SESSION_MS] past [nowMs] (never
     *  shorter than the expiry already in effect). */
    fun extendForPhotoWork(nowMs: Long) {
        val target = nowMs + WebSetupPolicy.PHOTO_SESSION_MS
        if (target > extendedExpiresAtMs) extendedExpiresAtMs = target
    }

    fun recordPinFailure(): Int {
        pinAttempts++
        return pinAttempts
    }

    fun markAuthenticated(newSaveToken: String) {
        authenticated = true
        saveToken = newSaveToken
    }

    fun rotateSaveToken(newSaveToken: String) {
        saveToken = newSaveToken
    }

    fun markSaved(feedCount: Int) {
        savedFeedCount = feedCount
        close("saved")
    }

    fun close(reason: String) {
        if (!closed) {
            closed = true
            closeReason = reason
        }
    }

    companion object {
        private val random = SecureRandom()

        internal fun randomToken(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        fun create(nowMs: Long, ttlMs: Long = WebSetupPolicy.SESSION_MS): WebSetupSession =
            WebSetupSession(
                pin = "%06d".format(random.nextInt(1_000_000)),
                formToken = randomToken(),
                expiresAtMs = nowMs + ttlMs,
                downloadToken = randomToken(),
            )

        /** For tests: a session with a known PIN and token. */
        fun forTest(
            pin: String,
            formToken: String,
            expiresAtMs: Long,
            downloadToken: String = "testdownloadtoken",
        ): WebSetupSession =
            WebSetupSession(pin, formToken, expiresAtMs, downloadToken)
    }
}

/** A response produced by WebSetupCore: HTTP status + body.
 *  HTML pages use the defaults; the detection-log download
 *  overrides [contentType] and [contentDisposition] so the
 *  browser saves the text as a file. The socket layer adds
 *  the transport and security headers. */
data class WebHttpResponse(
    val status: Int,
    val reason: String,
    val html: String,
    val contentType: String = "text/html; charset=utf-8",
    val contentDisposition: String? = null,
)

/** What the edit page shows about the destination setting: the
 *  selected entry's label (null = main chat) and the saved
 *  (id, label) entries to pick from. IDs appear only inside the
 *  authenticated page, like the ICS addresses. */
data class DestinationView(
    val selectedLabel: String? = null,
    val entries: List<Pair<String, String>> = emptyList(),
)

/** What the edit page shows about the slideshow: the photo
 *  count, the stored total, and each photo's stored size (the
 *  list is numbered — file names are never shown). */
data class SlideshowView(
    val sizesBytes: List<Long> = emptyList(),
    val pinnedIndex: Int = -1,
    /** Base64 JPEG thumbnails aligned with [sizesBytes]
     *  (null where one could not be made). Shown only on the
     *  PIN-authenticated edit page. */
    val thumbnailsBase64: List<String?> = emptyList(),
    /** Current switch interval in seconds. */
    val intervalSec: Int = SlideshowPolicy.DEFAULT_INTERVAL_SEC,
) {
    val count: Int get() = sizesBytes.size
    val totalBytes: Long get() = sizesBytes.sum()
}

/** User-facing message for a photo intake outcome. */
fun slideAddMessage(result: SlideAddResult): String = when (result) {
    SlideAddResult.OK -> "写真を追加しました"
    SlideAddResult.BAD_FORMAT -> "JPEGまたはPNGの画像を選んでください"
    SlideAddResult.PORTRAIT -> "縦長の写真は登録できません（横長の写真を選んでください）"
    SlideAddResult.TOO_MANY -> "写真は最大${SlideshowPolicy.MAX_PHOTOS}枚までです"
    SlideAddResult.TOTAL_TOO_LARGE -> "容量の上限（合計30MB）に達しています"
    SlideAddResult.DECODE_FAILED -> "画像を読み込めませんでした"
}

/** layout28: camera / security settings shown on the edit
 *  page — three independent quality systems (normal snapshot,
 *  remote capture, security burst) plus the burst and
 *  security-mode numbers. Intervals are tenths of a second. */
data class CameraSettingsView(
    val photoQuality: PhotoQuality = PhotoQuality.MAX,
    val remotePhotoQuality: PhotoQuality = PhotoQuality.HIGH,
    val remoteBurstCount: Int = 5,
    val remoteBurstIntervalTenths: Int = 20,
    val burstPhotoQuality: PhotoQuality = PhotoQuality.MEDIUM,
    val burstCount: Int = 5,
    val burstIntervalTenths: Int = 20,
    val securityStartDelayMin: Int = 5,
    val securityAlarmEnabled: Boolean = true,
    val securitySensitivity: Int = 5,
    val securityCooldownSec: Int = 60,
    val securityDailyLimit: Int = 100,
    /** layout34: read the reply to a normal snapshot photo
     *  aloud on the device (speech.say). */
    val photoReplySpeechEnabled: Boolean = true,
)

/** layout33: night-mode auto schedule shown on the edit page.
 *  Times are minutes of day; the window may wrap midnight. */
data class NightSettingsView(
    val scheduleEnabled: Boolean = false,
    val startMin: Int = 23 * 60,
    val endMin: Int = 7 * 60,
    val nightEnabled: Boolean = false,
)

/**
 * The pure request handler of the web setup page. [saveUrls]
 * persists a validated address list (the runtime's setter,
 * which re-validates); [currentUrlsText] supplies the stored
 * addresses for the post-authentication editor.
 *
 * The destination and slideshow callbacks follow the same
 * shape: reads supply display data only, writes go through the
 * runtime's validated setters, and photo bytes are handed over
 * without ever being reflected into a page or a log.
 *
 * Saving the ICS addresses closes the session (the original
 * one-shot flow). Destination and photo operations instead
 * return to the edit page with a notice, because they are
 * normally done several at a time; the session still ends by
 * expiry, and photo work extends that expiry once (see
 * WebSetupPolicy.PHOTO_SESSION_MS).
 */
class WebSetupCore(
    val session: WebSetupSession,
    private val nowMs: () -> Long,
    private val currentUrlsText: () -> String,
    private val saveUrls: (String) -> Boolean,
    private val newToken: () -> String = { WebSetupSession.randomToken() },
    private val currentDestination: () -> DestinationView = { DestinationView() },
    private val saveDestination: (String, String) -> Boolean = { _, _ -> false },
    private val generateDestination: (String) -> Boolean = { false },
    private val clearDestination: () -> Unit = {},
    private val slideshowInfo: () -> SlideshowView = { SlideshowView() },
    private val addPhoto: (ByteArray, CropAnchor) -> SlideAddResult = { _, _ -> SlideAddResult.BAD_FORMAT },
    private val deletePhotos: (List<Int>) -> Unit = {},
    private val pinPhoto: (Int?) -> Unit = {},
    private val setSlideshowInterval: (Int) -> Boolean = { false },
    /** layout28: current camera / security settings for the
     *  edit page's camera section. */
    private val cameraSettingsInfo: () -> CameraSettingsView = { CameraSettingsView() },
    /** layout28: applies the whole camera settings form
     *  (already range-validated here; the runtime clamps
     *  again in its setters). */
    private val applyCameraSettings: (CameraSettingsView) -> Boolean = { false },
    /** layout33: current night-mode schedule for the edit page. */
    private val nightSettingsInfo: () -> NightSettingsView = { NightSettingsView() },
    /** layout33: applies the night schedule form. */
    private val applyNightSettings: (NightSettingsView) -> Boolean = { false },
    private val detectionLogText: () -> String = { "" },
) {
    val expiresAtMs: Long get() = session.effectiveExpiresAtMs

    fun handle(
        method: String,
        path: String,
        form: Map<String, String>,
        multiForm: Map<String, List<String>> = emptyMap(),
    ): WebHttpResponse {
        if (session.closed) {
            return page(410, "Gone", noticePage("この設定ページは終了しました", "端末の設定画面から開き直してください。"))
        }
        if (nowMs() >= session.effectiveExpiresAtMs) {
            session.close("expired")
            return page(410, "Gone", noticePage("制限時間が過ぎました", "端末の設定画面から開き直してください。"))
        }
        return when {
            method == "GET" && path == "/" ->
                if (session.authenticated) {
                    page(200, "OK", editPage(error = null, prefill = currentUrlsText()))
                } else {
                    page(200, "OK", pinPage(error = null))
                }
            method == "GET" && path == "/detection-log" -> handleDetectionLogDownload(form)
            method == "POST" && path == "/auth" -> handleAuth(form)
            method == "POST" && path == "/save" -> handleSave(form)
            method == "POST" && path == "/save-dest" -> handleSaveDestination(form)
            method == "POST" && path == "/background-delete" -> handleDeletePhotos(form, multiForm)
            method == "POST" && path == "/background-pin" -> handlePinPhoto(form)
            method == "POST" && path == "/background-interval" -> handleSlideshowInterval(form)
            method == "POST" && path == "/camera-quality" -> handleCameraQuality(form)
            method == "POST" && path == "/night-schedule" -> handleNightSchedule(form)
            method == "GET" || method == "POST" ->
                page(404, "Not Found", noticePage("ページがありません", ""))
            else ->
                page(405, "Method Not Allowed", noticePage("この方法は使えません", ""))
        }
    }

    /**
     * Stashes destination values carried by a value-filled link
     * (GET /?dest_id=...&dest_label=...) for the destination
     * form's prefill. Called by the server for GET requests
     * before [handle]. Values are length-capped here and fully
     * validated only when the form is saved; nothing is applied
     * (or logged) at this point.
     */
    fun noteLinkPrefill(query: Map<String, String>) {
        if (session.closed) return
        query["dest_id"]?.take(DestinationPolicy.MAX_ID_CHARS + 32)
            ?.let { session.pendingDestId = it }
        query["dest_label"]?.take(DestinationPolicy.MAX_LABEL_CHARS + 32)
            ?.let { session.pendingDestLabel = it }
    }

    /**
     * The photo upload route (POST /background, multipart). The
     * socket layer routes here instead of [handle] because the
     * body is binary. The same gates apply: open session,
     * PIN-authenticated, and the form's single-use save token
     * travels as a multipart field.
     */
    fun handleUpload(contentType: String?, body: ByteArray): WebHttpResponse {
        if (session.closed) {
            return page(410, "Gone", noticePage("この設定ページは終了しました", "端末の設定画面から開き直してください。"))
        }
        if (nowMs() >= session.effectiveExpiresAtMs) {
            session.close("expired")
            return page(410, "Gone", noticePage("制限時間が過ぎました", "端末の設定画面から開き直してください。"))
        }
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        val boundary = multipartBoundary(contentType)
            ?: return page(400, "Bad Request", noticePage("フォームが無効です", "開き直してください。"))
        val parts = parseMultipartForm(body, boundary)
        val token = parts["token"]?.text() ?: ""
        val expected = session.saveToken
        if (expected == null || !tokensEqual(token, expected)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        // Photo work has begun: the session may now run up to
        // the photo-work limit (see WebSetupPolicy).
        session.extendForPhotoWork(nowMs())
        val photo = parts["photo"]
        if (photo == null || photo.bytes.isEmpty()) {
            return page(200, "OK", editPage(error = "写真が選ばれていません", prefill = currentUrlsText()))
        }
        if (photo.bytes.size > SlideshowPolicy.MAX_UPLOAD_BYTES) {
            return page(
                200, "OK",
                editPage(error = "写真が大きすぎます（1枚10MBまで）", prefill = currentUrlsText()),
            )
        }
        val anchor = CropAnchor.parse(parts["anchor"]?.text())
        val result = addPhoto(photo.bytes, anchor)
        return if (result == SlideAddResult.OK) {
            page(200, "OK", editPage(error = null, notice = slideAddMessage(result), prefill = currentUrlsText()))
        } else {
            page(200, "OK", editPage(error = slideAddMessage(result), prefill = currentUrlsText()))
        }
    }

    /**
     * The detection-log download (GET /detection-log). Two
     * ways in, both inside this session: the PIN-authenticated
     * edit page links here directly, and the QR code on the
     * device screen carries the session's download token as
     * ?t=… so one scan completes the download. The token
     * authorizes only this download. The body is the raw log
     * text (oldest first), served as an attachment.
     * [form] carries the query parameters for GET requests.
     */
    private fun handleDetectionLogDownload(form: Map<String, String>): WebHttpResponse {
        val tokenOk = tokensEqual(form["t"] ?: "", session.downloadToken)
        if (!session.authenticated && !tokenOk) {
            return page(
                403, "Forbidden",
                noticePage(
                    "ダウンロードできません",
                    "端末の画面に表示される検知ログ用QRコードを読み取るか、先にPINを入力してください。",
                ),
            )
        }
        return WebHttpResponse(
            status = 200,
            reason = "OK",
            html = detectionLogText(),
            contentType = "text/plain; charset=utf-8",
            contentDisposition = "attachment; filename=\"echomuse-detection-log.txt\"",
        )
    }

    private fun checkSaveToken(form: Map<String, String>): Boolean {
        val expected = session.saveToken
        val token = form["token"] ?: ""
        return expected != null && tokensEqual(token, expected)
    }

    private fun handleSaveDestination(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        val notice: String = when (form["action"]) {
            "save" -> {
                val id = form["dest_id"] ?: ""
                val label = form["dest_label"] ?: ""
                if (saveDestination(id, label)) {
                    session.pendingDestId = null
                    session.pendingDestLabel = null
                    "宛先を保存しました"
                } else {
                    return page(
                        200, "OK",
                        editPage(error = "宛先を保存できませんでした（IDと名前を確認してください）", prefill = currentUrlsText()),
                    )
                }
            }
            "pick" -> {
                val id = form["pick_id"] ?: ""
                val entry = currentDestination().entries.firstOrNull { it.first == id }
                if (entry != null && saveDestination(entry.first, entry.second)) {
                    session.pendingDestId = null
                    session.pendingDestLabel = null
                    "宛先を「${entry.second}」に切り替えました"
                } else {
                    return page(
                        200, "OK",
                        editPage(error = "宛先を切り替えできませんでした", prefill = currentUrlsText()),
                    )
                }
            }
            "generate" -> {
                val label = form["gen_label"] ?: ""
                if (generateDestination(label)) {
                    "新しい宛先を作成しました"
                } else {
                    return page(
                        200, "OK",
                        editPage(error = "新しい宛先を作成できませんでした（名前を確認してください）", prefill = currentUrlsText()),
                    )
                }
            }
            "clear" -> {
                clearDestination()
                "宛先をメインに戻しました"
            }
            else -> return page(400, "Bad Request", noticePage("フォームが無効です", "開き直してください。"))
        }
        return page(200, "OK", editPage(error = null, notice = notice, prefill = currentUrlsText()))
    }

    private fun handleDeletePhotos(
        form: Map<String, String>,
        multiForm: Map<String, List<String>>,
    ): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        session.extendForPhotoWork(nowMs())
        val indices = multiForm["del"].orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .distinct()
        if (indices.isEmpty()) {
            return page(
                200, "OK",
                editPage(error = "削除する写真が選ばれていません", prefill = currentUrlsText()),
            )
        }
        deletePhotos(indices)
        return page(
            200, "OK",
            editPage(error = null, notice = "写真を ${indices.size} 枚削除しました", prefill = currentUrlsText()),
        )
    }

    private fun handlePinPhoto(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        session.extendForPhotoWork(nowMs())
        val raw = form["pin_index"] ?: ""
        val notice = if (raw == "none") {
            pinPhoto(null)
            "固定を解除しました（スライドショーに戻ります）"
        } else {
            val index = raw.toIntOrNull()
            if (index == null) {
                return page(400, "Bad Request", noticePage("フォームが無効です", "開き直してください。"))
            }
            pinPhoto(index)
            "写真 ${index + 1} を固定しました"
        }
        return page(200, "OK", editPage(error = null, notice = notice, prefill = currentUrlsText()))
    }

    private fun handleSlideshowInterval(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        session.extendForPhotoWork(nowMs())
        val sec = form["interval_sec"]?.toIntOrNull()
        if (sec == null || sec !in SlideshowPolicy.INTERVAL_CHOICES_SEC ||
            !setSlideshowInterval(sec)
        ) {
            return page(
                200, "OK",
                editPage(error = "切り替え間隔を設定できませんでした", prefill = currentUrlsText()),
            )
        }
        return page(
            200, "OK",
            editPage(
                error = null,
                notice = "切り替え間隔を${intervalLabel(sec)}にしました",
                prefill = currentUrlsText(),
            ),
        )
    }

    /** layout28: the camera / security settings form — three
     *  independent quality systems plus burst counts,
     *  intervals and the security-mode numbers. Every value
     *  is range-checked here; anything invalid rejects the
     *  whole form without touching the stored settings. */
    private fun handleCameraQuality(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        fun quality(name: String): PhotoQuality? =
            PhotoQuality.entries.firstOrNull { it.name == form[name] }
        fun intIn(name: String, range: IntRange): Int? =
            form[name]?.toIntOrNull()?.takeIf { it in range }
        fun intervalTenths(name: String): Int? {
            val sec = form[name]?.toDoubleOrNull() ?: return null
            val tenths = kotlin.math.round(sec * 10).toInt()
            return tenths.takeIf { it in 5..100 }
        }
        val photo = quality("photo_quality")
        val remote = quality("remote_quality")
        val burst = quality("burst_quality")
        val remoteCount = intIn("remote_count", 1..20)
        val remoteInterval = intervalTenths("remote_interval")
        val burstCount = intIn("burst_count", 1..20)
        val burstInterval = intervalTenths("burst_interval")
        val delayMin = intIn("security_delay_min", 0..10)
        val sensitivity = intIn("security_sensitivity", 1..10)
        val cooldown = intIn("security_cooldown_sec", 10..600)
        val dailyLimit = intIn("security_daily_limit", 10..500)
        if (photo == null || remote == null || burst == null ||
            remoteCount == null || remoteInterval == null ||
            burstCount == null || burstInterval == null ||
            delayMin == null || sensitivity == null ||
            cooldown == null || dailyLimit == null
        ) {
            return page(
                200, "OK",
                editPage(error = "カメラ設定の値が範囲外です", prefill = currentUrlsText()),
            )
        }
        val view = CameraSettingsView(
            photoQuality = photo,
            remotePhotoQuality = remote,
            remoteBurstCount = remoteCount,
            remoteBurstIntervalTenths = remoteInterval,
            burstPhotoQuality = burst,
            burstCount = burstCount,
            burstIntervalTenths = burstInterval,
            securityStartDelayMin = delayMin,
            securityAlarmEnabled = form["security_alarm"] == "on",
            securitySensitivity = sensitivity,
            securityCooldownSec = cooldown,
            securityDailyLimit = dailyLimit,
            photoReplySpeechEnabled = form["photo_reply_speech"] == "on",
        )
        if (!applyCameraSettings(view)) {
            return page(
                200, "OK",
                editPage(error = "カメラ設定を保存できませんでした", prefill = currentUrlsText()),
            )
        }
        return page(
            200, "OK",
            editPage(
                error = null,
                notice = "カメラ・防犯の設定を保存しました",
                prefill = currentUrlsText(),
            ),
        )
    }

    /** layout33: night-mode auto schedule form. Times come
     *  from <input type="time"> ("HH:MM"); invalid values
     *  reject the whole form. */
    private fun handleNightSchedule(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        if (!checkSaveToken(form)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        fun parseTime(name: String): Int? {
            val raw = form[name]?.trim() ?: return null
            val m = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(raw) ?: return null
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            if (h !in 0..23 || min !in 0..59) return null
            return h * 60 + min
        }
        val start = parseTime("night_start")
        val end = parseTime("night_end")
        if (start == null || end == null) {
            return page(
                200, "OK",
                editPage(error = "夜間モードの時刻が不正です", prefill = currentUrlsText()),
            )
        }
        val view = NightSettingsView(
            scheduleEnabled = form["night_schedule"] == "on",
            startMin = start,
            endMin = end,
        )
        if (!applyNightSettings(view)) {
            return page(
                200, "OK",
                editPage(error = "夜間モードの設定を保存できませんでした", prefill = currentUrlsText()),
            )
        }
        return page(
            200, "OK",
            editPage(
                error = null,
                notice = "夜間モードの自動切替を保存しました",
                prefill = currentUrlsText(),
            ),
        )
    }

    private fun handleAuth(form: Map<String, String>): WebHttpResponse {
        val token = form["token"] ?: ""
        if (!tokensEqual(token, session.formToken)) {
            // The form did not come from the page we served (or is
            // stale). The PIN is not even evaluated without it.
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        val pin = form["pin"] ?: ""
        if (!tokensEqual(pin, session.pin)) {
            val attempts = session.recordPinFailure()
            if (attempts >= WebSetupPolicy.MAX_PIN_ATTEMPTS) {
                session.close("attempts")
                return page(
                    403, "Forbidden",
                    noticePage("PINの試行回数の上限に達しました", "端末の設定画面から開き直してください。"),
                )
            }
            val left = WebSetupPolicy.MAX_PIN_ATTEMPTS - attempts
            return page(200, "OK", pinPage(error = "PINが違います（あと${left}回）"))
        }
        session.markAuthenticated(newToken())
        return page(200, "OK", editPage(error = null, prefill = currentUrlsText()))
    }

    private fun handleSave(form: Map<String, String>): WebHttpResponse {
        if (!session.authenticated) {
            return page(403, "Forbidden", noticePage("先にPINを入力してください", ""))
        }
        val expected = session.saveToken
        val token = form["token"] ?: ""
        if (expected == null || !tokensEqual(token, expected)) {
            return page(403, "Forbidden", noticePage("フォームが無効です", "開き直してください。"))
        }
        val text = form["urls"] ?: ""
        return when (val v = validateCalendarUrlsText(text)) {
            is IcsUrlsValidation.Ng ->
                page(200, "OK", editPage(error = icsRejectMessage(v.reason), prefill = text))
            is IcsUrlsValidation.Ok -> {
                if (saveUrls(text)) {
                    session.markSaved(v.urls.size)
                    page(
                        200, "OK",
                        noticePage("保存しました", "予定カレンダーのアドレスを ${v.urls.size} 件に更新しました。このページは閉じられます。"),
                    )
                } else {
                    page(200, "OK", editPage(error = "保存できませんでした", prefill = text))
                }
            }
        }
    }

    /** Renders the edit page with a fresh single-use save token.
     *  Every form on the page carries that one token; whichever
     *  form is submitted consumes it, and the re-rendered page
     *  issues the next one. */
    private fun editPage(error: String?, prefill: String, notice: String? = null): String {
        val token = newToken()
        session.rotateSaveToken(token)
        val tok = escapeHtml(token)
        val dest = currentDestination()
        val currentDestLabel = dest.selectedLabel ?: DestinationPolicy.mainLabel()
        // Prefill priority: values from a value-filled link win
        // over the stored ones, so the link flow lands on a form
        // that only needs the save button.
        val destIdValue = session.pendingDestId ?: dest.entries
            .firstOrNull { it.second == dest.selectedLabel }?.first ?: ""
        val destLabelValue = session.pendingDestLabel ?: dest.selectedLabel ?: ""
        val pickOptions = dest.entries.joinToString("") { (id, label) ->
            "<option value=\"${escapeHtml(id)}\">${escapeHtml(label)}</option>"
        }
        val pickForm = if (dest.entries.isEmpty()) {
            ""
        } else {
            """
            <p>登録済みの宛先から選ぶ：
            <select name="pick_id">$pickOptions</select>
            <button type="submit" name="action" value="pick">切り替える</button></p>
            """.trimIndent()
        }
        val show = slideshowInfo()
        val intervalOptions = SlideshowPolicy.INTERVAL_CHOICES_SEC.joinToString("") { sec ->
            val sel = if (sec == show.intervalSec) " selected" else ""
            "<option value=\"$sec\"$sel>${intervalLabel(sec)}</option>"
        }
        val cam = cameraSettingsInfo()
        fun qualityOptions(current: PhotoQuality): String =
            PhotoQuality.entries.joinToString("") { q ->
                val sel = if (q == current) " selected" else ""
                "<option value=\"${q.name}\"$sel>${q.label}（${q.detail}）</option>"
            }
        fun intervalText(tenths: Int): String = "${tenths / 10}.${tenths % 10}"
        val alarmChecked = if (cam.securityAlarmEnabled) " checked" else ""
        val speechChecked = if (cam.photoReplySpeechEnabled) " checked" else ""
        val cameraQualityForm = """
            <form method="post" action="/camera-quality">
            <input type="hidden" name="token" value="$tok">
            <p><strong>通常撮影</strong>（その場で「撮って」）<br>
            画質：<select name="photo_quality">${qualityOptions(cam.photoQuality)}</select><br>
            <label><input name="photo_reply_speech" type="checkbox" value="on"$speechChecked> 写真の返事をMuseの声で端末再生する（通常撮影のみ。防犯連写・遠隔撮影の返事は読み上げません）</label></p>
            <p><strong>遠隔撮影</strong>（メインのスマホからの指示用）<br>
            画質：<select name="remote_quality">${qualityOptions(cam.remotePhotoQuality)}</select><br>
            連写枚数：<input name="remote_count" type="number" min="1" max="20" value="${cam.remoteBurstCount}" size="4"> 枚
            間隔：<input name="remote_interval" type="number" min="0.5" max="10" step="0.5" value="${intervalText(cam.remoteBurstIntervalTenths)}" size="4"> 秒</p>
            <p><strong>防犯モード連写</strong><br>
            画質：<select name="burst_quality">${qualityOptions(cam.burstPhotoQuality)}</select><br>
            連写枚数：<input name="burst_count" type="number" min="1" max="20" value="${cam.burstCount}" size="4"> 枚
            間隔：<input name="burst_interval" type="number" min="0.5" max="10" step="0.5" value="${intervalText(cam.burstIntervalTenths)}" size="4"> 秒</p>
            <p><strong>防犯モード</strong><br>
            開始までの待ち時間：<input name="security_delay_min" type="number" min="0" max="10" value="${cam.securityStartDelayMin}" size="4"> 分（0で即開始）<br>
            <label><input name="security_alarm" type="checkbox" value="on"$alarmChecked> 警報音声（連写中に「写真を撮影しています」と繰り返す。オフで静かに送信のみ）</label><br>
            検知感度：<input name="security_sensitivity" type="number" min="1" max="10" value="${cam.securitySensitivity}" size="4">（1〜10、大きいほど敏感）<br>
            検知クールダウン：<input name="security_cooldown_sec" type="number" min="10" max="600" step="10" value="${cam.securityCooldownSec}" size="5"> 秒<br>
            1日の送信上限：<input name="security_daily_limit" type="number" min="10" max="500" step="10" value="${cam.securityDailyLimit}" size="5"> 枚</p>
            <p><button type="submit">カメラ・防犯の設定を保存</button></p>
            </form>
            """.trimIndent()
        val night = nightSettingsInfo()
        fun nightTimeText(minutes: Int) = "%02d:%02d".format(minutes / 60, minutes % 60)
        val nightChecked = if (night.scheduleEnabled) " checked" else ""
        val nightForm = """
            <form method="post" action="/night-schedule">
            <input type="hidden" name="token" value="$tok">
            <p>現在：<strong>${if (night.nightEnabled) "夜間モードON" else "夜間モードOFF"}</strong></p>
            <p><label><input name="night_schedule" type="checkbox" value="on"$nightChecked> 時刻で自動切替する</label><br>
            開始時刻：<input name="night_start" type="time" value="${nightTimeText(night.startMin)}">
            終了時刻：<input name="night_end" type="time" value="${nightTimeText(night.endMin)}"></p>
            <p>開始時刻に夜間モードをオン、終了時刻にオフにします（日をまたぐ設定も可）。手動で切り替えた場合は、次回の自動切替時刻までその状態が優先されます。</p>
            <p><button type="submit">夜間モードの設定を保存</button></p>
            </form>
            """.trimIndent()
        val intervalForm = """
            <form method="post" action="/background-interval">
            <input type="hidden" name="token" value="$tok">
            <p>切り替え間隔：
            <select name="interval_sec">$intervalOptions</select>
            <button type="submit">間隔を設定</button></p>
            </form>
            """.trimIndent()
        val photoRows = show.sizesBytes.mapIndexed { i, bytes ->
            val kb = (bytes + 1023) / 1024
            val pinMark = if (i == show.pinnedIndex) "（固定中）" else ""
            val thumb = show.thumbnailsBase64.getOrNull(i)
            val img = if (thumb.isNullOrEmpty()) {
                ""
            } else {
                "<img src=\"data:image/jpeg;base64,$thumb\" alt=\"写真 ${i + 1}\" " +
                    "style=\"width:160px;max-width:100%;border-radius:8px;display:block;margin:0.3em 0\">"
            }
            """
            <div style="display:inline-block;vertical-align:top;margin:0 0.8em 1em 0;width:170px">
            $img
            <label><input type="checkbox" name="del" value="$i"> 写真 ${i + 1}（${kb} KB）$pinMark</label><br>
            <button type="submit" form="pinf" name="pin_index" value="$i">この写真に固定</button>
            </div>
            """.trimIndent()
        }.joinToString("\n")
        val photoSection = if (show.count == 0) {
            "<p>写真はまだ登録されていません。</p>"
        } else {
            """
            <p>登録済み ${show.count} 枚（合計 ${(show.totalBytes + 1023) / 1024} KB、上限 ${SlideshowPolicy.MAX_PHOTOS} 枚・合計30MB）。固定中の写真はスライドショーを止めて表示し続けます。</p>
            <form method="post" action="/background-delete">
            <input type="hidden" name="token" value="$tok">
            $photoRows
            <p><button type="submit">選択した写真を削除</button></p>
            </form>
            <form method="post" action="/background-pin" id="pinf">
            <input type="hidden" name="token" value="$tok">
            <p><button type="submit" name="pin_index" value="none">固定を解除（スライドショーに戻す）</button></p>
            </form>
            """.trimIndent()
        }
        return buildPage(
            "Web設定ページ",
            """
            ${error?.let { "<p class=\"err\">${escapeHtml(it)}</p>" } ?: ""}
            ${notice?.let { "<p><strong>${escapeHtml(it)}</strong></p>" } ?: ""}
            <h2>予定カレンダー (ICS) の設定</h2>
            <form method="post" action="/save">
            <input type="hidden" name="token" value="$tok">
            <p>表示したいカレンダーのICSアドレスを、1行に1つ貼ってください（httpsのみ、最大${IcsFeedPolicy.MAX_URL_LINES}件、1件${IcsFeedPolicy.MAX_URL_LINE_CHARS}文字・合計${IcsFeedPolicy.MAX_URL_TOTAL_CHARS}文字まで）。保存すると現在の登録は上書きされ、このページは閉じられます。</p>
            <textarea name="urls" rows="8" cols="60">${escapeHtml(prefill)}</textarea>
            <p><button type="submit">保存する</button></p>
            </form>
            <h2>宛先チャットの設定</h2>
            <p>現在の宛先：<strong>${escapeHtml(currentDestLabel)}</strong>（未設定のときはメインチャット）。通話の宛先にするチャットのIDと名前を保存します。IDは端末の中だけに保存されます。</p>
            <form method="post" action="/save-dest">
            <input type="hidden" name="token" value="$tok">
            <p>名前：<input name="dest_label" type="text" value="${escapeHtml(destLabelValue)}" maxlength="80" size="24"></p>
            <p>チャットID：<input name="dest_id" type="text" value="${escapeHtml(destIdValue)}" maxlength="160" size="36"></p>
            <p><button type="submit" name="action" value="save">この宛先を保存</button></p>
            $pickForm
            <p>新しい受付チャット用にIDを発行する：名前 <input name="gen_label" type="text" value="" maxlength="80" size="24">
            <button type="submit" name="action" value="generate">新しいIDを作成</button></p>
            <p><button type="submit" name="action" value="clear">宛先をメインに戻す</button></p>
            </form>
            <h2>待受の背景写真</h2>
            <form method="post" action="/background" enctype="multipart/form-data">
            <input type="hidden" name="token" value="$tok">
            <p>写真を追加します（JPEG／PNG、横長のみ、1枚10MBまで）。画面の比率に合わせて切り取り、最大辺${SlideshowPolicy.MAX_EDGE_PX}pxに縮小して端末内にだけ保存します（元の画像は保存しません）。</p>
            <p><input name="photo" type="file" accept="image/jpeg,image/png"></p>
            <p>切り取り位置：
            <label><input type="radio" name="anchor" value="center" checked> 中央</label>
            <label><input type="radio" name="anchor" value="top"> 上寄せ</label>
            <label><input type="radio" name="anchor" value="bottom"> 下寄せ</label></p>
            <p><button type="submit">写真を追加</button></p>
            </form>
            $intervalForm
            $photoSection
            <h2>カメラ・防犯の設定</h2>
            <p>インカメラの画質は、通常撮影・遠隔撮影・防犯モード連写でそれぞれ別に選べます。容量は目安です。</p>
            $cameraQualityForm
            <h2>夜間モードの自動切替</h2>
            $nightForm
            <h2>検知ログ</h2>
            <p>ウェイクワードの検知と通話の開始・終了を、端末内に常時記録しています（上限512KB、超えた分は古い順に消えます）。</p>
            <p><a href="/detection-log">検知ログをダウンロード（テキスト）</a></p>
            """.trimIndent(),
        )
    }

    private fun pinPage(error: String?): String = buildPage(
        "Web設定ページ",
        """
        ${error?.let { "<p class=\"err\">${escapeHtml(it)}</p>" } ?: ""}
        <form method="post" action="/auth">
        <input type="hidden" name="token" value="${escapeHtml(session.formToken)}">
        <p>端末の画面に表示されている6桁のPINを入力してください。</p>
        <p><input name="pin" type="text" inputmode="numeric" autocomplete="off" size="8" maxlength="6"></p>
        <p><button type="submit">次へ</button></p>
        </form>
        """.trimIndent(),
    )

    private fun noticePage(title: String, body: String): String =
        buildPage(title, "<p>${escapeHtml(body)}</p>")

    private fun buildPage(title: String, bodyHtml: String): String = """
        <!DOCTYPE html>
        <html lang="ja">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>${escapeHtml(title)}</title>
        <style>
        body { font-family: sans-serif; margin: 2em auto; max-width: 40em; padding: 0 1em; }
        textarea { width: 100%; box-sizing: border-box; }
        .err { color: #b00020; font-weight: bold; }
        button { font-size: 1.1em; padding: 0.4em 1.2em; }
        input { font-size: 1.2em; }
        </style>
        </head>
        <body>
        <h1>${escapeHtml(title)}</h1>
        $bodyHtml
        </body>
        </html>
    """.trimIndent()

    private fun page(status: Int, reason: String, html: String): WebHttpResponse =
        WebHttpResponse(status, reason, html)

    private fun intervalLabel(sec: Int): String = when {
        sec < 60 -> "${sec}秒"
        sec % 60 == 0 -> "${sec / 60}分"
        else -> "${sec}秒"
    }
}

/** The response head (status line + headers) for one response.
 *  Every response carries the same security headers: scripts
 *  and framing are forbidden, MIME sniffing is off, and nothing
 *  is cached. */
internal fun webResponseHead(
    status: Int,
    reason: String,
    bodyBytes: Int,
    contentType: String = "text/html; charset=utf-8",
    contentDisposition: String? = null,
): String = buildString {
    append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
    append("Content-Type: ").append(contentType).append("\r\n")
    if (contentDisposition != null) {
        append("Content-Disposition: ").append(contentDisposition).append("\r\n")
    }
    append("Content-Length: ").append(bodyBytes).append("\r\n")
    append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; img-src data:; form-action 'self'; base-uri 'none'; frame-ancestors 'none'\r\n")
    append("X-Content-Type-Options: nosniff\r\n")
    append("X-Frame-Options: DENY\r\n")
    append("Referrer-Policy: no-referrer\r\n")
    append("Cache-Control: no-store\r\n")
    append("Connection: close\r\n")
    append("\r\n")
}

/**
 * The socket shell around WebSetupCore: listens on the fixed
 * port until the session closes (saved / expired / attempts /
 * stopped) and serves one connection at a time. Only LAN
 * (non-public) source addresses are accepted. [onClosed] runs
 * once, on the server thread, with the session's close reason.
 */
class WebSetupServer(
    private val core: WebSetupCore,
    private val port: Int = WebSetupPolicy.PORT,
    private val onClosed: (String) -> Unit,
) {
    @Volatile
    private var running = false
    private var socket: ServerSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (thread != null) return
        running = true
        thread = Thread({ runLoop() }, "WebSetupServer").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun runLoop() {
        var reason = "stopped"
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            ss.soTimeout = 500
            socket = ss
            try {
                while (running && !core.session.closed &&
                    System.currentTimeMillis() < core.expiresAtMs
                ) {
                    val client = try {
                        ss.accept()
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: Exception) {
                        break
                    }
                    try {
                        handleClient(client)
                    } catch (e: Exception) {
                        // A broken client must not kill the session.
                    } finally {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } finally {
                try {
                    ss.close()
                } catch (_: Exception) {
                }
            }
            reason = core.session.closeReason.ifEmpty {
                if (System.currentTimeMillis() >= core.expiresAtMs) "expired" else "stopped"
            }
        } catch (e: Exception) {
            reason = "error"
        } finally {
            running = false
            socket = null
            onClosed(reason)
        }
    }

    private fun handleClient(client: java.net.Socket) {
        client.soTimeout = 10_000
        // LAN only: a public source address is never a legitimate
        // user of this page (the device sits behind the home NAT).
        val remote = client.inetAddress
        if (remote != null && isPublicInetAddress(remote)) return
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val request = readRequest(input) ?: return
        val response = when {
            request.method == "GET" -> {
                // A value-filled link may carry destination
                // values in the query; they are only stashed for
                // the form's prefill (never applied directly).
                // The query is also passed as the form map: the
                // detection-log download reads its ?t= token
                // from it.
                if (request.query.isNotEmpty()) core.noteLinkPrefill(request.query)
                core.handle(request.method, request.path, request.query)
            }
            request.method == "POST" && request.path == "/background" ->
                core.handleUpload(request.contentType, request.bodyBytes)
            request.method == "POST" -> core.handle(
                request.method,
                request.path,
                parseFormUrlEncoded(request.bodyText),
                parseFormMultiUrlEncoded(request.bodyText),
            )
            else -> core.handle(request.method, request.path, emptyMap())
        }
        writeResponse(output, response)
    }

    private data class RawRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val contentType: String?,
        val bodyBytes: ByteArray,
    ) {
        val bodyText: String get() = bodyBytes.toString(Charsets.UTF_8)
    }

    private fun readRequest(input: InputStream): RawRequest? {
        // Read the header block byte by byte up to CRLFCRLF.
        val header = ArrayList<Byte>()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (header.size < WebSetupPolicy.MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            header.add(b.toByte())
            matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
            if (matched == 4) break
        }
        if (matched != 4) return null
        val headerText = header.toByteArray().toString(Charsets.US_ASCII)
        val lines = headerText.split("\r\n")
        val requestParts = lines[0].split(' ')
        if (requestParts.size < 2) return null
        val method = requestParts[0].uppercase()
        val target = requestParts[1]
        val path = target.substringBefore('?')
        val query = if (target.contains('?')) {
            parseFormUrlEncoded(target.substringAfter('?'))
        } else {
            emptyMap()
        }
        var contentLength = 0
        var contentType: String? = null
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            when {
                name.equals("Content-Length", ignoreCase = true) ->
                    contentLength = value.toIntOrNull() ?: 0
                name.equals("Content-Type", ignoreCase = true) ->
                    contentType = value
            }
        }
        // The photo upload route gets the photo-sized cap; every
        // other route keeps the small form cap.
        val cap = if (method == "POST" && path == "/background") {
            WebSetupPolicy.MAX_PHOTO_REQUEST_BYTES
        } else {
            WebSetupPolicy.MAX_REQUEST_BYTES
        }
        if (contentLength < 0 || contentLength > cap) return null
        val bodyBytes = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(bodyBytes, read, contentLength - read)
            if (n < 0) return null
            read += n
        }
        return RawRequest(method, path, query, contentType, bodyBytes)
    }

    private fun writeResponse(output: OutputStream, response: WebHttpResponse) {
        val body = response.html.toByteArray(Charsets.UTF_8)
        output.write(
            webResponseHead(
                response.status, response.reason, body.size,
                contentType = response.contentType,
                contentDisposition = response.contentDisposition,
            ).toByteArray(Charsets.US_ASCII),
        )
        output.write(body)
        output.flush()
    }
}
