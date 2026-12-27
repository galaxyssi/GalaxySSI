package com.galaxyssi.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.GestureDetector
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.min

// A letterboxed desktop can move within its margins; an oversized one stops at its edges.
internal fun desktopPanLimit(viewport: Int, fitted: Float, zoom: Float): Float {
    if (zoom <= 1f) return 0f
    val overflow = fitted * zoom - viewport
    return if (overflow >= 0f) overflow / 2f else min(-overflow, viewport * (zoom - 1f)) / 2f
}

class DesktopRemoteScreenView(context: Context) : FrameLayout(context) {
    private val imageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private var video: View? = null
    private var videoSize: Pair<Int, Int>? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var zoomScale = MIN_ZOOM
    private var contentTranslationX = 0f
    private var contentTranslationY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var panning = false
    private var scaledDuringGesture = false

    var onImageTap: ((xRatio: Float, yRatio: Float) -> Unit)? = null
    var onImageDoubleTap: ((Float, Float) -> Unit)? = null
    var onImageLongPress: ((Float, Float) -> Unit)? = null
    var onRemoteScroll: ((Float, Float, Int) -> Unit)? = null
    private val wheel = DesktopWheelGesture(touchSlop, maxOf(touchSlop, 32f * resources.displayMetrics.density))
    private var anchor: Pair<Float, Float>? = null
    private var scrollDistance = 0f
    private var multiX = 0f
    private var multiY = 0f
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            imagePoint(e.x, e.y)?.let { (x, y) -> performClick(); onImageTap?.invoke(x, y) }
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            imagePoint(e.x, e.y)?.let { (x, y) -> (onImageDoubleTap ?: onImageTap)?.invoke(x, y) }
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            anchor = null
            imagePoint(e.x, e.y)?.let { (x, y) ->
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onImageLongPress?.invoke(x, y)
            }
        }
    })

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaledDuringGesture = true
                parent?.requestDisallowInterceptTouchEvent(true)
                return videoSize != null || imageView.drawable != null
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val previousScale = zoomScale
                val nextScale = (previousScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                if (nextScale == previousScale) return true

                val ratio = nextScale / previousScale
                val centerX = width / 2f
                val centerY = height / 2f
                contentTranslationX = detector.focusX - centerX -
                    ratio * (detector.focusX - centerX - contentTranslationX)
                contentTranslationY = detector.focusY - centerY -
                    ratio * (detector.focusY - centerY - contentTranslationY)
                zoomScale = nextScale
                applyTransform()
                return true
            }
        }
    )

    init {
        clipChildren = true
        clipToPadding = true
        isClickable = true
        addView(
            imageView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    // The WebView is only a video sink. Never forward taps or keystrokes to its DOM.
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = video != null || super.onInterceptTouchEvent(ev)

    internal fun attachVideo(view: View) {
        check(video == null)
        video = view
        addView(view, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    internal fun showVideo(size: Pair<Int, Int>) {
        videoSize = size
        imageView.setImageDrawable(null)
        imageView.visibility = View.INVISIBLE
        applyTransform()
    }

    internal fun detachVideo(view: View) {
        if (video !== view) return
        videoSize = null
        video = null
        removeView(view)
        imageView.visibility = View.VISIBLE
        applyTransform()
    }

    fun setScreenshot(bitmap: Bitmap) {
        setScreenshot(bitmap, preserveTransform = false)
    }

    fun setScreenshot(bitmap: Bitmap, preserveTransform: Boolean) {
        imageView.setImageBitmap(bitmap)
        if (preserveTransform) {
            applyTransform()
        } else {
            resetTransform()
        }
    }

    fun setScreenContentDescription(description: CharSequence) {
        contentDescription = description
        imageView.contentDescription = description
    }

    fun clearScreenshot() { imageView.setImageDrawable(null); resetTransform() }

    fun revealImagePoint(xRatio: Float, yRatio: Float) {
        val bounds = fittedImageBounds() ?: return
        contentTranslationX = -(bounds.left + bounds.width() * xRatio - width / 2f) * zoomScale
        contentTranslationY = -(bounds.top + bounds.height() * yRatio - height / 2f) * zoomScale
        applyTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    fun resetTransform() {
        zoomScale = MIN_ZOOM
        contentTranslationX = 0f
        contentTranslationY = 0f
        applyTransform()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                panning = false
                scaledDuringGesture = false
                wheel.reset()
                anchor = imagePoint(event.x, event.y)
                scrollDistance = 0f
                if (zoomScale > MIN_ZOOM) parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                scaledDuringGesture = true
                multiX = (event.getX(0) + event.getX(1)) / 2
                multiY = (event.getY(0) + event.getY(1)) / 2
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 2) {
                    val x = (event.getX(0) + event.getX(1)) / 2
                    val y = (event.getY(0) + event.getY(1)) / 2
                    if (zoomScale > MIN_ZOOM) {
                        contentTranslationX += x - multiX
                        contentTranslationY += y - multiY
                        applyTransform()
                    } else if (!scaleDetector.isInProgress) {
                        scrollDistance += y - multiY
                        if (abs(scrollDistance) > touchSlop * 3) {
                            anchor?.let { onRemoteScroll?.invoke(it.first, it.second, if (scrollDistance > 0) 120 else -120) }
                            scrollDistance = 0f
                        }
                    }
                    multiX = x
                    multiY = y
                } else if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    // Panning is local even when the remote wheel callback is installed.
                    if (zoomScale > MIN_ZOOM) {
                        if (!panning && !scaledDuringGesture && dx * dx + dy * dy <= touchSlop * touchSlop) return true
                        panning = true
                        contentTranslationX += event.x - lastX
                        contentTranslationY += event.y - lastY
                        lastX = event.x
                        lastY = event.y
                        applyTransform()
                    } else if (!scaledDuringGesture && onRemoteScroll != null) {
                        val delta = wheel.move(dx, dy)
                        if (delta != 0) anchor?.let { onRemoteScroll?.invoke(it.first, it.second, delta) }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val remainingIndex = if (event.actionIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastX = event.getX(remainingIndex)
                    lastY = event.getY(remainingIndex)
                }
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }

            MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyTransform() {
        clampTranslation()
        val target = if (videoSize != null) video ?: imageView else imageView
        target.pivotX = width / 2f
        target.pivotY = height / 2f
        target.scaleX = zoomScale
        target.scaleY = zoomScale
        target.translationX = contentTranslationX
        target.translationY = contentTranslationY
    }

    private fun clampTranslation() {
        val bounds = fittedImageBounds() ?: run {
            contentTranslationX = 0f
            contentTranslationY = 0f
            return
        }
        val maxX = desktopPanLimit(width, bounds.width(), zoomScale)
        val maxY = desktopPanLimit(height, bounds.height(), zoomScale)
        contentTranslationX = contentTranslationX.coerceIn(-maxX, maxX)
        contentTranslationY = contentTranslationY.coerceIn(-maxY, maxY)
    }

    private fun imagePoint(x: Float, y: Float): Pair<Float, Float>? {
        val bounds = fittedImageBounds() ?: return null
        val centerX = width / 2f
        val centerY = height / 2f
        val unscaledX = (x - centerX - contentTranslationX) / zoomScale + centerX
        val unscaledY = (y - centerY - contentTranslationY) / zoomScale + centerY
        if (!bounds.contains(unscaledX, unscaledY)) return null
        return ((unscaledX - bounds.left) / bounds.width()).coerceIn(0f, 1f) to
            ((unscaledY - bounds.top) / bounds.height()).coerceIn(0f, 1f)
    }

    private fun fittedImageBounds(): RectF? {
        val w = videoSize?.first ?: imageView.drawable?.intrinsicWidth ?: return null
        val h = videoSize?.second ?: imageView.drawable?.intrinsicHeight ?: return null
        if (width <= 0 || height <= 0 || w <= 0 || h <= 0) return null
        val fitScale = min(width.toFloat() / w, height.toFloat() / h)
        val fittedWidth = w * fitScale
        val fittedHeight = h * fitScale
        val left = (width - fittedWidth) / 2f
        val top = (height - fittedHeight) / 2f
        return RectF(left, top, left + fittedWidth, top + fittedHeight)
    }

    private companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 5f
    }
}
