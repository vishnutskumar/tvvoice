package local.tvvoice

import java.util.Locale
import kotlin.math.roundToLong

internal enum class WakeSensitivity(val id: String, val displayName: String, val subtitle: String) {
    SENSITIVE("sensitive", "Sensitive", "Higher recall for soft, accented, or far-field voices"),
    BALANCED("balanced", "Balanced", "Calibrated default for living rooms and TV playback"),
    STRICT("strict", "Strict", "Fewer interruptions in loud rooms or busy playback");

    companion object {
        fun fromId(raw: String?): WakeSensitivity = when (raw?.trim()?.lowercase()) {
            "sensitive" -> SENSITIVE
            "strict" -> STRICT
            else -> BALANCED
        }
    }
}

/**
 * Pure Kotlin (zero Android framework dependency) Single-Source-of-Truth wake decision policy.
 * Executed identically by both Android [VoskWakeDetector] and the JVM replay E2E test harness.
 */
internal class WakeDecisionPolicy {
    data class WordToken(val word: String, val startSec: Double, val endSec: Double, val conf: Double)

    data class Decision(val accepted: Boolean, val reason: String, val endSec: Double)

    private var partialHits: Int = 0
    private var sawStablePartial: Boolean = false
    private var lastHeyEndSample: Long = -1L
    private var lastHeyConf: Double = 0.0

    fun reset() {
        partialHits = 0
        sawStablePartial = false
        lastHeyEndSample = -1L
        lastHeyConf = 0.0
    }

    /** Clears in-flight partial confirmation counters while preserving any staged split-"hey". */
    fun clearPartialState() {
        partialHits = 0
        sawStablePartial = false
    }

    /**
     * Evaluates a partial text update. Returns true when "hey tv" has been stable for
     * [PARTIAL_CONFIRM_BLOCKS] consecutive frames and should trigger lattice verification.
     */
    fun onPartial(partialText: String?): Boolean {
        val trimmed = partialText?.trim().orEmpty()
        if (endsWithWake(trimmed)) {
            partialHits++
            if (partialHits >= PARTIAL_CONFIRM_BLOCKS) {
                partialHits = 0
                sawStablePartial = true
                return true
            }
            if (partialHits >= 2) {
                sawStablePartial = true
            }
            return false
        }
        // Clear stale partial evidence immediately when hypothesis changes away from "hey tv".
        partialHits = 0
        sawStablePartial = false
        return false
    }

    fun consumeStablePartialFlag(): Boolean {
        val stable = sawStablePartial
        partialHits = 0
        sawStablePartial = false
        return stable
    }

    /**
     * Evaluates word-level lattice tokens against acoustic timing and confidence bounds.
     * [voskZeroSample] maps Vosk's cumulative timestamps onto the absolute capture timeline.
     * When [playbackActive] is true (standard Android AudioManager.isMusicActive), stricter
     * confidence thresholds apply and split/MBR fallbacks are disabled to prevent TV dialogue
     * from falsely pausing playback.
     */
    fun evaluateFinal(
        words: List<WordToken>?,
        voskZeroSample: Long,
        hadStablePartial: Boolean,
        playbackActive: Boolean = false,
        sensitivity: WakeSensitivity = WakeSensitivity.BALANCED
    ): Decision {
        if (words.isNullOrEmpty()) {
            return Decision(accepted = false, reason = "empty", endSec = -1.0)
        }

        val minHeyConf = when {
            playbackActive && sensitivity == WakeSensitivity.STRICT -> 0.80
            playbackActive && sensitivity == WakeSensitivity.SENSITIVE -> 0.62
            playbackActive -> 0.72
            sensitivity == WakeSensitivity.STRICT -> 0.50
            sensitivity == WakeSensitivity.SENSITIVE -> 0.30
            else -> 0.35
        }
        val minTvConf = when {
            playbackActive && sensitivity == WakeSensitivity.STRICT -> 0.92
            playbackActive && sensitivity == WakeSensitivity.SENSITIVE -> 0.82
            playbackActive -> 0.88
            sensitivity == WakeSensitivity.STRICT -> 0.68
            sensitivity == WakeSensitivity.SENSITIVE -> 0.45
            else -> 0.55
        }
        val minSumConf = when {
            playbackActive && sensitivity == WakeSensitivity.STRICT -> 1.75
            playbackActive && sensitivity == WakeSensitivity.SENSITIVE -> 1.50
            playbackActive -> 1.65
            sensitivity == WakeSensitivity.STRICT -> 1.25
            sensitivity == WakeSensitivity.SENSITIVE -> 1.10
            else -> 1.15
        }

        for (i in 0 until words.size - 1) {
            val hey = words[i]
            val tv = words[i + 1]
            if (hey.word != "hey" || tv.word != "tv") continue
            val heyDur = hey.endSec - hey.startSec
            val tvDur = tv.endSec - tv.startSec
            val gap = tv.startSec - hey.endSec
            lastHeyEndSample = -1L

            if (playbackActive) {
                // Reject TV dialogue streams like "[unk] [unk] [unk] hey tv" or mid-sentence
                // utterances where continuous speech immediately precedes "hey" without a pause.
                val precedingUnks = (0 until i).count { words[it].word == "[unk]" }
                val prevGap = if (i > 0) hey.startSec - words[i - 1].endSec else Double.POSITIVE_INFINITY
                if (precedingUnks >= 2 || (i > 0 && prevGap < 0.20) || heyDur < 0.12) {
                    return Decision(
                        accepted = false,
                        reason = String.format(
                            Locale.US,
                            "rejected-playback-dialogue(unks=%d,prevGap=%.2f,heyDur=%.2f,conf=%.2f/%.2f)",
                            precedingUnks,
                            if (prevGap.isFinite()) prevGap else -1.0,
                            heyDur,
                            hey.conf,
                            tv.conf
                        ),
                        endSec = -1.0
                    )
                }
            }

            // In quiet rooms (no playback), allow high-confidence "hey" + slightly softer "tv"
            // (e.g. conf=1.00/0.48) when total confidence is strong.
            val strongQuietHeyOverride =
                !playbackActive &&
                    sensitivity != WakeSensitivity.STRICT &&
                    hey.conf >= 0.90 &&
                    tv.conf >= 0.45 &&
                    (hey.conf + tv.conf) >= 1.35

            return if (tvDur in 0.15..1.2 && gap in -0.05..0.55 &&
                (
                    (hey.conf >= minHeyConf && tv.conf >= minTvConf && (hey.conf + tv.conf) >= minSumConf) ||
                        strongQuietHeyOverride
                    )
            ) {
                Decision(accepted = true, reason = "hey-tv", endSec = tv.endSec)
            } else {
                Decision(
                    accepted = false,
                    reason = String.format(
                        Locale.US,
                        "rejected-hey-tv(dur=%.2f,gap=%.2f,conf=%.2f/%.2f,pb=%b)",
                        tvDur,
                        gap,
                        hey.conf,
                        tv.conf,
                        playbackActive
                    ),
                    endSec = -1.0
                )
            }
        }

        if (playbackActive) {
            lastHeyEndSample = -1L
            return Decision(accepted = false, reason = "playback-strict-other", endSec = -1.0)
        }

        // MBR-rescored "[unk] tv" immediately following a confirmed 300 ms "hey tv" partial.
        if (hadStablePartial) {
            for (i in 0 until words.size - 1) {
                val prev = words[i]
                val tv = words[i + 1]
                if (prev.word != "[unk]" || tv.word != "tv") continue
                val tvDur = tv.endSec - tv.startSec
                val gap = tv.startSec - prev.endSec
                if (tvDur in 0.15..1.2 && gap in -0.05..0.35 && tv.conf >= 0.85) {
                    lastHeyEndSample = -1L
                    return Decision(accepted = true, reason = "mbr-unk-tv", endSec = tv.endSec)
                }
            }
        }

        // Acoustic-sample-indexed split phrase ("hey" then short pause then "tv").
        val last = words[words.size - 1]
        if (last.word == "hey" && last.conf >= 0.45) {
            lastHeyEndSample = voskZeroSample + (last.endSec * 16000.0).roundToLong()
            lastHeyConf = last.conf
            return Decision(accepted = false, reason = "staged-hey", endSec = -1.0)
        }
        if (last.word == "tv" && lastHeyEndSample >= 0L) {
            val tvStartSample = voskZeroSample + (last.startSec * 16000.0).roundToLong()
            val sampleGap = tvStartSample - lastHeyEndSample
            val tvDur = last.endSec - last.startSec
            val prevHeyConf = lastHeyConf
            lastHeyEndSample = -1L
            return if (sampleGap in -800L..SPLIT_WINDOW_SAMPLES &&
                tvDur in 0.15..1.2 &&
                last.conf >= 0.70 && (prevHeyConf + last.conf) >= 1.20
            ) {
                Decision(accepted = true, reason = "split-hey-tv", endSec = last.endSec)
            } else {
                Decision(accepted = false, reason = "rejected-split", endSec = -1.0)
            }
        }
        lastHeyEndSample = -1L
        return Decision(accepted = false, reason = "other", endSec = -1.0)
    }

    companion object {
        // Wait ~500 ms after "hey tv" first appears so deliberate/multi-syllable "T-V" finishes
        // before forcing lattice finalization (avoids chopping "tv" mid-word at ~230 ms).
        const val PARTIAL_CONFIRM_BLOCKS: Int = 5
        const val SPLIT_WINDOW_SAMPLES: Long = 16000L // 1.00 s acoustic gap between "hey" and "tv"

        fun endsWithWake(text: String?): Boolean {
            if (text.isNullOrEmpty()) return false
            return text == "hey tv" || text.endsWith(" hey tv")
        }
    }
}
