package com.devingo.app

import com.devingo.app.acp.PermissionOption

/**
 * Snapshot of what the persistent session notification should say for ONE
 * session. Derived per SessionStore in ConnectionManager's store watcher;
 * [SessionService] renders it — alone as the single-session card, or as the
 * hero/rows of the aggregate when several sessions are live. Pure data +
 * mapper so the mapping stays testable and off the UI thread.
 */
data class LiveStatus(
    val state: State,
    val title: String,
    val detail: String,
    /** Turn start for the chronometer; 0 when no turn has run this launch. */
    val startedAtMillis: Long,
    /** Whether the liveUpdates pref asked for promotion (snapshot at push time). */
    val promoteOngoing: Boolean = false,
    /** Labels for the notification's permission actions. */
    val allowLabel: String = "允许",
    val denyLabel: String = "拒绝",
    /**
     * The session this status describes — its 允许/拒绝 actions must resolve
     * THIS session's pending request even if the user has since switched.
     */
    val sessionId: String? = null,
    /**
     * Identity of the pending request the lock-screen actions answer —
     * the wire requestKey plus its toolCallId cross-check, so a stale
     * PendingIntent can never resolve a different request by accident.
     */
    val permissionRequestId: Long = 0,
    val permissionToolCallId: String? = null,
    /**
     * Pending approvals across every live session. >1 swaps the 允许/拒绝
     * actions for a "N 个审批" count — tapping then opens the app instead.
     */
    val pendingCount: Int = 0,
    // ---- T6.3 live-activity fields (LiveSummary → card layers) -------------
    /** Current action ("编辑 X.vue" / 思考中 / 回复中) — the Working card body. */
    val action: String? = null,
    /** Work items in the live turn — "第 N 步". */
    val steps: Int = 0,
    /** Distinct files the live turn's tool diffs touched. */
    val filesChanged: Int = 0,
    /** Net added/removed lines of the live turn. */
    val added: Int = 0,
    val removed: Int = 0,
    /** Plan progress — the segmented ProgressStyle + "3/7" chip. */
    val planDone: Int = 0,
    val planTotal: Int = 0,
    /** Content of the plan's current entry. */
    val planCurrent: String? = null,
    /** Prompts parked behind the turn — the subText's "排队 N". */
    val queued: Int = 0,
    /** First line of the turn's last error — the Failed card's reason. */
    val errorSummary: String? = null,
    /** Turn duration at the Done/Failed edge — the Failed card's "用时" subText. */
    val finishedElapsedMs: Long = 0,
) {
    enum class State { Working, NeedsPermission, NeedsInput, Idle, Reconnecting, Done, Failed }
}

/**
 * Maps the live UI state onto a [LiveStatus]. Priority: a pending permission
 * beats everything (the user must act), then a pending elicitation (A7.2 —
 * also needs-user), then reconnect, then a running turn, then idle.
 * [summary] is the precomputed fold of the transcript model (C7) so this
 * never scans the message list; [runningDetail] stays for the capsule's
 * legacy "action · N 步" wording.
 */
internal fun deriveLiveStatus(
    ui: UiState,
    runningDetail: String?,
    summary: LiveSummary,
    pendingPermission: PendingPermission?,
    pendingElicitation: PendingElicitation?,
    turnStartedAtMillis: Long,
    /** Set by the caller for a few minutes after a turn ends: Done or Failed. */
    finished: LiveStatus.State? = null,
    /** Turn duration when [finished] is set — the Done/Failed card shows 用时. */
    finishedElapsedMs: Long = 0,
    /** Pending approvals across all sessions (ConnectionManager.total). */
    pendingCount: Int = 0,
): LiveStatus {
    val title = ui.sessionTitle?.takeIf { it.isNotBlank() }
        ?: ui.agentTitle?.takeIf { it.isNotBlank() }
        ?: "DevinGo"

    pendingPermission?.let { p ->
        val toolTitle = p.toolCall.title?.takeIf { it.isNotBlank() }
            ?: p.toolCall.kind?.takeIf { it.isNotBlank() }
            ?: "权限请求"
        val allowOpt = p.options.firstOrNull { it.kind == "allow_once" }
        val denyOpt = p.options.firstOrNull { it.kind == "reject_once" }
            ?: p.options.firstOrNull { it.kind == "reject_always" }
        return LiveStatus(
            state = LiveStatus.State.NeedsPermission,
            title = title,
            detail = toolTitle,
            startedAtMillis = turnStartedAtMillis,
            allowLabel = allowOpt?.let(::permissionOptionLabel) ?: "允许",
            denyLabel = denyOpt?.let(::permissionOptionLabel) ?: "拒绝",
            sessionId = ui.sessionId,
            permissionRequestId = p.requestId,
            permissionToolCallId = p.toolCall.toolCallId,
            pendingCount = pendingCount,
            steps = summary.steps,
            queued = summary.queued,
        )
    }

    pendingElicitation?.let {
        return LiveStatus(
            state = LiveStatus.State.NeedsInput,
            title = title,
            detail = it.message.lineSequence().firstOrNull()
                ?.takeIf { line -> line.isNotBlank() }
                ?: "Devin 有问题需要你回答",
            startedAtMillis = turnStartedAtMillis,
            sessionId = ui.sessionId,
            pendingCount = pendingCount,
            steps = summary.steps,
            queued = summary.queued,
        )
    }

    if (ui.reconnecting) {
        return LiveStatus(
            state = LiveStatus.State.Reconnecting,
            title = title,
            detail = "正在重连…",
            startedAtMillis = turnStartedAtMillis,
            sessionId = ui.sessionId,
        )
    }

    if (ui.running) {
        return LiveStatus(
            state = LiveStatus.State.Working,
            title = title,
            detail = summary.action ?: "思考中",
            startedAtMillis = turnStartedAtMillis,
            sessionId = ui.sessionId,
            action = summary.action,
            steps = summary.steps,
            filesChanged = summary.filesChanged,
            added = summary.added,
            removed = summary.removed,
            planDone = summary.planDone,
            planTotal = summary.planTotal,
            planCurrent = summary.planCurrent,
            queued = summary.queued,
        )
    }

    finished?.let {
        // Same m:ss the capsule's ticker showed while it ran.
        val elapsed = finishedElapsedMs / 1000
        val elapsedText = "${elapsed / 60}:${(elapsed % 60).toString().padStart(2, '0')}"
        val detail = if (it == LiveStatus.State.Failed) {
            summary.errorSummary?.let { s -> "失败：$s" } ?: "失败"
        } else {
            listOfNotNull(
                "已完成",
                if (elapsed > 0) "用时 $elapsedText" else null,
                if (summary.filesChanged > 0) {
                    "${summary.filesChanged} 个文件 +${summary.added} −${summary.removed}"
                } else {
                    null
                },
            ).joinToString(" · ")
        }
        return LiveStatus(
            state = it,
            title = title,
            detail = detail,
            startedAtMillis = turnStartedAtMillis,
            sessionId = ui.sessionId,
            filesChanged = summary.filesChanged,
            added = summary.added,
            removed = summary.removed,
            errorSummary = summary.errorSummary,
            finishedElapsedMs = finishedElapsedMs,
        )
    }

    return LiveStatus(
        state = LiveStatus.State.Idle,
        title = title,
        detail = "等待指令",
        startedAtMillis = turnStartedAtMillis,
        sessionId = ui.sessionId,
    )
}

/** Chinese label for a permission option, mapped from its ACP kind. */
fun permissionOptionLabel(opt: PermissionOption): String = when (opt.kind) {
    "allow_once" -> "允许"
    "reject_once" -> "拒绝"
    "reject_always" -> "始终拒绝"
    "allow_always" -> "始终允许"
    else -> opt.name
}
