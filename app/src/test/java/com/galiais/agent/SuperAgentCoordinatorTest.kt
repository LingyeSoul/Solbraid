package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SuperAgentCoordinatorTest {
    private class Host : SuperAgentHost {
        override val settingsState = MutableStateFlow(SettingsState(trustedProjects = setOf("/repo"), maxParallelWorkers = 2))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override var hubAvailable = true
        val saved = linkedMapOf<String, JSONObject>()
        val calls = mutableListOf<String>()
        val created = mutableListOf<Pair<ConversationKey, CreateOptions>>()
        val runs = linkedMapOf<ConversationKey, CompletableDeferred<String>>()
        var preparation: CompletableDeferred<Unit>? = null
        var diffGate: CompletableDeferred<Unit>? = null
        var preparing = 0
        var maxPreparing = 0
        var failDelete = false
        var failEffort = false
        var failDiff = false
        var mergeOk = true
        var cleanupPending = false
        var probeResponse: JSONObject = jsonOf(
            "isRepo" to true,
            "hasHead" to true,
            "canIsolate" to true,
            "dirty" to false,
            "dirtyCount" to 0,
            "branch" to "main",
            "repoRoot" to "/repo",
            "reason" to "",
        )
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method
            return when (method) {
                "worktree/probe" -> probeResponse
                "tickets/list" -> jsonOf("tickets" to JSONArray(saved.values.toList()))
                "tickets/save" -> { val t = params.getJSONObject("ticket"); saved[t.getString("id")] = t; jsonOf("ok" to true) }
                "tickets/delete" -> { if (failDelete) error("disk failure"); saved.remove(params.getString("ticketId")); jsonOf("ok" to true) }
                "worktree/prepare" -> {
                    preparing++; maxPreparing = maxOf(maxPreparing, preparing)
                    try {
                        preparation?.await()
                        val id = params.getString("ticketId")
                        jsonOf("isolated" to true, "repoRoot" to "/repo", "worktreePath" to "/managed/$id",
                            "targetCwd" to "/managed/$id", "branch" to "ticket-$id", "baseBranch" to "main", "baseCommit" to "base")
                    } finally { preparing-- }
                }
                "worktree/diff", "workspace/diff" -> {
                    diffGate?.await()
                    if (failDiff) error("diff unavailable")
                    jsonOf("diff" to "@@ -1 +1 @@\n-old\n+new\n", "files" to JSONArray(listOf("file.txt")), "added" to 1, "removed" to 1)
                }
                "worktree/merge" -> jsonOf("ok" to mergeOk, "cleanupPending" to cleanupPending, "message" to if (mergeOk) "merged" else "conflict")
                "worktree/discard" -> jsonOf("ok" to true)
                else -> error("Unexpected RPC $method")
            }
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey {
            val key = ConversationKey(engine, "child-${created.size}")
            created += key to options
            conversations.value += key to ConversationState(ConversationSummary(key, "", "", cwd, 0), loaded = true)
            return key
        }
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            val deferred = CompletableDeferred<String>()
            runs[key] = deferred
            conversations.value += key to conversations.value.getValue(key).copy(running = true)
            return try { deferred.await() } finally { conversations.value += key to conversations.value.getValue(key).copy(running = false) }
        }
        override suspend fun interrupt(key: ConversationKey) { calls += "interrupt:${key.engine.id}"; runs[key]?.completeExceptionally(IllegalStateException("interrupted")) }
        override suspend fun setEffort(key: ConversationKey, effort: String) { if (failEffort) error("unsupported effort") }
        override fun title(key: ConversationKey, title: String) { }
        override fun trust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects + cwd) }
        override fun untrust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects - cwd) }
        override fun notify(message: String) { }
        override fun warn(message: String, error: Exception) { }
    }
    private suspend fun scenario(test: suspend (Host, SuperAgentCoordinator) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = Host()
        val coordinator = SuperAgentCoordinator(host, scope)
        try { coordinator.loadPersisted(); test(host, coordinator) } finally { scope.cancel() }
    }
    private fun SuperAgentCoordinator.ticket(id: String) = tickets.value.single { it.id == id }

    @Test fun allThreeEnginesCompleteUsingTheirOwnRoutingAndFreshResults() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig(engineId, "provider-$engineId", "model-$engineId", "high")))
                val t = c.dispatchTicket(engineId, "Implement fixture", "/repo")
                val child = c.ticket(t.id).childConversation!!
                assertEquals(engineId, child.engine.id)
                assertEquals("provider-$engineId", h.created.last().second.providerId)
                assertEquals("model-$engineId", h.created.last().second.model)
                assertFalse(h.created.last().second.allowDelegation)
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                h.runs.getValue(child).complete("$engineId completed")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertEquals("$engineId completed", c.ticket(t.id).summary)
                assertEquals(listOf("file.txt"), c.ticket(t.id).filesChanged)
                assertTrue(c.mergeTicket(t.id).first)
                assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun queueRespectsSlotsAndSerializesWorktreePreparation() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val tickets = (1..4).map { c.dispatchTicket("$it", "task", "/repo") }
            assertEquals(1, h.preparing)
            assertEquals(0, h.created.size)
            gate.complete(Unit)
            assertEquals(1, h.maxPreparing)
            assertEquals(2, h.created.size)
            assertEquals(2, c.tickets.value.count { it.stage == TicketStage.QUEUED })
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 3)
            assertEquals(3, h.created.size)
            h.runs.values.first().complete("done")
            assertEquals(4, h.created.size)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(tickets.first().id).stage)
        }
    }

    @Test fun approvalsCancelAndRetryKeepTheSameChildAndIsolation() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                val t = c.dispatchTicket("test", "task", "/repo", engineOverride = EngineKind.of(engineId))
                val child = c.ticket(t.id).childConversation!!
                h.requests.value = listOf(PendingRequest.CommandApproval(child.engine, "approval", child, "test", "/repo", null))
                assertEquals(TicketStage.AWAITING_ANSWER, c.ticket(t.id).stage)
                h.requests.value = emptyList()
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                assertTrue(c.cancelTicket(t.id).first)
                assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
                val creates = h.created.size
                c.retryTicket(t.id, "retry instruction")
                assertEquals(creates, h.created.size)
                assertEquals(child, c.ticket(t.id).childConversation)
                h.runs.getValue(child).complete("retry complete")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertTrue(c.discardTicket(t.id).first)
                assertEquals(TicketStage.DISCARDED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun nonIsolatedTicketsReadWorkspaceDiffAndNeverRemoveTheWorkspace() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("direct", "task", "/repo", isolatedWorktree = false)
            h.runs.values.single().complete("done")
            assertTrue("workspace/diff" in h.calls)
            assertNull(c.ticket(t.id).diffWarning)
            assertTrue(c.discardTicket(t.id).first)
            assertFalse("worktree/prepare" in h.calls)
            assertFalse("worktree/discard" in h.calls)
        }
    }

    @Test fun deletionFailureIsRetryableAndDoesNotSuppressFuturePersistence() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("test", "task", "/repo")
            h.runs.values.single().complete("done")
            h.failDelete = true
            assertFalse(c.removeTicket(t.id).first)
            assertNotNull(c.ticket(t.id).error)
            assertTrue(h.saved.containsKey(t.id))
            h.failDelete = false
            assertTrue(c.removeTicket(t.id).first)
            assertTrue(c.tickets.value.isEmpty())
            assertFalse(h.saved.containsKey(t.id))
        }
    }

    @Test fun effortFailureRetainsTheCreatedChildForRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig("codex", effort = "invalid")))
            h.failEffort = true
            val t = c.dispatchTicket("test", "task", "/repo")
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).childConversation)
            h.failEffort = false
            c.retryTicket(t.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
        }
    }

    @Test fun restoreMarksEveryUnfinishedExecutionBlocked() {
        for (stage in listOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
            val original = WorkTicket("id", "title", "task", repoCwd = "/repo", stage = stage)
            val restored = WorkTicket.fromJson(original.toJson())
            assertEquals(TicketStage.BLOCKED_FAILED, restored.stage)
            assertNotNull(restored.error)
        }
    }

    @Test fun emptyTurnCannotReturnThePreviousTasksAnswer() {
        val items = listOf(TimelineItem.UserMessage("u1", "old"), TimelineItem.AgentMessage("a1", "old reply"), TimelineItem.UserMessage("u2", "new"))
        assertEquals("", latestTaskReply(items))
        assertEquals("new reply", latestTaskReply(items + TimelineItem.AgentMessage("a2", "new reply")))
    }

    @Test fun defaultOfficialAndRoutingGroupProvidersSurvivePersistenceAndDispatch() = runBlocking {
        scenario { h, c ->
            for (provider in listOf(null, "", "group:fixture")) {
                val route = RoleRouteConfig.fromJson(RoleRouteConfig("codex", providerId = provider).toJson(), "codex")
                assertEquals(provider, route.providerId)
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to route))
                val t = c.dispatchTicket("routing", "task", "/repo")
                assertEquals(provider, h.created.last().second.providerId)
                assertEquals(provider, WorkTicket.fromJson(c.ticket(t.id).toJson()).providerId)
                h.runs.values.last().complete("done")
            }
        }
    }

    @Test fun cancellingDuringPreparationRetainsOwnershipAndNeverStartsAChild() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val t = c.dispatchTicket("prepare", "task", "/repo")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            assertFalse(stopped.isCompleted)
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).isolated)
            assertEquals("/managed/${t.id}", c.ticket(t.id).worktreePath)
            assertTrue(h.created.isEmpty())
            assertTrue(c.discardTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
        }
    }

    @Test fun cancellingWhileReadingDiffCannotPublishSuccessfulCompletion() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("diff", "task", "/repo")
            val gate = CompletableDeferred<Unit>(); h.diffGate = gate
            h.runs.values.single().complete("done")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
        }
    }

    @Test fun runtimeResetBlocksRunningAndQueuedTicketsUntilExplicitRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 1)
            val first = c.dispatchTicket("running", "task", "/repo")
            val queued = c.dispatchTicket("queued", "task", "/repo")
            c.resetActiveJobs()
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
            c.loadPersisted()
            assertEquals(1, h.created.size)
            c.retryTicket(first.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("resumed")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
        }
    }

    @Test fun claudeTrustIsCheckedAgainAfterWorktreePreparation() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(trustedProjects = emptySet())
            val untrusted = c.dispatchTicket("untrusted", "task", "/repo", engineOverride = EngineKind.CLAUDE)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertFalse("worktree/prepare" in h.calls)
            h.trust("/repo")
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            c.retryTicket(untrusted.id)
            h.untrust("/repo")
            gate.complete(Unit)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertTrue(c.ticket(untrusted.id).isolated)
            assertTrue(h.created.isEmpty())
        }
    }

    @Test fun diffFailureAndMergeConflictKeepReviewRecoverableAndCleanupCanRetry() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("review", "task", "/repo")
            h.failDiff = true
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).diffWarning)
            h.failDiff = false
            assertNull(c.refreshTicketDiff(t.id)?.diffWarning)
            h.mergeOk = false
            assertFalse(c.mergeTicket(t.id).first)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            h.mergeOk = true; h.cleanupPending = true
            assertTrue(c.mergeTicket(t.id).first)
            assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).cleanupPending)
            assertTrue(c.removeTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
            assertTrue(c.tickets.value.isEmpty())
        }
    }

    @Test fun orchestrationPlanAndReviewVerdictParsersHandleJsonAndFallbacks() {
        val fenced = """
            分析完成，建议如下：
            ```json
            {
              "summary": "拆分为后端与测试两个任务",
              "tasks": [
                {"title": "实现接口", "task": "新增登录接口并校参", "role": "worker", "dependsOn": null},
                {"title": "补齐单测", "task": "验证登录与失败分支", "role": "worker", "dependsOn": 0}
              ]
            }
            ```
        """.trimIndent()
        val (summary, tasks) = parseOrchestrationPlan(fenced, "登录功能")
        assertEquals("拆分为后端与测试两个任务", summary)
        assertEquals(2, tasks.size)
        assertNull(tasks[0].dependsOnIndex)
        assertEquals(0, tasks[1].dependsOnIndex)

        val bullets = """
            1. **数据层改造**：补充持久化字段与校验
            2. **界面联调**：接入新接口并展示状态
        """.trimIndent()
        val (_, bulletTasks) = parseOrchestrationPlan(bullets, "改造")
        assertEquals(2, bulletTasks.size)
        assertEquals("数据层改造", bulletTasks[0].title)

        val (vApprove, sApprove) = parseReviewVerdict("VERDICT: APPROVE\n- 逻辑清晰\n- 边界已覆盖")
        assertEquals(WorkTicket.REVIEW_APPROVED, vApprove)
        assertTrue(sApprove.contains("逻辑清晰"))

        val (vChanges, sChanges) = parseReviewVerdict("VERDICT: CHANGES_REQUESTED\n- 缺少空指针保护")
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, vChanges)
        assertTrue(sChanges.contains("空指针保护"))
    }

    @Test fun orchestratorPlanDependencyOrderAndAutoReviewReviseLoopWorkEndToEnd() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(
                maxParallelWorkers = 3,
                roleRoutes = mapOf(
                    RoleRouteConfig.ROLE_ORCHESTRATOR to RoleRouteConfig("codex"),
                    RoleRouteConfig.ROLE_WORKER to RoleRouteConfig("claude"),
                    RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("antigravity"),
                ),
            )
            c.planGoal("完成登录与单测", "/repo")
            assertTrue(c.planning.value.running)
            val plannerConv = h.created.last().first
            assertEquals("codex", plannerConv.engine.id)
            h.runs.getValue(plannerConv).complete(
                """{"summary":"两步完成","tasks":[{"title":"实现","task":"写实现","role":"worker","dependsOn":null},{"title":"测试","task":"写单测","role":"worker","dependsOn":0}]}""",
            )
            val plan = c.planning.value.plan
            assertNotNull(plan)
            assertEquals(2, plan!!.tasks.size)

            val created = c.dispatchPlannedBatch("/repo", plan.tasks, isolatedWorktree = true, autoReview = true)
            assertEquals(2, created.size)
            val firstId = created[0].id
            val secondId = created[1].id
            assertEquals(TicketStage.WORKING, c.ticket(firstId).stage)
            // 第二个工单依赖第一个工单，必须等待第一个工单完成后才启动
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)
            assertEquals(firstId, c.ticket(secondId).dependsOnTicketId)

            val firstWorker = c.ticket(firstId).childConversation!!
            assertEquals("claude", firstWorker.engine.id)
            h.runs.getValue(firstWorker).complete("实现完毕")

            // 第一个工单进入待验收，自动触发 antigravity 只读审查；
            // 因第二个工单为隔离模式且依赖第一个工单，必须保持 QUEUED 直到第一个工单真正 MERGED 到主分支！
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(firstId).stage)
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)
            assertEquals(WorkTicket.REVIEW_RUNNING, c.ticket(firstId).reviewStatus)
            val reviewerEntry = h.created.last()
            val reviewerConv = c.ticket(firstId).reviewerConversation!!
            assertEquals("antigravity", reviewerConv.engine.id)
            assertEquals("plan", reviewerEntry.second.permissionMode)

            // 审查员要求返工
            h.runs.getValue(reviewerConv).complete("VERDICT: CHANGES_REQUESTED\n- 补充超时处理")
            assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, c.ticket(firstId).reviewStatus)
            assertTrue(c.ticket(firstId).reviewSummary!!.contains("补充超时处理"))

            // 持久化往返校验（含 reviewerRouteKey）
            val restored = WorkTicket.fromJson(c.ticket(firstId).toJson())
            assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, restored.reviewStatus)
            assertEquals(reviewerConv, restored.reviewerConversation)
            assertTrue(restored.autoReview)

            // 未合并前置工单仍有排队中的下游依赖，拒绝直接删除
            val (removeBlockedOk, _) = c.removeTicket(firstId)
            assertFalse(removeBlockedOk)

            // 按审查意见在原工作区原会话发起返工
            val createsBeforeRevise = h.created.size
            val (revOk, _) = c.reviseTicket(firstId, "补充超时处理")
            assertTrue(revOk)
            assertEquals(TicketStage.WORKING, c.ticket(firstId).stage)
            assertNull(c.ticket(firstId).reviewStatus)
            assertTrue(c.ticket(firstId).pendingFollowUp?.contains("补充超时处理") == true)
            assertEquals(createsBeforeRevise, h.created.size)
            assertEquals(firstWorker, c.ticket(firstId).childConversation)

            // 返工完成后再次自动审查并通过，随后合并才释放第二个隔离工单开始执行
            h.runs.getValue(firstWorker).complete("已补充超时处理")
            assertNull(c.ticket(firstId).pendingFollowUp)
            assertEquals(WorkTicket.REVIEW_RUNNING, c.ticket(firstId).reviewStatus)
            h.runs.getValue(reviewerConv).complete("VERDICT: APPROVE\n- 已修复")
            assertEquals(WorkTicket.REVIEW_APPROVED, c.ticket(firstId).reviewStatus)
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)

            assertTrue(c.mergeTicket(firstId, squash = false).first)
            assertEquals(TicketStage.MERGED, c.ticket(firstId).stage)
            assertEquals(TicketStage.WORKING, c.ticket(secondId).stage)
            val (cleared, failed) = c.clearFinishedTickets()
            assertEquals(1, cleared)
            assertEquals(0, failed)
            assertFalse(c.tickets.value.any { it.id == firstId })
        }
    }

    @Test fun reviewFixesGuardPlanCwdDisabledDepsVerdictsAndReviewerSwitch() = runBlocking {
        // P1-14: DISAPPROVED / NOT APPROVED 绝不能误判为 REVIEW_APPROVED
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("""{"verdict":"DISAPPROVED","summary":"需修改"}""").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("VERDICT: NOT APPROVED\n存在严重缺陷").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("NOT APPROVED: 缺少校验").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("DISAPPROVED\n需要返工").first)
        assertEquals(WorkTicket.REVIEW_APPROVED, parseReviewVerdict("""{"verdict":"APPROVE","summary":"OK"}""").first)

        // P1-13: pendingFollowUp 持久化往返
        val ticketWithFollowUp = WorkTicket(id = "t1", title = "T", task = "orig", repoCwd = "/repo", pendingFollowUp = "修复边界")
        assertEquals("修复边界", WorkTicket.fromJson(ticketWithFollowUp.toJson()).pendingFollowUp)

        scenario { h, c ->
            // P1-10: probe 超时返回 unknown 不应误标 isolationDefinitelyUnsupported
            h.probeResponse = jsonOf("status" to "unknown", "isRepo" to false, "canIsolate" to false, "reason" to "探测超时")
            val unknownProbe = c.probeWorkspace("/repo")
            assertEquals(WorkspaceGitProbe.STATUS_UNKNOWN, unknownProbe.probeStatus)
            assertFalse(unknownProbe.isolationDefinitelyUnsupported)

            // P0-2 & P1-12: 规划器使用只读沙箱，跨目录派发方案必须被拒绝
            h.settingsState.value = h.settingsState.value.copy(
                roleRoutes = mapOf(
                    RoleRouteConfig.ROLE_ORCHESTRATOR to RoleRouteConfig("codex"),
                    RoleRouteConfig.ROLE_WORKER to RoleRouteConfig("codex"),
                    RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("codex"),
                ),
            )
            c.planGoal("测试只读规划", "/repo")
            val plannerEntry = h.created.last()
            assertEquals("read-only", plannerEntry.second.sandboxMode)
            assertEquals("plan", plannerEntry.second.collaborationMode)
            h.runs.getValue(plannerEntry.first).complete(
                """{"summary":"两步","tasks":[{"title":"前置","task":"A","role":"worker","dependsOn":null},{"title":"后置","task":"B","role":"worker","dependsOn":0}]}""",
            )
            val plan = c.planning.value.plan!!
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchPlannedBatch("/other-repo", plan.tasks)
            }
            // P1-9: 禁用前置任务时禁止静默丢弃下游依赖
            val disabledFirst = listOf(plan.tasks[0].copy(enabled = false), plan.tasks[1])
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchPlannedBatch("/repo", disabledFirst)
            }

            // P1-11: 切换审查员引擎后必须重建新引擎会话，不能复用旧引擎会话
            val t = c.dispatchTicket("rev-switch", "do work", "/repo", isolatedWorktree = false)
            h.runs.getValue(c.ticket(t.id).childConversation!!).complete("done")
            val reviewJob1 = c.launchReviewJob(t.id)!!
            val firstReviewer = c.ticket(t.id).reviewerConversation!!
            assertEquals("codex", firstReviewer.engine.id)
            assertEquals("read-only", h.created.last().second.sandboxMode)
            h.runs.getValue(firstReviewer).complete("VERDICT: COMMENT\n初审完成")
            reviewJob1.join()

            h.settingsState.value = h.settingsState.value.copy(
                roleRoutes = h.settingsState.value.roleRoutes + (RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("antigravity")),
            )
            val reviewJob2 = c.launchReviewJob(t.id)!!
            val secondReviewer = c.ticket(t.id).reviewerConversation!!
            assertEquals("antigravity", secondReviewer.engine.id)
            assertNotEquals(firstReviewer, secondReviewer)
            assertEquals("plan", h.created.last().second.permissionMode)
            h.runs.getValue(secondReviewer).complete("VERDICT: APPROVE\n复审通过")
            reviewJob2.join()
            assertEquals(WorkTicket.REVIEW_APPROVED, c.ticket(t.id).reviewStatus)
        }
    }

    @Test fun claudeCloneRespectsTrustAndWorkspaceProbeReportsState() = runBlocking {
        scenario { h, c ->
            h.probeResponse = jsonOf(
                "isRepo" to false,
                "hasHead" to false,
                "canIsolate" to false,
                "dirty" to false,
                "dirtyCount" to 0,
                "branch" to "",
                "repoRoot" to "",
                "reason" to "非 Git 仓库，将直接在当前目录执行",
            )
            val probe = c.probeWorkspace("/tmp/plain")
            assertFalse(probe.isRepo)
            assertFalse(probe.canIsolate)
            assertTrue(probe.reason.contains("非 Git"))

            AgentCatalog.setClonedProfiles(listOf(AgentProfile(id = "cl_dev01", baseEngineId = "claude", name = "Claude Dev")))
            try {
                h.settingsState.value = h.settingsState.value.copy(trustedProjects = emptySet())
                val claudeClone = EngineKind.of("cl_dev01")
                assertTrue(claudeClone.isClaudeFamily)
                val blocked = c.dispatchTicket("clone-trust", "task", "/repo", engineOverride = claudeClone)
                assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(blocked.id).stage)
                assertFalse("worktree/prepare" in h.calls)
            } finally {
                AgentCatalog.setClonedProfiles(emptyList())
            }
        }
    }

    @Test fun agyGrantRulesParserExtractsBucketsAndGrantsV2WithoutNullLeaks() {
        val raw = JSONObject(
            """
            {
              "permissions": {
                "allow": ["Bash(git status)", "null", ""],
                "read": ["/home/agent/workspace/**"]
              },
              "grantsV2": [
                {"tool": "run_command", "pattern": "npm test"},
                "mcp:filesystem:read"
              ],
              "grantFingerprints": [
                "fp_001",
                "fp_002"
              ]
            }
            """.trimIndent(),
        )
        val rules = parseAgyGrantRules(raw)
        assertEquals(4, rules.size)
        assertEquals("allow", rules[0].bucket)
        assertEquals("Bash(git status)", rules[0].rule)
        assertEquals("run_command", rules[2].label)
        assertEquals("npm test", rules[2].detail)
        assertEquals("fp_001", rules[2].fingerprint)
        assertEquals(0, rules[2].grantV2Index)
        assertEquals("fp_002", rules[3].fingerprint)
        assertEquals(1, rules[3].grantV2Index)
    }
}
