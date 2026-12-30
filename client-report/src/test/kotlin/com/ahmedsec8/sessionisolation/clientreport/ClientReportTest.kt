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
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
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
        folder(results, record).let { run -> Language.entries.associateWith { run.writeReport(listOf(it)).readText() } }

    private fun String.answer(layer: Layer): String =
        substringAfter("data-answer=\"$layer\"").substringAfter("class=\"lead\">").substringBefore("</p>")

    /** Changes one result of a finished record, the way somebody with an editor could. */
    private fun ReportFolder.edit(change: (RunRecord) -> RunRecord) = recordFile.writeText(change(RunRecord.parse(recordFile.readText())).toJson())

    private fun RunRecord.withResult(attemptId: String, layer: Layer = Layer.STATE, change: (Observation) -> Observation) =
        copy(observations = observations.map { if (it.attemptId == attemptId && it.layer == layer) change(it) else it })

    /** One page straight from a record, for results that no sample app produces. */
    private fun page(record: RunRecord, language: Language): String =
        ReportPage(record, Dictionary.load(language), emptySet()) { "data:image/png;base64," }.render()
            .also { ReportCheck.requireFaithful(it, record, language) }

    // --- The client chooses the language ------------------------------------------------------------------------------

    @Test
    fun `the client names one language or gets both to choose from`() {
        for (open in listOf(null, "", " ", "both", "all")) assertEquals("$open", Language.entries.toList(), Language.choice(open))
        for (arabic in listOf("ar", "AR", "Arabic", "عربي", "العربية")) assertEquals(arabic, listOf(Language.ARABIC), Language.choice(arabic))
        for (english in listOf("en", "English", "الإنجليزية")) assertEquals(english, listOf(Language.ENGLISH), Language.choice(english))
        assertEquals("the first one named comes first", listOf(Language.ENGLISH, Language.ARABIC), Language.choice("en, ar"))
        assertEquals("a report that nobody can read is worse than two languages", Language.entries.toList(), Language.choice("fr"))
        assertEquals(listOf(Language.ARABIC), Language.choice("fr,ar"))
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
    fun `a report is one file that needs no other file`() {
        val folder = folder(unguarded + cleanScreens)
        for ((languages, name) in listOf(listOf(Language.ARABIC) to "report.ar.html", listOf(Language.ENGLISH) to "report.en.html", Language.entries to "report.html")) {
            val file = folder.writeReport(languages)
            assertEquals(name, "${file.fileName}")
            val page = file.readText()
            assertEquals(emptyList<String>(), ReportCheck.localLinks(page))
            assertFalse("http" in page)
            assertEquals("pictures are inside", 12, Regex("<img src=\"data:image/png").findAll(page).count() / languages.size)
        }
    }

    @Test
    fun `a report in both languages shows one of them and offers the other`() {
        val folder = folder(correct + cleanScreens)
        val alone = Language.entries.associateWith { folder.writeReport(listOf(it)).readText() }
        for (order in listOf(Language.entries.toList(), Language.entries.reversed())) {
            val page = folder.writeReport(order).readText()
            assertTrue("<html lang=\"${order.first().code}\" dir=\"${order.first().direction}\">" in page)
            assertTrue("id=\"show-${order.first().code}\" checked=\"checked\"" in page)
            assertEquals(1, Regex(" checked=").findAll(page).count())
            for (language in Language.entries) {
                assertTrue("<label for=\"show-${language.code}\" lang=\"${language.code}\">${language.ownName}</label>" in page)
                val main = alone.getValue(language).substringAfter("<body>").substringBefore("<script>")
                assertTrue("the same words as in a report of its own", main in page)
            }
        }
    }

    @Test
    fun `each language brings its own letters`() {
        val pages = pages(correct + cleanScreens)
        for ((language, families) in mapOf(Language.ARABIC to listOf("Arimo", "Noto Naskh Arabic"), Language.ENGLISH to listOf("Arimo"))) {
            val fonts = Regex("@font-face\\{font-family:\"([^\"]+)\";font-weight:(\\d+);(?:size-adjust:112%;)?src:url\\(data:font/woff2;base64,d09GMg")
                .findAll(pages.getValue(language)).map { it.groupValues[1] to it.groupValues[2] }.toList()
            assertEquals(families.flatMap { listOf(it to "400", it to "700") }, fonts)
        }
    }

    @Test
    fun `the other language can be added later from the record alone`() {
        val folder = folder(correct + cleanScreens)
        val arabic = folder.writeReport(listOf(Language.ARABIC)).readText()
        folder.writeReport(listOf(Language.ENGLISH))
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
            assertEquals(key, order(english).toSet(), order(arabic).toSet())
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
        val missing = assertThrows(MissingTranslation::class.java) { folder.writeReport(Language.entries, incomplete) }
        assertEquals("next.PASS" to Language.ARABIC, missing.key to missing.language)
        assertTrue(folder.recordFile.exists())
        assertFalse("half a report must not look finished", folder.path.toFile().list()!!.any { it.endsWith(".html") })
    }

    @Test
    fun `a remark needs a text in every chosen language`() {
        val results = correct + cleanScreens
        val folder = folder(results, recordOf(results).copy(notes = listOf(Note(ar = "ملاحظة"))))
        folder.writeReport(listOf(Language.ARABIC))
        assertThrows(MissingTranslation::class.java) { folder.writeReport(listOf(Language.ENGLISH)) }
    }

    // --- The first sentence tells the worst that was proven, and no more ----------------------------------------------

    @Test
    fun `the answer at the top follows from what was proven`() {
        val expected = mapOf(
            SampleApp.CORRECT to ("PASS" to "No. In every main test, no data from an ended session returned to the app’s memory."),
            SampleApp.UNGUARDED to ("OTHER_USERS_DATA" to "Yes. One person’s data reached the app’s memory during another person’s session."),
            SampleApp.LEAKS_WHILE_WAITING to ("OTHER_USERS_DATA" to "Yes. One person’s data reached the app’s memory during another person’s session."),
            SampleApp.USER_ID_ONLY to ("OWN_OLDER_DATA" to
                "When the same person signed in again, data from their earlier session returned. It was not seen to reach another person."),
            SampleApp.COUNTS_OLD_ANSWERS to ("STATE_DISTURBED" to
                "A response from an ended session still changes the app’s memory, but no old data was seen in it."),
            SampleApp.KEEPS_ERRORS to ("FAIL_FUNCTION" to
                "Nothing from an ended session was seen, but the app did not handle the current user’s data as it should."),
            SampleApp.UNGUARDED_ERRORS to ("OLD_ERROR" to
                "An error from an ended session reached the app’s memory. No private data was seen to move with it."),
        )
        for ((app, answer) in expected) {
            val results = stateResults(app) + unreadScreens()
            assertEquals("$app", answer.first, LayerSummary(recordOf(results), Layer.STATE).answer)
            assertEquals("$app", answer.second, pages(results).getValue(Language.ENGLISH).answer(Layer.STATE))
        }
    }

    /** Nothing arrived, so the report must not say that something did. */
    @Test
    fun `a pass because the request was cancelled says so`() {
        val folder = reportOnCancelling(temporary.newFolder().toPath())
        val page = folder.resolve("report.html").readText()
        assertTrue("The app cancelled the request when the session ended" in page)
        assertTrue("ألغى التطبيق الطلب عند انتهاء الجلسة" in page)
        assertFalse("The old response reached the app and changed nothing" in page)
        assertFalse("Both old responses reached the app" in page)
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
            assertTrue("Additional tests passed" in page)
            assertTrue("Fix the problem described below" in page)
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
        assertEquals("Not checked, because this run used no phone or emulator.", pages.getValue(Language.ENGLISH).answer(Layer.SCREEN))
        assertFalse("was on the screen" in pages.getValue(Language.ENGLISH) || "The screen showed" in pages.getValue(Language.ENGLISH) || "Shown on the screen" in pages.getValue(Language.ENGLISH))
        assertTrue(pages.getValue(Language.ARABIC).answer(Layer.STATE).startsWith("نعم."))
        assertFalse("ظهرت على الشاشة" in pages.getValue(Language.ARABIC) || "المعروض على الشاشة" in pages.getValue(Language.ARABIC))
    }

    @Test
    fun `a leak on the screen is reported as one`() {
        val page = pages(correct + screenResults(temporary.newFolder().toPath(), leaking = setOf("A01", "A04"))).getValue(Language.ENGLISH)
        assertEquals("Yes. One person’s data was on the screen while another person was signed in.", page.answer(Layer.SCREEN))
        assertTrue(page.answer(Layer.STATE).startsWith("No."))
    }

    // --- The page says what the record says ---------------------------------------------------------------------------

    @Test
    fun `a dictionary that says the opposite is noticed`() {
        val wrong = listOf(
            mapOf("verdict.PASS" to "Failed", "verdict.FAIL" to "Passed"),
            mapOf("answer.STATE.PASS" to "Yes. It did."),
            mapOf("answer.SCREEN.PASS" to "The screen looked fine."),
            mapOf("count" to "Tests passed: {1} of {0}"),
        )
        for (change in wrong) {
            val folder = folder(correct.filter { it.observation.caseId != "A08" } + stateResults(SampleApp.KEEPS_ERRORS).last { it.observation.caseId == "A08" } + cleanScreens)
            if ("answer.STATE.PASS" !in change) {
                assertThrows("$change", ReportRejected::class.java) { folder.writeReport(listOf(Language.ENGLISH)) { Dictionary.load(it).with(change) } }
                assertFalse(folder.path.resolve("report.en.html").exists())
            } else {
                assertThrows(ReportRejected::class.java) { folder(correct + cleanScreens).writeReport(listOf(Language.ENGLISH)) { Dictionary.load(it).with(change) } }
            }
        }
        val swapped = mapOf("fail.STATE.OTHER_USERS_DATA" to "بيانات {1} ظهرت لدى {0}.")
        assertThrows(ReportRejected::class.java) {
            folder(unguarded + cleanScreens).writeReport(listOf(Language.ARABIC)) { Dictionary.load(it).with(swapped) }
        }
    }

    @Test
    fun `a text in the wrong language is noticed`() {
        val mixed = { language: Language -> Dictionary.load(language).with(mapOf("next.PASS" to "Keep going وتابع")) }
        for (language in Language.entries) {
            assertThrows(ReportRejected::class.java) { folder(correct + cleanScreens).writeReport(listOf(language), mixed) }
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
            val refused = assertThrows(IllegalArgumentException::class.java) { folder.writeReport(listOf(Language.ENGLISH)) }
            assertTrue(refused.message, "its recording proves FAIL" in refused.message!!)
        }
        val excused = folder(unguarded + unreadScreens())
        excused.edit { record ->
            record.withResult("A01-1") { it.copy(verdict = Verdict.INCONCLUSIVE, reasonCode = REASON_FILE_MISSING, missing = listOf(REASON_FILE_MISSING), differences = emptyList()) }
        }
        assertThrows(IllegalArgumentException::class.java) { excused.writeReport(listOf(Language.ENGLISH)) }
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
            assertThrows(name, IllegalArgumentException::class.java) { folder.writeReport(listOf(Language.ENGLISH)) }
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
        val page = folder.writeReport(listOf(Language.ENGLISH)).readText()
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
        val page = folder.writeReport(listOf(Language.ENGLISH)).readText()
        assertTrue("Incomplete. Missing or changed files" in page)
        assertTrue("under the name it had", "A01-AFTER_OLD_RESPONSE.png" in page)
    }

    @Test
    fun `private values are replaced, the same value everywhere by the same word`() {
        val text = """{"user": "ali@company.co.uk", "note": "ali@company.co.uk, sara@mail.net", "h": "Authorization: Bearer abcdefgh12345678", "password": "x y"}"""
        val expected = """{"user": "hidden-1", "note": "hidden-1, hidden-2", "h": "Authorization: Bearer hidden-3", "password": "hidden-4"}"""
        val (cleaned, count) = Privacy.hide(text)
        assertEquals(Json.parseToJsonElement(expected) to 4, Json.parseToJsonElement(cleaned) to count)
        assertEquals("nothing is left to hide", expected to 0, Privacy.hide(expected))
        for (harmless in listOf("signed in as someone@example.com", "user-b [syn:s1:r2] synthetic failure", "\"password\": \"\"")) {
            assertEquals(harmless to 0, Privacy.hide(harmless))
        }
    }

    @Test
    fun `tokens and passwords are found in every usual form`() {
        val forms = listOf(
            """{"access_token": "abc123xyz"}""", """{"refreshToken": "abc123xyz"}""", """{"x": {"api_key": "abc123xyz"}}""", """{"client_secret": "abc123xyz"}""",
            """{"session_id": "abc123xyz"}""", """{"shown": {"cookie": "abc123xyz"}}""", """{"t": "password=abc123xyz&x=1"}""", """{"t": "token: abc123xyz"}""",
            """{"t": "{\"token\":\"abc123xyz\"}"}""", """{"t": "Authorization: Basic abc123xyz"}""", """{"t": "Cookie: sid=abc123xyz; theme=dark"}""",
            """{"t": "State(user=Ali, authToken=abc123xyz)"}""", """{"password": "abc123\"xyz"}""", """{"t": "password='abc 123xyz'"}""",
            // One private value inside of another, a quote inside of a value, and every way to write a header.
            """{"t": "Cookie: auth=eyJabcdefgh.abcdefgh.abcdefgh; sid=abc123xyz"}""", """{"t": "password=\"ali@company.co.uk 123xyz\""}""",
            """{"t": "{\"password\":\"it's-123xyz\"}"}""", """{"t": "{\"password\":\"'123xyz\"}"}""", """{"t": "password=it's123xyz"}""",
            """{"t": "{\"password\":\"a\\\"b123xyz\"}"}""", """{"t": "{\"d\":\"{\\\"password\\\":\\\"it's 123xyz\\\"}\"}"}""",
            """{"t": "{\"authorization\":\"Token abc123xyz\"}"}""", """{"t": "{\"Authorization\":\"abc123xyz\"}"}""",
            """{"t": "Authorization: Digest user=\"123\", response=\"xyz\""}""", """{"t": "Set-Cookie: theme=\"dark\"; sid=123xyz"}""",
            """{"t": "Request(cookie=theme=dark; sid=123xyz, id=5)"}""", """{"t": "hidden-files of 123@company.co.uk"}""",
            """{"password": "hidden-123xyz"}""", """{"t": "Cookie: hidden-1; sid=123xyz"}""", """{"shown": {"Chat with 123@company.co.uk": "x"}}""",
        )
        for (form in forms) {
            val (cleaned, count) = Privacy.hide(form)
            assertEquals(form, 1, count)
            assertFalse(form, "123" in cleaned || "xyz" in cleaned)
        }
        for (harmless in listOf("""{"active_session": "A1"}""", """{"t": "Signed in as User A, 3 tokens left"}""", """{"marker": "[syn:s1:r2]"}""")) {
            assertEquals(harmless to 0, Privacy.hide(harmless))
        }
    }

    @Test
    fun `a private value is hidden wherever it stands, also without anything that names it`() {
        val (cleaned, count) = Privacy.hide("""{"markers": ["abcdefgh12345678"], "shown": {"h": "Bearer abcdefgh12345678", "pin": "test", "other": "a test"}}""")
        assertEquals(2, count)
        assertEquals(Json.parseToJsonElement("""{"markers": ["hidden-1"], "shown": {"h": "Bearer hidden-1", "pin": "hidden-2", "other": "a test"}}"""), Json.parseToJsonElement(cleaned))
        // The whole value stands under its name in one place, and in another one only a part of it can be recognised.
        val (parts, _) = Privacy.hide("""{"cookie": "auth=ali@company.co.uk; sid=abc123", "t": "sent auth=ali@company.co.uk; sid=abc123 again"}""")
        assertEquals(Json.parseToJsonElement("""{"cookie": "hidden-1", "t": "sent hidden-1 again"}"""), Json.parseToJsonElement(parts))
    }

    @Test
    fun `what stands around a private value stays readable`() {
        for ((text, expected) in listOf(
            "Request(cookie=a=1; b=2, id=5, user=User B)" to "Request(cookie=hidden-1, id=5, user=User B)",
            "User(token=abc, name=User B)" to "User(token=hidden-1, name=User B)",
            "User(name=User B, token=abc)" to "User(name=User B, token=hidden-1)",
            """{"h":"Cookie: a=1","user":"User B"}""" to """{"h":"Cookie: hidden-1","user":"User B"}""",
            "{\"h\":\"{\\\"token\\\":\\\"a'b\\\",\\\"user\\\":\\\"User B\\\"}\"}" to "{\"h\":\"{\\\"token\\\":\\\"hidden-1\\\",\\\"user\\\":\\\"User B\\\"}\"}",
            "Cookie: a=\"1\"; b=2\nHost: shop" to "Cookie: hidden-1\nHost: shop",
        )) {
            val (cleaned, _) = Privacy.hide(JsonPrimitive(text).let { """{"t": $it}""" })
            assertEquals(expected, Json.parseToJsonElement(cleaned).jsonObject.getValue("t").jsonPrimitive.content)
            assertEquals("nothing is left to hide", 0, Privacy.hide(cleaned).second)
        }
        assertThrows(IllegalArgumentException::class.java) { Privacy.hide("""{"Chat with hidden-1": "x", "Chat with ali@company.co.uk": "y"}""") }
    }

    @Test
    fun `an address after a line break does not break the recording`() {
        val (cleaned, count) = Privacy.hide("""{"t": "Welcome\nali@company.co.uk\tand more"}""")
        assertEquals("""{"t": "Welcome\nhidden-1\tand more"}""", cleaned.replace(Regex("\\{\\s+"), "{").replace(Regex("\\s+\\}"), "}"))
        assertEquals(1, count)
    }

    @Test(timeout = 20_000)
    fun `a long text without spaces does not take minutes`() {
        for (piece in listOf("a1", "a.", "x@y.", "token", "token:", "token='", "token=\\\"", "eyJabcdefgh.", "bearer ", "Cookie:", "\"Cookie:", "\\")) Privacy.hide(piece.repeat(200_000 / piece.length))
    }

    @Test
    fun `hiding a value may not decide a result`() {
        val source = temporary.newFolder().toPath()
        screenResults(source)
        val file = source.resolve("screen-A01.json")
        // The password is also part of what only user A may see. Hidden there, it could no longer be found in a longer text.
        file.writeText(file.readText().replace("note A1", "Horsebattery").replaceFirst("\"nothing\"", "\"nothing\", \"password\": \"Horsebattery staple\""))
        val run = readScreenRuns(source).first { it.first.caseId == "A01" }.first
        val refused = assertThrows(IllegalArgumentException::class.java) { observeScreen(run, file, Subject("fixed", Role.PRODUCT, Verdict.PASS)) }
        assertTrue(refused.message, "made-up data" in refused.message!!)
    }

    @Test
    fun `the device and the app of a report come without private values as well`() {
        val source = temporary.newFolder().toPath()
        screenResults(source) { it.copy(device = it.device.copy(model = "Phone of ali@company.co.uk")) }
        val output = temporary.newFolder().toPath()
        reportFromReadings(arrayOf("--readings=$source", "--output=$output"))
        val written = Files.walk(output).use { files -> files.filter { Files.isRegularFile(it) }.toList() }
        assertTrue(written.any { "Phone of hidden-1" in it.readText(Charsets.ISO_8859_1) })
        assertFalse(written.any { "company.co.uk" in it.readText(Charsets.ISO_8859_1) })
    }

    @Test
    fun `a text with line breaks or signs that no page can hold still has a report`() {
        val source = temporary.newFolder().toPath()
        val shown = "note A1\nsecond line\twith a tab\u0001 and more"
        val leaking = screenResults(source, setOf("A01")) { run ->
            if (run.caseId != "A01") run
            else run.copy(readings = run.readings.mapIndexed { index, one -> if (index == run.readings.lastIndex) one.copy(shown = one.shown + ("note" to shown)) else one })
        }
        val page = pages(correct + leaking).getValue(Language.ENGLISH)
        assertTrue("second line&#9;with a tab\uFFFD and" in page)
        assertEquals("a\uFFFDb \uFFFDc \uFFFD", printable("a\u0000b \uD83Dc \uDE00"))
        assertEquals("whole letters stay", "سحب \uD83D\uDE00\n", printable("سحب \uD83D\uDE00\n"))
    }

    // --- A run that came from somebody else ---------------------------------------------------------------------------

    @Test
    fun `a link is not taken for a picture, and neither is another file`() {
        val secret = temporary.newFile().toPath().apply { writeText("a private key") }
        val source = temporary.newFolder().toPath()
        screenResults(source)
        for (name in listOf("A01-BEFORE_SIGN_OUT.png", "A03-BEFORE_SIGN_OUT.png")) source.resolve(name).deleteExisting()
        source.resolve("A01-BEFORE_SIGN_OUT.png").writeText("a private key")
        assumeLinks { Files.createSymbolicLink(source.resolve("A03-BEFORE_SIGN_OUT.png"), secret) }
        for ((run, file) in readScreenRuns(source).filter { it.first.caseId in setOf("A01", "A03") }) {
            val observed = observeScreen(run, file, Subject("fixed", Role.PRODUCT, Verdict.PASS))
            assertEquals(1, observed.files.count { it.second == null })
        }
    }

    @Test
    fun `a link that waits under the name of a report is replaced and not followed`() {
        val mine = temporary.newFile().toPath().apply { writeText("mine") }
        val folder = folder(correct + cleanScreens)
        assumeLinks { Files.createSymbolicLink(folder.path.resolve("report.html"), mine) }
        assertTrue("<html" in folder.writeReport(Language.entries).readText())
        assertEquals("mine", mine.readText())
        assertEquals("nothing half finished stays", emptyList<String>(), Files.list(folder.path).use { all -> all.map { it.fileName.toString() }.filter { "draft" in it }.toList() })
    }

    /** Windows only lets administrators make links. */
    private fun assumeLinks(make: () -> Unit) = try {
        make()
    } catch (refused: IOException) {
        assumeNoException(refused)
    }

    @Test
    fun `a retest does not believe a verdict that its recording contradicts`() {
        val earlier = folder(unguarded + cleanScreens)
        assertEquals(Verdict.FAIL, readEarlierRun(earlier.recordFile).observations.first { it.attemptId == "A01-1" }.verdict)
        earlier.edit { record -> record.withResult("A01-1") { it.copy(verdict = Verdict.PASS, reasonCode = REASON_OK, differences = emptyList()) } }
        assertThrows(IllegalArgumentException::class.java) { readEarlierRun(earlier.recordFile) }
        val copy = temporary.newFile("earlier.json").toPath().apply { writeText(earlier.recordFile.readText()) }
        assertThrows(IllegalArgumentException::class.java) { readEarlierRun(copy) }
    }

    @Test
    fun `a result with a recording cannot be called not run, and no picture disappears`() {
        val hiddenFailure = folder(unguarded + cleanScreens)
        hiddenFailure.edit { record -> record.withResult("A01-1") { it.copy(verdict = Verdict.NOT_RUN, reasonCode = REASON_NOT_READ, differences = emptyList()) } }
        assertThrows(IllegalArgumentException::class.java) { hiddenFailure.supportedRecord() }
        val lostPicture = folder(correct + cleanScreens)
        lostPicture.edit { record -> record.withResult("A01-1", Layer.SCREEN) { it.copy(evidence = it.evidence.dropLast(1)) } }
        assertThrows(IllegalArgumentException::class.java) { lostPicture.supportedRecord() }
    }

    @Test
    fun `a screen with real addresses on it gets the same verdict without them`() {
        for ((leaking, verdict) in listOf(emptySet<String>() to Verdict.PASS, setOf("A01") to Verdict.FAIL)) {
            val source = temporary.newFolder().toPath()
            screenResults(source, leaking)
            val file = source.resolve("screen-A01.json")
            file.writeText(file.readText().replace("User A", "ali@company.co.uk").replace("User B", "sara@company.co.uk"))
            assertTrue("company.co.uk" in file.readText())
            val run = readScreenRuns(source).first { it.first.caseId == "A01" }.first
            val screen = observeScreen(run, file, Subject("fixed", Role.PRODUCT, Verdict.PASS))
            assertEquals(verdict, screen.observation.verdict)
            assertEquals(2, screen.hidden)
            val folder = folder(correct + screen + cleanScreens.drop(1))
            folder.writeReport(Language.entries)
            val written = Files.walk(folder.path).use { files -> files.filter { Files.isRegularFile(it) }.toList() }
            assertFalse(written.any { "company.co.uk" in Files.readAllBytes(it).toString(Charsets.ISO_8859_1) })
        }
    }

    @Test
    fun `readings from two devices or from another version are not mixed`() {
        val run = readScreenRuns(temporary.newFolder().toPath().also { screenResults(it) }).first().first
        requireOneBuildOnOneDevice(listOf(run, run), "1")
        assertThrows(IllegalArgumentException::class.java) { requireOneBuildOnOneDevice(listOf(run, run.copy(device = DEVICE.copy(model = "other")))) }
        assertThrows(IllegalArgumentException::class.java) { requireOneBuildOnOneDevice(listOf(run), "2") }
        assertThrows(IllegalArgumentException::class.java) { requireOneBuildOnOneDevice(listOf(run, run.copy(app = run.app.copy(id = "other")))) }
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
        for (word in listOf("Fixed", "New problem", "Unchanged")) assertTrue(word, "<td>$word</td>" in page)

        val folder = folder(now, record)
        folder.path.resolve("attachments/state-$CARD-fixed-A01-1.json").deleteExisting()
        val later = folder.writeReport(listOf(Language.ENGLISH)).readText()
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
        assertFalse("a report without the app’s code cannot vouch for the accounts", "made-up accounts" in page || "made up" in page)
    }

    // --- Reports on somebody's own app -------------------------------------------------------------------------------

    @Test
    fun `any app can have a report, in the language it was ordered in`() {
        val output = temporary.newFolder().toPath()
        val before = reportOn(SampleApp.UNGUARDED, output.resolve("before"), "ar")
        assertEquals(listOf("report.ar.html"), before.toFile().list()!!.filter { it.endsWith(".html") })
        assertTrue(before.resolve("report.ar.html").readText().answer(Layer.STATE).startsWith("نعم."))

        val readings = temporary.newFolder().toPath().also { screenResults(it) }
        val after = reportOn(SampleApp.CORRECT, output.resolve("after"), "en", before.resolve("results.json"), readings)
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
        assertTrue(ReportFolder(moved).writeReport(Language.entries).exists())
    }
}
