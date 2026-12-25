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
    private val REPLACEMENT = Regex("$HIDDEN[0-9]{1,9}")

    /** Shorter values are only replaced where it is clear what they are: "test" may be a password and also a word. */
    private const val CERTAIN_LENGTH = 8

    private const val NAMES =
        "(?:password|passwd|passphrase|secret|token|api[_-]?key|credential|session[_-]?(?:id|key)|(?<![A-Za-z])(?:pwd|pin|otp)(?![A-Za-z]))"
    private val PRIVATE_NAME = Regex("(?i)$NAMES|authorization|cookie")

    /** What stands between a name and its value, also as it looks in JSON inside of JSON. */
    private const val IS = """\\{0,7}["']?\s{0,9}[:=]\s{0,9}"""

    /** What may stand in front of a credential and tells nothing. */
    private const val SCHEME = """(?:(?:bearer|basic|digest|token|negotiate|api-?key)\s{1,9}+)?+"""
    private const val HEADER = """(?:set-|proxy-)?(?:cookie2?|authorization)\s{0,9}"""

    // In each of them the last group is the private part. Every repetition has an end or never goes back, so a long text
    // without spaces does not take minutes.
    private val PRIVATE = listOf("""(?:$NAMES\w{0,200}+|cookie2?)$IS""" to "", "authorization$IS" to SCHEME).flatMap { (named, scheme) ->
        listOf(
            // In quotes: up to the quote that closes it, which is the one that opened it and not any other inside of it.
            Regex("""(?i)$named(\\{0,7})(["'])$scheme((?:(?!(?<!\\)\1\2)[\s\S])++)"""),
            // Without quotes it is one word. It may have a quote in the middle, but not at its end.
            Regex("""(?i)$named$scheme([^\s"',;&{}\[\]\\]++(?:["'][^\s"',;&{}\[\]\\]++)*+)"""),
        )
    } + listOf(
        // The names that are reserved for examples cannot belong to anybody.
        Regex("""(?i)(?<![a-z0-9._%+-])([a-z0-9._%+-]{1,64}@(?!example\.(?:com|org|net)\b)(?:[a-z0-9-]{1,63}\.){1,8}[a-z]{2,24})"""),
        Regex("""(eyJ[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]{8,}){1,4})"""),
        Regex("""(?i)\b(?:bearer|basic)\s{1,9}([a-z0-9._~+/-]{8,}=*)"""),
        // A header in quotes, or on a line of its own, where it goes on to the end whatever stands in it.
        Regex("""(?i)(\\{0,7})(["'])$HEADER:\s{0,9}$SCHEME((?:(?!(?<!\\)\1\2)[^\n])++)"""),
        Regex("""(?i)(?<![\w"'-])$HEADER:\s{0,9}$SCHEME([^\s"'\\][^\n]*+)"""),
        // As a field of an object, such as "Request(cookie=a=1; b=2, id=5)".
        Regex("""(?i)(?<![\w"'-])$HEADER=\s{0,9}$SCHEME([^\s"'\\,()\[\]{}][^\n"',()\[\]{}]*+)"""),
    )

    /**
     * @param text a JSON document, or any other text.
     * @return the text without private values, and how many different ones there were. Without any, it is [text] as it was.
     */
    fun hide(text: String): Pair<String, Int> {
        val document = parsed(text) ?: JsonPrimitive(text)
        val known = linkedSetOf<String>()
        visit(document, null) { value, name -> value.also { known += privateParts(it, name).map(it::substring) } }
        if (known.isEmpty()) return text to 0
        val certain = known.filter { it.length >= CERTAIN_LENGTH }
        val names = linkedMapOf<String, String>()
        val cleaned = visit(document, null) { value, name ->
            val places = privateParts(value, name) + certain.flatMap { placesOf(it, value) }
            buildString {
                var written = 0
                for (place in joined(places)) {
                    append(value, written, place.first)
                    append(names.getOrPut(value.substring(place)) { "$HIDDEN${names.size + 1}" })
                    written = place.last + 1
                }
                append(value, written, value.length)
            }
        }
        return (if (cleaned is JsonPrimitive) cleaned.content else FORMAT.encodeToString(JsonElement.serializer(), cleaned)) to names.size
    }

    private val FORMAT = Json { prettyPrint = true }

    private fun parsed(text: String): JsonElement? = try {
        Json.parseToJsonElement(text).takeIf { it is JsonObject || it is JsonArray }
    } catch (_: SerializationException) {
        null
    }

    /**
     * Every text of the document with the name it has there. It is about the values themselves and not their written form,
     * in which a line break is two more letters. A key that is one plain word is part of the format and stays; any other,
     * such as "Chat with ali@…", comes from a screen and is a text itself.
     */
    private fun visit(element: JsonElement, name: String?, change: (String, String?) -> String): JsonElement = when (element) {
        is JsonObject -> buildMap {
            for ((key, value) in element) {
                val newKey = if (key.all { it.isLetter() || it == '_' }) key else change(key, null)
                require(put(newKey, visit(value, key, change)) == null) { "Two elements have the same name once private values are hidden: $newKey" }
            }
        }.let(::JsonObject)
        is JsonArray -> JsonArray(element.map { visit(it, name, change) })
        is JsonPrimitive -> if (element.isString) JsonPrimitive(change(element.content, name)) else element
    }

    /** All of them are looked for in the text as it was. What lies in another one is hidden together with it. */
    private fun privateParts(text: String, name: String?): List<IntRange> {
        if (text.isBlank()) return emptyList()
        if (name != null && PRIVATE_NAME.containsMatchIn(name)) return listOf(text.indices).filterNot { REPLACEMENT.matches(text) }
        return joined(PRIVATE.flatMap { pattern -> pattern.findAll(text).mapNotNull { it.groups[it.groups.size - 1] } }.map { found ->
            // "User(token=abc)": the bracket belongs to what is around it.
            if (found.value.endsWith(")") && '(' !in found.value) found.range.first..<found.range.last else found.range
        }.filterNot { it.isEmpty() || REPLACEMENT.matches(text.substring(it)) })
    }

    private fun placesOf(value: String, text: String): List<IntRange> =
        generateSequence(text.indexOf(value)) { text.indexOf(value, it + value.length) }.takeWhile { it >= 0 }.map { it..<it + value.length }.toList()

    /** Places that overlap become one, from the beginning of the first to the end of the last. */
    private fun joined(places: List<IntRange>): List<IntRange> = buildList {
        for (place in places.sortedBy { it.first }) {
            val before = lastOrNull()
            if (before != null && place.first <= before.last) this[lastIndex] = before.first..maxOf(before.last, place.last) else add(place)
        }
    }
}
