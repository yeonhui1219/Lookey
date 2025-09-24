// app/src/main/java/com/example/lookey/ui/viewmodel/ScanViewModel.kt
package com.example.lookey.ui.viewmodel

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.lookey.domain.entity.DetectResult
import com.example.lookey.ui.cart.CartPort
import com.example.lookey.ui.scan.ResultFormatter
import com.example.lookey.ui.scan.ResultFormatter.normalizeTtsKo
import com.example.lookey.data.network.Repository
import com.example.lookey.data.remote.dto.navigation.VisionAnalyzeResponse
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlinx.coroutines.channels.Channel


class ScanViewModel(


    private val speak: (String) -> Unit = {},
    private val cart: CartPort? = null,
    private val repoNet: Repository = Repository(),
    private val cacheDir: File,
    /** 현재 화면 프레임 공급자(PreviewView.bitmap 등). 없으면 006은 스텁 */
    private val frameProvider: (() -> Bitmap?)? = null
) : ViewModel() {

    // ===== TTS Queue =====
    // 채널 아이템: 텍스트 또는 순수 대기
    private data class TtsItem(val text: String? = null, val pauseMs: Long = 0L)

    private val ttsQueue = Channel<TtsItem>(Channel.UNLIMITED)
    private var ttsWorker: Job? = null

    init {
        startTtsWorker()
    }

    // 워커
    // ScanViewModel.kt

    private fun startTtsWorker() {
        ttsWorker?.cancel()
        ttsWorker = viewModelScope.launch {
            var lastText: String? = null
            while (isActive) {
                val item = ttsQueue.receive()

                if (item.text == null && item.pauseMs > 0L) {
                    delay(item.pauseMs)
                    continue
                }

                var normalized = normalizeTtsKo(item.text.orEmpty()).trim()
                if (normalized.isBlank() || normalized == lastText) continue

                // 👇 끝절 클리핑 방지: 문장 경계 보정
                normalized = ensureTerminalPause(normalized)

                speak(normalized)   // speakKo 대신: 이미 normalize 됨
                lastText = normalized

                val ms = estimateTtsDurationMs(normalized)
                ttsCooldownUntilMs = SystemClock.elapsedRealtime() + ms + 250L
                delay(ms)
            }
        }
    }

    private fun estimateTtsDurationMs(text: String): Long {
        val perChar = 110L   // ↑ 넉넉하게
        val base = 700L
        val ms = base + text.length * perChar
        return ms.coerceIn(1200L, 8000L)  // 최소 1.2초 보장
    }


    // 문장 끝 강제 휴지 유틸
    private fun ensureTerminalPause(s: String): String {
        // 이미 문장부호(.,!?,… )로 끝나면 제로폭 공간만 추가
        val zeroWidth = "\u200B"  // 발음되지 않음
        return if (s.endsWith(".") || s.endsWith("!") || s.endsWith("?") || s.endsWith("…"))
            s + zeroWidth
        else
            s + "." + zeroWidth
    }


    /** 외부에서 호출하는 유일한 말하기 진입점 */
    private fun sayKo(text: String) {
        viewModelScope.launch { ttsQueue.send(TtsItem(text = text)) }
    }
    private fun sayPause(ms: Long) {
        viewModelScope.launch { ttsQueue.send(TtsItem(text = null, pauseMs = ms)) }
    }





    enum class Mode { SCAN, GUIDE }

    /** 9방향 버킷 (006용 읽어주기 문구) */
    enum class DirectionBucket(val label: String) {
        LEFT_UP("왼쪽 위"), UP("위"), RIGHT_UP("오른쪽 위"),
        LEFT("왼쪽"), CENTER("가운데"), RIGHT("오른쪽"),
        LEFT_DOWN("왼쪽 아래"), DOWN("아래"), RIGHT_DOWN("오른쪽 아래")
    }

    data class UiState(
        val mode: Mode = Mode.SCAN,
        val scanning: Boolean = false,
        val capturing: Boolean = false,
        val current: DetectResult? = null,
        val banner: ResultFormatter.Banner? = null,

        // 005
        val capturedFrames: List<Bitmap> = emptyList(),

        // 장바구니 순차 안내
        val cartGuideQueue: List<String> = emptyList(),
        val cartGuideTargetName: String? = null,
        val showCartGuideModal: Boolean = false,

        // 006
        val guiding: Boolean = false,
        val guideDirection: DirectionBucket? = null,

        // NAV-001 (길 안내)
        val navSummary: String? = null,
        val navActions: List<String> = emptyList(),

        val navBusy: Boolean = false        // GUIDE 버튼 처리 중 표시
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private var lastSpokenId: String? = null
    private var guideJob: Job? = null
    private var lastNavHint: String? = null

    // 006 API 호출 지연용(TTS가 끝났다고 가정 후 1.2초 쿨다운)
    private var ttsCooldownUntilMs: Long = 0L

    fun setMode(mode: Mode) {
        _ui.update {
            it.copy(
                mode = mode,
                scanning = if (mode == Mode.SCAN) it.scanning else false,
                capturing = false
            )
        }
        // ❌ 자동 폴링 금지
        // if (mode == Mode.GUIDE) startGuideLoop() else stopGuideLoop()
        stopGuideLoop()
    }

    // 버튼을 누를 때마다 한 장만 백엔드로 보내고, 그동안 라벨을 “길 안내 중”으로 바꿉니다.
    fun navGuideOnce() {
        viewModelScope.launch {
            // 시작: busy = true
            _ui.update { it.copy(navBusy = true) }
            try {
                val frame = frameProvider?.invoke()
                if (frame == null) {
                    sayKo("카메라 프레임을 가져올 수 없습니다.")
                    return@launch
                }

                val resp = runCatching { repoNet.navGuide(cacheDir, frame) }
                    .onFailure { e -> Log.e("ScanViewModel", "navGuideOnce 실패", e) }
                    .getOrNull()

                val uiMapped = resp?.toNavUi()

                _ui.update {
                    it.copy(
                        navSummary = uiMapped?.summary,
                        navActions = uiMapped?.actions ?: emptyList()
                    )
                }

                uiMapped?.ttsHint?.let { hint ->
                    if (hint.isNotBlank()) sayKo(hint)
                }
            } finally {
                // 끝: busy = false
                _ui.update { it.copy(navBusy = false) }
            }
        }
    }


    // ----------------------------------------
    // NAV-001: 1초 폴링 루프 (새 스펙 data 매핑)
    // ----------------------------------------
    private fun startGuideLoop() {
        if (guideJob?.isActive == true) return
        guideJob = viewModelScope.launch {
            sayKo("길 안내를 시작합니다. 카메라를 천천히 움직여 주세요.")
            while (isActive && _ui.value.mode == Mode.GUIDE) {
                val frame = frameProvider?.invoke()
                if (frame != null) {
                    val resp = runCatching { repoNet.navGuide(cacheDir, frame) }
                        .onFailure { e -> Log.e("ScanViewModel", "navGuide 호출 실패", e) }
                        .getOrNull()

                    val ui = resp?.toNavUi()

                    _ui.update {
                        it.copy(
                            navSummary = ui?.summary,
                            navActions = ui?.actions ?: emptyList()
                        )
                    }

                    val hint = ui?.ttsHint
                    if (!hint.isNullOrBlank() && hint != lastNavHint) {
                        sayKo(hint)          // 👈 교정 적용
                        lastNavHint = hint
                    }

                }
                delay(1000)
            }
        }
    }

    private fun stopGuideLoop() {
        guideJob?.cancel()
        lastNavHint = null
        _ui.update { it.copy(navSummary = null, navActions = emptyList()) }
    }


    /** NAV 응답 → UI용 요약/액션/음성 힌트 매핑 */
    private data class NavUi(val summary: String?, val actions: List<String>, val ttsHint: String?)

    private fun VisionAnalyzeResponse.toNavUi(): NavUi? {
        val d = data ?: return NavUi(null, emptyList(), null)

        // 이동 가능 여부
        val hasMove = d.directions.left || d.directions.front || d.directions.right

        // 이동 가능 요약(텍스트 UI 용 — 음성과는 별개)
        val goList = buildList {
            if (d.directions.left) add("왼쪽")
            if (d.directions.front) add("정면")
            if (d.directions.right) add("오른쪽")
        }
        val goSummary = if (goList.isEmpty()) "이동 가능한 방향이 없습니다."
        else "이동 가능: ${goList.joinToString(", ")}"

        fun tri(label: String, l: Boolean, f: Boolean, r: Boolean): String? {
            val where = buildList {
                if (l) add("왼쪽")
                if (f) add("정면")
                if (r) add("오른쪽")
            }
            return if (where.isEmpty()) null else "$label: ${where.joinToString(", ")}"
        }

        val peopleMsg = tri("사람 감지", d.people.left, d.people.front, d.people.right)
        val obsMsg    = tri("장애물", d.obstacles.left, d.obstacles.front, d.obstacles.right)

        // 카테고리 한글 매핑
        val categoryKo: String? = when (d.category?.lowercase()) {
            null, "", "unknown" -> null        // 안내 X
            "snack", "snacks" -> "과자"         // ← 요구사항
            "beverage", "beverages", "drink", "drinks" -> "음료"
            else -> d.category                  // 이미 한글일 가능성
        }

        // 액션(화면용)
        val actions = buildList {
            if (d.directions.left) add("왼쪽으로 이동")
            if (d.directions.front) add("앞으로 이동")
            if (d.directions.right) add("오른쪽으로 이동")
            if (d.counter) add("계산대 방향")
            if (categoryKo != null) add("현재 구역: $categoryKo")
            if (peopleMsg != null) add(peopleMsg)
            if (obsMsg != null) add(obsMsg)
        }

        // 주의 음성
        val caution = when {
            d.people.front || d.obstacles.front -> "정면 주의"
            else -> null
        }

        // 이동 음성(이동 불가면 무음)
        val goTtsSafe: String? = if (hasMove) {
            when {
                d.directions.front -> "앞으로 이동 가능합니다"
                d.directions.right -> "오른쪽으로 이동 가능합니다"
                d.directions.left  -> "왼쪽으로 이동 가능합니다"
                else -> null
            }
        } else null

        // 카테고리 음성(unknown/null이면 무음)
        val categoryTts = categoryKo?.let { "현재 구역은 ${it}입니다" }

        // 최종 TTS: 비어있으면 null로 처리해서 speakKo 호출 안 되게
        val tts = listOfNotNull(caution, goTtsSafe, categoryTts)
            .joinToString(". ")
            .ifBlank { null }

        val summary = buildList {
            add(goSummary)
            if (d.counter) add("계산대 감지")
        }.joinToString(" | ")

        return NavUi(summary = summary, actions = emptyList(), ttsHint = tts)
    }

    // ----------------------------------------
    // PRODUCT-005: 1장 업로드 → 서버 호출 → 큐/모달
    // ----------------------------------------
    fun startPanorama() {
        if (_ui.value.mode != Mode.SCAN) return

        viewModelScope.launch {
            _ui.update {
                it.copy(
                    scanning = true,
                    capturing = true,
                    capturedFrames = emptyList(),
                    banner = null,
                    cartGuideQueue = emptyList(),
                    cartGuideTargetName = null,
                    showCartGuideModal = false
                )
            }

            val frame = frameProvider?.invoke()
            if (frame == null) {
                _ui.update { it.copy(capturing = false, scanning = false) }
                return@launch
            }

            val res = runCatching { repoNet.productShelfSearch(cacheDir, frame) }.getOrNull()

            delay(3000)
            _ui.update { it.copy(capturing = false, scanning = false) }

            if (res != null) {
                val matched = res.result.matchedNames.orEmpty()
                val count = res.result.count ?: 0
                val next = matched.firstOrNull()

                val bannerText = when {
                    count == 0 -> "상품을 찾을 수 없습니다. 카메라를 상품에 가까이 대주세요."
                    matched.isEmpty() -> "인식된 상품이 장바구니에 없습니다."
                    else -> "상품 ${matched.size}개를 찾았습니다."
                }

                // ❗ 모달은 나중에 띄우기 위해 일단 false
                _ui.update { s ->
                    s.copy(
                        banner = ResultFormatter.Banner(
                            type = if (count > 0) ResultFormatter.Banner.Type.SUCCESS else ResultFormatter.Banner.Type.INFO,
                            text = bannerText
                        ),
                        cartGuideQueue = matched,
                        cartGuideTargetName = next,
                        showCartGuideModal = false    // ✨ 바로 띄우지 않음
                    )
                }

                sayKo(bannerText)

                viewModelScope.launch {
                    // 배너 노출 시간
                    delay(2500)
                    // 배너를 내리고
                    _ui.update { it.copy(banner = null) }
                    // 아주 살짝 숨 고르고 모달 오픈 (배너와 겹침 방지)
                    delay(150)
                    _ui.update { it.copy(showCartGuideModal = (next != null)) } // ✨ 여기서 모달 오픈
                }
            } else {
                println("PRODUCT-005 failed or null response")
            }
        }
    }

    // ----------------------------------------
    // PRODUCT-006: 상대 위치 → 단일 인식
    //  - 음성 안내가 나갈 때는 API 호출 금지 (TTS 후 1.2초 대기)
    // ----------------------------------------
    fun onCartGuideConfirm() {
        val target = _ui.value.cartGuideTargetName ?: return
        println("=== onCartGuideConfirm called for product: $target ===")
        sayKo("$target 를 찾기 시작합니다. 카메라를 천천히 움직여 주세요.")
        _ui.update { it.copy(showCartGuideModal = false, guiding = true, guideDirection = null) }
        start006Loop(target)
    }

    fun onCartGuideSkip() {
        proceedToNextCartTarget()
    }

    private fun start006Loop(targetName: String) {
        viewModelScope.launch {
            println("=== start006Loop called ===")
            println("frameProvider is null? ${frameProvider == null}")

            if (frameProvider == null) {
                println("frameProvider is NULL - using stub")
                return@launch start006StubOnce(targetName)
            }

            println("=== Starting 006 Loop for product: $targetName ===")

            // 첫 안내 후 1초 대기
            delay(1000)

            // 상품을 찾을 때까지 반복 (최대 10회)
            repeat(10) { attempt ->
                println("Attempt ${attempt + 1} of 10")

                // 🔒 TTS 쿨다운 동안은 호출 지연
                val now = SystemClock.elapsedRealtime()
                if (now < ttsCooldownUntilMs) {
                    delay(ttsCooldownUntilMs - now + 50)
                }

                val frame = frameProvider.invoke()
                if (frame == null) {
                    println("Frame is NULL at attempt ${attempt + 1}")
                    delay(500)
                    return@repeat  // 다음 반복으로
                }

                println("Got frame, calling API...")
                val res = try {
                    val apiResponse = repoNet.productLocation(cacheDir, frame, targetName)
                    println("API Response received successfully")
                    println("Raw response: $apiResponse")
                    apiResponse
                } catch (e: Exception) {
                    println("API call failed: ${e.message}")
                    e.printStackTrace()
                    null
                }

                // 상세한 응답 로깅
                println("=== 006 API Full Response ===")
                println("Status: ${res?.status}")
                println("Message: ${res?.message}")
                println("CaseType: ${res?.result?.caseType}")
                println("Target: ${res?.result?.target}")
                println("Target.name: ${res?.result?.target?.name}")
                println("Target.directionBucket: ${res?.result?.target?.directionBucket}")
                println("Info: ${res?.result?.info}")
                println("=========================")

                // caseType은 대소문자 구분 없이 처리
                val caseType = res?.result?.caseType?.uppercase()
                println("Processing case type: $caseType")

                // caseType이 null이어도 directionBucket이 있으면 방향 안내
                val hasDirection = res?.result?.target?.directionBucket != null

                when {
                    caseType == "DIRECTION" || hasDirection -> {
                        println(">>> Entering DIRECTION case")
                        val directionStr = res.result.target?.directionBucket
                        println("Direction response: $directionStr")

                        // 방향 매핑 - 더 자연스러운 안내 메시지
                        println("Mapping direction: '$directionStr'")
                        val directionMessage = when(directionStr) {
                            "왼쪽위" -> "왼쪽 위"
                            "위" -> "위쪽"
                            "오른쪽위" -> "오른쪽 위"
                            "왼쪽" -> "왼쪽"
                            "가운데", "중간" -> {
                                // 가운데인 경우 특별 처리 - 가까이 가라고 안내
                                println("CENTER detected - speaking special message")
                                sayKo("상품이 정면에 있습니다. 가까이 가주세요.")
                                ttsCooldownUntilMs = SystemClock.elapsedRealtime() + 2000L
                                delay(1500)
                                null // 추가 메시지 없음
                            }
                            "오른쪽" -> "오른쪽"
                            "왼쪽아래" -> "왼쪽 아래"
                            "아래" -> "아래쪽"
                            "오른쪽아래" -> "오른쪽 아래"
                            else -> {
                                println("Unknown direction: '$directionStr', using as is")
                                directionStr
                            }
                        }
                        println("Direction message will be: '$directionMessage'")

                        val dir = directionStr?.toDirectionBucketOrNull()
                        _ui.update { it.copy(guideDirection = dir) }

                        if (!directionMessage.isNullOrEmpty()) {
                            val message = "${directionMessage}로 이동하세요"
                            sayKo(message)
//                            speak(normalizeTtsKo(message))
//                            println("!!! SPEAKING DIRECTION: '$message'")
//                            val speakResult = speak(message)
//                            println("TTS speak() returned: $speakResult")
                            // 🕒 안내 음성 후 2초 동안 추가 호출 금지 (TTS + 이동 시간)
                            ttsCooldownUntilMs = SystemClock.elapsedRealtime() + 2000L
                        } else {
                            println("WARNING: directionMessage is null or empty!")
                        }

                        // 다음 촬영까지 대기
                        delay(1500)
                    }
                    caseType == "SINGLE_RECOGNIZED" || caseType == "RECOGNIZED" || caseType == "FOUND" -> {
                        val info = res.result.info
                        println("Product found! Info: $info")

                        // 찾았음 알림
                        sayKo("상품을 찾았습니다!")
                        delay(500)

                        val det = DetectResult(
                            id = info?.name ?: targetName,
                            name = info?.name ?: targetName,
                            price = info?.price,
                            promo = info?.event,
                            hasAllergy = info?.allergy == true,
                            allergyNote = if (info?.allergy == true) "알레르기 주의" else null,
                            confidence = 0.95f
                        )

                        // 상품 정보 음성 안내
                        val priceText = info?.price?.let { "${it}원" } ?: ""
                        val eventText = info?.event?.let { "$it 행사중" } ?: ""
                        val allergyText = if (info?.allergy == true) "알레르기 주의 상품입니다" else ""

                        val fullMessage = listOfNotNull(
                            priceText,
                            eventText,
                            allergyText
                        ).joinToString(". ")

                        // 상세 안내 fullMessage
//                        if (fullMessage.isNotEmpty()) {
//                            speakKo(fullMessage)
//                        }

                        val banner = ResultFormatter.toBanner(det)
                        _ui.update { it.copy(banner = banner, guiding = false, guideDirection = null) }

                        viewModelScope.launch {
                            delay(700)                 // 앞의 fullMessage TTS와 겹치지 않게 살짝 텀
                            speakBannerSlow(banner.text)
                        }

                        cart?.remove(CartLine(name = det.name))
                        proceedToNextCartTarget()

                        println("=== Product recognition completed ===")
                        return@launch
                    }
                    else -> {
                        // 서버에서 아직 못 찾음 → 잠시 후 재시도
                        println("WARNING: Unknown case type: '$caseType'")
                        println("Original caseType (before uppercase): '${res?.result?.caseType}'")
                        println("Full result: ${res?.result}")

                        // 혹시 info에 데이터가 있으면 찾은 것으로 처리
                        if (res?.result?.info != null && res.result.info.name != null) {
                            println("Found info in unknown case type, treating as RECOGNIZED")
                            // SINGLE_RECOGNIZED 로직 실행
                            val info = res.result.info
                            sayKo("상품을 찾았습니다!")
                            delay(500)

                            val det = DetectResult(
                                id = info.name ?: targetName,
                                name = info.name ?: targetName,
                                price = info.price,
                                promo = info.event,
                                hasAllergy = info.allergy == true,
                                allergyNote = if (info.allergy == true) "알레르기 주의" else null,
                                confidence = 0.95f
                            )

                            val priceText = info.price?.let { "${it}원" } ?: ""
                            val eventText = info.event?.let { "$it 행사중" } ?: ""
                            val allergyText = if (info.allergy == true) "알레르기 주의 상품입니다" else ""

                            val fullMessage = listOfNotNull(priceText, eventText, allergyText).joinToString(". ")
//                            if (fullMessage.isNotEmpty()) speakKo(fullMessage)

                            val banner = ResultFormatter.toBanner(det)
                            _ui.update { it.copy(banner = banner, guiding = false, guideDirection = null) }

                            viewModelScope.launch {
                                delay(700)
                                speakBannerSlow(banner.text)
                            }

                            cart?.remove(CartLine(name = det.name))
                            proceedToNextCartTarget()
                            return@launch
                        }

                        if (attempt == 9) {
                            sayKo("$targetName 를 찾을 수 없습니다. 다시 시도해주세요.")
                        } else if (attempt % 3 == 2) {
                            sayKo("계속 찾고 있습니다.")
                        }
                        delay(1000)
                    }
                }
            }
            println("=== 006 Loop ended ===")
            _ui.update { it.copy(guiding = false, guideDirection = null) }
        }
    }

    /** (프레임 공급자 없을 때) 스텁 1회 */
    private fun start006StubOnce(targetName: String) {
        viewModelScope.launch {
            val dir = DirectionBucket.values().random()
            _ui.update { it.copy(guideDirection = dir) }
            sayKo("$targetName 이(가) ${dir.label}에 있습니다.")
            delay(500)
            val info = DetectResult(
                id = targetName, name = targetName,
                price = listOf(1500, 1700, 2000, 2200, 2500).random(),
                promo = listOf("1+1", "2+1", null).random(),
                hasAllergy = listOf(true, false).random(),
                allergyNote = "유당 포함", confidence = 0.95f
            )
            _ui.update { it.copy(banner = ResultFormatter.toBanner(info), guiding = false, guideDirection = null) }
            cart?.remove(CartLine(name = info.name))
            proceedToNextCartTarget()
            sayKo(ResultFormatter.toVoice(info).text)
        }
    }


    /** 배너를 조각내어 천천히 읽기: 더미/문장 합성 없이, 파트별 순차 enqueue */
    private fun speakBannerSlow(text: String, pauseMs: Long = 350L) {
        val chunks = text.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        if (chunks.isEmpty()) return

        // 1) 첫 파트 (예: "제주감귤 200ML") → 교정만 적용
        val first = normalizeTtsKo(chunks.first())
        sayKo(first)

        // 2) 나머지 파트는 짧게 쉬고 그대로 읽기 (예: "2200원")
        chunks.drop(1).forEach { part ->
            sayPause(pauseMs)                    // ❗ 더미 텍스트 대신 '진짜 대기'
            sayKo(normalizeTtsKo(part))
        }
    }





    private fun proceedToNextCartTarget() {
        val q = _ui.value.cartGuideQueue
        if (q.isEmpty()) {
            _ui.update { it.copy(cartGuideTargetName = null, showCartGuideModal = false) }
            return
        }
        val rest = q.drop(1)
        val next = rest.firstOrNull()

        // ✨ 상세정보 배너(또는 직전 배너)가 보일 시간을 주고 다음 모달 오픈
        viewModelScope.launch {
            // 배너가 떠 있을 법한 시간을 보장 (start006Loop에서 배너를 바로 세팅하므로 동일 2.5초 사용)
            delay(2500)
            // 혹시 남아있다면 내리고
            _ui.update { it.copy(banner = null) }
            // 다음 타겟으로 모달 오픈
            _ui.update {
                it.copy(
                    cartGuideQueue = rest,
                    cartGuideTargetName = next,
                    showCartGuideModal = (next != null)
                )
            }
        }
    }











    /** 임시 캡처(placeholder) — 필요 시 테스트용으로 사용 */
    private fun captureFrame(@Suppress("UNUSED_PARAMETER") index: Int) {
        val placeholder = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        _ui.update { it.copy(capturedFrames = it.capturedFrames + placeholder) }
    }

    fun clearCapturedFrames() { _ui.update { it.copy(capturedFrames = emptyList()) } }

    fun onDetected(result: DetectResult) {
        val banner = ResultFormatter.toBanner(result)
        _ui.update { it.copy(current = result, banner = banner) }
        if (result.id != lastSpokenId) {
            speak(ResultFormatter.toVoice(result).text)
            lastSpokenId = result.id
        }
    }

    fun clearBanner() { _ui.update { it.copy(banner = null) } }

    fun debugShowBannerSample() {
        _ui.update {
            it.copy(
                banner = ResultFormatter.Banner(
                    type = ResultFormatter.Banner.Type.INFO,
                    text = "먹태깡 청양마요 맛 | 1,700원 | 2+1 행사품입니다."
                )
            )
        }
    }

    fun debugShowCartGuideModalSample(name: String = "코카콜라 제로 500ml") {
        _ui.update { it.copy(cartGuideTargetName = name, showCartGuideModal = true) }
    }






    // === util ===
    private fun String.toDirectionBucketOrNull(): DirectionBucket? = when (this) {
        "왼쪽위" -> DirectionBucket.LEFT_UP
        "위" -> DirectionBucket.UP
        "오른쪽위" -> DirectionBucket.RIGHT_UP
        "왼쪽" -> DirectionBucket.LEFT
        "가운데", "중간" -> DirectionBucket.CENTER
        "오른쪽" -> DirectionBucket.RIGHT
        "왼쪽아래" -> DirectionBucket.LEFT_DOWN
        "아래" -> DirectionBucket.DOWN
        "오른쪽아래" -> DirectionBucket.RIGHT_DOWN
        else -> null
    }

    // 한국어 TTS 단위 교정 후 말하기 (항상 이거만 쓰면 누락 방지)
    private fun speakKo(text: String) = speak(normalizeTtsKo(text))
}
