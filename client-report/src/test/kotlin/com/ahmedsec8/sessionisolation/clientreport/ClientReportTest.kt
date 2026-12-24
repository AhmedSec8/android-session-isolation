package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.EvidenceGap
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.ScreenCheckpoint
import com.ahmedsec8.sessionisolation.ScreenGap
import com.ahmedsec8.sessionisolation.ScreenJudge
import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.ViolationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ClientReportTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val correct by lazy { stateResults(SampleApp.CORRECT) }
    private val unguarded by lazy { stateResults(SampleApp.UNGUARDED) }
    private val cleanScreens by lazy { screenResults(temporary.newFolder().toPath()) }

    private fun folder(results: List<Observed>, record: RunRecord = recordOf(results)) =
        ReportFolder(temporary.newFolder().toPath()).apply { writeRecord(record, contentOf(results)) }

    private fun pages(results: List<Observed>, record: RunRecord = recordOf(results)): Map<Language, String> =
        folder(results, record).writeReports(Language.entries).let { files -> Language.entries.zip(files.map { it.readText() }).toMap() }

    private fun String.answer(layer: Layer): String =
        substringAfter("data-answer=\"$layer\"").substringAfter("class=\"lead\">").substringBefore("</p>")

    /** Changes one result of a finished record, the way somebody with an editor could. */
    private fun ReportFolder.edit(change: (RunRecord) -> RunRecord) = recordFile.writeText(change(RunRecord.parse(recordFile.readText())).toJson())

    private fun RunRecord.withResult(attemptId: String, layer: Layer = Layer.STATE, change: (Observation) -> Observation) =
        copy(observations = observations.map { if (it.attemptId == attemptId && it.layer == layer) change(it) else it })

    /** One page straight from a record, for results that no sample app produces. */
    private fun page(record: RunRecord, language: Language): String =
        ReportPage(record, Dictionary.load(language), emptySet(), null) { "data:image/png;base64," }.render()
            .also { ReportCheck.requireFaithful(it, record, language) }

    // --- The client chooses the language ------------------------------------------------------------------------------

    @Test
    fun `there is no language until the client names one`() {
        for (missing in listOf(null, "", " ")) assertThrows(IllegalArgumentException::class.java) { Language.choice(missing) }
        assertThrows(IllegalArgumentException::class.java) { Language.choice("fr") }
        assertEquals(listOf(Language.ARABIC), Language.choice("ar"))
        assertEquals(listOf(Language.ENGLISH), Language.choice("EN"))
        assertEquals(Language.entries.toList(), Language.choice("both"))
    }

    @Test
    fun `the language of the computer changes nothing`() {
        val before = Locale.getDefault()
        try {
            val pages = listOf("ar-YE-u-nu-arab", "en-US", "fa-IR").map { tag ->
                Locale.setDefault(Locale.forLanguageTag(tag))
                pages(unguarded + cleanScreens)
            }
            assertEquals(1, pages.distinct().size)
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `one chosen language means one file, without a link to one that does not exist`() {
        val folder = folder(correct + cleanScreens)
        val file = folder.writeReports(listOf(Language.ARABIC)).single()
        assertFalse(folder.path.resolve("report.en.html").exists())
        assertFalse("report.en.html" in file.readText())
        assertTrue("-Planguage=ar" in file.readText())
    }

    @Test
    fun `the other language can be added later from the record alone`() {
        val folder = folder(correct + cleanScreens)
        val arabic = folder.writeReports(listOf(Language.ARABIC)).single().readText()
        folder.writeReports(listOf(Language.ENGLISH))
        assertTrue(folder.path.resolve("report.en.html").exists())
        assertEquals(arabic, folder.path.resolve("report.ar.html").readText())
    }

    // --- Both languages are complete ----------------------------------------------------------------------------------

    @Test
    fun `both dictionaries have the same texts with the same values in the same order`() {
        val (arabic, english) = Language.entries.map(Dictionary::load)
        assertEquals(english.keys, arabic.keys)
        val value = Regex("\\{\\w+\\}")
        for (key in english.keys) {
            val order = { texts: Dictionary -> value.findAll(texts[key]).map { it.value }.toList() }
            assertEquals(key, order(english).sorted(), order(arabic).sorted())
            if (key.startsWith("fail.") || key.startsWith("count") || key.startsWith("case.first")) assertEquals(key, order(english), order(arabic))
        }
    }

    @Test
    fun `every possible result can be written in both languages`() {
        val screenKinds = setOf("OTHER_USERS_DATA", "OWN_OLDER_DATA", "DATA_AFTER_SIGN_OUT", "CURRENT_DATA_REJECTED")
        val record = recordOf(correct + cleanScreens)
        for (language in Language.entries) {
            for (kind in ViolationKind.entries.map { it.name }) {
                val active = if (kind == "DATA_AFTER_SIGN_OUT") null else "B1"
                fun failed(it: Observation) = it.copy(verdict = Verdict.FAIL, reasonCode = kind, differences = listOf(Difference(2, kind, "A1", active, "value")))
                page(record.withResult("A01-1", change = ::failed), language)
                if (kind in screenKinds) page(record.withResult("A01-1", Layer.SCREEN, ::failed), language)
            }
            fun open(reason: String) = { it: Observation -> it.copy(verdict = Verdict.INCONCLUSIVE, reasonCode = reason, missing = listOf(reason)) }
            for (gap in EvidenceGap.entries.map { it.name } + REASON_NO_CODE + REASON_NOT_READ) page(record.withResult("A01-1", change = open(gap)), language)
            for (gap in ScreenGap.entries.map { it.name } + REASON_NO_DEVICE) page(record.withResult("A01-1", Layer.SCREEN, open(gap)), language)
            val texts = Dictionary.load(language)
            for (scenario in Scenario.entries) texts[if (scenario.planCase == null) "extra.$scenario.title" else "case.${scenario.planCase}.title"]
            ScreenCheckpoint.entries.forEach { texts["checkpoint.$it"] }
            MarkCode.entries.forEach { texts["mark.$it"] }
            LaneName.entries.forEach { texts["lane.$it"] }
        }
    }

    @Test
    fun `a missing text stops the report and keeps the results`() {
        val folder = folder(correct + cleanScreens)
        val incomplete = { language: Language -> Dictionary.load(language).let { if (language == Language.ARABIC) it.with(mapOf("next.PASS" to null)) else it } }
        val missing = assertThrows(MissingTranslation::class.java) { folder.writeReports(Language.entries, incomplete) }
        assertEquals("next.PASS" to Language.ARABIC, missing.key to missing.language)
        assertTrue(folder.recordFile.exists())
        // Not even the complete language: the client ordered both, and a half order must not look finished.
        assertFalse(Language.entries.any { folder.path.resolve(it.fileName).exists() })
    }

    @Test
    fun `a remark needs a text in every chosen language`() {
        val results = correct + cleanScreens
        val folder = folder(results, recordOf(results).copy(notes = listOf(Note(ar = "ملاحظة"))))
        folder.writeReports(listOf(Language.ARABIC))
        assertThrows(MissingTranslation::class.java) { folder.writeReports(listOf(Language.ENGLISH)) }
    }

    // --- The first sentence tells the worst that was proven, and no more ----------------------------------------------

    @Test
    fun `the answer at the top follows from what was proven`() {
        val expected = mapOf(
            SampleApp.CORRECT to ("PASS" to "No. In every planned case, data from an ended session did not return to the app state."),
            SampleApp.UNGUARDED to ("OTHER_USERS_DATA" to "Yes. One person’s data entered the app state during another person’s session."),
            SampleApp.LEAKS_WHILE_WAITING to ("OTHER_USERS_DATA" to "Yes. One person’s data entered the app state during another person’s session."),
            SampleApp.USER_ID_ONLY to ("OWN_OLDER_DATA" to
                "The same person, signing in again, got data from their earlier session. In no case was it seen to reach another person."),
            SampleApp.COUNTS_OLD_ANSWERS to ("STATE_DISTURBED" to
                "A response from an ended session still changed the app state. No old data could be recognised in it."),
            SampleApp.KEEPS_ERRORS to ("FAIL_FUNCTION" to
                "Nothing from an ended session was seen, but the app did not handle its current data as expected."),
            SampleApp.UNGUARDED_ERRORS to ("OLD_ERROR" to
                "An error from an ended session entered the app state later. No private data was seen to move with it."),
        )
        for ((app, answer) in expected) {
            val results = stateResults(app) + unreadScreens()
            assertEquals("$app", answer.first, LayerSummary(recordOf(results), Layer.STATE).answer)
            assertEquals("$app", answer.second, pages(results).getValue(Language.ENGLISH).answer(Layer.STATE))
        }
    }

    @Test
    fun `a failure outside the planned cases is not hidden behind eight of eight`() {
        val race = stateResults(SampleApp.CHECKS_THEN_WRITES)
        val secondScreen = correct + stateResults(SampleApp.UNGUARDED, "message-list").filter { it.observation.caseId in setOf("A01", "A03") }
        for (results in listOf(race, secondScreen)) {
            val summary = LayerSummary(recordOf(results + unreadScreens()), Layer.STATE)
            assertEquals(8, summary.passed)
            assertEquals(Verdict.FAIL, summary.verdict)
            val page = pages(results + unreadScreens()).getValue(Language.ENGLISH)
            assertTrue(page.answer(Layer.STATE).startsWith("Yes."))
            assertTrue("Further checks passed" in page)
            assertTrue("Fix the first difference described below" in page)
        }
    }

    @Test
    fun `everything that was proven is told, the gravest first, and the first difference is the first in time`() {
        // Two old answers arrive: first the same person's, then another person's.
        val results = unguarded + unreadScreens()
        val twice = results.first { it.observation.attemptId == "A06-1" }.observation
        assertEquals(listOf("OTHER_USERS_DATA", "OWN_OLDER_DATA"), twice.differences.map { it.kind })
        assertEquals("OWN_OLDER_DATA", twice.firstDifference?.kind)
        val told = pages(results).getValue(Language.ENGLISH).substringAfter("data-key=\"${twice.key}\"").substringBefore("</section>")
        assertTrue("was signed in. Older data of " in told)
        assertTrue("Step <bdi dir=\"ltr\" class=\"short\">${twice.firstDifference?.step}</bdi>" in told)
    }

    @Test
    fun `a leak in the state is not turned into a leak on the screen`() {
        val pages = pages(unguarded + unreadScreens())
        assertEquals("Not checked. No device or emulator took part in this run.", pages.getValue(Language.ENGLISH).answer(Layer.SCREEN))
        assertFalse("The screen showed" in pages.getValue(Language.ENGLISH) || "Shown on the screen" in pages.getValue(Language.ENGLISH))
        assertTrue(pages.getValue(Language.ARABIC).answer(Layer.STATE).startsWith("نعم."))
        assertFalse("عرضت الشاشة" in pages.getValue(Language.ARABIC) || "المعروض على الشاشة" in pages.getValue(Language.ARABIC))
    }

    @Test
    fun `a leak on the screen is reported as one`() {
        val page = pages(correct + screenResults(temporary.newFolder().toPath(), leaking = setOf("A01", "A04"))).getValue(Language.ENGLISH)
        assertEquals("Yes. The screen showed one person’s data while another person was signed in.", page.answer(Layer.SCREEN))
        assertTrue(page.answer(Layer.STATE).startsWith("No."))
    }

    // --- The page says what the record says ---------------------------------------------------------------------------

    @Test
    fun `a dictionary that says the opposite is noticed`() {
        val wrong = listOf(
            mapOf("verdict.PASS" to "Failed", "verdict.FAIL" to "Passed"),
            mapOf("answer.STATE.PASS" to "Yes. It did."),
            mapOf("answer.SCREEN.PASS" to "The screen looked fine."),
            mapOf("count" to "Cases passed: {1} of {0}"),
        )
        for (change in wrong) {
            val folder = folder(correct.filter { it.observation.caseId != "A08" } + stateResults(SampleApp.KEEPS_ERRORS).last { it.observation.caseId == "A08" } + cleanScreens)
            if ("answer.STATE.PASS" !in change) {
                assertThrows("$change", ReportRejected::class.java) { folder.writeReports(listOf(Language.ENGLISH)) { Dictionary.load(it).with(change) } }
                assertFalse(folder.path.resolve("report.en.html").exists())
            } else {
                assertThrows(ReportRejected::class.java) { folder(correct + cleanScreens).writeReports(listOf(Language.ENGLISH)) { Dictionary.load(it).with(change) } }
            }
        }
        val swapped = mapOf("fail.STATE.OTHER_USERS_DATA" to "بيانات {1} ظهرت لدى {0}.")
        assertThrows(ReportRejected::class.java) {
            folder(unguarded + cleanScreens).writeReports(listOf(Language.ARABIC)) { Dictionary.load(it).with(swapped) }
        }
    }

    @Test
    fun `a text in the wrong language is noticed`() {
        val mixed = { language: Language -> Dictionary.load(language).with(mapOf("next.PASS" to "Keep going وتابع")) }
        for (language in Language.entries) {
            assertThrows(ReportRejected::class.java) { folder(correct + cleanScreens).writeReports(listOf(language), mixed) }
        }
    }

    @Test
    fun `a page that was changed after it was made is noticed`() {
        val facts = recordOf(unguarded + cleanScreens)
        val page = page(facts, Language.ENGLISH)
        val value = facts.observations.first { it.verdict == Verdict.FAIL }.firstDifference!!.value
        val changes = listOf(
            "data-verdict=\"FAIL\"" to "data-verdict=\"PASS\"",
            "data-value=\"$value\"" to "data-value=\"other\"",
            ">$value</bdi>" to ">other</bdi>",
            "data-key=\"A02/" to "data-key=\"A01/",
            ">${LayerSummary(facts, Layer.STATE).passed}</bdi> of" to ">8</bdi> of",
            "<span class=\"verdict FAIL\" data-chip=\"FAIL\">Failed" to "<span class=\"verdict PASS\" data-chip=\"PASS\">Passed",
            "Yes. One person’s" to "No person’s",
        )
        for ((before, after) in changes) {
            assertTrue(before, before in page)
            assertTrue(before, ReportCheck.problems(page.replaceFirst(before, after), facts, Language.ENGLISH).isNotEmpty())
        }
    }

    @Test
    fun `both languages carry the same facts`() {
        val pages = pages(unguarded + cleanScreens)
        fun facts(language: Language) = Regex("data-(?:key|role|verdict|reason|differences|value|evidence|passed|planned|further|further-passed)=\"[^\"]*\"")
            .findAll(pages.getValue(language)).map { it.value }.toList()
        assertEquals(facts(Language.ENGLISH), facts(Language.ARABIC))
        assertTrue(facts(Language.ARABIC).size > 100)
    }

    @Test
    fun `text from the app cannot become markup`() {
        val hostile = "<script>alert('x')</script>\"&"
        val record = recordOf(unguarded + cleanScreens)
            .withResult("A01-1") { it.copy(differences = it.differences.map { found -> found.copy(value = hostile) }) }
        for (language in Language.entries) {
            val page = page(record, language)
            assertFalse("<script>alert" in page)
            assertTrue("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;&quot;&amp;" in page)
        }
    }

    // --- The record is believed only as far as its evidence goes -------------------------------------------------------

    @Test
    fun `a verdict that its own recording contradicts is refused`() {
        for ((attempt, layer) in listOf("A01-1" to Layer.STATE, "A06-2" to Layer.STATE, "A01-1" to Layer.SCREEN)) {
            val folder = folder(unguarded + screenResults(temporary.newFolder().toPath(), leaking = setOf("A01")))
            folder.edit { record -> record.withResult(attempt, layer) { it.copy(verdict = Verdict.PASS, reasonCode = REASON_OK, differences = emptyList()) } }
            val refused = assertThrows(IllegalArgumentException::class.java) { folder.writeReports(listOf(Language.ENGLISH)) }
            assertTrue(refused.message, "its recording proves FAIL" in refused.message!!)
        }
        val excused = folder(unguarded + unreadScreens())
        excused.edit { record ->
            record.withResult("A01-1") { it.copy(verdict = Verdict.INCONCLUSIVE, reasonCode = REASON_FILE_MISSING, missing = listOf(REASON_FILE_MISSING), differences = emptyList()) }
        }
        assertThrows(IllegalArgumentException::class.java) { excused.writeReports(listOf(Language.ENGLISH)) }
    }

    @Test
    fun `a verdict without evidence, or half a case, is refused`() {
        val edits = mapOf<String, (RunRecord) -> RunRecord>(
            "no recording" to { record -> record.withResult("A01-1") { it.copy(evidence = emptyList()) } },
            "one order of two" to { record -> record.copy(observations = record.observations.filter { it.attemptId != "A06-2" }) },
            "other rules" to { record -> record.copy(contractVersion = "99") },
        )
        for ((name, edit) in edits) {
            val folder = folder(correct + cleanScreens)
            folder.edit(edit)
            assertThrows(name, IllegalArgumentException::class.java) { folder.writeReports(listOf(Language.ENGLISH)) }
        }
        val record = recordOf(correct)
        assertThrows(IllegalArgumentException::class.java) { record.copy(attachments = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { record.copy(observations = record.observations + record.observations.first()) }
        assertThrows("the build under test is not its own comparison", IllegalArgumentException::class.java) {
            record.withResult("A01-1") { it.copy(role = Role.COMPARISON) }
        }
        assertThrows(IllegalArgumentException::class.java) { RunRecord.parse(record.copy(schemaVersion = 99).toJson()) }
    }

    @Test
    fun `a name cannot lead out of the folder`() {
        for (name in listOf("x/../../escaped", "..", "../x", "a b", "")) {
            assertThrows(name, IllegalArgumentException::class.java) { screenResults(temporary.newFolder().toPath()) { it.copy(attemptId = name) } }
            assertThrows(name, IllegalArgumentException::class.java) { screenResults(temporary.newFolder().toPath()) { it.copy(adapter = name) } }
            assertThrows(name, IllegalArgumentException::class.java) { Attachment("x", "attachments/$name", AttachmentKind.SCREENSHOT, null) }
        }
        assertThrows(IllegalArgumentException::class.java) { Attachment("x", "report.en.html", AttachmentKind.SCREENSHOT, null) }
    }

    @Test
    fun `a lost picture takes back a pass, but not a failure`() {
        val folder = folder(correct + screenResults(temporary.newFolder().toPath(), leaking = setOf("A03")))
        for (caseId in listOf("A01", "A03")) folder.path.resolve("attachments/screen-$CARD-fixed-$caseId-1-3.png").deleteExisting()
        val page = folder.writeReports(listOf(Language.ENGLISH)).single().readText()
        assertTrue("data-key=\"A01/A01-1/SCREEN/profile-card/fixed\" data-role=\"PRODUCT\" data-verdict=\"INCONCLUSIVE\" data-reason=\"EVIDENCE_FILE_MISSING\"" in page)
        assertTrue("data-key=\"A03/A03-1/SCREEN/profile-card/fixed\" data-role=\"PRODUCT\" data-verdict=\"FAIL\"" in page)
        assertTrue("Incomplete. Missing or changed files" in page)
        val stored = RunRecord.parse(folder.recordFile.readText()).observations
        assertEquals("the record itself is not rewritten", Verdict.PASS, stored.first { it.caseId == "A01" && it.layer == Layer.SCREEN }.verdict)
    }

    @Test
    fun `a picture that was missing from the start is recorded as missing`() {
        val source = temporary.newFolder().toPath()
        screenResults(source)
        source.resolve("A01-AFTER_OLD_RESPONSE.png").deleteExisting()
        val file = source.resolve("screen-A01.json")
        val run = readScreenRuns(source).first { it.first.caseId == "A01" }.first
        val results = correct + observeScreen(run, file, Subject("fixed", Role.PRODUCT, Verdict.PASS)) + cleanScreens.drop(1)
        val folder = folder(results)
        assertEquals(Verdict.INCONCLUSIVE, RunRecord.parse(folder.recordFile.readText()).observations.first { it.caseId == "A01" && it.layer == Layer.SCREEN }.verdict)
        val page = folder.writeReports(listOf(Language.ENGLISH)).single().readText()
        assertTrue("Incomplete. Missing or changed files" in page)
        assertTrue("under the name it had", "A01-AFTER_OLD_RESPONSE.png" in page)
    }

    @Test
    fun `an attachment with something that looks real is refused`() {
        val file = Attachment("x", "attachments/x.json", AttachmentKind.SCREEN_READINGS, null)
        for (content in listOf("mail me at someone@company.co.uk", "Authorization: Bearer abcdefgh12345678", "{\"password\": \"x\"}")) {
            assertThrows(IllegalArgumentException::class.java) { SecretScan.requireClean(file, content.encodeToByteArray()) }
        }
        SecretScan.requireClean(file, "signed in as someone@example.com".encodeToByteArray())
        SecretScan.requireClean(file, "user-b [syn:s1:r2] synthetic failure".encodeToByteArray())
    }

    @Test
    fun `readings from two devices or from another version are not mixed`() {
        val run = readScreenRuns(temporary.newFolder().toPath().also { screenResults(it) }).first().first
        requireOneBuildOnOneDevice(listOf(run, run), "1")
        assertThrows(IllegalArgumentException::class.java) { requireOneBuildOnOneDevice(listOf(run, run.copy(device = DEVICE.copy(model = "other")))) }
        assertThrows(IllegalArgumentException::class.java) { requireOneBuildOnOneDevice(listOf(run), "2") }
    }

    // --- Repeating a run ----------------------------------------------------------------------------------------------

    @Test
    fun `a retest compares with what the earlier run found, not with itself`() {
        val earlier = recordOf(unguarded + screenResults(temporary.newFolder().toPath(), leaking = setOf("A01"))).copy(runId = "run-0", build = Build("0", "fixed"))
        val now = stateResults(SampleApp.KEEPS_ERRORS) + cleanScreens
        val comparison = compareWith(earlier, "demo", now.map { it.observation })
        val changes = comparison.cases.associate { "${it.attemptId} ${it.layer}" to (it.before to it.after) }
        assertEquals(Verdict.FAIL to Verdict.PASS, changes["A01-1 STATE"])
        assertEquals(Verdict.PASS to Verdict.PASS, changes["A07-1 STATE"])
        assertEquals(Verdict.PASS to Verdict.FAIL, changes["A08-1 STATE"])
        assertEquals(Verdict.FAIL to Verdict.PASS, changes["A01-1 SCREEN"])

        val record = recordOf(now).copy(retestOf = comparison)
        val page = pages(now, record).getValue(Language.ENGLISH)
        for (word in listOf("Fixed", "New failure", "Unchanged")) assertTrue(word, "<td>$word</td>" in page)

        val folder = folder(now, record)
        folder.path.resolve("attachments/state-$CARD-fixed-A01-1.json").deleteExisting()
        val later = folder.writeReports(listOf(Language.ENGLISH)).single().readText()
        assertTrue("without its recording the case is no longer fixed", "A01/A01-1/STATE/$CARD: FAIL to INCONCLUSIVE" in later)
    }

    @Test
    fun `runs under different rules or of different projects are not compared`() {
        val results = correct + cleanScreens
        val comparison = compareWith(recordOf(results).copy(contractVersion = "1"), "demo", recordOf(results).observations)
        assertEquals(emptyList<RetestCase>(), comparison.cases)
        assertTrue("cannot be compared" in pages(results, recordOf(results).copy(retestOf = comparison)).getValue(Language.ENGLISH))
        assertThrows(IllegalArgumentException::class.java) { compareWith(recordOf(results), "another app", recordOf(results).observations) }
        val otherNames = recordOf(results).observations.map { it.copy(adapter = "app") }
        assertThrows("nothing in common", IllegalArgumentException::class.java) { compareWith(recordOf(results), "demo", otherNames) }
    }

    @Test
    fun `every planned case is mentioned even if none was run`() {
        val nothing = PLANNED_CASES.map { notRun(it, Layer.STATE, CARD, "fixed", REASON_NO_CODE) } + unreadScreens()
        val page = pages(nothing).getValue(Language.ENGLISH)
        for (caseId in PLANNED_CASES) assertTrue(caseId, "data-key=\"$caseId/" in page)
        assertTrue("data-passed=\"0\" data-planned=\"8\"" in page)
        assertFalse("a report without the app’s code cannot vouch for the accounts", "invented accounts and data" in page)
    }

    // --- Reports on somebody's own app -------------------------------------------------------------------------------

    @Test
    fun `any app can have a report, in the language it was ordered in`() {
        val output = temporary.newFolder().toPath()
        assertThrows("nobody chose a language", IllegalArgumentException::class.java) { reportOn(SampleApp.CORRECT, output, "") }
        assertEquals("nothing is run or written before that", 0, output.toFile().list()!!.size)

        val before = reportOn(SampleApp.UNGUARDED, output.resolve("before"), "ar")
        assertEquals(listOf("report.ar.html"), before.toFile().list()!!.filter { it.endsWith(".html") })
        assertTrue(before.resolve("report.ar.html").readText().answer(Layer.STATE).startsWith("نعم."))

        val readings = temporary.newFolder().toPath().also { screenResults(it) }
        val after = reportOn(SampleApp.CORRECT, output.resolve("after"), "both", before.resolve("results.json"), readings)
        val page = after.resolve("report.en.html").readText()
        assertTrue(page.answer(Layer.STATE).startsWith("No.") && page.answer(Layer.SCREEN).startsWith("No."))
        assertTrue("<td>Fixed</td>" in page && "Shop" in page.substringBefore("<h1>") && "built from the source code" in page)
        assertFalse("nothing about the demo app of this project", "demonstration" in page || "gradlew" in page || "Message list" in page)
        assertThrows("another project", IllegalArgumentException::class.java) {
            compareWith(readRecord(before.resolve("results.json")), "Other", emptyList())
        }
    }

    @Test
    fun `one clean case out of three is neither a pass nor a run that did not happen`() {
        val summary = LayerSummary(recordOf(correct + cleanScreens.first() + unreadScreens().drop(1)), Layer.SCREEN)
        assertEquals(Verdict.INCONCLUSIVE to "PARTLY_RUN", summary.verdict to summary.answer)
        assertTrue(pages(correct + cleanScreens.first() + unreadScreens().drop(1)).getValue(Language.ENGLISH).answer(Layer.SCREEN).startsWith("Not fully checked."))
    }

    @Test
    fun `a file that is not there is named, and so is what a readings file may contain`() {
        val folder = temporary.newFolder().toPath()
        val missing = assertThrows(IllegalArgumentException::class.java) { readRecord(folder.resolve("nope.json")) }
        assertTrue("nope.json" in missing.message!!)
        assertThrows(IllegalArgumentException::class.java) { readScreenRuns(folder.resolve("nowhere")) }
        screenResults(folder)
        val file = folder.resolve("screen-A01.json")
        val good = file.readText()
        for ((from, to) in listOf("BEFORE_SIGN_OUT" to "before sign-out", "\"A01\"" to "\"A02\"", "\"sessions\"" to "\"people\"")) {
            file.writeText(good.replace(from, to))
            val refused = assertThrows(from, IllegalArgumentException::class.java) { readScreenRuns(folder) }
            assertTrue(refused.message, "screen-A01.json" in refused.message!! && "A01, A03, A04" in refused.message!!)
        }
        file.writeText(good.replace("2026-01-02T03:04:05+03:00", "yesterday"))
        assertTrue("yesterday" in assertThrows(IllegalArgumentException::class.java) { readScreenRuns(folder) }.message!!)
    }

    @Test
    fun `the example in the documentation is a complete file of readings`() {
        val example = generateSequence(Path("").toAbsolutePath()) { it.parent }.map { it.resolve("docs/METHOD.md") }.first { it.exists() }
            .readText().substringAfter("```json\n").substringBefore("```")
        val folder = temporary.newFolder().toPath()
        folder.resolve("screen-A03.json").writeText(example)
        val (run, _) = readScreenRuns(folder).single()
        assertEquals(Verdict.PASS, ScreenJudge.judge(run).verdict)
    }

    @Test
    fun `the folder of a run is all a report needs`() {
        val folder = folder(correct + cleanScreens)
        val moved = temporary.newFolder().toPath().resolve("moved")
        Files.move(folder.path, moved)
        assertEquals(2, ReportFolder(moved).writeReports(Language.entries).size)
    }
}
