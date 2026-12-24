package com.ahmedsec8.sessiondemo.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import org.junit.Test
import org.robolectric.annotation.Config

/** The whole UI test again on a phone set to Arabic. */
@Config(qualifiers = "ar-ldrtl")
class ArabicUiTest : LateResponseUiTest() {
    @Test
    fun theScreenIsInArabic() {
        compose.onNodeWithText("تسجيل الدخول باسم User A").assertIsDisplayed()
    }
}
