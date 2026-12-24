package com.ahmedsec8.sessionisolation.clientreport

import java.util.Properties

/** A report language the client can ask for. Nothing here looks at the system, the browser or the tested app. */
enum class Language(val code: String, val direction: String, val ownName: String) {
    ARABIC("ar", "rtl", "العربية"),
    ENGLISH("en", "ltr", "English"),
    ;

    companion object {
        private val NAMES = mapOf(
            "ar" to ARABIC, "arabic" to ARABIC, "عربي" to ARABIC, "العربية" to ARABIC,
            "en" to ENGLISH, "english" to ENGLISH, "انجليزي" to ENGLISH, "إنجليزي" to ENGLISH, "الإنجليزية" to ENGLISH,
        )

        /**
         * The languages of one report, in the order they were named: `ar`, `en`, or `en,ar`. Without a choice the report has
         * both, and whoever opens it picks one. No language is ever guessed from the computer.
         */
        fun choice(text: String?): List<Language> {
            val named = text.orEmpty().trim().lowercase().split(',', ' ', '+', '،').filter { it.isNotEmpty() }
            if (named.isEmpty() || named.any { it == "both" || it == "all" }) return entries
            val known = named.mapNotNull { NAMES[it] }.distinct()
            if (named.any { it !in NAMES }) println("There is no report in \"$text\", only in Arabic (ar) and English (en).")
            return known.ifEmpty { entries }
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
