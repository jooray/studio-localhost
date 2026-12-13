package io.github.jooray.localhoststudio.ace

/**
 * The part of PyYAML's safe_load the plan needs: one block mapping of scalars, plain values
 * folded over indented lines, quoted and block scalars, and YAML 1.1's implicit types (int,
 * float, bool, null) as PyYAML resolves them. What PyYAML would refuse (a plain value holding
 * ": ", a line that is neither a key nor a continuation) raises [Contract.PlanError], so the
 * stage retries exactly when the Python stage protocol does.
 */
object MiniYaml {
    private fun fail(message: String): Nothing = throw Contract.PlanError("CoT is not valid YAML: $message")

    fun loadMapping(text: String): LinkedHashMap<String, Any?> {
        val lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val out = LinkedHashMap<String, Any?>()
        var mappingIndent = -1
        var i = 0
        var sawContent = false
        while (i < lines.size) {
            val line = lines[i]
            val content = line.trimStart(' ')
            if (content.isEmpty() || content.startsWith("#")) { i++; continue }
            if (line.startsWith("\t")) fail("tab indentation")
            val indent = line.length - content.length
            if (mappingIndent < 0) mappingIndent = indent
            if (indent != mappingIndent) fail("bad indentation of a mapping entry")
            sawContent = true
            val colon = keyColon(content) ?: if (out.isEmpty()) fail("not a mapping") else fail("could not find expected ':'")
            val key = content.substring(0, colon).trimEnd()
            if (key.isEmpty()) fail("empty key")
            val first = content.substring(colon + 1).trim(' ')
            // Continuation lines: blank, or indented deeper than the mapping.
            val more = ArrayList<String>()
            var j = i + 1
            while (j < lines.size) {
                val l = lines[j]
                val c = l.trimStart(' ')
                if (c.isNotEmpty() && l.length - c.length <= mappingIndent) break
                more.add(l)
                j++
            }
            while (more.isNotEmpty() && more.last().isBlank()) more.removeAt(more.size - 1)
            out[key] = value(first, more, mappingIndent)
            i = j
        }
        if (!sawContent) fail("empty document")
        return out
    }

    /** Where the key ends: the first ':' followed by a space or the end of the line. */
    private fun keyColon(s: String): Int? {
        if (s.startsWith("\"") || s.startsWith("'")) {
            val q = s[0]
            val end = s.indexOf(q, 1)
            if (end < 0) return null
            val c = s.indexOf(':', end)
            return if (c >= 0 && (c + 1 == s.length || s[c + 1] == ' ')) c else null
        }
        var k = 0
        while (k < s.length) {
            if (s[k] == ':' && (k + 1 == s.length || s[k + 1] == ' ' || s[k + 1] == '\t')) return k
            if (s[k] == '#' && k > 0 && s[k - 1] == ' ') return null
            k++
        }
        return null
    }

    private fun value(first: String, more: List<String>, parentIndent: Int): Any? {
        if (first.isEmpty() && more.isEmpty()) return null
        if (first.startsWith("\"")) return doubleQuoted(listOf(first) + more.map { it.trim(' ') })
        if (first.startsWith("'")) return singleQuoted(listOf(first) + more.map { it.trim(' ') })
        if (first.startsWith("|") || first.startsWith(">")) return block(first, more)
        if (first.startsWith("- ") || first == "-") fail("sequence entries are not allowed here")
        if (first.startsWith("@") || first.startsWith("`")) fail("found a reserved character")
        // A plain scalar, folded: lines joined by one space, blank lines kept as newlines.
        val parts = ArrayList<String>()
        fun plainLine(s: String): String {
            var t = s
            val hash = Regex("(^|\\s)#").find(t)
            if (hash != null) t = t.substring(0, hash.range.first)
            t = t.trim(' ', '\t')
            if (Regex(":(\\s|$)").containsMatchIn(t)) fail("mapping values are not allowed here")
            return t
        }
        val firstText = plainLine(first)
        if (firstText.isNotEmpty()) parts.add(firstText)
        val sb = StringBuilder(firstText)
        var blank = 0
        for (l in more) {
            if (l.isBlank()) { blank++; continue }
            val t = plainLine(l)
            if (sb.isNotEmpty()) sb.append(if (blank > 0) "\n".repeat(blank) else " ")
            sb.append(t)
            blank = 0
        }
        val text = sb.toString()
        if (more.isNotEmpty() && first.isEmpty() && text.isEmpty()) return null
        return resolve(text)
    }

    private fun fold(lines: List<String>): String {
        val sb = StringBuilder()
        var blank = 0
        for ((n, l) in lines.withIndex()) {
            if (n > 0 && l.isEmpty()) { blank++; continue }
            if (n > 0) sb.append(if (blank > 0) "\n".repeat(blank) else " ")
            sb.append(l)
            blank = 0
        }
        return sb.toString()
    }

    private fun singleQuoted(lines: List<String>): String {
        val joined = fold(lines)
        val sb = StringBuilder()
        var k = 1
        while (k < joined.length) {
            val c = joined[k]
            if (c == '\'') {
                if (k + 1 < joined.length && joined[k + 1] == '\'') { sb.append('\''); k += 2; continue }
                if (joined.substring(k + 1).isNotBlank() && !joined.substring(k + 1).trimStart().startsWith("#")) fail("text after a quoted scalar")
                return sb.toString()
            }
            sb.append(c)
            k++
        }
        fail("unterminated quoted scalar")
    }

    private fun doubleQuoted(lines: List<String>): String {
        val joined = fold(lines)
        val sb = StringBuilder()
        var k = 1
        while (k < joined.length) {
            val c = joined[k]
            when (c) {
                '"' -> {
                    if (joined.substring(k + 1).isNotBlank() && !joined.substring(k + 1).trimStart().startsWith("#")) fail("text after a quoted scalar")
                    return sb.toString()
                }
                '\\' -> {
                    if (k + 1 >= joined.length) fail("bad escape")
                    val e = joined[k + 1]
                    k += 2
                    when (e) {
                        '0' -> sb.append('\u0000'); 'a' -> sb.append('\u0007'); 'b' -> sb.append('\b')
                        't', '\t' -> sb.append('\t'); 'n' -> sb.append('\n'); 'v' -> sb.append('\u000b')
                        'f' -> sb.append('\u000c'); 'r' -> sb.append('\r'); 'e' -> sb.append('\u001b')
                        ' ' -> sb.append(' '); '"' -> sb.append('"'); '/' -> sb.append('/'); '\\' -> sb.append('\\')
                        'N' -> sb.append('\u0085'); '_' -> sb.append(' '); 'L' -> sb.append(' '); 'P' -> sb.append(' ')
                        'x', 'u', 'U' -> {
                            val n = when (e) { 'x' -> 2; 'u' -> 4; else -> 8 }
                            if (k + n > joined.length) fail("bad escape")
                            val code = joined.substring(k, k + n).toIntOrNull(16) ?: fail("bad escape")
                            sb.appendCodePoint(code)
                            k += n
                        }
                        else -> fail("unknown escape \\$e")
                    }
                    continue
                }
                else -> sb.append(c)
            }
            k++
        }
        fail("unterminated quoted scalar")
    }

    private fun block(header: String, more: List<String>): String {
        val literal = header[0] == '|'
        val chomp = when { header.contains('-') -> "strip"; header.contains('+') -> "keep"; else -> "clip" }
        val nonBlank = more.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return ""
        val indent = nonBlank.minOf { it.length - it.trimStart(' ').length }
        val body = more.map { if (it.length >= indent) it.substring(indent) else "" }
        val text = if (literal) body.joinToString("\n") else {
            val sb = StringBuilder()
            var blank = 0
            for ((n, l) in body.withIndex()) {
                if (l.isEmpty()) { blank++; continue }
                if (n > 0 && sb.isNotEmpty()) sb.append(if (blank > 0) "\n".repeat(blank) else " ")
                sb.append(l)
                blank = 0
            }
            sb.toString()
        }
        return when (chomp) { "strip" -> text; else -> text + "\n" }
    }

    private val boolRe = Regex("yes|Yes|YES|no|No|NO|true|True|TRUE|false|False|FALSE|on|On|ON|off|Off|OFF")
    private val floatRe = Regex(
        "[-+]?(?:[0-9][0-9_]*)\\.[0-9_]*(?:[eE][-+][0-9]+)?" +
            "|\\.[0-9_]+(?:[eE][-+][0-9]+)?" +
            "|[-+]?[0-9][0-9_]*(?::[0-5]?[0-9])+\\.[0-9_]*" +
            "|[-+]?\\.(?:inf|Inf|INF)" +
            "|\\.(?:nan|NaN|NAN)",
    )
    private val intRe = Regex(
        "[-+]?0b[0-1_]+" +
            "|[-+]?0[0-7_]+" +
            "|[-+]?(?:0|[1-9][0-9_]*)" +
            "|[-+]?0x[0-9a-fA-F_]+" +
            "|[-+]?[1-9][0-9_]*(?::[0-5]?[0-9])+",
    )
    private val nullRe = Regex("~|null|Null|NULL|")

    /** PyYAML's implicit resolvers (bool, float, int, null), in its order. */
    fun resolve(text: String): Any? {
        if (boolRe.matches(text)) return text.lowercase() in setOf("yes", "true", "on")
        if (floatRe.matches(text)) return constructFloat(text)
        if (intRe.matches(text)) return constructInt(text)
        if (nullRe.matches(text)) return null
        return text
    }

    private fun constructFloat(raw: String): Double {
        var v = raw.replace("_", "").lowercase()
        var sign = 1.0
        if (v.startsWith("-")) { sign = -1.0; v = v.substring(1) } else if (v.startsWith("+")) v = v.substring(1)
        return when {
            v == ".inf" -> sign * Double.POSITIVE_INFINITY
            v == ".nan" -> Double.NaN
            ':' in v -> {
                var base = 1.0
                var value = 0.0
                for (part in v.split(":").reversed()) { value += part.toDouble() * base; base *= 60 }
                sign * value
            }
            else -> sign * v.toDouble()
        }
    }

    private fun constructInt(raw: String): Long {
        var v = raw.replace("_", "")
        var sign = 1L
        if (v.startsWith("-")) { sign = -1L; v = v.substring(1) } else if (v.startsWith("+")) v = v.substring(1)
        return when {
            v == "0" -> 0L
            v.startsWith("0b") -> sign * v.substring(2).toLong(2)
            v.startsWith("0x") -> sign * v.substring(2).toLong(16)
            v.startsWith("0") -> sign * v.toLong(8)
            ':' in v -> {
                var base = 1L
                var value = 0L
                for (part in v.split(":").reversed()) { value += part.toLong() * base; base *= 60 }
                sign * value
            }
            else -> sign * v.toLong()
        }
    }
}
