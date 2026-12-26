package com.saatvik.reply

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class Provider(val id: String, val label: String, val url: String, val model: String)

// Tried in this order. A provider with no key is skipped.
val PROVIDERS = listOf(
    Provider("gemini", "1. Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-3.5-flash-lite"),
    Provider("openai", "2. OpenAI", "https://api.openai.com/v1/chat/completions", "gpt-6-luna"),
    Provider("groq", "3. Groq", "https://api.groq.com/openai/v1/chat/completions", "openai/gpt-oss-20b"),
    Provider("cerebras", "4. Cerebras", "https://api.cerebras.ai/v1/chat/completions", "gpt-oss-120b")
)

class ReplyService : NotificationListenerService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val seen = LinkedHashSet<String>()
    private val history = HashMap<String, MutableList<Pair<String, String>>>()
    private val prefs: SharedPreferences get() = getSharedPreferences("app", MODE_PRIVATE)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.whatsapp" && sbn.packageName != "com.whatsapp.w4b") return
        if (!prefs.getBoolean("on", false)) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val x = n.extras
        if (x.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)) return

        // our own reply shows up as a message with no sender: ignore it
        @Suppress("DEPRECATION")
        val last = x.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull() as? Bundle
        if (last != null && last.get("sender") == null && last.get("sender_person") == null) return

        val chat = x.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = (last?.getCharSequence("text") ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: return
        val action = n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true } ?: return
        val only = prefs.getString("only", "")!!.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (only.isNotEmpty() && chat.lowercase() !in only) return

        if (!seen.add("$chat|$text|${last?.getLong("time") ?: n.`when`}")) return
        if (seen.size > 200) seen.remove(seen.first())

        worker.execute {
            val past = history.getOrPut(chat) { mutableListOf() }
            past.add("user" to text)
            val reply = ask(chat, past)
            if (reply == null || !prefs.getBoolean("on", false)) {
                past.removeAt(past.lastIndex)
                return@execute
            }
            try {
                val inputs = action.remoteInputs!!
                val data = Bundle()
                inputs.forEach { data.putCharSequence(it.resultKey, reply) }
                val intent = Intent()
                RemoteInput.addResultsToIntent(inputs, intent, data)
                action.actionIntent.send(this, 0, intent)
                past.add("assistant" to reply)
                while (past.size > 10) past.removeAt(0)
                addLog("$chat: $text\n   replied: $reply")
            } catch (e: Exception) {
                addLog("Could not send to $chat: ${e.message}")
            }
        }
    }

    private fun rules(chat: String): String {
        val name = prefs.getString("name", "saatvik")!!
        var r = "You are $name's assistant on WhatsApp. Call $name \"boss\". Reply in 1-2 short casual lines " +
            "in the sender's language. Take the message and say you'll tell boss. Don't guess where boss is. " +
            "Never promise a time, meeting, money or OTP. If asked, say you're an AI assistant. " +
            "For Telangana Telugu in English letters use words like sare, ippudu, cheptha, anna; " +
            "use ra or bey only if they do first. No abuse."
        val parent = when {
            chat.equals(prefs.getString("mom", "Mom"), true) -> "amma"
            chat.equals(prefs.getString("dad", "Dad"), true) -> "nanna"
            else -> null
        }
        if (parent != null) r += " This is boss's parent: be respectful, call them $parent, " +
            "say $name instead of boss, never use ra or bey. In an emergency tell them to call $name directly."
        return r
    }

    private fun ask(chat: String, past: List<Pair<String, String>>): String? {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", rules(chat)))
        past.forEach { messages.put(JSONObject().put("role", it.first).put("content", it.second)) }
        for (p in PROVIDERS) {
            val key = prefs.getString("${p.id}_key", "")!!
            if (key.isEmpty()) continue
            var c: HttpURLConnection? = null
            try {
                c = URL(p.url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 10000
                c.readTimeout = 20000
                c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer $key")
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("User-Agent", "AutoReply/1.0")
                val body = JSONObject().put("model", prefs.getString("${p.id}_model", p.model)).put("messages", messages)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode != 200) {
                    addLog("${p.label} failed: HTTP ${c.responseCode}")
                    continue
                }
                val json = JSONObject(c.inputStream.bufferedReader().readText())
                val message = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val out = if (message.isNull("content")) "" else message.getString("content").trim()
                if (out.isNotEmpty()) return out
                addLog("${p.label} gave an empty reply")
            } catch (e: Exception) {
                addLog("${p.label} error: ${e.message}")
            } finally {
                c?.disconnect()
            }
        }
        addLog("No AI could reply. Check your keys and internet.")
        return null
    }

    @Synchronized
    private fun addLog(line: String) {
        val old = prefs.getString("log", "")!!
        prefs.edit().putString("log", "$line\n\n$old".take(4000)).apply()
    }
}
