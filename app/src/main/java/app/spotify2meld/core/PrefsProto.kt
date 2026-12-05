package app.spotify2meld.core

/**
 * Reads string values from an AndroidX DataStore preferences file (settings.preferences_pb),
 * which is what Meld stores its settings in, including its Spotify login cookie.
 *
 * Format: PreferenceMap { map<string, Value> preferences = 1; }, Value.string = field 5.
 */
object PrefsProto {
    fun strings(bytes: ByteArray): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val top = Reader(bytes, 0, bytes.size)
        while (top.more()) {
            val (field, wire) = top.tag()
            if (field == 1 && wire == 2) {
                val entry = top.sub()
                var key: String? = null
                var value: String? = null
                while (entry.more()) {
                    val (f, w) = entry.tag()
                    when {
                        f == 1 && w == 2 -> key = entry.string()
                        f == 2 && w == 2 -> {
                            val v = entry.sub()
                            while (v.more()) {
                                val (vf, vw) = v.tag()
                                if (vf == 5 && vw == 2) value = v.string() else v.skip(vw)
                            }
                        }
                        else -> entry.skip(w)
                    }
                }
                if (key != null && value != null) out[key] = value
            } else top.skip(wire)
        }
        return out
    }

    private class Reader(val b: ByteArray, var pos: Int, val end: Int) {
        fun more() = pos < end
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                val x = b[pos++].toInt() and 0xFF
                result = result or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
            }
        }
        fun tag(): Pair<Int, Int> { val t = varint(); return (t ushr 3).toInt() to (t and 7).toInt() }
        fun sub(): Reader { val len = varint().toInt(); val r = Reader(b, pos, pos + len); pos += len; return r }
        fun string(): String { val r = sub(); return String(b, r.pos, r.end - r.pos, Charsets.UTF_8) }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> pos += varint().toInt()
                5 -> pos += 4
                else -> pos = end
            }
        }
    }
}
