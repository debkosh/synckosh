package com.debkosh.synckosh

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Json is a parsed JSON value, enough for what the library reads and writes itself: the wire, the
 * sealed parts, and canonical JSON. An app's parts stay JSON text; the library parses them only
 * where it has to.
 */
internal sealed class Json {
    object Null : Json()
    data class Bool(val value: Boolean) : Json()

    /** A number as it was written, so writing it again changes nothing. */
    data class Num(val text: String) : Json() {
        fun toDouble(): Double = text.toDouble()

        /** The number as a whole number of at most 53 bits, as JavaScript reads it safely, or null. */
        fun toSafeLong(): Long? {
            val d = text.toDouble()
            if (d != Math.floor(d) || Math.abs(d) > MAX_SAFE) return null
            return d.toLong()
        }
    }

    data class Str(val value: String) : Json()
    data class Arr(val items: List<Json>) : Json()

    /** An object, its fields in the order written; a repeated name keeps the last, as JavaScript does. */
    data class Obj(val fields: Map<String, Json>) : Json() {
        operator fun get(name: String): Json? = fields[name]
    }

    /** Writes the value compactly, as JSON.stringify does, numbers as they were written. */
    fun write(): String = StringBuilder().also { write(it, false) }.toString()

    /**
     * canonical writes the value in one form only, so equal values are equal bytes in any
     * language: RFC 8785's, JSON.stringify with object keys in order of their UTF-16 code units
     * and numbers as JavaScript writes them.
     */
    fun canonical(): String = StringBuilder().also { write(it, true) }.toString()

    private fun write(b: StringBuilder, canon: Boolean) {
        when (this) {
            Null -> b.append("null")
            is Bool -> b.append(if (value) "true" else "false")
            is Num -> b.append(if (canon) jsNumber(toDouble()) else text)
            is Str -> quote(b, value)
            is Arr -> {
                b.append('[')
                items.forEachIndexed { i, v ->
                    if (i > 0) b.append(',')
                    v.write(b, canon)
                }
                b.append(']')
            }
            is Obj -> {
                b.append('{')
                // String's compareTo orders by UTF-16 code units, as RFC 8785 asks.
                val names = if (canon) fields.keys.sorted() else fields.keys
                names.forEachIndexed { i, k ->
                    if (i > 0) b.append(',')
                    quote(b, k)
                    b.append(':')
                    fields.getValue(k).write(b, canon)
                }
                b.append('}')
            }
        }
    }

    companion object {
        const val MAX_SAFE: Double = 9007199254740991.0

        fun num(n: Long): Num = Num(n.toString())
        fun obj(vararg fields: Pair<String, Json>): Obj = Obj(linkedMapOf(*fields))

        /** Parses JSON text, all of it; throws IllegalArgumentException for anything else. */
        fun parse(text: String): Json {
            val p = Parser(text)
            p.space()
            val v = p.value(0)
            p.space()
            if (p.i != text.length) p.fail("text after the value")
            return v
        }

        /** Writes a string as JSON.stringify does: escapes for quote, backslash, controls and lone surrogates. */
        fun quote(b: StringBuilder, s: String) {
            b.append('"')
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> b.append("\\\"")
                    c == '\\' -> b.append("\\\\")
                    c == '\b' -> b.append("\\b")
                    c == '\u000c' -> b.append("\\f")
                    c == '\n' -> b.append("\\n")
                    c == '\r' -> b.append("\\r")
                    c == '\t' -> b.append("\\t")
                    c < ' ' -> hex4(b, c)
                    Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                        b.append(c).append(s[i + 1])
                        i++
                    }
                    Character.isSurrogate(c) -> hex4(b, c)
                    else -> b.append(c)
                }
                i++
            }
            b.append('"')
        }

        private fun hex4(b: StringBuilder, c: Char) {
            b.append("\\u")
            val h = Integer.toHexString(c.code)
            repeat(4 - h.length) { b.append('0') }
            b.append(h)
        }

        /** A finite number as JavaScript's Number.prototype.toString writes it, the shortest form that reads back the same. */
        fun jsNumber(d: Double): String {
            require(!d.isNaN() && !d.isInfinite()) { "canonical: number $d" }
            if (d == 0.0) return "0"
            var bd = BigDecimal(d)
            for (p in 1..17) {
                val r = bd.round(MathContext(p, RoundingMode.HALF_EVEN))
                if (r.toDouble() == d) {
                    bd = r
                    break
                }
            }
            bd = bd.stripTrailingZeros()
            val neg = bd.signum() < 0
            val s = bd.unscaledValue().abs().toString()
            val k = s.length
            val n = k - bd.scale() // the value is 0.s × 10^n
            val out = StringBuilder()
            if (neg) out.append('-')
            when {
                n in k..21 -> {
                    out.append(s)
                    repeat(n - k) { out.append('0') }
                }
                n in 1..21 -> out.append(s, 0, n).append('.').append(s, n, k)
                n in -5..0 -> {
                    out.append("0.")
                    repeat(-n) { out.append('0') }
                    out.append(s)
                }
                else -> {
                    val e = n - 1
                    out.append(s[0])
                    if (k > 1) out.append('.').append(s, 1, k)
                    out.append('e').append(if (e >= 0) '+' else '-').append(Math.abs(e))
                }
            }
            return out.toString()
        }
    }

    private class Parser(val s: String) {
        var i = 0

        fun fail(why: String): Nothing = throw IllegalArgumentException("json: $why at $i")

        fun space() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        fun value(depth: Int): Json {
            if (depth > 512) fail("nested too deep")
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> Str(string())
                't' -> word("true", Bool(true))
                'f' -> word("false", Bool(false))
                'n' -> word("null", Null)
                else -> if (c == '-' || c in '0'..'9') number() else fail("unexpected '$c'")
            }
        }

        fun word(w: String, v: Json): Json {
            if (!s.startsWith(w, i)) fail("unexpected token")
            i += w.length
            return v
        }

        fun obj(depth: Int): Json {
            i++
            val m = LinkedHashMap<String, Json>()
            space()
            if (i < s.length && s[i] == '}') {
                i++
                return Obj(m)
            }
            while (true) {
                space()
                if (i >= s.length || s[i] != '"') fail("want a name")
                val k = string()
                space()
                if (i >= s.length || s[i] != ':') fail("want ':'")
                i++
                space()
                m.remove(k) // the last one wins, in its own place
                m[k] = value(depth + 1)
                space()
                if (i >= s.length) fail("unexpected end")
                if (s[i] == ',') {
                    i++
                    continue
                }
                if (s[i] == '}') {
                    i++
                    return Obj(m)
                }
                fail("want ',' or '}'")
            }
        }

        fun arr(depth: Int): Json {
            i++
            val l = ArrayList<Json>()
            space()
            if (i < s.length && s[i] == ']') {
                i++
                return Arr(l)
            }
            while (true) {
                space()
                l.add(value(depth + 1))
                space()
                if (i >= s.length) fail("unexpected end")
                if (s[i] == ',') {
                    i++
                    continue
                }
                if (s[i] == ']') {
                    i++
                    return Arr(l)
                }
                fail("want ',' or ']'")
            }
        }

        fun string(): String {
            i++
            val b = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("unterminated string")
                        when (val e = s[i++]) {
                            '"' -> b.append('"')
                            '\\' -> b.append('\\')
                            '/' -> b.append('/')
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000c')
                            'n' -> b.append('\n')
                            'r' -> b.append('\r')
                            't' -> b.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("short \\u escape")
                                val h = s.substring(i, i + 4)
                                if (!h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail("bad \\u escape")
                                b.append(h.toInt(16).toChar())
                                i += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    c < ' ' -> fail("control character in string")
                    else -> b.append(c)
                }
            }
        }

        fun number(): Json {
            val start = i
            if (s[i] == '-') i++
            if (i < s.length && s[i] == '0') {
                i++
            } else {
                if (i >= s.length || s[i] !in '1'..'9') fail("bad number")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                if (i >= s.length || s[i] !in '0'..'9') fail("bad number")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') fail("bad number")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val t = s.substring(start, i)
            if (t.toDouble().isInfinite()) fail("number out of range")
            return Num(t)
        }
    }
}
