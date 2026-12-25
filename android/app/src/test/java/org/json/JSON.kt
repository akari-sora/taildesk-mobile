package org.json

/**
 * 單元測試用的 `org.json` 替身。Android 自帶這個套件，但 JVM 單元測試拿到的是一呼叫就丟例外的空殼；
 * 專案不加函式庫，所以這裡寫 App 用得到的那一小部分，行為照 Android 的版本
 * （例如 JSON 的 null 用 optString 讀出來是 "null" 這個字串）。只在測試的類別路徑上，不會進 App。
 */
class JSONException(message: String) : Exception(message)

class JSONObject() {
    internal val map = LinkedHashMap<String, Any?>()

    constructor(text: String) : this() {
        val value = Reader(text).document()
        if (value !is JSONObject) throw JSONException("not an object")
        map.putAll(value.map)
    }

    fun has(name: String): Boolean = map.containsKey(name)
    fun isNull(name: String): Boolean = map[name] == null || map[name] === NULL
    fun put(name: String, value: Any?): JSONObject = apply { if (value == null) map.remove(name) else map[name] = value }
    fun put(name: String, value: Boolean): JSONObject = apply { map[name] = value }
    fun put(name: String, value: Int): JSONObject = apply { map[name] = value }
    fun put(name: String, value: Long): JSONObject = apply { map[name] = value }
    fun put(name: String, value: Double): JSONObject = apply { map[name] = value }

    fun getString(name: String): String = map[name]?.toString() ?: throw JSONException("No value for $name")
    fun optString(name: String): String = map[name]?.toString() ?: ""
    fun optString(name: String, fallback: String?): String? = map[name]?.toString() ?: fallback
    fun optBoolean(name: String): Boolean = optBoolean(name, false)
    fun optBoolean(name: String, fallback: Boolean): Boolean = when (val value = map[name]) {
        is Boolean -> value
        is String -> value.lowercase().toBooleanStrictOrNull() ?: fallback
        else -> fallback
    }
    fun optInt(name: String): Int = optInt(name, 0)
    fun optInt(name: String, fallback: Int): Int = when (val value = map[name]) {
        is Number -> value.toInt()
        is String -> value.toDoubleOrNull()?.toInt() ?: fallback
        else -> fallback
    }
    fun optLong(name: String, fallback: Long): Long = when (val value = map[name]) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: fallback
        else -> fallback
    }
    fun optJSONObject(name: String): JSONObject? = map[name] as? JSONObject
    fun optJSONArray(name: String): JSONArray? = map[name] as? JSONArray

    override fun toString(): String =
        map.entries.joinToString(",", "{", "}") { (name, value) -> quote(name) + ":" + write(value) }

    companion object {
        @JvmField
        val NULL: Any = object : Any() {
            override fun toString() = "null"
        }

        internal fun write(value: Any?): String = if (value is String) quote(value) else value.toString()

        @JvmStatic
        fun quote(text: String?): String = buildString {
            append('"')
            for (char in text.orEmpty()) when {
                char == '"' || char == '\\' -> append('\\').append(char)
                char < ' ' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
            append('"')
        }
    }
}

class JSONArray() {
    internal val list = ArrayList<Any?>()

    constructor(text: String) : this() {
        val value = Reader(text).document()
        if (value !is JSONArray) throw JSONException("not an array")
        list.addAll(value.list)
    }

    fun length(): Int = list.size
    fun put(value: Any?): JSONArray = apply { list.add(value) }
    fun getString(index: Int): String =
        list.getOrNull(index)?.toString() ?: throw JSONException("Index $index out of range")
    fun optJSONObject(index: Int): JSONObject? = list.getOrNull(index) as? JSONObject
    override fun toString(): String = list.joinToString(",", "[", "]") { JSONObject.write(it) }
}

private class Reader(private val text: String) {
    private var at = 0

    fun document(): Any? = value()

    private fun fail(what: String): Nothing = throw JSONException("$what at character $at")

    private fun skipBlank() {
        while (at < text.length && text[at].isWhitespace()) at++
    }

    private fun take(char: Char): Boolean {
        skipBlank()
        if (text.getOrNull(at) != char) return false
        at++
        return true
    }

    private fun value(): Any? {
        skipBlank()
        return when (text.getOrNull(at) ?: fail("End of input")) {
            '{' -> obj()
            '[' -> array()
            '"' -> string()
            else -> literal()
        }
    }

    private fun obj(): JSONObject {
        take('{')
        val out = JSONObject()
        if (take('}')) return out
        do {
            skipBlank()
            if (text.getOrNull(at) != '"') fail("Expected a name")
            val name = string()
            if (!take(':')) fail("Expected ':'")
            out.map[name] = value()
        } while (take(','))
        if (!take('}')) fail("Unterminated object")
        return out
    }

    private fun array(): JSONArray {
        take('[')
        val out = JSONArray()
        if (take(']')) return out
        do out.list.add(value()) while (take(','))
        if (!take(']')) fail("Unterminated array")
        return out
    }

    private fun string(): String {
        at++
        val out = StringBuilder()
        while (true) {
            val char = text.getOrNull(at++) ?: fail("Unterminated string")
            when (char) {
                '"' -> return out.toString()
                '\\' -> when (val escaped = text.getOrNull(at++) ?: fail("Unterminated escape")) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000c')
                    'u' -> {
                        out.append(text.substring(at, at + 4).toInt(16).toChar())
                        at += 4
                    }
                    else -> out.append(escaped)
                }
                else -> out.append(char)
            }
        }
    }

    private fun literal(): Any? {
        val start = at
        while (at < text.length && text[at] !in ",]}" && !text[at].isWhitespace()) at++
        return when (val word = text.substring(start, at)) {
            "null" -> JSONObject.NULL
            "true" -> true
            "false" -> false
            else -> word.toIntOrNull() ?: word.toLongOrNull() ?: word.toDoubleOrNull() ?: fail("Bad value $word")
        }
    }
}
