package vn.tung.facedemo

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.format.DateFormat
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Face tuning, face registration (live camera + gallery reference photos),
 * and dashboard/Pomodoro configuration screen.
 */
class SettingsActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val recognizer = Executors.newSingleThreadExecutor()
    private val recognizing = AtomicBoolean(false)

    private lateinit var store: FaceStore
    @Volatile private var engine: FaceEngine? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraUses: Array<androidx.camera.core.UseCase> = emptyArray()
    private var frontCamera = true

    private class Known(val box: RectF, val embedding: FloatArray, val match: FaceStore.Match)
    @Volatile private var known: List<Known> = emptyList()
    @Volatile private var lastLuma = 0
    @Volatile private var targetName: String? = null

    private lateinit var preview: PreviewView
    private lateinit var faceOverlay: OverlayView
    private lateinit var liveStatus: TextView
    private lateinit var facesList: LinearLayout
    private lateinit var lastScanLabel: TextView
    private lateinit var thresholdValue: TextView
    private lateinit var thresholdBar: SeekBar
    private lateinit var detectValue: TextView
    private lateinit var detectBar: SeekBar
    private lateinit var windowChips: LinearLayout
    private lateinit var intervalChips: LinearLayout
    private lateinit var dimChips: LinearLayout
    private lateinit var pomoChips: LinearLayout

    private val mediumFont by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val regularFont by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else liveStatus.text = "Chưa có quyền camera"
    }

    private val pickImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) importReferencePhotos(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = FaceStore(this)
        targetName = store.entries().keys.firstOrNull()
        setContentView(buildLayout())
        hideSystemBars()
        rebuildEngine(AppConfig.detectConfidence(this))

        // When already granted, onResume starts the camera.
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            askCamera.launch(Manifest.permission.CAMERA)
        }
        refreshAllUi()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        refreshLastScanUi()
        if (cameraUses.isEmpty() && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        }
    }

    /** Release the camera as soon as we leave, so the Dashboard scan can use it (it resumes before we are destroyed). */
    override fun onPause() {
        super.onPause()
        releaseCamera()
    }

    private fun releaseCamera() {
        if (cameraUses.isNotEmpty()) {
            try { cameraProvider?.unbind(*cameraUses) } catch (e: Exception) { Log.w(TAG, "camera unbind failed", e) }
        }
        cameraUses = emptyArray()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseCamera()
        worker.shutdown()
        recognizer.execute { engine?.close(); engine = null }
        recognizer.shutdown()
    }

    private fun rebuildEngine(confidence: Float) {
        recognizer.execute {
            engine?.close()
            engine = FaceEngine(this, confidence)
        }
    }

    // ---------------------------------------------------------------- layout

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_BLACK)
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }

        // Top bar
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))

            addView(pillButton("← QUAY LẠI", ACCENT_SKY, BG_SURFACE) { finish() })
            addView(text("CÀI ĐẶT NHẬN DIỆN & DASHBOARD", 13f, TXT_SECONDARY, mediumFont).apply {
                letterSpacing = 0.08f
                setPadding(dp(16), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(pillButton("+ NGƯỜI MỚI", ACCENT_GREEN, BG_SURFACE) { promptNewPersonForCapture() })
        })

        root.addView(hairline())

        // Split 2 columns
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }

        // Left: Live camera + capture + ref photos + saved faces
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(16), 0)
        }

        val camFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF0A0E14.toInt())
            preview = PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
            faceOverlay = OverlayView(context)
            addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(faceOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

            liveStatus = text("Đang tải model…", 12f, TXT_PRIMARY, mediumFont).apply {
                setBackgroundColor(0xAA000000.toInt())
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            addView(liveStatus, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        left.addView(camFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        left.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
            addView(pillButton("CHỤP THÊM MẪU", ACCENT_GREEN, BG_SURFACE) { captureCurrentFace() }
                .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            addView(pillButton("THÊM ẢNH REF", ACCENT_SKY, BG_SURFACE) { pickImages.launch("image/*") }
                .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })

        left.addView(text("KHUÔN MẶT ĐÃ LƯU (CHẠM ĐỂ CHỌN)", 11f, TXT_MUTED, mediumFont).apply {
            letterSpacing = 0.08f
            setPadding(0, dp(2), 0, dp(6))
        })
        facesList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(facesList)
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(110)))

        body.addView(left, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.44f))
        body.addView(View(this).apply { setBackgroundColor(DIVIDER) }, LinearLayout.LayoutParams(dp(1), MATCH_PARENT))

        // Right: Tuning controls
        val rightContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(4), dp(12))
        }

        lastScanLabel = text("", 12f, TXT_SECONDARY).apply { setPadding(0, 0, 0, dp(12)) }
        rightContent.addView(lastScanLabel)

        // Cosine threshold
        val (thrRow, thrVal, thrSeek) = buildSliderRow(
            title = "NGƯỠNG KHỚP (COSINE)",
            minProgress = 0,
            maxProgress = 45, // 0.40 .. 0.85
            step = 0.01f,
            base = 0.40f,
            onValue = { v ->
                AppConfig.setFaceThreshold(this, v)
                thresholdValue.text = "%.2f".format(v)
            }
        )
        thresholdValue = thrVal
        thresholdBar = thrSeek
        rightContent.addView(thrRow)

        // BlazeFace confidence
        val (detRow, detVal, detSeek) = buildSliderRow(
            title = "ĐỘ NHẠY TÌM MẶT (BLAZEFACE)",
            minProgress = 0,
            maxProgress = 10, // 0.30 .. 0.80 (step 0.05)
            step = 0.05f,
            base = 0.30f,
            onValue = { v ->
                AppConfig.setDetectConfidence(this, v)
                detectValue.text = "%.2f".format(v)
                rebuildEngine(v)
            }
        )
        detectValue = detVal
        detectBar = detSeek
        rightContent.addView(detRow)

        // Scan window
        rightContent.addView(sectionLabel("THỜI GIAN QUÉT TỐI ĐA"))
        windowChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rightContent.addView(windowChips)

        // Check interval
        rightContent.addView(sectionLabel("TẦN SUẤT TỰ QUÉT"))
        intervalChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rightContent.addView(intervalChips)

        // Dim brightness
        rightContent.addView(sectionLabel("ĐỘ SÁNG KHI VẮNG MẶT"))
        dimChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rightContent.addView(dimChips)

        // Pomodoro
        rightContent.addView(sectionLabel("POMODORO (TẬP TRUNG / NGHỈ)"))
        pomoChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rightContent.addView(pomoChips)

        body.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(rightContent)
        }, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.56f))

        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return root
    }

    private fun buildSliderRow(
        title: String,
        minProgress: Int,
        maxProgress: Int,
        step: Float,
        base: Float,
        onValue: (Float) -> Unit,
    ): Triple<LinearLayout, TextView, SeekBar> {
        val valueTv = text("", 14f, ACCENT_SKY, mediumFont)
        val seek = SeekBar(this).apply { max = maxProgress }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text(title, 11f, TXT_MUTED, mediumFont).apply { letterSpacing = 0.08f },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(stepBtn("−") {
                    seek.progress = (seek.progress - 1).coerceIn(minProgress, maxProgress)
                })
                addView(valueTv.apply { setPadding(dp(10), 0, dp(10), 0) })
                addView(stepBtn("+") {
                    seek.progress = (seek.progress + 1).coerceIn(minProgress, maxProgress)
                })
            })
            addView(seek, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = ((base + progress * step) * 100f).roundToInt() / 100f
                onValue(v)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        return Triple(row, valueTv, seek)
    }

    private fun refreshAllUi() {
        refreshLastScanUi()
        refreshFacesUi()

        val thr = AppConfig.faceThreshold(this)
        thresholdBar.progress = ((thr - 0.40f) / 0.01f).roundToInt().coerceIn(0, 45)
        thresholdValue.text = "%.2f".format(thr)

        val det = AppConfig.detectConfidence(this)
        detectBar.progress = ((det - 0.30f) / 0.05f).roundToInt().coerceIn(0, 10)
        detectValue.text = "%.2f".format(det)

        refreshWindowChips()
        refreshIntervalChips()
        refreshDimChips()
        refreshPomoChips()
    }

    private fun refreshLastScanUi() {
        val last = AppConfig.lastScan(this)
        lastScanLabel.text = if (last == null) {
            "Lần quét Dashboard gần nhất: chưa có dữ liệu"
        } else {
            val t = DateFormat.format("HH:mm:ss", last.atMs)
            val who = if (last.name.isNotBlank()) "${last.name} · %.3f".format(last.score) else "không khớp"
            "Quét gần nhất ($t): $who · ${last.boxes} mặt · luma ${last.luma}"
        }
    }

    private fun refreshFacesUi() {
        facesList.removeAllViews()
        val entries = store.entries()
        if (entries.isEmpty()) {
            facesList.addView(text("Chưa có khuôn mặt nào. Hãy chụp mẫu hoặc thêm ảnh ref.", 12f, TXT_MUTED))
            return
        }
        if (targetName == null || !entries.containsKey(targetName)) {
            targetName = entries.keys.firstOrNull()
        }
        for ((name, count) in entries) {
            val selected = name == targetName
            facesList.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(if (selected) 0xFF10202C.toInt() else BG_SURFACE)
                    if (selected) setStroke(dp(1), ACCENT_SKY)
                }
                setOnClickListener {
                    targetName = name
                    refreshFacesUi()
                }
                addView(text(
                    "${if (selected) "● " else ""}$name · $count mẫu",
                    13f,
                    if (selected) ACCENT_SKY else TXT_PRIMARY,
                    mediumFont
                ), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(text("Xoá", 12f, ACCENT_RED, mediumFont).apply {
                    setPadding(dp(10), dp(4), dp(4), dp(4))
                    setOnClickListener { confirmDeletePerson(name) }
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
    }

    private fun refreshWindowChips() {
        val cur = AppConfig.checkWindowMs(this)
        val options = listOf(3_000L to "3s", 6_000L to "6s", 10_000L to "10s", 15_000L to "15s")
        renderChips(windowChips, options.map { (ms, label) ->
            Chip(label, ms == cur) {
                AppConfig.setCheckWindowMs(this, ms)
                refreshWindowChips()
            }
        })
    }

    private fun refreshIntervalChips() {
        val cur = AppConfig.checkIntervalMs(this)
        val options = listOf(
            15_000L to "15s",
            30_000L to "30s",
            60_000L to "1p",
            300_000L to "5p",
            600_000L to "10p",
            1_800_000L to "30p",
            0L to "Tắt",
        )
        val chips = options.map { (ms, label) ->
            Chip(label, ms == cur) {
                AppConfig.setCheckIntervalMs(this, ms)
                refreshIntervalChips()
            }
        } + Chip(if (options.none { it.first == cur } && cur > 0L) "${cur / 1000}s" else "…",
            options.none { it.first == cur } && cur > 0L) { showCustomIntervalDialog(cur) }
        renderChips(intervalChips, chips)
    }

    private fun refreshDimChips() {
        val cur = AppConfig.dimBrightness(this)
        val options = listOf(0.01f to "1%", 0.05f to "5%", 0.15f to "15%", -1f to "Không giảm")
        renderChips(dimChips, options.map { (v, label) ->
            Chip(label, kotlin.math.abs(v - cur) < 0.005f) {
                AppConfig.setDimBrightness(this, v)
                refreshDimChips()
            }
        })
    }

    private fun refreshPomoChips() {
        val enabled = AppConfig.pomoEnabled(this)
        val w = AppConfig.pomoWorkMin(this)
        val b = AppConfig.pomoBreakMin(this)
        val presets = listOf(60 to 10, 50 to 10, 45 to 10, 25 to 5)
        val chips = presets.map { (pw, pb) ->
            Chip("$pw/$pb", enabled && w == pw && b == pb) {
                AppConfig.setPomo(this, true, pw, pb)
                refreshPomoChips()
            }
        } + Chip("Tắt", !enabled) {
            AppConfig.setPomo(this, false, w, b)
            refreshPomoChips()
        } + Chip(if (enabled && presets.none { it.first == w && it.second == b }) "$w/$b" else "…",
            enabled && presets.none { it.first == w && it.second == b }) { showCustomPomoDialog(w, b) }
        renderChips(pomoChips, chips)
    }

    private data class Chip(val label: String, val active: Boolean, val onClick: () -> Unit)

    private fun renderChips(container: LinearLayout, chips: List<Chip>) {
        container.removeAllViews()
        chips.forEach { c ->
            container.addView(TextView(this).apply {
                text = c.label
                textSize = 12f
                typeface = mediumFont
                setTextColor(if (c.active) BG_BLACK else TXT_PRIMARY)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(if (c.active) ACCENT_SKY else BG_SURFACE)
                }
                setOnClickListener { c.onClick() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
    }

    // ---------------------------------------------------------------- live camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get().also { cameraProvider = it }
            val aspect = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            val previewUse = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                .build().also { it.surfaceProvider = preview.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspect)
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build().also { it.setAnalyzer(worker, ::analyzeFrame) }

            frontCamera = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
            val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            try {
                releaseCamera()
                provider.bindToLifecycle(this, selector, previewUse, analysis)
                cameraUses = arrayOf(previewUse, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "camera bind failed", e)
            }
        }, mainExecutor)
    }

    private fun analyzeFrame(image: ImageProxy) {
        val rotation = image.imageInfo.rotationDegrees
        val raw = image.use { it.toBitmap() }
        val eng = engine ?: return
        val bmp = try {
            if (rotation == 0) raw else Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true
            )
        } catch (e: Exception) {
            Log.e(TAG, "rotate failed", e)
            return
        }
        lastLuma = sampleLuma(bmp)

        val boxes = try {
            eng.detect(bmp)
        } catch (e: Exception) {
            Log.e(TAG, "detect failed", e)
            return
        }
        if (boxes.isNotEmpty() && recognizing.compareAndSet(false, true)) {
            recognizer.execute {
                try {
                    val embs = eng.embed(bmp, boxes)
                    known = boxes.zip(embs).map { (b, e) -> Known(b, e, store.match(e)) }
                } finally {
                    recognizing.set(false)
                }
            }
        } else if (boxes.isEmpty()) {
            known = emptyList()
        }

        val thr = AppConfig.faceThreshold(this)
        val items = boxes.map { box ->
            val m = known.maxByOrNull { iou(it.box, box) }?.takeIf { iou(it.box, box) > 0.3f }?.match
            when {
                m == null -> OverlayView.Item(box, "…", false)
                m.name != null && m.score >= thr -> OverlayView.Item(box, "${m.name} %.2f".format(m.score), true)
                m.name != null -> OverlayView.Item(box, "? %.2f".format(m.score), false)
                else -> OverlayView.Item(box, "?", false)
            }
        }
        runOnUiThread {
            faceOverlay.update(bmp.width, bmp.height, frontCamera, items)
            val best = known.maxByOrNull { it.match.score }?.match
            liveStatus.text = when {
                boxes.isEmpty() -> "Không thấy mặt · luma $lastLuma"
                best?.name != null -> "${best.name} %.3f (ngưỡng %.2f) · luma $lastLuma".format(best.score, thr)
                else -> "${boxes.size} mặt · chưa lưu · luma $lastLuma"
            }
        }
    }

    // ---------------------------------------------------------------- face capture & ref import

    private fun captureCurrentFace() {
        val face = known.maxByOrNull { it.box.width() * it.box.height() }
        if (face == null) {
            Toast.makeText(this, "Chưa thấy mặt rõ — nhìn thẳng camera rồi thử lại", Toast.LENGTH_SHORT).show()
            return
        }
        val name = targetName
        if (!name.isNullOrBlank()) {
            store.add(name, face.embedding)
            refreshFacesUi()
            Toast.makeText(this, "Đã lưu mẫu #${store.entries()[name]} cho $name", Toast.LENGTH_SHORT).show()
        } else {
            promptNameDialog("Đăng ký khuôn mặt") { entered ->
                store.add(entered, face.embedding)
                targetName = entered
                refreshFacesUi()
                Toast.makeText(this, "Đã lưu $entered", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun promptNewPersonForCapture() {
        val face = known.maxByOrNull { it.box.width() * it.box.height() }
        if (face == null) {
            Toast.makeText(this, "Đưa mặt vào camera trước khi bấm + Người mới", Toast.LENGTH_SHORT).show()
            return
        }
        promptNameDialog("Thêm người mới") { entered ->
            store.add(entered, face.embedding)
            targetName = entered
            refreshFacesUi()
            Toast.makeText(this, "Đã lưu $entered", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importReferencePhotos(uris: List<Uri>) {
        val chosen = targetName
        if (chosen.isNullOrBlank()) {
            promptNameDialog("Tên người cho ảnh ref") { entered ->
                targetName = entered
                runImportPhotos(entered, uris)
            }
        } else {
            runImportPhotos(chosen, uris)
        }
    }

    private fun runImportPhotos(name: String, uris: List<Uri>) {
        Toast.makeText(this, "Đang xử lý ${uris.size} ảnh…", Toast.LENGTH_SHORT).show()
        recognizer.execute {
            val eng = engine
            var added = 0
            if (eng != null) for (uri in uris) {
                try {
                    val bmp = decodeScaledBitmap(uri) ?: continue
                    val boxes = eng.detect(bmp)
                    if (boxes.isNotEmpty()) {
                        val embs = eng.embed(bmp, listOf(boxes.first()))
                        if (embs.isNotEmpty()) {
                            store.add(name, embs.first())
                            added++
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "import photo failed: $uri", e)
                }
            }
            runOnUiThread {
                refreshFacesUi()
                val msg = if (added > 0) "Đã thêm $added mẫu từ ảnh cho $name" else "Không tìm thấy khuôn mặt trong ảnh đã chọn"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun decodeScaledBitmap(uri: Uri): Bitmap? = try {
        val orientation = contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxDim / sample > 1024) sample *= 2

        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.preScale(-1f, 1f)
        }
        if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    } catch (e: Exception) {
        Log.e(TAG, "decode image failed", e)
        null
    }

    // ---------------------------------------------------------------- dialogs & helpers

    private fun promptNameDialog(title: String, onSave: (String) -> Unit) {
        val input = EditText(this).apply { hint = "Tên (vd: Tung)" }
        darkDialog()
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) onSave(n)
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun confirmDeletePerson(name: String) {
        darkDialog()
            .setTitle("Xoá khuôn mặt \"$name\"?")
            .setPositiveButton("Xoá") { _, _ ->
                store.remove(name)
                if (targetName == name) targetName = store.entries().keys.firstOrNull()
                refreshFacesUi()
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showCustomIntervalDialog(curMs: Long) {
        val sec = ((if (curMs > 0L) curMs else AppConfig.DEFAULT_CHECK_INTERVAL_MS) / 1_000L)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Số giây (tối thiểu 10)"
            setText(sec.toString())
        }
        darkDialog()
            .setTitle("Tần suất tự quét (giây)")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val s = input.text.toString().trim().toLongOrNull() ?: return@setPositiveButton
                AppConfig.setCheckIntervalMs(this, s.coerceAtLeast(10L) * 1_000L)
                refreshIntervalChips()
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showCustomPomoDialog(curWork: Int, curBreak: Int) {
        val workInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(curWork.toString())
        }
        val breakInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(curBreak.toString())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(text("Phút tập trung:", 13f, TXT_SECONDARY))
            addView(workInput)
            addView(text("Phút nghỉ:", 13f, TXT_SECONDARY).apply { setPadding(0, dp(8), 0, 0) })
            addView(breakInput)
        }
        darkDialog()
            .setTitle("Tùy chỉnh Pomodoro")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val w = workInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 240) ?: return@setPositiveButton
                val b = breakInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 60) ?: return@setPositiveButton
                AppConfig.setPomo(this, true, w, b)
                refreshPomoChips()
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun darkDialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun sectionLabel(label: String) = text(label, 11f, TXT_MUTED, mediumFont).apply {
        letterSpacing = 0.08f
        setPadding(0, dp(8), 0, dp(6))
    }

    private fun pillButton(label: String, fg: Int, bg: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12f
        typeface = mediumFont
        setTextColor(fg)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(bg)
        }
        setOnClickListener { onClick() }
    }

    private fun stepBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 15f
        typeface = mediumFont
        gravity = Gravity.CENTER
        setTextColor(TXT_PRIMARY)
        setPadding(dp(10), dp(2), dp(10), dp(2))
        background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(BG_SURFACE)
        }
        setOnClickListener { onClick() }
    }

    private fun text(value: String, sizeSp: Float, color: Int, font: Typeface = regularFont) = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        typeface = font
    }

    private fun hairline() = View(this).apply {
        setBackgroundColor(DIVIDER)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    private fun sampleLuma(bmp: Bitmap): Int {
        var sum = 0L
        var count = 0
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                sum += ((p shr 16 and 0xFF) * 299 + (p shr 8 and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count == 0) 0 else (sum / count).toInt()
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix = maxOf(0f, minOf(a.right, b.right) - maxOf(a.left, b.left))
        val iy = maxOf(0f, minOf(a.bottom, b.bottom) - maxOf(a.top, b.top))
        val inter = ix * iy
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    private companion object {
        const val TAG = "Settings"
        const val BG_BLACK = 0xFF000000.toInt()
        const val BG_SURFACE = 0xFF14181F.toInt()
        const val DIVIDER = 0xFF1F242D.toInt()
        const val TXT_PRIMARY = 0xFFF3F6FA.toInt()
        const val TXT_SECONDARY = 0xFF9AA4B2.toInt()
        const val TXT_MUTED = 0xFF646D7A.toInt()
        const val ACCENT_SKY = 0xFF38BDF8.toInt()
        const val ACCENT_GREEN = 0xFF4ADE80.toInt()
        const val ACCENT_RED = 0xFFF87171.toInt()
    }
}
