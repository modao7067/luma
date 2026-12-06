package io.github.modao7067.luma.gui.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.termux.view.LumaHapticsPrefs
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LumaHapticsTest {
    @Test fun enabledByDefaultWhenMarkerIsAbsent() {
        val dir = Files.createTempDirectory("luma-haptics-default").toFile()
        try {
            assertFalse(File(dir, "luma-haptics.disabled").exists())
            assertTrue(LumaHapticsPrefs.isEnabled(dir))
            assertTrue(LumaHapticsPrefs.isEnabled(null as Context?))
            assertTrue(LumaHapticsPrefs.isEnabled(null as File?))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun disableAndReEnablePersistThroughMarkerFile() {
        val root = Files.createTempDirectory("luma-haptics-persist").toFile()
        val filesDir = File(root, "nested/files")
        try {
            assertTrue(LumaHapticsPrefs.isEnabled(filesDir))

            LumaHapticsPrefs.setEnabled(filesDir, false)
            assertTrue(File(filesDir, "luma-haptics.disabled").isFile)
            assertFalse(LumaHapticsPrefs.isEnabled(filesDir))

            LumaHapticsPrefs.setEnabled(filesDir, false)
            assertFalse(LumaHapticsPrefs.isEnabled(filesDir))

            LumaHapticsPrefs.setEnabled(filesDir, true)
            assertFalse(File(filesDir, "luma-haptics.disabled").exists())
            assertTrue(LumaHapticsPrefs.isEnabled(filesDir))

            LumaHapticsPrefs.setEnabled(filesDir, true)
            assertTrue(LumaHapticsPrefs.isEnabled(filesDir))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun performIfEnabledEnforcesStrictAndGate() {
        val dir = Files.createTempDirectory("luma-haptics-gate").toFile()
        try {
            val recorded = mutableListOf<Int>()
            val systemOn = LumaHapticsPrefs.Performer { constant ->
                recorded += constant
                true
            }
            val systemOff = LumaHapticsPrefs.Performer { constant ->
                recorded += constant
                false
            }

            LumaHapticsPrefs.setEnabled(dir, false)
            assertFalse(LumaHapticsPrefs.performIfEnabled(dir, HapticFeedbackConstants.CLOCK_TICK, systemOn))
            assertEquals(emptyList<Int>(), recorded)

            LumaHapticsPrefs.setEnabled(dir, true)
            assertTrue(LumaHapticsPrefs.performIfEnabled(dir, HapticFeedbackConstants.LONG_PRESS, systemOn))
            assertEquals(listOf(HapticFeedbackConstants.LONG_PRESS), recorded)

            assertFalse(LumaHapticsPrefs.performIfEnabled(dir, HapticFeedbackConstants.KEYBOARD_TAP, systemOff))
            assertEquals(
                listOf(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.KEYBOARD_TAP),
                recorded,
            )

            assertFalse(LumaHapticsPrefs.performIfEnabled(null as View?, HapticFeedbackConstants.CLOCK_TICK))
            assertFalse(LumaHapticsPrefs.performIfEnabled(dir, HapticFeedbackConstants.CLOCK_TICK, null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun prefsExposesExpectedPublicViewAndContextApi() {
        val isEnabledMethod = LumaHapticsPrefs::class.java.getMethod("isEnabled", Context::class.java)
        val setEnabledMethod = LumaHapticsPrefs::class.java.getMethod("setEnabled", Context::class.java, Boolean::class.java)
        val performMethod = LumaHapticsPrefs::class.java.getMethod("performIfEnabled", View::class.java, Int::class.java)
        assertEquals(Boolean::class.java, isEnabledMethod.returnType)
        assertEquals(Void.TYPE, setEnabledMethod.returnType)
        assertEquals(Boolean::class.java, performMethod.returnType)
    }

    @SuppressLint("InlinedApi")
    @Test fun resolveConstantUsesLinearMotorConstantsOnApi34AndFallsBackOnApi33() {
        assertNotEquals(HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
        assertNotEquals(HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.SEGMENT_TICK)
        assertNotEquals(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK, HapticFeedbackConstants.SEGMENT_TICK)

        for (sdk in listOf(31, 33)) {
            assertEquals(
                HapticFeedbackConstants.CLOCK_TICK,
                LumaHapticFeedback.resolveConstant(HapticFeedbackType.SegmentFrequentTick, sdk),
            )
            assertEquals(
                HapticFeedbackConstants.CLOCK_TICK,
                LumaHapticFeedback.resolveConstant(HapticFeedbackType.SegmentTick, sdk),
            )
        }

        for (sdk in listOf(34, 35)) {
            assertEquals(
                HapticFeedbackConstants.SEGMENT_FREQUENT_TICK,
                LumaHapticFeedback.resolveConstant(HapticFeedbackType.SegmentFrequentTick, sdk),
            )
            assertEquals(
                HapticFeedbackConstants.SEGMENT_TICK,
                LumaHapticFeedback.resolveConstant(HapticFeedbackType.SegmentTick, sdk),
            )
        }

        assertEquals(
            HapticFeedbackConstants.LONG_PRESS,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.LongPress, 34),
        )
        assertEquals(
            HapticFeedbackConstants.VIRTUAL_KEY,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.VirtualKey, 34),
        )
        assertEquals(
            HapticFeedbackConstants.VIRTUAL_KEY,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.KeyboardTap, 34),
        )
        assertEquals(
            HapticFeedbackConstants.VIRTUAL_KEY,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.ToggleOn, 34),
        )
        assertEquals(
            HapticFeedbackConstants.VIRTUAL_KEY,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.ToggleOff, 34),
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.ContextClick, 22),
        )
        assertEquals(
            HapticFeedbackConstants.CONTEXT_CLICK,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.ContextClick, 23),
        )
        assertEquals(
            HapticFeedbackConstants.VIRTUAL_KEY,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.Confirm, 29),
        )
        assertEquals(
            HapticFeedbackConstants.CONFIRM,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.Confirm, 30),
        )
        assertEquals(
            HapticFeedbackConstants.LONG_PRESS,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.Reject, 29),
        )
        assertEquals(
            HapticFeedbackConstants.REJECT,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.Reject, 30),
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.TextHandleMove, 34),
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.GestureThresholdActivate, 34),
        )
        assertEquals(
            HapticFeedbackConstants.CLOCK_TICK,
            LumaHapticFeedback.resolveConstant(HapticFeedbackType.GestureEnd, 34),
        )
    }

    @Test fun hapticFeedbackExtensionsDispatchExpectedTypes() {
        val dispatched = mutableListOf<HapticFeedbackType>()
        val recorder = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                dispatched += hapticFeedbackType
            }
        }

        recorder.tick()
        recorder.tap()
        recorder.longPress()
        recorder.sliderStep()
        recorder.sliderDetent()

        assertEquals(
            listOf(
                HapticFeedbackType.TextHandleMove,
                HapticFeedbackType.VirtualKey,
                HapticFeedbackType.LongPress,
                HapticFeedbackType.SegmentFrequentTick,
                HapticFeedbackType.SegmentTick,
            ),
            dispatched,
        )
    }
}
