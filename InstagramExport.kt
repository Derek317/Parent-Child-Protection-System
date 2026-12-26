package app.family.igguard

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Manual upload: reads the file Instagram's "Download your information" produces in JSON format (a .zip, or one message_N.json)
 * and turns its one-to-one conversations into messages for the same child-side store that capture uses.
 *
 * The file is hostile input. It is read as a stream, never written to disk, never rendered or executed, and bounded by [ExportLimits].
 * Message text and names are never logged. Any failure stores nothing from the file.
 *
 * Only JSON is read. It lists the people in each chat; the HTML format names only who wrote, so it cannot tell which person is the
 * child, nor a quiet group from a private chat.
 */
internal enum class ImportResult { OK, NOTHING_FOUND, NOT_ALLOWED, TOO_LARGE, TOO_MANY_ENTRIES, UNSAFE_ENTRY, MALFORMED, HTML_FORMAT, TEEN_UNKNOWN, TOO_OLD, TIMED_OUT, CANCELLED, IO_ERROR }

/** What an import did. [messages] counts rows newly stored (a repeat import stores none); [groups] counts conversations skipped as groups,
 *  [unclear] those skipped because the file does not tell the two people apart; [whole]: a .zip, not one message file. */
internal data class ImportSummary(val result: ImportResult, val conversations: Int = 0, val groups: Int = 0, val messages: Int = 0, val unclear: Int = 0, val whole: Boolean = true)

/** Every cap is checked while reading, so a lying zip header cannot get past it. */
internal data class ExportLimits(
    /** Entries of any kind a zip may hold. */
    val maxEntries: Int = 20_000,
    /** Uncompressed bytes of one message file. */
    val maxEntryBytes: Long = 10L shl 20,
    /** Uncompressed bytes of all message files together, counting only what is kept: a file whose messages are all older than the window counts its names alone. */
    val maxMessageBytes: Long = 64L shl 20,
    /** Uncompressed bytes of everything the zip holds, media included (which is skipped, not kept): the bound on a zip bomb. */
    val maxInflatedBytes: Long = 1L shl 30,
    /** Characters kept of one message. */
    val maxTextChars: Int = 4_000
)

internal class ExportMessage(val outgoing: Boolean, val text: String, val ts: Long)
/** A one-to-one conversation. [messages] are oldest first. [old]: messages older than the window were dropped while reading; [cut]: some had no time or writer. */
internal class ExportConversation(val label: String, val key: String, val messages: List<ExportMessage>, val old: Boolean = false, val cut: Boolean = false)
/** A conversation of two people whose names are the same, so its messages have no known writer. [newest]: time of its latest message, null when none is recent. */
internal class UnclearConversation(val label: String, val key: String, val newest: Long?)
/** [groupKeys] name each skipped group conversation (stable across imports, so a repeat does not count it twice). */
internal class ParsedExport(val result: ImportResult, val conversations: List<ExportConversation> = emptyList(), val groupKeys: List<String> = emptyList(), val unclear: List<UnclearConversation> = emptyList()) {
    val groups: Int get() = groupKeys.size
    /** The file was a .zip, as Instagram sends it, and not one message file taken out of it. */
    var whole = false
}

internal object InstagramExport {
    private class RawMessage(val sender: String, val ts: Long, val text: String)
    /** One message file. [messages] are in file order (newest first); [senders] name everyone who wrote, kept or not. */
    private class RawFile(val number: Int, val participants: List<String>, val senders: Collection<String>, val messages: List<RawMessage>, val old: Boolean, val cut: Boolean, val hidden: Boolean)
    private class Failure(val result: ImportResult) : Exception()

    private val FILE_NAME = Regex("(^|/)message_(\\d{1,6})\\.(html|json)$", RegexOption.IGNORE_CASE)
    private val DRIVE = Regex("(^|[/\\\\])[A-Za-z]:")

    /**
     * Parses [input]. The content decides what it is, not a file name. [childName] is the account name stored for the child, or null.
     * Messages dated before [since] are dropped while reading (their senders still count), and so is what was written in the child's [private] time. No Android UI and no storage: the result is plain objects.
     */
    fun parse(input: InputStream, childName: String?, limits: ExportLimits = ExportLimits(), since: Long? = null, private: List<LongRange> = emptyList()): ParsedExport = try {
        val files = LinkedHashMap<String, MutableList<RawFile>>()
        val head = PushbackInputStream(input, 64)
        val start = ByteArray(64)
        val got = readFully(head, start)
        if (got > 0) head.unread(start, 0, got)
        val zip = got >= 2 && start[0] == 'P'.code.toByte() && start[1] == 'K'.code.toByte()
        if (zip) readZip(head, limits, since, private, files)
        else {
            // Told from its first characters, so a large HTML file is refused for what it is, and at once.
            if (isHtml(String(start, 0, got, Charsets.UTF_8))) throw Failure(ImportResult.HTML_FORMAT)
            val bytes = readBounded(head, limits.maxEntryBytes)
            files.getOrPut("") { mutableListOf() }.add(parseFile(bytes, 0, limits, since, private))
        }
        if (files.isEmpty()) ParsedExport(ImportResult.NOTHING_FOUND) else assemble(files, childName, limits).also { it.whole = zip }
    } catch (f: Failure) {
        ParsedExport(f.result)
    } catch (_: ZipException) {
        ParsedExport(ImportResult.MALFORMED)
    } catch (_: IOException) {
        ParsedExport(ImportResult.IO_ERROR)
    } catch (_: OutOfMemoryError) {
        ParsedExport(ImportResult.TOO_LARGE)
    } catch (_: StackOverflowError) {
        ParsedExport(ImportResult.MALFORMED)   // org.json recurses: a deeply nested file is hostile input, not a crash
    }

    private fun readFully(input: InputStream, into: ByteArray): Int {
        var n = 0
        while (n < into.size) { val r = input.read(into, n, into.size - n); if (r < 0) break; n += r }
        return n
    }

    private fun readBounded(input: InputStream, max: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 14)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > max) throw Failure(ImportResult.TOO_LARGE)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun unsafeName(name: String) = name.contains("..") || name.startsWith("/") || name.startsWith("\\") || name.contains('\u0000') || DRIVE.containsMatchIn(name)

    private fun readZip(input: InputStream, limits: ExportLimits, since: Long?, private: List<LongRange>, files: MutableMap<String, MutableList<RawFile>>) {
        var entries = 0
        var messageBytes = 0L
        var inflated = 0L
        val zip = ZipInputStream(input)
        val buffer = ByteArray(1 shl 14)
        while (true) {
            val entry = try { zip.nextEntry } catch (_: IllegalArgumentException) { throw Failure(ImportResult.MALFORMED) } ?: break
            if (++entries > limits.maxEntries) throw Failure(ImportResult.TOO_MANY_ENTRIES)
            val name = entry.name
            if (unsafeName(name)) throw Failure(ImportResult.UNSAFE_ENTRY)
            val wanted = !entry.isDirectory && FILE_NAME.containsMatchIn(name)
            if (wanted && name.endsWith(".html", ignoreCase = true)) throw Failure(ImportResult.HTML_FORMAT)
            val out = if (wanted) ByteArrayOutputStream() else null
            var size = 0L
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                size += n; inflated += n
                if (inflated > limits.maxInflatedBytes) throw Failure(ImportResult.TOO_LARGE)
                if (out != null) {
                    if (size > limits.maxEntryBytes) throw Failure(ImportResult.TOO_LARGE)
                    out.write(buffer, 0, n)
                }
            }
            if (out != null) {
                val match = FILE_NAME.find(name)!!
                val file = parseFile(out.toByteArray(), match.groupValues[2].toInt(), limits, since, private)
                // What is kept counts: the whole file if it keeps a message, else only the names it keeps.
                messageBytes += if (file.messages.isNotEmpty()) size else (file.senders + file.participants).sumOf { it.length.toLong() }
                if (messageBytes > limits.maxMessageBytes) throw Failure(ImportResult.TOO_LARGE)
                files.getOrPut(name.substringBeforeLast('/', "")) { mutableListOf() }.add(file)
            }
        }
    }

    private fun isHtml(text: String) = text.removePrefix("\uFEFF").trimStart().startsWith("<")
    private fun parseFile(bytes: ByteArray, number: Int, limits: ExportLimits, since: Long?, private: List<LongRange>): RawFile {
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { throw Failure(ImportResult.MALFORMED) }
        val body = text.removePrefix("\uFEFF").trimStart()
        return when {
            body.startsWith("{") -> parseJson(body, number, limits, since, private)
            isHtml(body) -> throw Failure(ImportResult.HTML_FORMAT)
            else -> throw Failure(ImportResult.MALFORMED)
        }
    }

    /** Instagram writes UTF-8 bytes as Latin-1 code points in JSON. Re-reads each char as a byte; keeps [s] when that is not valid UTF-8. */
    fun fixMojibake(s: String): String {
        if (s.all { it.code < 0x80 }) return s
        if (s.any { it.code > 0xFF }) return s
        val bytes = ByteArray(s.length) { s[it].code.toByte() }
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { s }
    }

    private fun clean(s: String, limits: ExportLimits) = cutText(s.replace("\u0000", "").trim(), limits.maxTextChars)

    private fun parseJson(body: String, number: Int, limits: ExportLimits, since: Long?, private: List<LongRange>): RawFile {
        val root = try { JSONObject(body) } catch (_: Exception) { throw Failure(ImportResult.MALFORMED) }
        val participants = ArrayList<String>()
        val messages = ArrayList<RawMessage>()
        val senders = LinkedHashSet<String>()
        var old = false; var cut = false; var hidden = false
        try {
            root.optJSONArray("participants")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.optString("name")?.let { participants.add(fixMojibake(it).trim()) } }
            val nameless = participants.any { it.isEmpty() }   // an account without a name is still a person
            val array = root.getJSONArray("messages")
            for (i in 0 until array.length()) {
                val m = array.optJSONObject(i) ?: continue
                val sender = fixMojibake(m.optString("sender_name")).trim()
                val ts = if (m.has("timestamp_ms") && !m.isNull("timestamp_ms")) m.optLong("timestamp_ms", -1L).takeIf { it > 0 } else null
                val inPrivate = ts != null && private.any { ts in it }   // says nothing about itself, not even that something was cut
                if (inPrivate) hidden = true
                if (ts == null || sender.isEmpty() && !nameless) { if (!inPrivate) cut = true; continue }
                val words = clean(fixMojibake(m.optString("content")), limits)
                val text = when {
                    m.has("share") -> shared(words, fixMojibake(m.optJSONObject("share")?.optString("share_text").orEmpty()))
                    listed(m, "photos") -> withWords("[photo]", words)
                    listed(m, "videos") -> withWords("[video]", words)
                    listed(m, "audio_files") -> withWords("[voice note]", words)
                    else -> words
                }
                if (text.isEmpty()) continue
                senders.add(sender)
                if (since != null && ts < since) old = true else if (!inPrivate) messages.add(RawMessage(sender, ts, text))
            }
        } catch (_: Exception) { throw Failure(ImportResult.MALFORMED) }
        return RawFile(number, participants, senders, messages, old, cut, hidden)
    }
    private fun listed(m: JSONObject, name: String) = (m.optJSONArray(name)?.length() ?: 0) > 0

    /** The text Instagram writes itself when something was sent without words. */
    private val AUTOMATIC = Regex("^.{0,100}(sent an attachment|傳送了附件|發送了附件|发送了附件)[.。]?$", RegexOption.IGNORE_CASE)
    private fun withWords(placeholder: String, words: String) = if (words.isEmpty() || AUTOMATIC.matches(words)) placeholder else "$placeholder $words"

    private val PRINTABLE_RUN = Regex("[!-~]+")
    private val HOST_AND_PATH = Regex("\\.[A-Za-z]{2,10}/")
    /** A shared post or link carries someone else's caption and an address: those are left out, what the sender wrote beside them is kept. */
    private fun shared(words: String, caption: String): String {
        val own = (if (caption.isBlank()) words else words.replace(caption.trim(), " ")).trim()
        val text = PRINTABLE_RUN.replace(own) { m -> if ("://" in m.value || m.value.startsWith("www.", ignoreCase = true) || HOST_AND_PATH.containsMatchIn(m.value)) "[link]" else m.value }
        return if ("[link]" in text) text else withWords("[link]", text)
    }

    // ---------------- assembling ----------------
    private fun key(name: String) = name.trim().removePrefix("@").lowercase(Locale.ROOT)

    private val THREAD_NUMBER = Regex("^(.*)_(\\d+)$")
    /** The folder's last segment without its "_" and thread number. */
    private fun folderName(folder: String) = folder.substringAfterLast('/').let { THREAD_NUMBER.matchEntire(it)?.groupValues?.get(1) ?: it }
    private fun letters(s: String) = s.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

    private class Conversation(val folder: String, val people: LinkedHashMap<String, String>, val listed: List<String>, val ordered: List<RawMessage>, val old: Boolean, val cut: Boolean, val onlyPrivate: Boolean)

    private fun assemble(files: Map<String, List<RawFile>>, childName: String?, limits: ExportLimits): ParsedExport {
        val conversations = files.map { (folder, group) ->
            val sorted = group.sortedBy { it.number }
            val people = LinkedHashMap<String, String>()
            val listed = sorted.firstOrNull { it.participants.isNotEmpty() }?.participants.orEmpty()
            for (name in listed + sorted.flatMap { it.senders }) people.putIfAbsent(key(name), name.trim())
            // Files are numbered newest first and each lists its messages newest first, so reversing the whole gives oldest first.
            val ordered = sorted.flatMap { it.messages }.asReversed().sortedBy { it.ts }   // sortedBy is stable
            Conversation(folder, people, listed.map(::key), ordered, sorted.any { it.old }, sorted.any { it.cut }, ordered.isEmpty() && sorted.any { it.hidden } && sorted.none { it.old })
        }
        // The teen is the one person in more threads than anyone else (and in two at least): threads of two or more people first,
        // then all threads (a lone thread may be the teen's own). A tie is no guess.
        fun mostShared(list: List<Conversation>): String? {
            val counts = list.flatMap { it.people.keys }.groupingBy { it }.eachCount()
            val top = counts.values.maxOrNull() ?: return null
            return if (top < 2) null else counts.filterValues { it == top }.keys.singleOrNull()
        }
        // Instagram names a conversation's folder after the other person (or the group), then "_" and the thread number. In a two-person
        // thread the one whose name matches the folder is the other person, so the remaining one is the teen. Letters and digits only:
        // a name the folder cannot show (Chinese, say) matches nothing. Threads that disagree are no answer.
        val byFolder = conversations.mapNotNull { c ->
            val name = letters(folderName(c.folder))
            val other = if (name.isEmpty() || c.people.size != 2) null else c.people.keys.singleOrNull { letters(it) == name }
            other?.let { o -> c.people.keys.first { it != o } }
        }.distinct().singleOrNull()
        // Else a stored name found in the file is the teen. It may be a handle that is not the export's display name: then the file decides.
        val child = childName?.let(::key)?.takeIf { n -> n.isNotEmpty() && conversations.any { n in it.people } }
        val global = byFolder ?: child ?: mostShared(conversations.filter { it.people.size >= 2 }) ?: mostShared(conversations)
        val groupKeys = ArrayList<String>()
        val unclear = ArrayList<UnclearConversation>()
        val result = ArrayList<ExportConversation>()
        // A chat is a group only when the file shows a third person. Two people with one name, or a single name that may be the
        // teen's own, is no group: such a chat is named to the parent as "needs review", because nobody can say who wrote what.
        for (c in conversations) {
            // A zip folder ends in the conversation's own thread number: it keys the conversation, so a new display name, another
            // language or two accounts with one name change nothing. A folder without one is keyed by its name; a lone file has no
            // folder and is keyed by the other person's name, as capture keys threads.
            val segment = c.folder.substringAfterLast('/')
            fun thread(label: String) = when {
                c.folder.isEmpty() -> key(label).ifEmpty { label }
                else -> THREAD_NUMBER.matchEntire(segment)?.let { "thread:" + it.groupValues[2] } ?: ("folder:" + segment.lowercase(Locale.ROOT))
            }
            if (c.people.isEmpty()) continue   // a file that names nobody holds no message
            if (c.listed.size > 2) { if (!c.onlyPrivate) groupKeys.add(groupKey(c)); continue }
            if (c.people.size == 1 && (c.listed.size == 2 || global == null || global in c.people)) {
                val label = c.people.values.single()
                if (!c.onlyPrivate) unclear.add(UnclearConversation(label, thread(label), c.ordered.lastOrNull()?.ts))
                continue
            }
            val teen = when {
                global != null && global in c.people -> global
                c.listed.size == 2 && c.listed.all { it in c.people } -> c.listed[1]   // the first-listed participant is the other person
                c.people.size == 2 && (global == null || byFolder == null && child == null) -> throw Failure(ImportResult.TEEN_UNKNOWN)
                else -> null   // with the teen known, a thread without them is one they never wrote in
            }
            // One other person: a one-to-one chat, all incoming if the teen never answered.
            val others = c.people.keys.filter { it != teen }
            if (others.size != 1) { if (!c.onlyPrivate) groupKeys.add(groupKey(c)); continue }
            val other = others.single()
            val label = c.people.getValue(other)
            val messages = c.ordered.map { ExportMessage(key(it.sender) == teen, it.text, it.ts) }
            result.add(ExportConversation(label, thread(label), messages, c.old, c.cut))
        }
        if (result.isEmpty() && groupKeys.isEmpty() && unclear.isEmpty() && conversations.none { it.onlyPrivate }) return ParsedExport(ImportResult.NOTHING_FOUND)
        return ParsedExport(ImportResult.OK, result, groupKeys.distinct(), unclear)
    }
    private fun groupKey(c: Conversation) = "group:" + c.people.keys.sorted().joinToString("|")
}

/** The thin caller: opens the picked file as a stream, parses it, and stores the result as one transaction. Runs off the main thread. */
internal object InstagramImport {
    /** Whether an import may run now: the child agreed to manual upload, nothing paused or stopped, and analysis can run. */
    fun allowed(ctx: Context): Boolean = RiskLocal.active(ctx) && !GuardEngine.isTemporarilyUnlocked(ctx) && RiskLocal.agreedMethod(ctx) == ScoresMethod.UPLOAD

    /** One picked file. READING ends at the first of: the file is read (STORING), the child cancels, the time is up. */
    private enum class Phase { READING, STORING, ENDED }
    private class Job { val phase = AtomicReference(Phase.READING); val until = clock() + MAX_MS }
    /** A provider that answers slowly, or never stops, cannot keep an import going. */
    const val MAX_MS = 15L * 60_000L
    /** Test seam: monotonic milliseconds. */
    @Volatile internal var clock: () -> Long = { System.nanoTime() / 1_000_000L }

    @Volatile private var job: Job? = null
    val running: Boolean get() = job != null
    @Volatile var last: ImportSummary? = null
    @Volatile var listener: (() -> Unit)? = null
    /** Test seam: runs inside the import's transaction, just before it commits. */
    @Volatile internal var beforeCommit: () -> Unit = {}
    /** Test seam: how a picked file is run. Production starts a thread. */
    @Volatile var runner: (Runnable) -> Unit = { Thread(it, "Instagram import").start() }

    fun dismiss() { last = null }

    /** Ends the import in progress, also one whose file never answers. False when there is none or it is already being stored. */
    fun cancel(): Boolean = job?.let { stop(it, ImportResult.CANCELLED) } ?: false
    private fun stop(job: Job, why: ImportResult): Boolean {
        if (!job.phase.compareAndSet(Phase.READING, Phase.ENDED)) return false
        finish(job, ImportSummary(why))
        return true
    }
    private fun finish(job: Job, summary: ImportSummary) {
        synchronized(this) { if (this.job !== job) return; last = summary; this.job = null }
        listener?.invoke()
    }

    /** Fails at the next read once [job] has ended or its time is up. */
    private class Guarded(input: InputStream, private val job: Job) : java.io.FilterInputStream(input) {
        private fun check() {
            if (clock() > job.until) stop(job, ImportResult.TIMED_OUT)
            if (job.phase.get() != Phase.READING) throw IOException("import ended")
        }
        override fun read(): Int { check(); return super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { check(); return super.read(b, off, len) }
    }

    /** Starts an import of the file at [uri]. False if one is already running or [uri] is not a content:// uri (recorded as IO_ERROR). */
    fun start(ctx: Context, uri: Uri): Boolean {
        val app = ctx.applicationContext
        if (uri.scheme != "content") { synchronized(this) { if (!running) last = ImportSummary(ImportResult.IO_ERROR) }; listener?.invoke(); return false }
        val job = Job()
        synchronized(this) { if (running) return false; this.job = job; last = null }
        runner(Runnable {
            val summary = try {
                val stream = app.contentResolver.openInputStream(uri)
                if (stream == null) ImportSummary(ImportResult.IO_ERROR) else stream.use { run(app, Guarded(it, job)) { job.phase.compareAndSet(Phase.READING, Phase.STORING) } }
            } catch (_: Throwable) { ImportSummary(ImportResult.IO_ERROR) }   // an Error too: `running` must never stay true (bug-review B-6)
            finish(job, summary)   // says nothing when the import was cancelled meanwhile
        })
        // A file provider that never answers never reaches the check in [Guarded].
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ stop(job, ImportResult.TIMED_OUT) }, MAX_MS)
        listener?.invoke()
        return true
    }

    /** One id per message of a thread keyed [key]; the same text, direction and minute again is told apart by its occurrence. */
    private fun ids(key: String, messages: List<ExportMessage>): List<String> {
        val seen = HashMap<String, Int>()
        return messages.map { m ->
            val basis = "$key|${Math.floorDiv(m.ts, 60_000L)}|${if (m.outgoing) "outgoing" else "incoming"}|${m.text}"
            "import:" + MessageDigest.getInstance("SHA-256").digest("$basis|${seen.merge(basis, 1, Int::plus)}".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(40)
        }
    }

    /** Parses and stores one file. Nothing is stored unless the whole file parsed and [mayStore], asked once just before storing, agrees. */
    fun run(ctx: Context, input: InputStream, limits: ExportLimits = ExportLimits(), now: Long = System.currentTimeMillis(), mayStore: () -> Boolean = { true }): ImportSummary {
        val app = ctx.applicationContext
        if (!allowed(app)) return ImportSummary(ImportResult.NOT_ALLOWED)
        val cutoff = now - RiskLimits.DAYS * 86_400_000L
        // Only the 14-day window is kept, so older messages are dropped while reading: an export too large in full can still be read.
        val parsed = InstagramExport.parse(input, GuardEngine.getChildSelfHandle(app).ifBlank { null }, limits, cutoff, PrivateTime.ranges(app))
        if (parsed.result != ImportResult.OK) return ImportSummary(parsed.result)
        return try {
            val scope = GuardEngine.getChannelTopic(app)
            var stored = 0
            val conversations = parsed.conversations.count { it.messages.isNotEmpty() }
            val unclear = parsed.unclear.filter { it.newest != null }
            val prepared = FamilyEvidence(app).use { db -> parsed.conversations.filter { it.messages.isNotEmpty() }.map { c ->
                val recent = c.messages.takeLast(RiskLimits.MESSAGES)
                val ids = ids(c.key, recent)
                Triple(c, recent, ids) to recent.mapIndexed { i, m -> db.sealRiskMessage(scope, ids[i], c.key, c.label, m.text) }
            } }
            // The parse can be long: a wipe, pause, withdrawal, method change or cancel meanwhile must win, so permission is checked again under the session lock.
            val stillAllowed = GuardEngine.withSessionLock {
            // An earlier deletion that still waits would delete this import too: it is finished first, or nothing is stored.
            if (RiskLocal.wipePending(app)) RiskLocal.wipeData(app, tries = 1)
            check(!RiskLocal.wipePending(app))
            if (!allowed(app) || GuardEngine.getChannelTopic(app) != scope || !mayStore()) false else {
            FamilyEvidence(app).use { db ->
                val sql = db.writableDatabase
                sql.beginTransaction()
                try {
                    for ((conversation, sealed) in prepared) {
                        val (c, recent, ids) = conversation
                        for ((i, m) in recent.withIndex()) {
                            val stamp = minOf(m.ts, now)
                            if (db.storeRiskMessage(scope, ids[i], if (m.outgoing) "outgoing" else "incoming", sealed[i], stamp, stamp, i.toLong(), now, tidy = false)) stored++
                        }
                        db.tidyRiskThread(scope, sealed.first().thread, now)
                        if (recent.size < c.messages.size) db.noteRiskCut(scope, c.key, now)
                    }
                    for (c in parsed.conversations) if (c.cut) db.noteRiskCut(scope, c.key, now)
                    for (u in unclear) db.noteRiskUnclear(scope, u.key, u.label, minOf(u.newest!!, now))
                    for (g in parsed.groupKeys) db.noteRiskUnknown(scope, g, now)
                    beforeCommit()
                    sql.setTransactionSuccessful()
                } finally { sql.endTransaction() }
            }
            // Under the same lock as the store, so a withdrawal or switch-off cannot leave the time behind its wipe.
            if (conversations + unclear.size > 0) RiskLocal.recordImport(app, now, parsed.whole)
            true } }
            if (!stillAllowed) return ImportSummary(ImportResult.NOT_ALLOWED)
            try { RiskScoringSchedule.sync(app) } catch (_: RuntimeException) {}
            // Chats, but none with recent messages: the file is too old, not empty.
            if (conversations + unclear.size == 0 && (parsed.conversations.any { it.old } || parsed.unclear.isNotEmpty())) return ImportSummary(ImportResult.TOO_OLD, 0, parsed.groups, stored)
            if (conversations + unclear.size > 0) try { RiskScoringSchedule.afterImport(app) } catch (_: RuntimeException) {}
            ImportSummary(ImportResult.OK, conversations, parsed.groups, stored, unclear.size, parsed.whole)
        } catch (_: Exception) {
            ImportSummary(ImportResult.IO_ERROR)
        }
    }
}
