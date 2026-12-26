package com.agent.mobile.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.view.KeyEvent
import com.agent.mobile.agent.PhoneActionResult
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

/** Arguments of device_control, checked before anything happens; pure Kotlin so it can be tested. */
object DeviceControlSpec {

    enum class Stream(val label: String) { MEDIA("media"), RING("ring"), NOTIFICATION("notification"), ALARM("alarm"), CALL("call") }
    enum class RingerMode { NORMAL, VIBRATE, SILENT }
    enum class MediaKey { PLAY, PAUSE, PLAY_PAUSE, NEXT, PREVIOUS, STOP }

    sealed class Action {
        data class Volume(val stream: Stream, val percent: Int) : Action()
        data class VolumeStep(val stream: Stream, val up: Boolean) : Action()
        data class Ringer(val mode: RingerMode) : Action()
        data class Media(val key: MediaKey) : Action()
        data class Flashlight(val on: Boolean) : Action()
        data class Invalid(val reason: String) : Action()
    }

    fun parse(args: Map<String, String>): Action {
        val value = args["value"].orEmpty().trim().lowercase()
        return when (args["action"].orEmpty().trim().lowercase()) {
            "volume" -> parseVolume(value, args["stream"].orEmpty().trim().lowercase())
            "ringer" -> RingerMode.entries.firstOrNull { it.name.lowercase() == value }?.let { Action.Ringer(it) }
                ?: Action.Invalid("ringer needs value normal, vibrate or silent.")
            "media" -> MediaKey.entries.firstOrNull { it.name.lowercase() == value.replace('-', '_').replace(' ', '_') }?.let { Action.Media(it) }
                ?: Action.Invalid("media needs value play, pause, play_pause, next, previous or stop.")
            "flashlight" -> when (value) {
                "on", "true" -> Action.Flashlight(true)
                "off", "false" -> Action.Flashlight(false)
                else -> Action.Invalid("flashlight needs value on or off.")
            }
            else -> Action.Invalid("action must be volume, ringer, media or flashlight.")
        }
    }

    private fun parseVolume(value: String, streamName: String): Action {
        val stream = if (streamName.isEmpty()) Stream.MEDIA else Stream.entries.firstOrNull { it.label == streamName }
            ?: return Action.Invalid("stream must be media, ring, notification, alarm or call.")
        return when (value) {
            "up" -> Action.VolumeStep(stream, up = true)
            "down" -> Action.VolumeStep(stream, up = false)
            "mute" -> Action.Volume(stream, 0)
            "max" -> Action.Volume(stream, 100)
            else -> {
                val percent = value.removeSuffix("%").trim().toDoubleOrNull()?.roundToInt()
                if (percent == null || percent !in 0..100) Action.Invalid("volume needs value 0-100, up, down or mute.")
                else Action.Volume(stream, percent)
            }
        }
    }

    /** The volume step for [percent]; anything above 0 % stays audible. */
    fun indexFor(percent: Int, min: Int, max: Int): Int =
        if (percent <= 0) min else (max * percent / 100.0).roundToInt().coerceIn(maxOf(min, 1).coerceAtMost(max), max)

    /** One noticeable step (a tenth of the range) up or down from [current]. */
    fun stepped(current: Int, up: Boolean, min: Int, max: Int): Int {
        val step = maxOf(1, ((max - min) / 10.0).roundToInt())
        return (if (up) current + step else current - step).coerceIn(min, max)
    }

    fun percentOf(index: Int, max: Int): Int = if (max <= 0) 0 else (index * 100.0 / max).roundToInt()
}

/**
 * Simple phone functions with ordinary Android interfaces: no Termux, no screen tools, no extra
 * permission. Every change is read back, because Android ignores some of them silently (Do Not
 * Disturb, fixed volume, and since Android 17 volume changes of apps in the background).
 */
internal class DeviceControls(private val context: Context) {

    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun ok(text: String) = PhoneActionResult(text)
    private fun fail(text: String) = PhoneActionResult(text, ok = false)

    suspend fun control(args: Map<String, String>): PhoneActionResult = when (val action = DeviceControlSpec.parse(args)) {
        is DeviceControlSpec.Action.Invalid -> fail(action.reason)
        is DeviceControlSpec.Action.Volume -> setVolume(action.stream) { min, max, _ -> DeviceControlSpec.indexFor(action.percent, min, max) }
        is DeviceControlSpec.Action.VolumeStep -> setVolume(action.stream) { min, max, now -> DeviceControlSpec.stepped(now, action.up, min, max) }
        is DeviceControlSpec.Action.Ringer -> setRinger(action.mode)
        is DeviceControlSpec.Action.Media -> media(action.key)
        is DeviceControlSpec.Action.Flashlight -> flashlight(action.on)
    }

    private fun streamType(stream: DeviceControlSpec.Stream): Int = when (stream) {
        DeviceControlSpec.Stream.MEDIA -> AudioManager.STREAM_MUSIC
        DeviceControlSpec.Stream.RING -> AudioManager.STREAM_RING
        DeviceControlSpec.Stream.NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
        DeviceControlSpec.Stream.ALARM -> AudioManager.STREAM_ALARM
        DeviceControlSpec.Stream.CALL -> AudioManager.STREAM_VOICE_CALL
    }

    private fun setVolume(stream: DeviceControlSpec.Stream, target: (min: Int, max: Int, now: Int) -> Int): PhoneActionResult {
        val am = audio
        val type = streamType(stream)
        val max = am.getStreamMaxVolume(type)
        val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(type) else 0
        val index = target(min, max, am.getStreamVolume(type))
        try {
            am.setStreamVolume(type, index, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
            return fail("Android refused it: this would change Do Not Disturb, which AMC may not do. $OTHER_WAY")
        }
        val now = am.getStreamVolume(type)
        val percent = DeviceControlSpec.percentOf(now, max)
        return if (now == index) ok("The ${stream.label} volume is $percent % now.")
        else fail("The ${stream.label} volume did not change (still $percent %). $IGNORED $OTHER_WAY")
    }

    private fun setRinger(mode: DeviceControlSpec.RingerMode): PhoneActionResult {
        val am = audio
        val value = when (mode) {
            DeviceControlSpec.RingerMode.NORMAL -> AudioManager.RINGER_MODE_NORMAL
            DeviceControlSpec.RingerMode.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
            DeviceControlSpec.RingerMode.SILENT -> AudioManager.RINGER_MODE_SILENT
        }
        try {
            am.ringerMode = value
        } catch (e: SecurityException) {
            return fail("Android refused it: this would change Do Not Disturb, which AMC may not do. $OTHER_WAY")
        }
        return if (am.ringerMode == value) ok("The ringer is set to ${mode.name.lowercase()}.")
        else fail("The ringer mode did not change (still ${ringerName(am.ringerMode)}). $IGNORED $OTHER_WAY")
    }

    private suspend fun media(key: DeviceControlSpec.MediaKey): PhoneActionResult {
        val code = when (key) {
            DeviceControlSpec.MediaKey.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            DeviceControlSpec.MediaKey.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            DeviceControlSpec.MediaKey.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            DeviceControlSpec.MediaKey.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            DeviceControlSpec.MediaKey.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            DeviceControlSpec.MediaKey.STOP -> KeyEvent.KEYCODE_MEDIA_STOP
        }
        val am = audio
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        // The player reacts on its own; Android does not tell whether one did.
        delay(MEDIA_WAIT_MS)
        val sound = if (am.isMusicActive) "Sound is playing now."
        else "No sound is playing now. If something should play, open the music or video app and start it there."
        return ok("Sent ${key.name.lowercase()} to the active player. $sound")
    }

    private fun flashlight(on: Boolean): PhoneActionResult {
        val cameras = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return fail("This phone has no flashlight.")
        return try {
            val withFlash = cameras.cameraIdList.filter {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            val id = withFlash.firstOrNull {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: withFlash.firstOrNull() ?: return fail("This phone has no flashlight.")
            cameras.setTorchMode(id, on)
            ok("The flashlight is ${if (on) "on" else "off"}.")
        } catch (e: Exception) {
            fail("The flashlight could not be switched: ${e.message ?: "the camera is in use"}.")
        }
    }

    fun status(): PhoneActionResult {
        val lines = listOf(battery(), network(), storage(), sound(), display())
        return ok(lines.joinToString("\n"))
    }

    private fun battery(): String {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "Battery: unknown"
        val percent = DeviceControlSpec.percentOf(i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0), i.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
        val state = when (i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            else -> if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) "plugged in, not charging" else "not charging"
        }
        val celsius = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        val saver = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        return "Battery: $percent %, $state" + (if (celsius > 0) String.format(Locale.US, ", %.1f °C", celsius) else "") +
            if (saver) ", battery saver on" else ""
    }

    private fun network(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "Network: offline"
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "connected"
        }
        return "Network: $kind" + (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) " through a VPN" else "") +
            (if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) ", no internet access" else "") +
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) ", metered" else ""
    }

    private fun storage(): String = try {
        val fs = StatFs(Environment.getDataDirectory().path)
        fun gb(bytes: Long) = String.format(Locale.US, "%.1f GB", bytes / 1e9)
        "Storage: ${gb(fs.availableBytes)} free of ${gb(fs.totalBytes)}"
    } catch (e: IllegalArgumentException) {
        "Storage: unknown"
    }

    private fun sound(): String {
        val am = audio
        val volumes = DeviceControlSpec.Stream.entries.joinToString(", ") {
            val type = streamType(it)
            "${it.label} ${DeviceControlSpec.percentOf(am.getStreamVolume(type), am.getStreamMaxVolume(type))} %"
        }
        return "Volume: $volumes. Ringer: ${ringerName(am.ringerMode)}. " + if (am.isMusicActive) "Sound is playing." else "Nothing is playing."
    }

    private fun display(): String {
        val on = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val locked = (context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        return "Display: ${if (on) "on" else "off"}, ${if (locked) "locked" else "not locked"}"
    }

    private fun ringerName(mode: Int): String = when (mode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        else -> "normal"
    }

    private companion object {
        const val MEDIA_WAIT_MS = 700L
        const val IGNORED = "Android ignores this in Do Not Disturb, and since Android 17 for apps in the background."
        const val OTHER_WAY = "Use open_settings with page sound and set it there (needs phone control), or ask the user to open AMC and try again."
    }
}
