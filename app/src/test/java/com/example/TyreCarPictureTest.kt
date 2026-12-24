package com.example

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.example.tyre.*
import com.example.tyre.TyreSensorScanner.Sensor
import com.example.ui.screens.TyreCarPicture
import com.example.ui.theme.DarkCanvas
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TyreCarPictureTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `every tyre is shown at its corner of the car`() {
        val now = 1_791_000_000_000
        fun s(psi: Int, c: Int?, ageS: Long) = Sensor(TyreReading("a", psi, c), now - ageS * 1000, null)
        rule.setContent {
            MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                androidx.compose.material3.Surface(color = DarkCanvas) {
                    Box(Modifier.width(360.dp).padding(16.dp)) {
                        TyreCarPicture(mapOf(TyrePosition.FRONT_LEFT to s(33, 22, 12), TyrePosition.FRONT_RIGHT to s(31, 22, 68),
                            TyrePosition.REAR_LEFT to s(32, null, 7300), TyrePosition.SPARE to s(28, 21, 5)), now)
                    }
                }
            }
        }
        val box = { t: String -> rule.onNodeWithText(t).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(box("33 psi").right < box("31 psi").left)
        assertTrue(box("33 psi").bottom < box("32 psi").top)
        assertTrue(box("32 psi").right < box("\u2013 psi").left)
        assertTrue(box("28 psi").top > box("32 psi").bottom)
        listOf("12 s ago", "1 min ago", "2 h ago", "5 s ago", "not heard yet").forEach { box(it) }
        val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.onNodeWithText("33 psi").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layout) }
        val color = layout.single().layoutInput.style.color
        assertTrue("light text on the dark box: $color", color.luminance() > 0.7f)
    }
}
