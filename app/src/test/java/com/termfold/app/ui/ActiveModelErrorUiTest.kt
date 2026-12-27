package com.termfold.app.ui

import com.termfold.app.llm.EngineKind
import com.termfold.app.llm.LocalModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ActiveModelErrorUiTest {

    private fun screenSource(): String = listOf(
        File("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt"),
        File("app/src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt"),
    ).first { it.isFile }.readText()

    @Test
    fun `active model error is rendered once inside ActiveModelCard only`() {
        val source = screenSource()
        // Exactly one active-model error report call, inside ActiveModelCard.
        assertEquals(1, Regex("""status\.errorReport\(\)""").findAll(source).count())
        val cardStart = source.indexOf("private fun ActiveModelCard(")
        assertTrue(cardStart >= 0)
        val nextComposable = source.indexOf("@Composable", cardStart)
        val cardBody = if (nextComposable > cardStart) source.substring(cardStart, nextComposable) else source.substring(cardStart)
        assertEquals(1, Regex("""status\.errorReport\(\)""").findAll(cardBody).count())
        assertTrue(cardBody.contains("val modelError = status.errorReport() ?: actionError"))
        assertTrue(cardBody.contains("actionError: LocalLlmError? = null"))

        // The card is passed the action error; both loaded/error branches render that same
        // modelError once, never a second page-level banner.
        val callStart = source.indexOf("ActiveModelCard(")
        val callEnd = source.indexOf(")", source.indexOf("onSaveServer =", callStart)) + 1
        val call = source.substring(callStart, callEnd)
        assertTrue(call.contains("actionError = activeError"))
        assertTrue(call.contains("status = status"))

        // Bottom page-level error slot stays for non-active notices only.
        val bottomStart = source.indexOf("errorText?.let { error ->")
        assertTrue(bottomStart >= 0)
        val bottomEnd = source.indexOf("message?.let", bottomStart)
        val bottom = source.substring(bottomStart, bottomEnd)
        assertTrue(bottom.contains("ErrorNoticeLine(error)"))
        assertFalse("active model error must not be duplicated below ACTIVE MODEL", bottom.contains("errorReport()"))
        assertFalse(bottom.contains("activeError"))
        // HTTP server bind errors still have their own page-level slot.
        assertTrue(source.contains("status.serverErrorReport()?.let { error ->"))
    }

    @Test
    fun `load unload and reload failures are routed to activeError lifecycle`() {
        val source = screenSource()
        fun section(from: String, to: String): String {
            val start = source.indexOf(from)
            assertTrue("missing section start $from", start >= 0)
            val end = source.indexOf(to, start + from.length)
            assertTrue("missing section end $to", end > start)
            return source.substring(start, end)
        }

        val load = section("fun loadConfig(", "fun unloadActive(")
        assertTrue(load.contains("errorText = null"))
        assertTrue(load.contains("activeError = null"))
        assertTrue(load.contains("activeError = LocalLlmErrors.fromThrowable("))
        assertFalse("load failure must not populate page-level errorText", load.contains("errorText = LocalLlmErrors"))

        val unload = section("fun unloadActive(", "fun reloadLast(")
        assertTrue(unload.contains("activeError = null"))
        assertTrue(unload.contains("activeError = LocalLlmErrors.fromThrowable("))

        val reload = section("fun reloadLast(", "fun deleteEntry(")
        assertTrue(reload.contains("activeError = null"))
        assertTrue(reload.contains("activeError = LocalLlmErrors.fromThrowable("))

        val apply = section("fun applySnapshot(", "fun scanExternalModels(")
        assertTrue(apply.contains("if (becameLoaded)"))
        val becameLoadedBlock = apply.substring(apply.indexOf("if (becameLoaded)"))
        assertTrue(becameLoadedBlock.contains("activeError = null"))
        assertTrue(becameLoadedBlock.contains("errorText = null"))
    }

    @Test
    fun `LiteRT cards never show a stray plus mmproj chip`() {
        val source = screenSource()
        assertFalse("no hardcoded +mmproj chip in the screen", source.contains("\"+mmproj\""))
        assertFalse(
            "no +mmproj text rendered in a tag pill",
            Regex("""TagPill\([^)]*\+mmproj""", RegexOption.IGNORE_CASE).containsMatchIn(source),
        )
        // Imported cards guard the ready-mmproj pill so LiteRT-LM cards never show it.
        assertTrue(source.contains("if (hasMmproj && entry.engine != EngineKind.LITERT_LM)"))
        val uiDir = listOf(
            File("src/main/java/com/termfold/app/ui"),
            File("app/src/main/java/com/termfold/app/ui"),
        ).first { it.isDirectory }
        val literal = Regex("\"\\+mmproj\"")
        uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            file.readLines()
                .filterNot { line ->
                    val trimmed = line.trimStart()
                    trimmed.startsWith("//") || trimmed.startsWith("*")
                }
                .forEach { line ->
                    assertFalse(
                        "${file.name} must not render a +mmproj chip: $line",
                        literal.containsMatchIn(line),
                    )
                }
        }
        // Curated LiteRT-LM cards must not carry the GGUF-only +mmproj tag.
        val liteCards = LocalModelsCatalog.models.filter { it.engine == EngineKind.LITERT_LM }
        assertTrue(liteCards.isNotEmpty())
        assertTrue(liteCards.none { card -> card.tags.any { it.contains("mmproj", ignoreCase = true) } })
        assertTrue(
            liteCards.none { card ->
                card.variants.any { variant ->
                    variant.mmprojFile != null ||
                        variant.files.any { it.relativePath.contains("mmproj", ignoreCase = true) }
                }
            },
        )
        // Family/catalog card tags render only Vision and MoE pills.
        assertTrue(source.contains("R.string.local_models_cap_vision"))
        assertTrue(source.contains("R.string.local_models_moe_badge"))
    }
}
