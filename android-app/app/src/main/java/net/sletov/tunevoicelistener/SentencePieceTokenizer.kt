package net.sletov.tunevoicelistener

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal SentencePiece unigram tokenizer loader/decoder.
 * Supports the common case used by GigaAM (sentencepiece .model protobuf).
 *
 * This is a small self-contained decoder: it parses the sentencepiece ModelProto
 * enough to map id -> piece and decode with the standard "▁" whitespace rule.
 */
class SentencePieceTokenizer(modelFile: File) {
    private val pieces: List<String>

    init {
        val bytes = modelFile.readBytes()
        pieces = parsePieces(bytes)
        if (pieces.isEmpty()) error("Failed to parse SentencePiece model: ${modelFile.name}")
    }

    fun size(): Int = pieces.size

    fun decode(ids: List<Int>): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id < 0 || id >= pieces.size) continue
            val p = pieces[id]
            // SentencePiece uses U+2581 (▁) for space
            sb.append(p.replace('▁', ' '))
        }
        // mimic python tokenizer.decode behavior roughly
        return sb.toString().replaceFirst(Regex("^ "), "")
    }

    private fun parsePieces(bytes: ByteArray): List<String> {
        // Very small protobuf parser for sentencepiece_model.proto:
        // ModelProto { repeated SentencePiece pieces = 1; }
        // SentencePiece { optional string piece = 1; optional float score = 2; optional Type type = 3; }
        val out = ArrayList<Pair<Int, String>>() // (index by appearance)
        var i = 0
        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (i < bytes.size) {
                val b = bytes[i++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) break
            }
            return result
        }
        fun readLen(): Int = readVarint().toInt()
        while (i < bytes.size) {
            val tag = readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            if (field == 1 && wire == 2) { // pieces (embedded message)
                val len = readLen()
                val end = i + len
                var piece: String? = null
                // parse embedded message
                while (i < end) {
                    val t = readVarint().toInt()
                    val f = t ushr 3
                    val w = t and 7
                    when {
                        f == 1 && w == 2 -> {
                            val l = readLen()
                            piece = String(bytes, i, l, Charsets.UTF_8)
                            i += l
                        }
                        w == 0 -> readVarint()
                        w == 1 -> i += 8
                        w == 2 -> { val l = readLen(); i += l }
                        w == 5 -> i += 4
                        else -> { i = end; break }
                    }
                }
                if (piece != null) out.add(out.size to piece)
                i = end
            } else {
                when (wire) {
                    0 -> readVarint()
                    1 -> i += 8
                    2 -> { val l = readLen(); i += l }
                    5 -> i += 4
                    else -> break
                }
            }
        }
        return out.map { it.second }
    }
}
