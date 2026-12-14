package vn.tung.facedemo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.sqrt

/**
 * On-device face pipeline: MediaPipe BlazeFace finds faces, MobileFaceNet turns each
 * face crop into an L2-normalised 192-d embedding. Not thread-safe: call [detect] from one
 * thread and [embed] from one (possibly different) thread.
 */
class FaceEngine(ctx: Context, minDetectionConfidence: Float = 0.5f) : Closeable {
    private val detector = FaceDetector.createFromOptions(
        ctx,
        FaceDetector.FaceDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(DETECTOR).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMinDetectionConfidence(minDetectionConfidence)
            .build()
    )

    private val embedder = Interpreter(mapAsset(ctx, EMBEDDER), Interpreter.Options().setNumThreads(4))

    // This MobileFaceNet export has a fixed batch of 2; the second slot repeats the first.
    private val input = ByteBuffer.allocateDirect(BATCH * SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val output = Array(BATCH) { FloatArray(DIM) }
    private val pixels = IntArray(SIZE * SIZE)

    /** Fast step (~30–40 ms on Helio G35): boxes of the largest faces. */
    fun detect(bmp: Bitmap): List<RectF> =
        detector.detect(BitmapImageBuilder(bmp).build()).detections()
            .map { RectF(it.boundingBox()) }
            .sortedByDescending { it.width() }
            .take(MAX_FACES)

    /** Slow step (~300 ms per call): embeddings for up to [BATCH] faces in one model run. */
    fun embed(bmp: Bitmap, boxes: List<RectF>): List<FloatArray> {
        val faces = boxes.take(BATCH)
        if (faces.isEmpty()) return emptyList()
        input.rewind()
        // The model's batch is fixed at 2: fill both slots, repeating the last face if needed.
        repeat(BATCH) { slot -> putFace(bmp, faces[minOf(slot, faces.lastIndex)]) }
        input.rewind()
        embedder.run(input, output)
        return faces.indices.map { normalize(output[it].copyOf()) }
    }

    private fun putFace(bmp: Bitmap, box: RectF) {
        val side = max(box.width(), box.height()) * CROP_MARGIN
        val l = (box.centerX() - side / 2).toInt().coerceIn(0, bmp.width - 1)
        val t = (box.centerY() - side / 2).toInt().coerceIn(0, bmp.height - 1)
        val r = (box.centerX() + side / 2).toInt().coerceIn(l + 1, bmp.width)
        val b = (box.centerY() + side / 2).toInt().coerceIn(t + 1, bmp.height)
        val crop = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, l, t, r - l, b - t), SIZE, SIZE, true)
        crop.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        for (p in pixels) {
            input.putFloat(((p shr 16 and 0xFF) - 127.5f) / 128f)
            input.putFloat(((p shr 8 and 0xFF) - 127.5f) / 128f)
            input.putFloat(((p and 0xFF) - 127.5f) / 128f)
        }
    }

    override fun close() {
        detector.close()
        embedder.close()
    }

    companion object {
        const val DIM = 192
        private const val DETECTOR = "blaze_face_short_range.tflite"
        private const val EMBEDDER = "MobileFaceNet.tflite"
        private const val SIZE = 112
        private const val BATCH = 2
        private const val MAX_FACES = 3
        private const val CROP_MARGIN = 1.1f

        private fun mapAsset(ctx: Context, name: String): ByteBuffer =
            ctx.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).channel
                    .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }

        fun normalize(v: FloatArray): FloatArray {
            val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
            for (i in v.indices) v[i] /= n
            return v
        }
    }
}
