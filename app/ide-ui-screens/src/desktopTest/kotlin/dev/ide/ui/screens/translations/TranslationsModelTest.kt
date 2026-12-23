package dev.ide.ui.screens.translations

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslationsModelTest {

    @Test
    fun recognizesStringsXmlAndExtractsLocales() {
        assertTrue(TranslationsCodec.isStringsXmlPath("/proj/app/src/main/res/values/strings.xml"))
        assertTrue(TranslationsCodec.isStringsXmlPath("/proj/app/src/main/res/values-hi/strings.xml"))
        assertTrue(TranslationsCodec.isStringsXmlPath("/proj/app/src/main/res/values-pt-rBR/strings.xml"))
        assertFalse(TranslationsCodec.isStringsXmlPath("/proj/app/src/main/res/values/colors.xml"))
        assertFalse(TranslationsCodec.isStringsXmlPath("/proj/app/src/main/res/layout/activity_main.xml"))

        assertEquals("Default", TranslationsCodec.localeLabel("/proj/app/src/main/res/values/strings.xml"))
        assertEquals("hi", TranslationsCodec.localeLabel("/proj/app/src/main/res/values-hi/strings.xml"))
        assertEquals("pt-rBR", TranslationsCodec.localeLabel("/proj/app/src/main/res/values-pt-rBR/strings.xml"))
    }

    @Test
    fun buildsTranslationMatrixAndIdentifiesMissingKeysAndNonTranslatable() {
        val defaultXml = """
            <resources>
                <string name="app_name">RebyB</string>
                <!-- Ignored comment -->
                <string name="welcome">Hello &amp; Welcome</string>
                <string name="api_key" translatable="false">secret-123</string>
            </resources>
        """.trimIndent()
        val hiXml = """
            <resources>
                <string name="app_name">रेबीबी</string>
            </resources>
        """.trimIndent()

        val matrix = TranslationsCodec.buildMatrix(
            listOf(
                TranslationFileInput("/app/src/main/res/values/strings.xml", "app", "Default", defaultXml),
                TranslationFileInput("/app/src/main/res/values-hi/strings.xml", "app", "hi", hiXml),
            ),
        )

        assertEquals(listOf("Default", "hi"), matrix.locales)
        assertEquals(3, matrix.rows.size)

        val welcomeRow = matrix.rows.first { it.key == "welcome" }
        assertEquals("Hello & Welcome", welcomeRow.defaultValue)
        assertEquals(listOf("hi"), welcomeRow.missingLocales)

        val nonTranslatable = matrix.rows.first { it.key == "api_key" }
        assertFalse(nonTranslatable.translatable)
        assertTrue(nonTranslatable.missingLocales.isEmpty(), "translatable=false keys must not count as missing")

        val hiCoverage = matrix.coverages.first { it.locale == "hi" }
        assertEquals(1, hiCoverage.translatedCount)
        assertEquals(2, hiCoverage.translatableTotal)
        assertEquals(50, hiCoverage.percent)
    }

    @Test
    fun upsertsAndEscapesStringsWithoutCorruptingComments() {
        val original = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <!-- header -->
                <string name="greeting">Hi</string>
            </resources>
        """.trimIndent()

        val updated = TranslationsCodec.upsertString(original, "greeting", "It's <good> & \"ready\"")
        assertTrue("<!-- header -->" in updated, updated)
        assertTrue("""It\'s &lt;good&gt; &amp; \"ready\"""" in updated, updated)

        val added = TranslationsCodec.upsertString(updated, "farewell", "Bye\nNow")
        assertTrue("""<string name="farewell">Bye\nNow</string>""" in added, added)
        val reparsed = TranslationsCodec.parseStringsXml(added)
        assertEquals("It's <good> & \"ready\"", reparsed.first { it.key == "greeting" }.value)
        assertEquals("Bye\nNow", reparsed.first { it.key == "farewell" }.value)
    }
}
