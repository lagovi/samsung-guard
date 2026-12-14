package com.cybermiller.guard

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Forwards incoming Viber messages to the Telegram owner chat.
 *
 * Three LiteAPI channels feed one serial worker, preserving event order:
 * broadcasts, the /events ring buffer, and reconciliation of changed chats via
 * /messages. The latter covers lost events and business chats independently
 * of the Viber process lifetime.
 *
 * Deduplication uses (msg_date, msg_id), not msg_id alone. Viber's messages
 * table has a global AUTOINCREMENT id, but after its database is recreated the
 * sequence starts again at 1; message timestamps survive such a rebuild.
 * The old id-only installs are migrated by forwarding only the unread tail.
 */
object ViberMonitor {
    private const val TAG = "GuardViber"
    private const val POLL_INTERVAL_MS = 10_000L
    private const val CHAT_SCAN_LIMIT = 100
    private const val PREF_PAIR_READY = "viber_time_watermark_ready"
    private const val PREF_LAST_TS = "viber_fwd_last_ts"
    private const val PREF_LAST_ID = "viber_fwd_last_id"
    private val sdf = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "viber-monitor").apply { isDaemon = true }
    }

    @Volatile private var running = false
    private var initialized = false
    private var pairReady = false
    private var lastTs = 0L
    private var lastId = 0L
    private var maxId = -1L             // highest seen id, used by edit events
    private var editWatermark = 0L
    private val chatTailTs = HashMap<Long, Long>()

    private data class Candidate(
        val event: ViberApi.Event,
        val chat: ViberApi.Chat,
        val msg: ViberApi.Msg,
    )

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("guard", Context.MODE_PRIVATE)

    fun start(ctx: Context) {
        if (running) return
        running = true
        executor.execute { pollLoop(ctx.applicationContext) }
    }

    fun stop() { running = false }

    private fun pollLoop(ctx: Context) {
        if (!running) return
        try {
            if (ensureInitialized(ctx)) {
                pollEvents(ctx)
                pollChats(ctx)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "poll failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (running) {
            executor.schedule({ pollLoop(ctx) }, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** All state below is touched only by the serial worker. */
    private fun ensureInitialized(ctx: Context): Boolean {
        if (initialized) return true
        val p = prefs(ctx)
        maxId = p.getLong("viber_fwd_max_id", -1L)
        lastId = p.getLong(PREF_LAST_ID, maxId.coerceAtLeast(0L))
        lastTs = p.getLong(PREF_LAST_TS, 0L)
        pairReady = p.getBoolean(PREF_PAIR_READY, false)
        editWatermark = p.getLong("viber_edit_max_ts", 0L)
        val ok = when {
            pairReady -> true
            maxId < 0 -> prime(ctx)
            else -> migrateUnread(ctx)
        }
        if (!ok) {
            Log.w(TAG, "watermark initialization postponed (provider or Telegram unavailable)")
            return false
        }
        initialized = true
        Log.i(TAG, "viber monitor ready, lastTs=$lastTs lastId=$lastId " +
            "maxId=$maxId editTs=$editWatermark")
        return true
    }

    /** First launch ever: current history is a baseline, not new traffic. */
    private fun prime(ctx: Context): Boolean {
        val chats = ViberApi.chatsOrNull(ctx) ?: return false
        var newest: ViberApi.Msg? = null
        for (chat in chats) {
            val messages = ViberApi.messagesOrNull(ctx, chat.chatId, CHAT_SCAN_LIMIT) ?: return false
            for (m in messages) {
                if (m.id > maxId) maxId = m.id
                if (m.dir == "in" && (newest == null || newer(m.ts, m.id, newest!!.ts, newest!!.id))) {
                    newest = m
                }
            }
            chatTailTs[chat.chatId] = chat.lastTs
        }
        saveCheckpoint(ctx, newest?.id ?: 0L, newest?.ts ?: 0L)
        Log.i(TAG, "primed timestamp watermark for ${chats.size} chats")
        return true
    }

    /**
     * Old builds stored only the global ROWID maximum. A recreated Viber DB
     * starts again at 1, so recover exactly the currently unread incoming tail
     * (two chat snapshots close the arrival race), then switch to timestamps.
     */
    private fun migrateUnread(ctx: Context): Boolean {
        val chats = ViberApi.chatsOrNull(ctx) ?: return false
        val snapshots = ArrayList<Pair<ViberApi.Chat, List<ViberApi.Msg>>>()
        for (chat in chats) {
            val messages = ViberApi.messagesOrNull(ctx, chat.chatId, CHAT_SCAN_LIMIT) ?: return false
            snapshots.add(chat to messages)
        }
        // If a message arrived while /messages was being read, the second unread
        // count includes it and take(count) cannot leave it below the baseline.
        val finalChats = ViberApi.chatsOrNull(ctx)?.associateBy { it.chatId } ?: return false
        val candidates = ArrayList<Candidate>()
        var newest: ViberApi.Msg? = null

        for ((chat, messages) in snapshots) {
            val incoming = messages.filter { it.dir == "in" }
            for (m in messages) if (m.id > maxId) maxId = m.id
            for (m in incoming) {
                if (newest == null || newer(m.ts, m.id, newest!!.ts, newest!!.id)) newest = m
            }
            if (!isServiceChat(chat, null)) {
                val count = maxOf(chat.unread, finalChats[chat.chatId]?.unread ?: 0)
                for (m in incoming.take(count)) {
                    candidates.add(Candidate(eventFrom(chat, m), chat, m))
                }
            }
        }
        candidates.sortWith(compareBy({ it.event.ts }, { it.event.msgId }))
        for (c in candidates) {
            if (!processMessage(ctx, c.event, c.chat, c.msg, recovering = true)) return false
        }
        // Read messages in the snapshot are history; unread candidates above
        // were delivered. A failed send returns before this baseline is moved.
        saveCheckpoint(ctx, newest?.id ?: 0L, newest?.ts ?: 0L)
        for (chat in chats) chatTailTs[chat.chatId] = chat.lastTs
        Log.i(TAG, "migrated id-only watermark; recovered ${candidates.size} unread messages")
        return true
    }

    private fun pollEvents(ctx: Context) {
        // Stop at the first failed send; the next tick retries in original order.
        for (e in ViberApi.events(ctx)) {
            val ok = if (e.isEdit) handleEdit(ctx, e) else processMessage(ctx, e)
            if (!ok) return
        }
    }

    /** Collect changed tails first, then deliver globally oldest → newest. */
    private fun pollChats(ctx: Context) {
        val chats = ViberApi.chatsOrNull(ctx) ?: return
        val scanned = ArrayList<ViberApi.Chat>()
        val candidates = ArrayList<Candidate>()
        for (chat in chats) {
            if (chatTailTs[chat.chatId] == chat.lastTs) continue
            val messages = ViberApi.messagesOrNull(ctx, chat.chatId, CHAT_SCAN_LIMIT) ?: return
            scanned.add(chat)
            for (m in messages) {
                if (m.dir == "in" && isNew(m.id, m.ts)) {
                    candidates.add(Candidate(eventFrom(chat, m), chat, m))
                }
            }
        }
        candidates.sortWith(compareBy({ it.event.ts }, { it.event.msgId }))
        for (c in candidates) {
            if (!processMessage(ctx, c.event, c.chat, c.msg)) return
        }
        // Do not mark a failed chat as reconciled: the next tick must retry it.
        for (chat in scanned) chatTailTs[chat.chatId] = chat.lastTs
    }

    /** Entry point for INCOMING. The receiver only enqueues; no thread per event. */
    fun handleEventJson(ctx: Context, json: String) {
        val appCtx = ctx.applicationContext
        executor.execute {
            val retry = try {
                !processEventJson(appCtx, json)
            } catch (t: Throwable) {
                Log.w(TAG, "handleEventJson failed: ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            // With no service loop alive, keep retrying on this same worker.
            if (retry && !running) {
                executor.schedule({ handleEventJson(appCtx, json) },
                    POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun processEventJson(ctx: Context, json: String): Boolean {
        if (!ensureInitialized(ctx)) return false
        val o = try { org.json.JSONObject(json) } catch (_: Exception) { return true }
        if (o.optString("type") == "typing") return true
        val e = ViberApi.Event(
            chatId = o.optLong("chat_id"),
            msgId = o.optLong("msg_id"),
            ts = o.optLong("ts"),
            body = o.optString("body"),
            sender = o.optString("sender").takeIf { it.isNotEmpty() },
            number = o.optString("number").takeIf { it.isNotEmpty() },
            quoteId = o.optLong("quote_id"),
            quoteText = o.optString("quote_text").takeIf { it.isNotEmpty() },
            isEdit = o.optString("type") == "edit",
            dir = o.optString("dir").takeIf { it.isNotEmpty() },
        )
        return if (e.isEdit) handleEdit(ctx, e) else processMessage(ctx, e)
    }

    /** True = delivered/deduplicated/skipped; false = retry on a later pass. */
    private fun processMessage(
        ctx: Context,
        e: ViberApi.Event,
        chatHint: ViberApi.Chat? = null,
        msgHint: ViberApi.Msg? = null,
        recovering: Boolean = false,
    ): Boolean {
        if (e.msgId <= 0) return true
        // Before the first recovered message there is no timestamp checkpoint;
        // its old low ROWID must not be compared with the legacy maximum.
        if (!(recovering && !pairReady) && !isNew(e.msgId, e.ts)) return true
        val chat = chatHint ?: ViberApi.chatsOrNull(ctx)?.firstOrNull { it.chatId == e.chatId }
        if (isServiceChat(chat, e.number)) {
            saveCheckpoint(ctx, e.msgId, e.ts)
            Log.i(TAG, "skipped Viber service msg #${e.msgId} chat=${e.chatId}")
            return true
        }
        if (!forward(ctx, e, chat, msgHint)) return false
        saveCheckpoint(ctx, e.msgId, e.ts)
        try {
            ViberAnalysis.enqueue(ctx, e)
        } catch (t: Throwable) {
            Log.w(TAG, "analysis enqueue failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return true
    }

    private fun isNew(id: Long, ts: Long): Boolean {
        if (!pairReady) return id > maxId
        if (ts <= 0L) return id > lastId
        if (lastTs <= 0L) return true
        return newer(ts, id, lastTs, lastId)
    }

    private fun newer(ts1: Long, id1: Long, ts2: Long, id2: Long): Boolean =
        ts1 > ts2 || (ts1 == ts2 && id1 > id2)

    /** The chat title is authoritative: business rows may name "Viber" as sender. */
    private fun isServiceChat(chat: ViberApi.Chat?, number: String?): Boolean =
        if (chat != null) chat.title.equals("Viber", ignoreCase = true) else number == "Viber"

    private fun eventFrom(chat: ViberApi.Chat, m: ViberApi.Msg): ViberApi.Event {
        val external = chat.number?.startsWith("External:") == true
        return ViberApi.Event(
            chatId = chat.chatId,
            msgId = m.id,
            ts = m.ts,
            body = m.body,
            sender = if (external) chat.title else m.sender ?: chat.title,
            number = chat.number ?: m.senderNumber,
            quoteId = m.quoteId,
            quoteText = m.quoteText,
        )
    }

    /** Edit announcements have their own ts dedup and are retried on failure. */
    private fun handleEdit(ctx: Context, e: ViberApi.Event): Boolean {
        if (e.ts <= editWatermark) return true
        val chat = ViberApi.chats(ctx).firstOrNull { it.chatId == e.chatId }
        if (isServiceChat(chat, null)) {
            saveEditTs(ctx, e.ts)
            return true
        }
        if (e.msgId > maxId) {
            // Not forwarded yet — the forward will pick up the edited body.
            saveEditTs(ctx, e.ts)
            return true
        }
        val m = ViberApi.messages(ctx, e.chatId, 200).firstOrNull { it.id == e.msgId }
        val isMedia = m?.body?.startsWith("content://") == true
        val newText = when {
            isMedia -> "_(медиа)_"
            !m?.body.isNullOrBlank() -> ViberApi.readableBody(m!!.body)
            else -> e.body.takeIf { !it.startsWith("content://") }
                ?.let { ViberApi.readableBody(it) } ?: "_(медиа)_"
        }
        val heading = if (e.dir == "out") {
            val label = chat?.let { it.title + (it.number?.let { n -> " ($n)" } ?: "") }
                ?: "чат ${e.chatId}"
            "**✏️ Отредактировано ваше исходящее** `" + sdf.format(Date(e.ts)) + "`\n" +
                "Кому: $label (сообщение #" + e.msgId + ")\n\n"
        } else {
            val sender = if (chat?.number?.startsWith("External:") == true) chat.title else m?.sender
            val who = buildString {
                if (!sender.isNullOrBlank()) append(sender)
                val senderNumber = chat?.number ?: m?.senderNumber
                if (!senderNumber.isNullOrBlank()) {
                    if (isNotEmpty()) append(" ")
                    append(senderNumber)
                }
            }.ifBlank { "чат ${e.chatId}, сообщение #${e.msgId}" }
            "**✏️ В Viber отредактировано** `" + sdf.format(Date(e.ts)) + "`\n" +
                who + " (сообщение #" + e.msgId + ")\n\n"
        }
        val ok = TelegramClient.sendViberAlert(ctx, e.chatId, heading + newText.take(1500))
        if (ok) {
            saveEditTs(ctx, e.ts)
            Log.i(TAG, "edit of msg #${e.msgId} chat=${e.chatId} dir=${e.dir ?: "in"} announced")
        }
        return ok
    }

    private fun saveEditTs(ctx: Context, ts: Long) {
        editWatermark = maxOf(editWatermark, ts)
        prefs(ctx).edit().putLong("viber_edit_max_ts", editWatermark).apply()
    }

    /** Builds the rich message and hands it to Telegram. True = accepted. */
    private fun forward(
        ctx: Context,
        e: ViberApi.Event,
        chatHint: ViberApi.Chat? = null,
        msgHint: ViberApi.Msg? = null,
    ): Boolean {
        val chat = chatHint ?: ViberApi.chats(ctx).firstOrNull { it.chatId == e.chatId }
        val external = chat?.number?.startsWith("External:") == true ||
            e.number?.startsWith("External:") == true
        val sender = when {
            external && !chat?.title.isNullOrBlank() -> chat!!.title
            !e.sender.isNullOrBlank() && e.sender != "Viber" -> e.sender
            !chat?.title.isNullOrBlank() -> chat!!.title
            else -> e.sender
        }
        val number = chat?.number ?: e.number
        val who = buildString {
            if (!sender.isNullOrBlank()) append(sender)
            if (!number.isNullOrBlank()) {
                if (isNotEmpty()) append(" ")
                append(number)
            }
        }.ifBlank { "Viber" }

        val isMedia = e.body.startsWith("content://")
        val body = if (isMedia) "" else ViberApi.readableBody(e.body)
        val quote = e.quoteText?.let { ViberApi.readableBody(it) } ?: if (e.quoteId > 0)
            ViberApi.messages(ctx, e.chatId, 50).firstOrNull { it.id == e.quoteId }
                ?.let { m -> if (m.body.startsWith("content://")) "[медиа]"
                    else ViberApi.readableBody(m.body) }
            else null

        val attach = ArrayList<Pair<String, java.io.File>>()
        if (isMedia) {
            // A provider failure must not become a permanent "media unavailable".
            val msg = if (msgHint != null) msgHint else {
                val messages = ViberApi.messagesOrNull(ctx, e.chatId, 50) ?: return false
                messages.firstOrNull { it.id == e.msgId }
            }
            val file = msg?.let { ViberReader.exportMedia(ctx, it) }
            if (file != null) attach.add("m1" to file)
        }

        val md = buildString {
            append("**↙️ Viber** `").append(sdf.format(Date(e.ts))).append("`\n")
            append(who).append('\n')
            if (quote != null) {
                append("\n↪ _в ответ на:_ «").append(quote.take(200)).append("»\n")
            }
            if (body.isNotBlank()) append("\n").append(body.take(1500))
            if (isMedia) {
                append("\n\n![](tg://photo?id=m1)")
                if (attach.isEmpty()) append("\n\n_(медиа недоступно)_")
            }
        }
        return TelegramClient.sendViberAlert(ctx, e.chatId, md, attach).also { ok ->
            Log.i(TAG, "forwarded viber msg #${e.msgId} chat=${e.chatId} " +
                "media=${attach.isNotEmpty()} ok=$ok")
        }
    }

    private fun saveCheckpoint(ctx: Context, id: Long, ts: Long) {
        if (!pairReady || newer(ts, id, lastTs, lastId)) {
            lastId = id
            lastTs = ts
        }
        if (id > maxId) maxId = id
        pairReady = true
        prefs(ctx).edit()
            .putBoolean(PREF_PAIR_READY, true)
            .putLong(PREF_LAST_ID, lastId)
            .putLong(PREF_LAST_TS, lastTs)
            .putLong("viber_fwd_max_id", maxId)
            .apply()
    }
}
