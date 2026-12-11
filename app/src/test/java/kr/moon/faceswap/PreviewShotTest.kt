package kr.moon.faceswap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import kr.moon.faceswap.core.SheetInfo
import kr.moon.faceswap.core.SheetSlot
import kr.moon.faceswap.media.PosterFrame
import kr.moon.faceswap.media.SavedVideo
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
 * v2.2 미리보기용 4컷 — 실제 폰 화면(360dp · 글꼴 1.25배)에서 필요한 위치까지 스크롤해 담는다.
 * 결과 PNG 는 `build/shots-narrow/v22p-*.png` 에 남고, 합성 스크립트가
 * `downloads/FaceSwap_Mobile_v2.2_preview.png` 로 묶는다.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h760dp-xxhdpi", fontScale = 1.25f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewShotTest {

    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity
    private lateinit var screen: FaceSwapScreen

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
        screen = activity.screenForTest()
    }

    @After
    fun tearDown() {
        MainActivity.testMode = false
        if (this::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun layout() {
        val dm = activity.resources.displayMetrics
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun findScroll(v: View): ScrollView? {
        if (v is ScrollView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findScroll(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    /** [id] 뷰가 화면 위쪽 [offsetDp] 지점에 오도록 스크롤. */
    private fun scrollTo(id: Int, offsetDp: Int) {
        layout()
        val target = activity.findViewById<View>(id) ?: return
        val scroll = findScroll(activity.window.decorView) ?: return
        var y = 0
        var v: View? = target
        while (v != null && v !== scroll) {
            y += v.top
            v = v.parent as? View
        }
        scroll.scrollTo(0, (y - Ui.dp(activity, offsetDp.toFloat())).coerceAtLeast(0))
        layout()
    }

    private fun scrollToBottom() {
        layout()
        val scroll = findScroll(activity.window.decorView) ?: return
        val child = scroll.getChildAt(0) ?: return
        scroll.scrollTo(0, (child.height - scroll.height).coerceAtLeast(0))
        layout()
    }

    private fun shot(name: String): File {
        val dm = activity.resources.displayMetrics
        val decor = activity.window.decorView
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

    private fun assertNoEllipsis() {
        val bad = ArrayList<String>()
        for (tv in texts(activity.window.decorView)) {
            if (tv.text.isNullOrEmpty()) continue
            val lay = tv.layout ?: continue
            for (line in 0 until lay.lineCount) if (lay.getEllipsisCount(line) > 0) bad.add(tv.text.toString())
        }
        assertTrue("말줄임: $bad", bad.isEmpty())
    }

    private fun slot(index: Int, yaw: Float): SheetSlot = SheetSlot(
        id = "s$index",
        yaw = yaw,
        embedding = FloatArray(512) { (it % 13).toFloat() },
        latent = FloatArray(512) { (it % 13).toFloat() },
        thumb = TestArt.facePhotoArgb(96, 120),
        thumbWidth = 96,
        thumbHeight = 120,
    )

    private fun fill(faceCount: Int) {
        val yaws = when (faceCount) {
            4 -> floatArrayOf(-0.40f, -0.05f, 0.12f, 0.40f)
            6 -> floatArrayOf(-0.45f, -0.22f, -0.04f, 0.10f, 0.26f, 0.46f)
            else -> FloatArray(faceCount) { (it - (faceCount + 1) / 2f) * 0.13f }
        }
        screen.showModelState(true, "AI 모델 준비 완료 · 736MB · 이후 완전 오프라인")
        activity.setSheetForTest(
            yaws.indices.map { slot(it + 1, yaws[it]) },
            "시트 이미지에서 얼굴 ${faceCount}개를 찾아 담았습니다 · 이름을 넣고 저장해 두세요",
        )
        activity.setPosterForTest(PosterFrame(TestArt.videoFrameArgb(480, 640), 480, 640), TestArt.meta())
        screen.update { it.copy(engineReady = true, modelReady = true) }
        screen.setPreview(TestArt.videoFrame(240, 320), "AI 합성 미리보기 · 얼굴 1개 · 이 프레임 620ms", Ui.MINT)
        screen.setStatus("AI 합성 결과 — 마음에 들면 시작하세요", Ui.MINT)
    }

    @Test
    fun shot1PresetAndPreview() {
        fill(4)
        screen.selectPreset("빠름")
        layout()
        val file = shot("v22p-1-main.png")
        assertTrue(file.length() > 10_000)
        assertNoEllipsis()
        assertTrue(screen.screenText().contains("빠름"))
    }

    @Test
    fun shot2CharacterSheetFourFaces() {
        fill(4)
        screen.selectPreset("빠름")
        scrollTo(FaceSwapScreen.ID_SHEET_GRID, 120)
        val file = shot("v22p-2-sheet.png")
        assertTrue(file.length() > 10_000)
        assertNoEllipsis()
        assertTrue("4칸", screen.screenText().contains("4/6"))
    }

    @Test
    fun shot3SheetSplitAndSavedList() {
        fill(6)
        screen.selectPreset("균형")
        activity.setSavedSheetsForTest(
            listOf(
                SheetInfo("내 얼굴", "내 얼굴", 4, 2_000L),
                SheetInfo("가족 시트", "가족 시트", 6, 1_000L),
            ),
        )
        screen.setStatus("2×2로 4칸을 담았습니다 · 이름을 넣고 저장해 두세요", Ui.MINT)
        scrollTo(FaceSwapScreen.ID_SPLIT_ROW, 210)
        val file = shot("v22p-3-split.png")
        assertTrue(file.length() > 10_000)
        assertNoEllipsis()
        val all = screen.screenText()
        assertTrue("격자 분할 버튼", all.contains("2×2") && all.contains("1×4"))
        assertTrue("저장 목록", all.contains("내 얼굴"))
    }

    @Test
    fun shot4ResultWithSampledFrames() {
        fill(4)
        activity.showResultForTest(
            SavedVideo(null, null, "Movies/FaceSwapMobile/faceswap_20261211_140233.mp4", 6_800_000),
            "원본 3600프레임 중 1800프레임 합성 · 15fps",
        )
        scrollToBottom()
        val file = shot("v22p-4-result.png")
        assertTrue(file.length() > 10_000)
        assertNoEllipsis()
        assertTrue(screen.screenText().contains("1800프레임"))
    }
}
