package com.mhrgl.aipbx.util

import com.mhrgl.aipbx.model.AgentStatusResponse

/**
 * Presentation and payload entry for a selectable call-center break / pause reason.
 * [value] is the canonical raw identifier expected by `POST /api/mobile/agent.php`,
 * while [label] is the localized display text shown in the UI.
 */
data class ResolvedPauseOption(
    val value: String,
    val label: String,
    val icon: String
) {
    fun displayText(): String = if (icon.isNotEmpty()) "$icon $label" else label
}

/**
 * Pure resolver for localized call-center pause reasons with full backwards
 * compatibility for AiPBX <= 1.85.x servers that only return `pause_reason`,
 * `reasons`, and `reason_icons`.
 */
object AgentPauseReasons {
    const val DEFAULT_FALLBACK_REASON = "Break"

    fun resolveActivePauseLabel(
        res: AgentStatusResponse,
        fallbackLabel: String = DEFAULT_FALLBACK_REASON
    ): String {
        res.pauseReasonLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        val rawReason = res.pauseReason?.trim()?.takeIf { it.isNotEmpty() } ?: return fallbackLabel
        val options = res.reasonOptions.orEmpty()

        val exactMatch = options.firstOrNull { it.value?.trim() == rawReason }
        val matched = exactMatch ?: options.firstOrNull {
            it.value?.trim()?.equals(rawReason, ignoreCase = true) == true
        }
        matched?.label?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        return rawReason
    }

    fun resolveOptions(
        res: AgentStatusResponse,
        fallbackValue: String = DEFAULT_FALLBACK_REASON
    ): List<ResolvedPauseOption> {
        val iconsByRaw = res.reasonIcons.orEmpty()

        val structured = res.reasonOptions.orEmpty().mapNotNull { opt ->
            val value = opt.value?.trim().orEmpty()
            if (value.isEmpty()) return@mapNotNull null
            val label = opt.label?.trim().orEmpty().ifEmpty { value }
            val icon = opt.icon?.trim().orEmpty().ifEmpty { iconsByRaw[value]?.trim().orEmpty() }
            ResolvedPauseOption(value = value, label = label, icon = icon)
        }
        if (structured.isNotEmpty()) {
            return structured
        }

        val legacy = res.reasons.orEmpty().mapNotNull { raw ->
            val value = raw.trim()
            if (value.isEmpty()) return@mapNotNull null
            val icon = iconsByRaw[value]?.trim().orEmpty()
            ResolvedPauseOption(value = value, label = value, icon = icon)
        }
        if (legacy.isNotEmpty()) {
            return legacy
        }

        return listOf(
            ResolvedPauseOption(
                value = fallbackValue,
                label = fallbackValue,
                icon = iconsByRaw[fallbackValue]?.trim().orEmpty()
            )
        )
    }
}
