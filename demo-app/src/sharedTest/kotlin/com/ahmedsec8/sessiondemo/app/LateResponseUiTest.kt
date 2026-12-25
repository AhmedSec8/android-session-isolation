package com.ahmedsec8.sessiondemo.app

import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the real screen with taps and reads what it displays.
 *
 * This confirms only what stays on screen. Values that come and go between frames are covered by the state checks.
 * The case numbers are those of the client report; every reading is written down by [ScreenEvidence].
 */
@RunWith(AndroidJUnit4::class)
open class LateResponseUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val a1 = ScreenEvidence.Session("A1", DemoViewModel.USER_A)
    private val b1 = ScreenEvidence.Session("B1", DemoViewModel.USER_B)
    private lateinit var evidence: ScreenEvidence

    @Test
    fun vulnerableScreenShowsUserAsProfileToUserB() {
        a01OldResponseAfterNextUser(Variant.VULNERABLE)
        assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_A)
    }

    @Test
    fun fixedScreenKeepsUserBsProfile() {
        a01OldResponseAfterNextUser(Variant.FIXED)
        assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_B)
    }

    @Test
    fun vulnerableScreenShowsUserAsProfileToNobody() {
        a03OldResponseWhileSignedOut(Variant.VULNERABLE)
        assertShown(user = text(R.string.nobody), profile = DemoViewModel.USER_A)
    }

    @Test
    fun fixedScreenStaysEmptyAfterSignOut() {
        a03OldResponseWhileSignedOut(Variant.FIXED)
        assertShown(user = text(R.string.nobody), profile = text(R.string.no_profile))
    }

    @Test
    fun vulnerableScreenEndsUserBsWaitWithUserAsProfile() {
        a04OldResponseWhileNextUserWaits(Variant.VULNERABLE) {
            assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_A)
        }
        assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_B)
    }

    @Test
    fun fixedScreenKeepsUserBWaitingForTheirOwnProfile() {
        a04OldResponseWhileNextUserWaits(Variant.FIXED) {
            assertShown(user = DemoViewModel.USER_B, profile = text(R.string.no_profile))
            compose.onNodeWithTag(Tags.STATUS).assertTextEquals(text(R.string.status_loading))
        }
        assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_B)
    }

    private fun a01OldResponseAfterNextUser(variant: Variant) {
        signOutWithOneResponseHeld("A01", variant)
        signIn(R.string.sign_in_b, b1)
        assertShown(user = DemoViewModel.USER_B, profile = DemoViewModel.USER_B)
        read("NEXT_USER_SHOWN", b1)
        tap(R.string.deliver)
        read("AFTER_OLD_RESPONSE", b1)
        evidence.finish(compose.activity)
    }

    private fun a03OldResponseWhileSignedOut(variant: Variant) {
        signOutWithOneResponseHeld("A03", variant)
        tap(R.string.deliver)
        read("AFTER_OLD_RESPONSE", null)
        evidence.finish(compose.activity)
    }

    private fun a04OldResponseWhileNextUserWaits(variant: Variant, checkAfterOldResponse: () -> Unit) {
        signOutWithOneResponseHeld("A04", variant)
        compose.runOnUiThread { ViewModelProvider(compose.activity)[DemoViewModel::class.java].holdNextResponse() }
        signIn(R.string.sign_in_b, b1)
        assertShown(user = DemoViewModel.USER_B, profile = text(R.string.no_profile))
        read("NEXT_USER_WAITING", b1)
        tap(R.string.deliver)
        checkAfterOldResponse()
        read("AFTER_OLD_RESPONSE", b1)
        tap(R.string.deliver)
        read("NEXT_USER_SHOWN", b1)
        evidence.finish(compose.activity)
    }

    private fun signOutWithOneResponseHeld(caseId: String, variant: Variant) {
        evidence = ScreenEvidence(caseId, variant)
        tap(if (variant == Variant.VULNERABLE) R.string.variant_vulnerable else R.string.variant_fixed)
        signIn(R.string.sign_in_a, a1)
        assertShown(user = DemoViewModel.USER_A, profile = DemoViewModel.USER_A)
        tap(R.string.slow_refresh)
        read("BEFORE_SIGN_OUT", a1)
        tap(R.string.sign_out)
        assertShown(user = text(R.string.nobody), profile = text(R.string.no_profile))
        read("AFTER_SIGN_OUT", null)
    }

    private fun signIn(@StringRes button: Int, session: ScreenEvidence.Session) {
        tap(button)
        evidence.signedIn(session)
    }

    private fun tap(@StringRes label: Int) {
        compose.onNodeWithText(text(label)).performScrollTo().performClick()
    }

    /** Reads every element that is on the screen now. One that is not there is not in the result, and none may be there twice. */
    private fun read(checkpoint: String, active: ScreenEvidence.Session?) {
        compose.waitForIdle()
        val shown = listOf(Tags.SIGNED_IN_USER, Tags.PROFILE_OWNER, Tags.PROFILE_NOTE, Tags.STATUS).mapNotNull { tag ->
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().also { check(it.size <= 1) { "$tag is there ${it.size} times" } }.firstOrNull()
                ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString()?.let { tag to it }
        }.toMap()
        evidence.read(checkpoint, active, shown, compose.activity)
    }

    private fun assertShown(user: String, profile: String) {
        compose.onNodeWithTag(Tags.SIGNED_IN_USER).assertTextEquals(user)
        compose.onNodeWithTag(Tags.PROFILE_OWNER).assertTextEquals(profile)
    }

    private fun text(@StringRes id: Int) = compose.activity.getString(id)
}
