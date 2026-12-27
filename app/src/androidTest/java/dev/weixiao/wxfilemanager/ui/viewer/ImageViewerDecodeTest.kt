package dev.weixiao.wxfilemanager.ui.viewer

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.ImageDecodePolicy
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

@RunWith(AndroidJUnit4::class)
class ImageViewerDecodeTest {

    @Test
    fun largeImageIsDecodedAtHighResolution() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val imageFile = File(context.cacheDir, "wx_decode_test.jpg")
        createTestImage(imageFile, SOURCE_EDGE)

        val fileModel = FileModel(
            name = imageFile.name,
            path = imageFile.absolutePath,
            isDirectory = false,
            size = imageFile.length(),
            lastModified = imageFile.lastModified(),
            mimeType = "image/jpeg"
        )
        val intent = Intent(context, ImageViewerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putParcelableArrayListExtra("imageList", arrayListOf(fileModel))
            putExtra("position", 0)
        }

        val activity = instrumentation.startActivitySync(intent) as ImageViewerActivity
        try {
            val metrics = activity.resources.displayMetrics
            val expectedBox = ImageDecodePolicy.calculate(
                viewportWidth = metrics.widthPixels,
                viewportHeight = metrics.heightPixels,
                maxMemoryBytes = Runtime.getRuntime().maxMemory()
            )
            val expectedEdge = min(min(expectedBox.width, expectedBox.height), SOURCE_EDGE)
            val bitmap = awaitDecodedBitmap(instrumentation, activity, expectedEdge)

            assertTrue(
                "Expected high-resolution bitmap near ${expectedEdge}px, was ${bitmap.width}px",
                bitmap.width >= expectedEdge * 0.97f
            )
            assertTrue(
                "Decoded bitmap should exceed the viewport (${bitmap.width}px)",
                bitmap.width > min(metrics.widthPixels, metrics.heightPixels)
            )
        } finally {
            activity.finish()
            instrumentation.waitForIdleSync()
            imageFile.delete()
        }
    }

    private fun awaitDecodedBitmap(
        instrumentation: android.app.Instrumentation,
        activity: ImageViewerActivity,
        minimumWidth: Int
    ): Bitmap {
        val deadline = SystemClock.uptimeMillis() + DECODE_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            var bitmap: Bitmap? = null
            instrumentation.runOnMainSync {
                val drawable = activity.findViewById<ZoomableImageView>(R.id.image_view)?.drawable
                bitmap = (drawable as? BitmapDrawable)?.bitmap
            }
            val current = bitmap
            if (current != null && current.width >= minimumWidth * 0.97f) {
                return current
            }
            SystemClock.sleep(50)
        }
        throw AssertionError("Timed out waiting for decoded image (minimum width=$minimumWidth)")
    }

    private fun createTestImage(file: File, edge: Int) {
        val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            strokeWidth = 2f
        }
        for (position in 0..edge step 32) {
            canvas.drawLine(position.toFloat(), 0f, position.toFloat(), edge.toFloat(), paint)
            canvas.drawLine(0f, position.toFloat(), edge.toFloat(), position.toFloat(), paint)
        }
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)
        }
        bitmap.recycle()
    }

    private companion object {
        private const val SOURCE_EDGE = 3200
        private const val DECODE_TIMEOUT_MS = 8000L
    }
}
