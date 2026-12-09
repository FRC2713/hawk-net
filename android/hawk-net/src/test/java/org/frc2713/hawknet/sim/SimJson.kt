package org.frc2713.hawknet.sim

/**
 * Minimal ordered JSON writer for simulator reports (key order is kept, so reports diff cleanly).
 * Values: null, Boolean, Number, String, Map<String, *>, Iterable<*>, IntArray, LongArray.
 */
internal object SimJson {
    fun write(value: Any?, indent: String = "  "): String = StringBuilder().also { append(it, value, indent, "") }.toString()

    private fun append(sb: StringBuilder, value: Any?, indent: String, pad: String) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value)
            is Double -> sb.append(if (value.isFinite()) round(value) else "null")
            is Float -> append(sb, value.toDouble(), indent, pad)
            is Number -> sb.append(value)
            is String -> string(sb, value)
            is Map<*, *> -> container(sb, '{', '}', value.entries.toList(), indent, pad) { e, p ->
                string(sb, e.key.toString())
                sb.append(": ")
                append(sb, e.value, indent, p)
            }
            is IntArray -> append(sb, value.toList(), indent, pad)
            is LongArray -> append(sb, value.toList(), indent, pad)
            is Iterable<*> -> {
                val items = value.toList()
                if (items.all { it == null || it is Number || it is Boolean }) {
                    // Numeric arrays on one line.
                    sb.append('[')
                    items.forEachIndexed { i, v -> if (i > 0) sb.append(", "); append(sb, v, indent, pad) }
                    sb.append(']')
                } else {
                    container(sb, '[', ']', items, indent, pad) { v, p -> append(sb, v, indent, p) }
                }
            }
            else -> string(sb, value.toString())
        }
    }

    private fun <T> container(
        sb: StringBuilder,
        open: Char,
        close: Char,
        items: List<T>,
        indent: String,
        pad: String,
        each: (T, String) -> Unit,
    ) {
        if (items.isEmpty()) {
            sb.append(open).append(close)
            return
        }
        val inner = pad + indent
        sb.append(open).append('\n')
        items.forEachIndexed { i, item ->
            sb.append(inner)
            each(item, inner)
            if (i < items.size - 1) sb.append(',')
            sb.append('\n')
        }
        sb.append(pad).append(close)
    }

    /** Six significant decimals is plenty for ratios and ms; keeps output stable and short. */
    private fun round(v: Double): String {
        if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) return v.toLong().toString()
        return java.math.BigDecimal(v).round(java.math.MathContext(6)).stripTrailingZeros().toPlainString()
    }

    private fun string(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }
}
