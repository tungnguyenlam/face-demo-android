package vn.tung.facedemo

import android.content.Context

/** Shared settings & last-scan telemetry persisted in "dashboard" SharedPreferences. */
object AppConfig {
    const val PREFS_NAME = "dashboard"

    const val KEY_CHECK_INTERVAL_MS = "check_interval_ms"
    const val KEY_CHECK_WINDOW_MS = "check_window_ms"
    const val KEY_FACE_THRESHOLD = "face_threshold"
    const val KEY_DETECT_CONFIDENCE = "detect_confidence"
    const val KEY_DIM_BRIGHTNESS = "dim_brightness"

    const val KEY_POMO_ENABLED = "pomo_enabled"
    const val KEY_POMO_WORK_MIN = "pomo_work_min"
    const val KEY_POMO_BREAK_MIN = "pomo_break_min"

    const val KEY_LAST_SCAN_SCORE = "last_scan_score"
    const val KEY_LAST_SCAN_NAME = "last_scan_name"
    const val KEY_LAST_SCAN_LUMA = "last_scan_luma"
    const val KEY_LAST_SCAN_BOXES = "last_scan_boxes"
    const val KEY_LAST_SCAN_AT = "last_scan_at"

    const val DEFAULT_CHECK_INTERVAL_MS = 10 * 60_000L
    const val DEFAULT_CHECK_WINDOW_MS = 6_000L
    const val DEFAULT_FACE_THRESHOLD = 0.65f
    const val DEFAULT_DETECT_CONFIDENCE = 0.50f
    const val DEFAULT_DIM_BRIGHTNESS = 0.01f
    const val DEFAULT_POMO_WORK_MIN = 60
    const val DEFAULT_POMO_BREAK_MIN = 10

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun checkIntervalMs(ctx: Context): Long = prefs(ctx).getLong(KEY_CHECK_INTERVAL_MS, DEFAULT_CHECK_INTERVAL_MS)
    fun setCheckIntervalMs(ctx: Context, ms: Long) = prefs(ctx).edit().putLong(KEY_CHECK_INTERVAL_MS, ms).apply()

    fun checkWindowMs(ctx: Context): Long = prefs(ctx).getLong(KEY_CHECK_WINDOW_MS, DEFAULT_CHECK_WINDOW_MS)
    fun setCheckWindowMs(ctx: Context, ms: Long) = prefs(ctx).edit().putLong(KEY_CHECK_WINDOW_MS, ms).apply()

    fun faceThreshold(ctx: Context): Float = prefs(ctx).getFloat(KEY_FACE_THRESHOLD, DEFAULT_FACE_THRESHOLD)
    fun setFaceThreshold(ctx: Context, v: Float) = prefs(ctx).edit().putFloat(KEY_FACE_THRESHOLD, v.coerceIn(0.35f, 0.90f)).apply()

    fun detectConfidence(ctx: Context): Float = prefs(ctx).getFloat(KEY_DETECT_CONFIDENCE, DEFAULT_DETECT_CONFIDENCE)
    fun setDetectConfidence(ctx: Context, v: Float) = prefs(ctx).edit().putFloat(KEY_DETECT_CONFIDENCE, v.coerceIn(0.25f, 0.85f)).apply()

    fun dimBrightness(ctx: Context): Float = prefs(ctx).getFloat(KEY_DIM_BRIGHTNESS, DEFAULT_DIM_BRIGHTNESS)
    fun setDimBrightness(ctx: Context, v: Float) = prefs(ctx).edit().putFloat(KEY_DIM_BRIGHTNESS, v).apply()

    fun pomoEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_POMO_ENABLED, true)
    fun pomoWorkMin(ctx: Context): Int = prefs(ctx).getInt(KEY_POMO_WORK_MIN, DEFAULT_POMO_WORK_MIN)
    fun pomoBreakMin(ctx: Context): Int = prefs(ctx).getInt(KEY_POMO_BREAK_MIN, DEFAULT_POMO_BREAK_MIN)
    fun setPomo(ctx: Context, enabled: Boolean, workMin: Int, breakMin: Int) {
        prefs(ctx).edit()
            .putBoolean(KEY_POMO_ENABLED, enabled)
            .putInt(KEY_POMO_WORK_MIN, workMin)
            .putInt(KEY_POMO_BREAK_MIN, breakMin)
            .apply()
    }

    fun recordScan(ctx: Context, boxes: Int, luma: Int, name: String?, score: Float) {
        prefs(ctx).edit()
            .putInt(KEY_LAST_SCAN_BOXES, boxes)
            .putInt(KEY_LAST_SCAN_LUMA, luma)
            .putString(KEY_LAST_SCAN_NAME, name ?: "")
            .putFloat(KEY_LAST_SCAN_SCORE, score)
            .putLong(KEY_LAST_SCAN_AT, System.currentTimeMillis())
            .apply()
    }

    data class LastScan(val boxes: Int, val luma: Int, val name: String, val score: Float, val atMs: Long)

    fun lastScan(ctx: Context): LastScan? {
        val p = prefs(ctx)
        val at = p.getLong(KEY_LAST_SCAN_AT, 0L)
        if (at <= 0L) return null
        return LastScan(
            boxes = p.getInt(KEY_LAST_SCAN_BOXES, 0),
            luma = p.getInt(KEY_LAST_SCAN_LUMA, 0),
            name = p.getString(KEY_LAST_SCAN_NAME, "") ?: "",
            score = p.getFloat(KEY_LAST_SCAN_SCORE, 0f),
            atMs = at,
        )
    }
}
