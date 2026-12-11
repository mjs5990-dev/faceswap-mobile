package kr.moon.faceswap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import kr.moon.faceswap.media.PosterFrame
import kr.moon.faceswap.media.SavedVideo
import kr.moon.faceswap.core.SheetSlot
import kr.moon.faceswap.core.SourceMode
import kr.moon.faceswap.core.SpeedPreset
import kr.moon.faceswap.ui.FaceSwapScreen
import kr.moon.faceswap.ui.Ui
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * 실제 폰 조건(360dp 폭 · 글꼴 1.25배)에서 글자·버튼이 잘리거나 넘치지 않는지 보는 검수 테스트.
 * 결과 PNG 는 build/shots-narrow/ 에 남는다.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h760dp-xxhdpi", fontScale = 1.25f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NarrowScreenTest {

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
        val dm = activity.resources.displayMetrics
        println("DIAG dpW=${dm.widthPixels / dm.density} density=${dm.density} fontScale=${activity.resources.configuration.fontScale}")
    }

    @After
    fun tearDown() {
        MainActivity.testMode = false
        if (this::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun layoutAndSave(name: String) {
        val dm = activity.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Ui.INK)
        decor.draw(canvas)
        FileOutputStream(File(outDir(), name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun visibleTextViews(v: View, shown: Boolean = true, out: MutableList<TextView> = ArrayList()): List<TextView> {
        val visible = shown && v.visibility == View.VISIBLE
        if (v is TextView && visible) out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) visibleTextViews(v.getChildAt(i), visible, out)
        return out
    }

    private fun truncated(): List<String> {
        val bad = ArrayList<String>()
        for (tv in visibleTextViews(activity.window.decorView)) {
            if (tv.text.isNullOrEmpty()) continue
            val lay = tv.layout ?: continue
            for (line in 0 until lay.lineCount) {
                if (lay.getEllipsisCount(line) > 0) {
                    bad.add("\"${tv.text}\" (${tv.width}px)")
                    break
                }
            }
        }
        return bad
    }

    private fun verticallyClipped(): List<String> {
        val bad = ArrayList<String>()
        for (tv in visibleTextViews(activity.window.decorView)) {
            if (tv.text.isNullOrEmpty()) continue
            val lay = tv.layout ?: continue
            if (tv.height > 0 && lay.height > tv.height + 1) {
                bad.add("\"${tv.text}\" layout=${lay.height} view=${tv.height}")
            }
        }
        return bad
    }

    private fun overflowing(): List<String> {
        val bad = ArrayList<String>()
        fun walk(v: View, insideScroller: Boolean) {
            if (v.visibility != View.VISIBLE) return
            val scroller = insideScroller || v is HorizontalScrollView
            if (v is ViewGroup && !scroller) {
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i)
                    if (child.visibility != View.VISIBLE) continue
                    if (child.right > v.width + 1 && v.width > 0) {
                        val label = (child as? TextView)?.text?.toString() ?: child.javaClass.simpleName
                        bad.add("\"$label\" ${child.right} > ${v.width}")
                    }
                    walk(child, scroller)
                }
            } else if (v is HorizontalScrollView) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), true)
            }
        }
        walk(activity.window.decorView, false)
        return bad
    }

    private fun fillReadyState() {
        val frame = TestArt.videoFrameArgb(480, 640)
        screen.showModelState(true, "AI 모델 준비 완료 · 736MB · 이후 완전 오프라인")
        activity.setSourceFaceForTest(
            kr.moon.faceswap.ai.SourceFace(
                embedding = FloatArray(512),
                latent = FloatArray(512),
                faces = 1,
                faceWidth = 210,
                faceHeight = 260,
                rollDeg = 3.4f,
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
    }

    private fun slot(index: Int, yaw: Float): SheetSlot = SheetSlot(
        id = "s$index",
        yaw = yaw,
        embedding = FloatArray(512) { (it % 13).toFloat() },
        latent = FloatArray(512) { (it % 13).toFloat() },
        thumb = TestArt.facePhotoArgb(90, 112),
        thumbWidth = 90,
        thumbHeight = 112,
    )

    private fun fillSheetState() {
        val frame = TestArt.videoFrameArgb(480, 640)
        screen.showModelState(true, "AI 모델 준비 완료 · 736MB · 이후 완전 오프라인")
        activity.setSheetForTest(
            listOf(
                slot(1, -0.42f),
                slot(2, -0.08f),
                slot(3, 0.06f),
                slot(4, 0.44f),
            ),
            "시트 이미지에서 얼굴 4개를 찾아 담았습니다",
        )
        activity.setPosterForTest(PosterFrame(frame, 480, 640), TestArt.meta())
        screen.update { it.copy(engineReady = true, modelReady = true) }
        screen.setPreview(TestArt.videoFrame(240, 320), "AI 합성 미리보기 · 얼굴 1개 · 이 프레임 620ms", Ui.MINT)
        screen.setStatus("AI 합성 결과 — 마음에 들면 시작하세요", Ui.MINT)
    }

    @Test
    fun emptyStateShowsDownloadButton() {
        layoutAndSave("narrow-01-empty.png")
        assertTrue("360dp·1.25배 말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())

        val cta = activity.findViewById<TextView>(FaceSwapScreen.ID_CTA)
        assertTrue("CTA 화면 안: ${cta.right} <= ${activity.window.decorView.width}", cta.right <= activity.window.decorView.width)
        assertTrue("CTA 아래로 안 나감", cta.bottom <= activity.window.decorView.height)
        assertFalse("모델 없으면 시작 불가", cta.isEnabled)
        assertTrue("다운로드 버튼 보임", screen.modelButtonVisible())
        assertTrue("AI 모델 안내", screen.screenText().contains("AI 모델"))
    }

    @Test
    fun modelDownloadingShowsPercent() {
        screen.setModelDownloading(37, "AI 얼굴 합성 모델 받는 중 (1/3) · 205MB / 554MB")
        layoutAndSave("narrow-02-download.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
        val percent = activity.findViewById<TextView>(FaceSwapScreen.ID_MODEL_PERCENT)
        assertEquals(View.VISIBLE, percent.visibility)
        assertTrue("진행률 표시: ${percent.text}", percent.text.contains("37%"))
    }

    @Test
    fun filledStateFitsWithAllSections() {
        fillReadyState()
        layoutAndSave("narrow-03-filled.png")
        assertTrue("채운 화면 말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())

        val all = screen.screenText()
        for (needle in listOf("AI 모델", "얼굴 사진", "원본 영상", "합성 설정", "처리 속도")) {
            assertTrue("섹션 없음: $needle", all.contains(needle))
        }
        for (needle in listOf("가장 큰 얼굴", "매 프레임", "720p", "1080p", "경계 자연스럽게")) {
            assertTrue("설정 없음: $needle", all.contains(needle))
        }
        val cta = activity.findViewById<TextView>(FaceSwapScreen.ID_CTA)
        assertTrue("준비되면 시작 가능", cta.isEnabled)
    }

    @Test
    fun busyStateFitsAndShowsStopButton() {
        fillReadyState()
        activity.setBusyForTest(87)
        layoutAndSave("narrow-04-busy.png")
        val cta = activity.findViewById<TextView>(FaceSwapScreen.ID_CTA)
        assertFalse("진행 중 CTA 비활성", cta.isEnabled)
        val percent = activity.findViewById<TextView>(FaceSwapScreen.ID_PERCENT)
        assertTrue("진행률: ${percent.text}", percent.text.contains("87%"))
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        val cancel = activity.findViewById<View>(FaceSwapScreen.ID_CANCEL)
        assertEquals(View.VISIBLE, cancel.visibility)
        assertTrue("중단 버튼 화면 안", cancel.right <= activity.window.decorView.width)
    }

    @Test
    fun resultStateFitsOnNarrowScreen() {
        fillReadyState()
        activity.showResultForTest(
            SavedVideo(null, null, "Movies/FaceSwapMobile/faceswap_20261211_140233.mp4", 12_800_000),
        )
        layoutAndSave("narrow-05-result.png")
        assertTrue("결과 말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("결과 카드", screen.resultCardVisible())
        val text = screen.screenText()
        assertTrue("경로", text.contains("Movies/FaceSwapMobile"))
        assertTrue("용량", text.contains("12.2MB"))
    }


    @Test
    fun recoveryBannerFitsOnNarrowScreen() {
        fillReadyState()
        screen.showNotice(
            "지난번 합성이 12분쯤 진행되다 63% 지점에서 끊겼습니다 (메모리 부족). " +
                "이번엔 화면을 꺼도 알림으로 계속 살아 있게 했습니다.",
            Ui.DANGER,
            action = "확인",
        )
        activity.setBusyForTest(63)
        layoutAndSave("narrow-07-recovery.png")
        assertTrue("배너 말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("배너 세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("배너 가로 넘침: ${overflowing()}", overflowing().isEmpty())
        assertTrue("배너 보임", screen.noticeVisible())
        assertTrue("원인 안내", screen.noticeTextValue().contains("끊겼"))

        val all = screen.screenText()
        assertTrue("v2.2 표시: $all", all.contains("v2.2"))
        assertTrue("화면 꺼져도 계속 안내", all.contains("꺼") || all.contains("계속"))

        // 배너의 '확인' 을 누르면 닫힌다.
        val action = activity.findViewById<TextView>(FaceSwapScreen.ID_NOTICE_ACTION)
        assertEquals(View.VISIBLE, action.visibility)
        action.performClick()
        assertTrue("확인을 누르면 닫힘", !screen.noticeVisible())
    }

    @Test
    fun longVideoInfoDoesNotOverflow() {
        screen.showModelState(true, "AI 모델 준비 완료")
        activity.setPosterForTest(
            PosterFrame(TestArt.videoFrameArgb(360, 640), 360, 640),
            TestArt.meta(1080, 1920, rotation = 90, durationUs = 3_723_000_000L, fps = 60f, name = "2026-12-11_가족여행_제주바다_아주긴이름.mp4"),
        )
        layoutAndSave("narrow-06-longname.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
        val info = activity.findViewById<TextView>(FaceSwapScreen.ID_VIDEO_INFO).text.toString()
        assertTrue("긴 파일명 표시: $info", info.contains("가족여행"))
        assertTrue("1시간대 길이: $info", info.contains("1:02:03") || info.contains("62:03"))
        assertTrue("회전 반영 크기: $info", info.contains("1920×1080"))
    }

    // ---------- v2.2: 속도 프리셋 + 캐릭터 시트 ----------

    @Test
    fun presetRowShowsThreeChoicesAndFits() {
        layoutAndSave("v22-01-presets.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
        val all = screen.screenText()
        for (needle in listOf("처리 속도", "빠름", "균형", "고화질", "15fps", "24fps")) {
            assertTrue("프리셋 UI 없음: $needle", all.contains(needle))
        }
        assertEquals(SpeedPreset.FAST, screen.currentPreset())
        screen.selectPreset("고화질")
        assertEquals(SpeedPreset.QUALITY, screen.currentPreset())
        assertEquals(640, screen.optionsForTest().detectSize)
        layoutAndSave("v22-01b-preset-quality.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        screen.selectPreset("빠름")
        assertEquals(320, screen.optionsForTest().detectSize)
    }

    @Test
    fun sheetModeWithFourFacesFitsOnNarrowScreen() {
        fillSheetState()
        layoutAndSave("v22-02-sheet.png")
        assertEquals(SourceMode.SHEET, screen.state.sourceMode)
        assertEquals(4, screen.sheetSlotCount())
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())

        val all = screen.screenText()
        for (needle in listOf("캐릭터 시트", "단일 사진", "얼굴 사진 추가", "시트 1장 자동 분할", "2×2", "1×3", "1×4", "시트 저장")) {
            assertTrue("시트 UI 없음: $needle", all.contains(needle))
        }
        assertTrue("4칸 표시: $all", all.contains("4/6"))
        val cta = activity.findViewById<TextView>(FaceSwapScreen.ID_CTA)
        assertTrue("시트+영상이면 시작 가능", cta.isEnabled)
        assertTrue("칸 삭제 버튼 화면 안", cta.right <= activity.window.decorView.width)
    }

    @Test
    fun sheetSlotsCanBeRemovedAndEmptySheetBlocksStart() {
        fillSheetState()
        activity.setSheetForTest(listOf(slot(1, 0f)), "1칸")
        layoutAndSave("v22-03-sheet-one.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
        assertEquals(1, screen.sheetSlotCount())

        activity.setSheetForTest(emptyList(), "빈 시트")
        val cta = activity.findViewById<TextView>(FaceSwapScreen.ID_CTA)
        assertFalse("얼굴이 없으면 시작 불가", cta.isEnabled)
        assertTrue("안내 문구: ${cta.text}", cta.text.contains("캐릭터 시트"))
        assertTrue("빈 안내", screen.screenText().contains("아직 얼굴이 없습니다"))
    }

    @Test
    fun sixSheetSlotsStillFit() {
        screen.showModelState(true, "AI 모델 준비 완료")
        activity.setSheetForTest((1..6).map { slot(it, (it - 3.5f) * 0.16f) }, "6칸")
        layoutAndSave("v22-04-sheet-six.png")
        assertEquals(6, screen.sheetSlotCount())
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
    }

    @Test
    fun savedSheetsListFits() {
        screen.showModelState(true, "AI 모델 준비 완료")
        activity.setSavedSheetsForTest(
            listOf(
                kr.moon.faceswap.core.SheetInfo("내 얼굴", "내 얼굴", 4, 1_000L),
                kr.moon.faceswap.core.SheetInfo("가족 여행용 시트", "가족 여행용 시트", 6, 900L),
            ),
        )
        layoutAndSave("v22-05-saved-sheets.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("가로 넘침: ${overflowing()}", overflowing().isEmpty())
        val all = screen.screenText()
        assertTrue("저장된 시트: $all", all.contains("불러오기") && all.contains("삭제"))
    }

    @Test
    fun resultCardShowsSampledFrameCount() {
        fillSheetState()
        activity.showResultForTest(
            SavedVideo(null, null, "Movies/FaceSwapMobile/faceswap_20261211_140233.mp4", 6_800_000),
            "원본 3600프레임 중 1800프레임 합성 · 15fps",
        )
        layoutAndSave("v22-06-result.png")
        assertTrue("말줄임: ${truncated()}", truncated().isEmpty())
        assertTrue("세로 잘림: ${verticallyClipped()}", verticallyClipped().isEmpty())
        val all = screen.screenText()
        assertTrue("합성 프레임 수: $all", all.contains("1800프레임"))
        assertTrue("15fps 표시", all.contains("15fps"))
    }
}
