package dev.weixiao.wxfilemanager.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import dev.weixiao.wxfilemanager.utils.ImageDecodePolicy

/**
 * 支持双指缩放、双击切换缩放和放大后的单指拖动的图片控件。
 *
 * 缩放后的手势会阻断 ViewPager2 拦截，避免拖动图片时误翻页；
 * 图片恢复为适应屏幕大小后，横向滑动继续由 ViewPager2 处理。
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val baseMatrix = Matrix()
    private val currentMatrix = Matrix()
    private val imageRect = RectF()

    private var zoomScale = MIN_SCALE
    private var hasBaseMatrix = false
    private var initialized = false
    private var zoomAnimator: ValueAnimator? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!hasBaseMatrix) return false
                cancelZoomAnimation()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleBy(detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (e2.pointerCount > 1 || scaleDetector.isInProgress) return false
                return panBy(-distanceX, -distanceY)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!hasBaseMatrix || scaleDetector.isInProgress) return false
                if (zoomScale > MIN_SCALE) {
                    animateMatrix(baseMatrix, MIN_SCALE)
                } else {
                    val targetMatrix = Matrix(baseMatrix)
                    targetMatrix.postScale(
                        ImageDecodePolicy.TARGET_ZOOM_SCALE,
                        ImageDecodePolicy.TARGET_ZOOM_SCALE,
                        e.x,
                        e.y
                    )
                    constrainMatrix(targetMatrix)
                    animateMatrix(targetMatrix, ImageDecodePolicy.TARGET_ZOOM_SCALE)
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean = performClick()
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        initialized = true
        isClickable = true
        rebuildBaseMatrix()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        // ImageView 的父类构造函数会回调这里，此时子类字段尚未初始化。
        if (!initialized) return
        cancelZoomAnimation()
        rebuildBaseMatrix()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized || (w == oldw && h == oldh)) return
        cancelZoomAnimation()
        rebuildBaseMatrix()
    }

    override fun onDetachedFromWindow() {
        cancelZoomAnimation()
        super.onDetachedFromWindow()
    }

    /** 恢复为适应控件大小并居中的初始状态。 */
    fun resetZoom() {
        cancelZoomAnimation()
        rebuildBaseMatrix()
    }

    override fun performClick(): Boolean = super.performClick()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!hasBaseMatrix) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelZoomAnimation()
                parent?.requestDisallowInterceptTouchEvent(zoomScale > MIN_SCALE)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelZoomAnimation()
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                parent?.requestDisallowInterceptTouchEvent(zoomScale > MIN_SCALE)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && zoomScale <= MIN_SCALE) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        if (scaleDetector.isInProgress) {
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return true
    }

    private fun rebuildBaseMatrix() {
        hasBaseMatrix = false
        zoomScale = MIN_SCALE
        val drawable = drawable
        val drawableWidth = drawable?.intrinsicWidth ?: 0
        val drawableHeight = drawable?.intrinsicHeight ?: 0
        if (drawable == null || drawableWidth <= 0 || drawableHeight <= 0 ||
            width <= 0 || height <= 0
        ) {
            currentMatrix.reset()
            setImageMatrix(currentMatrix)
            return
        }

        val baseScale = minOf(
            width.toFloat() / drawableWidth,
            height.toFloat() / drawableHeight
        )
        baseMatrix.reset()
        baseMatrix.postScale(baseScale, baseScale)
        baseMatrix.postTranslate(
            (width - drawableWidth * baseScale) / 2f,
            (height - drawableHeight * baseScale) / 2f
        )

        hasBaseMatrix = true
        currentMatrix.set(baseMatrix)
        setImageMatrix(currentMatrix)
    }

    private fun scaleBy(factor: Float, focusX: Float, focusY: Float) {
        if (!hasBaseMatrix) return

        val targetScale = (zoomScale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        if (targetScale == zoomScale) return

        val appliedFactor = targetScale / zoomScale
        currentMatrix.postScale(appliedFactor, appliedFactor, focusX, focusY)
        zoomScale = targetScale
        if (targetScale == MIN_SCALE) {
            currentMatrix.set(baseMatrix)
        } else {
            constrainMatrix(currentMatrix)
        }
        setImageMatrix(currentMatrix)
    }

    private fun panBy(dx: Float, dy: Float): Boolean {
        if (!hasBaseMatrix || zoomScale <= MIN_SCALE) return false
        cancelZoomAnimation()
        currentMatrix.postTranslate(dx, dy)
        constrainMatrix(currentMatrix)
        setImageMatrix(currentMatrix)
        return true
    }

    private fun constrainMatrix(matrix: Matrix) {
        val drawable = drawable ?: return
        val drawableWidth = drawable.intrinsicWidth
        val drawableHeight = drawable.intrinsicHeight
        if (drawableWidth <= 0 || drawableHeight <= 0 || width <= 0 || height <= 0) return

        imageRect.set(0f, 0f, drawableWidth.toFloat(), drawableHeight.toFloat())
        matrix.mapRect(imageRect)

        val dx = when {
            imageRect.width() <= width -> width / 2f - imageRect.centerX()
            imageRect.left > 0f -> -imageRect.left
            imageRect.right < width -> width - imageRect.right
            else -> 0f
        }
        val dy = when {
            imageRect.height() <= height -> height / 2f - imageRect.centerY()
            imageRect.top > 0f -> -imageRect.top
            imageRect.bottom < height -> height - imageRect.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) {
            matrix.postTranslate(dx, dy)
        }
    }

    private fun animateMatrix(targetMatrix: Matrix, targetScale: Float) {
        cancelZoomAnimation()

        val startMatrix = Matrix(currentMatrix)
        val endMatrix = Matrix(targetMatrix)
        val startScale = zoomScale
        val startValues = FloatArray(9).also(startMatrix::getValues)
        val endValues = FloatArray(9).also(endMatrix::getValues)
        val interpolatedValues = FloatArray(9)

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ZOOM_ANIMATION_DURATION
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                val fraction = animation.animatedValue as Float
                for (index in interpolatedValues.indices) {
                    interpolatedValues[index] =
                        startValues[index] + (endValues[index] - startValues[index]) * fraction
                }
                currentMatrix.setValues(interpolatedValues)
                zoomScale = startScale + (targetScale - startScale) * fraction
                constrainMatrix(currentMatrix)
                setImageMatrix(currentMatrix)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (zoomAnimator !== animation) return
                    zoomAnimator = null
                    currentMatrix.set(endMatrix)
                    zoomScale = targetScale
                    setImageMatrix(currentMatrix)
                }
            })
        }
        zoomAnimator = animator
        animator.start()
    }

    private fun cancelZoomAnimation() {
        val animator = zoomAnimator ?: return
        zoomAnimator = null
        animator.removeAllUpdateListeners()
        animator.removeAllListeners()
        animator.cancel()
    }

    private companion object {
        private const val MIN_SCALE = 1f
        private const val MAX_SCALE = 5f
        private const val ZOOM_ANIMATION_DURATION = 200L
    }
}
