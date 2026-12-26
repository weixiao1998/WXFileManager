package dev.weixiao.wxfilemanager.ui.viewer

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class ZoomableImageViewTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var view: ZoomableImageView
    private lateinit var initialBounds: RectF
    private var layoutScale = 1f

    @Before
    fun createView() {
        val context = instrumentation.targetContext
        layoutScale = context.resources.displayMetrics.density / 1.5f
        val viewWidth = (1000f * layoutScale).roundToInt()
        val viewHeight = (500f * layoutScale).roundToInt()
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply {
            density = context.resources.displayMetrics.densityDpi
            eraseColor(Color.rgb(200, 80, 80))
        }
        instrumentation.runOnMainSync {
            view = ZoomableImageView(context)
            view.setImageDrawable(BitmapDrawable(context.resources, bitmap))
            view.measure(
                View.MeasureSpec.makeMeasureSpec(viewWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(viewHeight, View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, viewWidth, viewHeight)
        }
        initialBounds = imageBounds()
    }

    @Test
    fun pinchOutZoomsAndPinchInRestoresFit() {
        assertClose(view.height.toFloat(), initialBounds.width(), "initial width")
        assertClose(view.height / 2f, initialBounds.left, "initial left")

        dispatchPinch(
            start0 = PointF(450f * layoutScale, 250f * layoutScale),
            start1 = PointF(550f * layoutScale, 250f * layoutScale),
            end0 = PointF(260f * layoutScale, 250f * layoutScale),
            end1 = PointF(740f * layoutScale, 250f * layoutScale)
        )

        val zoomedBounds = imageBounds()
        assertTrue(
            "Pinch out should enlarge the image (width=${zoomedBounds.width()})",
            zoomedBounds.width() > initialBounds.width() * 1.4f
        )

        dispatchPinch(
            start0 = PointF(50f * layoutScale, 250f * layoutScale),
            start1 = PointF(950f * layoutScale, 250f * layoutScale),
            end0 = PointF(320f * layoutScale, 250f * layoutScale),
            end1 = PointF(680f * layoutScale, 250f * layoutScale)
        )

        val restoredBounds = imageBounds()
        assertClose(initialBounds.width(), restoredBounds.width(), "restored width")
        assertClose(initialBounds.left, restoredBounds.left, "restored left")
        assertClose(initialBounds.centerY(), restoredBounds.centerY(), "restored centerY")
    }

    @Test
    fun doubleTapTogglesZoom() {
        doubleTap(view.width / 2f, view.height / 2f)

        val zoomedBounds = imageBounds()
        assertTrue(
            "Double tap should enlarge the image (width=${zoomedBounds.width()})",
            zoomedBounds.width() > initialBounds.width() * 2f
        )
        assertTrue(
            "Zoomed image should cover the full view width",
            zoomedBounds.left <= 0f && zoomedBounds.right >= view.width
        )

        doubleTap(view.width / 2f, view.height / 2f)

        val restoredBounds = imageBounds()
        assertClose(initialBounds.width(), restoredBounds.width(), "restored width")
        assertClose(initialBounds.left, restoredBounds.left, "restored left")
        assertClose(initialBounds.centerY(), restoredBounds.centerY(), "restored centerY")
    }

    @Test
    fun draggingZoomedImagePansWithinViewBounds() {
        doubleTap(view.width / 2f, view.height / 2f)
        val beforePan = imageBounds()
        val start = SystemClock.uptimeMillis()
        val centerY = 250f * layoutScale

        dispatch(
            touch(start, start, MotionEvent.ACTION_DOWN, 0 to PointF(700f * layoutScale, centerY)),
            touch(start, start + 20, MotionEvent.ACTION_MOVE, 0 to PointF(650f * layoutScale, centerY)),
            touch(start, start + 40, MotionEvent.ACTION_MOVE, 0 to PointF(500f * layoutScale, centerY)),
            touch(start, start + 60, MotionEvent.ACTION_MOVE, 0 to PointF(380f * layoutScale, centerY)),
            touch(start, start + 80, MotionEvent.ACTION_UP, 0 to PointF(380f * layoutScale, centerY))
        )

        val afterPan = imageBounds()
        assertTrue(
            "Dragging left should move the zoomed image left",
            afterPan.left < beforePan.left
        )
        assertTrue(
            "Panned image should still cover the view width",
            afterPan.left <= 0f && afterPan.right >= view.width
        )
        assertClose(view.width.toFloat(), afterPan.right, "right edge after pan")
    }

    private fun imageBounds(): RectF {
        var bounds: RectF? = null
        instrumentation.runOnMainSync {
            val drawable = view.drawable ?: error("Test image has no drawable")
            bounds = RectF(
                0f,
                0f,
                drawable.intrinsicWidth.toFloat(),
                drawable.intrinsicHeight.toFloat()
            ).also { view.imageMatrix.mapRect(it) }
        }
        return bounds ?: error("Failed to read image bounds")
    }

    private fun doubleTap(x: Float, y: Float) {
        val start = SystemClock.uptimeMillis()
        dispatch(
            touch(start, start, MotionEvent.ACTION_DOWN, 0 to PointF(x, y)),
            touch(start, start + 30, MotionEvent.ACTION_UP, 0 to PointF(x, y)),
            touch(start + 100, start + 100, MotionEvent.ACTION_DOWN, 0 to PointF(x, y)),
            touch(start + 100, start + 130, MotionEvent.ACTION_UP, 0 to PointF(x, y))
        )
        SystemClock.sleep(350)
        instrumentation.waitForIdleSync()
    }

    private fun dispatchPinch(
        start0: PointF,
        start1: PointF,
        end0: PointF,
        end1: PointF
    ) {
        val start = SystemClock.uptimeMillis()
        val middle0 = PointF(
            start0.x + (end0.x - start0.x) * 0.5f,
            start0.y + (end0.y - start0.y) * 0.5f
        )
        val middle1 = PointF(
            start1.x + (end1.x - start1.x) * 0.5f,
            start1.y + (end1.y - start1.y) * 0.5f
        )
        val pointerDownAction = MotionEvent.ACTION_POINTER_DOWN or
            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUpAction = MotionEvent.ACTION_POINTER_UP or
            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

        dispatch(
            touch(start, start, MotionEvent.ACTION_DOWN, 0 to start0),
            touch(start, start + 10, pointerDownAction, 0 to start0, 1 to start1),
            touch(start, start + 20, MotionEvent.ACTION_MOVE, 0 to middle0, 1 to middle1),
            touch(start, start + 40, MotionEvent.ACTION_MOVE, 0 to end0, 1 to end1),
            touch(start, start + 60, pointerUpAction, 0 to end0, 1 to end1),
            touch(start, start + 70, MotionEvent.ACTION_UP, 0 to end0)
        )
        SystemClock.sleep(100)
    }

    private fun dispatch(vararg events: MotionEvent) {
        instrumentation.runOnMainSync {
            events.forEach {
                view.dispatchTouchEvent(it)
                it.recycle()
            }
        }
    }

    private fun touch(
        downTime: Long,
        eventTime: Long,
        action: Int,
        vararg points: Pair<Int, PointF>
    ): MotionEvent {
        val properties = Array(points.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = points[index].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = Array(points.size) { index ->
            MotionEvent.PointerCoords().apply {
                x = points[index].second.x
                y = points[index].second.y
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            points.size,
            properties,
            coordinates,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun assertClose(expected: Float, actual: Float, label: String) {
        assertEquals(label, expected, actual, 1f)
    }
}
