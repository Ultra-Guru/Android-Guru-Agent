package com.apex.agent.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** #268: success container AND content color must travel together（对齐警告容器纪律）。 */
class SuccessContainerContrastTest {
    @Test
    fun `success content is legible on both theme containers`() {
        for ((name, colors) in listOf("dark" to ExtendedColors.Dark, "light" to ExtendedColors.Light)) {
            val background: Color = colors.successContainer
            val foreground: Color = colors.onSuccessContainer
            val bright = maxOf(background.luminance(), foreground.luminance())
            val dim = minOf(background.luminance(), foreground.luminance())
            val contrast = (bright + 0.05f) / (dim + 0.05f)
            assertTrue("$name success text contrast $contrast must be >= 4.5:1", contrast >= 4.5f)
        }
    }
}
