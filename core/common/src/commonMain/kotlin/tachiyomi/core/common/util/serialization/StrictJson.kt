package tachiyomi.core.common.util.serialization

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Parses a bounded UTF-8 JSON object and rejects repeated object keys before decoding. */
fun parseUniqueJsonObject(bytes: ByteArray, byteLimit: Int, depthLimit: Int): JsonObject {
    require(bytes.size <= byteLimit)
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    var position = 0
    fun whitespace() {
        while (position < text.length && text[position].isWhitespace()) position++
    }
    fun string(): String {
        val start = position++
        while (text[position] != '"') {
            if (text[position] == '\\') position++
            position++
        }
        position++
        return Json.decodeFromString<String>(text.substring(start, position))
    }
    fun value(depth: Int) {
        require(depth <= depthLimit)
        whitespace()
        when (text[position]) {
            '{' -> {
                position++
                whitespace()
                val keys = mutableSetOf<String>()
                if (text[position] != '}') {
                    while (true) {
                        whitespace()
                        require(keys.add(string()))
                        whitespace()
                        position++
                        value(depth + 1)
                        whitespace()
                        if (text[position] != ',') break
                        position++
                    }
                }
                position++
            }
            '[' -> {
                position++
                whitespace()
                if (text[position] != ']') {
                    while (true) {
                        value(depth + 1)
                        whitespace()
                        if (text[position] != ',') break
                        position++
                    }
                }
                position++
            }
            '"' -> string()
            else -> while (position < text.length && text[position] !in ",]} \t\r\n") position++
        }
    }
    value(0)
    return Json.parseToJsonElement(text).jsonObject
}
