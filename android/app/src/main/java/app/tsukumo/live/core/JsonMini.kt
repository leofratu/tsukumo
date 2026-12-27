package app.tsukumo.live.core

/**
 * Objetos planos. El unit test de la JVM no tiene `org.json` de verdad.
 */
internal object JsonMini {
    fun string(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    fun stringField(json: String, name: String): String? {
        val raw = rawField(json, name) ?: return null
        if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return null
        return unescape(raw.substring(1, raw.length - 1))
    }

    fun intField(json: String, name: String): Int? {
        val raw = rawField(json, name) ?: return null
        if (raw.any { it !in '0'..'9' && it != '-' }) return null
        return raw.toIntOrNull()
    }

    fun boolField(json: String, name: String): Boolean? {
        return when (rawValue(json, name)) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /** Valor crudo de una clave del objeto exterior. Tolera objetos anidados. */
    fun rawValue(json: String, name: String): String? {
        var i = 0
        var depth = 0
        while (i < json.length) {
            val ch = json[i]
            if (ch == '"') {
                val quoted = readString(json, i) ?: return null
                if (depth == 1) {
                    var j = quoted.next
                    while (j < json.length && json[j].isWhitespace()) j++
                    if (j < json.length && json[j] == ':' && quoted.text == name) {
                        j++
                        while (j < json.length && json[j].isWhitespace()) j++
                        return readValue(json, j)?.text
                    }
                }
                i = quoted.next
                continue
            }
            if (ch == '{' || ch == '[') depth++
            else if (ch == '}' || ch == ']') depth--
            i++
        }
        return null
    }

    fun stringValue(json: String, name: String): String? {
        val raw = rawValue(json, name) ?: return null
        if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return null
        return unescape(raw.substring(1, raw.length - 1))
    }

    /**
     * Un único objeto JSON, sin texto después. Lo vuelve a emitir con las
     * claves en el mismo orden y, si una clave se repite, se queda el último
     * valor. Así un `arguments` hostil no se incrusta crudo en el POST.
     */
    fun strictObject(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.first() != '{') return null
        val end = skipContainer(trimmed, 0) ?: return null
        var i = end
        while (i < trimmed.length) {
            if (!trimmed[i].isWhitespace()) return null
            i++
        }
        val parsed = reserialize(trimmed, 0) ?: return null
        if (parsed.next != end) return null
        return parsed.text
    }

    private fun rawField(json: String, name: String): String? {
        var i = 0
        while (i < json.length) {
            if (json[i] != '"') {
                i++
                continue
            }
            val key = readString(json, i) ?: return null
            var j = key.next
            while (j < json.length && json[j].isWhitespace()) j++
            if (j >= json.length || json[j] != ':' || key.text != name) {
                i = key.next
                continue
            }
            j++
            while (j < json.length && json[j].isWhitespace()) j++
            if (j >= json.length) return null
            return if (json[j] == '"') {
                val text = readString(json, j) ?: return null
                json.substring(j, text.next)
            } else {
                val end = json.indexOfAny(charArrayOf(',', '}'), j).let { if (it < 0) json.length else it }
                json.substring(j, end).trim()
            }
        }
        return null
    }

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '\\') {
                out.append(ch)
                i++
                continue
            }
            if (i + 1 >= value.length) break
            when (val esc = value[i + 1]) {
                '"', '\\', '/' -> out.append(esc)
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    if (i + 5 >= value.length) return out.toString()
                    val code = value.substring(i + 2, i + 6).toIntOrNull(16) ?: return out.toString()
                    out.append(code.toChar())
                    i += 6
                    continue
                }
                else -> out.append(esc)
            }
            i += 2
        }
        return out.toString()
    }

    private data class Piece(val text: String, val next: Int)

    private fun reserialize(json: String, start: Int): Piece? {
        if (start >= json.length) return null
        return when (json[start]) {
            '{' -> reserializeObject(json, start)
            '[' -> reserializeArray(json, start)
            '"' -> {
                val quoted = readString(json, start) ?: return null
                Piece(string(quoted.text), quoted.next)
            }
            else -> {
                var i = start
                while (i < json.length && json[i] !in ",}]" && !json[i].isWhitespace()) i++
                val token = json.substring(start, i)
                if (!literalOk(token)) return null
                Piece(token, i)
            }
        }
    }

    private fun reserializeObject(json: String, start: Int): Piece? {
        if (json.getOrNull(start) != '{') return null
        var i = start + 1
        val fields = LinkedHashMap<String, String>()
        while (i < json.length) {
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == '}') return Piece(renderObject(fields), i + 1)
            val key = readString(json, i) ?: return null
            i = key.next
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') return null
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            val value = reserialize(json, i) ?: return null
            fields[key.text] = value.text
            i = value.next
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == ',') {
                i++
                continue
            }
            if (i < json.length && json[i] == '}') return Piece(renderObject(fields), i + 1)
            return null
        }
        return null
    }

    private fun reserializeArray(json: String, start: Int): Piece? {
        if (json.getOrNull(start) != '[') return null
        var i = start + 1
        val items = mutableListOf<String>()
        while (i < json.length) {
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == ']') {
                return Piece(items.joinToString(prefix = "[", postfix = "]", separator = ","), i + 1)
            }
            val value = reserialize(json, i) ?: return null
            items += value.text
            i = value.next
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == ',') {
                i++
                continue
            }
            if (i < json.length && json[i] == ']') {
                return Piece(items.joinToString(prefix = "[", postfix = "]", separator = ","), i + 1)
            }
            return null
        }
        return null
    }

    private fun renderObject(fields: Map<String, String>): String {
        val out = StringBuilder()
        out.append('{')
        var first = true
        for ((key, value) in fields) {
            if (!first) out.append(',')
            first = false
            out.append(string(key))
            out.append(':')
            out.append(value)
        }
        out.append('}')
        return out.toString()
    }

    private fun literalOk(token: String): Boolean {
        if (token == "true" || token == "false" || token == "null") return true
        return token.matches(Regex("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?"))
    }

    private data class Slice(val text: String, val next: Int)

    private fun readValue(json: String, start: Int): Slice? {
        if (start >= json.length) return null
        if (json[start] == '"') {
            val text = readString(json, start) ?: return null
            return Slice(json.substring(start, text.next), text.next)
        }
        if (json[start] == '{' || json[start] == '[') {
            val end = skipContainer(json, start) ?: return null
            return Slice(json.substring(start, end), end)
        }
        var i = start
        while (i < json.length && json[i] != ',' && json[i] != '}' && json[i] != ']') i++
        return Slice(json.substring(start, i).trim(), i)
    }

    private fun skipContainer(json: String, start: Int): Int? {
        val open = json[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var i = start
        while (i < json.length) {
            if (json[i] == '"') {
                val text = readString(json, i) ?: return null
                i = text.next
                continue
            }
            if (json[i] == open) depth++
            if (json[i] == close) {
                depth--
                if (depth == 0) return i + 1
            }
            i++
        }
        return null
    }

    private data class Quoted(val text: String, val next: Int)

    private fun readString(json: String, openQuote: Int): Quoted? {
        if (openQuote >= json.length || json[openQuote] != '"') return null
        val raw = StringBuilder()
        var i = openQuote + 1
        while (i < json.length) {
            val ch = json[i]
            if (ch == '\\') {
                if (i + 1 >= json.length) return null
                raw.append(ch)
                raw.append(json[i + 1])
                if (json[i + 1] == 'u' && i + 5 < json.length) {
                    raw.append(json.substring(i + 2, i + 6))
                    i += 6
                } else {
                    i += 2
                }
                continue
            }
            if (ch == '"') return Quoted(unescape(raw.toString()), i + 1)
            raw.append(ch)
            i++
        }
        return null
    }
}
