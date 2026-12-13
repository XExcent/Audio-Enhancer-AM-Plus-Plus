package com.excent.audioenhancer.atmos

/**
 * Minimal JSON reader for the two documents this module consumes (the play
 * assets response and the license response). Values map to
 * Map<String, Any?> / List<Any?> / String / Double / Boolean / null.
 *
 * Written by hand because the plugin bundles no JSON library and the host's
 * `org.json` is not available in desktop checks.
 */
internal object MiniJson {
    fun parse(text: String): Any? = Parser(text).run {
        val value = parseValue()
        skipWhitespace()
        require(atEnd()) { "JSON 末尾有多余内容" }
        return value
    }
}

/** Walks nested object keys and integer array indices written as strings. */
internal fun Any?.atPath(vararg path: String): Any? {
    var current = this
    for (key in path) {
        current = when (val node = current) {
            is Map<*, *> -> node[key]
            is List<*> -> key.toIntOrNull()?.let { node.getOrNull(it) }
            else -> null
        } ?: return null
    }
    return current
}

internal fun Any?.asString(): String? = this as? String

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) index++
        }

        private fun peek(): Char {
            require(index < text.length) { "JSON 意外结束" }
            return text[index]
        }

        private fun expect(char: Char) {
            require(!atEnd() && text[index] == char) { "JSON 期望 '$char'" }
            index++
        }

        private fun literal(word: String): Boolean {
            require(text.regionMatches(index, word, 0, word.length)) { "JSON 非法字面量" }
            index += word.length
            return true
        }

        fun parseValue(): Any? {
            skipWhitespace()
            return when (val char = peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> if (literal("true")) java.lang.Boolean.TRUE else null
                'f' -> if (literal("false")) java.lang.Boolean.FALSE else null
                'n' -> {
                    literal("null")
                    null
                }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && peek() == '}') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                result[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return result
                    }
                    else -> throw IllegalArgumentException("JSON 对象缺少 , 或 }")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && peek() == ']') {
                index++
                return result
            }
            while (true) {
                result.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return result
                    }
                    else -> throw IllegalArgumentException("JSON 数组缺少 , 或 ]")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val builder = StringBuilder()
            while (true) {
                require(index < text.length) { "JSON 字符串未结束" }
                when (val char = text[index++]) {
                    '"' -> return builder.toString()
                    '\\' -> when (val escape = text[index++]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append(12.toChar())
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            val code = text.substring(index, index + 4).toInt(16)
                            index += 4
                            builder.append(code.toChar())
                        }
                        else -> builder.append(escape)
                    }
                    else -> builder.append(char)
                }
            }
        }

        private fun parseNumber(): Double {
            val start = index
            if (!atEnd() && (peek() == '-' || peek() == '+')) index++
            while (!atEnd() && (peek().isDigit() || peek() == '.' || peek() == 'e' || peek() == 'E' ||
                    peek() == '-' || peek() == '+')) index++
            return text.substring(start, index).toDouble()
        }
    }
