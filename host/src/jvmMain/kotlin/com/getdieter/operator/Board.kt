package com.getdieter.operator

import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The board's state: what Home Assistant (`/api/state`, `/api/ha`, its events) and the add-on core (`/api/events`)
 * read (bridge/dieter_bridge.py's State until 0.6.431.21). From the CLI: status, projects, boards, the cards of each
 * non-empty project and the chats; the cards and chats `dieter watch changes` reports changed ([ChangeWatch]) are
 * re-read one by one, everything is listed every [ACTIVE_POLL_MS] while agents are running or [IDLE_POLL_MS] when idle
 * (every [POLL_MS] while that stream is down). Machine, quota, machines and (cached) harnesses come from a slow poll of
 * their own. A change made here (move, rename, archive, a new card) is shown at once ([patch], [add]) and kept until a
 * poll that started after it has it from the daemon. The Dreamfall records and stage boards are [dreamfall]'s, merged
 * in by [snapshot].
 */
class Board(
    private val dieter: Dieter,
    /** DIETER_HOME: the daemon's runtime file names its id and whether it is enrolled */
    private val home: File,
    private val addon: Boolean,
    private val questions: Questions = Questions(),
    /** the boards' order as dragged on the page (Settings) */
    private val boardOrder: () -> List<String> = { emptyList() },
    /** a Home Assistant event: dieter_turn_finished, dieter_card_review (nothing outside the add-on) */
    private val haEvent: (String, JsonObject) -> Unit = { _, _ -> },
    private val usage: Usage? = null,
    private val claudeAuth: (() -> JsonObject)? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val dreamfall = DreamfallView(onChange = ::touch, onBoards = { refresh() })
    val watch = ChangeWatch(this)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile var rev = 0L
        private set
    private var data = buildJsonObject { put("ok", false); put("error", "noch nicht geladen") }
    @Volatile private var slow = Slow()
    private val runtimeSeen = HashMap<String, String>()     // card id -> runtime, to detect finished turns
    private val seqSeen = HashMap<String, Long>()
    private var lastFinished: JsonObject? = null            // {id, kind, title, at, lane, project}
    private var lastReview: JsonObject? = null
    private val polling = ReentrantLock()                   // one fast poll at a time: they would only queue up in the daemon
    private val slowPolling = ReentrantLock()               // one slow poll at a time: startup/restart/slowLoop do not double-run probes
    private val harnessGeneration = AtomicInteger(0)        // bumped on auth/daemon restart to refresh the cached harness catalog
    private var cachedHarnesses: List<JsonObject> = emptyList()
    private var harnessesAt = 0L
    private var harnessesGen = -1
    private val wake = Flag()                               // a change was reported: poll (after the rest, see loop)
    private val hurry = Flag()                              // someone waits for that poll (refresh(wait)): rest POLL_GAP_MS only
    private var wanted = 0L                                 // refresh() requests ...
    private var polled = 0L                                 // ... covered by a finished poll (one that started after them)
    private var wantFull = false                            // the next poll lists everything ...
    private var wantIds = mutableSetOf<String>()            // ... or re-reads only these cards and chats
    @Volatile private var base: Base? = null                // the lists of the polls
    @Volatile private var where = mapOf<String, Where>()    // card/chat id -> where the last poll saw it
    @Volatile private var lastFull = 0L
    @Volatile private var anyRunning = false                // whether any card or chat is currently running (shorter full-poll interval)
    private var polledLanes = mapOf<String, String>()       // card id -> lane as the last poll saw it (without patches), for dieter_card_review
    private val patches = HashMap<String, Pair<Map<String, JsonElement>, Long>>()   // changes made here a poll may not have seen yet
    private val added = HashMap<String, Pair<JsonObject, Long>>()                     // cards and chats created here, the same for new ones
    private val noted = HashMap<String, String>()
    private val pool = Executors.newFixedThreadPool(8, Thread.ofVirtual().name("board-", 0).factory())

    private class Slow(
        val machine: JsonElement = JsonNull,
        val quota: JsonArray = EMPTY_ARRAY,
        val harnesses: JsonArray = EMPTY_ARRAY,
        val machines: JsonArray = EMPTY_ARRAY,
        val claudeAuth: JsonElement = JsonNull,
        val backends: JsonArray = EMPTY_ARRAY,
    )

    /** status, projects, boards, cards per project and chats as the last poll listed or re-read them */
    private class Base(val status: JsonObject, val projects: List<JsonObject>, val boards: List<JsonObject>, val cards: Map<String, List<JsonObject>>, val chats: List<JsonObject>)

    private class Where(val kind: String, val project: String, val owner: String)

    /** What a poll read: the lists, and which cards (shown), projects (listed, null: everything) and whether the chats it read from the daemon. */
    private class Read(val base: Base, val shown: Set<String>, val listed: Set<String>?, val chatsListed: Boolean)

    /**
     * Something changed: poll again soon. [ids] = the cards and chats that changed: the poll re-reads only these (`card
     * show`, ~0.05 s for the daemon); without them it lists everything (on a Pi with ~300 cards several CPU-seconds).
     * [wait] returns once a poll that started after this call has finished, so the change is in the next state.
     */
    fun refresh(wait: Boolean = false, timeoutMs: Long = 30_000, ids: Collection<String?>? = null) {
        val named = ids?.filterNotNull()?.filter { it.isNotEmpty() }?.toSet()?.ifEmpty { null }
        val want = lock.withLock {
            wanted++
            if (named == null) wantFull = true else wantIds.addAll(named)
            wanted
        }
        if (wait) hurry.set()
        wake.set()
        if (wait) lock.withLock { awaitWhile(timeoutMs) { polled < want } }
    }

    /** Shows a change made here (move, rename, archive) at once instead of after the next poll. */
    fun patch(cid: String, vararg fields: Pair<String, Any?>) {
        val now = System.nanoTime()
        val set = fields.associate { (k, v) -> k to json(v) }
        lock.withLock {
            patches[cid] = (patches[cid]?.first.orEmpty() + set) to now
            if (data["ok"].truthy()) {
                data = data.updated(*listOf("cards", "chats").map { k -> k to data.objs(k).map { c -> if (c.field("id") == cid) JsonObject(c + set) else c } }.toTypedArray())
                updateRunningLocked(data)
                bump()
            }
        }
        refresh(ids = listOf(cid))
    }

    /**
     * Shows a card or chat created here at once: waiting for a poll that started after the create took 5-10 s (one poll
     * is ~5 s on a Pi 5 with three projects, and a running one had to finish first).
     */
    fun add(card: JsonObject) {
        val key = if (card.field("kind") == "chat") "chats" else "cards"
        lock.withLock {
            added[card.field("id")] = card to System.nanoTime()
            if (data["ok"].truthy()) {
                data = data.updated(key to listOf(card) + data.objs(key).filter { it.field("id") != card.field("id") })
                updateRunningLocked(data)
                bump()
            }
        }
        refresh(ids = listOf(card.field("id")))
    }

    private class SnapshotCache(
        val rev: Long,
        val data: JsonObject,
        val questions: JsonArray,
        val dfVersion: Long,
        val result: JsonObject,
    )

    @Volatile private var snapshotCache: SnapshotCache? = null

    /** (rev, the state): the polls' state with the open questions and Dreamfall's view, cached while inputs are unchanged. */
    fun snapshot(): Pair<Long, JsonObject> {
        val (r, d) = lock.withLock { rev to data }
        val q = questions.pendingList()
        val dfVer = dreamfall.version
        val hit = snapshotCache
        if (hit != null && hit.rev == r && hit.data === d && hit.questions === q && hit.dfVersion == dfVer) {
            return r to hit.result
        }
        val decorated = dreamfall.decorate(d.updated("questions" to q))
        snapshotCache = SnapshotCache(r, d, q, dfVer, decorated)
        return r to decorated
    }

    /** Something outside the polls changed (a question arrived or was answered, a Dreamfall record): push to the pages. */
    fun touch() = lock.withLock { bump() }

    /** Waits up to [timeoutMs] for a state newer than [since]; the rev then. */
    fun waitChange(since: Long, timeoutMs: Long): Long = lock.withLock {
        awaitWhile(timeoutMs) { rev == since }
        rev
    }

    /**
     * The live state as Server-Sent Events: "state" at once and whenever it changed, "ping" every 15 s otherwise.
     * [fields] (the add-on core's: questions, dreamfall, …) keeps only those keys, so a change costs a few kB instead of
     * the full state; `dreamfall_cards` is computed from it ([DreamfallView.stageCards]). A click comes as a burst of
     * changes (the move, the re-read cards, the Dreamfall records): ~10 in 1.5 s, so one push per [PUSH_GAP_MS].
     * Returns when the client has left (a send throws).
     */
    fun stream(fields: List<String>?, sse: Sse) {
        fun only(d: JsonObject) = JsonObject(fields.orEmpty().associateWith { k ->
            if (k == "dreamfall_cards") dreamfall.cachedStageCards(d) else d[k] ?: JsonNull
        })
        fun sameFields(a: JsonObject, b: JsonObject?): Boolean {
            if (b == null || a.size != b.size) return false
            for ((k, v) in a) {
                val other = b[k] ?: return false
                if (v !== other && v != other) return false
            }
            return true
        }
        fun pick(rev: Long, d: JsonObject, subset: JsonObject? = null) = JsonObject(mapOf("rev" to JsonPrimitive(rev)) + (subset ?: d))
        fun ping() = sse.send("ping", buildJsonObject { put("t", epochSeconds()) })
        var (rev, data) = snapshot()
        var sent = if (fields != null) only(data) else null
        sse.send("state", pick(rev, data, sent))
        var lastBeat = System.currentTimeMillis()
        var lastPush = lastBeat
        while (true) {
            if (waitChange(rev, 15_000) != rev) {
                (lastPush + PUSH_GAP_MS - System.currentTimeMillis()).takeIf { it > 0 }?.let(Thread::sleep)
                snapshot().let { rev = it.first; data = it.second }
                val subset = if (fields != null) {
                    val now = only(data)
                    if (sameFields(now, sent)) {   // nothing the subscriber asked for changed
                        if (System.currentTimeMillis() - lastBeat > 14_000) ping().also { lastBeat = System.currentTimeMillis() }
                        continue
                    }
                    sent = now
                    now
                } else null
                sse.send("state", pick(rev, data, subset))
                lastPush = System.currentTimeMillis()
                lastBeat = lastPush
            } else if (System.currentTimeMillis() - lastBeat > 14_000) {
                ping()
                lastBeat = System.currentTimeMillis()
            }
        }
    }

    /** A new board order: applied to the current state at once (no CLI round trip) and pushed. */
    fun reorderBoards(order: List<String>) = lock.withLock {
        if (data.objs("boards").isNotEmpty()) {
            data = data.updated("boards" to orderBoards(data.objs("boards"), order))
            bump()
        }
    }

    private fun bump() {
        rev++
        changed.signalAll()
    }

    private fun awaitWhile(timeoutMs: Long, waiting: () -> Boolean) {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (waiting() && left > 0) left = changed.awaitNanos(left)
    }

    /** Logs a recurring poll error once per distinct message (unenrolled daemons have no quota or machines). */
    private fun note(what: String, error: Exception) {
        val message = error.message.orEmpty()
        if (synchronized(noted) { noted.put(what, message) != message }) Log.line("$what: $message")
    }

    private fun <T> Future<T>.result(): T =
        try {
            get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

    /**
     * A project's cards. A project with Dreamfall stage boards is listed whole: the daemon reads every card file for
     * each `card list` whatever its filters, so the stage boards' lanes come from this list ([DreamfallView.feed])
     * instead of lists of their own; the state keeps [CARD_LIMIT] of them, as with --limit.
     */
    private fun cardList(pid: String): List<JsonObject> {
        val whole = pid in dreamfall.stageProjects()
        val cards = dieter.run("card", "list", "--project", pid, "--format", "json", "--limit", if (whole) "2000" else "$CARD_LIMIT", timeout = 30.seconds)
            .unwrap("cards").map { normCard(it) }
        if (whole) dreamfall.feed(pid, cards)
        return cards.take(CARD_LIMIT)
    }

    /** Wakes the poll loop immediately (e.g. when `dieter watch changes` ends so fallback polling starts without waiting out [IDLE_POLL_MS]). */
    internal fun wakeUp() {
        wake.set()
    }

    /** Whether any card or chat currently has runtime == "running". */
    internal fun hasRunning(): Boolean = anyRunning

    /** Full-poll safety-net interval while `dieter watch changes` is healthy: shorter while agents are running, longer when idle. */
    internal fun fullPollIntervalMs(): Long = if (anyRunning) minOf(ACTIVE_POLL_MS, IDLE_POLL_MS) else IDLE_POLL_MS

    private fun updateRunningLocked(d: JsonObject) {
        anyRunning = d.objs("cards").any { it.field("runtime") == "running" } ||
            d.objs("chats").any { it.field("runtime") == "running" }
    }

    /**
     * status, projects, boards, cards and chats from the CLI. `status`, `project list`, `board list` and `chat list`
     * run in parallel first; once `project list` answers, `card list` runs in parallel only for projects that may have
     * cards, skipping projects whose `project list` reports `cardCount == 0` when no cached cards exist for them (each
     * `card list` costs the daemon ~2-3 CPU-seconds on a Pi even for an empty project). `chat list` without --project
     * lists every project's chats in one call.
     */
    private fun fetchAll(): Base {
        val prev = base
        val status = pool.submit<JsonElement?> { dieter.run("status", "--format", "json", timeout = 15.seconds) }
        val projectList = pool.submit<JsonElement?> { dieter.run("project", "list", "--format", "json", timeout = 15.seconds) }
        val boardList = pool.submit<JsonElement?> { dieter.run("board", "list", "--format", "json", timeout = 15.seconds) }
        val chatList = pool.submit<JsonElement?> { dieter.run("chat", "list", "--format", "json", timeout = 15.seconds) }
        val projects = projectList.result().unwrap("projects")
        val statusObj = status.result() as? JsonObject ?: JsonObject(emptyMap())
        val listHasCardCounts = projects.any { "cardCount" in it || "card_count" in it }
        val statusCardsZero = (statusObj["cards"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() == 0L
        val cardLists = linkedMapOf<String, Future<List<JsonObject>>>()
        for (p in projects) {
            val pid = p.field("id")
            val cachedEmpty = prev?.cards?.get(pid).isNullOrEmpty() && !dreamfall.hasCardsForProject(pid)
            if (cachedEmpty && isProjectCardCountZero(p, listHasCardCounts, statusCardsZero)) continue
            cardLists[pid] = pool.submit<List<JsonObject>> { cardList(pid) }
        }
        val pids = projects.map { it.field("id") }.toSet()
        return Base(
            status = statusObj,
            projects = projects,
            boards = boardList.result().unwrap("boards"),
            cards = projects.associate { p ->
                val pid = p.field("id")
                pid to (cardLists[pid]?.result() ?: emptyList())
            },
            chats = chatList.result().unwrap("chats").map { normCard(it, "chat") }.filter { it.field("project_id") in pids },   // only the listed projects' chats
        )
    }

    /**
     * Re-reads only the cards and chats that changed: this machine's one by one (`card show`, ~0.05 s for the daemon,
     * where every list costs it 1-3 CPU-seconds on a Pi), another machine's (`card show` refuses those) with their
     * project's list or the chat list. Null: list everything.
     */
    private fun fetchSome(ids: Set<String>): Read? {
        val base = base ?: return null
        val localId = localDaemon(home).first
        val show = mutableListOf<String>()
        val projects = mutableSetOf<String>()
        var chats = false
        for (cid in ids) {
            val w = where[cid]
            if (w != null && w.owner.isNotEmpty() && localId.isNotEmpty() && w.owner != localId) {
                if (w.kind == "chat") chats = true
                else if (w.project in base.cards) projects += w.project
                else return null
            } else show += cid
        }
        if (show.size > SHOW_MAX) return null
        val shownFutures = show.associateWith { cid -> pool.submit<JsonElement?> { dieter.run("card", "show", cid, timeout = 15.seconds) } }
        val lists = projects.associateWith { pid -> pool.submit<List<JsonObject>> { cardList(pid) } }
        val chatList = if (chats) pool.submit<JsonElement?> { dieter.run("chat", "list", "--format", "json", timeout = 15.seconds) } else null
        val shown = linkedMapOf<String, JsonObject?>()
        for ((cid, f) in shownFutures) {
            shown[cid] = try {
                (f.result() as? JsonObject)?.let { it.obj("card") ?: it }?.takeIf { it.isNotEmpty() }
            } catch (e: CliError) {
                if ("not found" !in e.message.orEmpty().lowercase()) return null   // e.g. a new card of another machine: its project is unknown
                null                                                               // deleted
            }
        }
        val cards = base.cards.toMutableMap().apply { for ((pid, f) in lists) put(pid, f.result()) }
        var chatRows = base.chats
        if (chatList != null) chatRows = chatList.result().unwrap("chats").map { normCard(it, "chat") }.filter { it.field("project_id") in cards }
        val gone = mutableListOf<String>()
        val fresh = mutableListOf<JsonObject>()
        for ((cid, raw) in shown) {
            val kind = if (raw != null && (raw.field("scope") == "chat" || (raw.field("boardId").isEmpty() && raw.field("board_id").isEmpty()))) "chat" else "card"
            val c = raw?.let { normCard(it, kind) }
            val known = where[cid]
            when {
                c == null || c["archived"].truthy() -> {
                    if (known?.kind == "chat") chatRows = putRow(chatRows, cid, null)
                    else if (known != null && known.project in cards) cards[known.project] = putRow(cards.getValue(known.project), cid, null)
                    gone += cid
                }
                c.field("project_id") !in cards -> return null   // a project the last `project list` did not have
                kind == "chat" -> chatRows = putRow(chatRows, cid, c)
                else -> {
                    cards[c.field("project_id")] = putRow(cards[c.field("project_id")].orEmpty(), cid, c)
                    fresh += c
                }
            }
        }
        dreamfall.putCards(fresh, gone)
        return Read(Base(base.status, base.projects, base.boards, cards, chatRows), shown.keys, projects, chats)
    }

    /** Tests: the polls' state without the questions and Dreamfall, the changes not yet confirmed, the cards created here. */
    internal fun raw(): JsonObject = lock.withLock { data }

    internal fun pendingPatches(): Set<String> = lock.withLock { patches.keys.toSet() }

    internal fun pendingAdded(): Set<String> = lock.withLock { added.keys.toSet() }

    /** Tests: the next poll re-reads exactly [ids]. */
    internal fun wantOnly(ids: Set<String>) = lock.withLock {
        wantFull = false
        wantIds = ids.toMutableSet()
    }

    /** Tests: the last full poll is [ms] older. */
    internal fun ageFullPoll(ms: Long) {
        lastFull -= ms
    }

    /** Whether the pending poll only re-reads cards and chats of this machine (`card show`, ~0.05 s each). */
    internal fun cheap(): Boolean {
        val ids = lock.withLock {
            if (wantFull || wantIds.isEmpty() || wantIds.size > SHOW_MAX || now() - lastFull > fullPollIntervalMs()) return false
            wantIds.toList()
        }
        val localId = localDaemon(home).first
        return ids.all { val w = where[it]; w == null || w.owner.isEmpty() || localId.isEmpty() || w.owner == localId }
    }

    /**
     * One poll: what [refresh] asked for since the last one; everything when nothing was named (the timed poll) or the
     * last full poll is older than [fullPollIntervalMs]. Returns whether it listed (the expensive calls).
     */
    fun pollFast(): Boolean = polling.withLock {
        val (want, ids) = lock.withLock {
            val ids = wantIds.takeUnless { wantFull || it.isEmpty() || now() - lastFull > fullPollIntervalMs() || base == null }?.toSet()
            wantFull = false
            wantIds = mutableSetOf()
            wanted to ids
        }
        try {
            poll(ids)
        } finally {
            lock.withLock {
                polled = maxOf(polled, want)
                changed.signalAll()
            }
        }
    }

    private fun poll(ids: Set<String>?): Boolean {
        val started = System.nanoTime()   // the patches' and new cards' clock
        val read = try {
            val some = ids?.let {
                try {
                    fetchSome(it)
                } catch (e: CliError) {
                    Log.line("poll: re-reading ${it.size} cards failed, listing everything: ${e.message}")
                    null
                }
            }
            some ?: Read(fetchAll(), emptySet(), null, true).also { lastFull = now() }
        } catch (e: CliError) {
            lock.withLock {
                if (data["ok"].truthy() || data.field("error") != e.message) {
                    data = data.updated("ok" to false, "error" to e.message, "generated_at" to epochSeconds())
                    bump()
                }
            }
            return true
        }
        base = read.base
        val (status, projects, boards) = Triple(read.base.status, read.base.projects, read.base.boards)
        var cards = projects.flatMap { read.base.cards[it.field("id")].orEmpty() }
        var chats = read.base.chats
        where = cards.associate { it.field("id") to Where("card", it.field("project_id"), it.field("owner_daemon_id")) } +
            chats.associate { it.field("id") to Where("chat", it.field("project_id"), it.field("owner_daemon_id")) }
        val whereNow = where
        // whether this poll read the card from the daemon
        fun covered(cid: String): Boolean {
            val w = whereNow[cid]
            return read.listed == null || cid in read.shown || (w != null && (if (w.kind == "chat") read.chatsListed else w.project in read.listed))
        }
        // Checkouts and cards of a machine identity the account no longer knows (e.g. the add-on's daemon was removed and
        // re-enrolled) cannot be used: hide such checkouts, mark such cards as orphaned.
        val (localId, enrolled) = localDaemon(home)
        val slow = slow
        val known = if (enrolled) slow.machines.filterIsInstance<JsonObject>().map { it.field("id") }.filter { it.isNotEmpty() }.toMutableSet().apply { if (localId.isNotEmpty()) add(localId) } else mutableSetOf()
        fun orphan(c: JsonObject): JsonObject {
            val expected = JsonPrimitive(known.isNotEmpty() && c.field("owner_daemon_id").let { it.isNotEmpty() && it !in known })
            return if (c["orphaned"] == expected) c else c.updated("orphaned" to expected)
        }
        cards = cards.map(::orphan)
        chats = chats.map(::orphan)
        val projectName = projects.associate { it.field("id") to (it["name"] ?: JsonNull) }
        val now = epochSeconds()
        var finished: JsonObject? = null
        fun trackTurn(c: JsonObject) {
            val id = c.field("id")
            val prev = runtimeSeen[id]
            val seq = (c["response_seq"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotEmpty() && s.all { it.isDigit() } }?.toLong()
            val prevSeq = seqSeen[id]
            // a turn ended: the card left "running", or (turns shorter than a poll) its response counter advanced
            if (c.field("runtime") != "running" && (prev == "running" || (seq != null && prevSeq != null && seq > prevSeq))) {
                finished = buildJsonObject {
                    put("id", id); put("kind", c.field("kind")); put("title", c["title"] ?: JsonNull); put("at", now)
                    put("lane", c["lane"] ?: JsonNull); put("project", projectName[c.field("project_id")] ?: JsonNull)
                }
            }
            runtimeSeen[id] = c.field("runtime")
            if (seq != null) seqSeen[id] = seq
        }
        cards.forEach(::trackTurn)
        chats.forEach(::trackTurn)
        val prevLanes = lock.withLock { if (data["ok"].truthy()) polledLanes else emptyMap() }
        var review: JsonObject? = null
        for (c in cards) {
            if (c.field("lane") == "review" && prevLanes.isNotEmpty() && prevLanes[c.field("id")].let { it != null && it != "review" }) {
                review = buildJsonObject {
                    put("id", c.field("id")); put("title", c["title"] ?: JsonNull); put("at", now); put("project", projectName[c.field("project_id")] ?: JsonNull)
                }
            }
        }
        val health = status.obj("health")
        val daemonObj = buildJsonObject {
            put("health", health?.get("status") ?: JsonNull)
            put("version", health?.get("release_version") ?: JsonNull)
            put("route", status["route"] ?: JsonNull)
            put("counts", JsonObject(listOf("projects", "boards", "cards", "chats").associateWith { status[it] ?: JsonNull }))
        }
        val projectsArr = JsonArray(
            projects.map { p ->
                buildJsonObject {
                    put("id", p["id"] ?: JsonNull); put("name", p["name"] ?: JsonNull); put("path", p["path"] ?: JsonNull); put("boards", p["boardCount"] ?: JsonNull)
                    putJsonArray("checkouts") {
                        for (c in p.objs("checkouts")) {
                            val daemonId = c.field("daemonId").ifEmpty { c.field("daemon_id") }
                            if (known.isNotEmpty() && daemonId !in known) continue
                            add(buildJsonObject {
                                put("id", c["id"] ?: JsonNull); put("name", c["name"] ?: JsonNull); put("path", c["path"] ?: JsonNull)
                                put("daemon_id", (c["daemonId"]?.takeIf { it.truthy() } ?: c["daemon_id"]) ?: JsonNull)
                            })
                        }
                    }
                }
            },
        )
        val normBoards = boards.map(::normBoard)
        finished?.let { haEvent("dieter_turn_finished", it) }
        review?.let { haEvent("dieter_card_review", it) }
        lock.withLock {
            finished?.let { lastFinished = it }
            review?.let { lastReview = it }
            polledLanes = cards.associate { it.field("id") to it.field("lane") }
            val finalCards: List<JsonObject>
            val finalChats: List<JsonObject>
            if (added.isEmpty() && patches.isEmpty()) {
                finalCards = cards
                finalChats = chats
            } else {
                val cardListMut = cards.toMutableList()
                val chatListMut = chats.toMutableList()
                for ((cid, entry) in added.entries.toList()) {
                    val (card, at) = entry
                    if (at < started && covered(cid)) {   // this poll asked the daemon after the create
                        added.remove(cid)
                        continue
                    }
                    val list = if (card.field("kind") == "card") cardListMut else chatListMut
                    if (list.none { it.field("id") == cid }) list.add(0, card)
                }
                for ((cid, entry) in patches.entries.toList()) {
                    val (fields, at) = entry
                    if (at < started && covered(cid)) {   // this poll asked the daemon after the change
                        patches.remove(cid)
                        continue
                    }
                    cardListMut.replaceAll { if (it.field("id") == cid) JsonObject(it + fields) else it }
                    chatListMut.replaceAll { if (it.field("id") == cid) JsonObject(it + fields) else it }
                }
                finalCards = cardListMut
                finalChats = chatListMut
            }
            val orderedBoards = JsonArray(orderBoards(normBoards, boardOrder()))   // under the lock: a reorder during this poll is not undone
            val cardsArr = JsonArray(finalCards)
            val chatsArr = JsonArray(finalChats)
            val prevOk = data["ok"].truthy()
            val latestSlow = this.slow
            fun reuse(key: String, value: JsonElement): JsonElement = if (prevOk && data[key] == value) data[key]!! else value
            val state = buildJsonObject {
                put("ok", true)
                put("error", null as String?)
                put("generated_at", now)
                put("daemon", reuse("daemon", daemonObj))
                put("projects", reuse("projects", projectsArr))
                put("boards", reuse("boards", orderedBoards))
                put("cards", reuse("cards", cardsArr))
                put("chats", reuse("chats", chatsArr))
                put("addon", addon)
                put("machine", latestSlow.machine)
                put("quota", latestSlow.quota)
                put("harnesses", latestSlow.harnesses)
                put("machines", latestSlow.machines)
                put("claude_auth", latestSlow.claudeAuth)
                put("backends", latestSlow.backends)
                put("last_finished", lastFinished ?: JsonNull)
                put("last_review", lastReview ?: JsonNull)
            }
            val different = !sameIgnoringGeneratedAt(state, data)
            data = if (different) state else data.updated("generated_at" to now)
            updateRunningLocked(data)
            if (different) bump()
        }
        return read.listed == null || read.listed.isNotEmpty() || read.chatsListed
    }

    /** Marks the cached harness catalog stale so the next slow poll reloads `dieter harness list`. */
    fun forgetHarnesses() {
        harnessGeneration.incrementAndGet()
    }

    /**
     * Machine, quota, machines and harnesses: on a thread of their own, so a slow quota probe (up to a minute) does not
     * hold up the board. `dieter harness list` triggers live provider discovery in the daemon (`claude --help`,
     * `agy models`, OMP/Bun), so it is cached for [HARNESS_TTL_MS] (loaded at startup, refreshed rarely or on auth/daemon
     * restart via [forgetHarnesses] / [refreshHarnesses]). Antigravity quota badges are still re-attached in memory.
     */
    fun pollSlow(refreshHarnesses: Boolean = false) = slowPolling.withLock {
        val machine = try {
            normMachine(dieter.run("machine", "info", timeout = 20.seconds))
        } catch (e: CliError) {
            note("machine", e)
            buildJsonObject { put("error", e.message) }
        }
        var quota = try {
            Usage.normQuota(dieter.run("quota", "list", "--format", "json", timeout = 20.seconds))
        } catch (e: CliError) {
            note("quota", e)
            emptyList()
        }
        usage?.let { u ->
            try {
                quota = quota + u.local(quota.map { it.field("provider") }.toSet())
            } catch (e: Exception) {
                note("quota-local", e)
            }
        }
        var machines = try {
            dieter.run("machine", "list", "--format", "json", timeout = 20.seconds).unwrap("daemons").map(::normDaemon)
        } catch (e: CliError) {
            note("machines", e)
            emptyList()
        }
        val gen = harnessGeneration.get()
        val nowMs = now()
        val prevRawHarnesses = cachedHarnesses
        val needHarnesses = refreshHarnesses || prevRawHarnesses.isEmpty() || harnessesGen != gen || (nowMs - harnessesAt) >= HARNESS_TTL_MS
        val rawHarnesses = if (needHarnesses) {
            try {
                val fetched = dieter.run("harness", "list", "--format", "json", timeout = 15.seconds).unwrap("harnesses").map(::normHarness)
                if (fetched.isNotEmpty()) {
                    cachedHarnesses = fetched
                    harnessesAt = nowMs
                    harnessesGen = gen
                } else if (prevRawHarnesses.isEmpty()) {
                    harnessesAt = 0L
                } else if (refreshHarnesses || harnessesGen != gen) {
                    cachedHarnesses = emptyList()
                    harnessesAt = 0L
                    harnessesGen = gen
                } else {
                    harnessesAt = nowMs - HARNESS_TTL_MS + HARNESS_RETRY_MS
                }
                cachedHarnesses
            } catch (e: CliError) {
                note("harness", e)
                if (prevRawHarnesses.isNotEmpty() && !refreshHarnesses && harnessesGen == gen) {
                    harnessesAt = nowMs - HARNESS_TTL_MS + HARNESS_RETRY_MS
                }
                cachedHarnesses
            }
        } else {
            prevRawHarnesses
        }
        if (machines.isEmpty() && machine is JsonObject && !machine["error"].truthy()) {
            // unenrolled daemon (no gateway): `machine list` is empty, so list this machine from `machine info`
            machines = listOf(buildJsonObject {
                put("id", "local")
                put("name", if (addon) JsonPrimitive("Home Assistant") else (machine["hostname"]?.takeIf { it.truthy() } ?: JsonPrimitive("local")))
                put("online", true)
                put("last_seen_at", machine["collected_at"] ?: JsonNull)
                put("version", machine["daemon_version"] ?: JsonNull)
                put("route", "local")
            })
        }
        val auth = if (addon) claudeAuth?.invoke() ?: JsonNull else JsonNull
        val backends =
            if (addon) usage?.backends((auth as? JsonObject)?.get("signed_in").truthy()) ?: EMPTY_ARRAY
            else JsonArray(quota.map { buildJsonObject { put("id", it["provider"] ?: JsonNull); put("name", it["provider"] ?: JsonNull) } })
        val prev = slow
        val machineEl = if (machine == prev.machine) prev.machine else machine
        val quotaArr = JsonArray(quota).let { if (it == prev.quota) prev.quota else it }
        val harnessesArr = if (rawHarnesses === prevRawHarnesses && quotaArr === prev.quota && rawHarnesses.isEmpty() == prev.harnesses.isEmpty()) {
            prev.harnesses
        } else {
            JsonArray(Usage.agyModelQuota(rawHarnesses, quota)).let { if (it == prev.harnesses) prev.harnesses else it }
        }
        val machinesArr = JsonArray(machines).let { if (it == prev.machines) prev.machines else it }
        val authEl = if (auth == prev.claudeAuth) prev.claudeAuth else auth
        val backendsArr = if (backends == prev.backends) prev.backends else backends
        val facts = Slow(machineEl, quotaArr, harnessesArr, machinesArr, authEl, backendsArr)
        lock.withLock {
            slow = facts
            if (data["ok"].truthy()) {
                val slowChanged = data["machine"] !== facts.machine || data["quota"] !== facts.quota ||
                    data["harnesses"] !== facts.harnesses || data["machines"] !== facts.machines ||
                    data["claude_auth"] !== facts.claudeAuth || data["backends"] !== facts.backends
                if (slowChanged) {
                    data = data.updated(
                        "machine" to facts.machine, "quota" to facts.quota, "harnesses" to facts.harnesses,
                        "machines" to facts.machines, "claude_auth" to facts.claudeAuth, "backends" to facts.backends,
                    )
                    bump()
                }
            }
        }
    }

    /**
     * Fast polls: after a reported change ([refresh]), else every [ACTIVE_POLL_MS] while agents run or [IDLE_POLL_MS]
     * when idle while the change stream runs, and every [POLL_MS] without it. A poll starts [POLL_GAP_MS] after the
     * previous one at the earliest (a burst of changes is one poll), and after a poll that listed, [POLL_REST] times as
     * long as that one took, unless all it has to do is re-read this machine's cards or someone waits for it. On a Pi
     * with ~300 cards every list costs the daemon 1-3 CPU-seconds, and with 0.6.429.41-.45 a full poll after every
     * change frame kept 2-4 of its cores busy.
     */
    fun loop() {
        Thread.ofVirtual().name("board-slow").start(::slowLoop)
        var last = 0L
        var rest = POLL_GAP_MS
        while (true) {
            wake.await(last + (if (watch.live) fullPollIntervalMs() else POLL_MS) - now())
            if (!hurry.isSet() && !cheap()) hurry.await(last + rest - now())
            (last + POLL_GAP_MS - now()).takeIf { it > 0 }?.let(Thread::sleep)
            wake.clear()
            hurry.clear()
            val began = now()
            val listed = try {
                pollFast()
            } catch (e: Exception) {
                Log.line("poll: $e")
                true
            }
            last = now()
            rest = if (listed) maxOf(POLL_GAP_MS, ((last - began) * POLL_REST).toLong()) else POLL_GAP_MS
        }
    }

    private fun slowLoop() {
        while (true) {
            try {
                pollSlow()
            } catch (e: Exception) {
                Log.line("slow poll: $e")
            }
            // the first `harness list` / `machine info` after a daemon start often time out: retry quickly while the
            // catalog or the machine list is empty (else Machines shows "No machines" for a whole slow round)
            val s = slow
            Thread.sleep(if (s.harnesses.isNotEmpty() && s.machines.isNotEmpty()) SLOW_POLL_MS else 10_000)
        }
    }

    /** Python's threading.Event: set, cleared, waited for. */
    private class Flag {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private var set = false

        fun set() = lock.withLock {
            set = true
            condition.signalAll()
        }

        fun clear() = lock.withLock { set = false }

        fun isSet() = lock.withLock { set }

        fun await(ms: Long) = lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(ms)
            while (!set && left > 0) left = condition.awaitNanos(left)
        }
    }

    companion object {
        private fun env(key: String, default: Double) = System.getenv(key)?.toDoubleOrNull() ?: default
        val POLL_MS = (env("BRIDGE_POLL_S", 8.0) * 1000).toLong()              // board poll while the change stream is down
        val ACTIVE_POLL_MS = (env("BRIDGE_ACTIVE_POLL_S", 60.0) * 1000).toLong() // full poll while watch is live and agents are running
        val IDLE_POLL_MS = (env("BRIDGE_IDLE_POLL_S", 600.0) * 1000).toLong()  // full poll (safety net) while watch is live and idle
        val POLL_GAP_MS = (env("BRIDGE_POLL_GAP_S", 1.0) * 1000).toLong()    // rest between two polls (a burst of changes is one poll)
        val POLL_REST = env("BRIDGE_POLL_REST", 4.0)                         // after a poll that listed: rest this many times as long as it took
        val PUSH_GAP_MS = (env("BRIDGE_PUSH_GAP_S", 0.3) * 1000).toLong()    // the events stream: at most one state push per this long
        val SLOW_POLL_MS = (env("BRIDGE_SLOW_POLL_S", 60.0) * 1000).toLong()
        val HARNESS_TTL_MS = (env("BRIDGE_HARNESS_TTL_S", 6 * 3600.0) * 1000).toLong() // harness catalog cache TTL
        const val HARNESS_RETRY_MS = 600_000L // retry backoff when a periodic harness refresh fails with cached data
        private val EMPTY_ARRAY = JsonArray(emptyList())
        const val SHOW_MAX = 24        // changed cards re-read one by one (`card show`); more, and the poll lists everything
        const val CARD_LIMIT = 200     // cards per project in the state (the daemon sorts by lane name, then position)
        val LANES = listOf("todo", "running", "review", "done")

        /**
         * True when `project list` reports 0 cards for [project]. Proto3 JSON omits zero-valued scalar fields
         * (`cardCount` is absent when 0, just like `chatCount`), so an absent `cardCount` means 0 whenever another
         * project in the list carries `cardCount`, `status` reports `cards == 0`, or [project] carries proto project
         * metadata (`boardCount`, `createdAt`, `chatCount`). Minimal test fixtures without those fields return false.
         */
        internal fun isProjectCardCountZero(project: JsonObject, listHasCardCounts: Boolean, statusCardsZero: Boolean): Boolean {
            val explicit = project["cardCount"] ?: project["card_count"]
            if (explicit != null && explicit !is JsonNull) {
                return (explicit as? JsonPrimitive)?.contentOrNull?.toLongOrNull() == 0L
            }
            if (listHasCardCounts || statusCardsZero) return true
            return "boardCount" in project || "board_count" in project || "createdAt" in project || "created_at" in project || "chatCount" in project || "chat_count" in project
        }

        private fun sameIgnoringGeneratedAt(a: JsonObject, b: JsonObject): Boolean {
            val sizeA = if ("generated_at" in a) a.size - 1 else a.size
            val sizeB = if ("generated_at" in b) b.size - 1 else b.size
            if (sizeA != sizeB) return false
            for ((k, v) in a) {
                if (k == "generated_at") continue
                val other = b[k] ?: return false
                if (v !== other && v != other) return false
            }
            return true
        }

        /** Until `dieter status` reports the daemon healthy (the operator starts and supervises it); logs its release. */
        fun waitHealthy(dieter: Dieter, timeoutMs: Long): Boolean {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                try {
                    val health = (dieter.run("status", "--format", "json", timeout = 10.seconds) as? JsonObject)?.obj("health")
                    if (health?.field("status") == "ok") {
                        Log.line("daemon: healthy, release ${health.field("release_version")}")
                        return true
                    }
                } catch (_: CliError) {
                }
                Thread.sleep(2000)
            }
            Log.line("daemon: not healthy after ${timeoutMs / 1000} s")
            return false
        }

        /** Now in seconds since the epoch with milliseconds, written as a plain number (Python's time.time()). */
        fun epochSeconds(): JsonPrimitive = JsonPrimitive(java.math.BigDecimal.valueOf(System.currentTimeMillis(), 3))

        /** (daemon id, enrolled) from the store's runtime file; ("", false) if unknown. An unenrolled daemon owns every record it holds. */
        fun localDaemon(home: File): Pair<String, Boolean> =
            runCatching {
                val d = Json.parseToJsonElement(home.resolve("runtime/daemon.json").readText()) as JsonObject
                d.field("daemonId") to d["enrolled"].truthy()
            }.getOrDefault("" to false)

        /** [rows] with the row of [cid] replaced by [new] in place (appended if missing, removed if [new] is null). */
        fun putRow(rows: List<JsonObject>, cid: String, new: JsonObject?): List<JsonObject> {
            if (new == null) return rows.filter { it.field("id") != cid }
            return if (rows.any { it.field("id") == cid }) rows.map { if (it.field("id") == cid) new else it } else rows + new
        }

        /** Boards in the order dragged on the page; boards not in it (new ones) follow in the daemon's order, so a new board shows up last in its project. */
        fun orderBoards(boards: List<JsonObject>, order: List<String>): List<JsonObject> {
            val rank = order.withIndex().associate { (i, id) -> id to i }
            return boards.withIndex().sortedWith(compareBy({ rank[it.value.field("id")] ?: rank.size }, { it.index })).map { it.value }
        }

        /** The first of [keys] the card has (not null): `card list` answers snake_case, `card show` and create camelCase. */
        private fun JsonObject.pick(vararg keys: String): JsonElement? = keys.firstNotNullOfOrNull { k -> this[k]?.takeUnless { it is JsonNull } }

        /** `card list` sends numbers, `card show` strings: digits become a number, anything else stays. */
        private fun seq(v: JsonElement?): JsonElement {
            val text = (v as? JsonPrimitive)?.contentOrNull
            return if (text != null && text.isNotEmpty() && text.all { it.isDigit() }) JsonPrimitive(text.toLong()) else v ?: JsonNull
        }

        /** snake_case (list) and camelCase (show, create) variants -> one shape. */
        fun normCard(c: JsonObject, kind: String = "card"): JsonObject {
            val usage = c.pick("token_usage", "tokenUsage") as? JsonObject
            return buildJsonObject {
                put("kind", kind)
                put("id", c["id"] ?: JsonNull)
                put("title", c["title"]?.takeIf { it.truthy() } ?: JsonPrimitive("(ohne Titel)"))
                put("lane", if (kind == "card") c["lane"] ?: JsonNull else JsonNull)
                put("project_id", c.pick("project_id", "projectId") ?: JsonNull)
                put("board_id", c.pick("board_id", "boardId") ?: JsonNull)
                put("provider", c["provider"] ?: JsonNull)
                put("model", c["model"] ?: JsonNull)
                put("effort", c["effort"] ?: JsonNull)
                put("runtime", c["runtime"]?.takeIf { it.truthy() } ?: JsonPrimitive("idle"))
                put("workspace_mode", c.pick("workspace_mode", "workspaceMode") ?: JsonNull)
                put("branch", c.pick("worktree_branch", "worktreeBranch", "branch") ?: JsonNull)
                put("initial_prompt", c.pick("initial_prompt", "initialPrompt") ?: JsonNull)
                put("last_activity_at", c.pick("last_activity_at", "lastActivityAt") ?: JsonNull)
                put("phase_changed_at", c.pick("phase_changed_at", "phaseChangedAt") ?: JsonNull)
                put("created_at", c.pick("created_at", "createdAt") ?: JsonNull)
                put("updated_at", c.pick("updated_at", "updatedAt") ?: JsonNull)
                put("archived", c.pick("archived", "archivedAt", "archived_at").truthy())
                put("owner_daemon_id", c.pick("owner_daemon_id", "ownerDaemonId") ?: JsonNull)
                put("summary", c["summary"]?.takeIf { it.truthy() } ?: JsonPrimitive(""))
                put("initial_prompt_sent", c.pick("initial_prompt_sent_at", "initialPromptSentAt").truthy())
                put("response_seq", seq(c.pick("response_seq", "responseSeq")))
                put("seen_response_seq", seq(c.pick("seen_response_seq", "seenResponseSeq")))
                put("label_ids", c.pick("label_ids", "labelIds")?.takeIf { it.truthy() } ?: JsonArray(emptyList()))
                // `card list` has snake_case keys here (input_tokens), `card show` camelCase
                put("tokens", if (usage.isNullOrEmpty()) JsonNull else buildJsonObject {
                    for ((k, snake) in listOf("inputTokens" to "input_tokens", "outputTokens" to "output_tokens", "totalTokens" to "total_tokens")) {
                        put(k, listOf(usage[k], usage[snake]).firstOrNull { it.truthy() }?.let { (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong() } ?: 0L)
                    }
                })
            }
        }

        private fun normBoard(b: JsonObject) = buildJsonObject {
            put("id", b["id"] ?: JsonNull)
            put("name", b["name"] ?: JsonNull)
            put("project_id", b.pick("project_id", "projectId")?.takeIf { it.truthy() } ?: b["projectId"] ?: JsonNull)
            put("workflow", b["workflow"] ?: JsonNull)
            putJsonArray("lanes") { b.objs("lanes").forEach { add(it["id"] ?: JsonNull) } }
            put("publish", listOf(b["remotePublishMode"], b["remote_publish_mode"]).firstOrNull { it.truthy() } ?: JsonPrimitive("manual"))
        }

        private fun normDaemon(d: JsonObject) = buildJsonObject {
            put("id", d["id"] ?: JsonNull)
            put("name", d["name"] ?: JsonNull)
            put("online", d["online"].truthy())
            put("last_seen_at", d["lastSeenAt"] ?: JsonNull)
            put("version", d["releaseVersion"] ?: JsonNull)
            val networks = d.objs("directCandidates").map { it.field("network") }.toSortedSet() - setOf("", "loopback")
            put("route", networks.joinToString(", ").ifEmpty { "relay" })
        }

        /** effort levels are declared per harness (effort.options) and only sometimes per model */
        private fun normHarness(x: JsonObject): JsonObject {
            val efforts = x.obj("effort")?.objs("options").orEmpty().mapNotNull { o -> o["id"]?.takeIf { it.truthy() } }
            return buildJsonObject {
                put("id", x["id"] ?: JsonNull)
                put("name", x["name"] ?: JsonNull)
                put("default_model", x["defaultModel"] ?: JsonNull)
                put("efforts", JsonArray(efforts))
                putJsonArray("models") {
                    for (m in x.objs("models")) add(buildJsonObject {
                        put("id", m["id"] ?: JsonNull)
                        put("name", m["name"] ?: JsonNull)
                        put("efforts", m["efforts"]?.takeIf { it.truthy() } ?: JsonArray(efforts))
                    })
                }
            }
        }

        fun normMachine(m: JsonElement?): JsonElement {
            if (m !is JsonObject) return JsonNull
            fun long(v: JsonElement?) = (v as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong() ?: 0L
            val gpu = m.obj("gpu")?.objs("devices")?.firstOrNull()?.let { d ->
                buildJsonObject {
                    put("name", d["name"] ?: JsonNull)
                    put("util", d["utilizationPercent"] ?: JsonNull)
                    put("mem_used", long(d["memoryUsedBytes"]))
                    put("mem_total", long(d["memoryTotalBytes"]))
                    put("temp", d["temperatureCelsius"] ?: JsonNull)
                    put("power", d["powerWatts"] ?: JsonNull)
                }
            }
            return buildJsonObject {
                put("hostname", m["hostname"] ?: JsonNull)
                put("os", "${m.pyStr("osName")} ${m.pyStr("osVersion")}")
                put("cpu", m["processor"] ?: JsonNull)
                put("cpu_percent", m["cpuUsagePercent"] ?: JsonNull)
                put("load1", m["load1"] ?: JsonNull)
                put("cores", m["logicalCpuCount"] ?: JsonNull)
                put("mem_used", long(m["memoryUsedBytes"]))
                put("mem_total", long(m["memoryTotalBytes"]))
                put("disk_free", long(m["diskFreeBytes"]))
                put("disk_total", long(m["diskTotalBytes"]))
                put("uptime_s", long(m["uptimeSeconds"]))
                put("gpu", gpu ?: JsonNull)
                put("daemon_version", m.obj("daemonBuild")?.get("releaseVersion") ?: JsonNull)
                put("collected_at", m["collectedAt"] ?: JsonNull)
            }
        }

        /** Python's f-string of a value: None for a missing one. */
        private fun JsonObject.pyStr(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content ?: "None"
    }
}
