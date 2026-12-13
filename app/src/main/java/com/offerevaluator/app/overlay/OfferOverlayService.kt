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
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import com.offerevaluator.app.destination.PinCandidate
import com.offerevaluator.app.destination.PropertyClassification
import com.offerevaluator.app.evaluator.EvaluationStatus
import com.offerevaluator.app.evaluator.OfferDeduplicator
import com.offerevaluator.app.evaluator.OfferEvaluator
import com.offerevaluator.app.evaluator.OfferResult
import com.offerevaluator.app.evaluator.OfferThresholds
import com.offerevaluator.app.evaluator.RideshareApp
import com.offerevaluator.app.evaluator.ThresholdStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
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
        private const val AUTO_TAP_COOLDOWN_MS = 1600L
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

    private val tappedPinsByOffer = HashMap<String, MutableList<PinCandidate>>()
    private var lastAutoTapTimeMs = 0L
    private var lastPeekedOfferSignature: String? = null
    private var isPeekInProgress = false
    private var lastLyftPeekTimeMs = 0L

    private var currentResult by mutableStateOf<OfferResult?>(null)
    private var destinationState by mutableStateOf<DestinationIntelligenceState?>(null)
    private var activeThresholds by mutableStateOf(OfferThresholds())
    private var autoScanEnabled by mutableStateOf(true)
    private var isBannerVisible by mutableStateOf(true)
    private var isProjectionActive by mutableStateOf(false)
    private var consecutiveNoOfferScans = 0

    private val scanRunnable = object : Runnable {
        override fun run() {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (autoScanEnabled && isProjectionActive && pm.isInteractive && !isPeekInProgress) {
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
        createNotificationChannel()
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

    private fun grabLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            return null
        } ?: return null

        return try {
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
            null
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun setOverlayPeekHidden(hidden: Boolean) {
        val view = overlayView ?: return
        try {
            if (hidden) {
                view.visibility = View.GONE
                layoutParams.flags = layoutParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                layoutParams.flags = layoutParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                view.visibility = View.VISIBLE
            }
            if (view.isAttachedToWindow) {
                windowManager.updateViewLayout(view, layoutParams)
            }
        } catch (_: Exception) {
        }
    }

    private fun captureAndAnalyzeLatestFrame(forceManual: Boolean = false) {
        if (!isProcessingFrame.compareAndSet(false, true)) return

        val thresholds = ThresholdStore.load(this)
        activeThresholds = thresholds

        val bitmap = grabLatestBitmap()
        if (bitmap == null) {
            isProcessingFrame.set(false)
            return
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
                        val signature = evaluated.offerSignature

                        // Tap-First Peek: For a brand-new DoorDash offer with Auto-Tap ON, briefly
                        // hide the overlay so we can see, tap the human pin, and read the address pill
                        // BEFORE showing the red/green overlay on top of the map.
                        val shouldTapFirst = evaluated.app == RideshareApp.DOORDASH &&
                            signature != null &&
                            signature != lastPeekedOfferSignature &&
                            thresholds.autoTapPinEnabled &&
                            PinAutoTapAccessibilityService.instance != null &&
                            !forceManual

                        if (shouldTapFirst) {
                            lastPeekedOfferSignature = signature
                            startUnobstructedTapFirstPeek(evaluated, thresholds)
                            return@addOnSuccessListener
                        }

                        val isSameActiveOffer = currentResult?.offerSignature != null &&
                            currentResult?.offerSignature == signature

                        if (!isSameActiveOffer || forceManual || appSwitched) {
                            if (deduplicator.shouldEmit(evaluated) || forceManual || appSwitched || !isSameActiveOffer) {
                                currentResult = evaluated
                                isBannerVisible = true
                            }
                        }

                        if (evaluated.app == RideshareApp.DOORDASH) {
                            triggerDestinationIntelligence(
                                evaluated = evaluated,
                                bitmap = bitmap,
                                visionText = visionText,
                                overlayNormBox = overlayNormBox,
                                forceRefresh = forceManual,
                                thresholds = thresholds
                            )
                        } else {
                            destinationState = null
                        }
                    } else if (forceManual) {
                        currentResult = evaluated
                        destinationState = null
                        isBannerVisible = true
                    } else {
                        if (evaluated.app == RideshareApp.LYFT &&
                         isBannerVisible &&
                         (System.currentTimeMillis() - lastLyftPeekTimeMs > 3000L)
                     ) {
                         startLyftUnobstructedPeek(thresholds)
                         return@addOnSuccessListener
                     }
                        consecutiveNoOfferScans++
                        if (consecutiveNoOfferScans >= 6 && currentResult != null) {
                            currentResult = null
                            destinationState = null
                            lastPeekedOfferSignature = null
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

    /**
     * Temporarily hides the overlay (~150ms + ~550ms tap window) so DoorDash's entire map
     * is unobstructed: detects and taps the Human pin, captures the revealed address pill
     * cleanly, then restores the overlay immediately with trip math + destination analysis.
     */
    private fun startUnobstructedTapFirstPeek(
        initialOffer: OfferResult,
        thresholds: OfferThresholds
    ) {
        val signature = initialOffer.offerSignature ?: return
        isPeekInProgress = true
        setOverlayPeekHidden(true)

        // Fail-safe: guarantee overlay returns within 1.6s no matter what
        handler.postDelayed({
            if (isPeekInProgress && !isServiceDestroyed) {
                setOverlayPeekHidden(false)
                isPeekInProgress = false
                if (currentResult?.offerSignature != signature) {
                    currentResult = initialOffer
                    isBannerVisible = true
                }
            }
        }, 1600L)

        // Step 1 (150ms): Capture clean unobstructed map frame and tap the Human pin
        handler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val cleanBitmap = grabLatestBitmap()
            if (cleanBitmap == null) {
                finishPeekAndShowOffer(initialOffer, null, null, thresholds)
                return@postDelayed
            }

            maskStatusBarOnly(cleanBitmap)
            textRecognizer.process(InputImage.fromBitmap(cleanBitmap, 0))
                .addOnSuccessListener { cleanVisionText ->
                    val ocrContext = MapOcrExtractor.extract(
                        visionText = cleanVisionText,
                        bitmapWidth = cleanBitmap.width,
                        bitmapHeight = cleanBitmap.height,
                        overlayBox = null
                    )

                    if (ocrContext.tappedAddresses.isNotEmpty()) {
                        finishPeekAndShowOffer(initialOffer, cleanBitmap, cleanVisionText, thresholds)
                        cleanBitmap.recycle()
                        return@addOnSuccessListener
                    }

                    val pins = MapPinDetector.detectPins(
                        bitmap = cleanBitmap,
                        overlayBox = null,
                        excludedTextBoxes = ocrContext.excludedBoxes,
                        maxPins = (initialOffer.orderCount + 1).coerceAtMost(4)
                    )
                    cleanBitmap.recycle()

                    val tapped = maybeAutoTapDeliveryPin(
                        signature = signature,
                        pins = pins,
                        overlayNormBox = null
                    )

                    if (!tapped) {
                        finishPeekAndShowOffer(initialOffer, null, null, thresholds)
                        return@addOnSuccessListener
                    }

                    // Step 2 (520ms after tap): Capture clean unobstructed frame WITH revealed address pill
                    handler.postDelayed({
                        if (isServiceDestroyed) return@postDelayed
                        val postTapBitmap = grabLatestBitmap()
                        if (postTapBitmap == null) {
                            finishPeekAndShowOffer(initialOffer, null, null, thresholds)
                            return@postDelayed
                        }
                        maskStatusBarOnly(postTapBitmap)
                        textRecognizer.process(InputImage.fromBitmap(postTapBitmap, 0))
                            .addOnSuccessListener { postTapVisionText ->
                                val freshOffer = offerEvaluator.evaluate(postTapVisionText.text, thresholds)
                                val offerToUse = if (freshOffer.app == RideshareApp.DOORDASH &&
                                    freshOffer.status != EvaluationStatus.UNABLE_TO_EVALUATE
                                ) freshOffer else initialOffer
                                finishPeekAndShowOffer(offerToUse, postTapBitmap, postTapVisionText, thresholds)
                            }
                            .addOnFailureListener {
                                finishPeekAndShowOffer(initialOffer, null, null, thresholds)
                            }
                            .addOnCompleteListener {
                                postTapBitmap.recycle()
                            }
                    }, 520L)
                }
                .addOnFailureListener {
                    cleanBitmap.recycle()
                    finishPeekAndShowOffer(initialOffer, null, null, thresholds)
                }
        }, 150L)
    }

    private fun finishPeekAndShowOffer(
        offer: OfferResult,
        unobstructedBitmap: Bitmap?,
        unobstructedVisionText: Text?,
        thresholds: OfferThresholds
    ) {
        if (isServiceDestroyed) return
        setOverlayPeekHidden(false)
        isPeekInProgress = false

        deduplicator.shouldEmit(offer)
        currentResult = offer
        isBannerVisible = true

        if (unobstructedBitmap != null && unobstructedVisionText != null) {
            triggerDestinationIntelligence(
                evaluated = offer,
                bitmap = unobstructedBitmap,
                visionText = unobstructedVisionText,
                overlayNormBox = null,
                forceRefresh = false,
                thresholds = thresholds
            )
        }
    }
private fun startLyftUnobstructedPeek(thresholds: OfferThresholds) {
     lastLyftPeekTimeMs = System.currentTimeMillis()
     isPeekInProgress = true
     setOverlayPeekHidden(true)

     handler.postDelayed({
         if (isPeekInProgress && !isServiceDestroyed) {
             setOverlayPeekHidden(false)
             isPeekInProgress = false
         }
     }, 1000L)

     handler.postDelayed({
         if (isServiceDestroyed) return@postDelayed
         val cleanBitmap = grabLatestBitmap()
         if (cleanBitmap == null) {
             setOverlayPeekHidden(false)
             isPeekInProgress = false
             return@postDelayed
         }
         maskStatusBarOnly(cleanBitmap)
         textRecognizer.process(InputImage.fromBitmap(cleanBitmap, 0))
             .addOnSuccessListener { cleanVisionText ->
                 val fresh = offerEvaluator.evaluate(cleanVisionText.text, thresholds)
                 if (fresh.status != EvaluationStatus.UNABLE_TO_EVALUATE) {
                     deduplicator.shouldEmit(fresh)
                     currentResult = fresh
                     destinationState = null
                     isBannerVisible = true
                 }
             }
             .addOnCompleteListener {
                 cleanBitmap.recycle()
                 setOverlayPeekHidden(false)
                 isPeekInProgress = false
             }
     }, 150L)
 }
    private fun triggerDestinationIntelligence(
        evaluated: OfferResult,
        bitmap: Bitmap,
        visionText: Text,
        overlayNormBox: NormalizedBox?,
        forceRefresh: Boolean = false,
        thresholds: OfferThresholds
    ) {
        val signature = evaluated.offerSignature ?: return
        val existingState = destinationState
        val alreadyResolvedForOffer = existingState != null &&
            existingState.offerSignature == signature &&
            !existingState.isLoading &&
            existingState.destinations.any { it.classification != PropertyClassification.UNKNOWN }

        if (!forceRefresh && evaluated.orderCount <= 1 && alreadyResolvedForOffer) {
            return
        }

        val ocrContext = MapOcrExtractor.extract(
            visionText = visionText,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height,
            overlayBox = overlayNormBox
        )

        if (!forceRefresh && existingState?.offerSignature == signature && ocrContext.tappedAddresses.isEmpty()) {
            if (existingState.isLoading || (alreadyResolvedForOffer && !ocrContext.sawStorePopup)) {
                return
            }
        }

        val pins = MapPinDetector.detectPins(
            bitmap = bitmap,
            overlayBox = overlayNormBox,
            excludedTextBoxes = ocrContext.excludedBoxes,
            maxPins = (evaluated.orderCount + 1).coerceAtMost(4)
        )

        if (thresholds.autoTapPinEnabled &&
            ocrContext.tappedAddresses.isEmpty() &&
            !alreadyResolvedForOffer
        ) {
            val tappedAlready = maybeAutoTapDeliveryPin(
                signature = signature,
                pins = pins,
                overlayNormBox = overlayNormBox
            )
            if (tappedAlready) {
                if (existingState?.offerSignature != signature) {
                    destinationState = DestinationIntelligenceState(
                        offerSignature = signature,
                        evidenceKey = "$signature|autotap",
                        isLoading = true
                    )
                }
                return
            }
        }

        if (!forceRefresh && alreadyResolvedForOffer && ocrContext.tappedAddresses.isNotEmpty()) {
            val newHouseNumbers = ocrContext.tappedAddresses
                .map { it.text.substringBefore(" ").trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            val prevTappedText = existingState?.evidenceKey?.substringAfter("|")?.substringBefore("|") ?: ""
            val prevHouseNumbers = prevTappedText.split(",")
                .map { it.trim().substringBefore(" ").trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            if (newHouseNumbers.isNotEmpty() && prevHouseNumbers.containsAll(newHouseNumbers)) {
                return
            }
        }

        val tappedKey = ocrContext.tappedAddresses.joinToString(",") { it.text }
        val hasAiKey = thresholds.geminiApiKey.isNotBlank()
        val evidenceKey = "$signature|$tappedKey|$hasAiKey"
        if (!forceRefresh && existingState?.evidenceKey == evidenceKey) return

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

        destinationEngine.analyzeAsync(
            offerSignature = signature,
            evidenceKey = evidenceKey,
            orderCount = evaluated.orderCount,
            pins = pins,
            ocrContext = ocrContext,
            forceRefresh = forceRefresh,
            geminiApiKey = thresholds.geminiApiKey
        ) { resultState ->
            handler.post {
                if (!isServiceDestroyed && currentResult?.offerSignature == signature) {
                    destinationState = resultState
                }
            }
        }
    }

    private fun maybeAutoTapDeliveryPin(
        signature: String,
        pins: List<PinCandidate>,
        overlayNormBox: NormalizedBox?
    ): Boolean {
        val accessService = PinAutoTapAccessibilityService.instance ?: return false
        val now = System.currentTimeMillis()
        if (now - lastAutoTapTimeMs < AUTO_TAP_COOLDOWN_MS) return false

        val tappedList = tappedPinsByOffer.getOrPut(signature) { mutableListOf() }
        if (tappedList.size >= 2) return false

        val candidate = pins.firstOrNull { pin ->
            val inSafeMapZone = pin.normX in 0.08f..0.90f &&
                pin.normY in 0.08f..0.50f &&
                !(pin.normX > 0.68f && pin.normY < 0.14f)

            val overlapsOverlay = overlayNormBox != null &&
                pin.normX in (overlayNormBox.left - 0.03f)..(overlayNormBox.right + 0.03f) &&
                pin.normY in (overlayNormBox.top - 0.03f)..(overlayNormBox.bottom + 0.03f)

            val alreadyTried = tappedList.any { prev ->
                hypot(prev.normX - pin.normX, prev.normY - pin.normY) < 0.05f
            }

            inSafeMapZone && !overlapsOverlay && !alreadyTried
        } ?: return false

        tappedList += candidate
        lastAutoTapTimeMs = now
        val tapX = candidate.normX * screenWidth
        val tapY = candidate.normY * screenHeight
        accessService.tapAt(tapX, tapY)
        return true
    }

    private fun getOverlayNormalizedBox(): NormalizedBox? {
        val view = overlayView ?: return null
        if (!view.isAttachedToWindow || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
            return null
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return NormalizedBox(
            left = (loc[0].toFloat() / screenWidth).coerceIn(0f, 1f),
            top = (loc[1].toFloat() / screenHeight).coerceIn(0f, 1f),
            right = ((loc[0] + view.width).toFloat() / screenWidth).coerceIn(0f, 1f),
            bottom = ((loc[1] + view.height).toFloat() / screenHeight).coerceIn(0f, 1f)
        )
    }

    private fun maskStatusBarOnly(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val paint = Paint().apply {
            color = android.graphics.Color.BLACK
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height * 0.038f, paint)
    }

    private fun maskOverlayArea(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val paint = Paint().apply {
            color = android.graphics.Color.BLACK
            style = Paint.Style.FILL
        }

        canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height * 0.038f, paint)

        val view = overlayView ?: return
        if (!view.isAttachedToWindow || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return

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
        handler.removeCallbacksAndMessages(null)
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
    onToggleAutoScan: () -> Unit,
    onManualScan: () -> Unit,
    onResumeCapture: () -> Unit,
    onHideBanner: () -> Unit,
    onShowBanner: () -> Unit,
    onStopService: () -> Unit,
    onDrag: (Float, Float) -> Unit
) {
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

    Surface(
        modifier = dragModifier
            .widthIn(min = 300.dp, max = 360.dp)
            .padding(horizontal = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = bannerColor,
        shadowElevation = 10.dp
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = bannerTitle,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold
                )
                TextButton(onClick = onHideBanner) {
                    Text("Hide", color = Color.White)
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
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricItem("Payout", result.formattedPayout())
                    MetricItem("Distance", result.formattedMiles())
                    MetricItem("Time", result.formattedMinutes())
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricItem("$/Mile", result.formattedDollarsPerMile())
                    MetricItem("$/Hour", result.formattedDollarsPerHour())
                }
                if (result.failedThresholds.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0x44000000), RoundedCornerShape(8.dp))
                            .padding(8.dp)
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
                    Spacer(modifier = Modifier.height(8.dp))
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

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isProjectionActive) {
                    Button(
                        onClick = onResumeCapture,
                        modifier = Modifier.weight(2f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x55FFFFFF))
                    ) {
                        Text("Resume Scan", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onManualScan,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x33FFFFFF))
                    ) {
                        Text("Scan Now", color = Color.White)
                    }
                    Button(
                        onClick = onToggleAutoScan,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x33FFFFFF))
                    ) {
                        Text(if (autoScanEnabled) "Auto: ON" else "Auto: OFF", color = Color.White)
                    }
                }
                Button(
                    onClick = onStopService,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0x55000000))
                ) {
                    Text("Exit", color = Color.White)
                }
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
                            .height(92.dp)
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
