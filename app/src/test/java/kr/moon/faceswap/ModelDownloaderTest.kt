package kr.moon.faceswap

import kr.moon.faceswap.ai.DownloadCancelled
import kr.moon.faceswap.ai.DownloadProgress
import kr.moon.faceswap.ai.HttpReply
import kr.moon.faceswap.ai.HttpSource
import kr.moon.faceswap.ai.ModelDownloader
import kr.moon.faceswap.ai.ModelFile
import kr.moon.faceswap.ai.ModelRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/** 모델 다운로드 — 진행률·이어받기(Range)·검증·다른 주소 재시도. */
class ModelDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 로컬 대역 HTTP 서버(Range 지원). */
    private class FakeHttp(
        private val bodies: MutableMap<String, ByteArray> = LinkedHashMap(),
        var supportRange: Boolean = true,
    ) : HttpSource {
        val requests = ArrayList<Pair<String, Long>>()
        var failFirst = 0

        override fun get(url: String, from: Long): HttpReply {
            requests.add(url to from)
            if (failFirst > 0) {
                failFirst--
                return HttpReply(500, 0, ByteArrayInputStream(ByteArray(0))) {}
            }
            val body = bodies[url] ?: return HttpReply(404, 0, ByteArrayInputStream(ByteArray(0))) {}
            if (from > 0 && supportRange) {
                if (from >= body.size) return HttpReply(416, 0, ByteArrayInputStream(ByteArray(0))) {}
                val slice = body.copyOfRange(from.toInt(), body.size)
                return HttpReply(206, slice.size.toLong(), ByteArrayInputStream(slice)) {}
            }
            return HttpReply(200, body.size.toLong(), ByteArrayInputStream(body)) {}
        }
    }

    private fun file(key: String, bytes: Long, urls: List<String>, deep: Boolean = false) = ModelFile(
        key = key,
        fileName = "$key.onnx",
        label = "테스트 모델 $key",
        urls = urls,
        expectedBytes = bytes,
        minBytes = bytes,
        deepCheck = deep,
    )

    private fun bytes(n: Int, seed: Int = 7): ByteArray = ByteArray(n) { ((it * 31 + seed) and 0xFF).toByte() }

    @Test
    fun downloadsAllFilesAndReportsProgress() {
        val a = bytes(4096, 1)
        val b = bytes(8192, 2)
        val fa = file("detector", a.size.toLong(), listOf("http://x/a"))
        val fb = file("recognizer", b.size.toLong(), listOf("http://x/b"))
        val http = FakeHttp(mutableMapOf("http://x/a" to a, "http://x/b" to b))
        val repo = ModelRepository(tmp.newFolder("models"), listOf(fa, fb))
        val seen = ArrayList<DownloadProgress>()
        ModelDownloader(repo, http, listOf(fa, fb)).download({ seen.add(it) }, { false })

        assertTrue(repo.ready())
        assertEquals(a.size.toLong(), repo.file(fa).length())
        assertTrue(repo.file(fb).readBytes().contentEquals(b))
        assertEquals(1f, seen.last().overall, 1e-6f)
        assertTrue(seen.last().done)
        // 진행률은 줄어들지 않는다
        var prev = -1f
        for (p in seen) {
            assertTrue("진행률 감소 ${prev} → ${p.overall}", p.overall >= prev - 1e-6f)
            prev = p.overall
        }
        assertTrue(seen.any { it.text.contains("받는 중") })
    }

    @Test
    fun resumesFromPartialFile() {
        val body = bytes(10_000, 3)
        val f = file("detector", body.size.toLong(), listOf("http://x/a"))
        val dir = tmp.newFolder("models")
        File(dir, "detector.onnx.part").writeBytes(body.copyOfRange(0, 4000))
        val http = FakeHttp(mutableMapOf("http://x/a" to body))
        val repo = ModelRepository(dir, listOf(f))
        ModelDownloader(repo, http, listOf(f)).download({}, { false })

        assertEquals(4000L, http.requests.first().second)
        // .part 가 4000바이트 있었으므로 Range 요청이 나가고, 결과는 원본과 같아야 한다
        assertTrue(http.requests.any { it.second == 4000L })
        assertTrue(repo.file(f).readBytes().contentEquals(body))
    }

    @Test
    fun cancelKeepsPartialFileForResume() {
        val body = bytes(20_000, 4)
        val f = file("detector", body.size.toLong(), listOf("http://x/a"))
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        var calls = 0
        try {
            ModelDownloader(repo, FakeHttp(mutableMapOf("http://x/a" to body)), listOf(f))
                .download({ calls++ }, { calls >= 1 })
            throw AssertionError("취소 예외가 나야 한다")
        } catch (c: DownloadCancelled) {
            assertTrue("취소 표시", true)
        }
        assertFalse(repo.exists(f))
        assertTrue("이어받기용 .part 유지", repo.partFile(f).exists())
        assertTrue(repo.partFile(f).length() > 0)
    }

    @Test
    fun fallsBackToNextMirrorWhenFirstFails() {
        val body = bytes(3000, 5)
        val f = file("detector", body.size.toLong(), listOf("http://bad/a", "http://good/a"))
        val http = FakeHttp(mutableMapOf("http://good/a" to body))
        http.failFirst = 2 // 같은 주소 2회 실패 후 다음 주소
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        ModelDownloader(repo, http, listOf(f)).download({}, { false })
        assertTrue(repo.exists(f))
        assertTrue(http.requests.any { it.first == "http://good/a" })
    }

    @Test
    fun rejectsTruncatedFile() {
        val body = bytes(1000, 6)
        val f = file("detector", 2000, listOf("http://x/a"))
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        try {
            ModelDownloader(repo, FakeHttp(mutableMapOf("http://x/a" to body)), listOf(f))
                .download({}, { false })
            throw AssertionError("용량 부족으로 실패해야 한다")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("다운로드 실패"))
        }
        assertFalse(repo.exists(f))
    }

    @Test
    fun deepCheckRejectsFileWithoutEmap() {
        val bad = tinyOnnx(intArrayOf(2))
        val f = file("swapper", bad.size.toLong(), listOf("http://x/s"), deep = true)
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        try {
            ModelDownloader(repo, FakeHttp(mutableMapOf("http://x/s" to bad)), listOf(f))
                .download({}, { false })
            throw AssertionError("emap 검증에서 실패해야 한다")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("다운로드 실패"))
        }
        assertFalse("검증 실패 파일은 지운다", repo.file(f).exists())
    }

    @Test
    fun deepCheckAccepts512Emap() {
        val raw = floatBytes(512 * 512, 1f)
        val good = tinyOnnx(intArrayOf(512, 512), raw)
        val f = file("swapper", good.size.toLong(), listOf("http://x/s"), deep = true)
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        ModelDownloader(repo, FakeHttp(mutableMapOf("http://x/s" to good)), listOf(f)).download({}, { false })
        assertTrue(repo.exists(f))
    }

    @Test
    fun readyStateAndTexts() {
        val f = file("detector", 100, listOf("http://x/a"))
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        assertFalse(repo.ready())
        assertTrue(repo.statusText().contains("준비 필요"))
        File(repo.file(f).parentFile, f.fileName).writeBytes(ByteArray(200))
        assertTrue(repo.ready())
        assertTrue(repo.statusText().contains("준비 완료"))
        assertTrue(repo.statusText().contains("오프라인"))
    }

    @Test
    fun nothingToDoWhenAlreadyPresent() {
        val f = file("detector", 10, listOf("http://x/a"))
        val repo = ModelRepository(tmp.newFolder("models"), listOf(f))
        repo.file(f).writeBytes(ByteArray(20))
        val http = FakeHttp()
        var last: DownloadProgress? = null
        ModelDownloader(repo, http, listOf(f)).download({ last = it }, { false })
        assertTrue(http.requests.isEmpty())
        assertEquals(1f, last!!.overall, 1e-6f)
    }

    @Test
    fun partialRestartWhenServerIgnoresRange() {
        val body = bytes(5000, 9)
        val f = file("detector", body.size.toLong(), listOf("http://x/a"))
        val dir = tmp.newFolder("models")
        File(dir, "detector.onnx.part").writeBytes(ByteArray(3000)) // 잘못된 앞부분
        val http = FakeHttp(mutableMapOf("http://x/a" to body))
        http.supportRange = false
        val repo = ModelRepository(dir, listOf(f))
        ModelDownloader(repo, http, listOf(f)).download({}, { false })
        assertTrue(repo.file(f).readBytes().contentEquals(body))
    }

    @Test
    fun syntheticOnnxIsParsedByEmapReader() {
        val raw = floatBytes(512 * 512, 1f)
        val file = tmp.newFile("synthetic.onnx")
        file.writeBytes(tinyOnnx(intArrayOf(512, 512), raw))
        val emap = kr.moon.faceswap.ai.OnnxProto.readEmap(file)
        assertTrue("합성 ONNX 에서 emap 파싱", emap != null)
        assertEquals(512 * 512, emap!!.size)
        assertEquals(1f, emap[0], 1e-6f)
    }

    companion object {
        /** [count] 개 float32 를 little-endian 으로. */
        fun floatBytes(count: Int, value: Float): ByteArray {
            val bits = java.lang.Float.floatToRawIntBits(value)
            val out = ByteArray(count * 4)
            for (i in 0 until count) {
                out[i * 4] = (bits and 0xFF).toByte()
                out[i * 4 + 1] = ((bits shr 8) and 0xFF).toByte()
                out[i * 4 + 2] = ((bits shr 16) and 0xFF).toByte()
                out[i * 4 + 3] = ((bits shr 24) and 0xFF).toByte()
            }
            return out
        }

        /** 테스트용 최소 ONNX(ModelProto > graph > initializer) 바이트. */
        fun tinyOnnx(dims: IntArray, raw: ByteArray = ByteArray(4)): ByteArray {
            fun varint(v: Int): ByteArray {
                var value = v
                val out = ArrayList<Byte>()
                while (true) {
                    val b = value and 0x7F
                    value = value ushr 7
                    if (value == 0) {
                        out.add(b.toByte())
                        break
                    }
                    out.add((b or 0x80).toByte())
                }
                return out.toByteArray()
            }

            fun tag(field: Int, wire: Int) = varint((field shl 3) or wire)
            fun delimited(field: Int, payload: ByteArray): ByteArray =
                tag(field, 2) + varint(payload.size) + payload

            val tensor = ByteArray(0).toMutableList()
            for (d in dims) {
                tensor.addAll(tag(1, 0).toList())
                tensor.addAll(varint(d).toList())
            }
            tensor.addAll(tag(2, 0).toList())
            tensor.addAll(varint(1).toList()) // data_type = FLOAT
            tensor.addAll(delimited(9, raw).toList())
            val graph = delimited(5, tensor.toByteArray()) + delimited(2, "g".toByteArray())
            return delimited(7, graph)
        }
    }
}
