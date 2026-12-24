package com.ahmedsec8.sessiondemo.app

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.view.WindowInsets
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes down what the screen showed at each checkpoint, with a picture of the same moment.
 *
 * Gradle passes the output directory to instrumented tests and copies the files back. Without it, on Robolectric for
 * example, nothing is written: there is no real frame to take a picture of.
 */
class ScreenEvidence(private val caseId: String, private val variant: Variant) {
    class Session(val id: String, val user: String)

    private val directory: File? =
        InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
    private val sessions = mutableListOf<Session>()
    private val readings = JSONArray()
    private val name = "$caseId-${variant.name.lowercase(Locale.ROOT)}"

    fun signedIn(session: Session) {
        sessions += session
    }

    fun read(checkpoint: String, active: Session?, shown: Map<String, String>, activity: Activity) {
        val position = readings.length() + 1
        val picture = "$name-$position-${checkpoint.lowercase(Locale.ROOT)}.png"
        val saved = directory != null && savePicture(File(directory, picture), activity)
        readings.put(
            JSONObject()
                .put("checkpoint", checkpoint)
                .put("active_session", active?.id ?: JSONObject.NULL)
                .put("shown", JSONObject(shown))
                .put("screenshot", if (saved) picture else JSONObject.NULL),
        )
    }

    fun finish(activity: Activity) {
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val report = JSONObject()
            .put("case_id", caseId)
            .put("attempt_id", "$caseId-1")
            .put("adapter", "profile-card")
            .put("variant", variant.name.lowercase(Locale.ROOT))
            .put("app", JSONObject().put("id", activity.packageName).put("version", info.versionName).put("build", "debug"))
            .put("device", device())
            .put("recorded_at", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).format(Date()))
            .put(
                "sessions",
                JSONArray(
                    sessions.map {
                        JSONObject().put("id", it.id).put("user", it.user)
                            .put("markers", JSONArray(listOf(DemoProfileApi.noteOf(it.id))))
                    },
                ),
            )
            .put("readings", readings)
            .put("completed", true)
        directory?.let { File(it, "screen-$name.json").writeText(report.toString(2)) }
    }

    private fun device() = JSONObject()
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("android", Build.VERSION.RELEASE)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
        .put("locale", Locale.getDefault().toLanguageTag())

    /** Takes the real frame and cuts off the system bars, which can show notifications of whoever owns the device. */
    private fun savePicture(file: File, activity: Activity): Boolean {
        val frame = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return false
        val (top, bottom) = systemBars(activity)
        val content = Bitmap.createBitmap(frame, 0, top, frame.width, frame.height - top - bottom)
        file.outputStream().use { content.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return true
    }

    @Suppress("DEPRECATION") // The replacement needs API 30.
    private fun systemBars(activity: Activity): Pair<Int, Int> {
        val insets = activity.window.decorView.rootWindowInsets ?: return 0 to 0
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return insets.systemWindowInsetTop to insets.systemWindowInsetBottom
        return insets.getInsets(WindowInsets.Type.systemBars()).let { it.top to it.bottom }
    }
}
