package app.yomoku

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.yomoku.shared.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun copyLookup() =
    DictionaryLookup(
        DictionaryQuery("𠮷か\u3099", "different base form"),
        listOf(
            DictionaryPart(
                "𠮷",
                "different part base",
                TextRange(TextOffset(0), TextOffset(4)),
                true,
            ),
            DictionaryPart("か\u3099", null, TextRange(TextOffset(4), TextOffset(10)), false),
        ),
        frameId = 1UL,
        revision = 1UL,
        loading = false,
    )

internal fun copyPart(index: Int): DictionaryLookup {
    val part = copyLookup().parts[index]
    val id = (index + 2).toULong()
    return DictionaryLookup(
        DictionaryQuery(part.surface, part.dictionaryForm),
        emptyList(),
        part = DictionaryPartSelection(part.range),
        frameId = id,
        revision = id,
        loading = false,
    )
}

internal fun assertCopiedWord(compose: ComposeTestRule, context: Context, expected: String) {
    val button = compose.onNodeWithTag("word_copy")
    button
        .assertIsDisplayed()
        .assertIsEnabled()
        .assertContentDescriptionEquals("Copy word")
        .assertWidthIsEqualTo(48.dp)
        .assertHeightIsEqualTo(48.dp)
    val bookmark =
        compose
            .onNodeWithTag("word_bookmark")
            .assertIsDisplayed()
            .assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp)
            .getUnclippedBoundsInRoot()
    val copy = button.getUnclippedBoundsInRoot()
    val panel = compose.onNodeWithTag("reader_word_panel").getUnclippedBoundsInRoot()
    assertEquals(panel.right.value - 16f, bookmark.right.value, 1f)
    assertEquals(bookmark.left.value, copy.right.value, 1f)
    val surface =
        compose.onNodeWithTag("word_surface", useUnmergedTree = true).getUnclippedBoundsInRoot()
    assertEquals(surface.right.value, copy.left.value, 1f)
    for (tag in listOf("word_copy_icon", "word_bookmark_icon")) {
        val icon =
            compose
                .onNodeWithTag(tag, useUnmergedTree = true)
                .assertWidthIsEqualTo(18.dp)
                .assertHeightIsEqualTo(18.dp)
                .getUnclippedBoundsInRoot()
        assertEquals(
            (surface.top.value + surface.bottom.value) / 2,
            (icon.top.value + icon.bottom.value) / 2,
            1f,
        )
    }
    button.performTouchInput { click(Offset(4f, centerY)) }
    compose.runOnIdle {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals(1, clip.itemCount)
        assertEquals(expected, clip.getItemAt(0).text.toString())
    }
}

internal fun assertWrappedWordHeader(compose: ComposeTestRule) {
    val layouts = mutableListOf<TextLayoutResult>()
    compose.onNodeWithTag("word_surface", useUnmergedTree = true).performSemanticsAction(
        SemanticsActions.GetTextLayoutResult
    ) {
        it(layouts)
    }
    assertTrue(layouts.single().lineCount > 1)
}
