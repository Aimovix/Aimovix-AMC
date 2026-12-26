package com.agent.mobile.phone

import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.agent.AgentTools
import com.agent.mobile.agent.PhoneTools
import com.agent.mobile.data.model.SecurityPreset
import com.agent.mobile.data.model.ToolCall
import com.agent.mobile.security.CommandSecurityFilter
import com.agent.mobile.security.RiskLevel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowCameraCharacteristics

/** device_status and device_control: arguments, risk, and that a change is really checked. */
@RunWith(RobolectricTestRunner::class)
class DeviceControlsTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val controls = DeviceControls(app)

    private fun args(action: String, value: String, stream: String? = null) =
        listOfNotNull("action" to action, "value" to value, stream?.let { "stream" to it }).toMap()

    private fun control(action: String, value: String, stream: String? = null) = runBlocking { controls.control(args(action, value, stream)) }

    @Test
    fun argumentsAreCheckedBeforeAnythingHappens() {
        val spec = DeviceControlSpec
        assertEquals(DeviceControlSpec.Action.Volume(DeviceControlSpec.Stream.MEDIA, 30), spec.parse(args("volume", "30 %")))
        assertEquals(DeviceControlSpec.Action.Volume(DeviceControlSpec.Stream.ALARM, 0), spec.parse(args("Volume", "mute", "alarm")))
        assertEquals(DeviceControlSpec.Action.VolumeStep(DeviceControlSpec.Stream.MEDIA, true), spec.parse(args("volume", "up")))
        assertEquals(DeviceControlSpec.Action.Media(DeviceControlSpec.MediaKey.PLAY_PAUSE), spec.parse(args("media", "play-pause")))
        listOf(
            args("volume", "120"), args("volume", "loud"), args("volume", "10", "kitchen"), args("ringer", "loud"),
            args("media", "rewind"), args("flashlight", "maybe"), args("reboot", "now"), emptyMap()
        ).forEach { assertTrue("$it", spec.parse(it) is DeviceControlSpec.Action.Invalid) }
    }

    @Test
    fun percentAndStepsStayInsideTheRange() {
        assertEquals(0, DeviceControlSpec.indexFor(0, 0, 15))
        assertEquals("Not muted by rounding", 1, DeviceControlSpec.indexFor(1, 0, 15))
        assertEquals(15, DeviceControlSpec.indexFor(100, 0, 15))
        assertEquals("Alarm volume has a minimum", 1, DeviceControlSpec.indexFor(0, 1, 7))
        assertEquals(15, DeviceControlSpec.stepped(15, true, 0, 15))
        assertEquals(3, DeviceControlSpec.stepped(5, false, 0, 15))
    }

    @Test
    fun theVolumeIsSetAndReadBack() {
        assertTrue(control("volume", "50").ok)
        assertEquals(DeviceControlSpec.indexFor(50, 0, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertTrue(control("ringer", "vibrate").ok)
        assertEquals(AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)
    }

    @Test
    fun mediaKeysGoToTheActivePlayer() {
        shadowOf(audio).setIsMusicActive(true)
        val r = control("media", "next")
        assertTrue(r.text, r.text.contains("Sound is playing now"))
        assertEquals(
            listOf(KeyEvent.ACTION_DOWN to KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP to KeyEvent.KEYCODE_MEDIA_NEXT),
            shadowOf(audio).dispatchedMediaKeyEvents.map { it.action to it.keyCode }
        )
        shadowOf(audio).setIsMusicActive(false)
        assertTrue(control("media", "play").text.contains("No sound is playing"))
    }

    @Test
    fun theFlashlightNeedsACameraWithAFlash() {
        assertFalse(control("flashlight", "on").ok)
        val cameras = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        fun camera(facing: Int, flash: Boolean) = ShadowCameraCharacteristics.newCameraCharacteristics().also {
            shadowOf(it).set(CameraCharacteristics.LENS_FACING, facing)
            shadowOf(it).set(CameraCharacteristics.FLASH_INFO_AVAILABLE, flash)
        }
        shadowOf(cameras).addCamera("front", camera(CameraCharacteristics.LENS_FACING_FRONT, true))
        shadowOf(cameras).addCamera("back", camera(CameraCharacteristics.LENS_FACING_BACK, true))
        assertTrue(control("flashlight", "on").ok)
        assertTrue(shadowOf(cameras).getTorchMode("back"))
        assertTrue("The front light was never touched", runCatching { shadowOf(cameras).getTorchMode("front") }.getOrDefault(false) == false)
        assertTrue(control("flashlight", "off").ok)
        assertFalse(shadowOf(cameras).getTorchMode("back"))
    }

    @Test
    fun theStatusNamesEveryPart() {
        val text = controls.status().text
        listOf("Battery:", "Network:", "Storage:", "Volume: media", "Ringer:", "Display:").forEach { assertTrue("$it in\n$text", text.contains(it)) }
    }

    @Test
    fun theyRunInBalancedModeAndInvalidCallsAreBlocked() {
        val status = AgentTools.assess(ToolCall(name = PhoneTools.DEVICE_STATUS, arguments = emptyMap()), PhoneRiskContext())
        assertEquals(RiskLevel.LOW, status.level)
        val volume = AgentTools.assess(ToolCall(name = PhoneTools.DEVICE_CONTROL, arguments = args("volume", "10")), PhoneRiskContext())
        assertFalse(CommandSecurityFilter.shouldRequireApproval(volume, SecurityPreset.BALANCED))
        assertTrue(CommandSecurityFilter.shouldRequireApproval(volume, SecurityPreset.DEFAULT))
        assertTrue(AgentTools.assess(ToolCall(name = PhoneTools.DEVICE_CONTROL, arguments = args("reboot", "now")), PhoneRiskContext()).isBlocked)
    }
}
