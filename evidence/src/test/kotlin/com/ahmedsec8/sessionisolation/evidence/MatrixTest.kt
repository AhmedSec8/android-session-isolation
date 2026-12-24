package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.Trace
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class MatrixTest(private val row: MatrixRow, private val run: ScenarioAttempt) {
    @Test
    fun `the verdict is the predicted one`() {
        val result = row.check(run)
        assertEquals(result.judgement.toString(), row.predictions.getValue(run.scenario), result.judgement.verdict)
    }

    @Test
    fun `running again gives the same trace`() {
        // Threads that compete for a lock may be ordered differently each time; the next test covers those.
        assumeFalse(run.scenario.needsTwoThreads)
        assertEquals(row.trace(run), row.trace(run))
    }

    @Test
    fun `the verdict does not depend on thread timing`() {
        assumeTrue(run.scenario.needsTwoThreads)
        val verdicts = List(100) { row.check(run).judgement.verdict }.toSet()
        assertEquals(setOf(row.predictions.getValue(run.scenario)), verdicts)
    }

    @Test
    fun `the judge is never told which implementation it is looking at`() {
        val everythingTheJudgeSees = Json.encodeToString(Trace.serializer(), row.trace(run))
        for (name in MATRIX.map { it.subject.name.substringBefore(',').removeSuffix("SessionStore").removeSuffix("Store") }) {
            assertFalse(name, everythingTheJudgeSees.contains(name, ignoreCase = true))
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}, {1}")
        fun cases(): List<Array<Any>> = MATRIX.flatMap { row -> ScenarioAttempt.all.map { arrayOf(row, it) } }
    }
}

class MatrixCoverageTest {
    @Test
    fun `every scenario is predicted to produce all three verdicts`() {
        for (scenario in Scenario.entries) {
            assertEquals(scenario.name, Verdict.entries.toSet() - Verdict.NOT_RUN, MATRIX.map { it.predictions.getValue(scenario) }.toSet())
        }
    }
}
