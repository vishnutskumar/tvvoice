package local.tvvoice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Coordinates UI-tree extraction, Android 11+ AccessibilityService screenshots,
 * on-screen element selection (ACTION_CLICK with dispatchGesture tap fallback),
 * and system GLOBAL_ACTION_BACK.
 */
internal class ScreenController {
    private val main = Handler(Looper.getMainLooper())

    data class UiNode(
        val index: Int,
        val text: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val focused: Boolean,
        val clickable: Boolean
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            try {
                put("i", index)
                put("text", text)
                put("x", x)
                put("y", y)
                put("w", w)
                put("h", h)
                put("focused", focused)
                put("clickable", clickable)
            } catch (_: JSONException) {
            }
        }
    }

    class Snapshot(
        val width: Int,
        val height: Int,
        val packageName: String,
        val nodes: List<UiNode>,
        val screenshotJpeg: ByteArray?
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            try {
                put("width", width)
                put("height", height)
                put("package", packageName)
                val arr = JSONArray()
                for (node in nodes) {
                    arr.put(node.toJson())
                }
                put("nodes", arr)
                if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
                    put("screenshot_b64", Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP))
                }
            } catch (_: JSONException) {
            }
        }
    }

    fun isReady(): Boolean = Shortcut.current() != null

    /** Captures active-app UI tree and/or scaled JPEG screenshot per [PrivacyPolicy]. Safe off main thread. */
    fun captureSnapshot(includeUiTree: Boolean = true, includeScreenshot: Boolean = true): Snapshot? {
        if (!includeUiTree && !includeScreenshot) return null
        val service = Shortcut.current() ?: return null
        val metrics = service.resources.displayMetrics
        val width = maxOf(1, metrics.widthPixels)
        val height = maxOf(1, metrics.heightPixels)

        val nodes = ArrayList<UiNode>()
        val fgPackage = if (includeUiTree) {
            collectUiNodes(service, width, height, nodes)
        } else {
            ForegroundAppResolver.resolveForegroundPackage(service).orEmpty()
        }
        val jpeg = if (includeScreenshot) captureScreenshotJpeg(service) else null

        if (nodes.isEmpty() && (jpeg == null || jpeg.isEmpty())) return null
        Log.i("TVVoice", "Screen snapshot: pkg=$fgPackage nodes=${nodes.size} jpegBytes=${jpeg?.size ?: 0}")
        return Snapshot(width, height, fgPackage, nodes, jpeg)
    }

    fun performBackAfterDismiss() {
        main.postDelayed(
            {
                val service = Shortcut.current() ?: return@postDelayed
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                Log.i("TVVoice", "GLOBAL_ACTION_BACK=$ok")
            },
            POST_DISMISS_DELAY_MS
        )
    }

    fun selectAfterDismiss(nodeIndex: Int, x: Int, y: Int, expectedLabel: String?) {
        main.postDelayed({ performSelect(nodeIndex, x, y, expectedLabel) }, POST_DISMISS_DELAY_MS)
    }

    companion object {
        private const val MAX_NODES: Int = 60
        private const val MAX_SCREENSHOT_WIDTH: Int = 960
        private const val SCREENSHOT_JPEG_QUALITY: Int = 68
        private const val SCREENSHOT_TIMEOUT_MS: Long = 1200L
        private const val POST_DISMISS_DELAY_MS: Long = 140L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SCREENSHOT_EXECUTOR = Executors.newSingleThreadExecutor()

        private fun findForegroundAppRoot(service: Shortcut): AccessibilityNodeInfo? {
            val selfPkg = service.packageName
            val windows = service.windows
            if (windows != null) {
                var bestRoot: AccessibilityNodeInfo? = null
                var bestLayer = Int.MIN_VALUE
                for (win in windows) {
                    if (win == null || win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = win.root ?: continue
                    val pkg = root.packageName
                    if (pkg != null && selfPkg == pkg.toString()) {
                        root.recycle()
                        continue
                    }
                    if (win.layer >= bestLayer) {
                        bestRoot?.recycle()
                        bestRoot = root
                        bestLayer = win.layer
                    } else {
                        root.recycle()
                    }
                }
                if (bestRoot != null) return bestRoot
            }
            val active = service.rootInActiveWindow
            if (active != null && active.packageName != null && selfPkg == active.packageName.toString()) {
                active.recycle()
                return null
            }
            return active
        }

        private fun collectUiNodes(service: Shortcut, screenW: Int, screenH: Int, out: MutableList<UiNode>): String {
            val root = findForegroundAppRoot(service) ?: return ""
            val pkg = root.packageName?.toString().orEmpty()
            val raw = ArrayList<UiNode>()
            try {
                traverseNodes(root, screenW, screenH, raw, 0)
            } finally {
                root.recycle()
            }
            raw.sortWith(compareBy<UiNode> { it.y / 80 }.thenBy { it.x })
            val limit = minOf(MAX_NODES, raw.size)
            for (i in 0 until limit) {
                out.add(raw[i].copy(index = i))
            }
            return pkg
        }

        private fun traverseNodes(
            node: AccessibilityNodeInfo?,
            screenW: Int,
            screenH: Int,
            out: MutableList<UiNode>,
            depth: Int
        ) {
            if (node == null || depth > 24 || out.size >= MAX_NODES * 2 || !node.isVisibleToUser) return

            val label = extractLabel(node)
            val clickable = node.isClickable || node.isFocusable
            val focused = node.isFocused || node.isAccessibilityFocused

            if (label.isNotEmpty() || clickable || focused) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val w = rect.width()
                val h = rect.height()
                val cx = rect.centerX()
                val cy = rect.centerY()
                val validBounds = w >= 12 &&
                    h >= 12 &&
                    cx in 0..screenW &&
                    cy in 0..screenH &&
                    !(w >= screenW * 95 / 100 && h >= screenH * 95 / 100 && label.isEmpty())
                if (validBounds && (label.isNotEmpty() || focused)) {
                    out.add(UiNode(0, label, cx, cy, w, h, focused, clickable))
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    traverseNodes(child, screenW, screenH, out, depth + 1)
                } finally {
                    child.recycle()
                }
            }
        }

        private fun extractLabel(node: AccessibilityNodeInfo): String {
            val text = node.text
            if (!text.isNullOrEmpty()) {
                return text.toString().replace(WHITESPACE_REGEX, " ").trim()
            }
            val desc = node.contentDescription
            if (!desc.isNullOrEmpty()) {
                return desc.toString().replace(WHITESPACE_REGEX, " ").trim()
            }
            return ""
        }

        private fun captureScreenshotJpeg(service: Shortcut): ByteArray? {
            val latch = CountDownLatch(1)
            var resultBytes: ByteArray? = null
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    SCREENSHOT_EXECUTOR,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val buffer = result.hardwareBuffer
                            var hwBitmap: Bitmap? = null
                            var swBitmap: Bitmap? = null
                            var scaled: Bitmap? = null
                            try {
                                hwBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return
                                swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
                                val target = if (swBitmap.width > MAX_SCREENSHOT_WIDTH) {
                                    val scale = MAX_SCREENSHOT_WIDTH / swBitmap.width.toFloat()
                                    val targetH = maxOf(1, (swBitmap.height * scale).roundToInt())
                                    scaled = Bitmap.createScaledBitmap(swBitmap, MAX_SCREENSHOT_WIDTH, targetH, true)
                                    scaled
                                } else {
                                    swBitmap
                                }
                                val baos = ByteArrayOutputStream()
                                target.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, baos)
                                resultBytes = baos.toByteArray()
                            } catch (err: RuntimeException) {
                                Log.w("TVVoice", "Screenshot conversion failed", err)
                            } finally {
                                scaled?.recycle()
                                swBitmap?.recycle()
                                hwBitmap?.recycle()
                                buffer.close()
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w("TVVoice", "takeScreenshot failed code=$errorCode")
                            latch.countDown()
                        }
                    }
                )
                latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (err: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w("TVVoice", "takeScreenshot interrupted", err)
            } catch (err: RuntimeException) {
                Log.w("TVVoice", "takeScreenshot unavailable", err)
            }
            return resultBytes
        }

        private fun performSelect(nodeIndex: Int, x: Int, y: Int, expectedLabel: String?) {
            val service = Shortcut.current() ?: return
            val metrics = service.resources.displayMetrics
            val clampedX = x.coerceIn(1, maxOf(1, metrics.widthPixels - 2))
            val clampedY = y.coerceIn(1, maxOf(1, metrics.heightPixels - 2))

            var clicked = false
            if (nodeIndex >= 0 || !expectedLabel.isNullOrEmpty()) {
                val root = findForegroundAppRoot(service)
                if (root != null) {
                    try {
                        val match = findTargetNode(root, clampedX, clampedY, expectedLabel)
                        if (match != null) {
                            try {
                                clicked = clickNodeOrAncestor(match)
                                Log.i(
                                    "TVVoice",
                                    "Accessibility node click=$clicked label=\"$expectedLabel\" at ($clampedX,$clampedY)"
                                )
                            } finally {
                                match.recycle()
                            }
                        }
                    } finally {
                        root.recycle()
                    }
                }
            }
            if (!clicked) {
                dispatchTap(service, clampedX, clampedY)
            }
        }

        private fun findTargetNode(
            root: AccessibilityNodeInfo,
            x: Int,
            y: Int,
            expectedLabel: String?
        ): AccessibilityNodeInfo? {
            val wanted = expectedLabel?.trim()?.lowercase(Locale.ROOT).orEmpty()
            var best: AccessibilityNodeInfo? = null
            var bestScore = Long.MAX_VALUE

            fun search(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 24 || !node.isVisibleToUser) return
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val contains = rect.contains(x, y)
                val label = extractLabel(node).lowercase(Locale.ROOT)
                val labelMatch = wanted.isNotEmpty() &&
                    label.isNotEmpty() &&
                    (label == wanted || label.contains(wanted) || wanted.contains(label))

                if (contains || labelMatch) {
                    val dx = (rect.centerX() - x).toLong()
                    val dy = (rect.centerY() - y).toLong()
                    val distSq = dx * dx + dy * dy
                    val area = maxOf(1L, rect.width().toLong() * rect.height().toLong())
                    val score = (if (contains) 0L else 1_000_000_000L) +
                        (if (labelMatch) 0L else 100_000_000L) +
                        distSq + (area / 1000L)
                    if (score < bestScore) {
                        best?.recycle()
                        best = AccessibilityNodeInfo.obtain(node)
                        bestScore = score
                    }
                }
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    val child = node.getChild(i) ?: continue
                    try {
                        search(child, depth + 1)
                    } finally {
                        child.recycle()
                    }
                }
            }

            search(root, 0)
            return best
        }

        private fun clickNodeOrAncestor(start: AccessibilityNodeInfo): Boolean {
            var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(start)
            var hops = 0
            try {
                while (current != null && hops < 6) {
                    if (current.isClickable) {
                        current.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    }
                    val parent = current.parent
                    current.recycle()
                    current = parent
                    hops++
                }
            } finally {
                current?.recycle()
            }
            return false
        }

        private fun dispatchTap(service: Shortcut, x: Int, y: Int) {
            val tapPath = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(tapPath, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = service.dispatchGesture(gesture, null, null)
            Log.i("TVVoice", "dispatchGesture tap=($x,$y) dispatched=$dispatched")
        }
    }
}
