package ru.eleven.ompaway

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.eleven.ompaway.security.InboxItem

/** Real RemoteViews/PendingIntents/RemoteInput in an isolated, unpaired test package. */
class NotificationFormTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val app get() = context.applicationContext as Gateway
    private val id = "notification-form-test"
    private val schema = JSONObject("""{
        "title":"Shade question: favorite color","description":"Choose a color and explain why.","optionNotes":true,
        "sections":[{"blocks":[
            {"kind":"field","field":{"kind":"choice","name":"color","question":"Pick a color","required":true,"other":true,"options":[
                {"value":"red","label":[{"text":"Red"}]},
                {"value":"blue","label":[{"text":"Blue"}],"checked":true},
                {"value":"green","label":[{"text":"Green"}],"disabled":true}]}},
            {"kind":"field","field":{"kind":"choice","name":"extras","question":"Extras","multi":true,"array":true,"options":[
                {"value":"x","label":[{"text":"Extra X"}]},{"value":"y","label":[{"text":"Extra Y"}]}]}},
            {"kind":"field","field":{"kind":"text","name":"reason","question":"Reason","required":true}}
        ]}]
    }""")

    private fun await(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < deadline) {
            instrument.waitForIdleSync()
            if (predicate()) return
            SystemClock.sleep(30)
        }
        assertTrue(message, predicate())
    }

    private fun notification(): Notification {
        var note: Notification? = null
        instrument.runOnMainSync { note = Invites.notification(context, id, app.store.state.pending[id]) }
        return note!!
    }

    private fun view(): View {
        val note = notification()
        var root: View? = null
        instrument.runOnMainSync { root = note.bigContentView.apply(context, FrameLayout(context)) }
        return root!!
    }

    private fun clickOption(index: Int) {
        instrument.runOnMainSync {
            val options = viewOnMain().findViewById<ViewGroup>(R.id.form_options)
            assertTrue(options.getChildAt(index + 1).performClick())
        }
    }

    private fun viewOnMain(): View = Invites.notification(context, id, app.store.state.pending[id])
        .bigContentView.apply(context, FrameLayout(context))

    /** Exercise each short form independently; the combined schema must use the overflow handoff. */
    private fun shortForm(field: Int, option: Int? = null, other: Boolean = false, voice: Boolean = false) {
        val block = JSONObject(schema.getJSONArray("sections").getJSONObject(0).getJSONArray("blocks").getJSONObject(field).toString())
        val definition = block.getJSONObject("field")
        if (option != null) definition.put("options", JSONArray().put(definition.getJSONArray("options").getJSONObject(option)))
        definition.put("other", other)
        instrument.runOnMainSync {
            app.forms[id] = JSONObject().put("voice", voice).put("optionNotes", true).put("sections",
                JSONArray().put(JSONObject().put("blocks", JSONArray().put(block))))
            Invites.show(context, id, app.store.state.pending[id])
        }
    }

    private fun reply(action: Notification.Action, text: String) {
        val input = action.remoteInputs.single()
        val fill = Intent()
        RemoteInput.addResultsToIntent(arrayOf(input), fill, Bundle().apply { putCharSequence(input.resultKey, text) })
        action.actionIntent.send(context, 0, fill)
    }

    private fun selectBlue() {
        if (InstrumentationRegistry.getArguments().getString("shadeInput") != "true") {
            clickOption(0)
            return
        }
        // Optional real-shade acceptance: tap Blue on the device within a minute.
        // Some Android versions deliberately redact notification accessibility nodes.
        instrument.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < deadline && app.notificationStates[id]?.focus?.get("color") != "blue") {
            SystemClock.sleep(100)
        }
        assertEquals("Tap Blue in the expanded notification shade", "blue", app.notificationStates[id]?.focus?.get("color"))
        instrument.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    @Test fun releaseChecklistOpensAsAWholeRatherThanSubmittingAPartialAnswer() {
        assumeTrue(BuildConfig.ISOLATED_INTEGRATION)
        var safe = false
        instrument.runOnMainSync { safe = !app.paired && app.store.state.pending.isEmpty() }
        assumeTrue(safe)
        assumeTrue(Invites.allowed(context))
        val title = "What must be ready before the first release?"
        fun choice(name: String, question: String, multi: Boolean, checked: Set<Int>, vararg labels: String) =
            JSONObject().put("kind", "choice").put("name", name).put("question", question).put("required", true)
                .put("multi", multi).put("array", multi).put("options", JSONArray().apply {
                    labels.forEachIndexed { index, label ->
                        put(JSONObject().put("value", "$index").put("checked", index in checked)
                            .put("label", JSONArray().put(JSONObject().put("text", label))))
                    }
                })
        val fields = listOf(
            choice("blockers", "Choose at least two", true, setOf(0, 4),
                "Let people answer a pending question from the notification drawer.",
                "Keep drafts intact when the phone disconnects and reconnects.",
                "Show a receipt only after the desktop confirms the answer.",
                "Keep question text and answer choices off the public lock screen.",
                "Let people attach a note to an individual choice without losing the other selections they have already made.",
                "Let the desktop close a question that is still open on the phone.",
                "Use the system ringtone only when someone explicitly starts a call.",
                "Explain what to do if the desktop cannot confirm a submission."),
            choice("timing", "When should these changes ship?", false, setOf(1),
                "Before the first public release", "During the limited rollout, before wider availability",
                "In the next scheduled update after launch"),
            JSONObject().put("kind", "text").put("name", "reason").put("required", true)
                .put("question", "Why are these release blockers?").put("placeholder", "Add your note…"))
        val form = JSONObject().put("title", title).put("description",
            "Review the release checklist below. Think about someone answering from their phone while their desktop is unattended: " +
                "the connection may drop, the screen may be locked, or the question may close before they finish. " +
                "Select the changes you would block the release on. In your note, describe the failure that matters most and who it would affect.")
            .put("sections", JSONArray().put(JSONObject().put("blocks", JSONArray(fields.map {
                JSONObject().put("kind", "field").put("field", it)
            }))))
        val oldPreview = app.inviteSettings.showPreview
        try {
            instrument.runOnMainSync {
                app.inviteSettings.showPreview = true
                app.reconcileInbox(listOf(InboxItem(id, "Example", title, System.currentTimeMillis())))
                app.forms[id] = form
                app.store.invite(id, true)
                Invites.show(context, id, app.store.state.pending[id])
            }
            val card = view()
            assertEquals(title, card.findViewById<TextView>(R.id.form_title).text.toString())
            assertEquals(context.uiString(R.string.open_full_question), card.findViewById<TextView>(R.id.form_submit).text)
            assertEquals(0, card.findViewById<ViewGroup>(R.id.form_options).childCount)
            if (InstrumentationRegistry.getArguments().getString("captureChecklist") == "true") {
                val ui = instrument.uiAutomation
                assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
                try {
                    ui.waitForIdle(500, 5000)
                    context.cacheDir.resolve("release-checklist-shade.png").outputStream().use {
                        assertTrue(ui.takeScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            }
            if (InstrumentationRegistry.getArguments().getString("captureFullChecklist") == "true") captureFullChecklist()
        } finally { resetFixture(oldPreview) }
    }

    /** Capture the laid-out scroll content of the real detail activity, including the actions below the fold. */
    private fun captureFullChecklist() {
        val prefs = ScreenPreferences(context)
        val oldQuality = prefs.quality
        var activity: android.app.Activity? = null
        try {
            prefs.quality = 2
            val detail = instrument.startActivitySync(Intent(context, InboxActivity::class.java)
                .setAction(Invites.OPEN).putExtra(Invites.ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            activity = detail
            instrument.waitForIdleSync()
            fun scrollIn(v: View): android.widget.ScrollView? {
                if (v is android.widget.ScrollView) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) scrollIn(v.getChildAt(i))?.let { return it }
                return null
            }
            val scroll = requireNotNull(scrollIn(detail.window.decorView))
            val content = scroll.getChildAt(0)
            require(content.height > scroll.height)
            val image = android.graphics.Bitmap.createBitmap(content.width, content.height, android.graphics.Bitmap.Config.ARGB_8888)
            instrument.runOnMainSync {
                val canvas = android.graphics.Canvas(image)
                canvas.drawColor(RadianceUi.surfaceColor)
                content.draw(canvas)
            }
            context.cacheDir.resolve("release-checklist-full.png").outputStream().use {
                assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            image.recycle()
        } finally {
            instrument.runOnMainSync { activity?.finish(); prefs.quality = oldQuality }
            instrument.waitForIdleSync()
        }
    }

    @Test fun choicesNotesOtherMultipleFieldsAndSubmissionUseRealNotificationControls() {
        assumeTrue(BuildConfig.ISOLATED_INTEGRATION)
        var safe = false
        instrument.runOnMainSync { safe = !app.paired && app.store.state.pending.isEmpty() }
        assumeTrue("Never change a paired or occupied test package", safe)
        assumeTrue(Invites.allowed(context))
        val oldPreview = app.inviteSettings.showPreview
        try {
            instrument.runOnMainSync {
                app.inviteSettings.showPreview = true
                app.reconcileInbox(listOf(InboxItem(id, "Example", "Shade question: favorite color", System.currentTimeMillis())))
                app.forms[id] = schema
                app.store.invite(id, true)
                Invites.show(context, id, app.store.state.pending[id])
            }
            var note = notification()
            assertEquals(Notification.CATEGORY_MESSAGE, note.category)
            assertEquals(0, note.flags and Notification.FLAG_INSISTENT)
            assertNull(note.fullScreenIntent)
            assertNotNull(note.bigContentView)
            assertFalse(note.actions.orEmpty().any { it.title.toString() == "Answer call" })
            assertFalse(note.publicVersion.extras.toString().contains("favorite"))
            assertEquals("Shade question: favorite color", view().findViewById<TextView>(R.id.form_title).text.toString())
            assertEquals("blue", app.drafts[id]!!.getString("color"))
            assertEquals(context.uiString(R.string.open_full_question), view().findViewById<TextView>(R.id.form_submit).text)
            shortForm(0, 1, voice = true)
            selectBlue()
            await("Blue did not become note focus") { app.notificationStates[id]?.focus?.get("color") == "blue" }
            note = notification()
            val blueNote = note.actions.single { !it.remoteInputs.isNullOrEmpty() }
            reply(blueNote, "A calm color")
            await("Note did not arrive through RemoteInput") { app.noteDrafts[id]?.optJSONObject(0)?.optString("text") == "A calm color" }
            shortForm(0, 0)
            clickOption(0)
            await("Radio selection did not change") { app.drafts[id]?.optString("color") == "red" }
            reply(blueNote, "Must not attach to Red")
            instrument.waitForIdleSync()
            assertEquals("A calm color", app.noteDrafts[id]!!.getJSONObject(0).getString("text"))
            instrument.runOnMainSync { app.drafts[id]!!.remove("color") } // Begin an unanswered Other fixture.
            shortForm(0, 2, other = true)
            instrument.runOnMainSync { assertFalse(viewOnMain().findViewById<ViewGroup>(R.id.form_options).getChildAt(1).isEnabled) }
            clickOption(1) // Other, immediately below the disabled option.
            await("Other did not select") { "color" in app.notificationStates[id]!!.otherPending }
            reply(notification().actions.single { !it.remoteInputs.isNullOrEmpty() }, "Violet")
            await("Other text was not saved") { app.drafts[id]?.optString("color") == "Violet" }
            shortForm(1)
            clickOption(0)
            await("First checkbox was not saved") { app.drafts[id]?.optJSONArray("extras")?.length() == 1 }
            clickOption(1)
            await("Second checkbox was not saved") { app.drafts[id]?.optJSONArray("extras")?.length() == 2 }
            shortForm(2)
            assertFalse(view().findViewById<View>(R.id.form_submit).isEnabled)
            reply(notification().actions.single { !it.remoteInputs.isNullOrEmpty() }, "Because it is restful")
            await("Text reply was not saved") { app.drafts[id]?.optString("reason") == "Because it is restful" }
            // No paired transport exists: pressing Submit must report not-sent, never fake success.
            instrument.runOnMainSync { assertTrue(viewOnMain().findViewById<View>(R.id.form_submit).performClick()) }
            await("Disconnected submit did not report failure") { app.formMessage(id)?.contains("not sent", ignoreCase = true) == true }
            assertFalse(id in app.submitting)
            assertTrue(id in app.store.state.pending)
            assertEquals(0, app.noteDrafts[id]!!.length()) // Deselected Blue's note is not submitted with Violet.
            assertEquals("Violet", app.drafts[id]!!.getString("color"))
        } catch (failure: Throwable) {
            context.cacheDir.resolve("shade-failure.png").outputStream().use {
                instrument.uiAutomation.takeScreenshot()?.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            val posted = context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == id }
            throw AssertionError("Shade fixture failed; question notification posted=$posted", failure)
        } finally { resetFixture(oldPreview) }
    }

    private fun resetFixture(oldPreview: Boolean) {
        instrument.runOnMainSync {
            Invites.cancel(context, id)
            app.forms.remove(id); app.drafts.remove(id); app.noteDrafts.remove(id)
            app.notificationStates.remove(id); app.externalDrafts.remove(id); app.formMessages.remove(id)
            app.inviteSettings.showPreview = oldPreview
            app.reconcileInbox(emptyList())
            app.store.state.invited.remove(id); app.store.state.closed.remove(id)
            app.store.state.alerted.remove(id); app.store.state.acknowledged.remove(id)
            app.store.reconcile(emptyList())
        }
    }
}
