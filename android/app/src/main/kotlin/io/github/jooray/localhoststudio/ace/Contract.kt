package io.github.jooray.localhoststudio.ace

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The language model's byte-stable prompt contract and the plan's handling, ported from
 * acemusic/lm/contract.py, acemusic/lm/stages.py (given_plan_prefix, completed_abc_prefix) and
 * acemusic/options.py (score_metas, sampling defaults). Plain JVM: unit tested on the desktop.
 */
object Contract {
    const val SYSTEM_PROMPT = "# Instruction\nGenerate audio semantic tokens based on the given conditions:\n\n"
    const val MUSIC_TOKEN_RATE_HZ = 25
    const val MUSIC_TOKEN_VOCAB = 32_768
    const val MIN_AUTOMATIC_DURATION_SECONDS = 30.0
    const val MAX_DURATION_SECONDS = 600.0
    const val MAX_CODE_NEW_TOKENS = 600 * MUSIC_TOKEN_RATE_HZ
    const val COT_RETRY_SEED_STRIDE = 1_000_003L

    /** The plan's fields in the order the model was trained to write them. */
    val PLAN_FIELDS = listOf("bpm", "caption", "duration", "keyscale", "language", "timesignature")

    class Recipe(val temperature: Double, val topK: Int, val topP: Double, val penalty: Double, val window: Int)

    /** options.SAMPLING_DEFAULTS */
    val SAMPLING = mapOf(
        "plan" to Recipe(1.0, 30, 0.9, 1.0, 0),
        "abc" to Recipe(0.7, 30, 0.9, 1.005, 100),
        "music" to Recipe(1.0, 100, 0.95, 1.2, 50),
    )

    private val instrumentalTag = Regex("\\[\\s*\\*\\s*]")
    private val sectionLine = Regex("(?:\\[\\d{1,2}:\\d{2}]\\s*)*(?:\\[[^\\]]+]\\s*)+")

    fun isInstrumentalLyric(value: String?): Boolean {
        val text = value ?: ""
        if (text.isPyBlank()) return true
        for (line in text.pySplitLines()) {
            val stripped = line.pyStrip()
            if (stripped.isEmpty()) continue
            if (instrumentalTag.matches(stripped)) continue
            if (sectionLine.matches(stripped)) continue
            return false
        }
        return true
    }

    fun prepareUserPrompt(caption: String, lyrics: String): String {
        val c = caption.pyStrip()
        require(c.isNotEmpty()) { "LM caption cannot be empty" }
        var normalized = lyrics.replace("\r\n", "\n").replace("\r", "\n")
        normalized = normalized.pySplitLines().joinToString("\n") { it.pyStrip() }
        if (isInstrumentalLyric(normalized)) normalized = "[Instrumental]"
        return "# Caption\n$c\n\n# Lyric\n$normalized\n".pyTake(4096)
    }

    fun buildChatPrompt(userPrompt: String, systemPrompt: String = SYSTEM_PROMPT): String =
        "<|im_start|>system\n${systemPrompt.pyRStrip()}<|im_end|>\n" +
            "<|im_start|>user\n$userPrompt<|im_end|>\n" +
            "<|im_start|>assistant\n"

    /** The chat prompt every stage continues (stages.py run_stages). */
    fun chatPrompt(caption: String, lyrics: String, abc: Boolean): String =
        buildChatPrompt(prepareUserPrompt(caption, lyrics) + "\n\n# Reference\nnone\nuse_abc: ${if (abc) "true" else "false"}")

    /** (plan up to and including </think>, complete) */
    fun extractCot(text: String): Pair<String, Boolean> {
        val marker = "</think>"
        val at = text.indexOf(marker)
        return if (at >= 0) text.substring(0, at) + marker to true else text to false
    }

    class PlanError(message: String) : Exception(message)

    /** contract.parse_cot_metadata: the plan's YAML, the known fields with Python's types. */
    fun parseCotMetadata(cotText: String): LinkedHashMap<String, Any> {
        val body = cotText.replace("<think>", "").replace("</think>", "").pyStrip()
        val parsed = MiniYaml.loadMapping(body)
        val result = LinkedHashMap<String, Any>()
        for (key in listOf("caption", "bpm", "keyscale", "timesignature", "duration", "language")) {
            var value: Any? = parsed[key]
            if (key == "caption") value = usableCaption(value)
            if (value == null || value == "" || value == "N/A") continue
            if (key == "timesignature") value = Py.str(value)
            result[key] = value
        }
        return result
    }

    fun usableCaption(value: Any?): String? {
        if (value !is String) return null
        val text = value.pyStrip()
        return if (text.isNotEmpty() && text.lowercase() !in setOf("n/a", "none", "null")) text else null
    }

    fun codeGenerationBudget(durationSeconds: Double, configuredMax: Int = MAX_CODE_NEW_TOKENS): Int {
        require(durationSeconds.isFinite() && durationSeconds > 0 && durationSeconds <= MAX_DURATION_SECONDS) {
            "duration_seconds must be finite and in (0, 600]"
        }
        val budget = floor(durationSeconds * MUSIC_TOKEN_RATE_HZ).toInt()
        require(budget >= 2) { "duration_seconds must allow at least one music-token pair" }
        require(budget <= configuredMax) { "duration requires $budget tokens, exceeds configured_max=$configuredMax" }
        return budget
    }

    /** contract.inferred_duration_seconds with units_per_second 1. */
    fun inferredDurationSeconds(meta: Map<String, Any>): Double {
        val value = meta["duration"]
        if (value is Boolean) throw PlanError("CoT duration must be a finite number")
        val d = Py.toFloat(value) ?: throw PlanError("CoT duration must be a finite number")
        if (!d.isFinite()) throw PlanError("CoT duration must be a finite number")
        return d
    }

    /** contract.automatic_code_generation_budget: the duration that conditions the model. */
    fun automaticDuration(meta: Map<String, Any>): Double {
        val duration = inferredDurationSeconds(meta)
        val ceiling = minOf(MAX_DURATION_SECONDS, MAX_CODE_NEW_TOKENS.toDouble() / MUSIC_TOKEN_RATE_HZ)
        return maxOf(MIN_AUTOMATIC_DURATION_SECONDS, minOf(duration, ceiling))
    }

    /** contract.replace_cot_field for a one-line plain value (duration). */
    fun replaceCotField(cot: String, key: String, value: String): String {
        val start = cot.indexOf("<think>") + "<think>".length
        val end = cot.indexOf("</think>", start)
        val body = cot.substring(start, end)
        val matches = Regex("(?md)^${Regex.escape(key)}:[ \\t]*(.*?)[ \\t]*$").findAll(body).toList()
        require(matches.size <= 1) { "CoT YAML has duplicate $key fields" }
        if (matches.isNotEmpty()) {
            val group = matches[0].groups[1]!!
            return cot.substring(0, start + group.range.first) + value + cot.substring(start + group.range.last + 1)
        }
        return cot.substring(0, end).pyRStrip() + "\n$key: $value\n" + cot.substring(end)
    }

    fun replaceCotDuration(cot: String, durationSeconds: Double): String {
        codeGenerationBudget(durationSeconds)
        return replaceCotField(cot, "duration", Py.format15g(durationSeconds))
    }

    fun cotRetrySeed(seed: Long, attempt: Int): Long = seed + attempt * COT_RETRY_SEED_STRIDE

    /** stages.given_plan_prefix */
    fun givenPlanPrefix(text: String, given: Map<String, String>): String? {
        data class Field(val start: Int, val key: String, val value: String)
        val fields = Regex("(?md)^([a-z_]+):(.*)$").findAll(text).map { Field(it.range.first, it.groupValues[1], it.groupValues[2].pyStrip()) }.toList()
        for (key in PLAN_FIELDS) {
            if (key !in given) continue
            val written = fields.firstOrNull { it.key == key }
            if (written != null && written.value == given[key]) continue
            val cut = if (written != null) written.start else {
                val later = fields.filter { it.key in PLAN_FIELDS && PLAN_FIELDS.indexOf(it.key) > PLAN_FIELDS.indexOf(key) }.map { it.start }
                if (later.isNotEmpty()) later.min() else text.indexOf("</think>")
            }
            return text.substring(0, cut) + "$key: ${given[key]}\n"
        }
        return null
    }

    private val abcHeader = Regex("(?md)^K:[^\\n]*\\n")
    private val abcExcluded = Regex("(?md)^\\s*(?:%|[A-Za-z]:).*?$|\"[^\"\\n]*\"|%[^\\n]*")
    private val abcBar = Regex("\\|(?:\\||]|:)?|:\\|")
    private val abcNote = Regex("[A-Ga-gzZ]")

    /** stages.completed_abc_prefix: the score through its last complete bar, or "". */
    fun completedAbcPrefix(text: String): String {
        val header = abcHeader.find(text) ?: return ""
        val bodyStart = header.range.last + 1
        val body = text.substring(bodyStart)
        val notation = abcExcluded.replace(body) { " ".repeat(it.value.length) }
        var boundary = -1
        for (m in abcBar.findAll(notation)) boundary = m.range.last + 1
        if (boundary < 0 || !abcNote.containsMatchIn(notation.substring(0, boundary))) return ""
        return text.substring(0, bodyStart + boundary)
    }

    /** options.score_metas: key, metre and tempo of a given score, spelled as the plan spells them. */
    fun scoreMetas(abc: String): Map<String, Any> {
        val metas = LinkedHashMap<String, Any>()
        Regex("(?md)^K:\\s*([A-G])([#b]?)(m|min|minor|maj|major)?\\s*$").find(abc)?.let { k ->
            val mode = if (k.groupValues[3] in listOf("m", "min", "minor")) "minor" else "major"
            metas["keyscale"] = "${k.groupValues[1]}${k.groupValues[2].replace("b", "♭")} $mode"
        }
        Regex("(?md)^M:\\s*(\\d+)/(\\d+)\\s*$").find(abc)?.let { metas["timesignature"] = it.groupValues[1] }
        Regex("(?md)^Q:\\s*(\\d+)/(\\d+)\\s*=\\s*(\\d+(?:\\.\\d+)?)\\s*$").find(abc)?.let { q ->
            val bpm = q.groupValues[3].toDouble() * 4 * q.groupValues[1].toInt() / q.groupValues[2].toInt()
            metas["bpm"] = if (bpm == floor(bpm)) bpm.toLong() else Py.round1(bpm)
        }
        return metas
    }

    fun rawMusicTokens(ids: List<Int>, first: Int, last: Int): List<Int> = ids.filter { it in first..last }.map { it - first }
}

/** The DiT's text condition (acemusic/lm/conditions.py). */
object Conditions {
    const val MUSIC_TOKEN_TASK_INSTRUCTION = "Generate audio semantic tokens based on the given conditions:"

    /** One condition: values keep the plan's Python types (Long, Double, String, Boolean, null). */
    class Condition(
        val caption: String,
        val lyrics: String,
        val durationSeconds: Double,
        val bpm: Any? = null,
        val timesignature: Any? = null,
        val keyscale: Any? = null,
        val vocalLanguage: Any? = null,
        val captionSource: String = "cot",
    )

    private fun metaText(value: Any?): String {
        if (value == null || (value is Double && value.isNaN())) return "N/A"
        val text = Py.str(value).pyStrip()
        return if (text in setOf("", "-1", "None", "none", "null", "N/A")) "N/A" else text
    }

    /** dit_language: "zxx" for an instrumental, the plan's first code, else the lyrics' language. */
    fun ditLanguage(planned: Any?, lyrics: String, identify: (String) -> String = LangId::classify): String {
        val words = Regex("\\[[^\\]]*]").replace(lyrics, " ").pyStrip()
        if (words.isEmpty()) return "zxx"
        val first = (if (planned == null) "" else Py.str(planned)).split(",")[0].pyStrip()
        if (first.isNotEmpty() && first !in setOf("unknown", "und", "zxx", "None", "none", "null", "N/A")) return first
        return identify(words)
    }

    /** format_condition: (prompt text, lyric text) */
    fun format(c: Condition, identify: (String) -> String = LangId::classify): Pair<String, String> {
        var timesignature = metaText(c.timesignature)
        if (timesignature != "N/A") timesignature = timesignature.replace("time signature", "").pyStrip().ifEmpty { "N/A" }
        val metadata = "- bpm: ${metaText(c.bpm)}\n" +
            "- timesignature: $timesignature\n" +
            "- keyscale: ${metaText(c.keyscale)}\n" +
            "- duration: ${ceil(c.durationSeconds).toLong()} seconds\n"
        val prompt = "# Instruction\n$MUSIC_TOKEN_TASK_INSTRUCTION\n\n# Caption\n${c.caption}\n\n# Metas\n$metadata<|endoftext|>\n"
        val lyric = "# Languages\n${ditLanguage(c.vocalLanguage, c.lyrics, identify)}\n\n# Lyric\n${c.lyrics}<|endoftext|>\n"
        return prompt to lyric
    }
}

/** Python's str(), float(), round() and format(x, ".15g") where the port needs them. */
object Py {
    fun str(value: Any?): String = when (value) {
        null -> "None"
        is Boolean -> if (value) "True" else "False"
        is Double -> repr(value)
        is Float -> repr(value.toDouble())
        is Number -> value.toString()
        else -> value.toString()
    }

    /** repr(float): shortest round trip, Python's spelling of exponents and specials. */
    fun repr(d: Double): String {
        if (d.isNaN()) return "nan"
        if (d.isInfinite()) return if (d > 0) "inf" else "-inf"
        if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
        val bd = BigDecimal(d.toString()) // Java's toString is the shortest round-trip digits
        val digits = bd.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
        val exponent = bd.precision() - bd.scale() - 1 // decimal exponent of the first digit
        val sign = if (d < 0) "-" else ""
        return if (exponent < -4 || exponent >= 16) {
            val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            sign + mantissa + "e" + (if (exponent < 0) "-" else "+") + "%02d".format(kotlin.math.abs(exponent))
        } else if (exponent < 0) {
            sign + "0." + "0".repeat(-exponent - 1) + digits
        } else if (digits.length <= exponent + 1) {
            sign + digits + "0".repeat(exponent + 1 - digits.length) + ".0"
        } else {
            sign + digits.substring(0, exponent + 1) + "." + digits.substring(exponent + 1)
        }
    }

    /** float(value) for what a plan field can hold; null when Python would raise. */
    fun toFloat(value: Any?): Double? = when (value) {
        null, is Boolean -> if (value == true) 1.0 else if (value == false) 0.0 else null
        is Number -> value.toDouble()
        is String -> {
            val t = value.pyStrip().replace("_", "")
            when (t.lowercase()) {
                "inf", "+inf", "infinity", "+infinity" -> Double.POSITIVE_INFINITY
                "-inf", "-infinity" -> Double.NEGATIVE_INFINITY
                "nan", "+nan", "-nan" -> Double.NaN
                else -> if (Regex("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?").matches(t)) t.toDouble() else null
            }
        }
        else -> null
    }

    /** format(x, ".15g") */
    fun format15g(x: Double): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        if (x == 0.0) return if (1.0 / x < 0) "-0" else "0"
        val bd = BigDecimal(x).round(MathContext(15))
        val exponent = bd.precision() - bd.scale() - 1
        return if (exponent < -4 || exponent >= 15) {
            val digits = bd.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
            val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            (if (x < 0) "-" else "") + mantissa + "e" + (if (exponent < 0) "-" else "+") + "%02d".format(kotlin.math.abs(exponent))
        } else {
            bd.stripTrailingZeros().toPlainString()
        }
    }

    /** round(x, 1) */
    fun round1(x: Double): Double = BigDecimal(x).setScale(1, java.math.RoundingMode.HALF_EVEN).toDouble()
}

// Python's whitespace rules for str.strip() / str.splitlines() (they differ from Kotlin's).
private fun Char.isPySpace(): Boolean = this == ' ' || this in '\t'..'\r' || this in '\u001c'..'\u001f' ||
    this == '\u0085' || this == '\u00a0' || this == '\u1680' || this in '\u2000'..'\u200a' ||
    this == '\u2028' || this == '\u2029' || this == '\u202f' || this == '\u205f' || this == '\u3000'

internal fun String.pyStrip(): String = trim { it.isPySpace() }
internal fun String.pyRStrip(): String = trimEnd { it.isPySpace() }
internal fun String.isPyBlank(): Boolean = all { it.isPySpace() }

/** str.splitlines(): every Python line boundary, no trailing empty line. */
internal fun String.pySplitLines(): List<String> {
    val out = ArrayList<String>()
    var start = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c' || c == '\u001c' || c == '\u001d' ||
            c == '\u001e' || c == '\u0085' || c == '\u2028' || c == '\u2029'
        ) {
            out.add(substring(start, i))
            if (c == '\r' && i + 1 < length && this[i + 1] == '\n') i++
            start = i + 1
        }
        i++
    }
    if (start < length) out.add(substring(start))
    return out
}

/** text[:n] in code points, as Python slices a str. */
internal fun String.pyTake(n: Int): String {
    if (codePointCount(0, length) <= n) return this
    return substring(0, offsetByCodePoints(0, n))
}
