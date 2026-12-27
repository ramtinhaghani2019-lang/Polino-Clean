package com.polino.app.data

/** Visual progress only; exact completion never depends on Float rounding. */
internal fun goalProgressFraction(saved: Long, target: Long): Float =
    boundedMoneyRatio(saved.exact(), target.exact())

internal fun goalsOverallFraction(goals: List<GoalEntity>): Float =
    boundedMoneyRatio(goals.sumExact { it.savedAmount.coerceAtLeast(0) }, goals.sumExact { it.target })

internal fun isGoalCompleted(goal: GoalEntity): Boolean =
    goal.target > 0L && goal.savedAmount >= goal.target
