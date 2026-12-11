package kr.moon.faceswap.ai

import java.io.File
import java.io.RandomAccessFile

/**
 * .onnx 파일에서 마지막 initializer(inswapper 의 `emap`, 512×512 변환 행렬)를 읽는다.
 *
 * protobuf 규약:
 *  ModelProto.graph = 7
 *  GraphProto.initializer = 5
 *  TensorProto { dims = 1 (repeated int64), data_type = 2, float_data = 4, raw_data = 9, name = 8 }
 *
 * 파일이 550MB 라도 필요한 구간만 seek 로 건너뛰므로 메모리를 거의 쓰지 않는다.
 */
object OnnxProto {

    class TensorData(val dims: IntArray, val dataType: Int, val name: String, val floats: FloatArray) {
        fun shapeLabel(): String = dims.joinToString(prefix = "[", postfix = "]")
    }

    /** 마지막 initializer. 없거나 읽을 수 없으면 null. */
    fun lastInitializer(file: File): TensorData? {
        if (!file.exists() || file.length() <= 0L) return null
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            var pos = 0L
            var graphStart = -1L
            var graphEnd = -1L
            while (pos < len) {
                val key = readVarint(raf, pos) ?: break
                pos = key.next
                val field = (key.value ushr 3).toInt()
                val wire = (key.value and 7L).toInt()
                if (wire == 2) {
                    val ln = readVarint(raf, pos) ?: break
                    pos = ln.next
                    if (field == 7) {
                        graphStart = pos
                        graphEnd = pos + ln.value
                    }
                    pos += ln.value
                } else {
                    pos = skipFixed(raf, pos, wire) ?: break
                }
            }
            if (graphStart < 0 || graphEnd <= graphStart) return null

            var lastStart = -1L
            var lastEnd = -1L
            pos = graphStart
            while (pos < graphEnd) {
                val key = readVarint(raf, pos) ?: break
                pos = key.next
                val field = (key.value ushr 3).toInt()
                val wire = (key.value and 7L).toInt()
                if (wire == 2) {
                    val ln = readVarint(raf, pos) ?: break
                    pos = ln.next
                    if (field == 5) {
                        lastStart = pos
                        lastEnd = pos + ln.value
                    }
                    pos += ln.value
                } else {
                    pos = skipFixed(raf, pos, wire) ?: break
                }
            }
            if (lastStart < 0) return null
            return parseTensor(raf, lastStart, lastEnd)
        }
    }

    /** inswapper 의 emap(512×512) 을 float 배열로. 형식이 다르면 null. */
    fun readEmap(file: File, size: Int = 512): FloatArray? {
        val t = lastInitializer(file) ?: return null
        if (t.dims.size != 2 || t.dims[0] != size || t.dims[1] != size) return null
        if (t.floats.size != size * size) return null
        return t.floats
    }

    /** 이름으로 initializer 찾기(테스트·검증용). */
    fun initializers(file: File, limit: Int = 64): List<TensorData> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<TensorData>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            var pos = 0L
            var gs = -1L
            var ge = -1L
            while (pos < len) {
                val key = readVarint(raf, pos) ?: break
                pos = key.next
                val field = (key.value ushr 3).toInt()
                val wire = (key.value and 7L).toInt()
                if (wire == 2) {
                    val ln = readVarint(raf, pos) ?: break
                    pos = ln.next
                    if (field == 7) {
                        gs = pos
                        ge = pos + ln.value
                    }
                    pos += ln.value
                } else {
                    pos = skipFixed(raf, pos, wire) ?: break
                }
            }
            if (gs < 0) return emptyList()
            pos = gs
            while (pos < ge && out.size < limit) {
                val key = readVarint(raf, pos) ?: break
                pos = key.next
                val field = (key.value ushr 3).toInt()
                val wire = (key.value and 7L).toInt()
                if (wire == 2) {
                    val ln = readVarint(raf, pos) ?: break
                    pos = ln.next
                    if (field == 5) {
                        parseTensor(raf, pos, pos + ln.value)?.let { out.add(it) }
                    }
                    pos += ln.value
                } else {
                    pos = skipFixed(raf, pos, wire) ?: break
                }
            }
        }
        return out
    }

    private class Varint(val value: Long, val next: Long)

    private fun readVarint(raf: RandomAccessFile, start: Long): Varint? {
        if (start >= raf.length()) return null
        raf.seek(start)
        var result = 0L
        var shift = 0
        var pos = start
        while (true) {
            val b = raf.read()
            if (b < 0) return null
            pos++
            result = result or ((b.toLong() and 0x7F) shl shift)
            if (b and 0x80 == 0) return Varint(result, pos)
            shift += 7
            if (shift > 63) return null
        }
    }

    private fun skipFixed(raf: RandomAccessFile, pos: Long, wire: Int): Long? = when (wire) {
        0 -> readVarint(raf, pos)?.next
        1 -> pos + 8
        5 -> pos + 4
        else -> null
    }

    private fun parseTensor(raf: RandomAccessFile, start: Long, end: Long): TensorData? {
        var pos = start
        val dims = ArrayList<Int>()
        var dtype = 0
        var name = ""
        var rawStart = -1L
        var rawLen = 0L
        var floatStart = -1L
        var floatLen = 0L
        while (pos < end) {
            val key = readVarint(raf, pos) ?: break
            pos = key.next
            val field = (key.value ushr 3).toInt()
            val wire = (key.value and 7L).toInt()
            when {
                wire == 0 -> {
                    val v = readVarint(raf, pos) ?: break
                    pos = v.next
                    when (field) {
                        1 -> dims.add(v.value.toInt())
                        2 -> dtype = v.value.toInt()
                    }
                }
                wire == 2 -> {
                    val ln = readVarint(raf, pos) ?: break
                    pos = ln.next
                    when (field) {
                        8 -> name = readString(raf, pos, ln.value)
                        9 -> {
                            rawStart = pos
                            rawLen = ln.value
                        }
                        4 -> {
                            floatStart = pos
                            floatLen = ln.value
                        }
                    }
                    pos += ln.value
                }
                else -> pos = skipFixed(raf, pos, wire) ?: break
            }
            if (pos < 0) break
        }
        val count = dims.fold(1L) { acc, d -> acc * d }
        val floats: FloatArray = when {
            rawStart >= 0 && rawLen > 0 -> readFloats(raf, rawStart, rawLen, dtype, count)
            floatStart >= 0 && floatLen > 0 -> readFloats(raf, floatStart, floatLen, 1, count)
            else -> FloatArray(0)
        }
        return TensorData(dims.toIntArray(), dtype, name, floats)
    }

    private fun readFloats(raf: RandomAccessFile, start: Long, len: Long, dtype: Int, count: Long): FloatArray {
        if (start < 0 || len <= 0) return FloatArray(0)
        val bytes = ByteArray(len.toInt())
        raf.seek(start)
        raf.readFully(bytes)
        return when (dtype) {
            1 -> {
                val n = (len / 4).toInt()
                val out = FloatArray(n)
                for (i in 0 until n) {
                    val b0 = bytes[i * 4].toInt() and 0xFF
                    val b1 = bytes[i * 4 + 1].toInt() and 0xFF
                    val b2 = bytes[i * 4 + 2].toInt() and 0xFF
                    val b3 = bytes[i * 4 + 3].toInt() and 0xFF
                    out[i] = Float.fromBits(b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24))
                }
                out
            }
            10 -> {
                val n = (len / 2).toInt()
                val out = FloatArray(n)
                for (i in 0 until n) {
                    val lo = bytes[i * 2].toInt() and 0xFF
                    val hi = bytes[i * 2 + 1].toInt() and 0xFF
                    out[i] = halfToFloat((hi shl 8) or lo)
                }
                out
            }
            11 -> { // double
                val n = (len / 8).toInt()
                val out = FloatArray(n)
                for (i in 0 until n) {
                    var bits = 0L
                    for (k in 0 until 8) {
                        bits = bits or ((bytes[i * 8 + k].toLong() and 0xFF) shl (8 * k))
                    }
                    out[i] = java.lang.Double.longBitsToDouble(bits).toFloat()
                }
                out
            }
            else -> if (count > 0) FloatArray(0) else FloatArray(0)
        }
    }

    private fun readString(raf: RandomAccessFile, start: Long, len: Long): String {
        if (len <= 0 || len > 4096) return ""
        val bytes = ByteArray(len.toInt())
        raf.seek(start)
        raf.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    /** IEEE754 half → float. */
    fun halfToFloat(h: Int): Float {
        val sign = (h ushr 15) and 0x1
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF
        val value: Float = when {
            exp == 0 -> (mant.toFloat() / 1024f) * Math.pow(2.0, -14.0).toFloat()
            exp == 31 -> if (mant == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> (1f + mant.toFloat() / 1024f) * Math.pow(2.0, (exp - 15).toDouble()).toFloat()
        }
        return if (sign == 1) -value else value
    }
}
