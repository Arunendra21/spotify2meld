package app.spotify2meld.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class PrefsProtoTest {
    private fun ByteArrayOutputStream.varint(v: Int) { var x = v; while (x >= 0x80) { write((x and 0x7F) or 0x80); x = x ushr 7 }; write(x) }
    private fun ByteArrayOutputStream.field(tag: Int, bytes: ByteArray) { varint(tag); varint(bytes.size); write(bytes) }
    private fun msg(f: ByteArrayOutputStream.() -> Unit) = ByteArrayOutputStream().apply(f).toByteArray()

    /** Encodes entries the way AndroidX DataStore does: PreferenceMap{ map<string, Value> = 1 }. */
    private fun entry(key: String, value: ByteArray) = msg { field(0x0A, key.toByteArray()); field(0x12, value) }

    @Test fun readsStringsAndSkipsOtherTypes() {
        val strValue = msg { field(0x2A, "AQBxyz_long_cookie".toByteArray()) }  // Value.string (field 5)
        val boolValue = msg { varint(0x08); varint(1) }                        // Value.boolean (field 1)
        val longValue = msg { varint(0x20); varint(1_700_000_000) }            // Value.long (field 4)
        val bytes = msg {
            field(0x0A, entry("enableSpotify", boolValue))
            field(0x0A, entry("spotifySpDc", strValue))
            field(0x0A, entry("spotifyTokenExpiry", longValue))
            field(0x0A, entry("spotifyUsername", msg { field(0x2A, "Test User 🎵".toByteArray()) }))
        }
        val m = PrefsProto.strings(bytes)
        assertEquals("AQBxyz_long_cookie", m["spotifySpDc"])
        assertEquals("Test User 🎵", m["spotifyUsername"])
        assertEquals(2, m.size)
    }
}
