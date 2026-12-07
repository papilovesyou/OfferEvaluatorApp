package com.offerevaluator.app.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.offerevaluator.app.MainActivity
import com.offerevaluator.app.destination.ConfidenceLevel
import com.offerevaluator.app.destination.DestinationIntelligenceEngine
import com.offerevaluator.app.destination.DestinationIntelligenceState
import com.offerevaluator.app.destination.MapOcrExtractor
import com.offerevaluator.app.destination.MapPinDetector
import com.offerevaluator.app.destination.NormalizedBox
import com.offerevaluator.app.destination.PropertyClassification
import com.offerevaluator.app.evaluator.EvaluationStatus
import com.offerevaluator.app.evaluator.OfferDeduplicator
import com.offerevaluator.app.evaluator.OfferEvaluator
import com.offerevaluator.app.evaluator.OfferResult
import com.offerevaluator.app.evaluator.OfferThresholds
import com.offerevaluator.app.evaluator.RideshareApp
import com.offerevaluator.app.evaluator.ThresholdStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class OfferOverlayService : Service() {

    companion object {
        const val ACTION_START = "com.offerevaluator.app.action.START"
        const val ACTION_STOP = "com.offerevaluator.app.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val NOTIFICATION_CHANNEL_ID = "offer_evaluator_channel"
        private const val NOTIFICATION_ID = 1001
        private const val SCAN_INTERVAL_MS = 1200L
        private const val MAX_CAPTURE_WIDTH = 1200

        private const val UI_PREFS = "offer_overlay_ui_prefs"
        private const val KEY_CARD_WIDTH_DP = "card_width_dp"
        private const val KEY_CARD_MAX_HEIGHT_DP = "card_max_height_dp"
        private const val DEFAULT_CARD_WIDTH_DP = 300f
        private const val DEFAULT_CARD_MAX_HEIGHT_DP = 340f
    }

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var destinationEngine: DestinationIntelligenceEngine

    private var overlayView: ComposeView? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var isServiceDestroyed = false

    private val handler = Handler(Looper.getMainLooper())
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val offerEvaluator = OfferEvaluator()
    private val deduplicator = OfferDeduplicator()
    private val isProcessingFrame = AtomicBoolean(false)

    private var currentResult by mutableStateOf<OfferResult?>(null)
    private var destinationState by mutableStateOf<DestinationIntelligenceState?>(null)
    private var activeThresholds by mutableStateOf(OfferThresholds())
    private var autoScanEnabled by mutableStateOf(true)
    private var isBannerVisible by mutableStateOf(true)
    private var isProjectionActive by mutableStateOf(false)
    private var consecutiveNoOfferScans = 0

    private var cardWidthDp by mutableFloatStateOf(DEFAULT_CARD_WIDTH_DP)
    private var cardMaxHeightDp by mutableFloatStateOf(DEFAULT_CARD_MAX_HEIGHT_DP)
    private var isCompactMode by mutableStateOf(false)

    private val scanRunnable = object : Runnable {
        override fun run() {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (autoScanEnabled && isProjectionActive && pm.isInteractive) {
                captureAndAnalyzeLatestFrame()
            }
            handler.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        destinationEngine = DestinationIntelligenceEngine(this)
        activeThresholds = ThresholdStore.load(this)
        loadSavedCardSize()
        createNotificationChannel()
    }

    private fun loadSavedCardSize() {
        val prefs = getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
        cardWidthDp = prefs.getFloat(KEY_CARD_WIDTH_DP, DEFAULT_CARD_WIDTH_DP).coerceIn(210f, 380f)
        cardMaxHeightDp = prefs.getFloat(KEY_CARD_MAX_HEIGHT_DP, DEFAULT_CARD_MAX_HEIGHT_DP).coerceIn(130f, 520f)
    }

    private fun saveCardSize() {
        getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_CARD_WIDTH_DP, cardWidthDp)
            .putFloat(KEY_CARD_MAX_HEIGHT_DP, cardMaxHeightDp)
            .apply()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        activeThresholds = ThresholdStore.load(this)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            startForegroundWithType(isMediaProjection = false)
            isProjectionActive = false
            setupOverlayWindow()
            isBannerVisible = true
            return START_STICKY
        }

        startForegroundWithType(isMediaProjection = true)
        setupOverlayWindow()
        setupMediaProjection(resultCode, resultData)

        handler.removeCallbacks(scanRunnable)
        handler.postDelayed(scanRunnable, 800L)

        return START_STICKY
    }

    private fun startForegroundWithType(isMediaProjection: Boolean) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (isMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (isMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupOverlayWindow() {
        if (overlayView != null) return

        val owner = OverlayLifecycleOwner().also {
            it.performRestore()
            it.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            it.handleLifecycleEvent(Lifecycle.Event.ON_START)
            it.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        lifecycleOwner = owner

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 120
        }

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                MaterialTheme {
                    OverlayBannerCard(
                        result = currentResult,
                        destinationState = destinationState,
                        thresholds = activeThresholds,
                        isBannerVisible = isBannerVisible,
                        autoScanEnabled = autoScanEnabled,
                        isProjectionActive = isProjectionActive,
                        cardWidthDp = cardWidthDp,
                        cardMaxHeightDp = cardMaxHeightDp,
                        isCompactMode = isCompactMode,
                        onToggleCompact = { isCompactMode = !isCompactMode },
                        onResize = { dwDp, dhDp ->
                            cardWidthDp = (cardWidthDp + dwDp).coerceIn(210f, 380f)
                            cardMaxHeightDp = (cardMaxHeightDp + dhDp).coerceIn(130f, 520f)
                            saveCardSize()
                        },
                        onToggleAutoScan = { autoScanEnabled = !autoScanEnabled },
                        onManualScan = {
                            if (isProjectionActive) {
                                deduplicator.reset()
                                captureAndAnalyzeLatestFrame(forceManual = true)
                            } else {
                                launchResumeCapture()
                            }
                        },
                        onResumeCapture = { launchResumeCapture() },
                        onHideBanner = { isBannerVisible = false },
                        onShowBanner = { isBannerVisible = true },
                        onStopService = { stopSelf() },
                        onDrag = { dx, dy ->
                            try {
                                if (this@apply.isAttachedToWindow) {
                                    val windowParams = this@OfferOverlayService.layoutParams
                                    windowParams.x += dx.roundToInt()
                                    windowParams.y += dy.roundToInt()
                                    windowManager.updateViewLayout(this@apply, windowParams)
                                }
                            } catch (_: Exception) {
                            }
                        }
                    )
                }
            }
        }

        overlayView = composeView
        windowManager.addView(composeView, layoutParams)
    }

    private fun launchResumeCapture() {
        val intent = Intent(this, ResumeCaptureActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        tearDownProjection()

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data)
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post {
                    if (isServiceDestroyed) return@post
                    tearDownProjection()
                    isProjectionActive = false
                    isBannerVisible = true
                    try {
                        startForegroundWithType(isMediaProjection = false)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, handler)
        mediaProjection = projection

        val (fullWidth, fullHeight) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }

        screenWidth = fullWidth.coerceAtLeast(1)
        screenHeight = fullHeight.coerceAtLeast(1)

        val scale = minOf(1.0f, MAX_CAPTURE_WIDTH.toFloat() / screenWidth)
        val captureWidth = (screenWidth * scale).roundToInt().coerceAtLeast(1)
        val captureHeight = (screenHeight * scale).roundToInt().coerceAtLeast(1)
        val densityDpi = (resources.configuration.densityDpi * scale).roundToInt().coerceAtLeast(120)

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "OfferEvaluatorDisplay",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        isProjectionActive = true
    }

    private fun captureAndAnalyzeLatestFrame(forceManual: Boolean = false) {
        val reader = imageReader ?: return
        if (!isProcessingFrame.compareAndSet(false, true)) return

        val thresholds = ThresholdStore.load(this)
        activeThresholds = thresholds

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            isProcessingFrame.set(false)
            return
        }

        if (image == null) {
            isProcessingFrame.set(false)
            return
        }

        val bitmap = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val rawBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)

            val cropped = if (rowPadding == 0) {
                rawBitmap
            } else {
                Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height).also {
                    rawBitmap.recycle()
                }
            }

            if (cropped.isMutable) {
                cropped
            } else {
                cropped.copy(Bitmap.Config.ARGB_8888, true).also {
                    cropped.recycle()
                }
            }
        } catch (_: Throwable) {
            isProcessingFrame.set(false)
            return
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }

        try {
            val overlayNormBox = getOverlayNormalizedBox()
            maskOverlayArea(bitmap)

            val inputImage = InputImage.fromBitmap(bitmap, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val evaluated = offerEvaluator.evaluate(visionText.text, thresholds)
                    val isValidOffer = evaluated.status != EvaluationStatus.UNABLE_TO_EVALUATE
                    val appSwitched = currentResult?.app != null &&
                        evaluated.app != RideshareApp.UNKNOWN &&
                        currentResult?.app != evaluated.app

                    if (isValidOffer) {
                        consecutiveNoOfferScans = 0
                        if (deduplicator.shouldEmit(evaluated) || forceManual || appSwitched) {
                            currentResult = evaluated
                            isBannerVisible = true
                        }
                        if (evaluated.app == RideshareApp.DOORDASH) {
                            triggerDestinationIntelligence(
                                evaluated = evaluated,
                                bitmap = bitmap,
                                visionText = visionText,
                                overlayNormBox = overlayNormBox,
                                forceRefresh = forceManual,
                                geminiApiKey = thresholds.geminiApiKey
                            )
                        } else {
                            destinationState = null
                        }
                    } else if (forceManual) {
                        currentResult = evaluated
                        destinationState = null
                        isBannerVisible = true
                    } else {
                        consecutiveNoOfferScans++
                        if (consecutiveNoOfferScans >= 3 && currentResult != null) {
                            currentResult = null
                            destinationState = null
                            deduplicator.reset()
                        }
                    }
                }
                .addOnFailureListener {
                    if (forceManual) {
                        currentResult = OfferResult(
                            app = RideshareApp.UNKNOWN,
                            payout = null,
                            totalMiles = null,
                            totalMinutes = null,
                            dollarsPerMile = null,
                            dollarsPerHour = null,
                            isWorthIt = false,
                            status = EvaluationStatus.UNABLE_TO_EVALUATE,
                            errorMessage = "Could not read screen text. Try again."
                        )
                        destinationState = null
                        isBannerVisible = true
                    }
                }
                .addOnCompleteListener {
                    bitmap.recycle()
                    isProcessingFrame.set(false)
                }
        } catch (_: Throwable) {
            bitmap.recycle()
            isProcessingFrame.set(false)
        }
    }

    private fun triggerDestinationIntelligence(
        evaluated: OfferResult,
        bitmap: Bitmap,
        visionText: Text,
        overlayNormBox: NormalizedBox?,
        forceRefresh: Boolean = false,
        geminiApiKey: String = ""
    ) {
        val signature = evaluated.offerSignature ?: return
        val ocrContext = MapOcrExtractor.extract(
            visionText = visionText,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height,
            overlayBox = overlayNormBox
        )

        val tappedKey = ocrContext.tappedAddresses.joinToString(",") { it.text }
        val hasAiKey = geminiApiKey.isNotBlank()
        val evidenceKey = "$signature|$tappedKey|$hasAiKey"
        if (!forceRefresh && destinationState?.evidenceKey == evidenceKey) return

        if (!forceRefresh) {
            val cached = destinationEngine.getCached(evidenceKey)
            if (cached != null) {
                destinationState = DestinationIntelligenceState(
                    offerSignature = signature,
                    evidenceKey = evidenceKey,
                    isLoading = false,
                    destinations = cached
                )
                return
            }
        }

        destinationState = DestinationIntelligenceState(
            offerSignature = signature,
            evidenceKey = evidenceKey,
            isLoading = true
        )

        val pins = MapPinDetector.detectPins(
            bitmap = bitmap,
            overlayBox = overlayNormBox,
            excludedTextBoxes = ocrContext.excludedBoxes,
            maxPins = (evaluated.orderCount + 1).coerceAtMost(4)
        )

        destinationEngine.analyzeAsync(
            offerSignature = signature,
            evidenceKey = evidenceKey,
            orderCount = evaluated.orderCount,
            pins = pins,
            ocrContext = ocrContext,
            forceRefresh = forceRefresh,
            geminiApiKey = geminiApiKey
        ) { resultState ->
            handler.post {
                if (!isServiceDestroyed && currentResult?.offerSignature == signature) {
                    destinationState = resultState
                }
            }
        }
    }

    private fun getOverlayNormalizedBox(): NormalizedBox? {
        val view = overlayView ?: return null
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return NormalizedBox(
            left = (loc[0].toFloat() / screenWidth).coerceIn(0f, 1f),
            top = (loc[1].toFloat() / screenHeight).coerceIn(0f, 1f),
            right = ((loc[0] + view.width).toFloat() / screenWidth).coerceIn(0f, 1f),
            bottom = ((loc[1] + view.height).toFloat() / screenHeight).coerceIn(0f, 1f)
        )
    }

    private fun maskOverlayArea(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val paint = Paint().apply {
            color = android.graphics.Color.BLACK
            style = Paint.Style.FILL
        }

        canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height * 0.038f, paint)

        val view = overlayView ?: return
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return

        val loc = IntArray(2)
        view.getLocationOnScreen(loc)

        val scaleX = bitmap.width.toFloat() / screenWidth.coerceAtLeast(1)
        val scaleY = bitmap.height.toFloat() / screenHeight.coerceAtLeast(1)
        val pad = 12f

        canvas.drawRect(
            (loc[0] * scaleX - pad).coerceAtLeast(0f),
            (loc[1] * scaleY - pad).coerceAtLeast(0f),
            ((loc[0] + view.width) * scaleX + pad).coerceAtMost(bitmap.width.toFloat()),
            ((loc[1] + view.height) * scaleY + pad).coerceAtMost(bitmap.height.toFloat()),
            paint
        )
    }

    private fun tearDownProjection() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        val proj = mediaProjection
        val cb = projectionCallback
        if (proj != null && cb != null) {
            try {
                proj.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        projectionCallback = null
        try {
            proj?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        handler.removeCallbacks(scanRunnable)
        tearDownProjection()
        textRecognizer.close()

        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null

        lifecycleOwner?.let { owner ->
            owner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        lifecycleOwner = null

        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Offer Evaluator Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OfferOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Offer Evaluator Active")
            .setContentText("Monitoring screen for incoming offers")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle
            get() = lifecycleRegistry

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        fun performRestore() {
            savedStateController.performRestore(null)
        }

        fun handleLifecycleEvent(event: Lifecycle.Event) {
            lifecycleRegistry.handleLifecycleEvent(event)
        }
    }
}

@Composable
private fun OverlayBannerCard(
    result: OfferResult?,
    destinationState: DestinationIntelligenceState?,
    thresholds: OfferThresholds,
    isBannerVisible: Boolean,
    autoScanEnabled: Boolean,
    isProjectionActive: Boolean,
    cardWidthDp: Float,
    cardMaxHeightDp: Float,
    isCompactMode: Boolean,
    onToggleCompact: () -> Unit,
    onResize: (Float, Float) -> Unit,
    onToggleAutoScan: () -> Unit,
    onManualScan: () -> Unit,
    onResumeCapture: () -> Unit,
    onHideBanner: () -> Unit,
    onShowBanner: () -> Unit,
    onStopService: () -> Unit,
    onDrag: (Float, Float) -> Unit
) {
    val density = LocalDensity.current
    val dragModifier = Modifier.pointerInput(Unit) {
        detectDragGestures { change, dragAmount ->
            change.consume()
            onDrag(dragAmount.x, dragAmount.y)
        }
    }

    if (!isBannerVisible) {
        Surface(
            modifier = dragModifier,
            shape = RoundedCornerShape(24.dp),
            color = if (isProjectionActive) Color(0xDD1F2937) else Color(0xDDB45309),
            shadowElevation = 6.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    if (isProjectionActive) "Offer Eval" else "Paused",
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = onShowBanner) {
                    Text("Show", color = Color(0xFF93C5FD))
                }
            }
        }
        return
    }

    val bannerColor = when {
        !isProjectionActive -> Color(0xEE92400E)
        result?.status == EvaluationStatus.WORTH_IT -> Color(0xEE1B5E20)
        result?.status == EvaluationStatus.NOT_WORTH_IT -> Color(0xEEB71C1C)
        else -> Color(0xEE424242)
    }

    val orderSuffix = if (result != null && result.app == RideshareApp.DOORDASH && result.orderCount > 1) {
        " (${result.orderCount} orders)"
    } else {
        ""
    }

    val bannerTitle = when {
        !isProjectionActive -> "SCAN PAUSED"
        result?.status == EvaluationStatus.WORTH_IT -> "WORTH IT — ${result.app.displayName}$orderSuffix"
        result?.status == EvaluationStatus.NOT_WORTH_IT -> "NOT WORTH IT — ${result.app.displayName}$orderSuffix"
        result?.status == EvaluationStatus.UNABLE_TO_EVALUATE -> "NO ACTIVE OFFER"
        else -> "WAITING FOR OFFER"
    }

    // Compact Mini Strip (leaves almost the entire DoorDash map open for tapping pins)
    if (isCompactMode) {
        Surface(
            modifier = dragModifier
                .width(275.dp)
                .padding(horizontal = 4.dp),
            shape = RoundedCornerShape(14.dp),
            color = bannerColor,
            shadowElevation = 8.dp
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = bannerTitle,
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onToggleCompact,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Full", color = Color(0xFF93C5FD), fontSize = 11.sp)
                    }
                    TextButton(
                        onClick = onHideBanner,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Hide", color = Color.White, fontSize = 11.sp)
                    }
                }

                if (!isProjectionActive) {
                    TextButton(
                        onClick = onResumeCapture,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("Tap to Resume Scan", color = Color(0xFFFEF3C7), fontSize = 12.sp)
                    }
                } else if (result != null && result.status != EvaluationStatus.UNABLE_TO_EVALUATE) {
                    val destBadge = destinationState?.destinations?.firstOrNull()?.let { d ->
                        if (d.classification != PropertyClassification.UNKNOWN) " • ${d.classification.name}" else ""
                    } ?: ""
                    Text(
                        text = "${result.formattedPayout()} • ${result.formattedMiles()} • ${result.formattedDollarsPerMile()} • ${result.formattedDollarsPerHour()}$destBadge",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2
                    )
                } else {
                    Text(
                        text = "Tap pin on map, or tap Full",
                        color = Color(0xFFE0E0E0),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
        return
    }

    val isNarrow = cardWidthDp < 255f

    Surface(
        modifier = dragModifier
            .width(cardWidthDp.dp)
            .heightIn(min = 115.dp, max = cardMaxHeightDp.dp)
            .padding(horizontal = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = bannerColor,
        shadowElevation = 10.dp
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 22.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = bannerTitle,
                        color = Color.White,
                        style = if (isNarrow) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onToggleCompact,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Mini", color = Color(0xFF93C5FD), fontSize = 12.sp)
                    }
                    TextButton(
                        onClick = onHideBanner,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text("Hide", color = Color.White, fontSize = 12.sp)
                    }
                }

                if (!isProjectionActive) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Screen capture paused (usually after screen lock). Tap Resume below without leaving your driver app.",
                        color = Color(0xFFFEF3C7),
                        style = MaterialTheme.typography.bodySmall
                    )
                } else if (result != null && result.status != EvaluationStatus.UNABLE_TO_EVALUATE) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        MetricItem("Payout", result.formattedPayout())
                        MetricItem("Distance", result.formattedMiles())
                        MetricItem("Time", result.formattedMinutes())
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        MetricItem("$/Mile", result.formattedDollarsPerMile())
                        MetricItem("$/Hour", result.formattedDollarsPerHour())
                    }
                    if (result.failedThresholds.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0x44000000), RoundedCornerShape(8.dp))
                                .padding(6.dp)
                        ) {
                            result.failedThresholds.forEach { reason ->
                                Text(
                                    text = "• $reason",
                                    color = Color(0xFFFFCDD2),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    if (result.app == RideshareApp.DOORDASH && destinationState != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        DestinationIntelligenceSection(destinationState)
                    }
                } else {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (result?.status == EvaluationStatus.UNABLE_TO_EVALUATE) {
                            "No active DoorDash or Uber Black offer detected."
                        } else {
                            "Switch to your driver app; offers are scanned automatically."
                        },
                        color = Color(0xFFE0E0E0),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = thresholds.summaryText(),
                        color = Color(0xFFBDBDBD),
                        style = MaterialTheme.typography.labelSmall
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!isProjectionActive) {
                        Button(
                            onClick = onResumeCapture,
                            modifier = Modifier.weight(2f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0x55FFFFFF))
                        ) {
                            Text("Resume Scan", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    } else {
                        Button(
                            onClick = onManualScan,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0x33FFFFFF))
                        ) {
                            Text("Scan", color = Color.White, fontSize = 12.sp)
                        }
                        Button(
                            onClick = onToggleAutoScan,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0x33FFFFFF))
                        ) {
                            Text(if (autoScanEnabled) "Auto:ON" else "Auto:OFF", color = Color.White, fontSize = 12.sp)
                        }
                    }
                    Button(
                        onClick = onStopService,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x55000000))
                    ) {
                        Text("Exit", color = Color.White, fontSize = 12.sp)
                    }
                }
            }

            // Bottom-right drag-to-resize grip
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(28.dp)
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onResize(dragAmount.x / density.density, dragAmount.y / density.density)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "↘",
                    color = Color(0xCCFFFFFF),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun DestinationIntelligenceSection(state: DestinationIntelligenceState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0x44000000), RoundedCornerShape(8.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = "Destination Intelligence (Info Only)",
            color = Color(0xCCFFFFFF),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )

        if (state.isLoading) {
            Text(
                text = "Analyzing destination & aerial view...",
                color = Color(0xFFE0E0E0),
                style = MaterialTheme.typography.bodySmall
            )
            return
        }

        val isMulti = state.destinations.size > 1
        state.destinations.forEach { dest ->
            if (isMulti) {
                Text(
                    text = "DELIVERY ${dest.deliveryIndex}",
                    color = Color(0xFF93C5FD),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold
                )
            }
            Text(
                text = "Destination: ${dest.classification.name}",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold
            )
            if (dest.classification != PropertyClassification.UNKNOWN &&
                dest.confidence != ConfidenceLevel.LOW &&
                dest.confidenceScore != null
            ) {
                Text(
                    text = "Confidence: ${dest.confidence.label} (${dest.confidenceScore}%)",
                    color = Color(0xFFE0E0E0),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            dest.supportingInfo?.let { info ->
                Text(
                    text = info,
                    color = Color(0xCCFFFFFF),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            dest.propertyImageJpeg?.let { jpeg ->
                val thumb = remember(jpeg) {
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()
                }
                if (thumb != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Image(
                        bitmap = thumb,
                        contentDescription = "Aerial view of destination",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(82.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                }
            }
        }

        if (state.destinations.any { it.usedOpenStreetMap }) {
            Text(
                text = "Data: © OpenStreetMap contributors",
                color = Color(0x99FFFFFF),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
private fun MetricItem(label: String, value: String) {
    Column {
        Text(
            text = label,
            color = Color(0xCCFFFFFF),
            style = MaterialTheme.typography.labelSmall
        )
        Text(
            text = value,
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold
        )
    }
}
