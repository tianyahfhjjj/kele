package com.tian.kele

/**
 * Minimal JSON reader/writer written for kele.
 *
 * Values are represented as: Map<String, Any?> (object), List<Any?> (array),
 * String, Long, Double, Boolean or null. This keeps the subscription parser
 * and the sing-box config builder free of Android-only classes so they can be
 * unit-tested on a plain JVM.
 */
object Json {

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw IllegalArgumentException("JSON 尾部有多余内容（位置 ${parser.pos}）")
        return value
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        writeValue(out, value)
        return out.toString()
    }

    private fun writeValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(value.toString())
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> {
                if (value.isNaN() || value.isInfinite()) throw IllegalArgumentException("非法数字: $value")
                if (value == value.toLong().toDouble()) out.append(value.toLong().toString())
                else out.append(value.toString())
            }
            is Float -> writeValue(out, value.toDouble())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (v == null) continue
                    if (!first) out.append(',')
                    first = false
                    writeString(out, k.toString())
                    out.append(':')
                    writeValue(out, v)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    writeValue(out, item)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("不支持的 JSON 值类型: ${value.javaClass}")
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch.code < 0x20) out.append(String.format("\\u%04x", ch.code))
                    else out.append(ch)
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        var pos = 0
            private set

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw IllegalArgumentException("JSON 内容为空")
            return when (val ch = text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else -> {
                    if (ch == '-' || ch.isDigit()) readNumber()
                    else throw IllegalArgumentException("JSON 位置 $pos 出现意外字符 '$ch'")
                }
            }
        }

        private fun readLiteral(word: String, value: Any?): Any? {
            if (!text.regionMatches(pos, word, 0, word.length)) {
                throw IllegalArgumentException("JSON 位置 $pos 不是合法字面量")
            }
            pos += word.length
            return value
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[pos] != '"') throw IllegalArgumentException("JSON 对象键必须是字符串（位置 $pos）")
                val key = readString()
                skipWhitespace()
                if (atEnd() || text[pos] != ':') throw IllegalArgumentException("JSON 对象缺少 ':'（位置 $pos）")
                pos++
                map[key] = readValue()
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("JSON 对象未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("JSON 对象位置 $pos 出现意外字符 '${text[pos]}'")
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                if (atEnd()) throw IllegalArgumentException("JSON 数组未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("JSON 数组位置 $pos 出现意外字符 '${text[pos]}'")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw IllegalArgumentException("JSON 字符串未闭合")
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (atEnd()) throw IllegalArgumentException("JSON 字符串转义未闭合")
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw IllegalArgumentException("JSON \\u 转义不完整")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("JSON \\u 转义非法: $hex")
                                pos += 4
                                // Combine a surrogate pair when present.
                                if (code in 0xD800..0xDBFF && pos + 6 <= text.length &&
                                    text[pos] == '\\' && text[pos + 1] == 'u'
                                ) {
                                    val lowHex = text.substring(pos + 2, pos + 6)
                                    val low = lowHex.toIntOrNull(16)
                                    if (low != null && low in 0xDC00..0xDFFF) {
                                        pos += 6
                                        out.appendCodePoint(
                                            0x10000 + ((code - 0xD800) shl 10) + (low - 0xDC00)
                                        )
                                    } else {
                                        out.append(code.toChar())
                                    }
                                } else {
                                    out.append(code.toChar())
                                }
                            }
                            else -> throw IllegalArgumentException("JSON 字符串非法转义 '\\$esc'")
                        }
                    }
                    else -> out.append(ch)
                }
            }
        }

        private fun readNumber(): Any {
            val start = pos
            if (text[pos] == '-') pos++
            while (!atEnd() && text[pos].isDigit()) pos++
            var floating = false
            if (!atEnd() && text[pos] == '.') {
                floating = true
                pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                floating = true
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            return if (floating) {
                raw.toDoubleOrNull() ?: throw IllegalArgumentException("JSON 数字非法: $raw")
            } else {
                raw.toLongOrNull() ?: raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("JSON 数字非法: $raw")
            }
        }
    }
}

/** Convenience accessors for parsed JSON objects. */
@Suppress("UNCHECKED_CAST")
fun Any?.asJsonObject(): Map<String, Any?> =
    this as? Map<String, Any?> ?: throw IllegalArgumentException("期望 JSON 对象，实际是: $this")

fun Map<String, Any?>.jsonString(key: String): String? = when (val v = this[key]) {
    null -> null
    is String -> v
    is Number, is Boolean -> v.toString()
    else -> null
}

fun Map<String, Any?>.jsonInt(key: String): Int? = when (val v = this[key]) {
    is Number -> v.toInt()
    is String -> v.trim().toIntOrNull()
    else -> null
}

fun Map<String, Any?>.jsonBool(key: String): Boolean? = when (val v = this[key]) {
    is Boolean -> v
    is String -> when (v.trim().lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
    is Number -> v.toInt() != 0
    else -> null
}
