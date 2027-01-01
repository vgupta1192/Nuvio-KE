package com.nuvio.tv.baselineprofile

import android.os.SystemClock
import android.util.Log
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.regex.Pattern
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Fork package (KE); was com.nuvio.tv.test upstream, a retired id whose legacy signing chain
// can't install over KE builds (T1, 2026-09-05).
private const val TARGET_PACKAGE = "com.nuvio.tv.ke"

// English labels: the walk forces the en-US locale so they match on any device language.
private const val QR_SKIP_LABEL = "Continue without account"
private const val WELCOME_EYEBROW = "SET UP FOR THIS TV"
private const val WELCOME_CONTINUE_LABEL = "Continue"
private const val HOME_TAB_LABEL = "Home"
private const val LOG_TAG = "NuvioBpGen"

// Spec 182 S3 run evidence: each journey's arrival is logged (logcat tag NuvioBpGen) and
// screenshotted to /data/local/tmp/bpgen-<step>.png (adb pull after the run).
private fun MacrobenchmarkScope.reached(step: String) {
    Log.i(LOG_TAG, "reached $step")
    device.executeShellCommand("screencap -p /data/local/tmp/bpgen-$step.png")
}

/**
 * Spec 182 S3 (P203): two collections, so the startup profile is a real subset again.
 * [startup] alone feeds `startup-prof.txt` (DEX layout, `dexLayoutOptimization`); both feed
 * `baseline-prof.txt`. The old single walk marked everything as startup, which made the two
 * generated files byte-identical and the DEX layout pointless.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    /** Cold start through first-run onboarding to Home's first rows. */
    @Test
    fun startup() = rule.collect(packageName = TARGET_PACKAGE, includeInStartupProfile = true) {
        withEnglishLandscape { startToHome() }
    }

    /**
     * Baseline only: Home row scroll and Detail. Spec 182 (Arshad 9df93a9c): the Live TV journey is
     * dropped after five generation failures on its D-pad navigation.
     */
    @Test
    fun journeys() = rule.collect(packageName = TARGET_PACKAGE, includeInStartupProfile = false) {
        withEnglishLandscape {
            startToHome()
            homeRowsAndDetail()
        }
    }
}

private fun MacrobenchmarkScope.withEnglishLandscape(block: MacrobenchmarkScope.() -> Unit) {
    // setprop needs the rooted generation emulator (docs/project/baseline-profile-procedure-2026-08-31.md).
    val originalLocale = device.executeShellCommand("getprop persist.sys.locale").trim()
    device.executeShellCommand("setprop persist.sys.locale en-US")
    device.executeShellCommand("settings put system system_locales en-US")
    // MainActivity does not lock orientation; a portrait phone AVD (pixel_6) overlaps TV-width layouts.
    val forcedLandscape = device.displayWidth < device.displayHeight
    if (forcedLandscape) {
        device.setOrientationLeft()
        device.waitForIdle()
    }
    try {
        block()
    } finally {
        if (forcedLandscape) {
            device.unfreezeRotation()
        }
        if (originalLocale.isNotBlank()) {
            device.executeShellCommand("setprop persist.sys.locale $originalLocale")
            device.executeShellCommand("settings put system system_locales $originalLocale")
        }
    }
}

// Each iteration cold-starts; only the first run after install shows the QR screen and the welcome card.
private fun MacrobenchmarkScope.startToHome() {
    pressHome()
    startActivityAndWait()
    check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE)), 10_000) == true) {
        "App package $TARGET_PACKAGE did not appear"
    }
    if (device.wait(Until.hasObject(By.text(QR_SKIP_LABEL)), 8_000) == true) {
        // Initial focus is Refresh QR in the right-hand card; Continue without account sits in the left column.
        check(
            device.focusAndSelect(QR_SKIP_LABEL) { step ->
                if (step % 2 == 0) pressDPadLeft() else pressDPadDown()
            }
        ) { "Failed to skip QR sign-in via \"$QR_SKIP_LABEL\"" }
        reached("qr-skipped")
    }
    if (device.wait(Until.hasObject(By.text(WELCOME_EYEBROW)), 5_000) == true) {
        check(device.focusAndSelect(WELCOME_CONTINUE_LABEL)) {
            "Failed to dismiss welcome card via \"$WELCOME_CONTINUE_LABEL\""
        }
    }
    check(device.wait(Until.hasObject(By.text(HOME_TAB_LABEL)), 10_000) == true) {
        "Home tab \"$HOME_TAB_LABEL\" did not appear"
    }
    check(device.waitForHomeContentFocus(timeoutMs = 20_000)) {
        "Home catalog rows did not load and take focus within 20s"
    }
    reached("home")
    device.waitForIdle()
    Thread.sleep(500)
}

private fun MacrobenchmarkScope.homeRowsAndDetail() {
    // Home focuses row 0, card 0 once rows load; walk across it (row and card rendering paths).
    repeat(6) {
        device.pressDPadRight()
        device.waitForIdle()
        Thread.sleep(120)
    }
    // Down through the rows (vertical list and prefetch paths).
    repeat(6) {
        device.pressDPadDown()
        device.waitForIdle()
        Thread.sleep(150)
    }
    repeat(2) {
        device.pressDPadUp()
        device.waitForIdle()
        Thread.sleep(120)
    }
    // Open the focused title (Detail hides the top bar), then return to Home.
    device.pressDPadCenter()
    check(device.wait(Until.gone(By.text(HOME_TAB_LABEL)), 8_000) == true) {
        "Detail screen did not open from Home (\"$HOME_TAB_LABEL\" tab still visible)"
    }
    device.waitForIdle()
    Thread.sleep(2_500)
    reached("detail")
    device.pressBack()
    check(device.wait(Until.hasObject(By.text(HOME_TAB_LABEL)), 8_000) == true) {
        "Back from Detail did not return to Home (\"$HOME_TAB_LABEL\" tab missing)"
    }
    device.waitForIdle()
    Thread.sleep(800)
}

/**
 * Waits until Home's real catalog content (not the startup skeleton, top bar, or empty/error
 * message) holds focus. Home requests focus on row 0, card 0 once catalog rows render.
 */
private fun UiDevice.waitForHomeContentFocus(timeoutMs: Long): Boolean {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (SystemClock.uptimeMillis() < deadline) {
        try {
            val focused = findObject(By.focused(true))
            if (focused != null && isHomeContentCard(focused)) return true
        } catch (_: StaleObjectException) {
            // Node left composition mid-query; retry until deadline.
        }
        Thread.sleep(200)
    }
    return false
}

private fun UiDevice.isHomeContentCard(focused: UiObject2): Boolean {
    if (!focused.isClickable) return false
    // Top-bar items sit in the upper strip; Home rows sit in the lower band.
    if (focused.visibleBounds.top <= displayHeight / 4) return false
    val text = focused.text?.trim().orEmpty()
    if (text.equals("Open addons", ignoreCase = true) || text.equals("Retry", ignoreCase = true)) {
        return false
    }
    return true
}

/**
 * Moves D-pad focus with [move] until the control carrying [label] is focused, then selects it,
 * since TV devices have no touch input. The default move alternates Down and Right so both
 * vertical lists and side-by-side cards are reachable. With [awaitGone], the select counts only
 * once the label is gone, so a mis-selection keeps searching instead of moving on.
 */
private fun UiDevice.focusAndSelect(
    label: String,
    maxSteps: Int = 24,
    exact: Boolean = true,
    awaitGone: Boolean = true,
    move: UiDevice.(step: Int) -> Unit = { step -> if (step % 2 == 0) pressDPadDown() else pressDPadRight() }
): Boolean {
    val quoted = Pattern.quote(label)
    val flags = if (exact) Pattern.CASE_INSENSITIVE else Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    val pattern = Pattern.compile(if (exact) quoted else ".*$quoted.*", flags)
    if (wait(Until.hasObject(By.text(pattern)), 10_000) != true) return false
    repeat(maxSteps) { step ->
        if (isFocusedLabel(pattern)) {
            pressDPadCenter()
            waitForIdle()
            Thread.sleep(1_500)
            if (!awaitGone || wait(Until.gone(By.text(pattern)), 5_000) == true) return true
        }
        move(step)
        waitForIdle()
        Thread.sleep(250)
    }
    return false
}

// Whether the focused control carries the label; nodes that vanish mid-query count as a non-match.
private fun UiDevice.isFocusedLabel(pattern: Pattern): Boolean {
    return try {
        val focused = findObject(By.focused(true)) ?: return false
        if (focused.text?.let { pattern.matcher(it).matches() } == true) return true
        // Require the focused node to be the clickable control itself so a large parent container is not mistaken for the button.
        focused.isClickable && focused.findObject(By.text(pattern)) != null
    } catch (e: StaleObjectException) {
        false
    }
}
