package com.shxzhy.cast.rtc

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.shxzhy.cast.data.QualityPreset
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import kotlin.math.roundToInt

// 复用同一个 MediaProjection 与 VirtualDisplay 实例，支持热切换画面源、静态补帧与动态分辨率调整
class ReusableScreenCapturer(private val mediaProjection: MediaProjection, private val densityDpi: Int) :
    VideoCapturer {

    @Volatile
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = DEFAULT_CAPTURE_WIDTH
    private var height = DEFAULT_CAPTURE_HEIGHT

    @Volatile
    private var capturing = false

    @Volatile
    private var released = false

    private var hasRealFrame = false
    private var lastRawSurfaceTimestampNs = Long.MIN_VALUE
    private var lastRealFrameTimestampNs = 0L
    private var lastRealFrameMonoNs = 0L
    private var lastDeliveredTimestampNs = 0L
    private var lastRealFrameUptimeMs = 0L
    private var staticRefreshStep = 0
    private var refreshScheduled = false
    private var forcedFramePending = false

    private val refreshRunnable = Runnable {
        refreshScheduled = false
        val helper = surfaceTextureHelper
        if (!canRefreshFrame() || !isHelperAlive(helper)) {
            return@Runnable
        }
        val activeHelper = helper ?: return@Runnable
        val nowUptimeMs = SystemClock.uptimeMillis()
        val targetOffsetMs = nextRefreshOffsetMs(staticRefreshStep)
        val elapsedMs = nowUptimeMs - lastRealFrameUptimeMs
        if (elapsedMs < targetOffsetMs) {
            scheduleRefreshLocked(activeHelper, targetOffsetMs - elapsedMs)
            return@Runnable
        }
        if (!activeHelper.isTextureInUse) {
            forcedFramePending = true
            activeHelper.forceFrame()
        }
        staticRefreshStep += 1
        val nextDelayMs = (nextRefreshOffsetMs(staticRefreshStep) - elapsedMs)
            .coerceAtLeast(MIN_REFRESH_RETRY_MS)
        scheduleRefreshLocked(activeHelper, nextDelayMs)
    }

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver,
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        val helper = surfaceTextureHelper
        val observer = capturerObserver
        if (released || observer == null || !isHelperAlive(helper)) {
            return
        }
        val activeHelper = helper ?: return
        this.width = alignEven(width).coerceAtLeast(MIN_CAPTURE_EDGE)
        this.height = alignEven(height).coerceAtLeast(MIN_CAPTURE_EDGE)
        capturing = true

        ThreadUtils.invokeAtFrontUninterruptibly(activeHelper.handler) {
            cancelRefreshLocked(activeHelper)
            resetFrameTrackingLocked()
            applyVirtualDisplaySize(activeHelper)
            observer.onCapturerStarted(true)
            activeHelper.startListening { frame ->
                handleCapturedFrame(frame, activeHelper, observer)
            }
        }
    }

    // 链路重连或编码回退后主动补推最近画面，避免静态屏下编码器无输入而阻塞关键帧响应
    fun requestRefreshFrame() {
        val helper = surfaceTextureHelper
        if (released || !capturing || !isHelperAlive(helper)) return
        val activeHelper = helper ?: return
        activeHelper.handler.post {
            if (!canRefreshFrame() || activeHelper.isTextureInUse) {
                return@post
            }
            forcedFramePending = true
            activeHelper.forceFrame()
        }
    }

    private fun canRefreshFrame(): Boolean = capturing && !released && hasRealFrame

    private fun handleCapturedFrame(frame: VideoFrame, helper: SurfaceTextureHelper, observer: CapturerObserver) {
        val rawTimestampNs = frame.timestampNs
        val nowMonoNs = System.nanoTime()
        val isRepeated = hasRealFrame &&
            rawTimestampNs == lastRawSurfaceTimestampNs &&
            (rawTimestampNs != 0L || forcedFramePending)
        forcedFramePending = false

        val deliveredTimestampNs = if (isRepeated) {
            val elapsedNs = (nowMonoNs - lastRealFrameMonoNs).coerceAtLeast(MIN_FRAME_STEP_NS)
            maxOf(lastRealFrameTimestampNs + elapsedNs, lastDeliveredTimestampNs + MIN_FRAME_STEP_NS)
        } else {
            hasRealFrame = true
            lastRawSurfaceTimestampNs = rawTimestampNs
            lastRealFrameTimestampNs = rawTimestampNs
            lastRealFrameMonoNs = nowMonoNs
            lastRealFrameUptimeMs = SystemClock.uptimeMillis()
            staticRefreshStep = 0
            if (!refreshScheduled) {
                scheduleRefreshLocked(helper, POST_CHANGE_REFRESH_OFFSETS_MS[0])
            }
            if (lastDeliveredTimestampNs == 0L) {
                rawTimestampNs
            } else {
                maxOf(rawTimestampNs, lastDeliveredTimestampNs + MIN_FRAME_STEP_NS)
            }
        }
        lastDeliveredTimestampNs = deliveredTimestampNs

        val outgoing = if (deliveredTimestampNs == rawTimestampNs) {
            frame
        } else {
            VideoFrame(frame.buffer, frame.rotation, deliveredTimestampNs)
        }
        observer.onFrameCaptured(outgoing)
    }

    private fun scheduleRefreshLocked(helper: SurfaceTextureHelper, delayMs: Long) {
        refreshScheduled = true
        helper.handler.postDelayed(refreshRunnable, delayMs)
    }

    private fun cancelRefreshLocked(helper: SurfaceTextureHelper) {
        helper.handler.removeCallbacks(refreshRunnable)
        refreshScheduled = false
        forcedFramePending = false
    }

    private fun resetFrameTrackingLocked() {
        hasRealFrame = false
        lastRawSurfaceTimestampNs = Long.MIN_VALUE
        lastRealFrameTimestampNs = 0L
        lastRealFrameMonoNs = 0L
        lastDeliveredTimestampNs = 0L
        lastRealFrameUptimeMs = 0L
        staticRefreshStep = 0
    }

    private fun isHelperAlive(helper: SurfaceTextureHelper?): Boolean =
        helper != null && helper.handler.looper.thread.isAlive

    override fun stopCapture() {
        capturing = false
        val helper = surfaceTextureHelper ?: return
        if (!helper.handler.looper.thread.isAlive) {
            refreshScheduled = false
            forcedFramePending = false
            runCatching { virtualDisplay?.surface = null }
            runCatching { surface?.release() }
            surface = null
            return
        }
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            cancelRefreshLocked(helper)
            resetFrameTrackingLocked()
            helper.stopListening()
            capturerObserver?.onCapturerStopped()
            virtualDisplay?.surface = null
            surface?.release()
            surface = null
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (released || !capturing) return
        val nextWidth = alignEven(width).coerceAtLeast(MIN_CAPTURE_EDGE)
        val nextHeight = alignEven(height).coerceAtLeast(MIN_CAPTURE_EDGE)
        if (nextWidth == this.width && nextHeight == this.height) return
        this.width = nextWidth
        this.height = nextHeight
        val helper = surfaceTextureHelper ?: return
        if (!helper.handler.looper.thread.isAlive) return
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            applyVirtualDisplaySize(helper)
        }
    }

    // API 31+ 复用 VirtualDisplay 并重绑新 Surface，旧系统重建以避免缩放变换错位
    private fun applyVirtualDisplaySize(helper: SurfaceTextureHelper) {
        val prevSurface = surface
        val dpi = densityDpi.coerceAtLeast(MIN_DENSITY_DPI)
        helper.setTextureSize(width, height)
        val nextSurface = Surface(helper.surfaceTexture)
        surface = nextSurface

        val existing = virtualDisplay
        if (existing != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            existing.resize(width, height, dpi)
            existing.surface = nextSurface
        } else {
            existing?.release()
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "CastScreenVirtualDisplay",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                nextSurface,
                null,
                null,
            )
        }
        prevSurface?.release()
    }

    // 仅解绑 Surface，保留 VirtualDisplay 与 MediaProjection 供热切换复用
    override fun dispose() {
        runCatching { stopCapture() }
        surfaceTextureHelper = null
        capturerObserver = null
    }

    override fun isScreencast(): Boolean = true

    fun releaseProjection() {
        if (released) return
        released = true
        capturing = false
        try {
            runCatching { stopCapture() }
        } finally {
            surfaceTextureHelper = null
            capturerObserver = null
            runCatching { virtualDisplay?.surface = null }
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { surface?.release() }
            surface = null
            runCatching { mediaProjection.stop() }
        }
    }

    companion object {
        private const val DEFAULT_CAPTURE_WIDTH = 1280
        private const val DEFAULT_CAPTURE_HEIGHT = 720
        private const val MIN_CAPTURE_EDGE = 240
        private const val MIN_DENSITY_DPI = 160
        private const val STATIC_KEEPALIVE_INTERVAL_MS = 2000L
        private const val MIN_REFRESH_RETRY_MS = 100L
        private const val MIN_FRAME_STEP_NS = 1_000_000L
        private val POST_CHANGE_REFRESH_OFFSETS_MS = longArrayOf(300L, 700L, 1200L, 2000L)

        private fun nextRefreshOffsetMs(step: Int): Long {
            val burstCount = POST_CHANGE_REFRESH_OFFSETS_MS.size
            if (step < burstCount) {
                return POST_CHANGE_REFRESH_OFFSETS_MS[step]
            }
            val lastBurst = POST_CHANGE_REFRESH_OFFSETS_MS[burstCount - 1]
            return lastBurst + (step - burstCount + 1).toLong() * STATIC_KEEPALIVE_INTERVAL_MS
        }

        // 按屏幕或单应用真实宽高比等比缩放到画质档位上限内，避免补黑边或向上插值放大
        internal fun computeCaptureSize(sourceWidth: Int, sourceHeight: Int, preset: QualityPreset): Pair<Int, Int> {
            val safeSourceW = sourceWidth.coerceAtLeast(1)
            val safeSourceH = sourceHeight.coerceAtLeast(1)
            val longCap = maxOf(preset.width, preset.height)
            val shortCap = minOf(preset.width, preset.height)
            val isPortrait = safeSourceH > safeSourceW
            val maxW = if (isPortrait) shortCap else longCap
            val maxH = if (isPortrait) longCap else shortCap
            val scale = minOf(
                1.0,
                maxW.toDouble() / safeSourceW.toDouble(),
                maxH.toDouble() / safeSourceH.toDouble(),
            )
            val width = alignEven((safeSourceW * scale).roundToInt()).coerceAtLeast(MIN_CAPTURE_EDGE)
            val height = alignEven((safeSourceH * scale).roundToInt()).coerceAtLeast(MIN_CAPTURE_EDGE)
            return width to height
        }

        // 读取主屏当前旋转方向下的真实像素尺寸（包含状态栏与导航栏）
        internal fun readDefaultDisplayMetrics(context: Context): Triple<Int, Int, Int>? {
            val displayManager = context.getSystemService(DisplayManager::class.java)
            val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val mode = display.mode
                val physW = mode.physicalWidth
                val physH = mode.physicalHeight
                if (physW > 0 && physH > 0) {
                    val rotation = display.rotation
                    val rotated = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                    return if (rotated) Triple(physH, physW, rotation) else Triple(physW, physH, rotation)
                }
            }
            val metrics = context.resources.displayMetrics
            return if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                Triple(metrics.widthPixels, metrics.heightPixels, Surface.ROTATION_0)
            } else {
                null
            }
        }

        private fun alignEven(value: Int): Int = value and 1.inv()
    }
}
