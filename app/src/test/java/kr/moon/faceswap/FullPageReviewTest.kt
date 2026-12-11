package kr.moon.faceswap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kr.moon.faceswap.media.PosterFrame
import kr.moon.faceswap.ui.FaceSwapScreen
import kr.moon.faceswap.ui.Ui
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 세로로 긴 화면(스크롤 전체)을 한 장에 담아 섹션을 한눈에 검수한다.
 * 360dp 폭 · 글꼴 1.25배 조건.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h1900dp-xhdpi", fontScale = 1.25f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FullPageReviewTest {

    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    private fun outDir(): File {
        val dir = File(System.getProperty("shotDir", "build/shots-narrow"))
        dir.mkdirs()
        return dir
    }

    @Before
    fun setUp() {
        MainActivity.testMode = true
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
    }

    @After
    fun tearDown() {
        MainActivity.testMode = false
        if (this::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun shot(name: String): File {
        val dm = activity.resources.displayMetrics
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Ui.INK)
        decor.draw(canvas)
        val file = File(outDir(), name)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return file
    }

    private fun texts(v: View, out: MutableList<TextView> = ArrayList()): List<TextView> {
        if (v is TextView && v.visibility == View.VISIBLE) out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }

    @Test
    fun allSectionsRenderWithoutClipping() {
        val screen = activity.screenForTest()
        val frame = TestArt.videoFrameArgb(480, 640)
        screen.showModelState(true, "AI 모델 준비 완료 · 736MB · 이후 완전 오프라인")
        activity.setSourceFaceForTest(
            kr.moon.faceswap.ai.SourceFace(
                embedding = FloatArray(512),
                latent = FloatArray(512),
                faces = 1,
                faceWidth = 208,
                faceHeight = 262,
                rollDeg = 2.1f,
                preview = TestArt.facePhotoArgb(120, 150),
                previewWidth = 120,
                previewHeight = 150,
            ),
            TestArt.facePhoto(120, 150),
        )
        activity.setPosterForTest(PosterFrame(frame, 480, 640), TestArt.meta())
        screen.update { it.copy(engineReady = true, modelReady = true) }
        screen.setPreview(TestArt.videoFrame(240, 320), "AI 합성 미리보기 · 얼굴 1개 · 이 프레임 1240ms (검출 160ms + 추론 1080ms)", Ui.MINT)
        screen.setStatus("AI 합성 결과 — 마음에 들면 시작하세요", Ui.MINT)

        val file = shot("full-360-filled.png")
        assertTrue("전체 화면 PNG", file.length() > 10_000)

        val all = texts(activity.window.decorView).map { it.text.toString() }
        for (needle in listOf("AI 모델", "얼굴 사진", "원본 영상", "합성 설정", "처리 속도", "미리보기")) {
            assertTrue("섹션 없음: $needle", all.any { it.contains(needle) })
        }
        assertTrue("출력 정보", all.any { it.contains("480×640") && it.contains("fps") })
        assertTrue("예상 시간 안내", all.any { it.contains("예상") || it.contains("프레임") })

        val bad = ArrayList<String>()
        for (tv in texts(activity.window.decorView)) {
            val lay = tv.layout ?: continue
            for (line in 0 until lay.lineCount) if (lay.getEllipsisCount(line) > 0) bad.add(tv.text.toString())
        }
        assertTrue("말줄임: $bad", bad.isEmpty())
    }

    @Test
    fun emptyStateRenders() {
        activity.screenForTest().setStatus("AI 모델을 먼저 받아 주세요 (최초 1회, 이후 오프라인)", Ui.AMBER)
        val file = shot("full-360-empty.png")
        assertTrue(file.length() > 10_000)
    }
}
