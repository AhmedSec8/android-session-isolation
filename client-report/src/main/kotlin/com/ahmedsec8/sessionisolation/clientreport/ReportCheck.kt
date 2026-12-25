package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.ViolationKind
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

class ReportRejected(val language: Language, val problems: List<String>) :
    IllegalStateException("The ${language.code} report does not say what the record says:\n" + problems.joinToString("\n") { "- $it" })

/**
 * Reads a finished page back and compares it with the record it was made from: every result with its verdict, reason,
 * values and evidence, the counts, the comparison with an earlier run, the wording of the verdicts, and whether the
 * answer at the top is a yes, a no or neither. It cannot judge whether a sentence is well written; a person has to.
 */
internal object ReportCheck {
    /** An answer may start with yes or no only when exactly that was proven. */
    private val YES_AND_NO: Map<Language, Pair<String, String>> =
        mapOf(Language.ARABIC to ("نعم" to "لا"), Language.ENGLISH to ("Yes" to "No"))

    /** Written down here a second time on purpose. If a dictionary swaps two verdicts, this does not swap with it. */
    private val VERDICT_WORDS: Map<Language, Map<Verdict, String>> = mapOf(
        Language.ARABIC to mapOf(
            Verdict.PASS to "نجح",
            Verdict.FAIL to "فشل",
            Verdict.INCONCLUSIVE to "غير محسوم",
            Verdict.NOT_RUN to "لم يُشغَّل",
        ),
        Language.ENGLISH to mapOf(
            Verdict.PASS to "Passed",
            Verdict.FAIL to "Failed",
            Verdict.INCONCLUSIVE to "Inconclusive",
            Verdict.NOT_RUN to "Not run",
        ),
    )
    private val FOREIGN_LETTERS = mapOf(Language.ARABIC to Regex("[A-Za-z]+"), Language.ENGLISH to Regex("[\\u0600-\\u06FF]+"))
    private val NOT_PROSE = setOf("bdi", "style", "script")

    fun requireFaithful(page: String, record: RunRecord, language: Language) {
        val problems = problems(page, record, language)
        if (problems.isNotEmpty()) throw ReportRejected(language, problems)
    }

    fun problems(page: String, record: RunRecord, language: Language): List<String> = buildList {
        val root = parse(page)
        if (root.getAttribute("lang") != language.code || root.getAttribute("dir") != language.direction) add("wrong language or direction on the page")
        val elements = root.all()

        val shown = elements.filter { it.hasAttribute("data-key") }
        val facts = shown.map(::factsOf)
        val recorded = record.observations.map(::factsOf)
        (recorded - facts.toSet()).forEach { add("missing or different: $it") }
        (facts - recorded.toSet()).forEach { add("not in the record: $it") }
        facts.groupBy { it.first() }.filterValues { it.size > 1 }.keys.forEach { add("shown twice: $it") }

        for (element in shown) {
            val chip = element.all().firstOrNull { it.hasAttribute("data-chip") }
            if (chip?.getAttribute("data-chip") != element.getAttribute("data-verdict")) add("${element.getAttribute("data-key")} shows another verdict than it has")
        }
        for (chip in elements.filter { it.hasAttribute("data-chip") }) {
            val word = VERDICT_WORDS.getValue(language).getValue(Verdict.valueOf(chip.getAttribute("data-chip")))
            if (chip.textContent != word) add("${chip.getAttribute("data-chip")} is worded \"${chip.textContent}\"")
        }
        for (element in shown) quoted(element, record.observations.firstOrNull { it.key == element.getAttribute("data-key") })
            ?.let { add("${element.getAttribute("data-key")}: $it") }
        val compared = elements.filter { it.hasAttribute("data-retest") }
        val comparison = record.retestOf?.takeIf { it.sameContract }?.cases.orEmpty().map(::retestFact)
        if (compared.map { it.getAttribute("data-retest") }.sorted() != comparison.sorted()) add("the comparison with the earlier run differs from the record")
        for (row in compared) {
            val chips = row.all().filter { it.hasAttribute("data-chip") }.joinToString(" to ") { it.getAttribute("data-chip") }
            if (!row.getAttribute("data-retest").endsWith(": $chips")) add("${row.getAttribute("data-retest")} is shown as $chips")
        }
        for (layer in Layer.entries) {
            val answer = elements.firstOrNull { it.getAttribute("data-answer") == "$layer" }
            if (answer == null) add("no answer for $layer") else addAll(answerProblems(answer, LayerSummary(record, layer), language))
        }
        val foreign = FOREIGN_LETTERS.getValue(language)
        root.prose().mapNotNull { text -> foreign.find(text)?.let { "\"${it.value}\" in \"${text.trim()}\"" } }
            .distinct().forEach { add("text in another language: $it") }
        PLACEHOLDER_LEFT.findAll(root.prose().joinToString("\n")).map { it.value }.distinct().forEach { add("unfilled placeholder $it") }
    }

    /** The top of the page, as a reader sees it. */
    private fun answerProblems(answer: Element, summary: LayerSummary, language: Language): List<String> = buildList {
        val parts = answer.all()
        fun numbers(attribute: String) = parts.filter { it.hasAttribute(attribute) }.map { shown -> NUMBER.findAll(shown.textContent).map { it.value.toInt() }.toList() }
        if (parts.first { it.hasAttribute("data-chip") }.getAttribute("data-chip") != "${summary.verdict}") add("${summary.layer} has another verdict at the top")
        if (numbers("data-passed") != listOf(listOf(summary.passed, summary.planned.size))) add("wrong count for ${summary.layer}")
        if (numbers("data-not-run") != (if (summary.notRun == 0) emptyList() else listOf(listOf(summary.notRun)))) add("wrong count of cases not run for ${summary.layer}")
        val further = if (summary.furtherChecks == 0) emptyList() else listOf(listOf(summary.furtherPassed, summary.furtherChecks))
        if (numbers("data-further") != further) add("wrong count of further checks for ${summary.layer}")
        val (yes, no) = YES_AND_NO.getValue(language)
        val firstWord = parts.first { it.getAttribute("class") == "lead" }.textContent.takeWhile { it.isLetter() }
        val expected = when (summary.answer) {
            "PASS" -> no
            "OTHER_USERS_DATA" -> yes
            else -> null
        }
        if (if (expected != null) firstWord != expected else firstWord == yes || firstWord == no) {
            add("${summary.layer} is ${summary.answer}, and the answer starts with \"$firstWord\"")
        }
    }

    /** Whether the names and values a reader sees are the recorded ones, in the order the sentences need. */
    private fun quoted(shown: Element, observation: Observation?): String? {
        val first = observation?.firstDifference?.takeIf { observation.verdict == Verdict.FAIL } ?: return null
        fun quotes(attribute: String) = shown.all().firstOrNull { it.hasAttribute(attribute) }?.all()?.map { it.textContent }
        val involved = observation.differences.flatMap {
            when (ViolationKind.valueOf(it.kind)) {
                ViolationKind.OTHER_USERS_DATA, ViolationKind.OWN_OLDER_DATA -> listOf(it.ownerSession, it.activeSession)
                ViolationKind.DATA_AFTER_SIGN_OUT, ViolationKind.OLD_ERROR -> listOf(it.ownerSession)
                else -> emptyList()
            }
        }
        val named = quotes("data-observed")
        if (named != involved) return "names $named instead of $involved"
        val quoted = quotes("data-first")
        val expected = listOf("${first.step}", printable(first.value))
        return if (quoted != expected && (quoted != null || observation.role != Role.COMPARISON)) "shows $quoted instead of $expected" else null
    }

    /** Every relative link and picture on the page. */
    fun localLinks(page: String): List<String> = parse(page).all().flatMap { listOf(it.getAttribute("href"), it.getAttribute("src")) }
        .filter { it.isNotEmpty() && !it.startsWith("data:") }.distinct()

    private val PLACEHOLDER_LEFT = Regex("\\{\\w+\\}")
    private val NUMBER = Regex("\\d+")

    private fun factsOf(element: Element): List<String> =
        listOf("key", "role", "verdict", "reason", "differences", "value", "evidence").map { element.getAttribute("data-$it") }

    private fun factsOf(observation: Observation): List<String> = listOf(
        observation.key, "${observation.role}", "${observation.verdict}", observation.reasonCode, differencesFact(observation),
        printable(observation.firstDifference?.value ?: ""), observation.evidence.joinToString(" "),
    )

    private fun parse(page: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(page.substringAfter('\n')))).documentElement
    }

    private fun Element.all(): List<Element> = getElementsByTagName("*").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    /** Text and picture descriptions a reader sees, without names, codes and quoted values. */
    private fun Node.prose(): List<String> {
        if (this is Element && tagName in NOT_PROSE) return emptyList()
        val own = if (nodeType == Node.TEXT_NODE) listOf(nodeValue) else emptyList()
        val alt = (this as? Element)?.getAttribute("alt")?.takeIf { it.isNotEmpty() }
        val children = (0 until childNodes.length).flatMap { childNodes.item(it).prose() }
        return own + listOfNotNull(alt) + children
    }
}
