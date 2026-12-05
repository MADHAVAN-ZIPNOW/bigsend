package com.bigsend.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** English is the source; Hindi and Tamil must have the same keys, the same placeholders, and real translations. */
class ResourceParityTest {
    /** Keys that are intentionally identical to English. */
    private val sameAsEnglish = setOf("app_name")

    private fun resDir(): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null) {
            for (c in listOf(File(d, "src/main/res"), File(d, "app/src/main/res")))
                if (File(c, "values/strings.xml").isFile) return c
            d = d.parentFile
        }
        error("res directory not found from ${System.getProperty("user.dir")}")
    }

    /** key -> text. Plurals are flattened to "name#quantity". */
    private fun load(folder: String): Map<String, String> {
        val f = File(resDir(), "$folder/strings.xml")
        assertTrue("missing $f", f.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val out = linkedMapOf<String, String>()
        val root = doc.documentElement
        for (i in 0 until root.childNodes.length) {
            val n = root.childNodes.item(i) as? Element ?: continue
            when (n.tagName) {
                "string" -> { val k = n.getAttribute("name"); assertTrue("duplicate $k in $folder", out.put(k, n.textContent) == null) }
                "plurals" -> for (j in 0 until n.childNodes.length) {
                    val item = n.childNodes.item(j) as? Element ?: continue
                    out["${n.getAttribute("name")}#${item.getAttribute("quantity")}"] = item.textContent
                }
            }
        }
        return out
    }

    private val placeholder = Regex("%(?:\\d+\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z]")
    private fun placeholders(s: String) = placeholder.findAll(s.replace("%%", "")).map { it.value }.sorted().toList()

    private val en by lazy { load("values") }
    private val translations by lazy { mapOf("hi" to load("values-hi"), "ta" to load("values-ta")) }

    @Test fun sameKeysInEveryLanguage() {
        for ((lang, map) in translations) {
            assertEquals("missing in $lang", emptySet<String>(), en.keys - map.keys)
            assertEquals("extra in $lang", emptySet<String>(), map.keys - en.keys)
        }
    }

    @Test fun placeholdersMatchEnglish() {
        val bad = mutableListOf<String>()
        for ((lang, map) in translations) for ((k, v) in map) {
            val e = en[k] ?: continue
            if (placeholders(e) != placeholders(v)) bad += "$lang/$k: ${placeholders(e)} vs ${placeholders(v)}"
        }
        assertTrue("placeholder mismatch: $bad", bad.isEmpty())
    }

    @Test fun noTranslationEqualsEnglish() {
        val bad = mutableListOf<String>()
        for ((lang, map) in translations) for ((k, v) in map) {
            val e = en[k] ?: continue
            val base = k.substringBefore('#')
            // Strings with no letters once placeholders are removed (e.g. "%1$s · %2$s") cannot be translated.
            val translatable = e.replace(placeholder, "").any { it.isLetter() }
            if (base !in sameAsEnglish && translatable && v == e) bad += "$lang/$k"
        }
        assertTrue("identical to English: $bad", bad.isEmpty())
    }

    @Test fun noEmptyStrings() {
        val bad = mutableListOf<String>()
        for ((name, map) in translations + ("en" to en)) for ((k, v) in map) if (v.isBlank()) bad += "$name/$k"
        assertTrue("empty: $bad", bad.isEmpty())
    }

    @Test fun appNameAndWifiAreNotTranslated() {
        for ((lang, map) in translations) assertEquals("BigSend", map["app_name"])
        for ((k, v) in en) if (k.contains("wifi") && v.contains("Wi-Fi"))
            for ((lang, map) in translations) assertTrue("$lang/$k should keep the word Wi-Fi", map[k]!!.contains("Wi-Fi"))
    }
}
