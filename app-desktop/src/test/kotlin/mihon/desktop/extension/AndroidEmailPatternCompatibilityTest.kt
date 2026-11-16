package mihon.desktop.extension

import android.util.Patterns
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AndroidEmailPatternCompatibilityTest {
    @Test
    fun `original email field matches the shared Android source account contract`() {
        val cases = checkNotNull(javaClass.getResourceAsStream("/source/sb07-email-pattern-contract.json"))
            .bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()) }
            .jsonObject.getValue("cases").jsonArray
        cases.forEachIndexed { index, entry ->
            val case = entry.jsonObject
            assertEquals(
                case.getValue("matches").jsonPrimitive.boolean,
                Patterns.EMAIL_ADDRESS.matcher(case.getValue("input").jsonPrimitive.content).matches(),
                "Shared Android EMAIL_ADDRESS case $index",
            )
        }
        assertEquals(java.util.regex.Pattern::class.java, Patterns::class.java.getField("EMAIL_ADDRESS").type)
    }
}
