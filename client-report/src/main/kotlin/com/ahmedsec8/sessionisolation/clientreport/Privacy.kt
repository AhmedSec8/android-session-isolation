package com.ahmedsec8.sessionisolation.clientreport

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Takes out what should not travel with a report: e-mail addresses, and values that are called a token, a password or
 * something like it, or that look like one. The same value gets the same replacement everywhere, such as `hidden-1`, also
 * where nothing around it tells what it is. So the results stay the same. Pictures are cropped where they are taken.
 *
 * It knows the usual forms and no others. A name, an address or a number on the screen stays as it is.
 */
internal object Privacy {
    private const val HIDDEN = "hidden-"

    /** Shorter values are only replaced where it is clear what they are: "test" may be a password and also a word. */
    private const val CERTAIN_LENGTH = 8

    private const val NAMES =
        "(?:password|passwd|passphrase|secret|token|api[_-]?key|credential|session[_-]?(?:id|key)|(?<![A-Za-z])(?:pwd|pin|otp)(?![A-Za-z]))"
    private const val OPEN = "\\\\?[\"']?"
    private val PRIVATE_NAME = Regex("(?i)$NAMES|authorization|cookie")

    // In each of them the last group is the private part and the one before it is kept. Every repetition has an end, so a
    // long text without spaces does not take minutes.
    private val PRIVATE = listOf(
        // The names that are reserved for examples cannot belong to anybody.
        Regex("(?i)(?<![a-z0-9._%+-])()([a-z0-9._%+-]{1,64}@(?!example\\.(?:com|org|net)\\b)(?:[a-z0-9-]{1,63}\\.){1,8}[a-z]{2,24})"),
        Regex("()(eyJ[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]{8,}){1,4})"),
        Regex("(?i)(\\b(?:bearer|basic)\\s{1,9})(?!$HIDDEN)([a-z0-9._~+/-]{8,}=*)"),
        Regex("(?i)(\\bcookie$OPEN\\s{0,9}[:=]\\s{0,9}$OPEN)(?!$HIDDEN)([^\\s\"'\\\\][^\\n\"']*)"),
        Regex("(?i)($NAMES\\w{0,40}$OPEN\\s{0,9}[:=]\\s{0,9}\\\\?[\"'])(?!$HIDDEN)([^\"'\\\\]+(?:\\\\[^\"'][^\"'\\\\]*){0,50})"),
        Regex("(?i)($NAMES\\w{0,40}$OPEN\\s{0,9}[:=]\\s{0,9})(?!$HIDDEN)([^\\s\"',;&{}\\[\\]\\\\]+)"),
    )

    /**
     * @param text a JSON document, or any other text.
     * @return the text without private values, and how many different ones there were. Without any, it is [text] as it was.
     */
    fun hide(text: String): Pair<String, Int> {
        val document = parsed(text) ?: JsonPrimitive(text)
        val names = linkedMapOf<String, String>()
        collect(document, null) { value -> names.getOrPut(value) { "$HIDDEN${names.size + 1}" } }
        if (names.isEmpty()) return text to 0
        val cleaned = replaced(document, null, names)
        return (if (cleaned is JsonPrimitive) cleaned.content else FORMAT.encodeToString(JsonElement.serializer(), cleaned)) to names.size
    }

    private val FORMAT = Json { prettyPrint = true }

    private fun parsed(text: String): JsonElement? = try {
        Json.parseToJsonElement(text).takeIf { it is JsonObject || it is JsonArray }
    } catch (_: SerializationException) {
        null
    }

    /** Looks at the values themselves and not at their written form, in which a line break is two more letters. */
    private fun collect(element: JsonElement, name: String?, found: (String) -> Unit) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) -> collect(value, key, found) }
            is JsonArray -> element.forEach { collect(it, name, found) }
            is JsonPrimitive -> when {
                !element.isString || element.content.isBlank() || element.content.startsWith(HIDDEN) -> Unit
                name != null && PRIVATE_NAME.containsMatchIn(name) -> found(element.content)
                else -> PRIVATE.flatMap { it.findAll(element.content) }.sortedBy { it.range.first }.forEach { found(it.groupValues.last()) }
            }
        }
    }

    private fun replaced(element: JsonElement, name: String?, names: Map<String, String>): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) -> replaced(value, key, names) })
        is JsonArray -> JsonArray(element.map { replaced(it, name, names) })
        is JsonPrimitive -> if (element.isString) JsonPrimitive(replaced(element.content, name, names)) else element
    }

    private fun replaced(text: String, name: String?, names: Map<String, String>): String {
        if (name != null && PRIVATE_NAME.containsMatchIn(name)) names[text]?.let { return it }
        // What is around a value first, because that also covers short ones; then every other place at which it stands.
        val inContext = PRIVATE.fold(text) { current, pattern ->
            pattern.replace(current) { found ->
                val (kept, value) = found.groupValues.takeLast(2)
                names[value]?.let { kept + it } ?: found.value
            }
        }
        return names.keys.filter { it.length >= CERTAIN_LENGTH }.sortedByDescending { it.length }
            .fold(inContext) { current, value -> current.replace(value, names.getValue(value)) }
    }
}
