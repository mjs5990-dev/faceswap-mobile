package kr.moon.faceswap.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import kr.moon.faceswap.core.CharacterSheet
import kr.moon.faceswap.core.FrameStep
import kr.moon.faceswap.core.OutputSpecs
import kr.moon.faceswap.core.Quality
import kr.moon.faceswap.core.SheetInfo
import kr.moon.faceswap.core.SheetSlot
import kr.moon.faceswap.core.SheetSplit
import kr.moon.faceswap.core.SourceMode
import kr.moon.faceswap.core.SpeedPreset
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.SwapState
import kr.moon.faceswap.core.TargetFace
import kr.moon.faceswap.core.Timeline
import kr.moon.faceswap.core.VideoMeta
import kr.moon.faceswap.media.SavedVideo
import java.util.Locale

/**
 * 얼굴 합성 v2.2 화면 —
 * 속도 프리셋 → AI 모델 → 얼굴(단일 사진 / 캐릭터 시트) → 원본 영상 → 미리보기 → 설정 → 합성.
 * 상태를 들고, 실제 작업은 콜백으로 액티비티에 넘긴다.
 */
class FaceSwapScreen(context: Context, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onDownloadModels()
        fun onCancelDownload()
        fun onPickFace()
        fun onPickVideo()

        /** 시트 이미지 1장을 골라 자동 분할. */
        fun onPickSheetImage()

        /** 캐릭터 시트에 얼굴 사진 1장 추가. */
        fun onPickSheetFace()

        /** 열어 둔 시트 이미지를 격자로 나누기. */
        fun onSplitSheet(grid: SheetSplit.Grid)

        fun onRemoveSheetSlot(index: Int)

        /** 이름을 붙여 로컬 저장. */
        fun onSaveSheet(name: String)

        fun onLoadSheet(id: String)
        fun onDeleteSheet(id: String)
        fun onSourceModeChange(mode: SourceMode)
        fun onOptionsChanged()
        fun onStartSwap()
        fun onCancel()
        fun onShare()
        fun onReset()

        /** 안내 배너의 '확인' — 오류 기록을 지우고 배너를 닫는다. */
        fun onNoticeAction()
    }

    var state: SwapState = SwapState()
        private set

    private val ctx = context
    val root: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Ui.INK)
    }

    // ---------- 미리보기 ----------
    val preview: ImageView = ImageView(context).apply {
        id = ID_PREVIEW
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    private val previewPlaceholder = TextView(context).apply {
        text = "AI 모델을 받고 얼굴 사진과 영상을 고르면\n여기에 실제 합성 결과가 먼저 보입니다"
        setTextColor(Ui.MUTED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(Ui.dp(context, 12f), 0, Ui.dp(context, 12f), 0)
    }

    private val previewNote = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_PREVIEW_NOTE
        text = "미리보기 대기"
        maxLines = 2
    }

    private val statusLabel = Ui.text(context, 11.5f, Ui.AMBER).apply {
        id = ID_STATUS
        text = "AI 모델부터 준비해 주세요"
        maxLines = 3
    }

    // ---------- 복구·안전모드 안내 배너 ----------
    private val noticeText = Ui.text(context, 11f, Ui.TEXT).apply {
        id = ID_NOTICE_TEXT
        maxLines = 8
    }
    private val noticeAction = Ui.text(context, 11.5f, Ui.MINT, true).apply {
        id = ID_NOTICE_ACTION
        text = "확인"
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(0, Ui.dp(context, 6f), 0, 0)
        isClickable = true
        isFocusable = true
        visibility = View.GONE
        setOnClickListener {
            hideNotice()
            callbacks.onNoticeAction()
        }
    }
    private val noticeBanner = LinearLayout(context).apply {
        id = ID_NOTICE
        orientation = LinearLayout.VERTICAL
        background = Ui.roundRect(Ui.SURFACE, 12f, Ui.AMBER, 1f, context)
        setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 8f))
        visibility = View.GONE
        addView(noticeText)
        addView(noticeAction, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
    }

    // ---------- 속도 프리셋 ----------
    private val presetInfo = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_PRESET_INFO
        text = "프레임을 15fps 로 샘플링하면 합성 횟수가 절반으로 줄어듭니다"
        maxLines = 2
    }

    private val presetRow = PresetRow(context).apply {
        id = ID_PRESET_ROW
        onSelected = { preset -> applyPreset(preset, notify = true) }
    }

    // ---------- AI 모델 카드 ----------
    private val modelStatus = Ui.text(context, 11f, Ui.MUTED).apply {
        id = ID_MODEL_STATUS
        text = "AI 모델 확인 중…"
        maxLines = 3
    }
    private val modelBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        id = ID_MODEL_PROGRESS
        max = 100
        visibility = View.GONE
        progressTintList = android.content.res.ColorStateList.valueOf(Ui.VIOLET)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.SURFACE2)
    }
    private val modelPercent = Ui.text(context, 10.5f, Ui.VIOLET, true).apply {
        id = ID_MODEL_PERCENT
        visibility = View.GONE
        text = "0%"
    }
    private val modelButton = Ui.text(context, 13f, Ui.MINT_DARK, true).apply {
        id = ID_MODEL_BUTTON
        text = "AI 딥페이크 모델 받기 (1회 · 약 745MB)"
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.MINT, 12f, null, 0f, context)
        setPadding(0, Ui.dp(context, 12f), 0, Ui.dp(context, 12f))
        isClickable = true
        isFocusable = true
        setOnClickListener { callbacks.onDownloadModels() }
    }
    private val modelNote = Ui.text(context, 10f, Ui.MUTED).apply {
        id = ID_MODEL_NOTE
        text = "한 번만 받으면 그 뒤로는 인터넷 없이 폰 안에서만 합성합니다."
        maxLines = 3
    }

    // ---------- 얼굴: 단일 사진 ----------
    private val faceThumb = ImageView(context).apply {
        id = ID_FACE_THUMB
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = Ui.roundRect(Ui.SURFACE2, 10f, Ui.STROKE, 1f, context)
    }
    private val faceEmpty = LinearLayout(context)
    private val faceLoaded = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val faceInfo = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_FACE_INFO
        maxLines = 2
    }

    // ---------- 얼굴: 캐릭터 시트 ----------
    private val modeRow = Ui.ChipRow(context, SourceMode.entries.map { it.label }).apply {
        id = ID_MODE_ROW
    }
    private val sheetBlock = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val sheetGrid = SheetGrid(context).apply { id = ID_SHEET_GRID }
    private val sheetEmptyHint = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_SHEET_HINT
        text = "아직 얼굴이 없습니다 — ‘얼굴 사진 추가’ 또는 ‘시트 1장 자동 분할’을 눌러 주세요"
        maxLines = 3
    }
    private val sheetInfo = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_SHEET_INFO
        text = "0/6칸 · 고개 각도에 맞춰 자동으로 골라 씁니다"
        maxLines = 2
    }
    private val sheetNameInput: EditText = Ui.input(context, "시트 이름 (예: 내 얼굴)").apply {
        id = ID_SHEET_NAME
        inputType = InputType.TYPE_CLASS_TEXT
        maxLines = 1
        isSingleLine = true
    }
    private val sheetSaveButton = Ui.text(context, 11.5f, Ui.MINT, true).apply {
        id = ID_SHEET_SAVE
        text = "시트 저장"
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.SURFACE2, 12f, Ui.MINT, 1f, context)
        setPadding(Ui.dp(context, 12f), Ui.dp(context, 11f), Ui.dp(context, 12f), Ui.dp(context, 11f))
        isClickable = true
        isFocusable = true
        setOnClickListener { callbacks.onSaveSheet(sheetNameInput.text.toString()) }
    }
    private val splitRow = Ui.ChipRow(context, SheetSplit.Grid.entries.map { it.label }).apply {
        id = ID_SPLIT_ROW
        action = true
        onSelected = { index -> callbacks.onSplitSheet(SheetSplit.Grid.entries[index]) }
    }
    private val savedSheetList = LinearLayout(context).apply {
        id = ID_SAVED_SHEETS
        orientation = LinearLayout.VERTICAL
    }

    // ---------- 원본 영상 ----------
    private val videoEmpty = LinearLayout(context)
    private val videoLoaded = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val videoInfo = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_VIDEO_INFO
        maxLines = 3
    }
    private val videoFrame = ImageView(context).apply {
        id = ID_VIDEO_FRAME
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = Ui.roundRect(Ui.SURFACE2, 10f, Ui.STROKE, 1f, context)
    }

    // ---------- 설정 ----------
    private val targetRow = Ui.ChipRow(context, TargetFace.entries.map { it.label })
    private val stepRow = Ui.ChipRow(context, FrameStep.entries.map { it.label })
    private val qualityRow = Ui.ChipRow(context, Quality.entries.map { it.label })
    private val featherChip = Ui.toggleChip(context).apply { id = ID_FEATHER; text = "◍ 경계 자연스럽게" }
    private val colorChip = Ui.toggleChip(context).apply { id = ID_COLOR; text = "🎨 색감 맞춤" }
    private val sharpenChip = Ui.toggleChip(context).apply { id = ID_SHARPEN; text = "✨ 선명하게" }

    private val estimateLabel = Ui.text(context, 10.5f, Ui.MUTED).apply {
        id = ID_ESTIMATE
        text = "영상을 고르면 예상 소요 시간을 계산합니다"
        maxLines = 3
    }
    private val engineNote = Ui.text(context, 10f, Ui.MUTED).apply {
        id = ID_ENGINE_NOTE
        text = "추론 가속: 기기에서 XNNPACK·NNAPI 를 먼저 시도하고, 안 되면 CPU 로 자동 전환"
        maxLines = 3
    }

    // ---------- 진행·결과 ----------
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        id = ID_PROGRESS
        max = 100
        visibility = View.GONE
        progressTintList = android.content.res.ColorStateList.valueOf(Ui.MINT)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.SURFACE2)
    }
    private val percentLabel = Ui.text(context, 11f, Ui.AMBER, true).apply {
        id = ID_PERCENT
        visibility = View.GONE
        text = "0%"
        maxLines = 2
    }
    private val cancelChip = Ui.text(context, 12.5f, Ui.TEXT, true).apply {
        id = ID_CANCEL
        text = "중단"
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.SURFACE2, 12f, Ui.DANGER, 1f, context)
        setPadding(Ui.dp(context, 16f), Ui.dp(context, 10f), Ui.dp(context, 16f), Ui.dp(context, 10f))
        isClickable = true
        isFocusable = true
        visibility = View.GONE
        setOnClickListener { callbacks.onCancel() }
    }
    private val cta = Ui.text(context, 15f, Ui.MINT_DARK, true).apply {
        id = ID_CTA
        text = "AI 얼굴 합성 시작"
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.MINT, 14f, null, 0f, context)
        setPadding(0, Ui.dp(context, 14f), 0, Ui.dp(context, 14f))
        isClickable = true
        isFocusable = true
        setOnClickListener { callbacks.onStartSwap() }
    }

    private val resultCard = buildResultCard()
    private var lastSaved: SavedVideo? = null
    private var busy = false
    private var sheetSlots: List<SheetSlot> = emptyList()
    private var savedSheets: List<SheetInfo> = emptyList()
    private var sheetImageReady = false

    /** 진행 중일 때 CTA 에 띄우는 문구(모델 받기 / 합성). */
    private var busyLabel = "합성 중 · 화면 꺼도 계속"

    init {
        root.addView(buildAppBar())
        root.addView(buildBody(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        root.addView(buildBottomBar())

        // 초기 선택값은 콜백을 부르지 않도록 리스너를 붙이기 전에 정한다.
        qualityRow.select(Quality.entries.indexOf(Quality.SD480).coerceAtLeast(0))
        targetRow.select(TargetFace.entries.indexOf(TargetFace.LARGEST).coerceAtLeast(0))
        stepRow.select(FrameStep.entries.indexOf(FrameStep.EVERY).coerceAtLeast(0))

        modeRow.onSelected = { index -> switchMode(SourceMode.entries[index], notify = true) }
        targetRow.onSelected = { index ->
            update { it.copy(options = it.options.copy(target = TargetFace.entries[index])) }
        }
        stepRow.onSelected = { index ->
            update { it.copy(options = it.options.copy(frameStep = FrameStep.entries[index])) }
        }
        qualityRow.onSelected = { index ->
            update { it.copy(quality = Quality.entries[index]) }
        }
        featherChip.setOnClickListener {
            val next = !state.options.feather
            Ui.styleToggle(featherChip, next)
            update { it.copy(options = it.options.copy(feather = next)) }
        }
        colorChip.setOnClickListener {
            val next = !state.options.colorfix
            Ui.styleToggle(colorChip, next)
            update { it.copy(options = it.options.copy(colorfix = next)) }
        }
        sharpenChip.setOnClickListener {
            val next = !state.options.sharpen
            Ui.styleToggle(sharpenChip, next)
            update { it.copy(options = it.options.copy(sharpen = next)) }
        }
        Ui.styleToggle(featherChip, true)
        Ui.styleToggle(colorChip, true)
        Ui.styleToggle(sharpenChip, true)
        presetRow.select(SpeedPreset.FAST)
        applyPresetState(SpeedPreset.FAST)
        refreshSheetViews()
        refreshSavedSheets()
        refreshCta()
    }

    // ---------- 레이아웃 ----------

    private fun dp(v: Float): Int = Ui.dp(ctx, v)

    private fun gap(dp: Float): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(dp))
    }

    private fun buildAppBar(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16f), dp(14f), dp(16f), dp(10f))
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.text(ctx, 17f, Ui.TEXT, true).apply { text = "AI 얼굴 합성" }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(Ui.badge(ctx, "v2.2 · 시트+속도", Ui.VIOLET), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(7f) })
        })
        addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
            text = "표정·입 모양까지 따라가는 AI 합성 · 폰 안에서만 · 캐릭터 시트로 각도까지"
            maxLines = 2
            setPadding(0, dp(4f), 0, 0)
        })
    }

    private fun buildBody(): View = ScrollView(ctx).apply {
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), 0, dp(14f), dp(12f))
            addView(noticeBanner)
            addView(buildPreviewCard())
            addView(gap(10f))
            addView(statusBlock())
            addView(gap(10f))
            addView(buildPresetSection())
            addView(gap(10f))
            addView(buildModelSection())
            addView(gap(10f))
            addView(buildFaceSection())
            addView(gap(10f))
            addView(buildVideoSection())
            addView(gap(10f))
            addView(buildSettingSection())
            addView(gap(10f))
            addView(buildSpeedSection())
            addView(gap(10f))
            addView(resultCard)
        })
    }

    private fun buildPreviewCard(): View = FrameLayout(ctx).apply {
        background = Ui.roundRect(Ui.SURFACE, 16f, Ui.STROKE, 1f, ctx)
        setPadding(dp(10f), dp(10f), dp(10f), dp(8f))
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(Ui.text(ctx, 12.5f, Ui.TEXT, true).apply { text = "미리보기" }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.badge(ctx, "실제 AI 추론", Ui.MINT))
            })
            addView(FrameLayout(ctx).apply {
                addView(previewPlaceholder, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ).apply { gravity = Gravity.CENTER })
                addView(preview, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(186f)).apply {
                topMargin = dp(8f)
            })
            addView(previewNote, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(7f) })
        })
    }

    private fun statusBlock(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(statusLabel)
    }

    /** ⓪ 속도 프리셋 — 화질·출력 fps·검출 크기를 한 번에. */
    private fun buildPresetSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "⓪", "속도 프리셋", "2분 영상 기준"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            addView(Ui.text(ctx, 11f, Ui.MUTED).apply {
                text = "프리셋 하나로 화질·출력 fps·얼굴 검출 크기를 함께 바꿉니다"
                maxLines = 2
            })
            addView(gap(8f))
            addView(presetRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(gap(8f))
            addView(presetInfo)
        })
    }

    private fun buildModelSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "①", "AI 모델", "최초 1회"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            addView(modelStatus)
            addView(gap(8f))
            addView(modelBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6f)))
            addView(gap(6f))
            addView(modelPercent)
            addView(modelButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(gap(6f))
            addView(modelNote)
        })
    }

    private fun buildFaceSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "②", "얼굴 · 캐릭터 시트", "내 얼굴"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            addView(modeRow)
            addView(gap(9f))
            faceEmpty.apply {
                orientation = LinearLayout.VERTICAL
                removeAllViews()
                addView(Ui.text(ctx, 11f, Ui.MUTED).apply {
                    text = "바꿔 넣을 얼굴이 정면으로 크게 나온 사진"
                    maxLines = 2
                })
                addView(gap(8f))
                addView(pickButton("얼굴 사진 고르기") { callbacks.onPickFace() })
            }
            faceLoaded.apply {
                orientation = LinearLayout.VERTICAL
                removeAllViews()
                addView(faceThumb, LinearLayout.LayoutParams(dp(96f), dp(96f)))
                addView(gap(8f))
                addView(faceInfo)
                addView(gap(8f))
                addView(pickButton("얼굴 사진 바꾸기") { callbacks.onPickFace() })
                visibility = View.GONE
            }
            addView(faceEmpty)
            addView(faceLoaded)
            buildSheetBlockInto(sheetBlock)
            addView(sheetBlock)
        })
    }

    private fun buildSheetBlockInto(block: LinearLayout) {
        block.removeAllViews()
        block.addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
            text = "정면·좌·우·표정 사진을 최대 ${CharacterSheet.MAX_SLOTS}장 담으면 프레임 각도에 맞춰 골라 씁니다"
            maxLines = 3
        })
        block.addView(gap(8f))
        block.addView(sheetEmptyHint)
        block.addView(sheetGrid, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        block.addView(gap(6f))
        block.addView(sheetInfo)
        block.addView(gap(8f))
        block.addView(twoButtons(
            "얼굴 사진 추가" to { callbacks.onPickSheetFace() },
            "시트 1장 자동 분할" to { callbacks.onPickSheetImage() },
        ))
        block.addView(gap(10f))
        block.addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
            text = "자동 분할이 얼굴을 놓치면 시트 이미지를 격자로 나눠 담으세요"
            maxLines = 2
        })
        block.addView(gap(6f))
        block.addView(splitRow)
        block.addView(gap(10f))
        block.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sheetNameInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sheetSaveButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(7f) })
        })
        block.addView(gap(8f))
        block.addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
            text = "저장한 시트 (폰 안에만)"
            maxLines = 1
        })
        block.addView(gap(5f))
        block.addView(savedSheetList)
    }

    private fun buildVideoSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "③", "원본 영상", "표정·입모양"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            videoEmpty.apply {
                orientation = LinearLayout.VERTICAL
                removeAllViews()
                addView(Ui.text(ctx, 11f, Ui.MUTED).apply {
                    text = "합성할 영상(MP4·MOV) — 원본 오디오는 그대로 살아납니다"
                    maxLines = 2
                })
                addView(gap(8f))
                addView(pickButton("원본 영상 고르기") { callbacks.onPickVideo() })
            }
            videoLoaded.apply {
                orientation = LinearLayout.VERTICAL
                removeAllViews()
                addView(videoFrame, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(132f),
                ))
                addView(gap(8f))
                addView(videoInfo)
                addView(gap(8f))
                addView(pickButton("원본 영상 바꾸기") { callbacks.onPickVideo() })
                visibility = View.GONE
            }
            addView(videoEmpty)
            addView(videoLoaded)
        })
    }

    private fun buildSettingSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "④", "합성 설정", "빠르게 조절"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            addView(Ui.text(ctx, 11.5f, Ui.MUTED).apply { text = "어느 얼굴을 바꿀까요" })
            addView(gap(6f))
            addView(targetRow)
            addView(gap(10f))
            addView(Ui.text(ctx, 11.5f, Ui.MUTED).apply { text = "AI 추론 간격 (느리면 2~3프레임)" })
            addView(gap(6f))
            addView(stepRow)
            addView(gap(10f))
            addView(Ui.text(ctx, 11.5f, Ui.MUTED).apply { text = "출력 화질 (프리셋이 정함)" })
            addView(gap(6f))
            addView(qualityRow)
            addView(gap(10f))
            addView(toggleRow(listOf(featherChip, colorChip, sharpenChip)))
        })
    }

    private fun buildSpeedSection(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(Ui.sectionHeader(ctx, "⑤", "처리 속도", "폰 CPU"))
        addView(gap(8f))
        addView(Ui.card(ctx).apply {
            addView(estimateLabel)
            addView(gap(6f))
            addView(engineNote)
            addView(gap(6f))
            addView(Ui.text(ctx, 10f, Ui.MUTED).apply {
                text = "AI 합성은 프레임마다 얼굴을 새로 만듭니다. 프레임을 건너뛰며 검출·추론 횟수를 줄였습니다."
                maxLines = 4
            })
        })
    }

    private fun buildResultCard(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.roundRect(Ui.SURFACE, 16f, Ui.MINT, 1f, ctx)
        setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        visibility = View.GONE
        id = ID_RESULT_CARD
    }

    private fun buildBottomBar(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.roundRect(Ui.SURFACE, 0f, Ui.STROKE, 1f, ctx)
        setPadding(dp(14f), dp(10f), dp(14f), dp(12f))
        addView(percentLabel)
        addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(6f),
        ).apply { topMargin = dp(6f) })
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(cta, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(cancelChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8f) })
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8f) })
    }

    private fun twoButtons(first: Pair<String, () -> Unit>, second: Pair<String, () -> Unit>): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(smallButton(first.first, first.second), LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ))
            addView(smallButton(second.first, second.second), LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(7f) })
        }

    private fun smallButton(label: String, onClick: () -> Unit): View = Ui.text(ctx, 11.5f, Ui.MINT, true).apply {
        text = label
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.SURFACE2, 12f, Ui.MINT, 1f, ctx)
        setPadding(0, dp(11f), 0, dp(11f))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun toggleRow(chips: List<TextView>): View = object : ViewGroup(ctx) {
        private val gapH = dp(7f)
        private val gapV = dp(7f)

        init {
            for (chip in chips) addView(chip)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            var rowWidth = 0
            var rowHeight = 0
            var total = 0
            for (chip in chips) {
                chip.measure(
                    MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                if (rowWidth > 0 && rowWidth + gapH + chip.measuredWidth > maxWidth) {
                    total += rowHeight + gapV
                    rowWidth = 0
                    rowHeight = 0
                }
                if (rowWidth > 0) rowWidth += gapH
                rowWidth += chip.measuredWidth
                rowHeight = maxOf(rowHeight, chip.measuredHeight)
            }
            total += rowHeight
            setMeasuredDimension(maxWidth, total)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxWidth = r - l
            var x = 0
            var y = 0
            var rowHeight = 0
            for (chip in chips) {
                if (x > 0 && x + gapH + chip.measuredWidth > maxWidth) {
                    x = 0
                    y += rowHeight + gapV
                    rowHeight = 0
                }
                if (x > 0) x += gapH
                chip.layout(x, y, x + chip.measuredWidth, y + chip.measuredHeight)
                x += chip.measuredWidth
                rowHeight = maxOf(rowHeight, chip.measuredHeight)
            }
        }
    }

    private fun pickButton(label: String, onClick: () -> Unit): View = Ui.text(ctx, 12.5f, Ui.MINT, true).apply {
        text = label
        gravity = Gravity.CENTER
        background = Ui.roundRect(Ui.SURFACE2, 12f, Ui.MINT, 1f, ctx)
        setPadding(0, dp(11f), 0, dp(11f))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    // ---------- 캐릭터 시트 표시 ----------

    /** 시트 칸 3열 그리드 — 360dp 에서 칸 폭이 넘치지 않게 스스로 계산한다. */
    private inner class SheetGrid(context: Context) : ViewGroup(context) {
        private val cells = ArrayList<View>()

        init {
            setWillNotDraw(true)
        }

        fun setSlots(slots: List<SheetSlot>) {
            removeAllViews()
            cells.clear()
            slots.forEachIndexed { index, slot ->
                val cell = sheetCell(slot, index)
                cells.add(cell)
                addView(cell)
            }
            requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            val cols = 3
            val gap = dp(7f)
            val cellW = ((maxWidth - gap * (cols - 1)) / cols).coerceAtLeast(1)
            var rowH = 0
            var totalH = 0
            for ((i, cell) in cells.withIndex()) {
                cell.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                rowH = maxOf(rowH, cell.measuredHeight)
                val endOfRow = (i + 1) % cols == 0 || i == cells.size - 1
                if (endOfRow) {
                    totalH += rowH
                    if (i != cells.size - 1) totalH += gap
                    rowH = 0
                }
            }
            setMeasuredDimension(maxWidth, if (cells.isEmpty()) 0 else totalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxWidth = r - l
            val cols = 3
            val gap = dp(7f)
            val cellW = ((maxWidth - gap * (cols - 1)) / cols).coerceAtLeast(1)
            var x = 0
            var y = 0
            var rowH = 0
            for ((i, cell) in cells.withIndex()) {
                cell.layout(x, y, x + cellW, y + cell.measuredHeight)
                rowH = maxOf(rowH, cell.measuredHeight)
                val col = (i + 1) % cols
                if (col == 0) {
                    x = 0
                    y += rowH + gap
                    rowH = 0
                } else {
                    x += cellW + gap
                }
            }
        }
    }

    private fun sheetCell(slot: SheetSlot, index: Int): View {
        val cellW = dp(88f)
        val image = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.roundRect(Ui.SURFACE2, 10f, Ui.STROKE, 1f, ctx)
            if (slot.thumb.isNotEmpty() && slot.thumbWidth > 0 && slot.thumbHeight > 0) {
                setImageBitmap(Bitmap.createBitmap(slot.thumb, slot.thumbWidth, slot.thumbHeight, Bitmap.Config.ARGB_8888))
            }
        }
        val remove = Ui.text(ctx, 12f, Ui.TEXT, true).apply {
            text = "×"
            gravity = Gravity.CENTER
            background = Ui.roundRect(0xE60A0C11.toInt(), 12f, Ui.DANGER, 1f, ctx)
            isClickable = true
            isFocusable = true
            contentDescription = "이 얼굴 빼기"
            setOnClickListener { callbacks.onRemoveSheetSlot(index) }
        }
        val frame = FrameLayout(ctx).apply {
            addView(image, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(remove, FrameLayout.LayoutParams(dp(24f), dp(24f)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(3f)
                marginEnd = dp(3f)
            })
        }
        val label = Ui.text(ctx, 9.5f, Ui.MUTED, true).apply {
            text = slot.thumbLabel()
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(3f), 0, 0)
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(frame, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                cellW,
            ))
            addView(label, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
    }

    private fun refreshSheetViews() {
        sheetGrid.setSlots(sheetSlots)
        val has = sheetSlots.isNotEmpty()
        sheetEmptyHint.visibility = if (has) View.GONE else View.VISIBLE
        sheetGrid.visibility = if (has) View.VISIBLE else View.GONE
        sheetInfo.text = if (has) {
            val labels = sheetSlots.map { it.thumbLabel() }
            val shown = if (labels.size <= 3) labels.joinToString(" / ")
            else labels.take(2).joinToString(" / ") + " 외 ${labels.size - 2}"
            "${sheetSlots.size}/${CharacterSheet.MAX_SLOTS}장 · $shown"
        } else {
            "0/${CharacterSheet.MAX_SLOTS}칸 · 고개 각도에 맞춰 자동으로 골라 씁니다"
        }
        sheetInfo.setTextColor(if (has) Ui.MINT else Ui.MUTED)
    }

    private fun refreshSavedSheets() {
        savedSheetList.removeAllViews()
        if (savedSheets.isEmpty()) {
            savedSheetList.addView(Ui.text(ctx, 10f, Ui.MUTED).apply {
                text = "저장된 시트 없음 · 위에서 이름을 넣고 저장하면 여기에 쌓입니다"
                maxLines = 2
            })
            return
        }
        for (info in savedSheets) {
            savedSheetList.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3f), 0, dp(3f))
                addView(Ui.text(ctx, 10.5f, Ui.TEXT).apply {
                    val label = info.label()
                    text = if (label.length > 15) label.take(14) + "…" else label
                    maxLines = 1
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.text(ctx, 10f, Ui.MINT, true).apply {
                    text = "불러오기"
                    setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { callbacks.onLoadSheet(info.id) }
                })
                addView(Ui.text(ctx, 10f, Ui.DANGER, true).apply {
                    text = "삭제"
                    setPadding(dp(8f), dp(5f), 0, dp(5f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { callbacks.onDeleteSheet(info.id) }
                })
            })
        }
    }

    /** 속도 프리셋 선택 — 화질·fps·검출 크기를 함께 바꾼다. */
    private fun applyPreset(preset: SpeedPreset, notify: Boolean) {
        presetRow.select(preset)
        applyPresetState(preset)
        val qualityIndex = Quality.entries.indexOf(preset.quality)
        if (qualityIndex >= 0 && qualityRow.selectedIndex != qualityIndex) {
            qualityRow.select(qualityIndex)
        }
        refreshEstimate()
        if (notify) callbacks.onOptionsChanged()
    }

    private fun applyPresetState(preset: SpeedPreset) {
        state = state.copy(
            preset = preset,
            quality = preset.quality,
            options = state.options.withPreset(preset),
        )
        presetInfo.text = when (preset) {
            SpeedPreset.FAST -> "${preset.detail} · 검출 320px · 2프레임마다 검출 → 가장 빠름"
            SpeedPreset.BALANCED -> "${preset.detail} · 검출 320px · 화질과 속도의 균형"
            SpeedPreset.QUALITY -> "${preset.detail} · 검출 640px · 가장 선명(가장 느림)"
        }
        refreshCta()
    }

    // ---------- 상태 변경 ----------

    fun update(block: (SwapState) -> SwapState) {
        val before = state
        state = block(state)
        refreshCta()
        if (before.options != state.options || before.quality != state.quality) {
            refreshEstimate()
            callbacks.onOptionsChanged()
        }
    }

    private fun switchMode(mode: SourceMode, notify: Boolean) {
        state = state.copy(sourceMode = mode)
        // select() 는 항상 콜백을 부른다 — 같은 값을 다시 넣으면 무한 재귀가 된다.
        val index = SourceMode.entries.indexOf(mode)
        if (index >= 0 && modeRow.selectedIndex != index) modeRow.select(index)
        val sheet = mode == SourceMode.SHEET
        sheetBlock.visibility = if (sheet) View.VISIBLE else View.GONE
        faceEmpty.visibility = if (!sheet && !state.hasFace) View.VISIBLE else View.GONE
        faceLoaded.visibility = if (!sheet && state.hasFace) View.VISIBLE else View.GONE
        refreshCta()
        if (notify) callbacks.onSourceModeChange(mode)
    }

    private fun refreshCta() {
        val enabled = state.canStart() && !busy
        cta.isEnabled = enabled
        cta.alpha = if (enabled) 1f else 0.45f
        if (busy) {
            cta.text = busyLabel
            return
        }
        if (!state.modelReady) {
            cta.text = "① AI 모델을 먼저 받아 주세요"
        } else if (!state.hasSource()) {
            cta.text = if (state.sourceMode == SourceMode.SHEET) {
                "② 캐릭터 시트에 얼굴을 담아 주세요"
            } else {
                "② 얼굴 사진을 골라 주세요"
            }
        } else if (!state.hasVideo) {
            cta.text = "③ 원본 영상을 골라 주세요"
        } else {
            cta.text = "AI 얼굴 합성 시작"
        }
    }

    fun showModelState(ready: Boolean, text: String, buttonLabel: String? = null) {
        state = state.copy(modelReady = ready)
        modelStatus.text = text
        if (buttonLabel != null) modelButton.text = buttonLabel
        modelStatus.setTextColor(if (ready) Ui.MINT else Ui.AMBER)
        modelButton.visibility = if (ready) View.GONE else View.VISIBLE
        modelBar.visibility = View.GONE
        modelPercent.visibility = View.GONE
        modelNote.visibility = if (ready) View.GONE else View.VISIBLE
        refreshCta()
    }

    fun setModelDownloading(percent: Int?, text: String) {
        val running = percent != null
        busyLabel = "모델 받는 중 · 앱을 닫아도 이어받기"
        state = state.copy(modelDownloading = running)
        modelBar.visibility = if (running) View.VISIBLE else View.GONE
        modelPercent.visibility = if (running) View.VISIBLE else View.GONE
        modelButton.visibility = if (running) View.GONE else View.VISIBLE
        modelStatus.text = text
        modelStatus.setTextColor(if (running) Ui.VIOLET else Ui.MUTED)
        if (percent != null) {
            modelBar.progress = percent.coerceIn(0, 100)
            modelPercent.text = "$percent% · 이어받기 가능"
        }
        busy = running
        refreshCta()
    }

    fun setFace(thumb: Bitmap, info: String) {
        state = state.copy(hasFace = true)
        faceThumb.setImageBitmap(thumb)
        faceInfo.text = info
        faceInfo.setTextColor(Ui.MUTED)
        faceEmpty.visibility = View.GONE
        faceLoaded.visibility = if (state.sourceMode == SourceMode.SINGLE) View.VISIBLE else View.GONE
        refreshCta()
    }

    fun setFaceError(text: String) {
        state = state.copy(hasFace = false)
        faceEmpty.visibility = View.VISIBLE
        faceLoaded.visibility = View.GONE
        faceInfo.text = text
        statusLabel.text = text
        statusLabel.setTextColor(Ui.DANGER)
        refreshCta()
    }

    /** 캐릭터 시트 칸들 표시(등록·삭제·불러오기 후). */
    fun showSheet(slots: List<SheetSlot>, status: String? = null, tone: Int = Ui.MINT) {
        sheetSlots = slots
        state = state.copy(sheetCount = slots.size)
        if (slots.isNotEmpty() && state.sourceMode != SourceMode.SHEET) switchMode(SourceMode.SHEET, notify = false)
        if (slots.isEmpty() && state.sourceMode == SourceMode.SHEET) {
            state = state.copy(sheetCount = 0)
        }
        refreshSheetViews()
        refreshCta()
        if (status != null) setStatus(status, tone)
    }

    fun sheetSlotCount(): Int = sheetSlots.size

    fun sheetSlotLabels(): List<String> = sheetSlots.map { it.thumbLabel() }

    fun setSheetImageReady(ready: Boolean) {
        sheetImageReady = ready
    }

    fun isSheetImageReady(): Boolean = sheetImageReady

    fun setSavedSheets(list: List<SheetInfo>) {
        savedSheets = list
        refreshSavedSheets()
    }

    fun savedSheetCount(): Int = savedSheets.size

    fun sheetNameText(): String = sheetNameInput.text.toString()

    fun setSheetName(text: String) {
        sheetNameInput.setText(text)
    }

    fun currentPreset(): SpeedPreset = state.preset

    /** 검수·테스트에서 모드를 직접 바꿀 때. */
    fun switchModeForTest(mode: SourceMode) {
        switchMode(mode, notify = false)
    }

    fun selectPreset(label: String) {
        val preset = SpeedPreset.entries.firstOrNull { it.label == label } ?: return
        applyPreset(preset, notify = true)
    }

    fun presetLabels(): List<String> = SpeedPreset.entries.map { it.label }

    fun setVideo(meta: VideoMeta, frame: Bitmap?) {
        state = state.copy(hasVideo = true)
        videoInfo.text = "${meta.fileName.take(28)} · ${meta.sizeLabel()} · ${meta.durationLabel()} · ${meta.fpsLabel()} · ${meta.audioLabel()}"
        videoInfo.setTextColor(Ui.MUTED)
        videoFrame.setImageBitmap(frame)
        videoEmpty.visibility = View.GONE
        videoLoaded.visibility = View.VISIBLE
        refreshEstimate()
        refreshCta()
    }

    fun setVideoError(text: String) {
        state = state.copy(hasVideo = false)
        videoEmpty.visibility = View.VISIBLE
        videoLoaded.visibility = View.GONE
        statusLabel.text = text
        statusLabel.setTextColor(Ui.DANGER)
        refreshCta()
    }

    fun setPreview(bitmap: Bitmap?, note: String, tone: Int = Ui.MUTED) {
        preview.setImageBitmap(bitmap)
        previewPlaceholder.visibility = if (bitmap == null) View.VISIBLE else View.GONE
        previewNote.text = note
        previewNote.setTextColor(tone)
        state = state.copy(previewReady = bitmap != null)
    }

    fun setStatus(text: String, tone: Int = Ui.MUTED) {
        statusLabel.text = text
        statusLabel.setTextColor(tone)
    }

    /** 지난 실행이 끊겼거나 메모리가 부족할 때 화면 맨 위에 띄우는 안내 배너. */
    fun showNotice(text: String, tone: Int = Ui.AMBER, action: String? = null) {
        noticeText.text = text
        noticeText.setTextColor(Ui.TEXT)
        noticeBanner.background = Ui.roundRect(Ui.SURFACE, 12f, tone, 1f, ctx)
        if (action != null) {
            noticeAction.text = action
            noticeAction.visibility = View.VISIBLE
        } else {
            noticeAction.visibility = View.GONE
        }
        noticeBanner.visibility = View.VISIBLE
    }

    fun hideNotice() {
        noticeBanner.visibility = View.GONE
    }

    fun noticeVisible(): Boolean = noticeBanner.visibility == View.VISIBLE

    fun noticeTextValue(): String = if (noticeBanner.visibility == View.VISIBLE) noticeText.text.toString() else ""

    fun setBusy(percent: Int?, text: String) {
        busy = percent != null
        busyLabel = "합성 중 · 화면 꺼도 계속"
        progress.visibility = if (percent != null) View.VISIBLE else View.GONE
        percentLabel.visibility = if (percent != null) View.VISIBLE else View.GONE
        cancelChip.visibility = if (percent != null) View.VISIBLE else View.GONE
        if (percent != null) {
            progress.progress = percent.coerceIn(0, 100)
            percentLabel.text = text
        } else {
            percentLabel.text = text
        }
        refreshCta()
    }

    fun showResult(saved: SavedVideo, durationLabel: String, detail: String = "") {
        lastSaved = saved
        val sizeMb = String.format(Locale.US, "%.1fMB", saved.bytes / (1024.0 * 1024.0))
        resultCard.removeAllViews()
        resultCard.addView(Ui.text(ctx, 12.5f, Ui.MINT, true).apply { text = "✅ 저장 완료" })
        resultCard.addView(gap(6f))
        resultCard.addView(Ui.text(ctx, 11f, Ui.TEXT).apply {
            text = saved.displayPath
            maxLines = 2
        })
        resultCard.addView(gap(4f))
        resultCard.addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
            text = "$sizeMb · $durationLabel · 원본 오디오 유지"
            maxLines = 2
        })
        if (detail.isNotEmpty()) {
            resultCard.addView(gap(3f))
            resultCard.addView(Ui.text(ctx, 10.5f, Ui.MUTED).apply {
                text = detail
                maxLines = 2
            })
        }
        resultCard.addView(gap(8f))
        resultCard.addView(Ui.text(ctx, 12.5f, Ui.MINT_DARK, true).apply {
            text = "공유하기"
            gravity = Gravity.CENTER
            background = Ui.roundRect(Ui.MINT, 12f, null, 0f, ctx)
            setPadding(0, dp(11f), 0, dp(11f))
            isClickable = true
            isFocusable = true
            setOnClickListener { callbacks.onShare() }
        })
        resultCard.visibility = View.VISIBLE
    }

    fun savedVideo(): SavedVideo? = lastSaved

    fun resetAll() {
        state = SwapState(
            modelReady = state.modelReady,
            options = state.options,
            quality = state.quality,
            preset = state.preset,
            sourceMode = state.sourceMode,
            sheetCount = state.sheetCount,
            hasFace = false,
        )
        lastSaved = null
        resultCard.visibility = View.GONE
        preview.setImageBitmap(null)
        previewPlaceholder.visibility = View.VISIBLE
        previewNote.text = "미리보기 대기"
        faceEmpty.visibility = if (state.sourceMode == SourceMode.SINGLE && !state.hasFace) View.VISIBLE else View.GONE
        faceLoaded.visibility = if (state.sourceMode == SourceMode.SINGLE && state.hasFace) View.VISIBLE else View.GONE
        videoEmpty.visibility = View.VISIBLE
        videoLoaded.visibility = View.GONE
        setBusy(null, "")
        refreshCta()
    }

    fun isBusy(): Boolean = busy

    fun modelButtonVisible(): Boolean = modelButton.visibility == View.VISIBLE

    fun resultCardVisible(): Boolean = resultCard.visibility == View.VISIBLE

    fun screenText(): String = collectText(root).joinToString(" | ")

    private fun collectText(v: View): List<String> {
        val out = ArrayList<String>()
        if (v is TextView && v.visibility == View.VISIBLE && v.text.isNotEmpty()) out.add(v.text.toString())
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) out.addAll(collectText(v.getChildAt(i)))
        }
        return out
    }

    fun chooseTarget(label: String) {
        val index = TargetFace.entries.indexOfFirst { it.label == label }
        if (index >= 0) targetRow.select(index)
    }

    fun chooseStep(label: String) {
        val index = FrameStep.entries.indexOfFirst { it.label == label }
        if (index >= 0) stepRow.select(index)
    }

    fun chooseQuality(label: String) {
        val index = Quality.entries.indexOfFirst { it.label == label }
        if (index >= 0) qualityRow.select(index)
    }

    fun toggleFeather(): Boolean {
        featherChip.performClick()
        return state.options.feather
    }

    fun toggleColor(): Boolean {
        colorChip.performClick()
        return state.options.colorfix
    }

    fun toggleSharpen(): Boolean {
        sharpenChip.performClick()
        return state.options.sharpen
    }

    fun optionsForTest(): SwapOptions = state.options

    fun typefaceOf(): Typeface = Typeface.DEFAULT_BOLD

    /** 실측/예상 소요 시간을 ⑤ 카드에 보여 준다. */
    fun setEstimateText(text: String) {
        estimateLabel.text = text
    }

    /** 실제로 쓰인 추론 가속기 안내(엔진이 열린 뒤). */
    fun setEngineNote(text: String) {
        engineNote.text = text
    }

    private fun refreshEstimate() {
        val meta = currentMeta ?: run {
            estimateLabel.text = "영상을 고르면 예상 소요 시간을 계산합니다"
            return
        }
        estimateLabel.text = Estimate.plan(meta, state.quality, state.options, state.preset, measuredMs)
    }

    /** 실측 프레임당 ms(액티비티가 넘겨 준다). */
    @Volatile
    private var measuredMs: Long = 0

    fun setMeasuredFrameMs(ms: Long) {
        measuredMs = ms
        refreshEstimate()
    }

    private var currentMeta: VideoMeta? = null

    /** 화면이 마지막으로 받은 영상 정보(예상 시간 계산용). */
    fun noteVideoMeta(meta: VideoMeta?) {
        currentMeta = meta
        refreshEstimate()
    }

    /**
     * 예상 소요 시간 안내.
     *
     * 합성 횟수 = 출력 프레임 수(프리셋 fps) ÷ 추론 간격. 실측값이 있으면 그 값을 쓴다.
     * 15fps 프리셋은 30fps 원본 대비 합성 횟수가 절반이라 체감 시간이 크게 줄어든다.
     */
    object Estimate {
        fun plan(
            meta: VideoMeta,
            quality: Quality,
            options: SwapOptions,
            preset: SpeedPreset = SpeedPreset.FAST,
            measuredPerFrameMs: Long = 0,
        ): String {
            val fps = OutputSpecs.fps(meta, preset.fpsCap)
            val frames = Timeline.totalFrames(meta.durationUs, fps).coerceAtLeast(1)
            val inferences = frames / options.frameStep.step.coerceAtLeast(1)
            val perFrame = if (measuredPerFrameMs > 0) measuredPerFrameMs else preset.guessMs
            val seconds = (inferences * (perFrame / 1000.0)).toLong()
            val hud = Timeline.durationLabel(seconds)
            return "${preset.label} · ${quality.label} ${fps}fps · 합성 ${inferences}프레임 → 약 $hud"
        }
    }

    companion object {
        const val ID_PREVIEW = 1001
        const val ID_PREVIEW_NOTE = 1002
        const val ID_STATUS = 1003
        const val ID_MODEL_STATUS = 1004
        const val ID_MODEL_BUTTON = 1005
        const val ID_MODEL_PROGRESS = 1006
        const val ID_MODEL_PERCENT = 1007
        const val ID_MODEL_NOTE = 1008
        const val ID_FACE_THUMB = 1009
        const val ID_FACE_INFO = 1010
        const val ID_VIDEO_FRAME = 1011
        const val ID_VIDEO_INFO = 1012
        const val ID_FEATHER = 1013
        const val ID_COLOR = 1014
        const val ID_SHARPEN = 1015
        const val ID_ESTIMATE = 1016
        const val ID_PROGRESS = 1017
        const val ID_PERCENT = 1018
        const val ID_CANCEL = 1019
        const val ID_CTA = 1020
        const val ID_RESULT_CARD = 1021
        const val ID_NOTICE = 1022
        const val ID_NOTICE_TEXT = 1023
        const val ID_NOTICE_ACTION = 1024
        const val ID_PRESET_ROW = 1025
        const val ID_PRESET_INFO = 1026
        const val ID_MODE_ROW = 1027
        const val ID_SHEET_GRID = 1028
        const val ID_SHEET_HINT = 1029
        const val ID_SHEET_INFO = 1030
        const val ID_SHEET_NAME = 1031
        const val ID_SHEET_SAVE = 1032
        const val ID_SPLIT_ROW = 1033
        const val ID_SAVED_SHEETS = 1034
        const val ID_ENGINE_NOTE = 1035
    }

    /** 3칸 속도 프리셋 — 제목 + 설명을 세로로 담아 360dp 에서도 넘치지 않는다. */
    private class PresetRow(context: Context) : ViewGroup(context) {
        var onSelected: ((SpeedPreset) -> Unit)? = null
        private val cells = ArrayList<LinearLayout>()
        private var selectedIndex = 0

        init {
            for (preset in SpeedPreset.entries) {
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(Ui.dp(context, 6f), Ui.dp(context, 9f), Ui.dp(context, 6f), Ui.dp(context, 9f))
                    addView(Ui.text(context, 12.5f, Ui.MUTED, true).apply {
                        text = preset.label
                        gravity = Gravity.CENTER
                    })
                    addView(Ui.text(context, 9.5f, Ui.MUTED).apply {
                        text = preset.detail
                        gravity = Gravity.CENTER
                        maxLines = 3
                        setPadding(0, Ui.dp(context, 3f), 0, 0)
                    })
                    setOnClickListener { select(preset) }
                }
                cells.add(cell)
                addView(cell)
            }
            style()
        }

        fun select(preset: SpeedPreset) {
            val index = SpeedPreset.entries.indexOf(preset)
            if (index < 0) return
            val changed = index != selectedIndex
            selectedIndex = index
            style()
            if (changed) onSelected?.invoke(preset)
        }

        fun selected(): SpeedPreset = SpeedPreset.entries[selectedIndex]

        private fun style() {
            cells.forEachIndexed { i, cell ->
                val on = i == selectedIndex
                cell.background = Ui.roundRect(
                    if (on) Ui.MINT else Ui.SURFACE2,
                    12f,
                    if (on) Ui.MINT else Ui.STROKE,
                    1f,
                    context,
                )
                val title = cell.getChildAt(0) as TextView
                val detail = cell.getChildAt(1) as TextView
                title.setTextColor(if (on) Ui.MINT_DARK else Ui.MUTED)
                detail.setTextColor(if (on) 0xFF0B3B2A.toInt() else Ui.MUTED)
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
            val gap = Ui.dp(context, 6f)
            val cellW = ((maxWidth - gap * (cells.size - 1)) / cells.size).coerceAtLeast(1)
            var maxH = 0
            for (cell in cells) {
                cell.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                maxH = maxOf(maxH, cell.measuredHeight)
            }
            for (cell in cells) {
                cell.measure(
                    MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.EXACTLY),
                )
            }
            setMeasuredDimension(maxWidth, maxH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val gap = Ui.dp(context, 6f)
            var x = 0
            for (cell in cells) {
                cell.layout(x, 0, x + cell.measuredWidth, cell.measuredHeight)
                x += cell.measuredWidth + gap
            }
        }
    }
}
