package com.devingo.app

/**
 * The live-activity summary for one session (C7), folded from a
 * [TranscriptModel] on the Default dispatcher inside ConnectionManager's
 * status combine — everything the notification card needs beyond
 * [TranscriptModel.runningDetail], so [deriveLiveStatus] and the
 * ACTION_UPDATE extras mapping stay mechanical. Pure data + pure
 * function: no message-list scans land on the main thread.
 */
internal data class LiveSummary(
    /** Current action — the latest active tool's title, else 思考中/回复中, else null. */
    val action: String? = null,
    /** Work items in the live turn — the card's "第 N 步". */
    val steps: Int = 0,
    /** Distinct files the live turn's tool diffs touched (C4). */
    val filesChanged: Int = 0,
    /** Net added/removed lines of the live turn (C4 merged diff stats). */
    val added: Int = 0,
    val removed: Int = 0,
    /** Plan progress — done entries of [planTotal] from the last plan item. */
    val planDone: Int = 0,
    val planTotal: Int = 0,
    /** Content of the plan's current entry (first in_progress, else first pending). */
    val planCurrent: String? = null,
    /** Prompts parked behind the running turn — the card's "排队 N". */
    val queued: Int = 0,
    /** First line of the live turn's last Kind.Error — the Failed card's reason. */
    val errorSummary: String? = null,
) {
    companion object {
        val EMPTY = LiveSummary()
    }
}

/** PlanEntry status is done when it reads completed/done (same rule as PlanCard). */
private fun planDone(status: String?): Boolean =
    status?.contains("complete", ignoreCase = true) == true ||
        status?.contains("done", ignoreCase = true) == true

/**
 * Fold [model]'s last turn plus the last plan item into a [LiveSummary].
 * Only reads precomputed model fields — turn stats arrive via C4, the
 * active-tool check via C5's [ChatItem.isActiveTool]; the plan progress
 * comes straight off the last Kind.Plan item's planEntries (no PlanDock
 * dependency). [queued] is the store's parked-prompt count.
 */
internal fun liveSummaryOf(model: TranscriptModel, queued: Int): LiveSummary {
    val lastTurn = model.turnByKey.values.lastOrNull()
    val lastBody = lastTurn?.body.orEmpty()
    // Same activity rule as runningDetail, minus its " · N 步" suffix.
    val action = lastBody
        .lastOrNull { it.isActiveTool() }
        ?.text?.takeIf { it.isNotBlank() }
        ?: when (lastBody.lastOrNull { !it.transport }?.kind) {
            Kind.Thought -> "思考中"
            Kind.Agent -> "回复中"
            else -> null
        }
    val plan = model.itemById.values
        .lastOrNull { it.kind == Kind.Plan }
        ?.planEntries.orEmpty()
    val planCurrent = plan.firstOrNull { it.status == "in_progress" }
        ?: plan.firstOrNull { !planDone(it.status) }
    val errorSummary = lastBody
        .lastOrNull { it.kind == Kind.Error }
        ?.text?.lineSequence()?.firstOrNull()
        ?.take(80)
    return LiveSummary(
        action = action,
        steps = lastTurn?.work?.size ?: 0,
        filesChanged = lastTurn?.filesChanged ?: 0,
        added = lastTurn?.diffStats?.first ?: 0,
        removed = lastTurn?.diffStats?.second ?: 0,
        planDone = plan.count { planDone(it.status) },
        planTotal = plan.size,
        planCurrent = planCurrent?.content,
        queued = queued,
        errorSummary = errorSummary,
    )
}
