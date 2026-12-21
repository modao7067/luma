package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.termux.view.BundledTerminalFonts
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionTypographyTest {
    @Test fun terminalTextStyleAppliesSharedVariantsAndAdditionalFeatures() {
        val base = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium)
        val code = terminalTextStyle(base, FontFamily.Monospace)
        val hunk = terminalTextStyle(base, FontFamily.Monospace, TABULAR_NUMS_FEATURE)

        assertEquals(FontFamily.Monospace, code.fontFamily)
        assertEquals(BundledTerminalFonts.FEATURE_SETTINGS, code.fontFeatureSettings)
        assertEquals("${BundledTerminalFonts.FEATURE_SETTINGS}, $TABULAR_NUMS_FEATURE", hunk.fontFeatureSettings)
        assertEquals(base.fontSize, hunk.fontSize)
        assertEquals(base.fontWeight, hunk.fontWeight)
    }
}
