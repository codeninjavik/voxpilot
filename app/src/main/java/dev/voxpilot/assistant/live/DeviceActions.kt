package dev.voxpilot.assistant.live

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import dev.voxpilot.assistant.alarm.AlarmScheduler
import dev.voxpilot.assistant.service.AccessibilityHelperService
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The single place where a tool name from Gemini becomes a real Android action. Every handler
 * returns {"result": "..."} describing what REALLY happened, so VoxPilot only claims success when it
 * is true.
 */
object DeviceActions {
    private const val TAG = "DeviceActions"

    private fun res(result: String, vararg extra: Pair<String, Any?>) =
        JSONObject().put("result", result).also { o -> extra.forEach { (k, v) -> o.put(k, v) } }

    suspend fun execute(name: String, args: JSONObject, context: Context): JSONObject {
        Log.d(TAG, "-> $name ${if (name == "message_contact" || name == "type_text") "<redacted>" else args}")
        val out = try {
            when (name) {
                "open_app" -> openApp(context, args.optString("app_name"))
                "call_contact" -> callContact(context, args.optString("contact"))
                "call_control" -> callControl(context, args.optString("action"))
                "message_contact" -> messageContact(context, args.optString("contact"), args.optString("message"), args.optString("app", "whatsapp"))
                "whatsapp_call" -> whatsappCall(context, args.optString("contact"), args.optBoolean("video", false))
                "play_youtube" -> playYoutube(context, args.optString("query"))
                "play_spotify" -> playSpotify(context, args.optString("query"))
                "open_vision_mode" -> openVision(context)
                "close_vision_mode" -> closeVision(context)
                "media_control" -> mediaControl(context, args.optString("action"))
                "set_alarm" -> setAlarm(context, args)
                "cancel_alarm" -> cancelAlarm(context, args)
                "list_alarms" -> res("ok", "alarms" to listAlarmsText(context))
                "set_timer" -> setTimer(context, args.optInt("seconds", 0), args.optString("label"))
                "system_control" -> SystemControls.apply(context, args.optString("setting"), args.optString("value"))
                "get_device_status" -> SystemControls.status(context)
                "open_settings_page" -> SystemControls.openPage(context, args.optString("page"))
                "read_screen" -> readScreen()
                "tap_element" -> tapElement(args.optInt("number", -1))
                "tap_screen" -> tapScreen(args.optInt("x", -1), args.optInt("y", -1))
                "swipe_screen" -> swipeScreen(args.optString("direction", "up"))
                "wait" -> waitFor(args.optInt("seconds", 1))
                "tap_text" -> tapText(args.optString("text"))
                "type_text" -> typeText(args.optString("text"), args.optBoolean("submit", false))
                "scroll_screen" -> scrollScreen(args.optString("direction", "down"))
                "global_action" -> globalAction(args.optString("action"))
                else -> res("unknown_tool", "tool" to name)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "$name denied", e)
            res("permission_needed", "detail" to (e.message ?: ""))
        } catch (e: Exception) {
            Log.e(TAG, "$name failed", e)
            res("failed", "detail" to (e.message ?: e.javaClass.simpleName))
        }
        attachScreen(name, out)
        Log.d(TAG, "<- $name ${out.optString("result")}")
        return out
    }

    // ---------------------------------------------------------------------------------------
    // Launching
    // ---------------------------------------------------------------------------------------

    /**
     * Starts an activity from the background. Android 10+ blocks that for plain services, but an
     * enabled AccessibilityService is exempt, so it is preferred as the launching context.
     */
    fun launch(context: Context, intent: Intent): Boolean {
        val launcher: Context = AccessibilityHelperService.instance ?: context
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launcher.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launch failed: ${e.message}")
            false
        }
    }

    private fun a11y(): AccessibilityHelperService? = AccessibilityHelperService.instance

    /** Waits until the foreground window changed (an app/screen finished opening), or the timeout passes. */
    private suspend fun awaitWindowChange(stampBefore: Long, timeoutMs: Long = 3500) {
        val svc = a11y() ?: return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (svc.windowStamp == stampBefore && System.currentTimeMillis() < deadline) delay(80)
    }

    private fun hasPermission(context: Context, p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------------------------------
    // Apps / calls / messages
    // ---------------------------------------------------------------------------------------

    private suspend fun openApp(context: Context, requested: String): JSONObject {
        Apps.systemShortcut(requested)?.let { (label, intent) ->
            return if (launch(context, intent)) res("opened", "app_name" to label) else res("failed")
        }
        val pkg = Apps.find(context, requested) ?: return res(
            "not_found",
            "requested" to requested,
            "similar_installed_apps" to Apps.suggestions(context, requested).joinToString(", "),
            "note" to "Not installed under that name. Try one of the similar names, or find it on screen with the app drawer / search.",
        )
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return res("not_found", "requested" to requested)
        val before = a11y()?.windowStamp ?: 0L
        if (!launch(context, intent)) return res("failed")
        awaitWindowChange(before, 2500)
        return res("opened", "app_name" to Apps.labelOf(context, pkg))
    }

    private fun contactError(lookup: ContactLookup): JSONObject? = when (lookup) {
        is ContactLookup.NoPermission -> res("no_contacts_permission")
        is ContactLookup.NotFound -> res("contact_not_found", "requested" to lookup.name)
        is ContactLookup.Ambiguous -> res("contact_ambiguous", "matches" to lookup.names.joinToString(", "))
        is ContactLookup.Found -> null
    }

    private fun callContact(context: Context, requested: String): JSONObject {
        val lookup = Contacts.lookup(context, requested)
        contactError(lookup)?.let { return it }
        val match = (lookup as ContactLookup.Found).best
        val canCall = hasPermission(context, Manifest.permission.CALL_PHONE)
        val uri = Uri.parse("tel:${Uri.encode(match.dialable)}")
        val ok = launch(context, Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, uri))
        return when {
            !ok -> res("failed")
            canCall -> res("calling", "contact_name" to match.displayName)
            else -> res("dialer_opened_no_permission", "contact_name" to match.displayName)
        }
    }

    private fun callControl(context: Context, action: String): JSONObject {
        if (!hasPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)) return res("permission_needed", "permission" to "ANSWER_PHONE_CALLS")
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        return when (action.lowercase()) {
            "answer" -> { telecom.acceptRingingCall(); res("done") }
            "end", "reject", "cut", "disconnect" ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    res(if (telecom.endCall()) "done" else "no_active_call")
                } else res("not_supported_on_this_android")
            else -> res("invalid_action")
        }
    }

    /** wa.me wants the country code; a saved local number (98xxxxxxxx) doesn't have one. */
    private fun waNumber(context: Context, dialable: String): String {
        var n = dialable
        if (n.startsWith("+")) return n.drop(1)
        n = n.trimStart('0')
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val country = (tm?.simCountryIso?.takeIf { it.isNotBlank() } ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() } ?: "in").lowercase()
        return if (country == "in" && n.length == 10) "91$n" else n
    }

    private fun whatsappPackage(context: Context): String? =
        listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { Apps.isInstalled(context, it) }

    private suspend fun messageContact(context: Context, requested: String, message: String, app: String): JSONObject {
        if (message.isBlank()) return res("failed", "detail" to "empty message")
        val lookup = Contacts.lookup(context, requested)
        contactError(lookup)?.let { return it }
        val match = (lookup as ContactLookup.Found).best
        val whatsapp = !app.equals("sms", true)

        val intent = if (whatsapp) {
            val pkg = whatsappPackage(context) ?: return res("app_not_installed", "app" to "whatsapp")
            Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${waNumber(context, match.dialable)}?text=${Uri.encode(message)}")).setPackage(pkg)
        } else {
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${match.dialable}")).putExtra("sms_body", message)
        }
        if (!launch(context, intent)) return res("failed")

        val sent = tapSend(whatsapp)
        return res(if (sent) "sent" else "composer_opened_send_not_found", "contact_name" to match.displayName)
    }

    /** Polls for the composer's Send button and taps it. False if accessibility is off or it never appeared. */
    private suspend fun tapSend(whatsapp: Boolean): Boolean {
        val svc = a11y() ?: return false
        val pkgs = if (whatsapp) listOf("com.whatsapp", "com.whatsapp.w4b") else emptyList()
        val ids = if (whatsapp) listOf("send", "send_btn") else listOf("send_message_button_icon", "send_button")
        repeat(20) {
            delay(400)
            if (whatsapp && svc.clickByText("Continue to chat", exactOnly = true)) return@repeat
            if (svc.clickSendButton(pkgs, ids)) {
                delay(250)
                return true
            }
        }
        return false
    }

    private suspend fun whatsappCall(context: Context, requested: String, video: Boolean): JSONObject {
        val pkg = whatsappPackage(context) ?: return res("app_not_installed", "app" to "whatsapp")
        val lookup = Contacts.lookup(context, requested)
        contactError(lookup)?.let { return it }
        val match = (lookup as ContactLookup.Found).best

        // Fast path: WhatsApp registers a per-contact call row; opening it places the call directly.
        val dataId = Contacts.whatsappCallDataId(context, match.contactId, video)
        if (dataId != null) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.contacts/data/$dataId")).setPackage(pkg)
            if (launch(context, intent)) {
                // Some WhatsApp versions ask "Call <name>?" first.
                a11y()?.let { svc -> repeat(4) { delay(350); if (svc.clickByText("Call", exactOnly = true) || svc.clickByText("Video call", exactOnly = true)) return@let } }
                return res("calling", "contact_name" to match.displayName, "via" to "whatsapp")
            }
        }

        // Fallback: open the chat and tap the call icon.
        val svc = a11y() ?: return res("accessibility_not_enabled")
        val chat = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${waNumber(context, match.dialable)}")).setPackage(pkg)
        if (!launch(context, chat)) return res("failed")
        repeat(10) {
            delay(400)
            svc.clickByText("Continue to chat", exactOnly = true)
            if (svc.clickByText(if (video) "Video call" else "Voice call", exactOnly = true)) {
                delay(300)
                svc.clickByText("Call", exactOnly = true)
                return res("calling", "contact_name" to match.displayName, "via" to "whatsapp_chat")
            }
        }
        return res("call_button_not_found", "contact_name" to match.displayName)
    }

    // ---------------------------------------------------------------------------------------
    // Media
    // ---------------------------------------------------------------------------------------

    private suspend fun playYoutube(context: Context, query: String): JSONObject {
        if (query.isBlank()) return res("failed", "detail" to "empty query")
        val url = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, url)
        val yt = "com.google.android.youtube"
        val hasApp = Apps.isInstalled(context, yt)
        if (hasApp) intent.setPackage(yt)
        val before = a11y()?.windowStamp ?: 0L
        if (!launch(context, intent)) return res("failed")

        val svc = a11y() ?: return res(if (hasApp) "search_opened_accessibility_off" else "opened_in_browser",
            "note" to "Tell the user the results are open; to auto-play, VoxPilot's accessibility service must be ON.")
        if (!hasApp) return res("opened_in_browser")

        awaitWindowChange(before, 3000)
        // Result rows are announced as "<title> - ... - play video"; tap the first one.
        repeat(22) {
            delay(300)
            // Only act while YouTube really is in front - never tap inside some other app.
            if (svc.foregroundPackage() != yt) return@repeat
            if (svc.clickWhere { _, l -> l.contains("play video") }) {
                return if (awaitMediaPlaying(context, 6000)) res("playing", "query" to query)
                else res("play_not_confirmed", "query" to query,
                    "note" to "Video tapped but no audio detected. Look at the screen and finish it; do NOT say it is playing.")
            }
        }
        return res("search_opened_play_not_found", "query" to query)
    }

    /**
     * True when some app is really playing media audio right now. VoxPilot's own voice uses
     * USAGE_ASSISTANT, so it is excluded by requiring a USAGE_MEDIA/GAME player plus active music.
     */
    private fun mediaPlaying(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!am.isMusicActive) return false
        return try {
            am.activePlaybackConfigurations.any {
                val u = it.audioAttributes.usage
                u == android.media.AudioAttributes.USAGE_MEDIA || u == android.media.AudioAttributes.USAGE_GAME
            }
        } catch (_: Exception) { true }
    }

    private suspend fun awaitMediaPlaying(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (mediaPlaying(context)) return true
            delay(250)
        }
        return false
    }

    /** Pauses whatever is playing so "is it playing now?" really refers to the new song. */
    private suspend fun pauseCurrentMedia(context: Context) {
        if (!mediaPlaying(context)) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        val deadline = System.currentTimeMillis() + 1500
        while (mediaPlaying(context) && System.currentTimeMillis() < deadline) delay(100)
    }

    private const val SPOTIFY = "com.spotify.music"

    /**
     * Plays a song on Spotify. 1) Spotify's own "play from search" intent (auto-plays the best
     * match, same path voice assistants use). 2) If no audio starts, open Spotify search and tap the
     * first "Song" row. Only reports 'playing' when audio is actually detected.
     */
    private suspend fun playSpotify(context: Context, query: String): JSONObject {
        if (query.isBlank()) return res("failed", "detail" to "empty query")
        if (!Apps.isInstalled(context, SPOTIFY)) return res("app_not_installed", "app" to "spotify",
            "note" to "Spotify is not installed. Tell the user; do NOT play it on YouTube unless they ask.")
        pauseCurrentMedia(context)

        val fromSearch = Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(SPOTIFY)
            .putExtra(android.app.SearchManager.QUERY, query)
            .putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        if (launch(context, fromSearch) && awaitMediaPlaying(context, 7000)) {
            return res("playing", "query" to query, "app" to "spotify")
        }

        val svc = a11y()
        val before = svc?.windowStamp ?: 0L
        if (!launch(context, Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(query)}")).setPackage(SPOTIFY))) {
            return res("failed", "app" to "spotify")
        }
        if (svc == null) return res("search_opened_accessibility_off", "app" to "spotify",
            "note" to "Spotify search is open but nothing is playing. VoxPilot's accessibility service must be ON to tap the song.")
        awaitWindowChange(before, 3000)

        repeat(20) {
            delay(400)
            if (svc.foregroundPackage() != SPOTIFY) return@repeat
            // Search rows read like "Song • Artist"; tapping the row starts playback.
            val tapped = svc.clickWhere { _, l -> l.startsWith("song") || l.contains("song •") || l.contains("song ·") || l.contains("गाना") }
            if (tapped) {
                return if (awaitMediaPlaying(context, 6000)) res("playing", "query" to query, "app" to "spotify")
                else res("play_not_confirmed", "app" to "spotify", "query" to query,
                    "note" to "A song row was tapped but no audio started. Look at the screen, tap the song or its play button, and only then say it is playing.")
            }
        }
        return res("search_opened_play_not_found", "app" to "spotify", "query" to query,
            "note" to "Spotify search results are open but nothing is playing. Tap the matching song on screen; do NOT say it is playing until audio is confirmed.")
    }

    // ---------------------------------------------------------------------------------------
    // Vision mode (VoxPilot's own camera)
    // ---------------------------------------------------------------------------------------

    private suspend fun openVision(context: Context): JSONObject {
        if (dev.voxpilot.assistant.ui.vision.VisionActivity.isOpen) return res("already_open",
            "note" to "Camera is already on; look at the latest camera frame and answer.")
        val intent = Intent(context, dev.voxpilot.assistant.ui.vision.VisionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (!launch(context, intent)) return res("failed")
        repeat(20) {
            delay(150)
            if (dev.voxpilot.assistant.ui.vision.VisionActivity.isOpen) return res("opened",
                "note" to "Vision mode is open. Camera frames arrive in a moment; describe ONLY what you actually see in them.")
        }
        return res("opening", "note" to "Camera screen is opening; wait for the camera frames before describing anything.")
    }

    private fun closeVision(context: Context): JSONObject {
        context.sendBroadcast(Intent(dev.voxpilot.assistant.ui.vision.VisionActivity.ACTION_CLOSE).setPackage(context.packageName))
        return res("done")
    }

    private fun mediaControl(context: Context, action: String): JSONObject {
        val key = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return res("invalid_action")
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return res("done", "action" to action)
    }

    // ---------------------------------------------------------------------------------------
    // Alarms / timers
    // ---------------------------------------------------------------------------------------

    private val dayMap = mapOf(
        "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY, "wed" to Calendar.WEDNESDAY,
        "thu" to Calendar.THURSDAY, "fri" to Calendar.FRIDAY, "sat" to Calendar.SATURDAY, "sun" to Calendar.SUNDAY,
    )

    private fun setAlarm(context: Context, args: JSONObject): JSONObject {
        var hour = args.optInt("hour", -1)
        var minute = args.optInt("minute", 0)
        val inMinutes = args.optInt("in_minutes", 0)
        if (inMinutes > 0) {
            val t = Calendar.getInstance().apply { add(Calendar.MINUTE, inMinutes) }
            hour = t.get(Calendar.HOUR_OF_DAY)
            minute = t.get(Calendar.MINUTE)
        }
        if (hour !in 0..23 || minute !in 0..59) return res("invalid_time")
        val days = args.optString("days").lowercase().split(',', ' ').mapNotNull { dayMap[it.trim().take(3)] }.toSet()
        // VoxPilot's own alarm: scheduled in the background, nothing opens on screen.
        val alarm = AlarmScheduler.add(context, hour, minute, args.optString("label"), days)
        return res("alarm_set", "time" to String.format(Locale.US, "%02d:%02d", hour, minute), "rings" to AlarmScheduler.describe(alarm),
            "note" to "Alarm is set inside VoxPilot - no app was opened.")
    }

    private fun cancelAlarm(context: Context, args: JSONObject): JSONObject {
        val removed = if (args.has("hour")) AlarmScheduler.cancelMatching(context, args.optInt("hour"), args.optInt("minute", 0))
        else AlarmScheduler.cancelMatching(context, null, null)
        return if (removed.isEmpty()) res("no_such_alarm", "alarms" to listAlarmsText(context))
        else res("alarm_cancelled", "cancelled" to removed.joinToString(", ") { String.format(Locale.US, "%02d:%02d", it.hour, it.minute) })
    }

    private fun listAlarmsText(context: Context): String {
        val all = AlarmScheduler.all(context)
        if (all.isEmpty()) return "none"
        return all.sortedBy { AlarmScheduler.nextTrigger(it) }.joinToString("; ") {
            (if (it.isTimer) "timer" else String.format(Locale.US, "%02d:%02d", it.hour, it.minute)) + " (" + AlarmScheduler.describe(it) + ")" +
                (if (it.label.isNotBlank()) " - ${it.label}" else "")
        }
    }

    private fun setTimer(context: Context, seconds: Int, label: String): JSONObject {
        if (seconds <= 0) return res("invalid_duration")
        AlarmScheduler.addTimer(context, seconds, label)
        return res("timer_set", "seconds" to seconds, "note" to "Timer is running inside VoxPilot - no app was opened.")
    }

    // ---------------------------------------------------------------------------------------
    // Screen control (accessibility)
    // ---------------------------------------------------------------------------------------

    private val privateApps = listOf(
        "paytm", "phonepe", "nbu.paisa", "bhim", "bank", "sbi", "hdfc", "icici", "axis", "kotak", "upi",
        "keepass", "bitwarden", "lastpass", "1password", "authenticator", "wallet",
    )

    fun isPrivateForeground(svc: AccessibilityHelperService): Boolean = foregroundIsPrivate(svc)

    private fun foregroundIsPrivate(svc: AccessibilityHelperService): Boolean {
        val pkg = svc.rootInActiveWindow?.packageName?.toString()?.lowercase() ?: return false
        return privateApps.any { pkg.contains(it) }
    }

    /** Tools after which the model gets the fresh screen (numbered list) and a live picture. */
    private val screenTools = setOf(
        "open_app", "play_youtube", "play_spotify", "message_contact", "call_contact", "whatsapp_call", "system_control",
        "open_settings_page", "read_screen", "tap_text", "tap_element", "tap_screen", "type_text",
        "scroll_screen", "swipe_screen", "global_action", "wait",
    )

    private suspend fun attachScreen(tool: String, out: JSONObject) {
        if (tool !in screenTools || out.has("screen")) return
        val svc = a11y() ?: return
        if (isPrivateForeground(svc)) {
            out.put("screen", "(hidden: this is a banking/payment/password app, off limits)")
            return
        }
        try {
            out.put("screen", svc.describeScreen())
            out.put("screen_note", "Numbered controls with position on a 0-1000 grid. Use tap_element(number) for a listed control, tap_screen(x,y) for something you only see in the picture.")
            ScreenFeed.touch()
        } catch (e: Exception) {
            Log.w(TAG, "attachScreen failed: ${e.message}")
        }
    }

    private suspend fun readScreen(): JSONObject {
        a11y() ?: return res("accessibility_not_enabled")
        return res("ok")
    }

    private suspend fun tapElement(number: Int): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        if (isPrivateForeground(svc)) return res("refused_private_app")
        if (number < 1) return res("invalid_number")
        val ok = svc.tapElement(number)
        delay(350)
        return res(if (ok) "tapped" else "element_not_found")
    }

    private suspend fun tapScreen(x: Int, y: Int): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        if (isPrivateForeground(svc)) return res("refused_private_app")
        if (x !in 0..1000 || y !in 0..1000) return res("invalid_position", "message" to "x and y must be 0-1000 (0,0 top-left, 1000,1000 bottom-right).")
        val dm = svc.resources.displayMetrics
        val ok = svc.tapPoint(x * dm.widthPixels / 1000, y * dm.heightPixels / 1000)
        delay(400)
        return res(if (ok) "tapped" else "tap_failed")
    }

    private suspend fun swipeScreen(direction: String): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        val ok = svc.swipe(direction)
        delay(350)
        return res(if (ok) "swiped" else "swipe_failed")
    }

    private suspend fun waitFor(seconds: Int): JSONObject {
        a11y() ?: return res("accessibility_not_enabled")
        delay(seconds.coerceIn(1, 5) * 1000L)
        return res("waited")
    }

    private suspend fun tapText(text: String): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        if (isPrivateForeground(svc)) return res("refused_private_app")
        val ok = svc.clickByText(text)
        delay(350)
        return res(if (ok) "tapped" else "element_not_found")
    }

    private suspend fun typeText(text: String, submit: Boolean): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        if (foregroundIsPrivate(svc)) return res("refused_private_app")
        val ok = svc.typeIntoFocused(text, submit)
        return res(if (ok) "typed" else "no_focused_field")
    }

    private suspend fun scrollScreen(direction: String): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        val ok = svc.scroll(direction)
        delay(300)
        return res(if (ok) "scrolled" else "nothing_scrollable")
    }

    private fun globalAction(action: String): JSONObject {
        val svc = a11y() ?: return res("accessibility_not_enabled")
        val code = when (action.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents", "recent" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power_menu" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else return res("not_supported_on_this_android")
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else return res("not_supported_on_this_android")
            else -> return res("invalid_action")
        }
        return res(if (svc.performGlobalAction(code)) "done" else "failed")
    }
}
