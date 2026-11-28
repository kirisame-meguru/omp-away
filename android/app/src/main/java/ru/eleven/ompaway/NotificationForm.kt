package ru.eleven.ompaway

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject

/**
 * Answers a question from the notification shade with native RemoteViews and RemoteInput.
 * The handset keeps only a draft; the desktop still validates and owns every submission.
 */
internal object NotificationForm {
    private const val ACTION = "ru.eleven.ompaway.NOTIFICATION_FORM"
    private const val INPUT = "input"

    /** Shade-only state; drafts themselves are shared with the in-app form. */
    class State {
        var message: String? = null
        /** Fields whose Other choice is selected but whose text has not been entered yet. */
        val otherPending = mutableSetOf<String>()
        /** Option value that receives the next note, per field. */
        val focus = mutableMapOf<String, String>()
    }

    private class Option(val value: String, val label: String, val disabled: Boolean)
    private class Field(val json: JSONObject) {
        val name: String = json.getString("name")
        val text = json.getString("kind") == "text"
        val multi = json.optBoolean("multi")
        val array = json.optBoolean("array")
        val required = json.optBoolean("required")
        val other = json.optBoolean("other")
        val caption: String = json.optString("question", name)
        val options = json.optJSONArray("options")?.let { list ->
            List(list.length()) { i ->
                val option = list.getJSONObject(i)
                val value = option.getString("value")
                Option(value, spans(option.optJSONArray("label")).ifEmpty { value }, option.optBoolean("disabled"))
            }
        }.orEmpty()
        /** Rows include a trailing Other row when the field allows it. */
        val rows get() = options.size + if (other) 1 else 0
    }

    private fun spans(items: JSONArray?) = buildString {
        if (items != null) for (i in 0 until items.length()) append(items.getJSONObject(i).optString("text"))
    }

    private fun fields(schema: JSONObject): List<Field> = buildList {
        val sections = schema.getJSONArray("sections")
        for (i in 0 until sections.length()) {
            val blocks = sections.getJSONObject(i).getJSONArray("blocks")
            for (j in 0 until blocks.length()) {
                val block = blocks.getJSONObject(j)
                if (block.getString("kind") == "field") add(Field(block.getJSONObject("field")))
            }
        }
    }

    /** Authored title and prose: what the in-app form shows above its fields. */
    private fun heading(schema: JSONObject): Pair<String, String> {
        val prose = mutableListOf<String>()
        var title = schema.optString("title")
        schema.optString("description").takeIf { it.isNotBlank() }?.let(prose::add)
        val sections = schema.getJSONArray("sections")
        for (i in 0 until sections.length()) {
            val section = sections.getJSONObject(i)
            val caption = spans(section.optJSONArray("title"))
            if (title.isBlank() && caption.isNotBlank()) title = caption
            val blocks = section.getJSONArray("blocks")
            for (j in 0 until blocks.length()) {
                val block = blocks.getJSONObject(j)
                when (block.getString("kind")) {
                    "text" -> spans(block.optJSONArray("spans")).takeIf { it.isNotBlank() && it != title }?.let(prose::add)
                    "list" -> block.optJSONArray("items")?.let { items ->
                        for (k in 0 until items.length()) prose.add("• " + spans(items.getJSONArray(k)))
                    }
                }
            }
        }
        return title to prose.distinct().joinToString("\n")
    }

    private fun selected(draft: JSONObject, name: String): MutableList<String> = when (val raw = draft.opt(name)) {
        is JSONArray -> MutableList(raw.length()) { raw.getString(it) }
        null, JSONObject.NULL -> mutableListOf()
        else -> mutableListOf(raw.toString())
    }

    private fun store(draft: JSONObject, field: Field, values: List<String>) {
        if (field.array) draft.put(field.name, JSONArray(values))
        else if (values.isEmpty()) draft.remove(field.name)
        else draft.put(field.name, values.first())
    }

    private fun custom(field: Field, values: List<String>) = values.firstOrNull { value -> field.options.none { it.value == value } }

    /** Same defaults as the in-app form: checked options and authored text values. */
    private fun draft(app: Gateway, id: String, fields: List<Field>): JSONObject = app.drafts.getOrPut(id) {
        JSONObject().also { draft ->
            for (field in fields) {
                if (field.text) draft.put(field.name, field.json.optString("value"))
                else {
                    val list = field.json.getJSONArray("options")
                    store(draft, field, (0 until list.length()).map(list::getJSONObject)
                        .filter { it.optBoolean("checked") && !it.optBoolean("disabled") }.map { it.getString("value") })
                }
            }
        }
    }

    private fun note(notes: JSONArray?, name: String, value: String): String? {
        if (notes != null) for (i in 0 until notes.length()) {
            val note = notes.getJSONObject(i)
            if (note.optString("name") == name && note.optString("value") == value) return note.optString("text")
        }
        return null
    }

    private fun broadcast(context: Context, id: String, op: String, field: Int = 0, option: Int = 0, input: Boolean = false): PendingIntent {
        val uri = Uri.Builder().scheme("omp-away").authority("form").appendPath(id).appendPath(op)
            .appendPath(field.toString()).appendPath(option.toString()).build()
        val intent = Intent(context, NotificationFormReceiver::class.java).setAction(ACTION).setData(uri)
        // RemoteInput must fill in the reply, so only those explicit, receiver-bound intents are mutable.
        val mutability = if (input) { if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0 } else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutability)
    }

    private fun inputAction(context: Context, id: String, op: String, field: Int, title: String, hint: String, option: Int = 0) =
        Notification.Action.Builder(null, title, broadcast(context, id, op, field, option, input = true))
            .addRemoteInput(RemoteInput.Builder(INPUT).setLabel(hint).build()).build()

    /** Returns false when the schema cannot be rendered; callers then keep the generic actions. */
    fun decorate(context: Context, builder: Notification.Builder, app: Gateway, id: String, schema: JSONObject, negative: PendingIntent): Boolean {
        val fields = try { fields(schema) } catch (_: org.json.JSONException) { return false }
        if (fields.isEmpty()) return false
        val state = app.notificationStates.getOrPut(id) { State() }
        val draft = draft(app, id, fields)
        val notes = app.noteDrafts[id]
        val optionNotes = schema.optBoolean("optionNotes")
        val submitting = id in app.submitting
        val view = RemoteViews(context.packageName, R.layout.notification_form)
        val (title, body) = heading(schema)
        fun text(viewId: Int, value: CharSequence?) {
            view.setTextViewText(viewId, value ?: "")
            view.setViewVisibility(viewId, if (value.isNullOrBlank()) View.GONE else View.VISIBLE)
        }
        text(R.id.form_title, title)
        text(R.id.form_body, body)
        val inputs = mutableListOf<Notification.Action>()
        // Never parcel unbounded collections to SystemUI. A large question opens as a single
        // scrollable native form; no subset of it can accidentally be submitted from the shade.
        var inline = fields.sumOf { 1 + it.rows } <= 10
        if (inline) for ((index, field) in fields.withIndex()) {
            val caption = RemoteViews(context.packageName, R.layout.notification_caption)
            caption.setTextViewText(R.id.form_caption, RadianceUi.fieldCaption(field.caption, field.required))
            view.addView(R.id.form_options, caption)
            var input: Notification.Action? = null
            if (field.text) {
                val current = draft.optString(field.name)
                if (current.isNotBlank()) caption.setTextViewText(R.id.form_caption, android.text.SpannableStringBuilder(RadianceUi.fieldCaption(field.caption, field.required)).append("\n").append(current))
                input = inputAction(context, id, "text", index, context.uiString(R.string.your_answer), field.caption)
            } else {
                val values = selected(draft, field.name)
                val customValue = custom(field, values)
                val otherSelected = customValue != null || field.name in state.otherPending
                for (row in 0 until field.rows) {
                    val option = field.options.getOrNull(row)
                    val checked = if (option != null) option.value in values else otherSelected
                    val mark = if (field.multi) (if (checked) R.drawable.shade_checkbox_on else R.drawable.shade_checkbox_off)
                        else (if (checked) R.drawable.shade_radio_on else R.drawable.shade_radio_off)
                    val label = option?.label ?: (context.uiString(R.string.other) + (customValue?.let { ": $it" } ?: ""))
                    val noted = note(notes, field.name, option?.value ?: customValue.orEmpty())?.takeIf { checked && it.isNotBlank() }
                    val line = RemoteViews(context.packageName, R.layout.notification_option)
                    line.setTextViewCompoundDrawablesRelative(R.id.form_option, mark, 0, 0, 0)
                    line.setTextViewText(R.id.form_option, label + (noted?.let { "\n    ✎ $it" } ?: ""))
                    if (checked) line.setInt(R.id.form_option, "setBackgroundResource", R.drawable.shade_selected)
                    if (option?.disabled == true || submitting) line.setBoolean(R.id.form_option, "setEnabled", false)
                    else line.setOnClickPendingIntent(R.id.form_option, broadcast(context, id, "select", index, row))
                    view.addView(R.id.form_options, line)
                }
                val focus = state.focus[field.name]?.takeIf { it in values }
                if (otherSelected && customValue == null)
                    input = inputAction(context, id, "other", index, context.uiString(R.string.notification_other_answer),
                        context.uiString(R.string.your_answer))
                else if (optionNotes && focus != null) {
                    val focusLabel = field.options.firstOrNull { it.value == focus }?.label ?: focus
                    input = inputAction(context, id, "note", index,
                        context.uiString(if (note(notes, field.name, focus).isNullOrBlank()) R.string.notification_add_note else R.string.notification_edit_note),
                        context.uiString(R.string.notes_for, focusLabel), field.options.indexOfFirst { it.value == focus }.let { if (it < 0) field.options.size else it })
                }
            }
            input?.let(inputs::add)
        }
        text(R.id.form_message, state.message ?: app.formMessage(id))
        val canSubmit = !submitting && app.idle && fields.none { field ->
            field.name in state.otherPending || field.required &&
                (if (field.text) draft.optString(field.name).isBlank() else selected(draft, field.name).isEmpty())
        }
        fun primary(label: Int, enabled: Boolean, target: PendingIntent) {
            view.setTextViewText(R.id.form_submit, context.uiString(label))
            view.setInt(R.id.form_submit, "setBackgroundResource", if (enabled) R.drawable.shade_primary else R.drawable.shade_control)
            view.setTextColor(R.id.form_submit, if (enabled) RadianceUi.surfaceColor else RadianceUi.disabled)
            view.setBoolean(R.id.form_submit, "setEnabled", enabled)
            if (enabled) view.setOnClickPendingIntent(R.id.form_submit, target)
        }
        primary(R.string.submit_answer, canSubmit, broadcast(context, id, "submit"))
        if (schema.optBoolean("voice", true) && app.idle && !submitting) {
            view.setTextViewText(R.id.form_voice_label, context.uiString(R.string.answer_by_voice))
            view.setOnClickPendingIntent(R.id.form_voice, Invites.intent(context, id, Invites.ANSWER, true))
        } else view.setViewVisibility(R.id.form_voice, View.GONE)
        view.setTextViewText(R.id.form_negative, context.uiString(R.string.not_now))
        view.setOnClickPendingIntent(R.id.form_negative, negative)
        if (inline && inputs.size <= 3) {
            val dp = context.resources.configuration.screenWidthDp.coerceIn(240, 480) - 96
            val content = view.apply(context, android.widget.FrameLayout(context))
            content.measure(View.MeasureSpec.makeMeasureSpec(RadianceUi.dp(context, dp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.UNSPECIFIED)
            inline = content.measuredHeight <= RadianceUi.dp(context, if (inputs.isEmpty()) 250 else 210)
        } else inline = false
        if (!inline) {
            if (title.isBlank()) text(R.id.form_title, app.store.state.pending[id]?.question)
            view.removeAllViews(R.id.form_options)
            view.setInt(R.id.form_title, "setMaxLines", 2)
            view.setInt(R.id.form_body, "setMaxLines", 2)
            view.setInt(R.id.form_message, "setMaxLines", 1)
            primary(R.string.open_full_question, true, Invites.intent(context, id, Invites.OPEN, true))
        } else if (!submitting) inputs.forEach(builder::addAction)
        builder.setStyle(Notification.DecoratedCustomViewStyle()).setCustomBigContentView(view)
        return true
    }

    /** Main-thread handler for every notification control. */
    fun handle(app: Gateway, intent: Intent) {
        val path = intent.data?.pathSegments ?: return
        if (intent.action != ACTION || path.size != 4) return
        val id = path[0].takeIf(::validId) ?: return
        val op = path[1]
        val fieldIndex = path[2].toIntOrNull() ?: return
        val row = path[3].toIntOrNull() ?: return
        val schema = app.notificationForm(id)
        if (schema == null) {
            // The process may have been reclaimed while SystemUI kept the card. Refetch
            // its authenticated schema, never reinterpret a stale selection or resend a reply.
            if (id in app.store.state.pending) {
                app.store.needsSync = true
                SilenceJob.schedule(app)
                Invites.receipt(app, id, app.uiString(R.string.reconnect_to_answer))
            }
            app.refreshNotification(id)
            return
        }
        if (id in app.submitting) { app.refreshNotification(id); return }
        val fields = try { fields(schema) } catch (_: org.json.JSONException) { return }
        val field = fields.getOrNull(fieldIndex) ?: return
        val state = app.notificationStates.getOrPut(id) { State() }
        val draft = draft(app, id, fields)
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(INPUT)?.toString()
        state.message = null
        when (op) {
            "select" -> if (!field.text && row in 0 until field.rows) {
                val values = selected(draft, field.name)
                val customValue = custom(field, values)
                val option = field.options.getOrNull(row)
                if (option == null) {
                    val wasSelected = customValue != null || field.name in state.otherPending
                    if (customValue != null) values.remove(customValue)
                    if (wasSelected) state.otherPending.remove(field.name)
                    else {
                        if (!field.multi) values.clear()
                        state.otherPending.add(field.name)
                    }
                } else if (!option.disabled) {
                    if (field.multi) { if (!values.remove(option.value)) values.add(option.value) }
                    else { values.clear(); values.add(option.value); state.otherPending.remove(field.name) }
                    if (option.value in values) state.focus[field.name] = option.value
                }
                store(draft, field, values)
            }
            "text" -> if (field.text && reply != null) draft.put(field.name, reply)
            "other" -> reply?.trim()?.takeIf { it.isNotEmpty() && !field.text && field.name in state.otherPending }?.let { text ->
                val values = selected(draft, field.name)
                custom(field, values)?.let(values::remove)
                if (!field.multi) values.clear()
                values.add(text)
                state.otherPending.remove(field.name)
                state.focus[field.name] = text
                store(draft, field, values)
            }
            "note" -> {
                val focus = field.options.getOrNull(row)?.value
                    ?: if (row == field.options.size) custom(field, selected(draft, field.name)) else null
                if (reply != null && focus != null && focus in selected(draft, field.name)) {
                    val prior = app.noteDrafts[id] ?: JSONArray()
                    val next = JSONArray()
                    for (i in 0 until prior.length()) {
                        val note = prior.getJSONObject(i)
                        if (note.optString("name") != field.name || note.optString("value") != focus) next.put(note)
                    }
                    if (reply.isNotBlank()) next.put(JSONObject().put("name", field.name).put("value", focus).put("text", reply))
                    app.noteDrafts[id] = next
                }
            }
            "submit" -> {
                val error = fields.withIndex().firstNotNullOfOrNull { (index, item) ->
                    val values = if (item.text) null else selected(draft, item.name)
                    val message = when {
                        item.text -> if (item.required && draft.optString(item.name).isBlank()) "${item.caption}: ${app.uiString(R.string.enter_an_answer)}" else null
                        item.name in state.otherPending -> app.uiString(R.string.enter_other_answer, item.caption)
                        item.required && values!!.isEmpty() -> app.uiString(R.string.select_answer, item.caption)
                        else -> null
                    }
                    message?.let { index to it }
                }
                if (error != null) {
                    state.message = error.second
                } else {
                    val notes = JSONArray()
                    if (schema.optBoolean("optionNotes")) app.noteDrafts[id]?.let { prior ->
                        for (i in 0 until prior.length()) {
                            val note = prior.getJSONObject(i)
                            val owner = fields.firstOrNull { it.name == note.optString("name") } ?: continue
                            if (note.optString("value") in selected(draft, owner.name)) notes.put(note)
                        }
                    }
                    app.externalDrafts.add(id)
                    app.answerFromNotification(id, JSONObject(draft.toString()), notes)
                    return
                }
            }
            else -> return
        }
        app.notificationDraftChanged(id)
    }

}

class NotificationFormReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        NotificationForm.handle(context.applicationContext as Gateway, intent)
    }
}
