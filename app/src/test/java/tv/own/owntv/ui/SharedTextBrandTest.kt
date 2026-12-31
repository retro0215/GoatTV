package tv.own.owntv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Texts in the shared resources are shown by all four brands: they take the app's name as a parameter, never one brand's. */
class SharedTextBrandTest {
    private val res = File("src/main/res").takeIf(File::exists) ?: File("app/src/main/res")
    private val brands = Regex("GoatTV|AllAccess|5Star|FiveStar|Supreme TV", RegexOption.IGNORE_CASE)

    @Test
    fun `no shared text names one brand`() {
        val files = res.listFiles { d -> d.isDirectory && d.name.startsWith("values") }.orEmpty()
            .flatMap { d -> d.listFiles { f -> f.name.startsWith("strings") && f.extension == "xml" }.orEmpty().toList() }
        assertTrue("found ${files.size}", files.size > 50)
        val named = files.flatMap { f ->
            f.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").lines()
                .filter { brands.containsMatchIn(it) }.map { "${f.parentFile.name}/${f.name}: ${it.trim().take(120)}" }
        }
        assertEquals(emptyList<String>(), named)
    }
}
