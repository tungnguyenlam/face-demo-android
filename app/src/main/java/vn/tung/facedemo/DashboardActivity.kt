package vn.tung.facedemo

import android.Manifest
import android.app.AlertDialog
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Always-on desk display: minimal typographic clock + Cron-style agenda + face-aware brightness
 * + Pomodoro stand-up reminder. Every [checkIntervalMs] it briefly checks the front camera;
 * if the owner is absent, the screen dims and active Pomodoro focus pauses until they return.
 */
class DashboardActivity : ComponentActivity() {
    private enum class PomoPhase { OFF, WORK, BREAK }

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private lateinit var store: FaceStore
    @Volatile private var engine: FaceEngine? = null
    private var camera: ProcessCameraProvider? = null
    private var scanUse: ImageAnalysis? = null
    private var checkDeadline = 0L
    @Volatile private var framesSeen = 0
    @Volatile private var framesProcessed = 0
    private var scanSeq = 0
    @Volatile private var pendingScan: AppConfig.LastScan? = null
    @Volatile private var found = false
    private var lastPresenceFound = true
    private var lastLoadedDetectConf = AppConfig.DEFAULT_DETECT_CONFIDENCE
    private var lastClockMinute = -1L
    private var showPastToday = false
    private var cachedTodayEvents: List<Event> = emptyList()

    private var pomoPhase = PomoPhase.WORK
    private var pomoRemainingMs = DEFAULT_POMO_WORK_MIN * 60_000L
    private var pausedManually = false
    private var pausedByAbsence = false
    private var awaySinceMs = 0L
    private var lastPomoTickMs = 0L
    private var lastTouchCheckMs = 0L

    private lateinit var presenceDot: View
    private lateinit var presence: TextView
    private lateinit var settingsBtn: TextView
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var nextHint: TextView

    private lateinit var pomoBlock: LinearLayout
    private lateinit var pomoBreakBar: View
    private lateinit var pomoTitle: TextView
    private lateinit var pomoStatus: TextView
    private lateinit var pomoTimerRow: LinearLayout
    private lateinit var pomoTimer: TextView
    private lateinit var pomoToggleBtn: TextView
    private lateinit var pomoResetBtn: TextView
    private lateinit var pomoProgressTrack: FrameLayout
    private lateinit var pomoProgressFill: View
    private lateinit var events: LinearLayout

    private val vi = Locale("vi", "VN")
    private val lightFont by lazy { Typeface.create("sans-serif-light", Typeface.NORMAL) }
    private val mediumFont by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val regularFont by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshEvents()
        if (checkIntervalMs() > 0L) scheduleCheck(0L) else showDisabledState()
    }

    private val calendarObserver = object : ContentObserver(ui) {
        override fun onChange(selfChange: Boolean) {
            // A calendar sync fires many change events in a burst; coalesce them.
            ui.removeCallbacks(refreshEventsRunnable)
            ui.postDelayed(refreshEventsRunnable, 1_000L)
        }
    }

    private val refreshEventsRunnable = Runnable { refreshEvents() }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val minute = now / 60_000L
            if (minute != lastClockMinute) {
                lastClockMinute = minute
                refreshClock(now)
                updateNextHint(now)
                if (minute % 5L == 0L) refreshEvents()
            }
            stepPomodoro(now)
            scheduleNextTick(now)
        }
    }

    private val check = Runnable { startPresenceCheck() }

    /** Safety net: a scan must never stay on "Đang quét…" if CameraX stops delivering frames. */
    private val scanWatchdog = Runnable {
        if (camera == null) return@Runnable
        if (framesSeen == 0) {
            Log.w(TAG, "scan watchdog: no camera frames, aborting scan")
            stopCamera()
            setPresenceIndicator(ACCENT_WARN, "Camera không phản hồi", ACCENT_WARN)
            val intervalMs = checkIntervalMs()
            if (intervalMs > 0L) scheduleCheck(minOf(intervalMs, RETRY_AFTER_CAMERA_FAIL_MS))
        } else {
            Log.w(TAG, "scan watchdog: scan did not finish in time, forcing finish")
            finishCheck()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = FaceStore(this)
        initPomoState()
        setContentView(buildLayout())
        val now = System.currentTimeMillis()
        refreshClock(now)
        refreshSettingsLabel()
        refreshPomoUi()
        lastLoadedDetectConf = AppConfig.detectConfidence(this)
        worker.execute { engine = FaceEngine(this, lastLoadedDetectConf) }
        perms.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.READ_CALENDAR))
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        store.reload()
        val conf = AppConfig.detectConfidence(this)
        if (kotlin.math.abs(conf - lastLoadedDetectConf) > 0.005f) {
            lastLoadedDetectConf = conf
            worker.execute {
                engine?.close()
                engine = FaceEngine(this, conf)
            }
        }
        refreshSettingsLabel()
        refreshPomoUi()
        if (checkIntervalMs() > 0L) scheduleCheck(300L) else showDisabledState()
        lastPomoTickMs = System.currentTimeMillis()
        lastClockMinute = -1L
        ui.removeCallbacks(tick)
        ui.post(tick)
        if (hasPerm(Manifest.permission.READ_CALENDAR)) {
            contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, calendarObserver)
            refreshEvents()
        }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        ui.removeCallbacks(check)
        ui.removeCallbacks(refreshEventsRunnable)
        stopCamera()
        contentResolver.unregisterContentObserver(calendarObserver)
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        stopCamera()
        worker.execute { engine?.close(); engine = null }
        worker.shutdown()
    }

    /** Any touch wakes brightness; if paused by absence, trigger a quick camera re-check instead of blindly resuming. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        setDimmed(false)
        val now = System.currentTimeMillis()
        if (pomoPhase == PomoPhase.WORK && pausedByAbsence && !pausedManually &&
            checkIntervalMs() > 0L && camera == null && now - lastTouchCheckMs >= 3_000L
        ) {
            lastTouchCheckMs = now
            scheduleCheck(0L)
        }
    }

    // ---------------------------------------------------------------- tick & pomodoro

    private fun initPomoState() {
        val now = System.currentTimeMillis()
        if (!pomoEnabled()) {
            pomoPhase = PomoPhase.OFF
            pomoRemainingMs = 0L
            pausedByAbsence = false
            awaySinceMs = 0L
        } else {
            pomoPhase = PomoPhase.WORK
            pomoRemainingMs = pomoWorkMin() * 60_000L
            val waitFace = checkIntervalMs() > 0L
            lastPresenceFound = !waitFace
            pausedByAbsence = waitFace
            awaySinceMs = if (waitFace) now else 0L
        }
        pausedManually = false
        lastPomoTickMs = now
    }

    private fun isPomoCounting(): Boolean =
        pomoPhase != PomoPhase.OFF && !pausedManually && !pausedByAbsence

    private fun scheduleNextTick(now: Long) {
        val delay = if (isPomoCounting()) 1_000L - now % 1_000L else 60_000L - now % 60_000L
        ui.postDelayed(tick, delay.coerceAtLeast(100L))
    }

    private fun rescheduleTickNow() {
        lastPomoTickMs = System.currentTimeMillis()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    private fun stepPomodoro(now: Long) {
        if (!isPomoCounting()) {
            lastPomoTickMs = now
            return
        }
        val dt = (now - lastPomoTickMs).coerceIn(0L, 5_000L)
        lastPomoTickMs = now
        pomoRemainingMs -= dt
        if (pomoRemainingMs <= 0L) {
            if (pomoPhase == PomoPhase.WORK) enterBreakPhase(now) else finishBreakToWork(now)
        }
        refreshPomoUi()
    }

    private fun enterBreakPhase(now: Long) {
        pomoPhase = PomoPhase.BREAK
        pomoRemainingMs = pomoBreakMin() * 60_000L
        pausedManually = false
        pausedByAbsence = false
        awaySinceMs = 0L
        lastPomoTickMs = now
        setDimmed(false)
        playGentleChime()
    }

    private fun finishBreakToWork(now: Long) {
        pomoPhase = PomoPhase.WORK
        pomoRemainingMs = pomoWorkMin() * 60_000L
        pausedManually = false
        // If face check reports the user is still away after the break, wait until they return.
        if (checkIntervalMs() > 0L && !lastPresenceFound) {
            pausedByAbsence = true
            awaySinceMs = now
        } else {
            pausedByAbsence = false
            awaySinceMs = 0L
        }
        lastPomoTickMs = now
        playGentleChime()
    }

    private fun playGentleChime() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) ?: return
            RingtoneManager.getRingtone(this, uri)?.play()
        } catch (e: Exception) {
            Log.w(TAG, "chime failed", e)
        }
    }

    private fun togglePomoAction() {
        val now = System.currentTimeMillis()
        when (pomoPhase) {
            PomoPhase.OFF -> {
                prefs.edit().putBoolean(KEY_POMO_ENABLED, true).apply()
                initPomoState()
                rescheduleTickNow()
            }
            PomoPhase.BREAK -> {
                lastPresenceFound = true
                finishBreakToWork(now)
                refreshPomoUi()
                rescheduleTickNow()
            }
            PomoPhase.WORK -> {
                if (pausedByAbsence) {
                    pausedByAbsence = false
                    pausedManually = false
                    awaySinceMs = 0L
                } else {
                    pausedManually = !pausedManually
                }
                lastPomoTickMs = now
                refreshPomoUi()
                rescheduleTickNow()
            }
        }
    }

    private fun resetPomoAction() {
        val now = System.currentTimeMillis()
        if (pomoPhase != PomoPhase.WORK) return
        pomoRemainingMs = pomoWorkMin() * 60_000L
        pausedManually = false
        pausedByAbsence = false
        awaySinceMs = 0L
        lastPomoTickMs = now
        refreshPomoUi()
        rescheduleTickNow()
    }

    private fun refreshPomoUi() {
        val workMin = pomoWorkMin()
        val breakMin = pomoBreakMin()
        when (pomoPhase) {
            PomoPhase.OFF -> {
                pomoBlock.background = null
                pomoBlock.setPadding(0, dp(12), 0, 0)
                pomoBreakBar.visibility = View.GONE
                pomoTitle.text = "POMODORO · TẮT"
                pomoTitle.setTextColor(TXT_SECONDARY)
                pomoStatus.visibility = View.GONE
                pomoTimer.visibility = View.GONE
                pomoResetBtn.visibility = View.GONE
                pomoProgressTrack.visibility = View.GONE
                styleFlatTextButton(pomoToggleBtn, "Bật", ACCENT_WORK)
                pomoTimerRow.setPadding(0, dp(2), 0, 0)
            }
            PomoPhase.WORK -> {
                val paused = pausedManually || pausedByAbsence
                pomoBlock.background = null
                pomoBlock.setPadding(0, dp(14), 0, 0)
                pomoBreakBar.visibility = View.GONE
                pomoTitle.text = "TẬP TRUNG · $workMin/$breakMin"
                pomoTitle.setTextColor(if (paused) ACCENT_WARN else ACCENT_WORK)

                if (paused) {
                    pomoStatus.visibility = View.VISIBLE
                    pomoStatus.text = if (pausedByAbsence) "VẮNG MẶT" else "TẠM DỪNG"
                    pomoStatus.setTextColor(ACCENT_WARN)
                } else {
                    pomoStatus.visibility = View.GONE
                }

                pomoTimer.visibility = View.VISIBLE
                pomoTimer.text = formatCountdown(pomoRemainingMs)
                pomoTimer.textSize = 38f
                pomoTimer.typeface = regularFont
                pomoTimer.setTextColor(if (paused) ACCENT_WARN_SOFT else Color.WHITE)

                styleFlatTextButton(pomoToggleBtn, if (paused) "Tiếp" else "Tạm dừng", TXT_PRIMARY)
                pomoResetBtn.visibility = View.VISIBLE
                styleFlatTextButton(pomoResetBtn, "Đặt lại", TXT_SECONDARY)

                pomoTimerRow.setPadding(0, dp(4), 0, dp(10))
                pomoProgressTrack.visibility = View.VISIBLE
                pomoProgressTrack.layoutParams = pomoProgressTrack.layoutParams.apply { height = dp(4) }
                val total = (workMin * 60_000L).coerceAtLeast(1L)
                val frac = 1f - (pomoRemainingMs.toFloat() / total).coerceIn(0f, 1f)
                updateProgressBar(frac, if (paused) ACCENT_WARN else ACCENT_WORK)
            }
            PomoPhase.BREAK -> {
                pomoBlock.background = roundedFill(SURFACE_BRK, 10)
                pomoBlock.setPadding(dp(14), dp(12), dp(14), dp(12))
                pomoBreakBar.visibility = View.VISIBLE
                pomoTitle.text = "ĐỨNG DẬY NGHỈ · ${breakMin}P"
                pomoTitle.setTextColor(ACCENT_BREAK)
                pomoStatus.visibility = View.GONE

                pomoTimer.visibility = View.VISIBLE
                pomoTimer.text = formatCountdown(pomoRemainingMs)
                pomoTimer.textSize = 38f
                pomoTimer.typeface = mediumFont
                pomoTimer.setTextColor(ACCENT_BREAK)

                pomoToggleBtn.text = "Xong"
                pomoToggleBtn.setTextColor(Color.BLACK)
                pomoToggleBtn.typeface = mediumFont
                pomoToggleBtn.background = roundedFill(ACCENT_BREAK, 8)
                pomoToggleBtn.setPadding(dp(16), dp(7), dp(16), dp(7))

                pomoResetBtn.visibility = View.GONE
                pomoTimerRow.setPadding(0, dp(4), 0, dp(10))
                pomoProgressTrack.visibility = View.VISIBLE
                pomoProgressTrack.layoutParams = pomoProgressTrack.layoutParams.apply { height = dp(4) }
                val total = (breakMin * 60_000L).coerceAtLeast(1L)
                val frac = (pomoRemainingMs.toFloat() / total).coerceIn(0f, 1f)
                updateProgressBar(frac, ACCENT_BREAK)
            }
        }
    }

    private fun styleFlatTextButton(btn: TextView, label: String, color: Int) {
        btn.text = label
        btn.setTextColor(color)
        btn.typeface = mediumFont
        btn.setBackgroundResource(rippleRes(borderless = true))
        btn.setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    private fun updateProgressBar(fraction: Float, fillColor: Int) {
        pomoProgressFill.background = roundedFill(fillColor, 1)
        pomoProgressTrack.post {
            val w = pomoProgressTrack.width
            if (w > 0) {
                pomoProgressFill.layoutParams = pomoProgressFill.layoutParams.apply {
                    width = (w * fraction.coerceIn(0f, 1f)).toInt()
                }
                pomoProgressFill.requestLayout()
            }
        }
    }

    private fun formatCountdown(ms: Long): String {
        val totalSec = ((ms + 999L) / 1_000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L)
    }

    // ---------------------------------------------------------------- presence

    private fun scheduleCheck(delayMs: Long) {
        ui.removeCallbacks(check)
        ui.postDelayed(check, delayMs)
    }

    private fun setPresenceIndicator(dotColor: Int, label: String, textColor: Int = TXT_SECONDARY) {
        presenceDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        presence.text = label
        presence.setTextColor(textColor)
    }

    private fun startPresenceCheck() {
        val intervalMs = checkIntervalMs()
        if (intervalMs <= 0L) return showDisabledState()
        if (!hasPerm(Manifest.permission.CAMERA)) {
            setPresenceIndicator(TXT_MUTED, "Chưa có quyền camera")
            return scheduleCheck(intervalMs)
        }
        setPresenceIndicator(ACCENT_WARN, "Đang quét…", ACCENT_WARN)
        found = false
        val windowMs = AppConfig.checkWindowMs(this)
        checkDeadline = System.currentTimeMillis() + windowMs
        framesSeen = 0
        framesProcessed = 0
        pendingScan = null
        val myScan = ++scanSeq
        stopCamera()
        ui.removeCallbacks(scanWatchdog)
        ui.postDelayed(scanWatchdog, windowMs + WATCHDOG_GRACE_MS)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                ui.removeCallbacks(scanWatchdog)
                return@addListener
            }
            val provider = try { future.get() } catch (e: Exception) {
                Log.e(TAG, "camera provider failed", e)
                return@addListener
            }
            camera = provider
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(worker) { image ->
                framesSeen++
                try {
                    val rotation = image.imageInfo.rotationDegrees
                    val raw = image.use { it.toBitmap() }
                    if (found || System.currentTimeMillis() > checkDeadline) {
                        ui.post { if (scanSeq == myScan) finishCheck() }
                        return@setAnalyzer
                    }
                    val eng = engine ?: return@setAnalyzer
                    val bmp = if (rotation == 0) raw else Bitmap.createBitmap(
                        raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true
                    )
                    val owner = isOwner(eng, bmp, rotation)
                    framesProcessed++
                    if (owner) { found = true; ui.post { if (scanSeq == myScan) finishCheck() } }
                } catch (e: Exception) {
                    Log.e(TAG, "presence check failed", e)
                }
            }
            scanUse = analysis
            try {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "camera bind failed", e)
                finishCheck()
            }
        }, mainExecutor)
    }

    /** With no saved faces, any face counts; otherwise it must match a saved face. */
    private fun isOwner(eng: FaceEngine, bmp: Bitmap, rotation: Int): Boolean {
        val boxes = eng.detect(bmp)
        val luma = sampleLuma(bmp)
        if (boxes.isEmpty()) {
            Log.i(TAG, "check frame: rot=$rotation ${bmp.width}x${bmp.height} luma=$luma boxes=0")
            pendingScan = AppConfig.LastScan(0, luma, "", 0f, System.currentTimeMillis())
            return false
        }
        if (store.size == 0) {
            Log.i(TAG, "check frame: rot=$rotation ${bmp.width}x${bmp.height} boxes=${boxes.size} store=0 -> match")
            pendingScan = AppConfig.LastScan(boxes.size, luma, "Bất kỳ", 1f, System.currentTimeMillis())
            return true
        }
        val thr = AppConfig.faceThreshold(this)
        val matches = eng.embed(bmp, boxes).map { store.match(it) }
        val best = matches.maxByOrNull { it.score }
        Log.i(TAG, "check frame: rot=$rotation ${bmp.width}x${bmp.height} luma=$luma boxes=${boxes.size} best=${best?.name}:${"%.3f".format(best?.score ?: 0f)} (thr=$thr)")
        pendingScan = AppConfig.LastScan(boxes.size, luma, best?.name ?: "", best?.score ?: 0f, System.currentTimeMillis())
        return matches.any { it.score >= thr }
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

    private fun finishCheck() {
        if (camera == null) return
        stopCamera()
        pendingScan?.let { AppConfig.recordScan(this, it.boxes, it.luma, it.name, it.score) }
        if (framesProcessed == 0) {
            // No frame was actually analysed (engine not loaded yet / analyzer errors): inconclusive,
            // so don't treat it as "absent" (that would dim the screen and pause Pomodoro wrongly).
            Log.w(TAG, "scan inconclusive: framesSeen=$framesSeen framesProcessed=0")
            setPresenceIndicator(ACCENT_WARN, "Chưa quét được", ACCENT_WARN)
            val retry = checkIntervalMs()
            if (retry > 0L) scheduleCheck(minOf(retry, RETRY_AFTER_CAMERA_FAIL_MS))
            return
        }
        val now = System.currentTimeMillis()
        lastPresenceFound = found
        val time = DateFormat.format("HH:mm", now)
        setPresenceIndicator(
            dotColor = if (found) ACCENT_OK else TXT_SECONDARY,
            label = if (found) "Thấy bạn · $time" else "Vắng mặt · $time",
            textColor = if (found) ACCENT_OK else TXT_PRIMARY,
        )
        setDimmed(!found && pomoPhase != PomoPhase.BREAK)

        if (pomoPhase == PomoPhase.WORK) {
            if (found) {
                if (pausedByAbsence) {
                    val breakMs = pomoBreakMin() * 60_000L
                    if (awaySinceMs > 0L && now - awaySinceMs >= breakMs) {
                        pomoRemainingMs = pomoWorkMin() * 60_000L
                    }
                    pausedByAbsence = false
                    awaySinceMs = 0L
                    rescheduleTickNow()
                }
            } else if (!pausedByAbsence) {
                pausedByAbsence = true
                awaySinceMs = now
                rescheduleTickNow()
            }
            refreshPomoUi()
        }

        val intervalMs = checkIntervalMs()
        if (intervalMs > 0L) scheduleCheck(intervalMs)
    }

    /** Unbind only our own use case: the CameraX provider is process-wide (Settings uses it too). */
    private fun stopCamera() {
        ui.removeCallbacks(scanWatchdog)
        try {
            scanUse?.let { camera?.unbind(it) }
        } catch (e: Exception) {
            Log.w(TAG, "camera unbind failed", e)
        }
        scanUse = null
        camera = null
    }

    private fun setDimmed(dim: Boolean) {
        val target = AppConfig.dimBrightness(this)
        window.attributes = window.attributes.apply {
            screenBrightness = if (dim && target >= 0f) target else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    // ---------------------------------------------------------------- calendar

    private class Event(val title: String, val begin: Long, val end: Long, val allDay: Boolean, val location: String, val color: Int)

    private fun midnight(offsetDays: Int = 0) = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, offsetDays)
    }

    /** Event instances overlapping local days [fromDay, toDay) counted from today. */
    private fun load(fromDay: Int, toDay: Int): List<Event> {
        val start = midnight(fromDay).timeInMillis
        val end = midnight(toDay).timeInMillis
        fun utcMidnight(c: Calendar) = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val utcStart = utcMidnight(midnight(fromDay))
        val utcEnd = utcMidnight(midnight(toDay))
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, start - DAY_MS)
            android.content.ContentUris.appendId(it, end + DAY_MS)
        }.build()
        val cols = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DISPLAY_COLOR,
        )
        val out = mutableListOf<Event>()
        contentResolver.query(uri, cols, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) {
                val e = Event(
                    c.getString(0) ?: "(không tên)", c.getLong(1), c.getLong(2), c.getInt(3) == 1,
                    c.getString(4) ?: "", c.getInt(5),
                )
                val inRange = if (e.allDay) e.begin < utcEnd && e.end > utcStart
                              else e.begin < end && e.end > start
                if (inRange) out += e
            }
        }
        return out.sortedWith(compareBy({ it.begin }, { !it.allDay }))
    }

    private fun refreshEvents() {
        if (!hasPerm(Manifest.permission.READ_CALENDAR)) return
        val (today, upcoming) = try { load(0, 1) to load(1, 1 + UPCOMING_DAYS) } catch (e: Exception) {
            Log.e(TAG, "calendar", e); emptyList<Event>() to emptyList()
        }
        cachedTodayEvents = today
        val now = System.currentTimeMillis()
        updateNextHint(now)

        events.removeAllViews()
        val activeAndNext = today.filter { it.allDay || it.end > now }
            .sortedWith(compareBy({ !it.allDay }, { it.begin }))
        val pastToday = today.filter { !it.allDay && it.end <= now }

        events.addView(sectionHeader("Hôm nay", topDp = 0, color = TXT_SECONDARY))
        if (activeAndNext.isEmpty() && pastToday.isEmpty()) {
            events.addView(text("Không có lịch hôm nay", 16f, TXT_SECONDARY).apply { setPadding(0, dp(8), 0, dp(14)) })
        } else {
            activeAndNext.forEachIndexed { idx, e ->
                val isLast = idx == activeAndNext.lastIndex && pastToday.isEmpty()
                events.addView(agendaRow(e, now, showDivider = !isLast && !(!e.allDay && e.begin <= now && now < e.end)))
            }
            if (pastToday.isNotEmpty()) {
                events.addView(pastToggleRow(pastToday.size))
                if (showPastToday) {
                    pastToday.forEach { events.addView(compactPastRow(it)) }
                }
            }
        }

        if (upcoming.isNotEmpty()) {
            events.addView(sectionHeader("Sắp tới · $UPCOMING_DAYS ngày", topDp = 16, color = ACCENT_WORK))
            val dayFmt = SimpleDateFormat("EEEE, d/M", vi)
            val grouped = upcoming.groupBy { e ->
                dayFmt.apply {
                    timeZone = if (e.allDay) TimeZone.getTimeZone("UTC") else TimeZone.getDefault()
                }.format(e.begin).uppercase(vi)
            }
            grouped.forEach { (dayLabel, dayEvents) ->
                events.addView(text(dayLabel, 12f, TXT_SECONDARY, font = mediumFont).apply {
                    letterSpacing = 0.08f
                    setPadding(0, dp(10), 0, dp(4))
                })
                dayEvents.forEachIndexed { idx, e ->
                    events.addView(agendaRow(e, now, showDivider = idx < dayEvents.lastIndex))
                }
            }
        }
    }

    /** Show a subtle countdown hint on the left only when no event is active and the next starts within 30m. */
    private fun updateNextHint(now: Long) {
        val current = cachedTodayEvents.firstOrNull { !it.allDay && it.begin <= now && now < it.end }
        val next = cachedTodayEvents.firstOrNull { !it.allDay && it.begin > now }
        val minsToNext = if (next != null) ((next.begin - now + 59_999L) / 60_000L) else Long.MAX_VALUE
        if (current == null && next != null && minsToNext in 1L..30L) {
            nextHint.visibility = View.VISIBLE
            nextHint.text = "Sau ${minsToNext}p · ${next.title}"
        } else {
            nextHint.visibility = View.GONE
        }
    }

    private fun sectionHeader(s: String, topDp: Int, color: Int) = text(s.uppercase(vi), 12f, color, font = mediumFont).apply {
        letterSpacing = 0.12f
        setPadding(0, dp(topDp), 0, dp(8))
    }

    private fun agendaRow(e: Event, now: Long, showDivider: Boolean): View {
        val current = !e.allDay && e.begin <= now && now < e.end
        val barColor = if (current) ACCENT_OK else (e.color or 0xFF000000.toInt())

        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            if (current) {
                background = roundedFill(SURFACE_LIVE, 10)
                setPadding(dp(12), dp(11), dp(12), dp(11))
            } else {
                setBackgroundResource(rippleRes(borderless = false))
                setPadding(dp(2), dp(10), dp(4), dp(10))
            }
            setOnClickListener { showEventDetail(e) }

            // Left time rail (58dp)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                if (e.allDay) {
                    addView(text("Cả ngày", 13f, ACCENT_WORK, font = mediumFont))
                } else {
                    addView(text(DateFormat.format("HH:mm", e.begin).toString(), 15f, if (current) ACCENT_OK else TXT_PRIMARY, font = mediumFont).apply {
                        fontFeatureSettings = "tnum"
                    })
                    if (e.end > e.begin) {
                        addView(text(DateFormat.format("HH:mm", e.end).toString(), 13f, TXT_SECONDARY).apply {
                            fontFeatureSettings = "tnum"
                            setPadding(0, dp(1), 0, 0)
                        })
                    }
                }
            }, LinearLayout.LayoutParams(dp(58), WRAP_CONTENT))

            // Vertical calendar color bar (3dp, or 4dp emerald when live)
            addView(View(context).apply {
                background = roundedFill(barColor, 2)
            }, LinearLayout.LayoutParams(dp(if (current) 4 else 3), MATCH_PARENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
                marginEnd = dp(12)
            })

            // Title + optional plain-text location
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                if (current) {
                    addView(text("ĐANG DIỄN RA", 11f, ACCENT_OK, font = mediumFont).apply {
                        letterSpacing = 0.08f
                        setPadding(0, 0, 0, dp(2))
                    })
                }
                addView(text(e.title, 18f, Color.WHITE, font = mediumFont).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (e.location.isNotBlank()) {
                    addView(text(e.location, 13f, TXT_SECONDARY).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    })
                }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        wrapper.addView(row)
        if (showDivider) {
            wrapper.addView(View(this).apply {
                setBackgroundColor(AGENDA_LINE)
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = if (current) dp(4) else 0 })
        }
        return wrapper
    }

    private fun pastToggleRow(count: Int) = text(
        "Đã qua · $count sự kiện ${if (showPastToday) "▴" else "▾"}",
        13f,
        TXT_SECONDARY,
        font = mediumFont,
    ).apply {
        setBackgroundResource(rippleRes(borderless = false))
        setPadding(dp(2), dp(10), dp(4), dp(8))
        setOnClickListener {
            showPastToday = !showPastToday
            refreshEvents()
        }
    }

    private fun compactPastRow(e: Event) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        alpha = 0.65f
        setBackgroundResource(rippleRes(borderless = false))
        setPadding(dp(2), dp(6), dp(4), dp(6))
        setOnClickListener { showEventDetail(e) }

        addView(text(DateFormat.format("HH:mm", e.begin).toString(), 13f, TXT_SECONDARY).apply {
            fontFeatureSettings = "tnum"
        }, LinearLayout.LayoutParams(dp(58), WRAP_CONTENT))
        addView(text(e.title, 15f, TXT_PRIMARY).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun showEventDetail(e: Event) {
        val time = if (e.allDay) {
            "Cả ngày"
        } else {
            val day = SimpleDateFormat("EEE d/M", vi).format(e.begin)
            "$day · ${DateFormat.format("HH:mm", e.begin)} – ${DateFormat.format("HH:mm", e.end)}"
        }
        val msg = buildString {
            append(time)
            if (e.location.isNotBlank()) append("\n\nĐịa điểm: ${e.location}")
        }
        darkDialog()
            .setTitle(e.title)
            .setMessage(msg)
            .setPositiveButton("Đóng", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    // ---------------------------------------------------------------- layout

    private fun refreshClock(now: Long) {
        clock.text = DateFormat.format("HH:mm", now)
        val d = SimpleDateFormat("EEEE, d MMMM", vi).format(now)
        date.text = d.replaceFirstChar { it.uppercase(vi) }
    }

    private fun buildLayout(): View = LinearLayout(this).apply {
        setBackgroundColor(BG)
        setPadding(dp(24), dp(18), dp(24), dp(18))

        // Left pane: crisp high-contrast instrument cluster
        val left = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL

            // Top borderless meta bar
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                presenceDot = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ACCENT_OK)
                    }
                }
                addView(presenceDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
                presence = text("Sẵn sàng", 13f, TXT_SECONDARY, font = mediumFont).apply { fontFeatureSettings = "tnum" }
                addView(presence)
                addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
                settingsBtn = text("", 13f, ACCENT_WORK, font = mediumFont).apply {
                    letterSpacing = 0.08f
                    setBackgroundResource(rippleRes(borderless = true))
                    setPadding(dp(10), dp(6), dp(8), dp(6))
                    setOnClickListener { showIntervalDialog() }
                }
                addView(settingsBtn)
                addView(text("CÀI ĐẶT", 13f, TXT_SECONDARY, font = mediumFont).apply {
                    letterSpacing = 0.08f
                    setBackgroundResource(rippleRes(borderless = true))
                    setPadding(dp(8), dp(6), 0, dp(6))
                    setOnClickListener {
                        startActivity(android.content.Intent(this@DashboardActivity, SettingsActivity::class.java))
                    }
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            // Middle hero clock
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                clock = text("", 84f, Color.WHITE, font = regularFont).apply {
                    fontFeatureSettings = "tnum"
                    letterSpacing = -0.03f
                    includeFontPadding = false
                }.also { addView(it) }
                date = text("", 18f, TXT_DATE, font = mediumFont).apply {
                    setPadding(dp(2), dp(2), 0, 0)
                }.also { addView(it) }
                nextHint = text("", 13f, ACCENT_WARN, font = mediumFont).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    visibility = View.GONE
                    setPadding(dp(2), dp(8), 0, 0)
                }.also { addView(it) }
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

            // Hairline divider above Pomodoro
            addView(View(context).apply { setBackgroundColor(HAIRLINE) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))

            // Bottom Pomodoro cluster
            pomoBlock = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL

                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    pomoBreakBar = View(context).apply {
                        background = roundedFill(ACCENT_BREAK, 2)
                        visibility = View.GONE
                    }
                    addView(pomoBreakBar, LinearLayout.LayoutParams(dp(4), dp(14)).apply { marginEnd = dp(8) })
                    pomoTitle = text("", 12f, ACCENT_WORK, font = mediumFont).apply {
                        letterSpacing = 0.10f
                        setBackgroundResource(rippleRes(borderless = true))
                        setPadding(0, dp(2), dp(8), dp(2))
                        setOnClickListener { showPomoDialog() }
                    }
                    addView(pomoTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    pomoStatus = text("", 12f, ACCENT_WARN, font = mediumFont).apply {
                        letterSpacing = 0.08f
                        visibility = View.GONE
                    }
                    addView(pomoStatus)
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                pomoTimerRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    pomoTimer = text("", 38f, Color.WHITE, font = regularFont).apply {
                        fontFeatureSettings = "tnum"
                        includeFontPadding = false
                        setBackgroundResource(rippleRes(borderless = true))
                        setOnClickListener { togglePomoAction() }
                    }
                    addView(pomoTimer, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    pomoToggleBtn = text("", 13f, TXT_PRIMARY, font = mediumFont).apply {
                        setOnClickListener { togglePomoAction() }
                    }
                    addView(pomoToggleBtn)
                    pomoResetBtn = text("", 13f, TXT_SECONDARY, font = mediumFont).apply {
                        setOnClickListener { resetPomoAction() }
                    }
                    addView(pomoResetBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
                }
                addView(pomoTimerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                pomoProgressTrack = FrameLayout(context).apply {
                    background = roundedFill(HAIRLINE, 2)
                    pomoProgressFill = View(context)
                    addView(pomoProgressFill, FrameLayout.LayoutParams(0, MATCH_PARENT))
                }
                addView(pomoProgressTrack, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
            }
            addView(pomoBlock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        addView(left, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.90f))

        // Vertical 1dp hairline between left instrument cluster and right agenda
        addView(View(context).apply { setBackgroundColor(HAIRLINE) }, LinearLayout.LayoutParams(dp(1), MATCH_PARENT).apply {
            marginStart = dp(20)
            marginEnd = dp(20)
        })

        // Right pane: Cron-style agenda
        events = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(events)
        }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1.20f))
    }

    private fun roundedFill(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun text(s: String, size: Float, color: Int, font: Typeface = regularFont) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        typeface = font
    }

    private fun rippleRes(borderless: Boolean): Int {
        val tv = TypedValue()
        val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
        theme.resolveAttribute(attr, tv, true)
        return tv.resourceId
    }

    private fun darkDialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun hasPerm(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- settings

    private fun checkIntervalMs(): Long = prefs.getLong(KEY_CHECK_INTERVAL_MS, DEFAULT_CHECK_INTERVAL_MS)
    private fun pomoEnabled(): Boolean = prefs.getBoolean(KEY_POMO_ENABLED, true)
    private fun pomoWorkMin(): Int = prefs.getInt(KEY_POMO_WORK_MIN, DEFAULT_POMO_WORK_MIN)
    private fun pomoBreakMin(): Int = prefs.getInt(KEY_POMO_BREAK_MIN, DEFAULT_POMO_BREAK_MIN)

    private fun showDisabledState() {
        setPresenceIndicator(TXT_MUTED, "Tự check tắt", TXT_SECONDARY)
    }

    private fun refreshSettingsLabel() {
        val ms = checkIntervalMs()
        settingsBtn.text = if (ms <= 0L) "CHECK TẮT" else "CHECK ${formatShortInterval(ms)}"
    }

    private fun formatShortInterval(ms: Long): String = when {
        ms % 60_000L == 0L -> "${ms / 60_000L}P"
        else -> "${ms / 1_000L}S"
    }

    private fun formatInterval(ms: Long): String = when {
        ms <= 0L -> "Tắt tự check"
        ms % 60_000L == 0L -> "${ms / 60_000L} phút"
        else -> "${ms / 1_000L} giây"
    }

    private fun applyCheckInterval(ms: Long) {
        val prev = checkIntervalMs()
        prefs.edit().putLong(KEY_CHECK_INTERVAL_MS, ms).apply()
        refreshSettingsLabel()
        if (ms <= 0L) {
            ui.removeCallbacks(check)
            stopCamera()
            setDimmed(false)
            showDisabledState()
            if (pomoPhase == PomoPhase.WORK && pausedByAbsence) {
                pausedByAbsence = false
                awaySinceMs = 0L
                refreshPomoUi()
                rescheduleTickNow()
            }
        } else {
            scheduleCheck(if (prev <= 0L) 0L else ms)
        }
    }

    private fun showIntervalDialog() {
        val current = checkIntervalMs()
        val labels = PRESET_INTERVALS.map { ms ->
            if (ms == DEFAULT_CHECK_INTERVAL_MS) "${formatInterval(ms)} (mặc định)" else formatInterval(ms)
        } + "Nhập số giây tùy chỉnh…"
        val checked = PRESET_INTERVALS.indexOf(current)
        darkDialog()
            .setTitle("Chu kỳ kiểm tra mặt")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                dlg.dismiss()
                if (which < PRESET_INTERVALS.size) {
                    applyCheckInterval(PRESET_INTERVALS[which])
                } else {
                    showCustomIntervalDialog(current)
                }
            }
            .setNegativeButton("Đóng", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showCustomIntervalDialog(currentMs: Long) {
        val sec = ((if (currentMs > 0L) currentMs else DEFAULT_CHECK_INTERVAL_MS) / 1_000L)
            .coerceAtLeast(MIN_CUSTOM_SECONDS)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(sec.toString())
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        darkDialog()
            .setTitle("Nhập chu kỳ (giây, ≥ $MIN_CUSTOM_SECONDS)")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val entered = input.text.toString().trim().toLongOrNull() ?: return@setPositiveButton
                applyCheckInterval(entered.coerceAtLeast(MIN_CUSTOM_SECONDS) * 1_000L)
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun applyPomoConfig(enabled: Boolean, workMin: Int = pomoWorkMin(), breakMin: Int = pomoBreakMin()) {
        prefs.edit()
            .putBoolean(KEY_POMO_ENABLED, enabled)
            .putInt(KEY_POMO_WORK_MIN, workMin)
            .putInt(KEY_POMO_BREAK_MIN, breakMin)
            .apply()
        initPomoState()
        refreshPomoUi()
        rescheduleTickNow()
    }

    private fun showPomoDialog() {
        val enabled = pomoEnabled()
        val curWork = pomoWorkMin()
        val curBreak = pomoBreakMin()
        val labels = POMO_PRESETS.map { (w, b) ->
            if (w == DEFAULT_POMO_WORK_MIN && b == DEFAULT_POMO_BREAK_MIN) {
                "Làm ${w}p · Nghỉ ${b}p (mặc định)"
            } else {
                "Làm ${w}p · Nghỉ ${b}p"
            }
        } + listOf("Tùy chỉnh phút làm / nghỉ…", "Tắt chế độ Pomodoro")
        val checked = if (!enabled) POMO_PRESETS.size + 1 else POMO_PRESETS.indexOf(curWork to curBreak)

        darkDialog()
            .setTitle("Chế độ Pomodoro")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                dlg.dismiss()
                when {
                    which < POMO_PRESETS.size -> {
                        val (w, b) = POMO_PRESETS[which]
                        applyPomoConfig(enabled = true, workMin = w, breakMin = b)
                    }
                    which == POMO_PRESETS.size -> showCustomPomoDialog(curWork, curBreak)
                    else -> applyPomoConfig(enabled = false)
                }
            }
            .setNegativeButton("Đóng", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showCustomPomoDialog(curWork: Int, curBreak: Int) {
        val workInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Phút làm việc (vd: 60)"
            setText(curWork.toString())
        }
        val breakInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Phút đứng dậy nghỉ (vd: 10)"
            setText(curBreak.toString())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(text("Phút tập trung:", 13f, TXT_SECONDARY))
            addView(workInput)
            addView(text("Phút đứng dậy nghỉ:", 13f, TXT_SECONDARY).apply { setPadding(0, dp(8), 0, 0) })
            addView(breakInput)
        }
        darkDialog()
            .setTitle("Tùy chỉnh Pomodoro")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val w = workInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 240) ?: return@setPositiveButton
                val b = breakInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 60) ?: return@setPositiveButton
                applyPomoConfig(enabled = true, workMin = w, breakMin = b)
            }
            .setNegativeButton("Huỷ", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private companion object {
        const val TAG = "Dashboard"
        private const val WATCHDOG_GRACE_MS = 4_000L
        private const val RETRY_AFTER_CAMERA_FAIL_MS = 15_000L
        const val PREFS_NAME = "dashboard"
        const val KEY_CHECK_INTERVAL_MS = "check_interval_ms"
        const val KEY_POMO_ENABLED = "pomo_enabled"
        const val KEY_POMO_WORK_MIN = "pomo_work_min"
        const val KEY_POMO_BREAK_MIN = "pomo_break_min"
        const val DEFAULT_CHECK_INTERVAL_MS = 10 * 60_000L
        const val DEFAULT_POMO_WORK_MIN = 60
        const val DEFAULT_POMO_BREAK_MIN = 10
        const val MIN_CUSTOM_SECONDS = 10L
        val PRESET_INTERVALS = listOf(
            15_000L, 30_000L, 60_000L, 3 * 60_000L, 5 * 60_000L, 10 * 60_000L, 30 * 60_000L, 0L,
        )
        val POMO_PRESETS = listOf(
            60 to 10, 50 to 10, 45 to 10, 25 to 5, 90 to 15,
        )
        const val CHECK_WINDOW_MS = 6_000L
        const val DAY_MS = 24 * 60 * 60_000L
        const val DIM_BRIGHTNESS = 0.01f
        const val UPCOMING_DAYS = 7

        val BG = Color.BLACK
        val SURFACE_LIVE = Color.rgb(12, 35, 24)
        val SURFACE_BRK = Color.rgb(40, 20, 8)
        val HAIRLINE = Color.rgb(34, 40, 50)
        val AGENDA_LINE = Color.rgb(28, 32, 40)
        val TXT_PRIMARY = Color.rgb(244, 244, 245)
        val TXT_DATE = Color.rgb(191, 219, 254)
        val TXT_SECONDARY = Color.rgb(161, 174, 192)
        val TXT_MUTED = Color.rgb(113, 124, 142)
        val ACCENT_WORK = Color.rgb(56, 189, 248)
        val ACCENT_BREAK = Color.rgb(255, 107, 44)
        val ACCENT_WARN = Color.rgb(251, 191, 36)
        val ACCENT_WARN_SOFT = Color.rgb(253, 230, 138)
        val ACCENT_OK = Color.rgb(74, 222, 128)
    }
}
