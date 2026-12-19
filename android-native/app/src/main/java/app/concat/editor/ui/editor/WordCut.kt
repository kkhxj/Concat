// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

/**
 * The arithmetic of 按词裁剪·多段 (12-19), on its own so it can be *run*: what a person keeps
 * is a list of stretches in the file's own seconds, and the engine's `cutOut` takes what is
 * thrown away. This is that flip, plus the trip from the file's seconds to the lane's.
 *
 * Nothing here knows about Android - no resources, no context, no engine - which is why
 * `tools/android_ci/wordcut_gate.sh` can compile this one file and check it against hand-worked
 * cases instead of trusting a reading of it.
 */

/** @param kept the stretches that survive, in the order they are said, file seconds
 *  @param gaps their complement inside the clip's window, file seconds - what `cutOut` eats
 *  @param onLane the same gaps in seconds along the timeline
 *  @param many true when more than one stretch survives: one is the old single 按这个裁
 *  @param doingSomething false when nothing would change (the window already is the pick) */
data class CutPlan(
    val kept: List<Pair<Double, Double>>,
    val gaps: List<Pair<Double, Double>>,
    val onLane: List<Pair<Double, Double>>,
    val many: Boolean,
    val doingSomething: Boolean,
)

/**
 * [sourceStart]..[sourceStart] + [clipDuration] × [rate] is the stretch of the file this clip
 * reads, laid on the lane from [clipStart] on; [keep] is what a person circled in the file's
 * seconds, in any order.
 *
 * Picks outside that window are held to it rather than answered by widening it - the window is
 * the clip's, and reaching past it would shove the clip in front. A pick shorter than
 * [minKeep] is a slip of a tap; two picks within [join] of each other are one thought, and a
 * list that shows what the cut really does is a list worth trusting.
 */
fun planCut(
    clipStart: Double,
    sourceStart: Double,
    clipDuration: Double,
    rate: Double,
    keep: List<Pair<Double, Double>>,
    minKeep: Double = 0.05,
    join: Double = 0.02,
): CutPlan {
    val speed = rate.coerceAtLeast(1e-6)
    val from0 = sourceStart.coerceAtLeast(0.0)
    val to0 = from0 + clipDuration.coerceAtLeast(0.0) * speed
    val clamped = keep
        .map { it.first.coerceIn(from0, to0) to it.second.coerceIn(from0, to0) }
        .filter { it.second - it.first >= minKeep }
        .sortedBy { it.first }
    val merged = ArrayList<Pair<Double, Double>>(clamped.size)
    for (span in clamped) {
        val last = merged.lastOrNull()
        if (last != null && span.first - last.second < join) {
            merged[merged.size - 1] = last.first to maxOf(last.second, span.second)
        } else {
            merged += span
        }
    }
    val gaps = ArrayList<Pair<Double, Double>>(merged.size + 1)
    var cursor = from0
    for (span in merged) {
        if (span.first - cursor > 1e-4) gaps += cursor to span.first
        cursor = maxOf(cursor, span.second)
    }
    if (to0 - cursor > 1e-4) gaps += cursor to to0
    return CutPlan(
        kept = merged,
        gaps = gaps,
        // 引擎的口径（model/timing.rs:135「Content tick c is source tick src_in + c * speed」）：
        // 文件的秒 = 时间轴的秒 × 倍速 ⇒ 回到时间轴要**除**，12-19 早先抄成乘，倍速≠1 就错位。
        onLane = gaps.map {
            (clipStart + (it.first - from0) / speed) to (clipStart + (it.second - from0) / speed)
        },
        many = merged.size > 1,
        doingSomething = gaps.isNotEmpty() && merged.isNotEmpty(),
    )
}
