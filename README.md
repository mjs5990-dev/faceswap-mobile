# AI 얼굴 합성 모바일 (FaceSwap Mobile v2.2)

안드로이드 폰에서 **영상 속 인물의 표정·입 모양·고개 움직임을 따라가며** 사진 속 얼굴로 바꿔
MP4 로 저장하는 앱. AI 추론(insightface `inswapper_128`)이 폰 안에서 돌아가고,
모델을 한 번 받은 뒤에는 **인터넷 없이** 동작한다.

- 패키지: `kr.moon.faceswap` · minSdk 26 · targetSdk 34 · **versionCode 4 · versionName 2.2**
- 산출물: `downloads/FaceSwap_Mobile_v2.2.apk` (31.4MB, arm64-v8a + armeabi-v7a)
- 미리보기: `downloads/FaceSwap_Mobile_v2.2_preview.png` (360dp 실화면 4컷)
- 서명: v1.0 과 **같은 키스토어·같은 인증서**(SHA-256 `250a4aa4…9ea98a`) → 덮어쓰기 설치 가능

## v2.1 → v2.2 에서 바뀐 것 (캐릭터 시트 + 속도)

자세한 기록은 `검증기록-v2.2.md`.

| 항목 | v2.1 | v2.2 |
|---|---|---|
| 얼굴 소스 | 사진 1장(정면) | **단일 사진 또는 캐릭터 시트**(최대 6칸, 각도별) + 로컬 저장/불러오기/삭제 (`filesDir/character_sheets`) |
| 고개 각도 | 사용 안 함 | `det_10g` 5점 랜드마크로 **yaw 비율** 계산(코끝·입중심 편차 ÷ 눈 거리) → 정면/좌/우 라벨 |
| 각도 매칭 | 없음(한 latent 로 전 프레임) | **가우시안 각도 가중 블렌드**(σ=0.22) + **EMA 스무딩** → inswapper source |
| 시트 만들기 | — | **시트 1장 자동 얼굴 분할**(최대 6개) + **2×2 / 1×3 / 1×4 격자 분할**(검출 실패 칸은 폴백) |
| 속도 | 30fps 전 프레임 × 640 검출 (2분 영상 ≈ 4시간) | **속도 프리셋**(빠름 480p·15fps / 균형 720p·24fps / 고화질 30fps) + **2프레임마다 검출** + 검출 320px + `ALL_OPT`/XNNPACK/NNAPI + 버퍼 재사용 |
| 합성 횟수 | 3600회(2분) | 빠름 **1800회**, 검출 900회 → 체감 5~8배 목표 |
| 오디오 | 원본 그대로 복사 | 그대로 — **샘플링해도 드리프트 ≤1프레임**(15/24/30fps × 1~180초 검증) |

## v1.0 → v2.0 에서 바뀐 것

| | v1.0 | v2.0 |
|---|---|---|
| 합성 방식 | 사진에서 오려 낸 얼굴 조각을 위치·기울기만 맞춰 얹음(표정 고정) | **ONNX Runtime + inswapper_128**: 매 프레임 얼굴을 새로 생성 → 눈 깜빡임·입 모양·표정이 원본 인물을 따라감 |
| 얼굴 검출 | ML Kit 번들형(눈/코 좌표 근사) | **SCRFD det_10g**(5점 랜드마크) + ArcFace 템플릿 정렬(Umeyama 유사변환) |
| 얼굴 인식 | 없음 | **ArcFace w600k_r50** 임베딩 → emap(512×512) 투영 → latent |
| 모델 | APK 에 내장(21.9MB) | APK 는 경량(32.9MB), **AI 모델 736MB 는 첫 실행 때 앱 안에서 다운로드**(진행률 %·이어받기·emap 검증), 이후 완전 오프라인 |
| 미세 조정 | 크기/위치/불투명도/밝기 슬라이더 | **대상 얼굴(가장 큰/가운데/모두)·AI 추론 간격(1/2/3프레임)·화질(480p/720p/1080p/원본)·경계 페더링·색감 맞춤·선명하게** |
| 속도 안내 | 진행률 % | 진행률 % + **남은 예상 시간**, 미리보기에서 **실측 프레임당 ms** 표시 |

## v2.0 → v2.1 에서 바뀐 것 (튕김 수정)

사용자 보고: "핸드폰용은 되다가 없어져버리네". 원인은 **잡히지 않는 죽음**(native 크래시 또는
OS 의 프로세스 강제 종료)이었고, 아래 넷을 고쳤다. 자세한 진단은 `검증기록-v2.1.md`.

| 문제(v2.0) | 수정(v2.1) |
|---|---|
| 액티비티 `onDestroy` 가 진행 중인 ONNX 세션을 닫아 use-after-free | `core/EngineGate` + `FaceEngine.close()` 동기화 + `SwapJob` 이 작업 소유. 쓰는 중에는 절대 닫지 않고, 닫힌 엔진은 `EngineClosedException` 으로 알림 |
| 합성이 액티비티 스레드 하나에만 매달림(포그라운드 서비스·wake lock 없음) | `media/SwapService` — `foregroundServiceType=dataSync` 지속 알림 + `PARTIAL_WAKE_LOCK`. 화면을 꺼도 다른 앱을 써도 계속 |
| 세 모델 745MB 동시 로드 + 프레임마다 4.9MB 할당 | 검출만 먼저, 인식/합성은 필요할 때 하나씩(피크 570MB), 검출 blob 재사용, `core/MemoryGuard` 로 부족하면 720p·2프레임 안전 모드 |
| 죽어도 흔적이 없음 | `core/CrashBook`(=`filesDir/last_crash.txt`, 전역 핸들러, 한국어 원인·해결책) + `core/JobJournal`("지난번 합성이 63% 지점에서 끊겼습니다") |

같이 고친 잠복 버그: `Onnx` 의 `TensorInfo` 잘못된 캐스팅(모양 전부 소실), `inputNames`
Set 순서 의존(target/source 뒤바뀜), 인코더 `Image` 평면 쓰기 예외 미방어.

## 처리 흐름

```
영상 프레임(ARGB)                                   ← 속도 프리셋이 출력 fps 를 정한다
 ├ (15fps 샘플링이면 이 프레임은 출력에 안 쓰임)     → AI 합성 건너뜀(readyCount==0)
 ├ SCRFD det_10g (320 속도 / 640 화질, 2프레임마다 + 움직임 감시) → 얼굴 상자 + 5점 랜드마크
 ├ 5점 → yaw 비율 계산                              → 캐릭터 시트에서 가까운 각도 선택
 │   ├ 시트: L2(Σ exp(-½((yaw-yawᵢ)/σ)²)·latentᵢ) → EMA 스무딩
 │   └ 단일 사진: 사진 latent 하나
 ├ 5점 → ArcFace 템플릿 유사변환(112/128)           → 정렬 크롭
 ├ inswapper_128(target 1×3×128×128, source 1×512)  → 합성 얼굴 128×128
 ├ LAB 평균·표준편차 색감 보정 + 언샤프              → 이질감 감소
 └ 타원 마스크(44×50, σ7) + 역변환 알파 합성         → 원본 프레임에 자연스럽게 얹기
→ MediaCodec(H.264) + MediaMuxer(원본 오디오 트랙 그대로 복사) → Movies/FaceSwapMobile/*.mp4
```

원본 사진 처리: 사진 → 검출 → 가장 큰 얼굴 → 112 정렬 크롭 → w600k_r50 임베딩 →
`embedding(1×512) @ emap(512×512)` → 단위벡터 latent. 이 latent 하나로 전 프레임을 합성한다.

캐릭터 시트: 시트 이미지 1장 → 검출된 모든 얼굴을 신뢰도×면적 순으로 크롭(여백 22%) → 칸마다
임베딩·latent·yaw 를 만들어 `filesDir/character_sheets/` 에 저장. 프레임마다 그 각도에 맞는
latent 를 섞어 inswapper 에 넘긴다(위 흐름의 yaw 단계).

## 구조

```
app/src/main/java/kr/moon/faceswap/
  MainActivity.kt            모델 상태·다운로드·엔진 수명·사진/시트/영상 선택·미리보기·인코딩
  ai/Onnx.kt                 OnnxModel + ONNX Runtime(ALL_OPT·코어 수 스레드·XNNPACK/NNAPI 폴백·출력 버퍼 재사용)
  ai/OnnxProto.kt            .onnx 마지막 initializer(=emap 512×512) 파서 — 550MB 파일도 seek 만으로
  ai/ScrfdDetector.kt        det_10g 전처리/후처리(앵커·distance2bbox/kps·NMS) · 320/640 크기별 blob·plan 캐시
  ai/FaceEngine.kt           검출→yaw→시트 블렌드→정렬→임베딩→투영→합성→보정 / 시트 분할 추출
  ai/Models.kt               모델 목록·다운로더(진행률·Range 이어받기·emap 검증·미러 재시도)
  core/Pose.kt               5점 랜드마크 → yaw 비율·각도·정면/좌/우 라벨
  core/SheetBlend.kt         각도 가우시안 가중 블렌드·최인접 70/30·EMA·L2
  core/CharacterSheet.kt     SheetSlot/CharacterSheet/SheetStore(로컬 저장)/SheetSplit(격자·크롭·썸네일)
  core/DetectCadence.kt      검출 간격 + 8×8 밝기 견본 움직임 감시
  core/Algebra.kt            Affine(2×3), FaceAlign(템플릿·유사변환·역변환·기울기)
  core/Pixels.kt             FloatImage, 양선형 워핑, 가우시안, 얼굴 마스크, LAB 색감, 언샤프, 합성
  core/Spec.kt               SpeedPreset·SourceMode·Quality·TargetFace·FrameStep·SwapOptions·VideoMeta·Timeline·SwapState
  core/CrashBook.kt          전역 예외 핸들러·last_crash.txt·한국어 원인/해결책
  core/JobJournal.kt         진행률 journal(끊긴 작업 감지)
  core/MemoryGuard.kt        기기 메모리 사전 점검·안전 모드·복구 안내
  core/EngineGate.kt         엔진 사용자 수 세기(쓰는 중 닫기 금지)
  core/MuxPlan.kt            오디오 복사·길이 자르기·회전 힌트
  core/Resample.kt           출력 크기 계산(긴 변 상한, 짝수)
  media/FaceSwapEncoder.kt   디코더→(출력 fps 로 솎기)→합성→인코더→먹서(오디오 복사, 진행률·취소)
  media/SwapJob.kt           작업 소유·진행률 발행·journal·오류 기록(액티비티 밖)
  media/SwapService.kt       포그라운드 서비스(진행률 알림·wake lock)·완료 알림
  media/VideoProbe.kt        메타데이터·대표 프레임
  media/VideoStore.kt        MediaStore 저장·FileProvider 공유
  media/YuvArgb.kt           YUV420(스트라이드) ↔ ARGB
  ui/FaceSwapScreen.kt       ⓪ 속도 프리셋 ① 모델 ② 얼굴·캐릭터 시트 ③ 영상 ④ 설정 ⑤ 속도 + 미리보기·결과
  ui/Ui.kt                   다크 UI 헬퍼(칩 줄바꿈·슬라이더·뱃지·토글)
```

## 빌드 · 서명 · 검증

필요한 것: JDK 17, Android SDK(compileSdk 34 / build-tools 34.0.0), Gradle 8.7.
`local.properties` 의 `sdk.dir` 은 본인 Android SDK 경로로 맞춘다(저장소에는 올리지 않는다).

```bash
# 단위 테스트 (JVM / Robolectric)
gradle :app:testDebugUnitTest --no-daemon

# 릴리스 APK (서명 없이)
gradle :app:assembleRelease --no-daemon
# → app/build/outputs/apk/release/app-release-unsigned.apk
```

서명은 본인 키스토어로 한다. 키스토어와 그 비밀번호는 저장소에 올리지 않는다.

```bash
BT=$ANDROID_HOME/build-tools/34.0.0
$BT/zipalign -f 4 app-release-unsigned.apk aligned.apk
$BT/apksigner sign --ks <본인 키스토어>.jks --ks-key-alias <alias> \
  --ks-pass env:KS_PASS --key-pass env:KEY_PASS \
  --v2-signing-enabled true --v3-signing-enabled true \
  --out FaceSwap_Mobile_signed.apk aligned.apk
$BT/apksigner verify --verbose --print-certs FaceSwap_Mobile_signed.apk
```

> 일부 테스트(`EmapReaderTest`, `ParityRealModelTest`)는 실제 모델 파일(`buffalo_l`, 합성 모델,
> PC 판 기준값)을 로컬 경로에서 읽는다. 그 파일이 없으면 해당 테스트는 건너뛰거나 실패한다 —
> 모델은 저장소에 포함하지 않는다(앱이 첫 실행 때 기기에서 직접 내려받는다).

## 테스트 (225개, 전부 통과 · 건너뜀 0)

| 파일 | 개수 | 내용 |
|---|---|---|
| `PoseYawTest` | 12 | 정면 0, 좌/우 부호, 거울상 정규화, 스케일 불변, 포화·퇴화, 각도 변환, 라벨, ArcFace 템플릿=정면 |
| `SheetBlendTest` | 13 | 가중치 합 1, 최인접 우세, 자기 각도 정체성, L2, EMA 수렴, 70/30, 길이 불일치 |
| `SheetStoreTest` | 11 | 저장/불러오기 왕복, 목록, 덮어쓰기·잔여 썸네일 정리, 삭제, 손상 파일, 이름 정리, 6칸 |
| `SheetSplitTest` | 11 | 2×2/1×3/1×4 기하, 여백 크롭 경계, 픽셀 크롭, 썸네일 비율·색, 신뢰도×면적 정렬 |
| `SheetEngineTest` | 17 | 시트 1장 다중 얼굴 검출·각도 라벨, 큰 얼굴 우선, 격자 분할, 폴백, 인식 모델 1회, 각도→latent, 검출 간격·움직임 재검출 |
| `DetectCadenceTest` | 8 | N프레임 간격, 8×8 밝기 견본, 얼굴 영역 변화만 감지, 견본 없음 처리 |
| `SpeedPresetTest` | 12 | 프리셋 3종, fps 상한, 프레임 절감, **오디오 드리프트 ≤1프레임**, 타임스탬프 균등, 예상 시간 |
| `NarrowScreenTest` | 13 | **360dp·글꼴 1.25배** 말줄임 0·세로 잘림 0·가로 넘침 0 (프리셋·시트 1/4/6칸·저장 목록 포함) |
| `PreviewShotTest` | 4 | 미리보기 4컷 렌더 |
| `FaceAlignTest` | 12 | 템플릿(112/128/224), 유사변환 복원, 5점 정합 잔차, 역변환 왕복, 기울기, 거울상, 퇴화 입력 |
| `EmapReaderTest` | 6 | 합성 모델의 emap(512×512) 파싱, 실제 det_10g 마지막 initializer, 형식 불일치 거부, fp16 변환 |
| `TensorBlobTest` | 5 | NCHW·RGB·정규화, 합성 출력 0~255 복원, 임베딩 단위벡터, emap 투영, 스텁 모델로 엔진 로드 |
| `CompositeTest` | 14 | 타원 마스크(중심/모서리/대칭), 역변환 합성(안/밖/확대), 색감 이동, 언샤프, LAB 왕복, 워핑 보더, 블러 보존 |
| `DetectorDecodeTest` | 9 | 앵커 좌표, distance2bbox/kps, det_scale 복원, NMS, maxNum, blob 정규화·패딩·RGB 순서 |
| `ModelDownloaderTest` | 11 | 전체 다운로드·진행률 단조, Range 이어받기, 취소 시 .part 유지, 미러 폴백, 용량 부족 거부, emap 검증, 합성 ONNX 파싱 |
| `VideoPipelineTest` | 17 | 출력 크기/fps/비트레이트, 타임라인·진행률·남은 시간, 프레임 간격, 상태 전이, 회전 힌트 |
| `MuxPlanTest` · `YuvArgbTest` | 12 | 오디오 복사·길이 자르기·회전 힌트, YUV420 스트라이드 변환 |
| `FullPageReviewTest` | 2 | 스크롤 전체를 한 장에 렌더(섹션 검수 PNG) |
| `ParityRealModelTest` | 4 | **PC 판(Python)과의 실제 모델 패리티** — 아래 참고 |
| `StabilityTest` | 13 | journal 기록·중단 감지·쓰기 스로틀, EngineGate, MemoryGuard·복구 문구 |
| `CrashLogTest` | 7 | 오류 파일·전역 핸들러·OOM/IO/모델 분류·회전 |
| `ForegroundServiceTest` | 6 | dataSync 서비스·권한·알림·wake lock·완료 처리·versionCode 4/2.2 |
| `EngineLifecycleTest` | 6 | 지연 로드(동시 보유 금지)·닫힌 엔진 예외·close 대기·blob 재사용 |

> ONNX 런타임과 Robolectric NAVTIVE 그래픽은 JVM 힙 밖 메모리를 쓴다. 한 JVM 에 전부 돌리면
> 컨테이너 한계(4GB)에 닿아 테스트 프로세스가 SIGKILL 되는 일이 있어 `forkEvery = 6` 으로
> 클래스 여섯 개마다 JVM 을 새로 띄운다.

### 패리티 검증 (실제 모델, 호스트 JVM)

PC 판 `FaceSwap_Studio_v1_0.py` 의 같은 코드 경로로 기준값을 만들고
(`work/faceswap/v2ref/make_reference.py`), Kotlin 포팅이 같은 값을 내는지 비교했다.

| 항목 | 결과 |
|---|---|
| det_10g 검출·5점 랜드마크 | 파이썬 기준과 **최대 3px 이내** 일치 |
| w600k_r50 임베딩 | 코사인 **> 0.995** |
| emap 투영 latent | 코사인 **> 0.995** |
| 최종 합성 프레임(색감·샤픈·페더링 포함) | 픽셀 MAE **0.34/255**, 99백분위 **4/255** (157만 픽셀) |

> 합성 모델만 테스트용 대체 모델(`fake_inswapper.onnx`, inswapper 와 동일 입출력·emap)을 썼다.
> 실제 `inswapper_128.onnx` 는 554MB 라 이 샌드박스(파일 1개 512MB 제한)에 저장할 수 없다.

## 실기기에서만 확인 가능한 부분

`MediaCodec`·`MediaMuxer`·ONNX 네이티브 추론은 JVM/Robolectric 에서 돌릴 수 없다.
이 환경에는 에뮬레이터가 없어 **APK 실행과 실제 MP4 생성은 검증하지 못했다.**

실기기에서 확인할 것:
1. 첫 실행 → "AI 딥페이크 모델 받기" → 736MB 다운로드(진행률·이어받기), 앱을 껐다 켜도 이어서 받는지
2. 모델 3개를 여는 데 걸리는 시간(합성 모델 554MB — 수 초~수십 초)과 메모리(6GB 이상 권장)
3. 대표 프레임 미리보기에서 얼굴이 실제로 바뀌는지, 프레임당 처리 시간 — ⑤ 카드에 "추론 가속: XNNPACK · 5스레드 · ALL_OPT" 가 실제 기기에서 무엇으로 나오는지
4. **속도 프리셋 3종 실측** — 2분 영상에서 빠름/균형/고화질 각각 걸리는 시간과 결과 카드의 "원본 N프레임 중 M프레임 합성"
5. **오디오 싱크** — 15fps 결과에서 소리와 입 모양이 어긋나지 않는지
6. **캐릭터 시트** — 정면/좌/우를 담고 고개를 돌리는 영상에서 각도별로 얼굴이 바뀌는지, 프레임 간 튐이 없는지
7. **시트 1장 자동 분할** — 콜라주 사진에서 얼굴이 모두 담기는지, 놓치면 2×2/1×3/1×4 로 보완되는지, 저장→재시작→불러오기가 되는지
8. 세로 촬영(회전 90°) 영상이 결과에서도 세로로 재생되는지
9. 1분 이상 영상에서 발열·스로틀링, 저메모리 기기에서 안전 모드(720p·2프레임·BASIC_OPT) 진입

## 알아둘 점

- APK 는 경량이지만 **첫 다운로드 736MB**(와이파이 권장). 모델은 앱 내부 저장소(`files/models`)에만 저장된다.
- 인터넷 권한은 이 최초 다운로드에만 쓰인다. 모델이 준비되면 합성 경로에는 네트워크 요청이 없다.
- 캐릭터 시트는 `filesDir/character_sheets/` 에만 저장되고(임베딩 + 작은 썸네일), 앱을 지우면 함께 사라진다.
- 모델 출처(공개 배포): `inswapper_128.onnx`(insightface, 비상업 라이선스), `det_10g`/`w600k_r50`(buffalo_l).
  앱은 모델을 재배포하지 않고 사용자 기기에서 내려받는다.
- 가속은 **XNNPACK(전 모델) + NNAPI(검출·인식만)** 을 시도하고, 기기에서 실패하면 CPU 로 자동 폴백한다
  (합성 554MB 모델은 NNAPI 파티션 메모리 폭발 위험이 있어 NNAPI 를 쓰지 않는다).
- 추론 스레드는 코어 수에 따라 4~6(빅리틀 고려). 메모리가 빠듯한 기기에서는 `ALL_OPT` 대신 `BASIC_OPT` 로 모델을 연다.
