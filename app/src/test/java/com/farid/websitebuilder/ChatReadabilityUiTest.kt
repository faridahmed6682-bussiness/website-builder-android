package com.farid.websitebuilder

import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Chat readability (screenshot order): big clean message text,
 * rounded bubbles, easy spacing, light-grey assistant /
 * light-purple user bubbles with dark text (dark equivalents at
 * night), Bengali-legible fallback, rounded-pill composer.
 * Source-asserting: dimens/layout/adapter values plus computed
 * WCAG contrast of every bubble text/background pair.
 */
class ChatReadabilityUiTest {

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(current, relative),
                File(current, "app/$relative"),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        fail("source not found: $relative")
        return ""
    }

    private fun dimen(dimens: String, name: String): String =
        Regex("""<dimen name="$name">([^<]+)</dimen>""")
            .find(dimens)?.groupValues?.get(1)
            ?: fail("dimen missing: $name").let { "" }

    private fun color(colors: String, name: String): String =
        Regex("""<color name="$name">(#[0-9A-Fa-f]{6})</color>""")
            .find(colors)?.groupValues?.get(1)
            ?: fail("color missing: $name").let { "" }

    private fun luminance(hex: String): Double {
        val channels = (1..5 step 2).map {
            val c = hex.substring(it, it + 2).toInt(16) / 255.0
            if (c <= 0.03928) c / 12.92
            else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channels[0] + 0.7152 * channels[1] +
            0.0722 * channels[2]
    }

    private fun contrast(a: String, b: String): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun messageTextIsBigWithEasySpacing() {
        val dimens = source("src/main/res/values/dimens.xml")
        assertTrue(dimen(dimens, "chat_message_text_size") == "17sp")
        assertTrue(dimen(dimens, "chat_meta_text_size") == "12sp")
        assertTrue(
            dimen(dimens, "chat_bubble_padding_horizontal") == "16dp",
        )
        assertTrue(dimen(dimens, "chat_bubble_padding_vertical") == "12dp")
        assertTrue(dimen(dimens, "chat_bubble_radius") == "24dp")
        assertTrue(dimen(dimens, "chat_row_padding_vertical") == "7dp")

        val item = source("src/main/res/layout/item_message.xml")
        val message = item.substringAfter("@+id/tvMessage")
            .substringBefore("/>")
        assertTrue(
            message.contains(
                "android:textSize=\"@dimen/chat_message_text_size\"",
            ),
        )
        assertTrue(
            message.contains("android:lineSpacingMultiplier=\"1.35\""),
        )
        // System sans-serif fallback chain carries Bengali glyphs;
        // font padding keeps above-line marks from clipping.
        assertTrue(message.contains("android:fontFamily=\"sans-serif\""))
        assertTrue(
            message.contains("android:includeFontPadding=\"true\""),
        )
        assertTrue(message.contains("android:textIsSelectable=\"true\""))
        val bubble = item.substringAfter("@+id/bubble")
            .substringBefore(">")
        assertTrue(
            bubble.contains(
                "@dimen/chat_bubble_padding_horizontal",
            ),
        )
        assertTrue(
            bubble.contains("@dimen/chat_bubble_padding_vertical"),
        )

        val adapter = source(
            "src/main/java/com/farid/websitebuilder/ui/ChatAdapter.kt",
        )
        assertTrue(
            adapter.contains(
                "bubble.background = rounded(ctx, bubbleColor, " +
                    "radiusDp = 24f)",
            ),
        )
        // 360dp fit: text capped at 78% of screen width, so bubble
        // padding + row padding cannot overflow the row.
        assertTrue(adapter.contains("widthPixels * 0.78f"))
    }

    @Test
    fun bubbleColoursMeetAaInBothModes() {
        val light = source("src/main/res/values/colors.xml")
        val night = source("src/main/res/values-night/colors.xml")
        // Screenshot pair, pinned exactly.
        assertTrue(color(light, "bubble_assistant") == "#E8ECF1")
        assertTrue(color(light, "bubble_user") == "#E9E4FC")
        assertTrue(color(night, "bubble_assistant") == "#1E293B")
        assertTrue(color(night, "bubble_user") == "#3B3478")
        for (colors in listOf(light, night)) {
            for (role in listOf("assistant", "user", "error")) {
                val ratio = contrast(
                    color(colors, "bubble_${role}_text"),
                    color(colors, "bubble_$role"),
                )
                assertTrue(
                    "bubble_$role contrast $ratio < 4.5 (AA)",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun composerIsRoundedPillWithClearText() {
        val dimens = source("src/main/res/values/dimens.xml")
        assertTrue(dimen(dimens, "composer_text_size") == "16sp")
        assertTrue(dimen(dimens, "composer_radius") == "26dp")
        assertTrue(dimen(dimens, "composer_min_height") == "52dp")

        val bg = source("src/main/res/drawable/bg_composer_input.xml")
        assertTrue(
            bg.split("@dimen/composer_radius").size - 1 == 2,
        )

        val main = source("src/main/res/layout/activity_main.xml")
        val composer = main.substringAfter("@+id/etComposer")
            .substringBefore("/>")
        assertTrue(
            composer.contains(
                "android:textSize=\"@dimen/composer_text_size\"",
            ),
        )
        assertTrue(
            composer.contains(
                "android:minHeight=\"@dimen/composer_min_height\"",
            ),
        )
        assertTrue(
            composer.contains("android:fontFamily=\"sans-serif\""),
        )
        assertTrue(
            composer.contains("android:includeFontPadding=\"true\""),
        )
        assertTrue(
            composer.contains("android:lineSpacingMultiplier=\"1.3\""),
        )
    }
}
