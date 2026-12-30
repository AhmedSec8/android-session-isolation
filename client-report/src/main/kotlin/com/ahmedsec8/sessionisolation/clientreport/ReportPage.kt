package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.ScreenDevice
import com.ahmedsec8.sessionisolation.Verdict
import java.time.OffsetDateTime
import java.util.Base64
import java.util.Locale

/** Text that is already safe to put into the page. */
internal class Html(val markup: String) {
    override fun toString(): String = markup
}

internal fun escaped(text: String): Html = Html(
    buildString(text.length) {
        for (char in printable(text)) when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            // In an attribute, an XML reader turns these into spaces unless they are written like this.
            '\t', '\n', '\r' -> append("&#").append(char.code).append(';')
            else -> append(char)
        }
    },
)

/** Most control characters and half a letter: an app can show them, and a page has no way to write them. */
private val NOT_IN_XML = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]|[\\uD800-\\uDBFF](?![\\uDC00-\\uDFFF])|(?<![\\uD800-\\uDBFF])[\\uDC00-\\uDFFF]")

/** A recorded text as it can stand on a page. */
internal fun printable(text: String): String = NOT_IN_XML.replace(text, "\uFFFD")

/** What was proven, and at which step of the recording, for [ReportCheck]. */
internal fun differencesFact(observation: Observation): String = observation.differences.joinToString(" ") { "${it.kind}@${it.step}" }

/** One line of the retest table as a fact, for [ReportCheck]. */
internal fun retestFact(case: RetestCase): String =
    "${case.caseId}/${case.attemptId}/${case.layer}/${case.adapter}: ${case.before} to ${case.after}"

/** A name, number, time or path. Keeps its own direction inside Arabic text, and is exempt from the language check. */
internal fun isolated(text: Any): Html {
    val short = if ("$text".length <= 16) " class=\"short\"" else ""
    return Html("<bdi dir=\"ltr\"$short>${escaped("$text")}</bdi>")
}

/**
 * Renders one language. Everything shown comes from [record]; every sentence comes from [texts].
 *
 * The markup is also well-formed XML, so [ReportCheck] can read the finished page back.
 */
internal class ReportPage(
    private val record: RunRecord,
    private val texts: Dictionary,
    private val lostFiles: Set<String>,
    /** Pictures are part of the page, so it can be sent as a single file. */
    private val embedded: (Attachment) -> String?,
) {
    private val files = record.attachments.associateBy { it.id }
    private val state = LayerSummary(record, Layer.STATE)
    private val screen = LayerSummary(record, Layer.SCREEN)
    private val screenOnly = record.observations.none { it.layer == Layer.STATE && it.verdict != Verdict.NOT_RUN }

    /** The page in one language. */
    fun render(): String = document(listOf(this))

    private val content: String by lazy {
        val language = texts.language
        buildString {
            append("<main lang=\"${language.code}\" dir=\"${language.direction}\">")
            sections()
            append("</main>")
        }
    }

    private fun StringBuilder.sections() {
        header()
        timelines()
        cases()
        secondAdapter()
        retest()
        comparison()
        additional()
        limits()
        aboutTheRun()
    }

    // --- Sections ----------------------------------------------------------------------------------------------------

    private fun StringBuilder.header() {
        append("<header>")
        val started = OffsetDateTime.parse(record.startedAt)
        append("<p class=\"dim\">${t("header.about", isolated(record.project), isolated(record.build.version), day(started))}</p>")
        append("<h1>${t("h1")}</h1><div class=\"answers\">")
        for (summary in listOf(state, screen)) {
            append("<section class=\"answer\" data-answer=\"${summary.layer}\"><h2 class=\"named\">${t("layer.${summary.layer}")} ${chip(summary.verdict)}</h2>")
            append("<p class=\"dim\">${t("layer.${summary.layer}.help")}</p>")
            append("<p class=\"lead\">${t("answer.${summary.layer}.${summary.answer}")}</p>")
            append("<p data-passed=\"${summary.passed}\" data-planned=\"${summary.planned.size}\">")
            append("${t("count", isolated(summary.passed), isolated(summary.planned.size))}</p>")
            if (summary.notRun > 0) append("<p class=\"dim\" data-not-run=\"${summary.notRun}\">${t("count.not_run", isolated(summary.notRun))}</p>")
            if (summary.furtherChecks > 0) {
                append("<p class=\"dim\" data-further-passed=\"${summary.furtherPassed}\" data-further=\"${summary.furtherChecks}\">")
                append("${t("count.further", isolated(summary.furtherPassed), isolated(summary.furtherChecks))}</p>")
            }
            append("</section>")
        }
        append("</div><dl class=\"facts\">")
        fact("next.heading", t("next.${nextStep()}"))
        val lost = lostFiles.mapNotNull { files[it]?.shownName }
        fact(
            "package.heading",
            if (lost.isEmpty()) t("package.COMPLETE") else t("package.INCOMPLETE", Html(lost.joinToString("${t("comma")} ") { isolated(it).markup })),
        )
        append("</dl></header>")
    }

    /** The worse layer decides. A layer that never ran is a gap of its own, even if the other one passed. */
    private fun nextStep(): String = listOf(state, screen).mapNotNull { it.worstFailure }.ifEmpty { null }
        ?.let { failures -> if (failures.any { it.reasonCode in LayerSummary.FROM_ENDED_SESSIONS }) "FAIL_DATA" else "FAIL_FUNCTION" }
        ?: "INCONCLUSIVE".takeIf { state.hasGaps || screen.hasGaps }
        ?: listOf(state, screen).map { it.answer }.firstOrNull { it == "PARTLY_RUN" || it == "NOT_RUN" }
        ?: "PASS"

    private fun StringBuilder.timelines() {
        val own = record.observations.filter { it.role != Role.COMPARISON && it.timeline != null }
        val planned = own.filter { it.role == Role.PRODUCT && it.adapter == record.mainAdapter }
        val subject = planned.firstOrNull { it.verdict == Verdict.FAIL } ?: own.firstOrNull { it.verdict == Verdict.FAIL }
            ?: planned.firstOrNull() ?: return
        append("<section><h2>${t("timeline.heading")}</h2><h3>${timelineTitle(subject)}</h3><p>${t("session.help")}</p><p>${t("timeline.help")}</p>")
        own.filter { it.caseId == subject.caseId && it.attemptId == subject.attemptId && it.adapter == subject.adapter }.forEach { timeline(it) }
        append("</section>")
    }

    private fun timelineTitle(subject: Observation): Html {
        if (subject.role == Role.ADDITIONAL) return t("extra.${subject.caseId}.title")
        val title = t("timeline.case", isolated(subject.caseId), t("case.${subject.caseId}.title"))
        return if (subject.adapter == record.mainAdapter) title else Html("$title${t("comma")} ${adapter(subject.adapter)}")
    }

    private fun StringBuilder.timeline(observation: Observation) {
        val timeline = observation.timeline ?: return
        fun place(from: Int, until: Int) = String.format(
            Locale.ROOT, "inset-inline-start:%.2f%%;inline-size:%.2f%%",
            100.0 * (from - 1) / timeline.steps, 100.0 * (until - from) / timeline.steps,
        )
        append("<figure><figcaption class=\"named\">${t("layer.${observation.layer}")} ${chip(observation.verdict)}</figcaption><div class=\"lanes\">")
        for (lane in timeline.lanes) {
            append("<div class=\"lane-name\">${t("lane.${lane.name}")}</div><div class=\"lane\">")
            for (segment in lane.segments) {
                val session = segment.session
                val style = if (session == null) "none" else "person-${session.first().lowercase()}${if (session.endsWith("1")) "" else " later"}"
                val text = session?.let(::isolated) ?: t(if (lane.name == LaneName.SIGNED_IN) "lane.nobody" else "lane.empty")
                val share = (segment.until - segment.from).toDouble() / timeline.steps
                val fits = share >= if (session == null) 0.12 else 0.06
                // The frame around the first difference would cover the name in the bar.
                val framed = if (lane.name != LaneName.SIGNED_IN && observation.firstDifference?.step == segment.from) " framed" else ""
                append("<span class=\"$style$framed\" style=\"${place(segment.from, segment.until)}\">${if (fits) text else ""}</span>")
            }
            val difference = observation.firstDifference
            if (lane.name != LaneName.SIGNED_IN && difference != null) {
                append("<b style=\"${place(difference.step, difference.step + 1)}\"></b>")
            }
            append("</div>")
        }
        append("</div><ol class=\"marks\">")
        timeline.marks.forEach { mark ->
            val session = mark.session
            append("<li>${if (session == null) t("mark.${mark.code}") else t("mark.${mark.code}", isolated(session))}</li>")
        }
        append("</ol></figure>")
    }

    private fun StringBuilder.cases() {
        append("<section><h2>${t("cases.heading")}</h2>")
        if (!screenOnly) append("<p>${t("values.help", isolated("[syn:s1:r2]"), isolated("user-a"), isolated("user-b"))}</p>")
        val firstFailure = PLANNED_CASES.firstOrNull { id -> listOf(state, screen).any { it.verdicts[id] == Verdict.FAIL } }
        for (caseId in PLANNED_CASES) {
            val observations = record.observations
                .filter { it.role == Role.PRODUCT && it.adapter == record.mainAdapter && it.caseId == caseId }
            append("<details class=\"case\"${if (caseId == firstFailure) " open=\"open\"" else ""}><summary><h3>${isolated(caseId)} ${t("case.$caseId.title")}</h3><span class=\"chips\">")
            for (summary in listOf(state, screen)) {
                summary.verdicts[caseId]?.let { append("<span>${t("layer.${summary.layer}")} ${chip(it)}</span>") }
            }
            append("</span></summary><dl class=\"facts\">")
            fact("case.steps", Html("<ol>" + texts.list("case.$caseId.step").joinToString("") { "<li>${fill(it)}</li>" } + "</ol>"))
            fact("case.expected", t("case.$caseId.expected"))
            append("</dl>")
            observations.forEach { observation(it) }
            append("</details>")
        }
        append("</section>")
    }

    private fun StringBuilder.observation(observation: Observation) {
        append("<section class=\"observation\" ${attributes(observation)}><h4 class=\"named\"><span>${t("layer.${observation.layer}")}")
        if (record.observations.count { it.role == observation.role && it.caseId == observation.caseId && it.layer == observation.layer && it.adapter == observation.adapter } > 1) {
            append("${t("comma")} ${t("case.attempt", isolated(observation.attemptId.substringAfter('-')))}")
        }
        append("</span> ${chip(observation.verdict)}</h4><dl class=\"facts\">")
        fact("case.observed", Html("<span data-observed=\"\">${observed(observation)}</span>"))
        if (observation.verdict == Verdict.FAIL) failure(observation) else fact("case.recommendation", t(if (observation.reasonCode == REASON_NO_CODE) "recommendation.NO_CODE" else "recommendation.${observation.verdict}"))
        fact("case.evidence", evidence(observation))
        append("</dl></section>")
    }

    private fun StringBuilder.failure(observation: Observation) {
        observation.firstDifference?.let {
            val text = t("case.first.${observation.layer}", isolated(it.step), isolated(it.value))
            fact("case.first", Html("<span data-first=\"\">$text</span>"))
        }
        if (observation.missing.isNotEmpty()) fact("case.missing", missing(observation))
        fact("case.impact", Html(observation.differences.joinToString(" ") { impact(it.kind, observation.layer).markup }))
        val priority = priorityOf(observation.reasonCode)
        fact("case.priority", Html("${t("priority.$priority")} (${t("priority_reason.$priority")})"))
        fact("case.recommendation", t("recommendation.${observation.reasonCode}"))
    }

    private fun impact(code: String, layer: Layer): Html {
        val specific = "impact.$code.$layer"
        return t(if (specific in texts.keys) specific else "impact.$code")
    }

    private fun observed(observation: Observation): Html = when (observation.verdict) {
        Verdict.PASS -> {
            val specific = listOf("${observation.reasonCode}.${observation.caseId}", observation.reasonCode, observation.caseId)
            t(specific.map { "ok.${observation.layer}.$it" }.firstOrNull { it in texts.keys } ?: "ok.${observation.layer}")
        }
        Verdict.FAIL -> Html(
            observation.differences.joinToString(" ") {
                t("fail.${observation.layer}.${it.kind}", isolated(it.ownerSession ?: "-"), isolated(it.activeSession ?: "-")).markup
            },
        )
        Verdict.INCONCLUSIVE, Verdict.NOT_RUN -> missing(observation)
    }

    private fun missing(observation: Observation): Html =
        Html(observation.missing.ifEmpty { listOf(observation.reasonCode) }.joinToString(" ") { t("missing.$it").markup })

    private fun evidence(observation: Observation): Html {
        val attached = observation.evidence.mapNotNull(files::get)
        if (attached.isEmpty()) return t("case.evidence.none")
        val (pictures, documents) = attached.partition { it.kind == AttachmentKind.SCREENSHOT }
        return Html(
            buildString {
                if (pictures.isNotEmpty()) {
                    append("<div class=\"pictures\">")
                    pictures.forEach { append(picture(it)) }
                    append("</div>")
                    pictures.firstNotNullOfOrNull { it.uiLocale }
                        ?.let { append("<p class=\"dim\">${t("evidence.image.language", languageName(it))}</p>") }
                }
                documents.forEach { append(recording(it)) }
            },
        )
    }

    /** Names the file instead of linking to it: a link would lead nowhere once the page is sent on its own. */
    private fun recording(file: Attachment): String =
        if (file.id in lostFiles) "<p class=\"lost\">${t("evidence.lost", isolated(file.shownName))}</p>"
        else "<p class=\"dim\">${t("evidence.${file.kind}", isolated(file.path))}</p>"

    private fun picture(file: Attachment): String {
        val moment = t("checkpoint.${checkNotNull(file.checkpoint) { "${file.id} has no checkpoint" }}")
        val source = embedded(file)
        if (file.id in lostFiles || source == null) return "<figure class=\"lost\">${t("evidence.lost", isolated(file.shownName))}</figure>"
        val alt = texts["evidence.image.alt"].replace("{0}", texts["checkpoint.${file.checkpoint}"])
        return "<figure><img src=\"$source\" alt=\"${escaped(alt)}\" /><figcaption>$moment</figcaption></figure>"
    }

    private fun StringBuilder.secondAdapter() {
        val others = record.observations.filter { it.role == Role.PRODUCT && it.adapter != record.mainAdapter }
        if (others.isEmpty()) return
        append("<section><h2>${t("adapter.heading")}</h2><p>${t("adapter.intro")}</p>")
        resultList(others) { Html("${isolated(it.caseId)} ${adapter(it.adapter)}") }
        append("</section>")
    }

    private fun StringBuilder.additional() {
        val extra = record.observations.filter { it.role == Role.ADDITIONAL }
        if (extra.isEmpty()) return
        val twoThreads = if (Scenario.entries.any { it.needsTwoThreads && it.name in extra.map { check -> check.caseId } }) " ${t("additional.two_threads")}" else ""
        append("<section><h2>${t("additional.heading")}</h2><p>${t("additional.intro")}$twoThreads</p>")
        resultList(extra) { check ->
            val several = extra.count { it.caseId == check.caseId } > 1
            val which = if (several) "${t("comma")} ${t("extra.attempt", isolated(check.attemptId.substringAfterLast('-')))}" else ""
            Html("${t("extra.${check.caseId}.title")}$which")
        }
        append("</section>")
    }

    private fun StringBuilder.comparison() {
        val broken = record.observations.filter { it.role == Role.COMPARISON }
        if (broken.isEmpty()) return
        append("<section class=\"comparison\"><h2>${t("comparison.heading")}</h2><p>${t("comparison.intro")}</p>")
        append("<p>${t("comparison.found", isolated(broken.count { it.verdict == Verdict.FAIL }), isolated(broken.size))}</p>")
        // Closed at first: a reader who only looks for red must not take these for problems of the product.
        append("<details><summary class=\"dim\">${t("case.details")}</summary>")
        resultList(broken) { Html("${isolated(it.caseId)} ${adapter(it.adapter)}${t("comma")} ${t("layer.${it.layer}")}") }
        append("</details>")
        record.toolChecks?.let {
            append("<h3>${t("tool.heading")}</h3><p>${t("tool.text", isolated(it.asPredicted), isolated(it.total))}</p>")
        }
        append("</section>")
    }

    private fun StringBuilder.resultList(observations: List<Observation>, name: (Observation) -> Html) {
        append("<ul class=\"results\">")
        for (observation in observations) {
            append("<li ${attributes(observation)}><div class=\"named\"><b>${name(observation)}</b> ${chip(observation.verdict)}</div>")
            append("<p data-observed=\"\">${observed(observation)}</p>")
            append("<details><summary>${t("case.details")}</summary>")
            if (observation.verdict == Verdict.FAIL && observation.role != Role.COMPARISON) {
                append("<dl class=\"facts\">")
                failure(observation)
                append("</dl>")
            }
            val file = observation.evidence.mapNotNull(files::get)
            val last = file.lastOrNull { it.kind == AttachmentKind.SCREENSHOT }
            if (last != null) append("<div class=\"pictures\">${picture(last)}</div>")
            file.filter { it.kind != AttachmentKind.SCREENSHOT }.forEach { append(recording(it)) }
            append("</details></li>")
        }
        append("</ul>")
    }

    private fun StringBuilder.retest() {
        val earlier = record.retestOf ?: return
        append("<section><h2>${t("retest.heading")}</h2><p>${t("retest.intro", isolated(earlier.runId), isolated(earlier.build.version), variant(earlier.build.variant))}</p>")
        if (!earlier.sameContract) {
            append("<p>${t("retest.other_contract")}</p></section>")
            return
        }
        append("<table><thead><tr><th>${t("retest.case")}</th><th>${t("retest.before")}</th><th>${t("retest.after")}</th><th>${t("retest.change")}</th></tr></thead><tbody>")
        for (case in earlier.cases.sortedWith(compareBy({ it.adapter != record.mainAdapter }, { it.layer }, { it.attemptId }))) {
            val where = if (case.adapter == record.mainAdapter) "" else "${adapter(case.adapter)}${t("comma")} "
            val hasOrders = earlier.cases.count { it.caseId == case.caseId && it.layer == case.layer && it.adapter == case.adapter } > 1
            val order = if (hasOrders) "${t("comma")} ${t("case.attempt", isolated(case.attemptId.substringAfter('-')))}" else ""
            append("<tr data-retest=\"${escaped(retestFact(case))}\"><th scope=\"row\">${isolated(case.caseId)} $where${t("layer.${case.layer}")}$order</th>")
            append("<td>${chip(case.before)}</td><td>${chip(case.after)}</td><td>${t("retest.${changeOf(case)}")}</td></tr>")
        }
        append("</tbody></table>")
        if (earlier.build.variant == "vulnerable" && record.build.variant == "fixed") append("<p class=\"dim\">${t("retest.demo")}</p>")
        append("</section>")
    }

    private fun changeOf(case: RetestCase): String = when {
        case.before == Verdict.FAIL && case.after == Verdict.PASS -> "FIXED"
        case.before == Verdict.FAIL && case.after == Verdict.FAIL -> "STILL_FAILING"
        case.before == Verdict.PASS && case.after == Verdict.FAIL -> "NEW_FAILURE"
        case.before == case.after -> "UNCHANGED"
        else -> "OTHER"
    }

    private fun StringBuilder.limits() {
        append("<section><h2>${t("limits.heading")}</h2><ul>")
        if (screenOnly) {
            append("<li>${t("limits.screen_only")}</li>")
        } else {
            append("<li>${t("limits.state")}</li>")
            if (record.observations.none { result -> Scenario.entries.any { it.needsTwoThreads && it.name == result.caseId } }) append("<li>${t("limits.one_thread")}</li>")
        }
        if (screen.answer != "NOT_RUN") append("<li>${t("limits.screen")}</li>")
        texts.list("limits").forEach { append("<li>${fill(it)}</li>") }
        append("</ul></section>")
        if (record.notes.isEmpty()) return
        append("<section><h2>${t("notes.heading")}</h2>")
        for (note in record.notes) {
            val text = when (texts.language) {
                Language.ARABIC -> note.ar
                Language.ENGLISH -> note.en
            }
            append("<p>${escaped(text ?: throw MissingTranslation("notes", texts.language))}</p>")
        }
        append("</section>")
    }

    private fun StringBuilder.aboutTheRun() {
        val build = record.build
        append("<section><h2>${t("meta.heading")}</h2><dl class=\"facts\">")
        fact("meta.project", isolated(record.project))
        fact("meta.build", Html("${isolated(build.version)}${t("comma")} ${variant(build.variant)}"))
        val dirty = if (build.uncommittedChanges == true) " ${t("meta.revision.dirty")}" else ""
        fact("meta.revision", Html("${build.revision?.take(SHORT_REVISION)?.let(::isolated) ?: t("meta.revision.none")}$dirty"))
        fact("meta.run", isolated(record.runId))
        val started = OffsetDateTime.parse(record.startedAt)
        val time = String.format(Locale.ROOT, "%02d:%02d", started.hour, started.minute)
        fact("meta.time", Html("${day(started)}${t("comma")} ${isolated(time)} (${isolated(record.timeZone)})"))
        fact("meta.environment", isolated(record.environment))
        val devices = record.devices.map(::device)
        fact("meta.device", if (devices.isEmpty()) t("meta.device.none") else Html(devices.joinToString("<br />")))
        fact("meta.contract", isolated(record.contractVersion))
        append("</dl>")
        record.repeatCommand?.let { command ->
            append("<h2>${t("repeat.heading")}</h2>")
            for ((key, option) in listOf("repeat.state" to "", "repeat.device" to " -Pdevice")) {
                append("<p>${t(key)}</p><pre dir=\"ltr\"><bdi>${"$command$option".split(' ').joinToString(" ") { "<span class=\"whole\">${escaped(it)}</span>" }}</bdi></pre>")
            }
        }
        append("</section>")
    }

    private fun device(device: ScreenDevice): String = t(
        "device.text",
        isolated(listOf(device.manufacturer, device.model).filter { it != "unknown" }.joinToString(" ")), isolated(device.android),
        t(if (device.emulator) "device.emulator" else "device.physical"), languageName(device.locale),
    ).markup

    // --- Building blocks ---------------------------------------------------------------------------------------------

    /** What [ReportCheck] reads back. Codes, never translated words. */
    private fun attributes(observation: Observation): String = buildString {
        append("data-key=\"${escaped(observation.key)}\" data-role=\"${observation.role}\" data-verdict=\"${observation.verdict}\" ")
        append("data-reason=\"${observation.reasonCode}\" data-differences=\"${differencesFact(observation)}\" ")
        append("data-value=\"${escaped(observation.firstDifference?.value ?: "")}\" data-evidence=\"${escaped(observation.evidence.joinToString(" "))}\"")
    }

    private fun day(date: OffsetDateTime) =
        Html("<span class=\"whole\">${t("date", isolated(date.dayOfMonth), t("month.${date.monthValue}"), isolated(date.year))}</span>")

    /** What the language of the tested app is called in the language of the report. */
    private fun languageName(tag: String): Html =
        isolated(Locale.forLanguageTag(tag).getDisplayLanguage(Locale.forLanguageTag(texts.language.code)).ifEmpty { tag })

    private fun chip(verdict: Verdict) = "<span class=\"verdict $verdict\" data-chip=\"$verdict\">${t("verdict.$verdict")}</span>"

    private fun variant(name: String): Html = if ("variant.$name" in texts.keys) t("variant.$name") else isolated(name)

    private fun adapter(name: String): Html = if ("adapter.$name" in texts.keys) t("adapter.$name") else isolated(name)

    private fun StringBuilder.fact(key: String, value: Html) {
        append("<div><dt>${t(key)}</dt><dd>$value</dd></div>")
    }

    private fun t(key: String, vararg values: Html): Html = fill(texts[key], *values)

    /** The dictionary's text is escaped first, so only [values] can bring markup in, and those are safe already. */
    private fun fill(text: String, vararg values: Html): Html {
        val placeholders = values.withIndex().associate { "${it.index}" to it.value } +
            listOf("A1", "A2", "B1").associateWith(::isolated)
        return Html(PLACEHOLDER.replace(escaped(text).markup) { match -> placeholders[match.groupValues[1]]?.markup ?: match.value })
    }

    companion object {
        private const val SHORT_REVISION = 12
        private val PLACEHOLDER = Regex("\\{(\\w+)\\}")
        private const val SCRIPT = "addEventListener('beforeprint',()=>document.querySelectorAll('details').forEach(d=>{d.open=true}));" +
            "addEventListener('click',e=>e.target.closest('.pictures figure')?.classList.toggle('large'))"

        /** One file with everything in it. With two languages the reader switches between them at the top, without a script. */
        fun document(pages: List<ReportPage>): String = buildString {
            val languages = pages.map { it.texts.language }
            val first = languages.first()
            append("<!DOCTYPE html>\n<html lang=\"${first.code}\" dir=\"${first.direction}\"><head><meta charset=\"utf-8\" />")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\" />")
            append("<title>${pages.first().t("title")}</title><style>${fonts(Language.ARABIC in languages)}${text("report.css")}</style></head><body>")
            if (languages.size > 1) {
                for (language in languages) {
                    val chosen = if (language == first) " checked=\"checked\"" else ""
                    append("<input class=\"switch\" type=\"radio\" name=\"language\" id=\"show-${language.code}\"$chosen />")
                }
                append("<nav class=\"languages\">")
                for (language in languages) append("<label for=\"show-${language.code}\" lang=\"${language.code}\">${language.ownName}</label>")
                append("</nav>")
            }
            pages.forEach { append(it.content) }
            append("<script>$SCRIPT</script></body></html>\n")
        }

        /**
         * Ordinary letters, and the same ones on every computer and phone: the Naskh of printed Arabic, and a Latin with the
         * shapes and widths of Arial. Naskh letters are small for their size, so they are drawn a little larger.
         */
        private fun fonts(arabic: Boolean): String {
            val latin = listOf("Arimo" to "Arimo-Regular", "Arimo" to "Arimo-Bold")
            val naskh = listOf("Noto Naskh Arabic" to "NotoNaskhArabic-Regular", "Noto Naskh Arabic" to "NotoNaskhArabic-Bold")
            return (if (arabic) latin + naskh else latin).joinToString("") { (family, file) ->
                val weight = if (file.endsWith("Bold")) 700 else 400
                val size = if (family == "Arimo") "" else "size-adjust:112%;"
                val data = Base64.getEncoder().encodeToString(resource("fonts/$file.woff2"))
                "@font-face{font-family:\"$family\";font-weight:$weight;${size}src:url(data:font/woff2;base64,$data) format(\"woff2\")}\n"
            }
        }

        private fun text(name: String): String = resource(name).decodeToString()

        private fun resource(name: String): ByteArray =
            checkNotNull(ReportPage::class.java.getResourceAsStream("/client-report/$name")) { "$name is missing" }.use { it.readBytes() }
    }
}
