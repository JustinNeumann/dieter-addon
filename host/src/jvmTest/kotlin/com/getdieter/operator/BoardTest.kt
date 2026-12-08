package com.getdieter.operator

import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The board's polls against a fake `dieter` CLI: which calls a change costs (bridge_poll_test.py and state_test.py until 0.6.431.21). */
class BoardTest {
    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    private val pipe = obj(
        """{"id": "df_0123456789", "name": "Dreamfall", "project_id": "p_df", "stages": [{"role": "enumeration", "board_id": "b_e"},
            {"role": "navigation", "board_id": "b_n"}, {"role": "implementation", "board_id": "b_i"}]}""",
    )

    private fun card(id: String, pid: String, board: String?, lane: String? = "todo", owner: String = "d_here", vararg extra: Pair<String, Any?>) =
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(id), "title" to JsonPrimitive(id), "project_id" to JsonPrimitive(pid), "board_id" to json(board),
                "lane" to json(lane), "owner_daemon_id" to JsonPrimitive(owner), "runtime" to JsonPrimitive("idle"),
                "scope" to JsonPrimitive("board"), "updated_at" to JsonPrimitive("2026-10-29T01:00:00Z"),
            ),
        ).updated(*extra)

    /** `card show`: camelCase under "card" (and the response counter as a string). */
    private fun shown(c: JsonObject): JsonObject {
        val camel = linkedMapOf(
            "id" to c["id"]!!, "title" to c["title"]!!, "projectId" to c["project_id"]!!, "boardId" to c["board_id"]!!, "lane" to c["lane"]!!,
            "ownerDaemonId" to c["owner_daemon_id"]!!, "runtime" to c["runtime"]!!, "scope" to c["scope"]!!, "updatedAt" to c["updated_at"]!!,
        )
        if (c["archived"].truthy()) camel["archived"] = JsonPrimitive(true)
        return JsonObject(mapOf("card" to JsonObject(camel), "project" to JsonObject(emptyMap()), "board" to JsonObject(emptyMap())))
    }

    private inner class Cli : Dieter {
        val calls = CopyOnWriteArrayList<List<String>>()
        val projects = listOf(obj("""{"id": "p_a", "name": "a"}"""), obj("""{"id": "p_df", "name": "df"}"""))
        val cards = linkedMapOf(
            "p_a" to mutableListOf(card("c_a1", "p_a", "b_a"), card("c_a2", "p_a", "b_a", owner = "d_pc")),
            "p_df" to mutableListOf(card("c_e1", "p_df", "b_e"), card("c_n1", "p_df", "b_n", "review"), card("c_x", "p_df", "b_other")),
        )
        val chats = mutableListOf(card("c_chat", "p_a", null, null, "d_here", "scope" to "chat"))
        /** set: the next `project list` waits for [release] after counting down [listing] */
        @Volatile var hold = false
        val listing = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun set(pid: String, i: Int, vararg fields: Pair<String, Any?>) {
            cards.getValue(pid)[i] = cards.getValue(pid)[i].updated(*fields)
        }

        override fun run(args: List<String>, timeout: Duration): JsonElement? {
            calls += args
            return when (args.take(2)) {
                listOf("status", "--format") -> obj("""{"health": {"status": "ok"}}""")
                listOf("project", "list") -> {
                    if (hold) {
                        hold = false
                        listing.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                    JsonObject(mapOf("projects" to JsonArray(projects)))
                }
                listOf("board", "list") -> JsonObject(mapOf("boards" to JsonArray(listOf("p_a" to "b_a", "p_df" to "b_e", "p_df" to "b_n", "p_df" to "b_i").map { (p, b) -> obj("""{"id": "$b", "name": "$b", "projectId": "$p"}""") })))
                listOf("chat", "list") -> JsonArray(chats.toList())
                listOf("card", "list") -> JsonArray(cards.getValue(args[args.indexOf("--project") + 1]).take(args[args.indexOf("--limit") + 1].toInt()))
                listOf("card", "show") -> {
                    val c = (cards.values.flatten() + chats).firstOrNull { it.field("id") == args[2] }
                        ?: throw CliError("rpc error: code = NotFound desc = card \"${args[2]}\": not found")
                    if (c.field("owner_daemon_id") != "d_here") throw CliError("conversation belongs to another machine; target its owner: ${c.field("owner_daemon_id")}")
                    shown(c)
                }
                else -> throw IllegalStateException("unexpected $args")
            }
        }

        fun kinds(): List<String> = calls.map { it.take(2).joinToString(" ") }.also { calls.clear() }
    }

    private val cli = Cli()
    private val home = kotlin.io.path.createTempDirectory("board-test").toFile().apply {
        File(this, "runtime").mkdirs()
        File(this, "runtime/daemon.json").writeText("""{"daemonId": "d_here", "enrolled": true}""")
    }
    private val board = Board(cli, home, addon = false).apply {
        dreamfall.seed(mapOf("p.df_0123456789" to pipe))
        pollFast()
        cli.kinds()
    }

    private fun cards() = board.raw().objs("cards").associateBy { it.field("id") }

    private fun ids(key: String = "cards") = board.snapshot().second.objs(key).map { it.field("id") }

    // ------------------------------------------------------------------ polls

    @Test
    fun aFullPollListsADreamfallProjectWholeAndFeedsItsStageBoards() {
        board.refresh()
        board.pollFast()
        val lists = cli.calls.filter { it.take(2) == listOf("card", "list") }
        assertEquals(mapOf("p_a" to "200", "p_df" to "2000"), lists.associate { it[it.indexOf("--project") + 1] to it[it.indexOf("--limit") + 1] })
        assertEquals(listOf("board list", "card list", "card list", "chat list", "project list", "status --format"), cli.kinds().sorted())
        assertEquals(listOf("c_e1"), board.dreamfall.cardsOf("b_e")!!.map { it.field("id") })
        assertEquals(listOf("c_n1"), board.dreamfall.lane("b_n", "review")!!.map { it.field("id") })
        assertFalse("b_other" in board.dreamfall.heldBoards(), "not a stage board")
    }

    @Test
    fun theStateKeepsTheCardLimitOfAWholeListedProject() {
        cli.cards.getValue("p_df") += (0 until Board.CARD_LIMIT + 50).map { card("c_d%03d".format(it), "p_df", "b_e") }
        board.refresh()
        board.pollFast()
        assertEquals(Board.CARD_LIMIT, board.raw().objs("cards").count { it.field("project_id") == "p_df" })
        assertEquals(Board.CARD_LIMIT + 51, board.dreamfall.cardsOf("b_e")!!.size, "the stage board gets all of them")
    }

    @Test
    fun aChangeOfAnOwnCardIsOneCardShow() {
        cli.set("p_a", 0, "lane" to "running")
        board.refresh(ids = listOf("c_a1"))
        assertTrue(board.cheap())
        val listed = board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())
        assertFalse(listed)
        assertEquals("running", cards().getValue("c_a1").field("lane"))
        assertEquals(setOf("c_a1", "c_a2", "c_e1", "c_n1", "c_x"), cards().keys)
    }

    @Test
    fun aChangeOfAnotherMachinesCardListsItsProjectOnly() {
        cli.set("p_a", 1, "title" to "renamed on the PC")
        board.refresh(ids = listOf("c_a2"))
        assertFalse(board.cheap())
        assertTrue(board.pollFast())
        assertEquals(listOf("card list"), cli.kinds())
        assertEquals("renamed on the PC", cards().getValue("c_a2").field("title"))
    }

    @Test
    fun aNewCardIsShownAndReachesDreamfall() {
        cli.cards.getValue("p_df") += card("c_e2", "p_df", "b_e")
        board.refresh(ids = listOf("c_e2"))
        board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())
        assertTrue("c_e2" in cards())
        assertEquals(listOf("c_e1", "c_e2"), board.dreamfall.cardsOf("b_e")!!.map { it.field("id") }.sorted())
    }

    @Test
    fun aNewCardOfAnotherMachineListsEverything() {
        cli.cards.getValue("p_a") += card("c_pc", "p_a", "b_a", owner = "d_pc")
        board.refresh(ids = listOf("c_pc"))
        board.pollFast()
        assertTrue("project list" in cli.kinds())
        assertTrue("c_pc" in cards())
    }

    @Test
    fun archivedAndDeletedCardsLeaveTheStateAndDreamfall() {
        cli.set("p_df", 0, "archived" to true)
        cli.cards.getValue("p_a").removeAt(0)
        board.patch("c_e1", "archived" to true)
        board.refresh(ids = listOf("c_a1"))
        board.pollFast()
        assertEquals(listOf("card show", "card show"), cli.kinds())
        assertFalse("c_e1" in cards())
        assertFalse("c_a1" in cards())
        assertEquals(emptyList(), board.dreamfall.cardsOf("b_e"))
        assertEquals(emptySet(), board.pendingPatches(), "the re-read covered the patch")
    }

    @Test
    fun aPatchStaysUntilAPollReadItsCard() {
        board.patch("c_a1", "lane" to "done")   // e.g. `card move` answered, the daemon not yet
        board.wantOnly(setOf("c_e1"))            // a poll that re-reads another card only
        board.pollFast()
        assertTrue("c_a1" in board.pendingPatches())
        assertEquals("done", cards().getValue("c_a1").field("lane"))
        cli.set("p_a", 0, "lane" to "done")
        board.refresh(ids = listOf("c_a1"))
        board.pollFast()
        assertFalse("c_a1" in board.pendingPatches())
    }

    @Test
    fun tooManyChangesOrAnOldFullPollListEverything() {
        board.refresh(ids = (0..Board.SHOW_MAX).map { "c_n$it" })
        board.pollFast()
        assertTrue("project list" in cli.kinds())
        board.ageFullPoll(Board.IDLE_POLL_MS + 1000)
        board.refresh(ids = listOf("c_a1"))
        board.pollFast()
        assertTrue("project list" in cli.kinds())
    }

    @Test
    fun aChatChange() {
        cli.chats[0] = cli.chats[0].updated("title" to "new chat title")
        board.refresh(ids = listOf("c_chat"))
        board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())
        val chat = board.raw().objs("chats").single()
        assertEquals("new chat title", chat.field("title"))
        assertEquals("chat", chat.field("kind"))
    }

    // ------------------------------------------------------------------ cards created here

    /** What the create handler puts into the state: the `card create` answer through normCard. */
    private fun created(id: String, kind: String = "card", runtime: String? = null): JsonObject {
        val raw = obj(
            """{"id": "$id", "title": "$id", "projectId": "p_a", "boardId": ${if (kind == "card") "\"b_a\"" else "null"},
                "lane": ${if (kind == "card") "\"running\"" else "null"}, "ownerDaemonId": "d_here", "runtime": "idle", "scope": "${if (kind == "card") "board" else "chat"}"}""",
        )
        return Board.normCard(raw, kind).let { if (runtime != null) it.updated("runtime" to runtime) else it }
    }

    @Test
    fun aNewCardIsShownAtOnceWithoutWaitingForAPoll() {
        val rev = board.rev
        board.add(created("c_new", runtime = "running"))
        assertEquals("c_new", ids().first())
        assertTrue(board.rev > rev)
        assertEquals(emptyList(), cli.kinds(), "no CLI call before the page has it")
        assertFalse("c_new" in ids("chats"))
    }

    @Test
    fun theNextPollReadsOnlyTheNewCard() {
        cli.cards.getValue("p_a") += card("c_new", "p_a", "b_a", "running", "d_here", "title" to "Daemon's title")
        board.add(created("c_new", runtime = "running"))
        assertTrue(board.cheap())
        board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())
        assertEquals("Daemon's title", board.snapshot().second.objs("cards").first { it.field("id") == "c_new" }.field("title"))
        assertEquals(emptySet(), board.pendingAdded())
    }

    @Test
    fun aPollThatStartedBeforeKeepsIt() {
        board.refresh()
        cli.hold = true
        val poll = Thread.ofVirtual().start { board.pollFast() }
        assertTrue(cli.listing.await(5, TimeUnit.SECONDS))   // the daemon answered before the create
        board.add(created("c_new"))
        cli.release.countDown()
        poll.join(5000)
        assertTrue("c_new" in ids())
        assertTrue("c_new" in board.pendingAdded())
    }

    @Test
    fun aLaterPollThatDidNotReadItKeepsIt() {
        board.add(created("c_new"))
        cli.set("p_a", 0, "lane" to "review")
        board.wantOnly(setOf("c_a1"))   // the re-read of c_new is still to come
        board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())
        assertTrue("c_new" in ids())
        assertTrue("c_new" in board.pendingAdded())
    }

    @Test
    fun goneOnceALaterPollReadItAndTheDaemonHasNoSuchCard() {
        board.add(created("c_new"))
        board.pollFast()   // `card show c_new`: not found (e.g. deleted meanwhile)
        assertFalse("c_new" in ids())
        assertEquals(emptySet(), board.pendingAdded())
    }

    @Test
    fun aChatGoesToTheChatsAndNothingIsShownTwice() {
        board.add(created("c_chat2", "chat", "running"))
        assertEquals("c_chat2", ids("chats").first())
        assertFalse("c_chat2" in ids())
        board.add(created("c_a1", runtime = "running"))
        assertEquals(1, ids().count { it == "c_a1" })
    }

    @Test
    fun patchesStillWaitForTheirCard() {
        board.add(created("c_new"))
        board.patch("c_a1", "lane" to "done")
        board.pollFast()
        assertEquals("todo", board.snapshot().second.objs("cards").first { it.field("id") == "c_a1" }.field("lane"), "read from the unchanged daemon: the patch ended")
        assertFalse("c_a1" in board.pendingPatches())
    }

    @Test
    fun theStateCarriesTheQuestionsAndDreamfall() {
        val (_, state) = board.snapshot()
        assertEquals(JsonArray(emptyList()), state["questions"])
        assertEquals(listOf("df_0123456789"), state.obj("dreamfall")!!.objs("pipelines").map { it.field("id") })
        assertEquals(false, state["addon"].truthy())
        assertNull(state["mail"], "Dieter Mail served the classic page only")
    }

    // ------------------------------------------------------------------ change frames

    private fun rec(id: String, value: String, kind: String = "item") =
        obj("""{"kind": "$kind", "id": "$id", "versions": [{"valueJson": "${Base64.getEncoder().encodeToString(value.toByteArray())}"}]}""")

    private fun frame(vararg pairs: Pair<String, Any?>) = JsonObject(pairs.associate { (k, v) -> k to json(v) })

    @Test
    fun ownedCardTokenAndTimeUpdatesAreQuiet() {
        val w = ChangeWatch.Seen()
        val own = obj("""{"id": "c_1", "workspace": {"state": "ready"}, "tokenUsage": {"totalTokens": "1"}, "updatedAt": "t1"}""")
        assertEquals(false to setOf("c_1"), w.classify(frame("ownedCards" to listOf(own))))
        assertEquals(false to emptySet(), w.classify(frame("ownedCards" to listOf(own.updated("tokenUsage" to obj("""{"totalTokens": "2"}"""), "updatedAt" to "t2")))))
        assertEquals(false to setOf("c_1"), w.classify(frame("ownedCards" to listOf(own.updated("workspace" to obj("""{"state": "dirty"}"""))))))
    }

    @Test
    fun aSummarysActivityTimeIsQuiet() {
        val w = ChangeWatch.Seen()
        w.classify(frame("records" to listOf(rec("c_1.summary", """{"runtime": "running", "lastActivityAt": "t1"}"""))))
        assertEquals(false to emptySet(), w.classify(frame("records" to listOf(rec("c_1.summary", """{"runtime": "running", "lastActivityAt": "t2"}""")))))
        assertEquals(false to setOf("c_1"), w.classify(frame("records" to listOf(rec("c_1.summary", """{"runtime": "idle", "lastActivityAt": "t3"}""")))))
    }

    @Test
    fun cardRecordsNameTheCardStructureListsEverything() {
        val w = ChangeWatch.Seen()
        assertEquals(false to setOf("c_2"), w.classify(frame("records" to listOf(rec("c_2.placement", """{"lane": "review"}""")))))
        assertEquals(true to emptySet(), w.classify(frame("records" to listOf(rec("b_1.name", "\"Main\"", "board")))))
        assertEquals(true to emptySet(), w.classify(frame("records" to listOf(rec("p_1.name", "\"x\"", "project")))))
        assertEquals(true to emptySet(), w.classify(frame("resetRecords" to true)))
        // the Dreamfall records (kv) and schedules are not on the board
        assertEquals(false to emptySet(), w.classify(frame("records" to listOf(rec("c.c_1", """{"stage": "enumeration"}""", "kv.dreamfall"), rec("sch_1", "{}", "schedule")))))
    }

    @Test
    fun checkoutsAndActivityStatus() {
        val w = ChangeWatch.Seen()
        val co = obj("""{"id": "co_1", "projectId": "p_1", "path": "/x"}""")
        assertEquals(true to emptySet(), w.classify(frame("ownedCheckouts" to listOf(co))))
        assertEquals(false to emptySet(), w.classify(frame("ownedCheckouts" to listOf(co))))
        assertEquals(false to setOf("c_3"), w.classify(frame("activities" to listOf(obj("""{"cardId": "c_3", "status": "running"}""")))))
        assertEquals(false to emptySet(), w.classify(frame("activities" to listOf(obj("""{"cardId": "c_3", "status": "running", "messages": [1]}""")))))
    }

    @Test
    fun aListedAndAShownCardAgree() {
        val listed = Board.normCard(obj("""{"id": "c_1", "response_seq": 5, "token_usage": {"input_tokens": 3, "output_tokens": 4, "total_tokens": 7}}"""))
        val show = Board.normCard(obj("""{"id": "c_1", "responseSeq": "5", "tokenUsage": {"inputTokens": "3", "outputTokens": "4", "totalTokens": "7"}}"""))
        assertEquals(obj("""{"inputTokens": 3, "outputTokens": 4, "totalTokens": 7}"""), listed["tokens"])
        assertEquals(listed, show)
        assertEquals(JsonNull, Board.normCard(obj("""{"id": "c_2"}"""))["tokens"])
        assertEquals("(ohne Titel)", Board.normCard(obj("""{"id": "c_2"}""")).field("title"))
    }

    // ------------------------------------------------------------------ idle CPU & caching optimizations

    @Test
    fun pollSlowCachesHarnessListUntilTtlOrInvalidation() {
        var nowMs = 1_000_000L
        var cpu = 10.0
        var harnessVersion = 1
        var failHarness = false
        val slowCli = object : Dieter {
            val calls = CopyOnWriteArrayList<List<String>>()
            override fun run(args: List<String>, timeout: Duration): JsonElement? {
                calls += args
                return when (args.take(2)) {
                    listOf("status", "--format") -> obj("""{"health": {"status": "ok"}}""")
                    listOf("project", "list") -> obj("""{"projects": []}""")
                    listOf("board", "list") -> obj("""{"boards": []}""")
                    listOf("chat", "list") -> JsonArray(emptyList())
                    listOf("machine", "info") -> obj("""{"hostname": "pi", "cpuUsagePercent": $cpu, "collectedAt": "t$nowMs"}""")
                    listOf("quota", "list") -> obj("""{"groups": []}""")
                    listOf("machine", "list") -> obj("""{"daemons": [{"id": "d_here", "name": "pi", "online": true}]}""")
                    listOf("harness", "list") -> {
                        if (failHarness) throw CliError("dieter harness list: timeout")
                        obj("""{"harnesses": [{"id": "antigravity", "name": "Antigravity v$harnessVersion", "defaultModel": "m1", "models": [{"id": "m1", "name": "Model $harnessVersion"}]}]}""")
                    }
                    else -> throw IllegalStateException("unexpected $args")
                }
            }
            fun harnessCalls() = calls.count { it.take(2) == listOf("harness", "list") }
        }
        val b = Board(slowCli, home, addon = false, now = { nowMs })
        b.pollFast()
        b.pollSlow()
        assertEquals(1, slowCli.harnessCalls(), "initial slow poll fetches harnesses")
        assertEquals("Antigravity v1", b.snapshot().second.objs("harnesses").single().field("name"))

        // 60 s later: slow poll refreshes machine/quota/machines, NOT harness list
        nowMs += 60_000L
        cpu = 12.5
        harnessVersion = 2
        b.pollSlow()
        assertEquals(1, slowCli.harnessCalls(), "harness list is cached across 60 s slow polls")
        assertEquals("12.5", b.snapshot().second.obj("machine")!!.field("cpu_percent"))
        assertEquals("Antigravity v1", b.snapshot().second.objs("harnesses").single().field("name"))

        // After HARNESS_TTL_MS: periodic refresh runs once
        nowMs += Board.HARNESS_TTL_MS
        b.pollSlow()
        assertEquals(2, slowCli.harnessCalls(), "harness list refreshes after TTL")
        assertEquals("Antigravity v2", b.snapshot().second.objs("harnesses").single().field("name"))

        // Explicit invalidation (e.g. auth change / daemon restart) refreshes on next slow poll
        harnessVersion = 3
        b.forgetHarnesses()
        nowMs += 1_000L
        b.pollSlow()
        assertEquals(3, slowCli.harnessCalls(), "forgetHarnesses triggers reload")
        assertEquals("Antigravity v3", b.snapshot().second.objs("harnesses").single().field("name"))

        // Explicit refreshHarnesses = true refreshes immediately
        harnessVersion = 4
        b.pollSlow(refreshHarnesses = true)
        assertEquals(4, slowCli.harnessCalls(), "refreshHarnesses=true forces reload")
        assertEquals("Antigravity v4", b.snapshot().second.objs("harnesses").single().field("name"))

        // Periodic TTL failure keeps cached catalog and backs off instead of retrying every 60 s
        nowMs += Board.HARNESS_TTL_MS
        failHarness = true
        b.pollSlow()
        assertEquals(5, slowCli.harnessCalls())
        assertEquals("Antigravity v4", b.snapshot().second.objs("harnesses").single().field("name"), "cached catalog survives transient failure")
        nowMs += 60_000L
        b.pollSlow()
        assertEquals(5, slowCli.harnessCalls(), "failed refresh backs off instead of retrying every 60 s")
        nowMs += Board.HARNESS_RETRY_MS
        failHarness = false
        harnessVersion = 5
        b.pollSlow()
        assertEquals(6, slowCli.harnessCalls(), "retries after HARNESS_RETRY_MS")
        assertEquals("Antigravity v5", b.snapshot().second.objs("harnesses").single().field("name"))
    }

    @Test
    fun emptyProjectsSkipCardListWhenNoCachedCardsExist() {
        var projectListPayload = obj(
            """{"projects": [
                {"id": "p_has", "name": "has", "boardCount": 1, "cardCount": 1},
                {"id": "p_zero_explicit", "name": "zero-explicit", "boardCount": 1, "cardCount": 0},
                {"id": "p_zero_proto", "name": "zero-proto", "boardCount": 1}
            ]}""",
        )
        var statusPayload = obj("""{"health": {"status": "ok"}, "cards": 1}""")
        val cardsByProject = linkedMapOf(
            "p_has" to mutableListOf(card("c_1", "p_has", "b_1")),
            "p_zero_explicit" to mutableListOf(),
            "p_zero_proto" to mutableListOf(),
        )
        val emptyCli = object : Dieter {
            val listedProjects = CopyOnWriteArrayList<String>()
            override fun run(args: List<String>, timeout: Duration): JsonElement? =
                when (args.take(2)) {
                    listOf("status", "--format") -> statusPayload
                    listOf("project", "list") -> projectListPayload
                    listOf("board", "list") -> obj("""{"boards": [{"id": "b_1", "name": "Main", "projectId": "p_has"}]}""")
                    listOf("chat", "list") -> JsonArray(emptyList())
                    listOf("card", "list") -> {
                        val pid = args[args.indexOf("--project") + 1]
                        listedProjects += pid
                        JsonArray(cardsByProject.getValue(pid).toList())
                    }
                    else -> throw IllegalStateException("unexpected $args")
                }
        }
        val b = Board(emptyCli, home, addon = false)
        b.pollFast()
        assertEquals(listOf("p_has"), emptyCli.listedProjects.toList(), "only non-empty projects run card list")
        assertEquals(listOf("c_1"), b.raw().objs("cards").map { it.field("id") })

        // Once p_zero_explicit gains a card, card list runs for it
        emptyCli.listedProjects.clear()
        cardsByProject.getValue("p_zero_explicit") += card("c_2", "p_zero_explicit", "b_2")
        projectListPayload = obj(
            """{"projects": [
                {"id": "p_has", "name": "has", "boardCount": 1, "cardCount": 1},
                {"id": "p_zero_explicit", "name": "zero-explicit", "boardCount": 1, "cardCount": 1},
                {"id": "p_zero_proto", "name": "zero-proto", "boardCount": 1}
            ]}""",
        )
        statusPayload = obj("""{"health": {"status": "ok"}, "cards": 2}""")
        b.refresh()
        b.pollFast()
        assertEquals(setOf("p_has", "p_zero_explicit"), emptyCli.listedProjects.toSet())
        assertEquals(setOf("c_1", "c_2"), b.raw().objs("cards").map { it.field("id") }.toSet())

        // When p_zero_explicit drops back to 0 cards while we still cache c_2, list it once to clear cached cards, then skip thereafter
        emptyCli.listedProjects.clear()
        cardsByProject.getValue("p_zero_explicit").clear()
        projectListPayload = obj(
            """{"projects": [
                {"id": "p_has", "name": "has", "boardCount": 1, "cardCount": 1},
                {"id": "p_zero_explicit", "name": "zero-explicit", "boardCount": 1},
                {"id": "p_zero_proto", "name": "zero-proto", "boardCount": 1}
            ]}""",
        )
        statusPayload = obj("""{"health": {"status": "ok"}, "cards": 1}""")
        b.refresh()
        b.pollFast()
        assertEquals(setOf("p_has", "p_zero_explicit"), emptyCli.listedProjects.toSet(), "lists once to clear cached card")
        assertEquals(listOf("c_1"), b.raw().objs("cards").map { it.field("id") })

        emptyCli.listedProjects.clear()
        b.refresh()
        b.pollFast()
        assertEquals(listOf("p_has"), emptyCli.listedProjects.toList(), "skipped again once cached cards are empty")

        // All projects empty (all cardCount omitted in proto3 JSON, status cards == 0): 0 card list calls
        emptyCli.listedProjects.clear()
        cardsByProject.getValue("p_has").clear()
        projectListPayload = obj(
            """{"projects": [
                {"id": "p_has", "name": "has", "boardCount": 1},
                {"id": "p_zero_proto", "name": "zero-proto", "boardCount": 1}
            ]}""",
        )
        statusPayload = obj("""{"health": {"status": "ok"}, "cards": 0}""")
        b.refresh()
        b.pollFast() // clears p_has cached card
        emptyCli.listedProjects.clear()
        b.refresh()
        b.pollFast()
        assertEquals(emptyList(), emptyCli.listedProjects.toList(), "zero card list calls when all projects are empty")
    }

    @Test
    fun idleFullPollIntervalIsLongerThanActiveInterval() {
        assertTrue(Board.IDLE_POLL_MS > Board.ACTIVE_POLL_MS, "idle full-poll interval should exceed active interval")
        assertFalse(board.hasRunning())
        assertEquals(Board.IDLE_POLL_MS, board.fullPollIntervalMs())

        // Idle: aging past ACTIVE_POLL_MS (but below IDLE_POLL_MS) still uses cheap card show
        board.ageFullPoll(Board.ACTIVE_POLL_MS + 1_000)
        board.refresh(ids = listOf("c_a1"))
        assertTrue(board.cheap(), "still cheap while idle below IDLE_POLL_MS")
        board.pollFast()
        assertEquals(listOf("card show"), cli.kinds())

        // Active: with a running card, aging past ACTIVE_POLL_MS triggers a full poll
        board.patch("c_a1", "runtime" to "running")
        assertTrue(board.hasRunning())
        assertEquals(Board.ACTIVE_POLL_MS, board.fullPollIntervalMs())
        cli.kinds()
        board.pollFast() // reconcile patch via card show
        cli.kinds()
        cli.set("p_a", 0, "runtime" to "running")
        board.refresh(ids = listOf("c_a1"))
        board.pollFast()
        cli.kinds()
        assertTrue(board.hasRunning())
        board.ageFullPoll(Board.ACTIVE_POLL_MS + 1_000)
        board.refresh(ids = listOf("c_a1"))
        assertFalse(board.cheap(), "active card requires full poll after ACTIVE_POLL_MS")
        board.pollFast()
        assertTrue("project list" in cli.kinds())
    }

    @Test
    fun snapshotAndDreamfallDecorateReuseObjectsWhenUnchanged() {
        var nowMs = 1_000_000L
        var cpu = 11.0
        val slowCli = object : Dieter {
            override fun run(args: List<String>, timeout: Duration): JsonElement? =
                when (args.take(2)) {
                    listOf("status", "--format") -> obj("""{"health": {"status": "ok"}}""")
                    listOf("project", "list") -> obj("""{"projects": [{"id": "p_df", "name": "df", "boardCount": 1, "cardCount": 1}]}""")
                    listOf("board", "list") -> obj("""{"boards": [{"id": "b_e", "name": "Enum", "projectId": "p_df"}]}""")
                    listOf("chat", "list") -> JsonArray(emptyList())
                    listOf("card", "list") -> JsonArray(listOf(card("c_e1", "p_df", "b_e")))
                    listOf("machine", "info") -> obj("""{"hostname": "pi", "cpuUsagePercent": $cpu, "collectedAt": "t$nowMs"}""")
                    listOf("quota", "list") -> obj("""{"groups": []}""")
                    listOf("machine", "list") -> obj("""{"daemons": [{"id": "d_here", "name": "pi", "online": true}]}""")
                    listOf("harness", "list") -> obj("""{"harnesses": [{"id": "mock", "name": "Mock", "models": []}]}""")
                    else -> throw IllegalStateException("unexpected $args")
                }
        }
        val b = Board(slowCli, home, addon = false, now = { nowMs })
        b.dreamfall.seed(mapOf("p.df_0123456789" to pipe))
        b.pollFast()
        b.pollSlow()

        val (r1, s1) = b.snapshot()
        val (r2, s2) = b.snapshot()
        assertEquals(r1, r2)
        assertSame(s1, s2, "repeated snapshot() without changes reuses cached JsonObject")

        // Slow poll changing only machine stats reuses decorated cards, dreamfall and stageCards
        nowMs += 60_000L
        cpu = 22.0
        b.pollSlow()
        val (_, s3) = b.snapshot()
        assertNotSame(s1, s3)
        assertEquals("22.0", s3.obj("machine")!!.field("cpu_percent"))
        assertSame(s1["cards"], s3["cards"], "decorated cards reused when cards did not change")
        assertSame(s1["dreamfall"], s3["dreamfall"], "dreamfall view reused when dreamfall did not change")
        assertSame(b.dreamfall.cachedStageCards(s1), b.dreamfall.cachedStageCards(s3), "stageCards reused")

        // Dreamfall mutation invalidates the cache
        b.dreamfall.putLocal("c.c_e1", obj("""{"stage": "enumeration", "category": "Energy"}"""))
        val (_, s4) = b.snapshot()
        assertNotSame(s3["dreamfall"], s4["dreamfall"])
        assertEquals("Energy", s4.obj("dreamfall")!!.obj("records")!!.obj("c_e1")!!.field("category"))
    }
}
