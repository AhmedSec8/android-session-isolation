package com.ahmedsec8.sessionisolation.clientreport

import java.util.Properties

/** A report language the client can ask for. Nothing here looks at the system, the browser or the tested app. */
enum class Language(val code: String, val direction: String) {
    ARABIC("ar", "rtl"),
    ENGLISH("en", "ltr"),
    ;

    val fileName: String get() = "report.$code.html"

    companion object {
        private const val HELP = "Choose the language of the report: ar, en or both"

        /** @throws IllegalArgumentException if the client's choice is missing or unknown. There is no default on purpose. */
        fun choice(text: String?): List<Language> = when (text?.trim()?.lowercase()) {
            "ar" -> listOf(ARABIC)
            "en" -> listOf(ENGLISH)
            "both" -> entries
            null, "" -> throw IllegalArgumentException(HELP)
            else -> throw IllegalArgumentException("Unknown language \"$text\". $HELP")
        }
    }
}

class MissingTranslation(val key: String, val language: Language) :
    IllegalStateException("The ${language.code} dictionary has no text for \"$key\"")

/** One complete dictionary. A missing text is an error, never the other language. */
class Dictionary(val language: Language, private val texts: Map<String, String>) {
    val keys: Set<String> get() = texts.keys

    operator fun get(key: String): String = texts[key]?.takeIf { it.isNotBlank() } ?: throw MissingTranslation(key, language)

    /** The numbered texts key.1, key.2 and so on. */
    fun list(key: String): List<String> {
        val items = generateSequence(1) { it + 1 }.map { texts["$key.$it"] }.takeWhile { it != null }.filterNotNull().toList()
        return items.ifEmpty { throw MissingTranslation("$key.1", language) }
    }

    fun with(changes: Map<String, String?>): Dictionary =
        Dictionary(language, (texts + changes).mapNotNull { (key, text) -> text?.let { key to it } }.toMap())

    companion object {
        fun load(language: Language): Dictionary {
            val name = "/client-report/texts.${language.code}.properties"
            val stream = checkNotNull(Dictionary::class.java.getResourceAsStream(name)) { "$name is missing" }
            val properties = Properties().apply { stream.reader(Charsets.UTF_8).use(::load) }
            return Dictionary(language, properties.entries.associate { (key, text) -> "$key" to "$text" })
        }
    }
}
