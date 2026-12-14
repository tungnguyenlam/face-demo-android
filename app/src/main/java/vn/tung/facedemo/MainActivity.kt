package vn.tung.facedemo

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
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

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var faceOverlay: OverlayView
    private lateinit var status: TextView
    private lateinit var store: FaceStore
    private val worker = Executors.newSingleThreadExecutor()   // camera frames + detection
    private val recognizer = Executors.newSingleThreadExecutor() // slow embedding model
    private val recognizing = AtomicBoolean(false)
    @Volatile private var engine: FaceEngine? = null
    private var frontCamera = true

    /** A face the recognizer has identified; detection frames inherit its label by box overlap. */
    private class Known(val box: RectF, val embedding: FloatArray, val match: FaceStore.Match)
    @Volatile private var known: List<Known> = emptyList()
    @Volatile private var recogMs = 0L

    private val askCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera() else status.text = "Cần quyền camera"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = FaceStore(this)
        setContentView(buildLayout())
        worker.execute { engine = FaceEngine(this, AppConfig.detectConfidence(this)) }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        recognizer.execute { engine?.close(); engine = null }
        recognizer.shutdown()
    }

    private fun buildLayout() = FrameLayout(this).apply {
        setBackgroundColor(Color.BLACK)
        preview = PreviewView(context).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        faceOverlay = OverlayView(context)
        addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(faceOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val bar = LinearLayout(context).apply {
            setBackgroundColor(0xAA000000.toInt())
            setPadding(24, 8, 24, 8)
            gravity = Gravity.CENTER_VERTICAL
        }
        status = TextView(context).apply { setTextColor(Color.WHITE); textSize = 15f; text = "Đang tải model…" }
        bar.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(Button(context).apply { text = "Lưu mặt"; setOnClickListener { saveFace() } })
        bar.addView(Button(context).apply { text = "Xoá hết"; setOnClickListener { clearFaces() } })
        addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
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
                .build().also { it.setAnalyzer(worker, ::analyze) }

            frontCamera = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
            val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, previewUse, analysis)
        }, mainExecutor)
    }

    private fun analyze(image: ImageProxy) {
        val rotation = image.imageInfo.rotationDegrees
        val raw = image.use { it.toBitmap() }
        val eng = engine ?: return
        val bmp = if (rotation == 0) raw else
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)

        val t0 = SystemClock.elapsedRealtime()
        val boxes = try { eng.detect(bmp) } catch (e: Exception) {
            Log.e(TAG, "detection failed", e); return
        }
        val detectMs = SystemClock.elapsedRealtime() - t0
        if (boxes.isNotEmpty() && recognizing.compareAndSet(false, true)) recognize(eng, bmp, boxes)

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
            status.text = "${boxes.size} mặt · tìm mặt ${detectMs} ms · nhận diện ${recogMs} ms · đã lưu ${store.size}"
        }
    }

    private fun recognize(eng: FaceEngine, bmp: Bitmap, boxes: List<RectF>) = recognizer.execute {
        try {
            val t0 = SystemClock.elapsedRealtime()
            val embeddings = eng.embed(bmp, boxes)
            recogMs = SystemClock.elapsedRealtime() - t0
            known = boxes.zip(embeddings) { box, e -> Known(box, e, store.match(e)) }
        } catch (e: Exception) {
            Log.e(TAG, "recognition failed", e)
        } finally {
            recognizing.set(false)
        }
    }

    private fun iou(a: RectF, b: RectF): Float {
        val i = RectF()
        if (!i.setIntersect(a, b)) return 0f
        val inter = i.width() * i.height()
        return inter / (a.width() * a.height() + b.width() * b.height() - inter)
    }

    private fun saveFace() {
        val face = known.firstOrNull() ?: run {
            Toast.makeText(this, "Không thấy khuôn mặt nào", Toast.LENGTH_SHORT).show(); return
        }
        val input = EditText(this).apply { hint = "Tên" }
        AlertDialog.Builder(this)
            .setTitle("Lưu khuôn mặt lớn nhất")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) store.add(name, face.embedding)
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun clearFaces() {
        AlertDialog.Builder(this)
            .setTitle("Xoá tất cả khuôn mặt đã lưu?")
            .setPositiveButton("Xoá") { _, _ -> store.clear() }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    companion object {
        private const val TAG = "FaceDemo"
        /** Cosine similarity needed to call a face "known"; tune on the device. */
        const val THRESHOLD = 0.65f
    }
}
