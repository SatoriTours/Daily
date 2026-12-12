package com.dailysatori.service.i18n

/**
 * Runtime form of the translation resources: one `dotted.key<TAB>value` line per string.
 *
 * The bundle is prepared when the app is built (see the committed flat files next to the YAML), so startup
 * only splits lines instead of parsing YAML. [encode] and [decode] are inverses and both are covered
 * by tests that compare against the YAML parser.
 */
object I18nFlatBundle {
    private const val SEPARATOR = '\t'

    fun encode(parsed: Map<String, Any>): String {
        val out = StringBuilder()
        fun walk(key: String, value: Any?) {
            if (value is Map<*, *>) {
                value.forEach { (child, nested) -> walk(if (key.isEmpty()) child as String else "$key.$child", nested) }
                return
            }
            if (out.isNotEmpty()) out.append('\n')
            out.append(escape(key)).append(SEPARATOR).append(escape(value.toString()))
        }
        parsed.forEach { (key, value) -> walk(key, value) }
        return out.toString()
    }

    fun decode(bundle: String): Map<String, Any> {
        val root = LinkedHashMap<String, Any>()
        // The shipped 1,700+ strings share about 80 groups. Resolve each parent path only once.
        val groups = mutableMapOf<String, MutableMap<String, Any>>()
        val text = if ('\r' in bundle) bundle.replace("\r\n", "\n").replace('\r', '\n') else bundle
        var start = 0
        while (start < text.length) {
            val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            val row = start
            start = end + 1
            if (row == end) continue
            val separator = text.indexOf(SEPARATOR, row)
            require(separator > row && separator < end) { "Invalid translation row" }
            val key = unescape(text.substring(row, separator))
            val dot = key.lastIndexOf('.')
            val leaf = key.substring(dot + 1)
            require(leaf.isNotEmpty()) { "Empty translation key" }
            val group = if (dot < 0) root else {
                val prefix = key.substring(0, dot)
                groups.getOrPut(prefix) { resolveGroup(root, prefix) }
            }
            val value = unescape(text.substring(separator + 1, end))
            require(group.put(leaf, value) == null) { "Duplicate translation key" }
        }
        require(root.isNotEmpty()) { "Empty translation bundle" }
        return root
    }

    private fun resolveGroup(root: MutableMap<String, Any>, prefix: String): MutableMap<String, Any> {
        var group = root
        for (part in prefix.split('.')) {
            require(part.isNotEmpty()) { "Empty translation key" }
            val child = group.getOrPut(part) { LinkedHashMap<String, Any>() }
            require(child is MutableMap<*, *>) { "Conflicting translation keys" }
            @Suppress("UNCHECKED_CAST")
            group = child as MutableMap<String, Any>
        }
        return group
    }

    private fun escape(value: String): String = buildString(value.length) {
        value.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                '\r' -> append("\\r")
                else -> append(char)
            }
        }
    }

    private fun unescape(value: String): String {
        if (!value.contains('\\')) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char != '\\') {
                out.append(char)
                index++
                continue
            }
            when (value.getOrNull(index + 1)) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                '\\' -> out.append('\\')
                else -> error("Invalid translation escape")
            }
            index += 2
        }
        return out.toString()
    }
}
