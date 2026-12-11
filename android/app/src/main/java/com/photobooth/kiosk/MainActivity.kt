package com.photobooth.kiosk

import android.Manifest
import dev.reuseui.*
import android.content.pm.PackageManager
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.provider.OpenableColumns
import android.graphics.*
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.camera.camera2.interop.Camera2CameraInfo
import android.os.Build
import android.os.Bundle
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.text.InputType
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.FallbackStrategy
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : ComponentActivity() {
    // Guest UI dimensions. Change these values to retune all four guest stages and frame selection.
    private val guestCornerRadius: Float
        get() = if (UiKit.isCompact(this)) 10f else 24f
    private val guestPanelPadding = 24f
    // Preview containers are deliberately pure white: change only this value to test alternatives.
    private val guestPreviewColor = Color.WHITE
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var root: FrameLayout
    private var ev: JSONObject? = null
    private var frame: JSONObject? = null
    private val shots = mutableListOf<Bitmap>()
    private var sel = mutableListOf<Int>()
    private val picked = mutableSetOf<Int>()
    private var queue = listOf<JSONObject>()
    private val chosen = mutableListOf<Pair<JSONObject, List<Int>>>()
    private var preview: PreviewView? = null
    private var capture: ImageCapture? = null
    private var prov: ProcessCameraProvider? = null
    private val cameraTuning by lazy { CameraTuning(this) }
    private val outputResolution by lazy { OutputResolutionSettings(this) }
    // Last camera opened in this process. Never treat a previous webcam as a new camera.
    private var cameraMaximum: OutputResolutionSettings.Size? = null
    private var cameraMaximumContext = ""
    private var guest = false
    private var job: Job? = null
    private var camLabel = ""
    private var cur = ""
    private var lastBack = 0L
    private var statusTv: TextView? = null
    private var sideStatus: TextView? = null
    private var k = 1f
    private var evFilter = 0
    private var detailTv: TextView? = null
    private var sessBack: () -> Unit = { }
    private val thumbCache = HashMap<String, Bitmap>()
    private val io = java.util.concurrent.Executors.newFixedThreadPool(3)
    private var pickMode = ""
    private var pickEid = ""
    private var curEid = ""
    private var editSave: (() -> Unit)? = null
    private var slotDone: (() -> Unit)? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) onPicked(uri) }
    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val themePick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) onPicked(uri) }
    private var busyView: View? = null
    private var lastShown = ""
    private var selectedGrade = "original"
    private var gradeStrength = 0.85f
    private var uvc: UvcCameraBridge? = null
    private var resultVideo: VideoView? = null
    private var activePreview: View? = null
    private var pvJob: Job? = null
    private var resultJob: Job? = null
    private var mirrorEnabled = false
    // Identifies the camera in use; the "flip horizontally" setting is stored per camera (see Net.flipFor).
    private var cameraKey = ""
    private fun effectiveMirror() = mirrorEnabled xor Net.flipFor(cameraKey)
    private fun applyPreviewFlip() {
        val mirror = if (cur == "camera") Net.flipFor(cameraKey) else effectiveMirror()
        activePreview?.scaleX = if (mirror) -1f else 1f
    }

    // ---- Guest look (see GuestSkin.kt). The admin theme is kept so it can be restored.
    private lateinit var adminUiTheme: UiTheme
    private var backdropView: GuestBackdropView? = null
    private fun activateGuestSkin() {
        val skin = GuestSkin.forEvent(ev)
        GuestSkin.active = skin
        Theme.useGuestColors(skin)
        UiKit.install(skin.uiTheme(adminUiTheme))
    }
    private fun deactivateGuestSkin() {
        Theme.useAdminColors(); UiKit.install(adminUiTheme); backdropView = null
    }
    /** Corner radius in pixels exactly as round() draws it. */
    private fun cornerPx(r: Float): Float = round(0, r).cornerRadius
    private var sessionShots = 4
    private var motionCapture: VideoCapture<Recorder>? = null
    private var motionRecording: Recording? = null
    private var motionResult: CompletableDeferred<File?>? = null
    private var motionStarted: CompletableDeferred<Long?>? = null
    private var motionStartNanos = 0L
    private var motionOutputFile: File? = null
    // Raw motion is strictly temporary and never queued to the host.
    private val motionClips = mutableListOf<MotionClip?>()
    // event editor draft: nothing is stored until Save is pressed
    internal var draft: JSONObject? = null
    private var draftBase = ""
    private var draftEid = ""
    private var draftNew = false
    private val staged = mutableListOf<Triple<String, String, String>>()
    private val frameCache = HashMap<String, Bitmap>()
    private val gradeThumbnailCache = HashMap<String, Bitmap>()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> try { File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e)) } catch (_: Exception) { }; prev?.uncaughtException(t, e) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); hideBars()
        Net.init(this); Theme.load(this)
        adminUiTheme = UiTheme(
            palette = UiPalette(
                primary = Theme.SIDEBAR_BTN, onPrimary = Theme.TEXT_DARK,
                secondary = Theme.BRAND_BG, surface = Theme.SURFACE_WHITE,
                canvas = Theme.CREAM_DARK, text = Theme.TEXT_DARK
            ),
            regularFont = Theme.serif, boldFont = Theme.serifBold
        )
        UiKit.install(adminUiTheme)
        root = FrameLayout(this); setContentView(root)
        // Remove temporary recordings left by an interrupted or crashed session.
        cacheDir.listFiles()?.filter {
            it.name.startsWith("pb-live-") || it.name.startsWith("pb-review-live-")
        }?.forEach { it.delete() }
        k = if (UiKit.isCompact(this)) resources.displayMetrics.density * 0.78f
            else minOf(resources.displayMetrics.widthPixels / 1280f,
                resources.displayMetrics.heightPixels / 800f)
        root.setBackgroundColor(Theme.CREAM)
        startServer()
        // Housekeeping and the status line. Both stop with the activity (see onDestroy).
        scope.launch(Dispatchers.IO) { while (isActive) { try { Net.cleanup() } catch (_: Exception) { }; delay(60_000) } }
        scope.launch { while (isActive) { refreshStatus(); delay(3000) } }
        onBackPressedDispatcher.addCallback(this) { goBack() }
        val cr = File(filesDir, "crash.txt")
        val first = { if (!Net.isConfigured()) setupScreen() else eventsScreen() }
        if (cr.exists()) {
            val t = cr.readText(); cr.delete()
            cur = "crash"; show(ScrollView(this).apply { addView(col(txt("The app crashed last time. Send this text to the developer:", 20f), TextView(this@MainActivity).apply { text = t; textSize = 12f; setTextIsSelectable(true) }, btn("Continue") { first() })) })
        } else first()
    }
    override fun onDestroy() {
        scope.cancel()
        closeCam()
        super.onDestroy()   // the server and tunnel live in ServerService and keep running
    }
    // Starts the download server and the tunnel (idempotent). The service keeps them alive in the background;
    // the direct calls make it work even if the system refuses to start the service.
    private fun startServer() {
        if (!Net.isConfigured()) return
        try { ContextCompat.startForegroundService(this, Intent(this, ServerService::class.java)) } catch (_: Exception) { }
        LocalServer.start(applicationContext); Tunnel.start(applicationContext)
    }
    private fun restartServer() {
        LocalServer.restart(applicationContext); Tunnel.restart(applicationContext)
        try { ContextCompat.startForegroundService(this, Intent(this, ServerService::class.java)) } catch (_: Exception) { }
    }
    // No status bar (clock, battery, notifications): immersive mode; a swipe from the edge shows the bars for a moment.
    private fun hideBars() {
        try {
            WindowInsetsControllerCompat(window, window.decorView).apply { hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
            if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        } catch (_: Exception) { }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    // ---- small UI helpers
    internal fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    internal fun toast(t: String) = runOnUiThread { if (::root.isInitialized) UiFeedback.notice(root, t) else Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    private fun bg(f: () -> Unit) { Thread { try { f() } catch (e: Exception) { hideBusy(); toast(e.message ?: "error") } }.start() }
    // Waiting screen: a spinner over the current page, so the app never looks frozen. busy() runs the work in a thread and hides it after.
    private fun showBusy(msg: String) = runOnUiThread {
        hideBusyNow()
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(UiKit.theme.palette.scrim)
            isClickable = true
            isFocusable = true
            addView(UiFeedback.loading(this@MainActivity, msg),
                FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
                    leftMargin = u(24f); rightMargin = u(24f)
                })
        }
        busyView = overlay
        overlay.alpha = 0f
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        overlay.animate().alpha(1f).setDuration(160).start()
    }
    private fun hideBusyNow() { busyView?.let { root.removeView(it) }; busyView = null }
    private fun hideBusy() = runOnUiThread { val v = busyView; if (v != null) { busyView = null; v.animate().alpha(0f).setDuration(180).withEndAction { root.removeView(v) }.start() } }
    internal fun busy(msg: String, f: () -> Unit) { showBusy(msg); Thread { try { f() } catch (e: Exception) { toast(e.message ?: "error") } finally { hideBusy() } }.start() }
    // Every tappable view shrinks a little while pressed and springs back.
    // Every tappable view shrinks a little while pressed and springs back.
    private fun attachPress(v: View) {
        if (v.isClickable && v.hasOnClickListeners() && v !is EditText) {
            val baseX = if (v.scaleX < 0f) -1f else 1f
            v.setOnTouchListener { view, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (view.width < root.width * 0.6f) view.animate().scaleX(0.94f * baseX).scaleY(0.94f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(baseX).scaleY(1f).setDuration(240).setInterpolator(OvershootInterpolator(2.4f)).start()
                }
                false
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) attachPress(v.getChildAt(i))
    }
    private fun show(v: View) {
        if (cur != "result") { resultVideo?.stopPlayback(); resultVideo = null }
        statusTv = null; detailTv = null
        val bv = busyView; if (bv != null) root.removeView(bv)
        root.removeAllViews()
        if (guest && cur != "start") {
            // Guest screens sit on the generated ornament background (GuestBackdrop.kt).
            val bd = GuestBackdropView(this, GuestSkin.active); backdropView = bd
            root.addView(FrameLayout(this).apply {
                addView(bd, FrameLayout.LayoutParams(-1, -1)); addView(v, FrameLayout.LayoutParams(-1, -1))
            }, FrameLayout.LayoutParams(-1, -1))
        } else root.addView(v, FrameLayout.LayoutParams(-1, -1))
        attachPress(v)
        // Screen transitions use a short fade/scale; a local refresh does not replay them.
        if (cur != lastShown) { lastShown = cur; UiMotion.reveal(v, UiMotion.Kind.SCREEN) }
        if (bv != null) root.addView(bv)
    }
    private fun col(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24))
        v.forEach { addView(it, LinearLayout.LayoutParams(if (it is EditText) dp(480) else -2, -2).apply { setMargins(0, dp(8), 0, dp(8)) }) }
    }

    internal fun small() = UiKit.isCompact(this) || resources.displayMetrics.heightPixels < dp(520)
    private fun scroll(v: View) = ScrollView(this).apply { isFillViewport = true; addView(v) }
    // A screen with a title, scrolling content, and a button bar that sits BELOW the content (never on top of it).
    private fun page(title: String, sub: String?, content: View, vararg bar: View): View {
        val sm = small()
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        l.addView(txt(title, if (sm) 18f else 26f).apply { typeface = Theme.serifBold }, LinearLayout.LayoutParams(-1, -2))
        if (sub != null) l.addView(txt(sub, 14f), LinearLayout.LayoutParams(-1, -2))
        l.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        if (bar.isNotEmpty()) l.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            val bw = minOf(if (sm) 170 else 280, (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt() / bar.size - 16)
            bar.forEach { addView(it, LinearLayout.LayoutParams(dp(bw), -2).apply { setMargins(dp(6), dp(4), dp(6), 0) }) }
        }, LinearLayout.LayoutParams(-1, -2))
        return l
    }
    private fun printerText() = if (Net.printerAddr().isBlank()) "not set" else Net.printerAddr()
    private fun statusText() = "Tunnel: ${Tunnel.state}\nPublic address: ${Net.publicUrl().ifBlank { "not set" }}\n" +
        "Local server: ${LocalServer.state}\nPrint host: ${printerText()}"
    private fun refreshStatus() { runOnUiThread {
        statusTv?.text = if (UiKit.isCompact(this@MainActivity)) compactStatus() else shortStatus(); detailTv?.text = statusText()
    } }
    private fun exitTap(msg: String, act: () -> Unit) { val t = System.currentTimeMillis(); if (t - lastBack < 2000) act() else { lastBack = t; toast(msg) } }
    // ---- screens
    // ---- admin shell: a sidebar with the sections, the content of the chosen section on the right
    // Events section: every event is listed. Tap one to see its details, its photo sessions, and Start / Edit / Delete.
    private fun startScreen() {
        gradeThumbnailCache.clear()
        cur = "start"; job?.cancel(); pvJob?.cancel(); guest = true; closeCam(); shots.clear(); sel = mutableListOf(); picked.clear(); chosen.clear(); mirrorEnabled = false; selectedGrade = "original"; gradeStrength = 0.85f; resultJob?.cancel(); discardMotionClips()
        activateGuestSkin()
        val l = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        val th = ev!!.optJSONObject("theme")
        val img = th?.optString("image") ?: ""
        val video = th?.optString("kind") == "video"
        // Saved per event. Both still and video start screens honor the same sizing policy.
        val displayMode = th?.optString("displayMode", "crop") ?: "crop"
        val f = Net.imgFile("t_$img")
        if (img != "" && f.exists()) {
            if (video) l.addView(CoverVideoView(this, f.path, displayMode),
                FrameLayout.LayoutParams(-1, -1))
            else l.addView(ImageView(this).apply {
                scaleType = when (displayMode) {
                    "fit" -> ImageView.ScaleType.FIT_CENTER
                    "stretch" -> ImageView.ScaleType.FIT_XY
                    else -> ImageView.ScaleType.CENTER_CROP
                }
                setImageBitmap(BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 }))
            }, FrameLayout.LayoutParams(-1, -1))
        }
        l.addView(View(this).apply { isClickable = true; contentDescription = "Touch anywhere to start"; setOnClickListener { frameScreen() } }, FrameLayout.LayoutParams(-1, -1))
        l.addView(View(this).apply { setOnLongClickListener { eventScreen(curEid); true } }, FrameLayout.LayoutParams(dp(100), dp(100), Gravity.TOP or Gravity.START))
        show(l)
    }
    private fun frameScreen() {
        // Frame selection starts a fresh guest workflow, not a continuation of an old scroll.
        if (cur == "start") guestScrollPositions.clear()
        if (cur == "review" || cur == "snap") {
            discardMotionClips()
        }
        cur = "frames"
        val fr = ev!!.getJSONArray("frames")
        val maxFrames = 1
        if ((0 until fr.length()).none { !fr.getJSONObject(it).optBoolean("gifOnly") }) { toast("This event has no frames yet"); startScreen(); return }

        val blue = Theme.SIDEBAR_BTN
        val sm = small()

        // ==========================================
        // 1. LEFT COLUMN: Title and Grid of Frames
        // ==========================================
        val leftSide = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // One library gallery for mixed portrait and landscape frames.
        // Cards use a common preview height and their intrinsic aspect-ratio width.
        val frameItems = (0 until fr.length()).filter { !fr.getJSONObject(it).optBoolean("gifOnly") }.map { i ->
            val f = fr.getJSONObject(i)
            UiImageGallery.card(this,
                bitmap = thumb(Net.imgFile("f_" + f.getString("id")), 520),
                label = "Frame ${i + 1}", showCaption = false,
                heightDp = if (sm) 115f else 165f,
                maxWidthDp = 290f,
                selected = i in picked
            ) {
                if (i in picked) picked.remove(i)
                else if (maxFrames == 1) { picked.clear(); picked.add(i) }
                else if (picked.size < maxFrames) picked.add(i)
                else toast("Max frames is reached : $maxFrames")
                frameScreen()
            }
        }
        val gridScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(UiImageGallery.flow(this@MainActivity, frameItems, 10f))
        }
        leftSide.addView(gridScroll, lp(-1, 0, 1f))

        // Action Buttons
        val startBtn = btn("START") {
                if (picked.isEmpty()) toast("Pilih Satu Frame Sebelum Memulai!") else begin()
            }.apply { alpha = if (picked.isEmpty()) 0.45f else 1f
                    typeface = Theme.serifBold
                    background = round(Theme.SURFACE_WHITE, 64f)
                    }

        val selectedFrame = picked.firstOrNull()?.let {
            fr.getJSONObject(it)
        }

        val previewBox = FrameLayout(this).apply {
            val floating = GuestSkin.active.look != GuestLook.SOLID
            if (!floating) { background = round(guestPreviewColor, guestCornerRadius); clipToOutline = true }

            if (selectedFrame != null && floating) {
                // No container behind it: the frame picture floats on the background with a soft shadow.
                addView(GuestFloatingImage(this@MainActivity, GuestSkin.active, cornerPx(12f)).apply {
                    setBitmap(thumb(Net.imgFile("f_" + selectedFrame.getString("id")), 900))
                }, FrameLayout.LayoutParams(-1, -1))
            } else if (selectedFrame != null) {
                addView(
                    UiRoundedImageView(this@MainActivity, UiKit.pictureCornerDp(this@MainActivity)).apply {
                        setImageBitmap(
                            thumb(
                                Net.imgFile("f_" + selectedFrame.getString("id")),
                                900
                            )
                        )
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    },
                    FrameLayout.LayoutParams(-1, -1)
                )
            } else {
                addView(
                    txt("Pilih Frame", 18f).apply { typeface = Theme.serifBold; alpha = 0.45f},
                    FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
                )
            }
        }
        
        val rightSide = LinearLayout(this).apply {
            background = GuestGlass.panelBackground(this, GuestSkin.active, { backdropView }, cornerPx(guestCornerRadius))
            setPadding(u(guestPanelPadding), u(guestPanelPadding), u(guestPanelPadding), u(guestPanelPadding))
            orientation = LinearLayout.VERTICAL

            // Large preview takes the available height.
            addView(previewBox, lp(-1, 0, 1f))

            // Buttons sit below the preview.
            addView(
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END

                    addView(
                        startBtn,
                        lp(-2, -2)
                    )
                },
                lp(-1, -2).apply {
                    topMargin = u(16f)
                }
            )
        }

        // ==========================================
        // 3. MASTER CONTAINER
        // ==========================================
        val mainContent = LinearLayout(this).apply {
            val compact = UiKit.isCompact(this@MainActivity) &&
                resources.displayMetrics.heightPixels > resources.displayMetrics.widthPixels
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

            setPadding(
                u(guestPanelPadding),
                u(guestPanelPadding),
                u(guestPanelPadding),
                u(guestPanelPadding)
            )

            // Preserve tablet layout; on phones stack the picker above the preview.
            if (compact) {
                addView(leftSide, lp(-1, 0, 1f).apply { bottomMargin = u(12f) })
                addView(rightSide, lp(-1, 0, 1.15f))
            } else {
                addView(leftSide, lp(0, -1, 2f).apply { marginEnd = u(20f) })
                addView(rightSide, lp(0, -1, 1f))
            }
        }

        show(mainContent)
    }

    private fun cameraXHardwareMaximum(cameraId: String): OutputResolutionSettings.Size? = try {
        val manager = getSystemService(CameraManager::class.java)
        val sizes = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
        sizes?.maxByOrNull { it.width.toLong() * it.height }
            ?.let { OutputResolutionSettings.Size(it.width, it.height) }
    } catch (e: Exception) {
        android.util.Log.w("PB-Camera", "Could not read Camera2 JPEG capabilities", e)
        null
    }

    private fun openedUsbHardwareMaximum(bridge: UvcCameraBridge): OutputResolutionSettings.Size? {
        val advertised = bridge.availableResolutions().mapNotNull { (key, _) ->
            val parts = key.split(',') // UVCAndroid reports type,width,height,fps
            if (parts.size != 4) return@mapNotNull null
            val w = parts[1].toIntOrNull() ?: return@mapNotNull null
            val h = parts[2].toIntOrNull() ?: return@mapNotNull null
            if (w > 0 && h > 0) OutputResolutionSettings.Size(w, h) else null
        }
        return advertised.maxByOrNull { it.pixels }
    }

    private fun discoverSystemCameraMaximum(): OutputResolutionSettings.Size? {
        // This is only a preliminary listing before CameraX opens; the actual bound
        // Camera2 ID replaces it as soon as the preview opens.
        if (UvcCameraBridge.hasUsbCamera(this) && Net.camMode() in listOf("auto", "external")) return null
        return try {
            val manager = getSystemService(CameraManager::class.java)
            val requestedFacing = when (Net.camMode()) {
                "front" -> CameraCharacteristics.LENS_FACING_FRONT
                "back" -> CameraCharacteristics.LENS_FACING_BACK
                "external" -> CameraCharacteristics.LENS_FACING_EXTERNAL
                else -> null
            }
            val available = manager.cameraIdList.toList().filter { id ->
                requestedFacing == null || manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == requestedFacing
            }
            val ordered = if (requestedFacing == null) available.sortedBy { id ->
                val facing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                when (facing) {
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> 0
                    CameraCharacteristics.LENS_FACING_FRONT -> 1
                    else -> 2
                }
            } else available
            ordered.firstNotNullOfOrNull { cameraXHardwareMaximum(it) }
        } catch (e: Exception) {
            android.util.Log.w("PB-Camera", "Cannot enumerate camera output sizes", e)
            null
        }
    }

    private fun hardwareContextKey(): String {
        // Revalidate when USB devices attach/detach or the selected camera mode changes.
        val usbKeys = try {
            getSystemService(UsbManager::class.java).deviceList.values.filter { device ->
                device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                    (0 until device.interfaceCount).any {
                        device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO
                    }
            }.map { "${it.vendorId}:${it.productId}:${it.deviceId}" }.sorted().joinToString(";")
        } catch (_: Exception) { "unknown" }
        return "${Net.camMode()}|$usbKeys"
    }

    private fun currentCameraMaximum(): OutputResolutionSettings.Size? =
        if (cameraMaximumContext == hardwareContextKey() && cameraMaximum != null) cameraMaximum
        else discoverSystemCameraMaximum()

    private fun frameSourceDimensions(f: JSONObject): OutputResolutionSettings.Size {
        val path = Net.imgFile("f_" + f.getString("id")).path
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Frame image missing: sync first")
        return OutputResolutionSettings.Size(bounds.outWidth, bounds.outHeight)
    }

    private fun liveVideoDimensions(f: JSONObject): OutputResolutionSettings.Size {
        val source = frameSourceDimensions(f)
        val tier = outputResolution.effectiveTier(outputResolution.liveHeight, currentCameraMaximum())
        return outputResolution.fittedSize(source.width, source.height, tier, currentCameraMaximum())
    }

    // ---- camera (external UVC webcam is used if Android exposes it as an external camera, else the built-in one)
    private fun startCam(fail: () -> Unit = { startScreen() }, overlay: Boolean = true, done: () -> Unit) {
        if (overlay) showBusy("Starting the camera...")
        motionCapture = null
        cameraTuning.detach()
        uvc?.close(); uvc = null
        val prefersUvc = Net.camMode() in listOf("auto", "external") && UvcCameraBridge.hasUsbCamera(this)
        if (prefersUvc) {
            val bridge = UvcCameraBridge(this)
            uvc = bridge
            activePreview = bridge.view
            // AUSBC opens its UVC stream after TextureView receives a SurfaceTexture.
            // Without attaching this view now, the OPENED callback can never arrive:
            // snap() only attaches the view AFTER startCam's done callback.
            root.addView(bridge.view, 0, FrameLayout.LayoutParams(-1, -1))
            val started = android.os.SystemClock.elapsedRealtime()
            var completed = false
            lateinit var timeout: Runnable
            fun complete(success: Boolean, message: String?) {
                if (completed) return
                completed = true
                root.removeCallbacks(timeout)
                if (success) {
                    hideBusy()
                    cameraMaximum = openedUsbHardwareMaximum(bridge)
                    cameraMaximumContext = hardwareContextKey()
                    cameraKey = bridge.cameraKey()
                    applyPreviewFlip()
                    android.util.Log.i("PB-Camera", "USB advertised maximum=$cameraMaximum")
                    camLabel = "USB UVC webcam"
                    android.util.Log.i("PB-Camera", "UVC ready in ${android.os.SystemClock.elapsedRealtime()-started}ms")
                    done()
                } else {
                    bridge.close()
                    (bridge.view.parent as? ViewGroup)?.removeView(bridge.view)
                    uvc = null
                    if (Net.camMode() == "external") {
                        hideBusy(); toast(message ?: "USB camera unavailable"); fail()
                    } else {
                        // Auto mode: a UVC failure must not break the internal CameraX path.
                        startCamCameraX(fail, overlay, done)
                    }
                }
            }
            timeout = Runnable { complete(false, "USB camera did not open within 12 seconds") }
            root.postDelayed(timeout, 12_000L)
            bridge.open { success, message ->
                // AUSBC may invoke callbacks on its worker thread; UI work must be on Main.
                runOnUiThread { complete(success, message) }
            }
            return
        }
        startCamCameraX(fail, overlay, done)
    }

    private fun startCamCameraX(fail: () -> Unit, overlay: Boolean, done: () -> Unit) {
        val pv = PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }.also { preview = it; activePreview = it }; val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            if (overlay) hideBusy()
            try {
                val p = f.get(); prov = p
                val ext = CameraSelector.Builder().addCameraFilter { l -> l.filter { it.lensFacing == CameraSelector.LENS_FACING_EXTERNAL } }.build()
                val order = when (Net.camMode()) {
                    "external" -> listOf(ext)
                    "front" -> listOf(CameraSelector.DEFAULT_FRONT_CAMERA)
                    "back" -> listOf(CameraSelector.DEFAULT_BACK_CAMERA)
                    else -> listOf(ext, CameraSelector.DEFAULT_FRONT_CAMERA, CameraSelector.DEFAULT_BACK_CAMERA)
                }
                var err: Exception? = null; var ok = false
                for (cs in order) {
                    try {
                        p.unbindAll()
                        val pr = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                        val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                        val recorder = Recorder.Builder().setQualitySelector(
                            QualitySelector.from(Quality.SD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
                        ).build()
                        val video = VideoCapture.withOutput(recorder)
                        val cam = try {
                            p.bindToLifecycle(this, cs, pr, ic, video).also { motionCapture = video }
                        } catch (_: Exception) {
                            p.unbindAll()
                            motionCapture = null
                            p.bindToLifecycle(this, cs, pr, ic)
                        }
                        capture = ic; ok = true
                        cameraMaximum = try {
                            cameraXHardwareMaximum(Camera2CameraInfo.from(cam.cameraInfo).cameraId)
                        } catch (e: Exception) {
                            android.util.Log.w("PB-Camera", "Cannot identify bound Camera2 camera", e)
                            null
                        }
                        cameraMaximumContext = hardwareContextKey()
                        cameraKey = try { "cx_" + Camera2CameraInfo.from(cam.cameraInfo).cameraId } catch (_: Exception) { "cx_" + cam.cameraInfo.lensFacing }
                        applyPreviewFlip()
                        android.util.Log.i("PB-Camera", "CameraX advertised JPEG maximum=$cameraMaximum")
                        try { cameraTuning.attach(cam) } catch (_: Exception) { cameraTuning.detach() }
                        camLabel = when (cam.cameraInfo.lensFacing) { CameraSelector.LENS_FACING_EXTERNAL -> "External webcam"; CameraSelector.LENS_FACING_FRONT -> "Front camera"; CameraSelector.LENS_FACING_BACK -> "Rear camera"; else -> "Camera" }
                        break
                    } catch (e: Exception) { err = e }
                }
                if (!ok) throw err ?: IOException("no camera found")
                done()
            } catch (e: Exception) { toast("Camera unavailable: ${e.message}"); fail() }
        }, ContextCompat.getMainExecutor(this))
    }
    internal fun confirm(msg: String, yes: () -> Unit) {
        val destructive = msg.contains("delete", true)
        UiDialogs.confirm(this, msg, confirmLabel = if (destructive) "Delete" else "Yes",
            cancelLabel = "No", destructive = destructive, onConfirm = yes)
    }
    internal fun thumb(f: File, max: Int): Bitmap? = UiImages.thumbnail(f, max)
    private fun isPlaceholderGreen(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val a = Color.alpha(c)

        if (a < 20) return false

        return g > 140 &&
            g > r + 40 &&
            g > b + 40 &&
            r < 180 &&
            b < 180
    }

    private fun removeGreenPlaceholder(src: Bitmap): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        out.setHasAlpha(true)

        for (y in 0 until out.height) {
            for (x in 0 until out.width) {
                val px = out.getPixel(x, y)
                if (isPlaceholderGreen(px)) {
                    out.setPixel(x, y, Color.TRANSPARENT)
                }
            }
        }

        return out
    }

    private fun detectGreenSlots(src: Bitmap): JSONArray {
        val scale = minOf(1f, 1000f / maxOf(src.width, src.height))
        val w = maxOf(1, (src.width * scale).toInt())
        val h = maxOf(1, (src.height * scale).toInt())

        val sample = if (w == src.width && h == src.height) src
                    else Bitmap.createScaledBitmap(src, w, h, false)

        val pixels = IntArray(w * h)
        sample.getPixels(pixels, 0, w, 0, 0, w, h)

        val visited = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        val regions = mutableListOf<Rect>()

        for (start in pixels.indices) {
            if (visited[start]) continue
            visited[start] = true
            if (!isPlaceholderGreen(pixels[start])) continue

            var head = 0
            var tail = 0
            queue[tail++] = start

            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0
            var count = 0

            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w

                count++
                minX = minOf(minX, x)
                minY = minOf(minY, y)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)

                fun visit(n: Int) {
                    if (!visited[n]) {
                        visited[n] = true
                        if (isPlaceholderGreen(pixels[n])) queue[tail++] = n
                    }
                }

                if (x > 0) visit(p - 1)
                if (x < w - 1) visit(p + 1)
                if (y > 0) visit(p - w)
                if (y < h - 1) visit(p + w)
            }

            val rw = maxX - minX + 1
            val rh = maxY - minY + 1

            if (rw >= w * 0.05f &&
                rh >= h * 0.05f &&
                count >= rw * rh * 0.75f) {
                regions.add(Rect(minX, minY, maxX + 1, maxY + 1))
            }
        }

        if (sample !== src) sample.recycle()

        val slots = JSONArray()

        regions.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left })
            .forEach { r ->
                slots.put(
                    JSONObject()
                        .put("x", r.left.toDouble() / w)
                        .put("y", r.top.toDouble() / h)
                        .put("w", r.width().toDouble() / w)
                        .put("h", r.height().toDouble() / h)
                        .put("r", 0)
                )
            }

        return slots
    }

    internal fun pick(mode: String, eid: String) {
        pickMode = mode; pickEid = eid
        if (mode == "theme") themePick.launch(arrayOf("image/*", "video/mp4")) else picker.launch("image/*")
    }
    private fun onPicked(uri: Uri) {
        val mode = pickMode; val eid = pickEid
        busy("Saving the file...") {
            val d = draft ?: throw IOException("Open the event again")
            var name = "Frame"; var size = -1L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val ix = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); val sx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) { if (ix >= 0) name = c.getString(ix) ?: name; if (sx >= 0) size = c.getLong(sx) }
            }
            val mime = contentResolver.getType(uri) ?: ""
            val video = mode == "theme" && (mime.startsWith("video/") || name.endsWith(".mp4", true))
            if (video && size > 40L * 1024 * 1024) throw IOException("That video is too large (max 40 MB). Use a shorter or smaller one.")
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            if (video) {
                if (bytes.size < 12 || String(bytes, 4, 4) != "ftyp") throw IOException("Only MP4 videos are supported")
                val id = Net.rid(); Net.imgFile("t_$id").writeBytes(bytes)
                d.getJSONObject("theme").put("image", id).put("kind", "video"); staged.add(Triple("t", id, ""))
                EventEditor.refreshPalette(d)
            } else {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                if (o.outWidth <= 0) throw IOException(if (mode == "theme") "That file is not an image or an MP4 video" else "That file is not an image")
                val id = Net.rid()
                if (mode == "frame") {
                    val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IOException("That file is not an image")


                    val detectedSlots = detectGreenSlots(src)
                    val cleaned = removeGreenPlaceholder(src)

                    Net.imgFile("f_$id").outputStream().use {
                        cleaned.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }

                    d.getJSONArray("frames").put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("slots", detectedSlots)
                    )
                    staged.add(Triple("f", id, name))
                } else {
                    Net.imgFile("t_$id").writeBytes(bytes)
                    d.getJSONObject("theme").put("image", id).remove("kind"); staged.add(Triple("t", id, ""))
                    EventEditor.refreshPalette(d)
                }
            }
            runOnUiThread {
                editScreen(eid)
                if (mode == "frame") {
                    val count = draft?.optJSONArray("frames")?.length() ?: 0
                    if (count > 0) EventEditor(this).frameDialog(eid, count - 1)
                }
            }
        }
    }
    private fun closeCam() {
        uvc?.close(); uvc = null; activePreview = null
        cameraTuning.detach()
        try { motionRecording?.close() } catch (_: Exception) { }
        motionRecording = null; motionCapture = null
        try { prov?.unbindAll() } catch (_: Exception) { }
    }
    // Every captured image corresponds to a distinct photo source. A single-source
    // frame needs exactly one still image and is ineligible for slideshow GIF.
    private fun uniquePhotoCount(f: JSONObject): Int {
        val a = f.optJSONArray("slots") ?: return 1
        if (a.length() == 0) return 1
        return (0 until a.length()).maxOf { i ->
            a.getJSONObject(i).optInt("source", -1).let { if (it >= 0) it else i }
        } + 1
    }
    private fun begin() {
        mirrorEnabled = false; selectedGrade = "original"; gradeStrength = 0.85f
        discardMotionClips()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            perm.launch(Manifest.permission.CAMERA)
            toast("Allow the camera, then pick the frame again")
            return
        }
        queue = picked.sorted().take(1).map { ev!!.getJSONArray("frames").getJSONObject(it) }
        if (queue.isEmpty()) { toast("Choose a frame first"); return }
        frame = queue[0]
        sessionShots = uniquePhotoCount(frame!!)
        if (sessionShots > 9) { toast("This frame needs more than 9 photos; adjust the slot sources"); return }
        chosen.clear(); sel.clear()
        startCam {
            job = scope.launch {
                try {
                    shots.clear()
                    for (i in 0 until sessionShots) shots.add(snap(i))
                    review()
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { toast("Camera error: ${e.message}"); startScreen() }
            }
        }
    }

    private fun discardMotionClips() {
        // UVC recordings are stopped by closing the camera; temporary clip files remain
        // under pb-live-* and are removed on session end or next app startup.
        try { motionRecording?.stop() } catch (_: Exception) {}
        try { motionRecording?.close() } catch (_: Exception) {}
        motionRecording = null
        motionResult = null
        motionStarted = null
        motionOutputFile?.delete()
        motionOutputFile = null
        motionClips.forEach { it?.file?.delete() }
        motionClips.clear()
    }

    // Starting is asynchronous: wait for CameraX Start before advancing the countdown.
    // This minimizes the gap between "2" being displayed and actual recorded frames.
    private suspend fun startMotionRecording(): Boolean {
        uvc?.let { return it.startVideo() }
        val cap = motionCapture ?: return false
        val out = File(cacheDir, "pb-live-${Net.rid()}.mp4")
        val started = CompletableDeferred<Long?>()
        val finalized = CompletableDeferred<File?>()
        motionStarted = started
        motionResult = finalized
        motionOutputFile = out
        return try {
            motionRecording = cap.output.prepareRecording(this, FileOutputOptions.Builder(out).build())
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            val at = android.os.SystemClock.elapsedRealtimeNanos()
                            if (!started.isCompleted) started.complete(at)
                        }
                        is VideoRecordEvent.Finalize -> {
                            if (!started.isCompleted) started.complete(null)
                            val file = if (!event.hasError() && out.length() > 0L) out else null
                            if (file == null) out.delete()
                            // The caller owns successful recordings; late finalizations are discarded.
                            if (!finalized.isCompleted) finalized.complete(file) else out.delete()
                        }
                    }
                }
            val startAt = withTimeoutOrNull(2500L) { started.await() }
            if (startAt == null) {
                if (!finalized.isCompleted) finalized.complete(null)
                motionRecording?.stop()
                motionRecording = null
                out.delete()
                false
            } else {
                motionStartNanos = startAt
                true
            }
        } catch (_: Exception) {
            if (!finalized.isCompleted) finalized.complete(null)
            try { motionRecording?.stop() } catch (_: Exception) {}
            motionRecording = null
            out.delete()
            false
        }
    }

    private suspend fun finishMotionRecording(shutterAtNanos: Long): MotionClip? {
        uvc?.let { return it.stopVideo(shutterAtNanos) }
        try { motionRecording?.stop() } catch (_: Exception) {}
        motionRecording = null
        val finalized = motionResult
        val saved = if (finalized != null) withTimeoutOrNull(6000L) { finalized.await() } else null
        // Timeout: any late completed recording is deleted by the finalize callback below.
        if (saved == null && finalized != null && !finalized.isCompleted) {
            finalized.complete(null)
        }
        motionResult = null
        motionStarted = null
        motionOutputFile = null
        return if (saved?.isFile == true && saved.length() > 0L) {
            MotionClip(saved, ((shutterAtNanos - motionStartNanos) / 1000L).coerceAtLeast(0L))
        } else {
            saved?.delete()
            null
        }
    }

    // For each photograph: start motion near the countdown's 2-second mark,
    // capture the still at zero, then record for one extra second.
    private suspend fun snap(i: Int): Bitmap {
        cur = "snap"
        val total = sessionShots
        val lay = FrameLayout(this)
        val pv = activePreview ?: throw IOException("No active camera preview")
        (pv.parent as? ViewGroup)?.removeView(pv)
        lay.addView(pv, FrameLayout.LayoutParams(-1, -1))
        applyPreviewFlip()
        val hint = txt("Photo ${i + 1} / $total - tap the screen", 22f).apply {
            setTextColor(Color.WHITE); setShadowLayer(12f, 0f, 0f, Color.BLACK)
            alpha = 0.4f; typeface = Theme.serifBold
        }
        val cd = TextView(this).apply {
            textSize = 100f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setShadowLayer(12f, 0f, 0f, Color.BLACK); alpha = 0.4f; typeface = Theme.serifBold
        }
        val tap = View(this)
        lay.addView(cd, FrameLayout.LayoutParams(-1, -1))
        lay.addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(24) })
        lay.addView(tap, FrameLayout.LayoutParams(-1, -1))
        show(lay)
        suspendCancellableCoroutine<Unit> { c ->
            tap.setOnClickListener { tap.setOnClickListener(null); tap.isClickable = false; c.resume(Unit) }
        }
        hint.text = ""
        val countdown = ev!!.optInt("countdown", 3)
        var recording = false
        var recordingAttempted = false
        try {
            for (seconds in countdown downTo 1) {
                cd.text = "$seconds"
                if (!recordingAttempted && seconds <= 2) {
                    recordingAttempted = true
                    recording = startMotionRecording()
                }
                delay(1000)
            }
            // A countdown of zero offers no pre-roll; still capture must remain functional.
            if (countdown <= 0) recording = startMotionRecording()
            cd.text = ""
            var shutterAt = 0L
            val photo = if (uvc != null) {
                val captured = uvc!!.takePhoto() ?: throw IOException("USB camera still capture failed")
                shutterAt = android.os.SystemClock.elapsedRealtimeNanos()
                android.util.Log.i("PB-Camera", "UVC still source=${captured.width}x${captured.height}")
                captured
            } else suspendCancellableCoroutine<Bitmap> { c ->
                capture!!.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(im: ImageProxy) {
                        shutterAt = android.os.SystemClock.elapsedRealtimeNanos()
                        try {
                            val matrix = Matrix().apply { postRotate(im.imageInfo.rotationDegrees.toFloat()) }
                            val raw = im.toBitmap(); im.close()
                            val result = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                            android.util.Log.i("PB-Camera", "CameraX still source=${result.width}x${result.height}")
                            c.resume(result)
                        } catch (e: Exception) { im.close(); c.resumeWithException(e) }
                    }
                    override fun onError(e: ImageCaptureException) { c.resumeWithException(e) }
                })
            }
            if (recording) delay(1000)
            val clip = if (recording) finishMotionRecording(shutterAt) else null
            android.util.Log.i("PB-Processing", "Photo ${i+1} motion: " +
                "startSucceeded=$recording clip=${clip?.file?.name ?: "MISSING"} " +
                "bytes=${clip?.file?.length() ?: 0L} shutterOffsetUs=${clip?.shutterUs ?: -1}")
            // Only a successful retake replaces its previous motion clip.
            while (motionClips.size <= i) motionClips.add(null)
            motionClips[i]?.file?.delete()
            motionClips[i] = clip
            return photo
        } catch (e: Exception) {
            if (recording) finishMotionRecording(android.os.SystemClock.elapsedRealtimeNanos())?.file?.delete()
            throw e
        }
    }




    // VideoView measures its own SurfaceView from the media aspect ratio. A generic
    // MATCH_PARENT layout can leave portrait/square video aligned toward the left.
    // Explicitly fit the media rectangle and center that rectangle in its pvBox.
    private fun centerMediaInPreview(target: View, box: FrameLayout, mediaW: Int, mediaH: Int) {
        if (mediaW <= 0 || mediaH <= 0) return
        val hadListener = target.tag != null
        target.tag = mediaW to mediaH
        fun place() {
            val (w, h) = (target.tag as? Pair<*, *>)?.let {
                (it.first as? Int ?: 0) to (it.second as? Int ?: 0)
            } ?: return
            if (w <= 0 || h <= 0) return
            val maxW = box.width - box.paddingLeft - box.paddingRight
            val maxH = box.height - box.paddingTop - box.paddingBottom
            if (maxW <= 0 || maxH <= 0) return
            val scale = minOf(maxW.toFloat() / w, maxH.toFloat() / h)
            val fittedW = maxOf(1, (w * scale).toInt())
            val fittedH = maxOf(1, (h * scale).toInt())
            val current = target.layoutParams as? FrameLayout.LayoutParams
            if (current == null || current.width != fittedW || current.height != fittedH || current.gravity != Gravity.CENTER) {
                target.layoutParams = FrameLayout.LayoutParams(fittedW, fittedH, Gravity.CENTER)
            }
        }
        box.post { place() }
        if (!hadListener) {
            box.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) place()
            }
        }
    }

    // Guest screens currently rebuild their views on selection. A post-layout scrollTo()
    // visibly paints the list at y=0 first, then jumps; restore BEFORE the first draw.
    private val guestScrollPositions = HashMap<String, Int>()
    private var activeGuestScroll: ScrollView? = null
    private var activeGuestScrollKey = ""
    private val pendingScrollRestores = java.util.WeakHashMap<ScrollView, ViewTreeObserver.OnPreDrawListener>()

    private fun scrollBeforeDraw(scroll: ScrollView, y: Int, restored: (() -> Unit)? = null) {
        val tree = scroll.viewTreeObserver
        pendingScrollRestores.remove(scroll)?.let { previous ->
            if (tree.isAlive) tree.removeOnPreDrawListener(previous)
        }
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val currentTree = scroll.viewTreeObserver
                if (currentTree.isAlive) currentTree.removeOnPreDrawListener(this)
                pendingScrollRestores.remove(scroll)
                // OnPreDraw happens after layout, before any pixels from the new list are shown.
                scroll.scrollTo(0, y.coerceAtLeast(0))
                restored?.invoke()
                return true
            }
        }
        pendingScrollRestores[scroll] = listener
        tree.addOnPreDrawListener(listener)
    }

    private fun guestScrollKey(): String = cur

    // ---- Guest workflow: the preview owns the larger left panel on every step.
    private fun guestPane(left: View, controls: View, back: () -> Unit,
                          nextText: String, next: () -> Unit, nextEnabled: Boolean = true,
                          rightShare: Float = 0.35f) {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(guestPanelPadding), u(guestPanelPadding), u(guestPanelPadding), u(guestPanelPadding))
        }
        val compactPortrait = UiKit.isCompact(this) &&
            resources.displayMetrics.heightPixels > resources.displayMetrics.widthPixels
        val columns = LinearLayout(this).apply {
            orientation = if (compactPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        val share = rightShare.coerceIn(0.25f, 0.45f)

        // The heading belongs to the LEFT pane. This allows the RIGHT pane to start at
        // the very top of the available content region and extend to the bottom.
        val leftPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(left, lp(-1, 0, 1f))
        }
        if (compactPortrait) {
            columns.addView(leftPane, lp(-1, 0, 0.42f).apply { bottomMargin = u(10f) })
        } else {
            columns.addView(leftPane, lp(0, -1, 1f - share).apply { rightMargin = u(12f) })
        }

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GuestGlass.panelBackground(this, GuestSkin.active, { backdropView }, cornerPx(guestCornerRadius))
            // Compact density in right-side controls without shrinking the media preview.
            val pad = if (small()) 9f else if (share < 0.31f) 12f else 16f
            setPadding(u(pad), u(pad), u(pad), u(pad))
        }
        // Record the actual current position before detaching the old screen. Do not
        // let its detach/layout callbacks overwrite the stored position with zero.
        activeGuestScroll?.takeIf { it.isAttachedToWindow }?.let { old ->
            if (activeGuestScrollKey.isNotBlank()) {
                guestScrollPositions[activeGuestScrollKey] = old.scrollY
                old.setOnScrollChangeListener(null)
            }
        }
        val scrollKey = guestScrollKey()
        val rightScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(controls)
        }
        right.addView(rightScroll, lp(-1, 0, 1f))
        activeGuestScroll = rightScroll
        activeGuestScrollKey = scrollKey
        val initialY = guestScrollPositions[scrollKey] ?: 0
        scrollBeforeDraw(rightScroll, initialY) {
            // Only begin tracking AFTER restoring the new view. Otherwise its initial
            // scrollY=0 could destroy the saved position during layout.
            guestScrollPositions[scrollKey] = rightScroll.scrollY
            rightScroll.setOnScrollChangeListener { _, _, y, _, _ ->
                guestScrollPositions[scrollKey] = y
            }
        }
        val actions = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            addView(btn("BACK", back).apply { typeface = Theme.serifBold },
                lp(0, -2, 1f).apply { rightMargin = u(8f) })
            addView(primaryBtn(nextText, next).apply {
                isEnabled = nextEnabled
                alpha = if (nextEnabled) 1f else .45f
            }, lp(0, -2, 1f))
        }
        right.addView(actions, lp(-1, -2).apply { topMargin = u(7f) })
        columns.addView(right,
            if (compactPortrait) lp(-1, 0, 0.58f) else lp(0, -1, share))
        page.addView(columns, lp(-1, 0, 1f))
        show(page)
    }

    /** The composed photo shown on the review and filter steps: floating with a shadow, or the old white card (SOLID look). */
    private fun framedPreview(f: JSONObject, picks: List<Int>, size: Int = 880): FrameLayout =
        FrameLayout(this).apply {
            val bmp = compose(f, picks, size, true)
            if (GuestSkin.active.look == GuestLook.SOLID) {
                background = round(guestPreviewColor, guestCornerRadius)
                clipToOutline = true
                addView(UiRoundedImageView(this@MainActivity, UiKit.pictureCornerDp(this@MainActivity)).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(bmp)
                }, FrameLayout.LayoutParams(-1, -1))
            } else {
                addView(GuestFloatingImage(this@MainActivity, GuestSkin.active, cornerPx(12f)).apply { setBitmap(bmp) },
                    FrameLayout.LayoutParams(-1, -1))
            }
        }

    // Step 1: arrange selected photos (one scrollable column, not a thumbnail grid).
    private fun review() {
        cur = "review"
        pvJob?.cancel()
        val f = frame ?: return
        val n = uniquePhotoCount(f)
        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tiles.addView(txt("Select $n photo${if (n == 1) "" else "s"} in slot order", 17f).apply {
            gravity = Gravity.START; typeface = Theme.serifBold
        }, lp(-1, -2).apply { bottomMargin = u(12f) })
        shots.forEachIndexed { i, shot ->
            val selected = i in sel
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = UiKit.shape(this@MainActivity,
                    if (selected) Theme.BRAND_BG else Theme.SURFACE_WHITE,
                    if (small()) 10f else 18f,
                    if (selected) Theme.SIDEBAR_BTN else UiKit.theme.palette.outline)
                val inset = UiKit.dp(this@MainActivity,
                    UiKit.pictureFramePaddingDp(this@MainActivity))
                setPadding(inset, inset, inset, inset)
                // Separate outer frame; the actual image has NO internal padding.
            }
            val picture = UiAspectFitRoundedImageView(this, UiKit.pictureCornerDp(this),
                shot.width.toFloat() / shot.height.coerceAtLeast(1)).apply {
                setImageBitmap(shot)
                scaleX = if (Net.flipFor(cameraKey)) -1f else 1f
                // Use all available column width while retaining the photograph's aspect ratio.
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                clipToOutline = true
                background = UiKit.shape(this@MainActivity, guestPreviewColor,
                    UiKit.pictureCornerDp(this@MainActivity))

            }
            val pictureHolder = FrameLayout(this).apply {
                contentDescription = "Select captured photograph ${i + 1}"
                setOnClickListener {
                    if (selected) sel.remove(i)
                    else if (sel.size < n) sel.add(i)
                    else { sel.removeAt(sel.lastIndex); sel.add(i) }
                    review()
                }
                // Fill the full width of the right-side picture list. The Bitmap decides
                // the height through adjustViewBounds; no hardcoded narrow thumbnail.
                addView(picture, FrameLayout.LayoutParams(-1, -2))
                if (selected) addView(FrameLayout(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL; setColor(Theme.SIDEBAR_BTN)
                    }
                    addView(icon(Icons.CHECK, 17f, Theme.TEXT_DARK),
                        FrameLayout.LayoutParams(u(17f), u(17f), Gravity.CENTER))
                }, FrameLayout.LayoutParams(u(32f), u(32f), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, u(8f), u(8f), 0)
                })
            }
            tile.addView(pictureHolder, lp(-1, -2))
            tile.addView(btn("Retake") {
                pvJob?.cancel()
                gradeThumbnailCache.clear()
                fun captureAgain() {
                    job = scope.launch {
                        try { shots[i] = snap(i) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { toast("Retake failed: ${e.message}") }
                        review()
                    }
                }
                if (activePreview == null) startCam(fail = {
                    toast("Camera could not reopen for retake"); review()
                }, done = { captureAgain() })
                else captureAgain()
            }.apply {
                textSize = 12f
                minHeight = 0; minimumHeight = 0
                minWidth = 0; minimumWidth = 0
                background = UiKit.shape(this@MainActivity, Theme.BRAND_BG,
                    if (small()) 6f else 10f)
                setPadding(u(12f), u(4f), u(12f), u(4f))
            }, lp(-2, -2).apply { topMargin = u(4f); bottomMargin = u(4f) })
            tiles.addView(tile, lp(-1, -2).apply { bottomMargin = u(8f) })
        }
        guestPane(framedPreview(f, sel.toList()), tiles,
            back = { job?.cancel(); pvJob?.cancel(); closeCam(); frameScreen() },
            nextText = "NEXT", next = {
                if (sel.size == n) filterScreen() else toast("Select all $n photographs")
            }, nextEnabled = sel.size == n, rightShare = 0.28f)
    }

    // Step 2: filter presets, previewed on the same session portrait.
    private fun filterScreen() {
        cur = "filter"
        pvJob?.cancel()
        val f = frame ?: return
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        controls.addView(txt("Filter intensity", 18f).apply {
            gravity = Gravity.START; typeface = Theme.serifBold
        }, lp(-1, -2))
        controls.addView(UiControls.slider(this).apply {
            max = 100; progress = (gradeStrength * 100f).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val next = (bar?.progress ?: 85) / 100f
                    if (next != gradeStrength) { gradeStrength = next; gradeThumbnailCache.clear(); filterScreen() }
                }
            })
        }, lp(-1, -2).apply { bottomMargin = u(14f) })
        controls.addView(txt("Choose a look", 17f).apply {
            gravity = Gravity.START; typeface = Theme.serifBold
        }, lp(-1, -2))
        val source = shots.getOrNull(sel.firstOrNull() ?: 0)
        val flipThumb = effectiveMirror()
        val presetItems = PhotoGrade.presets.map { preset ->
            val bmp = source?.let { shot ->
                val key = "${System.identityHashCode(shot)}:${preset.id}:${gradeStrength}:$flipThumb"
                gradeThumbnailCache.getOrPut(key) {
                    val scale = minOf(1f, 320f / maxOf(shot.width, shot.height))
                    val w = maxOf(1, (shot.width * scale).toInt())
                    val h = maxOf(1, (shot.height * scale).toInt())
                    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        colorFilter = PhotoGrade.colorFilter(preset.id, gradeStrength)
                    }
                    val cv = Canvas(out)
                    if (flipThumb) {
                        cv.translate(w.toFloat(), 0f)
                        cv.scale(-1f, 1f)
                    }
                    cv.drawBitmap(shot, null, Rect(0, 0, w, h), paint)
                    out
                }
            }

            val isSelected = preset.id == selectedGrade
            val ratio = bmp?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: 0.75f

            card(8f, 6f).apply {
                // Highlight the active preset clearly
                alpha = if (isSelected) 1f else 0.75f

                addView(UiRoundedImageView(this@apply.context, UiKit.pictureCornerDp(this@apply.context)).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    if (bmp != null && !bmp.isRecycled) {
                        setImageBitmap(bmp)
                    } else {
                        background = round(Theme.SURFACE_WHITE, 10f)
                        minimumHeight = u(100f / ratio)
                    }
                }, lp(-1, -2))

                addView(tv(preset.title, 13f, Theme.TEXT_DARK, if (isSelected) Theme.serifBold else Theme.serif).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_HORIZONTAL
                }, lp(-1, -2).apply { topMargin = u(6f) })

                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (!isSelected) {
                        selectedGrade = preset.id
                        filterScreen()
                    }
                }
            }
        }
        controls.addView(UiImageGallery.columns(this, presetItems, columns = 2, gapDp = 8f,
            maxItemWidthDp = 156f), lp(-1, -2))
        // A separate mirror control, not a small full-width text button underneath the presets.
        val mirrorSwitch = UiControls.toggle(this).apply {
            text = ""
            contentDescription = "Mirror photograph"
            isChecked = mirrorEnabled
            setOnCheckedChangeListener { _, checked ->
                if (mirrorEnabled != checked) {
                    mirrorEnabled = checked
                    filterScreen()
                }
            }
        }
        val mirrorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = round(Theme.SURFACE_WHITE, guestCornerRadius)
            setPadding(u(20f), u(20f), u(20f), u(20f))
            addView(txt("⇄", 30f), lp(u(42f), -2).apply { rightMargin = u(10f) })
            addView(txt("Mirror photo", 17f).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                typeface = Theme.serifBold
            }, lp(0, -2, 1f))
            addView(mirrorSwitch, lp(-2, -2))
            isClickable = true
            setOnClickListener { mirrorSwitch.isChecked = !mirrorSwitch.isChecked }
        }
        controls.addView(mirrorRow, lp(-1, -2).apply { topMargin = u(10f) })
        guestPane(framedPreview(f, sel.toList()), controls,
            back = { review() }, nextText = "NEXT", next = {
                // The confirmed frame arrangement + grade are now stable: save, then build Live Photo and GIF in the background.
                startFinish()
            })
    }





    // Export within the admin-selected resolution envelope and the advertised
    // maximum JPEG/UVC camera input size. Frame aspect ratio is retained.
    private fun stillExportWidth(f: JSONObject): Int {
        val frameSize = frameSourceDimensions(f)
        val tier = outputResolution.effectiveTier(outputResolution.jpegHeight, currentCameraMaximum())
        return outputResolution.fittedSize(frameSize.width, frameSize.height, tier,
            currentCameraMaximum()).width
    }
    // ---- Finishing a guest session.
    // 1. startFinish()   : filter step NEXT -> "Saving" screen
    // 2. finishSession() : composes + saves photo.jpg, thumb.jpg, raw*.jpg, meta.json and processing.json, then opens the
    //                      result screen straight away (the QR works as soon as the tunnel is up)
    // 3. runOutputs()    : in the background, builds the slideshow GIF and the Live Photo and drops them into the same
    //                      session folder as each one finishes (the download page and result screen pick them up)
    private fun startFinish() {
        val f = frame ?: return
        chosen.clear(); chosen.add(f to sel.toList())
        pvJob?.cancel()
        cur = "busy"
        show(View(this))
        showBusy("Sabar ya kak, fotonya lagi disiapin...")
        finishSession()
    }

    /** Private copy for the background job, shrunk when bigger than the video/GIF will ever need. */
    private fun ownedCopy(b: Bitmap, maxSide: Int): Bitmap {
        val side = maxOf(b.width, b.height)
        if (side > maxSide) {
            val s = maxSide.toFloat() / side
            return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
        }
        return b.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("Out of memory while preparing the background job")
    }

    private fun finishSession() {
        // CameraX unbindAll() must run on the main/UI thread.
        closeCam()
        val (mainFrame, picks) = chosen.first()
        // What this session will get. Decided here, on the UI thread, from the guest's own choices.
        val clipsOk = motionClips.size >= shots.size && shots.indices.all { motionClips.getOrNull(it)?.file?.isFile == true }
        val wantLive = clipsOk
        val wantGif = shots.size >= 2                       // a slideshow needs more than one picture
        val gifFrameChoice = if (wantGif) GifFrames.policy.frameFor(ev!!, mainFrame) else null   // null = plain GIF
        val gradeId = selectedGrade; val gradeLevel = gradeStrength; val mirrored = effectiveMirror()
        val videoSize = liveVideoDimensions(mainFrame)
        bg {
        val id = Net.rid(); val q = Net.sessionsRoot(); val tmp = File(q, ".$id").apply { mkdirs() }
        try {
        val totalStart = android.os.SystemClock.elapsedRealtime()
        var first: Bitmap? = null
        chosen.forEachIndexed { idx, (f, picks2) ->
            val out = compose(f, picks2, stillExportWidth(f))
            try {
                // Save the full-resolution composite; only display/QR thumbnails are scaled.
                val stillFile = File(tmp, if (idx == 0) "photo.jpg" else "photo${idx + 1}.jpg")
                stillFile.outputStream().use {
                    if (!out.compress(Bitmap.CompressFormat.JPEG, 95, it))
                        throw IOException("Could not encode full-resolution JPEG")
                }
                android.util.Log.i("PB-Processing", "Still JPEG ${out.width}x${out.height} bytes=${stillFile.length()}")
                if (idx == 0) {
                    // Do not retain a full-size output bitmap solely for the result screen.
                    val previewWidth = minOf(1200, out.width)
                    first = Bitmap.createScaledBitmap(out, previewWidth,
                        (previewWidth.toLong() * out.height / out.width).toInt().coerceAtLeast(1), true)
                    val thumb = Bitmap.createScaledBitmap(out, 300,
                        (300L * out.height / out.width).toInt().coerceAtLeast(1), true)
                    try {
                        File(tmp, "thumb.jpg").outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 70, it) }
                    } finally {
                        if (thumb !== out && thumb !== first) thumb.recycle()
                    }
                }
            } finally {
                if (out !== first) out.recycle()
            }
        }
        // Originals follow the camera's orientation setting (not the guest's mirror button), so they look natural.
        val flipRaw = Net.flipFor(cameraKey)
        shots.forEachIndexed { i, b ->
            val src = if (flipRaw) flipHorizontal(b) else b
            try { File(tmp, "raw${i + 1}.jpg").outputStream().use { src.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
            finally { if (src !== b) src.recycle() }
        }
        File(tmp, "processing.json").writeText(JSONObject()
            .put("live", if (wantLive) "pending" else "none").put("gif", if (wantGif) "pending" else "none").toString())
        File(tmp, "meta.json").writeText(JSONObject()
            .put("eventId", ev!!.getString("id"))
            .put("frameId", mainFrame.getString("id"))
            .put("rawCount", shots.size).put("photoCount", chosen.size)
            .put("created", Net.now()).toString())
        if (!tmp.renameTo(File(q, id))) throw IOException("Could not preserve the session locally")   // from here on the QR link works

        // Hand the shots and the motion clips over to the background job, then clear the guest's own state.
        val job = if (wantLive || wantGif) {
            val maxSide = maxOf(videoSize.width, videoSize.height, 1280)
            val owned = shots.map { ownedCopy(it, maxSide) }
            val clips = motionClips.toList(); motionClips.clear()   // the job deletes the clip files when it is done
            OutputJob(id, ev!!, mainFrame, picks, owned, clips, gradeId, gradeLevel, mirrored,
                wantLive, wantGif, gifFrameChoice, videoSize.width, videoSize.height)
        } else null
        discardMotionClips()
        android.util.Log.i("PB-Processing", "session $id saved in ${android.os.SystemClock.elapsedRealtime() - totalStart}ms live=$wantLive gif=$wantGif")
        val shown = first!!
        hideBusy()
        runOnUiThread {
            result(id, shown)
            if (job != null) SessionOutputs.submit { runOutputs(job) }
        }
        } catch (e: Exception) {
            // Nothing was handed over yet, so the guest can try again from the filter screen.
            tmp.deleteRecursively()
            hideBusy()
            toast("Could not save your photos: ${e.message}")
            runOnUiThread { if (guest) filterScreen() }
        }
        }
    }

    /** Runs on the single background thread: GIF first (quick), then the Live Photo. Each result appears as soon as it is ready. */
    private fun runOutputs(job: OutputJob) {
        val dir = Net.sessionDir(job.id)
        val phases = LinkedHashMap<String, Long>()
        val t0 = android.os.SystemClock.elapsedRealtime()
        try {
            if (job.wantGif) {
                val s = android.os.SystemClock.elapsedRealtime()
                try { buildGif(job, dir); Net.setOutputState(job.id, "gif", "done") }
                catch (e: Exception) {
                    android.util.Log.e("PB-Processing", "GIF failed", e)
                    File(dir, "gif.gif.tmp").delete(); Net.setOutputState(job.id, "gif", "failed")
                }
                phases["gif"] = android.os.SystemClock.elapsedRealtime() - s
            }
            if (job.wantLive) {
                val s = android.os.SystemClock.elapsedRealtime()
                try { buildLive(job, dir); Net.setOutputState(job.id, "live", "done") }
                catch (e: Exception) {
                    android.util.Log.e("PB-Processing", "Live Photo failed", e)
                    File(dir, "live.mp4.tmp").delete(); Net.setOutputState(job.id, "live", "failed")
                }
                phases["live"] = android.os.SystemClock.elapsedRealtime() - s
            }
        } finally {
            job.clips.forEach { it?.file?.delete() }
            job.shots.forEach { if (!it.isRecycled) it.recycle() }
            try {
                val line = "${java.util.Date()} id=${job.id} shots=${job.shots.size} background " +
                    phases.entries.joinToString(" ") { "${it.key}=${it.value}ms" } + " total=${android.os.SystemClock.elapsedRealtime() - t0}ms"
                val log = File(filesDir, "photobooth-processing-times.log")
                val previous = if (log.isFile) log.readLines().takeLast(49) else emptyList()
                log.writeText((previous + line).joinToString("\n", postfix = "\n"))
                android.util.Log.i("PB-Processing", line)
            } catch (_: Exception) { }
        }
    }

    private fun buildGif(job: OutputJob, dir: File) {
        val gf = job.gifFrame
        val slides = job.shots.indices.map { i ->
            if (gf != null) compose(gf, listOf(i), 800, sources = job.shots, gradeId = job.gradeId, gradeLevel = job.gradeLevel, mirrored = job.mirrored)
            else GifFrames.plainFrame(job.shots[i], 800, job.gradeId, job.gradeLevel, job.mirrored)
        }
        try {
            val tmp = File(dir, "gif.gif.tmp")
            tmp.writeBytes(Gif.encode(slides, 700))
            if (!tmp.renameTo(File(dir, "gif.gif"))) throw IOException("Could not store the GIF")
        } finally { slides.forEach { if (!it.isRecycled) it.recycle() } }
    }

    private fun buildLive(job: OutputJob, dir: File) {
        val tmp = File(dir, "live.mp4.tmp")
        val overlay = frameBmp(job.mainFrame, job.videoWidth)
        try {
            FramedLiveVideo.encode(
                destination = tmp, width = job.videoWidth, height = job.videoHeight,
                rawPhotos = job.shots, usedPhotoIndices = job.picks.toSet(), clips = job.clips
            ) { currentFrames ->
                val image = compose(job.mainFrame, job.picks, job.videoWidth, sources = currentFrames,
                    gradeId = job.gradeId, gradeLevel = job.gradeLevel, mirrored = job.mirrored, frameOverlay = overlay)
                if (image.height == job.videoHeight) image else {
                    val resized = Bitmap.createScaledBitmap(image, job.videoWidth, job.videoHeight, true)
                    image.recycle(); resized
                }
            }
        } finally { if (job.videoWidth > 700) overlay.recycle() }   // narrow overlays live in the shared frame cache
        if (!tmp.isFile || tmp.length() == 0L) throw IOException("Live Photo file is empty")
        if (!tmp.renameTo(File(dir, "live.mp4"))) throw IOException("Could not store the Live Photo")
    }

    private fun flipHorizontal(b: Bitmap): Bitmap = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { preScale(-1f, 1f) }, false)
    // Compositing happens on the tablet: cover-crop each chosen shot into its slot, then draw the frame on top.
    private fun frameBmp(f: JSONObject, w: Int): Bitmap {
        val key = f.getString("id") + "@" + w
        synchronized(frameCache) { frameCache[key] }?.let { return it }
        val path = Net.imgFile("f_" + f.getString("id")).path
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o)
        var sm = 1; while (o.outWidth / (sm * 2) >= w) sm *= 2
        val b = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sm }) ?: throw IOException("Frame image missing: sync first")
        if (w <= 700) synchronized(frameCache) { frameCache[key] = b }
        return b
    }
    // cover-crop each chosen shot into its slot, then draw the frame on top. preview = true also draws numbered grey boxes for empty slots.
    private fun compose(f: JSONObject, picks: List<Int>, W: Int = 1200, preview: Boolean = false,
                        sources: List<Bitmap> = shots,
                        gradeId: String = selectedGrade, gradeLevel: Float = gradeStrength,
                        mirrored: Boolean = effectiveMirror(),
                        frameOverlay: Bitmap? = null): Bitmap {
        val fb = frameOverlay ?: frameBmp(f, W)

        val H = W * fb.height / fb.width; val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888); val cv = Canvas(out); cv.drawColor(Color.WHITE)
        val pt = Paint(Paint.FILTER_BITMAP_FLAG)
        val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PhotoGrade.colorFilter(gradeId, gradeLevel)
        }
        val sl = f.optJSONArray("slots"); val n = maxOf(1, sl?.length() ?: 0)
        for (k in 0 until n) {
            val s = if (sl != null && sl.length() > 0) sl.getJSONObject(k) else JSONObject("""{"x":0.1,"y":0.1,"w":0.8,"h":0.8,"r":0}""")
            val w = (s.getDouble("w") * W).toFloat(); val h = (s.getDouble("h") * H).toFloat()
            cv.save(); cv.translate((s.getDouble("x") * W).toFloat() + w / 2, (s.getDouble("y") * H).toFloat() + h / 2); cv.rotate(s.optDouble("r", 0.0).toFloat())
            cv.clipRect(-w / 2, -h / 2, w / 2, h / 2)
            val source = s.optInt("source", -1).let { if (it >= 0) it else k }
            if (source < picks.size && picks[source] in sources.indices) {
                val p = sources[picks[source]]; val sc = maxOf(w / p.width, h / p.height); val sw = (w / sc).toInt().coerceAtLeast(1); val sh = (h / sc).toInt().coerceAtLeast(1)
                val l = (p.width - sw) / 2; val t = (p.height - sh) / 2
                cv.save()
                if (mirrored) cv.scale(-1f, 1f)
                cv.drawBitmap(p, Rect(l, t, l + sw, t + sh), RectF(-w / 2, -h / 2, w / 2, h / 2), imagePaint)
                cv.restore()
            } else if (preview) {
                cv.drawColor(Color.rgb(222, 216, 196))
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(128, 100, 100); textSize = minOf(w, h) * 0.4f; textAlign = Paint.Align.CENTER }
                cv.drawText("${k + 1}", 0f, tp.textSize / 3f, tp)
            }
            cv.restore()
        }
        cv.drawBitmap(fb, null, Rect(0, 0, W, H), pt)
        if (frameOverlay == null && W > 700) fb.recycle() // Caller owns its reusable overlay
        return out
    }
    private fun qr(t: String): Bitmap {
        val m = QRCodeWriter().encode(t, BarcodeFormat.QR_CODE, 512, 512); val b = Bitmap.createBitmap(512, 512, Bitmap.Config.RGB_565)
        for (x in 0 until 512) for (y in 0 until 512) b.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return b
    }
    // Step 4: manual swipe results on the left; QR and print status on the right.
    // The files are already on the tablet; the QR code appears as soon as the tunnel is online.
    private fun result(id: String, photo: Bitmap) {
        cur = "result"
        resultJob?.cancel()
        resultVideo?.stopPlayback(); resultVideo = null
        val dir = Net.sessionDir(id)
        // The photo is always there. Live Photo and GIF are built in the background (see runOutputs): while one is
        // still pending it gets a "being prepared" slide, and the slides refresh by themselves when it finishes.
        fun outputsNow(): MutableList<String> {
            val l = mutableListOf("photo")
            for ((kind, file) in listOf("live" to "live.mp4", "gif" to "gif.gif"))
                if (File(dir, file).isFile || Net.outputStates(id)[kind] == "pending") l.add(kind)
            return l
        }
        fun signatureNow() = outputsNow().joinToString(",") + "|" + Net.outputStates(id) + "|" + File(dir, "live.mp4").isFile + File(dir, "gif.gif").isFile
        var options = outputsNow()
        var shownSignature = signatureNow()
        var current = 0
        val mediaRadius = cornerPx(12f)
        val roundedOutline = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, mediaRadius)
            }
        }
        val mediaBox = FrameLayout(this).apply { elevation = 0f; background = null }
        val picture = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            outlineProvider = roundedOutline
            clipToOutline = true
        }
        val movie = VideoView(this).apply {
            visibility = View.GONE
            outlineProvider = roundedOutline
            clipToOutline = true
        }
        val pendingNote = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE
            background = round(Color.argb(205, 255, 255, 255), 24f)
            setPadding(u(28f), u(22f), u(28f), u(22f))
            addView(UiFeedback.spinner(this@MainActivity), lp(u(54f), u(54f)))
            addView(txt("", 18f).apply { tag = "pendingText"; gravity = Gravity.CENTER }, lp(-2, -2).apply { topMargin = u(14f) })
        }
        mediaBox.addView(picture, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        mediaBox.addView(movie, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        mediaBox.addView(pendingNote, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        val dots = LinearLayout(this).apply { gravity = Gravity.CENTER }
        var animatedGif: android.graphics.drawable.AnimatedImageDrawable? = null
        fun renderSlide(slideDirection: Int = 0) {
            try { movie.stopPlayback() } catch (_: Exception) {}
            resultVideo = null
            animatedGif?.stop(); animatedGif = null
            movie.visibility = View.GONE
            picture.visibility = View.VISIBLE
            picture.setImageDrawable(null)
            pendingNote.visibility = View.GONE
            val kind = options[current]
            val ready = when (kind) { "live" -> File(dir, "live.mp4").isFile; "gif" -> File(dir, "gif.gif").isFile; else -> true }
            when (if (ready) kind else "pending") {
                "pending" -> {
                    picture.setImageBitmap(photo)
                    centerMediaInPreview(picture, mediaBox, photo.width, photo.height)
                    pendingNote.visibility = View.VISIBLE
                    pendingNote.findViewWithTag<TextView>("pendingText")?.text =
                        if (kind == "live") "Sebentar ya, Live photo kamu lagi disiapin..." else "Sebentar ya, Gif slideshow kamu lagi disiapin..."
                }
                "live" -> {
                    movie.visibility = View.VISIBLE
                    picture.visibility = View.GONE
                    movie.setOnErrorListener { _, _, _ ->
                        movie.visibility = View.GONE
                        picture.visibility = View.VISIBLE
                        picture.setImageBitmap(photo)
                        centerMediaInPreview(picture, mediaBox, photo.width, photo.height)
                        true
                    }
                    movie.setOnPreparedListener { mp ->
                        if (cur == "result" && options[current] == "live") {
                            mp.isLooping = true
                            centerMediaInPreview(movie, mediaBox, mp.videoWidth, mp.videoHeight)
                            movie.start()
                        }
                    }
                    resultVideo = movie
                    movie.setVideoURI(Uri.fromFile(File(dir, "live.mp4")))
                }
                "gif" -> {
                    val gif = File(dir, "gif.gif")
                    if (Build.VERSION.SDK_INT >= 28) {
                        try {
                            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(gif))
                            picture.setImageDrawable(drawable)
                            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: photo.width
                            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: photo.height
                            centerMediaInPreview(picture, mediaBox, w, h)
                            if (drawable is android.graphics.drawable.AnimatedImageDrawable) {
                                animatedGif = drawable; drawable.start()
                            }
                        } catch (_: Exception) {
                            picture.setImageBitmap(photo)
                            centerMediaInPreview(picture, mediaBox, photo.width, photo.height)
                        }
                    } else {
                        picture.setImageBitmap(photo)
                        centerMediaInPreview(picture, mediaBox, photo.width, photo.height)
                    }
                }
                else -> {
                    picture.setImageBitmap(photo)
                    centerMediaInPreview(picture, mediaBox, photo.width, photo.height)
                }
            }
            if (slideDirection != 0) {
                val incoming: View = if (kind == "live" && ready) movie else picture
                incoming.animate().cancel()
                incoming.translationX = u(22f * slideDirection).toFloat()
                incoming.alpha = 0f
                incoming.animate().translationX(0f).alpha(1f).setDuration(240L)
                    .setInterpolator(DecelerateInterpolator()).start()
            } else {
                picture.alpha = 1f; picture.translationX = 0f
                movie.alpha = 1f; movie.translationX = 0f
            }
            dots.removeAllViews()
            options.forEachIndexed { i, k ->
                dots.addView(View(this).apply {
                    background = round(if (i == current) Theme.SIDEBAR_BTN else Theme.TEXT_DARK, 8f)
                    alpha = if (i == current) 1f else .35f
                    contentDescription = "$k result ${i + 1} of ${options.size}"
                }, lp(u(if (i == current) 24f else 9f), u(7f)).apply {
                    setMargins(u(5f), 0, u(5f), 0)
                })
            }
        }
        // Transparent swipe surface: animation never moves automatically.
        var downX = 0f
        mediaBox.addView(View(this).apply {
            isClickable = true
            contentDescription = "Swipe left or right to view session outputs"
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = event.x; true }
                    MotionEvent.ACTION_UP -> {
                        val distance = event.x - downX
                        if (options.size > 1 && kotlin.math.abs(distance) > dp(36)) {
                            val direction = if (distance < 0) 1 else -1
                            current = (current + if (direction == 1) 1 else options.size - 1) % options.size
                            renderSlide(direction)
                        }
                        true
                    }
                    else -> true
                }
            }
        }, FrameLayout.LayoutParams(-1, -1))
        val previewColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(mediaBox, lp(-1, 0, 1f))
            addView(dots, lp(-1, -2).apply { topMargin = u(15f) })
        }
        renderSlide()

        var tunnelUp = Tunnel.online
        val printMax = Net.printMax(id)
        var printUsed = Net.printUsed(id)
        var copies = 0
        var tab = "qr"
        var sendingPrint = false
        var printButton: Button? = null
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        controls.addView(tabBar, lp(-1, -2))
        controls.addView(body, lp(-1, -2).apply { topMargin = u(10f) })
        fun renderControls() {
            // Preserve scroll across QR/Print content replacement without a visible
            // post-draw jump to an old position.
            val resultScroll = activeGuestScroll?.takeIf { activeGuestScrollKey == "result" }
            val previousY = resultScroll?.scrollY
            printButton = null
            tabBar.removeAllViews()
            fun addTab(title: String, ico: String, selected: Boolean, kind: String) {
                val t = LinearLayout(this).apply {
                    gravity = Gravity.CENTER
                    background = round(if (selected) Theme.SIDEBAR_BTN else Theme.SURFACE_WHITE, guestCornerRadius)
                    setPadding(u(14f), u(16f), u(14f), u(16f))
                    isClickable = true
                    setOnClickListener { tab = kind; renderControls() }
                    addView(icon(ico, 21f, Theme.TEXT_DARK), lp(u(21f), u(21f)).apply { rightMargin = u(6f) })
                    addView(txt(title, 15f).apply { typeface = Theme.serifBold })
                }
                tabBar.addView(t, lp(0, -2, 1f).apply { rightMargin = u(5f) })
            }
            addTab("QR Code", Icons.LINK, tab == "qr", "qr")
            addTab("Print", Icons.PRINT, tab == "print", "print")
            body.removeAllViews()
            if (tab == "qr") {
                if (tunnelUp && Net.publicUrl().isNotBlank()) {
                    body.addView(UiRoundedImageView(this, UiKit.pictureCornerDp(this)).apply {
                        setImageBitmap(qr("${Net.publicUrl().trimEnd('/')}/d/$id"))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        background = round(Color.WHITE, UiKit.pictureCornerDp(this@MainActivity))
                        clipToOutline = true
                        contentDescription = "Download QR code"
                    }, lp(u(205f), u(205f)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    })
                    body.addView(txt("Pindai kode QR Untuk Download Foto kamu!", 17f),
                        lp(-1, -2).apply { topMargin = u(12f) })
                } else {
                    body.addView(UiFeedback.spinner(this), lp(u(60f), u(60f)))
                    body.addView(txt(if (Tunnel.state == "Connecting" || Tunnel.state == "Starting") "Getting your download link ready..."
                        else "The download link is offline (${Tunnel.state})", 17f), lp(-1, -2).apply { topMargin = u(18f) })
                    body.addView(txt("Your photos are saved on the tablet. The QR code appears as soon as the link is online.", 14f),
                        lp(-1, -2).apply { topMargin = u(12f) })
                }
            } else {
                if (printMax == 0 || !Net.printerReady()) {
                    body.addView(txt(if (printMax == 0) "Printing is not available for this event." else "Printing is not set up on this tablet.", 17f),
                        lp(-1, -2).apply { topMargin = u(18f) })
                } else {
                    val remaining = (printMax - printUsed).coerceAtLeast(0)
                    copies = copies.coerceIn(0, remaining)
                    body.addView(txt("Print copies", 20f).apply { typeface = Theme.serifBold })
                    body.addView(txt("$remaining of $printMax remaining", 14f),
                        lp(-1, -2).apply { topMargin = u(7f) })
                    val step = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                    val number = txt("$copies", 26f).apply { typeface = Theme.serifBold }
                    step.addView(circleBtn(Icons.CHEVRON_LEFT, 44f) {
                        if (copies > 0) {
                            copies--
                            number.text = "$copies"
                            printButton?.let { it.isEnabled = copies > 0 && !sendingPrint; it.alpha = if (it.isEnabled) 1f else 0.27f }
                        }
                    }, lp(u(44f), u(44f)))
                    step.addView(number, lp(u(78f), -2))
                    step.addView(circleBtn(Icons.CHEVRON_RIGHT, 44f) {
                        if (copies < remaining) {
                            copies++
                            number.text = "$copies"
                            printButton?.let { it.isEnabled = copies > 0 && !sendingPrint; it.alpha = if (it.isEnabled) 1f else 0.27f }
                        }
                    }, lp(u(44f), u(44f)))
                    body.addView(step, lp(-2, -2).apply { topMargin = u(18f) })
                    val printNow = btn(if (sendingPrint) "SENDING..." else "PRINT") {
                        if (copies <= 0 || sendingPrint) return@btn
                        sendingPrint = true
                        val amount = copies
                        renderControls()
                        bg {
                            val (code, remainingNow) = try { Net.print(id, amount) } catch (_: IOException) { -1 to -1 }
                            runOnUiThread {
                                sendingPrint = false
                                if (code == 200) {
                                    printUsed = printMax - remainingNow
                                    toast("Sent $amount cop${if (amount == 1) "y" else "ies"} to print")
                                } else if (code == 409) {
                                    printUsed = (printMax - remainingNow).coerceAtLeast(0)
                                    toast("Print limit reached")
                                } else if (code == -1) toast("The print host is not reachable")
                                else toast("The print host refused the job ($code)")
                                if (cur == "result") renderControls()
                            }
                        }
                    }.apply {
                        typeface = Theme.serifBold
                        val printerIcon = IconDrawable(Icons.PRINT, Theme.TEXT_DARK).apply {
                            setBounds(0, 0, u(20f), u(20f))
                        }
                        setCompoundDrawablesRelative(printerIcon, null, null, null)
                        compoundDrawablePadding = u(8f)
                        isEnabled = remaining > 0 && copies > 0 && !sendingPrint
                        alpha = if (isEnabled) 1f else 0.27f
                    }
                    printButton = printNow
                    body.addView(printNow, lp(-1, -2).apply { topMargin = u(12f) })
                }
            }
            if (resultScroll != null && previousY != null) {
                scrollBeforeDraw(resultScroll, previousY)
            }
        }
        renderControls()
        guestPane(previewColumn, controls,
            back = { startScreen() }, nextText = "FINISH", next = { startScreen() })
        resultJob = scope.launch {
            // The files are already on the tablet; the only thing to wait for is the tunnel.
            while (isActive && cur == "result") {
                val up = Tunnel.online
                if (up != tunnelUp) { tunnelUp = up; renderControls() }
                // A Live Photo or GIF finished (or failed) in the background: refresh the slides.
                val sig = signatureNow()
                if (sig != shownSignature) {
                    shownSignature = sig
                    val keep = options.getOrNull(current)
                    options = outputsNow()
                    current = options.indexOf(keep).let { if (it >= 0) it else 0 }
                    renderSlide()
                }
                delay(1000)
            }
        }
    }

    // ===================================================================================================
    // Design kit + admin screens, built from the Figma design (1280 x 800 canvas).
    // u(x) turns a design pixel into screen pixels. Fonts: Cormorant Garamond (serif), Lexend (sans).
    // ===================================================================================================
    internal fun u(x: Float) = (x * k).toInt()
    internal fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    internal fun tv(text: String, size: Float, color: Int, face: Typeface = Theme.serif) = TextView(this).apply {
        this.text = text; setTextSize(TypedValue.COMPLEX_UNIT_PX, size * k); setTextColor(color); typeface = face; includeFontPadding = false
    }
    private fun round(color: Int, r: Float, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = if (UiKit.isCompact(this@MainActivity))
            UiKit.dp(this@MainActivity, UiKit.cornerDp(this@MainActivity, r)).toFloat()
        else r * k
        if (stroke != 0) setStroke(maxOf(1, u(1.5f)), stroke)
    }
    private fun icon(path: String, size: Float, color: Int) = ImageView(this).apply { setImageDrawable(IconDrawable(path, color)); layoutParams = ViewGroup.LayoutParams(u(size), u(size)) }
    internal fun txt(t: String, s: Float = 22f) = TextView(this).apply {
        text = t
        textSize = if (UiKit.isCompact(this@MainActivity)) s * 0.84f else s
        gravity = Gravity.CENTER
        setTextColor(Theme.TEXT_DARK)
        typeface = Theme.serif
    }
    internal fun btn(t: String, f: () -> Unit): Button = UiButtons.create(
        this, t, UiButtonRole.SECONDARY, UiButtonSize.DEFAULT, f)
    private fun primaryBtn(t: String, f: () -> Unit): Button = UiButtons.create(
        this, t, UiButtonRole.PRIMARY, UiButtonSize.DEFAULT, f)
    internal fun pill(text: String, size: Float = 20f, ico: String? = null,
                     bold: Boolean = false, dark: Boolean = false,
                     iconRight: Boolean = false, onClick: () -> Unit): LinearLayout =
        UiChips.action(this, text, ico?.let { IconDrawable(it, Theme.TEXT_DARK) },
            emphasized = bold || dark, iconTrailing = iconRight,
            textSizeSp = (size * k / resources.displayMetrics.scaledDensity).coerceIn(12f, 25f),
            onClick = onClick)
    private fun circleBtn(ico: String, d: Float = 34f, onClick: () -> Unit): View =
        UiButtons.icon(this, IconDrawable(ico, Theme.TEXT_DARK), "Action",
            UiButtonRole.ICON, if (d >= 48f) UiButtonSize.LARGE else UiButtonSize.DEFAULT, onClick)
    private fun eventActionIcon(iconPath: String, description: String,
                                sizeDp: Float = 35f, iconDp: Float = 17f,
                                emphasized: Boolean = false, onClick: () -> Unit): View =
        FrameLayout(this).apply {
            background = UiKit.ripple(this@MainActivity,
                if (emphasized) Theme.SIDEBAR_BTN else Theme.SURFACE_WHITE, 10f,
                if (emphasized) null else UiKit.theme.palette.outline)
            isClickable = true
            isFocusable = true
            contentDescription = description
            val side = UiKit.dp(this@MainActivity, iconDp)
            addView(ImageView(this@MainActivity).apply {
                setImageDrawable(IconDrawable(iconPath, Theme.TEXT_DARK))
            }, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
            val outside = UiKit.dp(this@MainActivity, sizeDp)
            minimumWidth = outside
            minimumHeight = outside
            setOnClickListener { onClick() }
        }
    internal fun card(r: Float = 16f, pad: Float = 10f): LinearLayout =
        UiPrimitives.surface(this, pad, r, Theme.BRAND_BG, null).apply {
            elevation = u(3f).toFloat()
        }
    internal fun ratioImg(ratio: Float, r: Float = 10f) = UiRatioImageView(this, ratio, r * k).apply { setBackgroundColor(Theme.PREVIEW) }
    internal fun field(hintText: String, numeric: Boolean = false): EditText = UiPrimitives.input(this, hintText, numeric)
    internal fun dropdown(current: String, options: List<Pair<String, String>>,
                         onSelect: (String) -> Unit): View {
        val label = tv(current, 20f, Theme.TEXT_DARK)
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.ripple(this@MainActivity, Theme.SURFACE_WHITE, 14f,
                UiKit.theme.palette.outline)
            setPadding(u(16f), u(9f), u(12f), u(9f))
            minimumHeight = UiKit.dp(this@MainActivity, 48f)
            isClickable = true
            isFocusable = true
            addView(label, lp(0, -2, 1f))
            addView(icon(Icons.EXPAND_MORE, 22f, Theme.TEXT_DARK), lp(u(22f), u(22f)))
            setOnClickListener { anchor ->
                UiMenus.show(anchor, options.map { UiMenuItem(it.first, it.second) }) { key ->
                    options.firstOrNull { it.first == key }?.let { picked ->
                        label.text = picked.second
                        onSelect(picked.first)
                    }
                }
            }
        }
    }
    internal fun stepper(label: String, ico: String, start: Int, lo: Int, hi: Int,
                        onChange: (Int) -> Unit): View = UiStepper(
        this, label, IconDrawable(ico, Theme.TEXT_DARK), start, lo, hi,
        UiStepperStyle.COMPACT, onValueChanged = onChange)
    private fun grid(items: List<View>, cols: Int): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        val animate = cur != lastShown
        items.chunked(cols).forEach { chunk ->
            val row = LinearLayout(this).apply { clipChildren = false }
            for (i in 0 until cols) row.addView(if (i < chunk.size) chunk[i] else View(this), lp(0, -1, 1f).apply { setMargins(u(7f), u(7f), u(7f), u(7f)) })
            box.addView(row, lp(-1, -2))
        }
        // Do not slide every list item when its containing tab changes.
        if (animate) items.forEach { UiMotion.reveal(it, UiMotion.Kind.ITEM) }
        return box
    }
    private fun cols() = if (resources.displayMetrics.widthPixels / k > 1500f) 4 else 3
    private fun header(title: String, back: (() -> Unit)?, right: View? = null): View =
        UiNavigation.header(this, title, back, right,
            if (back == null) null else IconDrawable(Icons.CHEVRON_LEFT, Theme.TEXT_DARK))
    private fun bodyPage(head: View, content: View, scrolling: Boolean = true): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Use the same header dimensions on every admin page, with or without Back.
        val compact = UiKit.isCompact(this@MainActivity)
        val pageInset = if (compact) UiKit.dp(this@MainActivity, 12f) else u(24f)
        setPadding(pageInset, if (compact) UiKit.dp(this@MainActivity, 8f) else u(14f),
            pageInset, if (compact) UiKit.dp(this@MainActivity, 8f) else u(12f))
        // Contain the scrollable content BELOW the header. The cards already reserve
        // their own shadow clearance inside UiFlowLayout / their section margins.
        clipChildren = true
        clipToPadding = true
        head.elevation = 0f
        head.translationZ = 0f
        head.background = null
        addView(head, lp(-1, UiKit.dp(this@MainActivity, if (compact) 56f else 64f)))
        addView(View(this@MainActivity).apply {
            setBackgroundColor(UiKit.theme.palette.outline)
        }, lp(-1, UiKit.dp(this@MainActivity, 1f)))
        if (scrolling) addView(ScrollView(this@MainActivity).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            // Keep breathing room for elevated content without allowing it to paint
            // over the fixed header or its Back button.
            setPadding(0, UiKit.dp(this@MainActivity, 10f), 0, UiKit.dp(this@MainActivity, 10f))
            addView(content)
        }, lp(-1, 0, 1f)) else addView(content, lp(-1, 0, 1f))
    }
    internal fun vbox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    internal fun addTo(box: LinearLayout, v: View) = box.addView(v, lp(-1, -2).apply {
        // Same horizontal inset as UiFlowLayout: card shadows and section headings align.
        setMargins(UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 6f),
            UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 12f))
    })

    // ---- Admin shell: left sidebar on BOTH phone and tablet.
    // The reusable navigation items use compact typography on phones, not a different placement.
    private fun tunnelWord() = if (Tunnel.online) "Online" else "Offline"
    private fun shortStatus(): String = "Tunnel: ${tunnelWord()}  •  Printer: ${if (Net.printerReady()) "Set" else "Not set"}"

    private fun compactStatus(): String = "Tunnel: ${tunnelWord()}\nPrinter: ${if (Net.printerReady()) "Set" else "Not set"}"

    private fun connectionStatusView(compact: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = UiKit.shape(this@MainActivity, Theme.SURFACE_WHITE, 12f,
            UiKit.theme.palette.outline)
        val pad = UiKit.dp(this@MainActivity, if (compact) 7f else 12f)
        setPadding(pad, UiKit.dp(this@MainActivity, 9f), pad, UiKit.dp(this@MainActivity, 9f))
        addView(tv(if (compact) "SERVER" else "SERVER STATUS",
            if (compact) 12f else 16f, Theme.TEXT_DARK, Theme.serifBold))
        val status = TextView(this@MainActivity).apply {
            text = if (compact) compactStatus() else shortStatus()
            textSize = if (compact) 11.5f else 13f
            typeface = Theme.sans
            setTextColor(Theme.TEXT_DARK)
            isSingleLine = false
            maxLines = if (compact) 2 else 3
        }
        sideStatus = status
        addView(status, lp(-1, -2).apply { topMargin = UiKit.dp(this@MainActivity, 4f) })
        isClickable = true
        contentDescription = "Server status. Open server settings"
        setOnClickListener { guard { serverSettingsScreen() } }
    }

    private fun sidebar(section: String, compact: Boolean): View {
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = if (compact) UiKit.dp(this@MainActivity, 7f) else u(22f)
            setPadding(inset, inset, inset, if (compact) UiKit.dp(this@MainActivity, 10f) else u(16f))
        }
        Theme.logo?.let { logo ->
            val logoPadding = UiKit.dp(this@MainActivity, if (compact) 17f else 21f)
            val logoHolder = FrameLayout(this).apply {
                setPadding(logoPadding, logoPadding, logoPadding, logoPadding)
                addView(ImageView(this@MainActivity).apply {
                    setImageBitmap(logo)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    maxHeight = if (compact) UiKit.dp(this@MainActivity, 76f) else u(106f)
                }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }
            side.addView(logoHolder, lp(-1, -2).apply {
                bottomMargin = if (compact) UiKit.dp(this@MainActivity, 14f) else u(24f)
            })
        }
        fun nav(label: String, ico: String, key: String, go: () -> Unit) {
            side.addView(UiNavigation.item(this, label,
                IconDrawable(ico, Theme.TEXT_DARK), selected = key == section
            ) { guard(go) }, lp(-1, -2).apply {
                topMargin = if (compact) UiKit.dp(this@MainActivity, 4f) else u(6f)
            })
        }
        nav("Events", Icons.CALENDAR, "events") { eventsScreen() }
        nav("Gallery", Icons.IMAGE, "gallery") { galleryScreen() }
        nav("Settings", Icons.SETTINGS, "settings") { outputSettingsScreen() }
        side.addView(connectionStatusView(compact), lp(-1, -2).apply {
            topMargin = if (compact) UiKit.dp(this@MainActivity, 10f) else u(15f)
        })
        return ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(side)
        }
    }

    private var lastAdminSection = ""
    private fun showShell(section: String, body: View) {
        if (cur != "camera") { cameraTuning.onControlFailure = null; closeCam() }
        val compact = UiKit.isCompact(this)
        val shell = LinearLayout(this).apply {
            // Never switch to a top navigation bar: phone also uses a LEFT sidebar.
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Theme.BRAND_BG)
        }
        val sidebarWidth = if (compact) {
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
            val sidebarDp = when {
                widthDp < 360f -> 136f
                widthDp < 480f -> 150f
                else -> 172f
            }
            UiKit.dp(this, sidebarDp)
        } else u(348f)
        shell.addView(sidebar(section, compact), lp(sidebarWidth, -1))
        val panel = FrameLayout(this).apply {
            background = UiKit.shape(this@MainActivity, Theme.SURFACE_WHITE, 8f)
            clipToOutline = true
        }
        panel.addView(body, FrameLayout.LayoutParams(-1, -1))
        shell.addView(panel, lp(0, -1, 1f))
        if (cur != lastShown) {
            val kind = if (section == lastAdminSection) UiMotion.Kind.TAB else UiMotion.Kind.SCREEN
            UiMotion.reveal(panel, kind)
            lastShown = cur
        }
        lastAdminSection = section
        show(shell)
        statusTv = sideStatus
    }
    private fun goBack() {
        when (cur) {
            "frames", "result" -> startScreen()
            "snap", "review" -> { job?.cancel(); pvJob?.cancel(); closeCam(); frameScreen() }
            "filter" -> review()
            "camera" -> cameraSettings()
            "event", "gallery", "settings" -> eventsScreen()
            "egallery" -> galleryScreen()
            "gsession" -> sessBack()
            "edit" -> leaveEditor { if (draftNew) eventsScreen() else eventScreen(curEid) }
            "slots" -> editScreen(curEid)
            "start" -> exitTap("Press back again to leave this event") { eventScreen(curEid) }
            "events", "setup", "crash" -> exitTap("Press back again to exit the app") { finish() }
        }
    }

    // ---- data helpers
    private val filterNames = listOf("ALL Events", "Today", "This week", "This month")
    private fun evDate(e: JSONObject): Long { val c = e.optLong("created"); return if (c > 0) c else e.optLong("updated") }
    private fun passes(e: JSONObject): Boolean { val age = Net.now() - evDate(e); return when (evFilter) { 1 -> age < 86400000L; 2 -> age < 7 * 86400000L; 3 -> age < 30 * 86400000L; else -> true } }
    private fun fmtDate(ms: Long) = java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.ENGLISH).format(java.util.Date(ms))
    private fun fmtTime(ms: Long) = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(ms))
    internal fun themeBitmap(e: JSONObject, max: Int): Bitmap? {
        val t = e.optJSONObject("theme"); val id = t?.optString("image") ?: ""; if (id == "") return null
        val f = Net.imgFile("t_$id")
        return if (t?.optString("kind") == "video") videoPoster(f) else thumb(f, max)
    }
    private fun videoPoster(f: File): Bitmap? {
        if (!f.exists()) return null
        synchronized(thumbCache) { thumbCache[f.path] }?.let { return it }
        return try {
            val r = android.media.MediaMetadataRetriever(); r.setDataSource(f.path); val b = r.getFrameAtTime(0L); r.release()
            if (b != null) synchronized(thumbCache) { thumbCache[f.path] = b }; b
        } catch (_: Exception) { null }
    }
    private fun filterView(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = UiKit.ripple(this@MainActivity, Theme.SURFACE_WHITE, 12f)
        setPadding(u(10f), u(7f), u(10f), u(7f))
        minimumHeight = UiKit.dp(this@MainActivity, 48f)
        isClickable = true
        addView(icon(Icons.FILTER, 22f, Theme.TEXT_DARK), lp(u(22f), u(22f)).apply { rightMargin = u(10f) })
        addView(tv(filterNames[evFilter], 20f, Theme.TEXT_DARK, Theme.sans))
        setOnClickListener { anchor ->
            UiMenus.show(anchor, filterNames.mapIndexed { i, n -> UiMenuItem(i.toString(), n) },
                evFilter.toString()) { key ->
                evFilter = key.toInt()
                eventsScreen()
            }
        }
    }

    // ---- Events (list)
    private fun eventCard(e: JSONObject, editable: Boolean): View {
        val id = e.getString("id")
        val preview = themeBitmap(e, 550)
        val ratio = preview?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: .625f
        val cardWidth = (175f * ratio).coerceIn(192f, 320f)
        val innerWidth = (cardWidth - 32f).coerceAtLeast(1f)
        val previewHeight = innerWidth / ratio
        val c = card(16f, 9f).apply {
            layoutParams = ViewGroup.LayoutParams(u(cardWidth), -2)
        }
    
        if (preview != null && !preview.isRecycled) {
            c.addView(UiRoundedImageView(this, UiKit.pictureCornerDp(this)).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                setImageBitmap(preview)
            }, lp(-1, -2))
        }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(tv(if (editable) e.optString("name")  
            else "${e.optString("name")} Galleries", 19f, Theme.TEXT_DARK, Theme.serifBold).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(tv(fmtDate(evDate(e)), 15f, Theme.TEXT_DARK), lp(-2, -2).apply { topMargin = u(4f) })
        row.addView(texts, lp(0, -2, 1f))
        if (editable) {
            val iconSide = UiKit.dp(this, 35f)
            row.addView(eventActionIcon(Icons.EDIT, "Edit event") { openEditor(id) },
                lp(iconSide, iconSide).apply { rightMargin = u(5f) })
            row.addView(eventActionIcon(Icons.DELETE, "Delete event") {
                confirm("Delete \"${e.optString("name")}\" its frames and all of its photo sessions? This cannot be undone.") {
                    Net.deleteEvent(id); eventsScreen()
                }
            }, lp(iconSide, iconSide))
        }
        c.addView(row, lp(-1, u(68f)).apply {
            topMargin = u(8f); leftMargin = u(4f); rightMargin = u(4f)
        })
        c.isClickable = true
        c.isFocusable = true
        c.setOnClickListener { if (editable) eventScreen(id) else eventGalleryScreen(id) }
        return c
    }
    private fun newEventCard(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = UiKit.ripple(this@MainActivity, Theme.BRAND_BG, 16f)
        elevation = 3f * k; minimumHeight = u(245f); isClickable = true
        layoutParams = ViewGroup.LayoutParams(u(195f), -2)
        addView(icon(Icons.ADD, 90f, Theme.TEXT_DARK), lp(u(90f), u(90f)))
        addView(tv("New Event", 20f, Theme.TEXT_DARK, Theme.sans), lp(-2, -2).apply { topMargin = u(6f) })
        setOnClickListener { openEditor(null) }
    }
    private fun eventsScreen() {
        cur = "events"; guest = false; deactivateGuestSkin(); editSave = null; slotDone = null
        val items = Net.events().filter { passes(it) }.map { eventCard(it, true) } + newEventCard()
        showShell("events", bodyPage(header("Event List", null, filterView()), UiImageGallery.flow(this, items, 12f)))
    }

    // ---- Event information page
    private fun eventScreen(id: String) {
        cur = "event"; curEid = id; editSave = null; slotDone = null; guest = false; deactivateGuestSkin()
        val e = Net.event(id)
        if (e == null || e.optBoolean("deleted")) { eventsScreen(); return }
        val frames = e.getJSONArray("frames").length()
        val hc = card(16f, 12f).apply { orientation = LinearLayout.HORIZONTAL }
        hc.addView(ratioImg(9f / 16f).apply { themeBitmap(e, 500)?.let { setImageBitmap(it) } }, lp(u(222f), -2))
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(u(18f), u(2f), 0, 0) }
        mid.addView(tv(e.optString("name"), 24f, Theme.TEXT_DARK, Theme.serifBold))
        mid.addView(tv(fmtDate(evDate(e)), 20f, Theme.TEXT_DARK), lp(-2, -2).apply { topMargin = u(4f) })
        val btns = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        btns.addView(eventActionIcon(Icons.PLAY, "Start event session", 35f, 17f,
            emphasized = true) {
            if (frames == 0) toast("Add a frame first: Edit > Add Frame")
            else { ev = e; startScreen() }
        }.apply { alpha = if (frames == 0) 0.45f else 1f },
            lp(UiKit.dp(this, 35f), UiKit.dp(this, 35f)).apply { rightMargin = u(8f) })
        btns.addView(eventActionIcon(Icons.EDIT, "Edit event") { openEditor(id) },
            lp(UiKit.dp(this, 35f), UiKit.dp(this, 35f)).apply { rightMargin = u(8f) })
        btns.addView(eventActionIcon(Icons.DELETE, "Delete event") {
            confirm("Delete \"${e.optString("name")}\" its frames and all of its photo sessions? This cannot be undone.") {
                Net.deleteEvent(id); eventsScreen()
            }
        }, lp(UiKit.dp(this, 35f), UiKit.dp(this, 35f)))
        mid.addView(btns, lp(-2, -2).apply { topMargin = u(18f) })
        hc.addView(mid, lp(0, -2, 1f))
        fun stat(ico: String, text: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(icon(ico, 24f, Theme.TEXT_DARK), lp(u(24f), u(24f))); addView(tv(text, 18f, Theme.TEXT_DARK), lp(-2, -2).apply { topMargin = u(2f) })
        }
        val stats = LinearLayout(this)
        stats.addView(stat(Icons.CLOCK, "${e.optInt("countdown", 3)}s"), lp(u(60f), -2)); stats.addView(stat(Icons.IMAGE, "${e.optJSONArray("frames")?.length() ?: 0}"), lp(u(60f), -2)); stats.addView(stat(Icons.CLOUD, "${e.optInt("retention", 10)}d"), lp(u(60f), -2))
        hc.addView(stats, lp(-2, -2))
        val content = vbox()
        addTo(content, hc)
        val bar = card(14f, 12f); bar.addView(tv("Event Gallery", 26f, Theme.TEXT_DARK, Theme.serifBold), lp(-2, -2).apply { setMargins(u(12f), u(4f), 0, u(4f)) })
        addTo(content, bar)
        content.addView(sessionsGrid(id, "events") { eventScreen(id) })
        showShell("events", bodyPage(header("Event List", { eventsScreen() }), content))
    }


    private fun sessionsGrid(eid: String, nav: String, back: () -> Unit): View {
        val rows = Net.localSessions(eid)
        return if (rows.isNotEmpty()) UiImageGallery.flow(this, sessionCards(rows, nav, back), 12f)
        else tv("No photo sessions yet.", 18f, Theme.TEXT_DARK).apply { setPadding(u(14f), u(8f), 0, 0) }
    }
    private fun sessionCards(rows: List<JSONObject>, nav: String, back: () -> Unit): List<View> = rows.mapIndexed { i, s ->
        val sid = s.getString("id")
        val n = rows.size - i
        val local = Net.sessionFile(sid, "thumb.jpg") ?: Net.sessionFile(sid, "photo.jpg")
        val bmp = local?.let { thumb(it, 500) }
        val ratio = bmp?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: 0.62f
        val cardWidth = (170f * ratio).coerceIn(192f, 310f)
        val c = card(16f, 9f).apply { layoutParams = ViewGroup.LayoutParams(u(cardWidth), -2) }
        val cover = UiRoundedImageView(this, UiKit.pictureCornerDp(this)).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = round(Theme.SURFACE_WHITE, 10f)
        }
        if (bmp != null) cover.setImageBitmap(bmp)
        c.addView(cover, lp(-1, u(170f)))
        c.addView(tv("Session $n", 24f, Theme.TEXT_DARK, Theme.serifBold), lp(-1, -2).apply { setMargins(u(6f), u(8f), 0, 0) })
        c.addView(tv(fmtTime(s.optLong("created", 0L)), 17f, Theme.TEXT_DARK), lp(-1, -2).apply { setMargins(u(6f), u(2f), 0, u(4f)) })
        c.addView(tv(Net.sessionStatus(sid), 16f, Theme.TEXT_DARK, Theme.sans), lp(-1, -2).apply { setMargins(u(6f), u(2f), 0, u(4f)) })
        c.isClickable = true; c.setOnClickListener { sessionScreen(s, "Session $n", nav, back) }
        c as View
    }
    private fun loadSessionImage(iv: ImageView, sid: String, name: String, max: Int) {
        val local = Net.sessionFile(sid, name)
        if (local != null) thumb(local, max)?.let { iv.setImageBitmap(it) }
    }
    private fun loadSessionMotionThumbnail(image: ImageView, sid: String, name: String) {
        val file = Net.sessionFile(sid, name)
        if (name == "gif.gif" && file != null) {
            thumb(file, 500)?.let { image.setImageBitmap(it) }
            return
        }
        if (name != "live.mp4" || file == null) {
            // Fall back to the framed photo of this same session.
            loadSessionImage(image, sid, "photo.jpg", 500)
            return
        }
        io.execute {
            val bitmap = runCatching {
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    if (Build.VERSION.SDK_INT >= 27)
                        retriever.getScaledFrameAtTime(0L,
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 420, 420)
                    else retriever.getFrameAtTime(0L,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally { retriever.release() }
            }.getOrNull()
            runOnUiThread {
                if (bitmap != null) image.setImageBitmap(bitmap)
                else loadSessionImage(image, sid, "photo.jpg", 500)
            }
        }
    }

    private fun viewSessionMedia(sid: String, name: String) {
        fun openLocal(file: File) {
            val title = when {
                name == "live.mp4" -> "Live Photo"
                name == "gif.gif" -> "Slideshow GIF"
                name.startsWith("raw") -> "Original photograph"
                else -> "Framed photograph"
            }
            val display = resources.displayMetrics
            val shortLandscape = small() && display.widthPixels > display.heightPixels
            val heightFraction = if (shortLandscape) 0.40f else 0.55f
            val contentHeight = minOf((display.heightPixels * heightFraction).toInt(),
                UiKit.dp(this, 470f))
            val mediaHost = FrameLayout(this).apply {
                background = round(Theme.CREAM_DARK, UiKit.pictureCornerDp(this@MainActivity))
                clipToOutline = true
                minimumHeight = contentHeight
                layoutParams = ViewGroup.LayoutParams(-1, contentHeight)
            }
            var playingVideo: VideoView? = null
            if (name.endsWith(".mp4")) {
                val video = VideoView(this)
                playingVideo = video
                mediaHost.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                video.setVideoPath(file.absolutePath)
                video.setOnPreparedListener { mp ->
                    centerMediaInPreview(video, mediaHost, mp.videoWidth, mp.videoHeight)
                    mp.isLooping = true
                    video.start()
                }
                video.setOnErrorListener { _, _, _ ->
                    toast("Unable to play this video")
                    true
                }
            } else {
                val image = UiRoundedImageView(this, UiKit.pictureCornerDp(this)).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = title
                }
                if (name.endsWith(".gif") && Build.VERSION.SDK_INT >= 28) {
                    try {
                        val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                        image.setImageDrawable(drawable)
                        (drawable as? android.graphics.drawable.Animatable)?.start()
                    } catch (_: Exception) {
                        thumb(file, 1600)?.let { image.setImageBitmap(it) }
                    }
                } else thumb(file, 2000)?.let { image.setImageBitmap(it) }
                mediaHost.addView(image, FrameLayout.LayoutParams(-1, -1))
            }
            val dialog = UiDialogs.show(this, title, content = mediaHost,
                actions = emptyList(),
                widthDp = if (small()) 520f else 760f, scrollContent = false)
            dialog.setOnDismissListener { playingVideo?.stopPlayback() }
        }
        val local = Net.sessionFile(sid, name)
        if (local != null) openLocal(local) else toast("This file is no longer on the tablet")
    }
    private fun showQr(sid: String) {
        if (Net.publicUrl() == "") toast("The public address is not set")
        else {
            val qrSize = UiKit.dp(this, if (small()) 180f else 220f)
            val holder = FrameLayout(this).apply {
                setPadding(0, u(8f), 0, u(8f))
                addView(UiRoundedImageView(this@MainActivity, UiKit.pictureCornerDp(this@MainActivity)).apply {
                    setImageBitmap(qr("${Net.publicUrl().trimEnd('/')}/d/$sid"))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = round(Color.WHITE, UiKit.pictureCornerDp(this@MainActivity))
                    clipToOutline = true
                    contentDescription = "Download QR code"
                }, FrameLayout.LayoutParams(qrSize, qrSize, Gravity.CENTER))
            }
            UiDialogs.show(this, "Download QR code",
                content = holder,
                actions = emptyList(),
                widthDp = if (small()) 280f else 310f,
                scrollContent = false)
        }
    }
    private fun sessionScreen(s: JSONObject, title: String, nav: String, back: () -> Unit) {
        cur = "gsession"; sessBack = back
        val sid = s.getString("id")
        val names = LinkedHashSet<String>()
        s.optJSONArray("files")?.let { arr -> for (i in 0 until arr.length()) names.add(arr.getString(i)) }
        for (name in Net.sessionFiles(sid)) names.add(name)
        val framed = names.filter { Regex("photo(?:[2-5])?\\.jpg").matches(it) }.sorted()
        val raws = names.filter { Regex("raw[1-9]\\.jpg").matches(it) }.sorted()
        val extras = names.filter { it == "gif.gif" || it == "live.mp4" }.sorted()
        val hc = card(16f, 14f).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(tv(title, 26f, Theme.TEXT_DARK, Theme.serifBold))
        t.addView(tv(fmtTime(s.optLong("created", 0L)), 20f, Theme.TEXT_DARK), lp(-2, -2).apply { topMargin = u(4f) })
        t.addView(tv(Net.sessionStatus(sid), 17f, Theme.TEXT_DARK, Theme.sans), lp(-2, -2))
        hc.addView(t, lp(0, -2, 1f).apply { leftMargin = u(6f) })
        hc.addView(pill("QR code", 18f, Icons.LINK) { showQr(sid) }, lp(-2, -2).apply { rightMargin = u(8f) })
        hc.addView(pill("Delete session", 16f, Icons.DELETE) {
            confirm("Delete this session? Its download link will stop working. This cannot be undone.") {
                bg { Net.removeSession(sid); runOnUiThread { back() } }
            }
        }, lp(-2, -2))
        val cards = (framed + raws + extras).map { name ->
            if (name.endsWith(".jpg")) {
                UiImageGallery.adaptiveCard(this,
                    label = if (name.startsWith("raw")) "Original photograph" else "Framed photograph",
                    heightDp = 166f, maxWidthDp = 300f, showCaption = false,
                    onClick = { viewSessionMedia(sid, name) }) { image ->
                    loadSessionImage(image, sid, name, 700)
                }
            } else {
                UiImageGallery.adaptiveCard(this,
                    label = if (name == "live.mp4") "Live Photo" else "Slideshow GIF",
                    heightDp = 166f, maxWidthDp = 300f, showCaption = false,
                    onClick = { viewSessionMedia(sid, name) }) { image ->
                    loadSessionMotionThumbnail(image, sid, name)
                }.also { cardView ->
                    // The image is a thumbnail; a small badge distinguishes video/GIF
                    // without exposing file names in the guest-facing gallery.
                    val pictureFrame = (cardView as? LinearLayout)?.getChildAt(0) as? FrameLayout
                    pictureFrame?.addView(tv(if (name == "live.mp4") "LIVE" else "GIF",
                        12f, Theme.TEXT_DARK, Theme.serifBold).apply {
                        background = round(Theme.SIDEBAR_BTN, 7f)
                        setPadding(u(7f), u(3f), u(7f), u(3f))
                    }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                        bottomMargin = u(6f); rightMargin = u(6f)
                    })
                }
            }
        }
        val content = vbox(); addTo(content, hc)
        if (cards.isEmpty()) addTo(content, tv("This session has no files.", 18f, Theme.TEXT_DARK))
        else content.addView(UiImageGallery.flow(this, cards, 12f))
        showShell(nav, bodyPage(header("Gallery", back), content))
    }

    // ---- Gallery
    private fun galleryScreen() {
        cur = "gallery"
        val cards = Net.events().map { eventCard(it, false) }
        showShell("gallery", bodyPage(header("Gallery", null),
            if (cards.isEmpty()) tv("No events yet.", 18f, Theme.TEXT_DARK)
            else UiImageGallery.flow(this, cards, 12f)))
    }
    private fun eventGalleryScreen(id: String) {
        cur = "egallery"; curEid = id
        val e = Net.event(id) ?: return galleryScreen()
        val hc = card(16f, 12f).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hc.addView(ratioImg(9f / 16f).apply { themeBitmap(e, 400)?.let { setImageBitmap(it) } }, lp(u(166f), -2))
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(tv("${e.optString("name")} Galleries", 24f, Theme.TEXT_DARK, Theme.serifBold)); t.addView(tv(fmtDate(evDate(e)), 20f, Theme.TEXT_DARK), lp(-2, -2).apply { topMargin = u(4f) })
        hc.addView(t, lp(0, -2, 1f).apply { leftMargin = u(18f) })
        val content = vbox(); addTo(content, hc); content.addView(sessionsGrid(id, "gallery") { eventGalleryScreen(id) })
        showShell("gallery", bodyPage(header("Session", { galleryScreen() }), content))
    }

    // ---- Event edit
    // ---- event editor: works on a COPY of the event. Nothing is stored until Save is pressed; leaving asks before discarding.
    private fun isDirty() = draft != null && draft.toString() != draftBase
    private fun openEditor(id: String?) {
        staged.clear()
        if (id == null) { draft = Net.newEventDraft(); draftNew = true }
        else { val e = Net.event(id) ?: return eventsScreen(); draft = JSONObject(e.toString()); draftNew = false }
        draftEid = draft!!.getString("id"); draftBase = draft.toString(); editScreen(draftEid)
    }
    private fun discardDraft() { for ((t, id, _) in staged) Net.imgFile((if (t == "f") "f_" else "t_") + id).delete(); staged.clear(); draft = null; draftEid = ""; draftNew = false }
    private fun leaveEditor(then: () -> Unit) { if (!isDirty()) { discardDraft(); then() } else confirm("Leave without saving? Your changes will be lost.") { discardDraft(); then() } }
    private fun guard(go: () -> Unit) { if (cur == "edit" || cur == "slots") leaveEditor(go) else go() }
    private fun saveDraft() {
        val e = draft ?: return
        e.put("name", e.optString("name").trim().ifEmpty { "Event" })
        val used = HashSet<String>(); val ti = e.optJSONObject("theme")?.optString("image") ?: ""; if (ti != "") used.add(ti)
        val fr = e.getJSONArray("frames"); for (i in 0 until fr.length()) used.add(fr.getJSONObject(i).getString("id"))
        for ((t, id, _) in staged) { if (id !in used) Net.imgFile((if (t == "f") "f_" else "t_") + id).delete() }
        staged.clear(); Net.saveEvent(e); Net.pruneImages(); draftBase = e.toString(); draftNew = false
        toast("Saved")
    }
    /** The event edit page. Its sections live in EventEditor.kt; this only decides the header and what Save / Back do. */
    internal fun editScreen(id: String) {
        cur = "edit"; curEid = id; slotDone = null
        val e = draft ?: return eventsScreen()
        val leave = { leaveEditor { if (draftNew) eventsScreen() else eventScreen(id) } }
        val content = EventEditor(this).content(e, id)
        showShell("events", bodyPage(header("Event", leave, pill("Save", 20f, Icons.CHECK, true, true) { saveDraft() }), content))
    }

    // ---- Administrator Settings / Output Resolution
    private fun settingsTabs(selected: String): View = UiTabs.create(
        this,
        listOf(UiTab("output", "Output"), UiTab("camera", "Camera"), UiTab("server", "Server")),
        selected = selected,
        style = UiTabStyle.SEGMENTED
    ) { id -> when (id) { "camera" -> cameraSettings(); "server" -> serverSettingsScreen(); else -> outputSettingsScreen() } }

    private fun outputSettingsScreen() {
        cur = "settings"
        val cap = currentCameraMaximum()
        val tiers = outputResolution.tiersSupportedByCamera(cap)
        val card = card(16f, 16f)
        addTo(card, settingsTabs("output"))
        addTo(card, tv("Output resolution", 28f, Theme.TEXT_DARK, Theme.serifBold))
        addTo(card, tv(
            if (cap == null) "Camera capability unavailable. Open the Camera tab with a connected camera first. " +
                "Resolution choices are disabled until the camera reports its supported sizes."
            else "Camera advertised maximum: ${cap.width} x ${cap.height}. " +
                "Resolution choices depend on camera capture capabilities, not H.264 encoder capacity.",
            16f, Theme.TEXT_DARK, Theme.sans))

        fun selector(label: String, selected: Int, update: (Int) -> Unit) {
            val choices = tiers.map { tier ->
                val spec = outputResolution.envelope(tier)
                tier.toString() to (when (tier) { 720 -> "HD"; 1080 -> "Full HD"; else -> "4K UHD" } +
                    " (${spec.width} x ${spec.height} for 16:9)")
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            row.addView(tv(label, 22f, Theme.TEXT_DARK, Theme.serifBold), lp(-1, -2))
            if (choices.isNotEmpty()) {
                val effective = outputResolution.effectiveTier(selected, cap)
                row.addView(dropdown(choices.first { it.first == effective.toString() }.second, choices) { value ->
                    update(value.toInt())
                    outputSettingsScreen()
                }, lp(-1, -2))
                if (effective != selected) row.addView(tv(
                    "Saved preference ${selected}p exceeds this camera's reported maximum; effective output is ${effective}p.",
                    15f, Theme.TEXT_DARK, Theme.sans))
            } else row.addView(tv(
                if (cap == null) "Connect/open the camera to enable this setting"
                else "This camera reports less than HD source resolution; output will be capped to the camera's native maximum.",
                16f, Theme.TEXT_DARK, Theme.sans))
            addTo(card, row)
        }

        selector("Framed still JPEG", outputResolution.jpegHeight) { outputResolution.jpegHeight = it }
        selector("Framed Live Photo MP4", outputResolution.liveHeight) { outputResolution.liveHeight = it }
        addTo(card, tv("The chosen tier is a maximum output envelope, not a forced aspect ratio. " +
            "For example, Full HD is 1920 x 1080 for landscape 16:9, 1080 x 1920 for portrait 9:16, " +
            "and 1080 x 1080 for square frames. Live Photo can be set as high as 4K when " +
            "the camera advertises enough resolution. The device's video encoder can still reject 4K; " +
            "such failures are reported explicitly during export.", 16f, Theme.TEXT_DARK, Theme.sans))
        addTo(card, tv("Note: a lower active USB stream resolution cannot gain genuine detail " +
            "simply by selecting a larger output file. Full-resolution capture must also be configured in Camera.",
            15f, Theme.TEXT_DARK, Theme.sans))
        val content = vbox()
        addTo(content, card)
        showShell("settings", bodyPage(header("Settings", null), content, true))
    }

    // ---- Camera settings: live preview and capability-checked, persisted camera controls.
    // Profiles are stored per physical Camera2 ID and re-applied when the guest camera binds.
    private fun cameraSettings() {
        cur = "settings"
        val card = card(16f, 16f)
        addTo(card, settingsTabs("camera"))
        addTo(card, tv("Camera settings", if (small()) 21f else 28f,
            Theme.TEXT_DARK, Theme.serifBold))
        addTo(card, tv("Open the live preview to change the source, image controls, " +
            "USB stream mode, and recording settings.", 16f, Theme.TEXT_DARK, Theme.sans))
        addTo(card, primaryBtn("OPEN CAMERA PREVIEW") { openCameraPreview() })
        val content = vbox()
        addTo(content, card)
        showShell("settings", bodyPage(header("Settings", null), content))
    }

    /** Full-screen camera view with independently hideable right settings drawer. */
    private fun openCameraPreview() {
        cur = "camera"
        val modes = listOf("auto" to "Automatic", "external" to "External Camera", "front" to "Front Camera", "back" to "Rear Camera")
        val box = FrameLayout(this).apply {
            background = round(Theme.PREVIEW, 14f)
            clipToOutline = true
        }
        val hint = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(icon(Icons.CAMERA, 34f, Theme.TEXT_DARK), lp(u(34f), u(34f)))
            addView(tv("Camera Preview", 24f, Theme.TEXT_DARK, Theme.sans), lp(-2, -2))
        }
        box.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        val which = tv("", 16f, Theme.TEXT_DARK, Theme.sans)
        cameraTuning.onControlFailure = { failure ->
            if (cur == "camera") which.text = failure
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(8f), u(4f), u(14f), u(16f))
        }

        // Each slider has an actual camera-control callback; no image brightness filters.
        fun sliderRow(
            title: String, min: Int, max: Int, current: Int,
            describe: (Int) -> String, changed: (Int) -> Unit
        ): View {
            val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val label = tv("$title: ${describe(current)}", 18f, Theme.TEXT_DARK, Theme.sans)
            group.addView(label, lp(-1, -2))
            val seek = UiControls.slider(this).apply {
                this.max = (max - min).coerceAtLeast(0)
                progress = (current - min).coerceIn(0, this.max)
                isEnabled = max > min
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val value = min + progress
                        label.text = "$title: ${describe(value)}"
                        changed(value)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) { }
                    override fun onStopTrackingTouch(bar: SeekBar?) { }
                })
            }
            group.addView(seek, lp(-1, -2))
            return group
        }

        fun addControl(view: View) {
            controls.addView(view, lp(-1, -2).apply { bottomMargin = u(10f) })
        }
        fun addNote(message: String) = addControl(tv(message, 15f, Theme.TEXT_DARK, Theme.sans))
        fun settingRow(name: String, choices: List<Pair<String, String>>, selected: String, change: (String) -> Unit): View {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                orientation = LinearLayout.VERTICAL
            }
            row.addView(tv(name, 18f, Theme.TEXT_DARK, Theme.sans), lp(-1, -2))
            row.addView(dropdown(choices.firstOrNull { it.first == selected }?.second ?: choices.first().second, choices, change), lp(-1, -2))
            return row
        }

        // Most USB webcams deliver an already mirrored picture. This corrects the saved photos and video for the
        // camera in use; the guest's own Mirror button then works on top of it (see effectiveMirror).
        fun addFlipRow() {
            if (cameraKey.isBlank()) return
            addControl(settingRow("Flip saved photos and video horizontally",
                listOf("false" to "Off (use the camera image as it is)", "true" to "On (this camera delivers a mirrored image)"),
                Net.flipFor(cameraKey).toString()) {
                Net.setFlip(cameraKey, it == "true")
                applyPreviewFlip()
            })
            addNote("This flips the live camera preview, session thumbnails, and saved photos and video.")
        }

        fun rebuildControls() {
            controls.removeAllViews()
            addFlipRow()
            val caps = cameraTuning.capabilities
            if (caps == null) {
                addNote("Open a camera to see its available controls. Unsupported options are not shown.")
                return
            }
            val values = cameraTuning.values
            addControl(tv("Camera controls", 24f, Theme.TEXT_DARK, Theme.serifBold))
            addNote("Saved separately for each physical camera. Changes affect preview, JPEG capture, and video where supported.")

            // Exposure compensation affects automatic exposure. It is not manual ISO.
            if (caps.manualExposure) {
                addControl(settingRow(
                    "Exposure mode", listOf("auto" to "Auto exposure", "manual" to "Manual ISO + shutter"),
                    if (values.manualExposure) "manual" else "auto"
                ) { key ->
                    cameraTuning.setManualExposure(key == "manual")
                    rebuildControls()
                })
            } else addNote("Exposure mode: Auto (manual sensor controls not supported by this camera)")

            if (!values.manualExposure && caps.exposureCompensation) {
                addControl(sliderRow(
                    "Exposure compensation", caps.exposureMin, caps.exposureMax, values.exposureIndex,
                    { i -> "%+.2f EV".format(i * caps.exposureStepEv) }
                ) { cameraTuning.setExposureIndex(it) })
            } else if (!values.manualExposure) {
                addNote("Exposure compensation: unavailable")
            }

            if (values.manualExposure && caps.manualExposure) {
                addControl(sliderRow(
                    "ISO", 0, 100, (((values.iso - caps.isoMin).toDouble() / (caps.isoMax - caps.isoMin).coerceAtLeast(1)) * 100).toInt(),
                    { progress -> "${caps.isoMin + ((caps.isoMax - caps.isoMin) * (progress / 100.0)).toInt()}" }
                ) { progress ->
                    cameraTuning.setIso(caps.isoMin + ((caps.isoMax - caps.isoMin) * (progress / 100.0)).toInt())
                })
                // Common shutter steps, limited to the device-advertised sensor range.
                val shutterSteps = listOf(
                    1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L,
                    10_000_000L, 16_666_667L, 20_000_000L, 33_333_333L,
                    40_000_000L, 50_000_000L, 66_666_667L, 100_000_000L,
                    125_000_000L, 250_000_000L, 500_000_000L
                ).plus(caps.shutterMinNs).plus(caps.shutterMaxNs)
                    .filter { it in caps.shutterMinNs..caps.shutterMaxNs }.distinct().sorted()
                if (shutterSteps.isNotEmpty()) {
                    val selected = shutterSteps.indices.minByOrNull { kotlin.math.abs(shutterSteps[it] - values.shutterNs) } ?: 0
                    addControl(sliderRow("Shutter speed", 0, shutterSteps.lastIndex, selected,
                        { i -> CameraTuning.shutterLabel(shutterSteps[i]) }
                    ) { cameraTuning.setShutterNs(shutterSteps[it]) })
                    addNote("Long exposures may lower Live Photo frame rate. Adjust and test on the actual camera.")
                }
            }

            if (caps.whiteBalanceModes.isNotEmpty()) {
                addControl(settingRow(
                    "White balance", caps.whiteBalanceModes.map { "$it" to CameraTuning.whiteBalanceLabel(it) },
                    "${values.whiteBalanceMode}"
                ) { cameraTuning.setWhiteBalance(it.toInt()) })
            } else addNote("White balance: not exposed by this camera")

            if (caps.antiBandingModes.isNotEmpty()) {
                addControl(settingRow(
                    "Anti-flicker", caps.antiBandingModes.map { "$it" to CameraTuning.antiBandingLabel(it) },
                    "${values.antiBandingMode}"
                ) { cameraTuning.setAntiBanding(it.toInt()) })
                addNote("Indonesia's mains frequency is 50 Hz; use 50 Hz if artificial lighting flickers.")
            }

            if (caps.zoom) {
                addControl(sliderRow(
                    "Zoom", 0, 100,
                    (((values.zoomRatio - caps.zoomMin) / (caps.zoomMax - caps.zoomMin)) * 100f).toInt().coerceIn(0, 100),
                    { p -> "%.2fx".format(caps.zoomMin + (caps.zoomMax - caps.zoomMin) * p / 100f) }
                ) { p -> cameraTuning.setZoom(caps.zoomMin + (caps.zoomMax - caps.zoomMin) * p / 100f) })
            } else addNote("Zoom: fixed on this camera")

            if (caps.manualFocus) {
                addControl(settingRow("Focus mode", listOf("auto" to "Autofocus", "manual" to "Manual focus"),
                    if (values.manualFocus) "manual" else "auto"
                ) { key -> cameraTuning.setManualFocus(key == "manual"); rebuildControls() })
                if (values.manualFocus) {
                    addControl(sliderRow(
                        "Focus distance", 0, 100,
                        (values.focusDiopters / caps.maxFocusDiopters * 100f).toInt().coerceIn(0, 100),
                        { p -> if (p == 0) "Infinity" else "%.2f diopters".format(caps.maxFocusDiopters * p / 100f) }
                    ) { p -> cameraTuning.setFocus(caps.maxFocusDiopters * p / 100f) })
                }
            } else addNote("Focus: camera-controlled / fixed-focus")

            addControl(btn("RESET THIS CAMERA TO AUTO") {
                cameraTuning.reset()
                rebuildControls()
            }.apply { typeface = Theme.serifBold })
        }

        var restartUvcPreview: () -> Unit = {}
        fun rebuildUvcControls() {
            controls.removeAllViews()
            val bridge = uvc ?: return
            addFlipRow()
            addControl(tv("USB / UVC camera controls", 24f, Theme.TEXT_DARK, Theme.serifBold))
            addNote("Hardware controls are only shown if this webcam reports support. " +
                "UVC Gain/Exposure use webcam units, not Camera2 ISO and EV.")

            val resolutions = bridge.availableResolutions()
            addControl(settingRow("USB stream resolution (reopen camera to apply)",
                resolutions, bridge.selectedResolutionKey()) { selectedKey ->
                bridge.setSelectedResolutionKey(selectedKey)
                restartUvcPreview()
            })
            addNote("Active USB preview: ${bridge.activeResolutionLabel()}. " +
                "Resolution changes require reopening the USB camera. " +
                "Try 720p first; only advertised modes can be selected.")
            addControl(settingRow("Live Photo MP4 encoder frame rate (not camera stream FPS)",
                listOf("15" to "15 FPS", "20" to "20 FPS", "25" to "25 FPS (default)", "30" to "30 FPS"),
                bridge.videoFps().toString()) {
                bridge.setVideoFps(it.toInt())
            })
            addControl(settingRow("Live Photo MP4 encoder bitrate",
                listOf("3" to "3 Mbps", "5" to "5 Mbps (default)", "8" to "8 Mbps", "12" to "12 Mbps"),
                bridge.videoBitrateMbps().toString()) {
                bridge.setVideoBitrateMbps(it.toInt())
            })
            addNote("Live Photo uses silent H.264 MP4 with a 1-second keyframe interval. " +
                "Higher recording settings can fail on slower Android devices.")

            val toggleOptions = bridge.availableToggles()
            for (option in toggleOptions) {
                addControl(settingRow(option.label,
                    listOf("true" to "On / automatic", "false" to "Off / manual"),
                    option.checked.toString()) { value ->
                    if (!bridge.setToggleValue(option.id, value == "true")) {
                        which.text = "USB control ${option.label} was rejected"
                    }
                    rebuildUvcControls()
                })
            }
            val settings = bridge.availableControls()
            for (setting in settings) {
                addControl(sliderRow(setting.label, setting.min, setting.max,
                    setting.value, { it.toString() }) { value ->
                    if (!bridge.setControlValue(setting.id, value)) {
                        which.text = "USB control ${setting.label} was rejected"
                    }
                })
            }
            if (settings.isEmpty() && toggleOptions.isEmpty()) {
                addNote("This camera exposes no recognized adjustable UVC controls via the current SDK. " +
                    "Resolution selection and recording diagnostics are still available.")
            } else {
                addControl(btn("RESET USB CAMERA CONTROLS") {
                    bridge.resetControls()
                    rebuildUvcControls()
                }.apply { typeface = Theme.serifBold })
            }
        }

        fun startPreview() {
            closeCam()
            controls.removeAllViews()
            addNote("Connecting to camera...")
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                perm.launch(Manifest.permission.CAMERA)
                which.text = "Allow the camera, then open this page again"
                return
            }
            startCam({
                which.text = "No camera could be opened"
                rebuildControls()
            }, false) {
                val pv = activePreview ?: return@startCam
                (pv.parent as? ViewGroup)?.removeView(pv)
                box.removeAllViews()
                box.addView(pv, FrameLayout.LayoutParams(-1, -1))
                val liveSupport = if (uvc != null) "UVC video capture (test on device)"
                    else if (motionCapture != null) "Live Photo ready" else "Stills only"
                which.text = "Using: $camLabel ($liveSupport)"
                if (uvc != null) rebuildUvcControls() else rebuildControls()
            }
        }

        restartUvcPreview = { startPreview() }
        val selected = modes.firstOrNull { it.first == Net.camMode() } ?: modes.first()
        val dd = dropdown(selected.second, modes) { key ->
            Net.setCam(key)
            cameraMaximum = null
            cameraMaximumContext = ""
            startPreview()
        }
        val drawerContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 14f)
            setPadding(pad, UiKit.dp(this@MainActivity, 68f), pad, pad)
            addView(tv("Camera settings", if (UiKit.isCompact(this@MainActivity)) 19f else 25f,
                Theme.TEXT_DARK, Theme.serifBold), lp(-1, -2).apply { bottomMargin = u(10f) })
            addView(tv("Camera source", 16f, Theme.TEXT_DARK, Theme.serifBold), lp(-1, -2))
            addView(dd, lp(-1, -2).apply { bottomMargin = u(8f) })
            addView(which, lp(-1, -2).apply { bottomMargin = u(10f) })
            addView(ScrollView(this@MainActivity).apply {
                isVerticalScrollBarEnabled = true
                addView(controls)
            }, lp(-1, 0, 1f))
        }
        val screen = FrameLayout(this).apply {
            setBackgroundColor(Theme.CREAM_DARK)
            addView(box, FrameLayout.LayoutParams(-1, -1))
        }
        val widthPx = resources.displayMetrics.widthPixels
        val drawerWidth = if (UiKit.isCompact(this)) {
            minOf((widthPx * 0.78f).toInt(), UiKit.dp(this, 350f))
        } else {
            minOf((widthPx * 0.42f).toInt(), UiKit.dp(this, 500f))
        }
        val drawer = FrameLayout(this).apply {
            background = UiKit.shape(this@MainActivity, Theme.SURFACE_WHITE, 10f,
                UiKit.theme.palette.outline)
            elevation = UiKit.dp(this@MainActivity, 14f).toFloat()
            addView(drawerContent, FrameLayout.LayoutParams(-1, -1))
        }
        screen.addView(drawer, FrameLayout.LayoutParams(drawerWidth, -1, Gravity.END))
        var drawerOpen = true
        fun toggleDrawer() {
            drawerOpen = !drawerOpen
            drawer.animate().translationX(if (drawerOpen) 0f else drawerWidth.toFloat())
                .setDuration(210).setInterpolator(DecelerateInterpolator()).start()
        }
        val topActions = FrameLayout(this).apply {
            addView(UiButtons.create(this@MainActivity, "DONE", UiButtonRole.SECONDARY,
                UiButtonSize.COMPACT) { cameraSettings() },
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                    leftMargin = UiKit.dp(this@MainActivity, 12f)
                    topMargin = UiKit.dp(this@MainActivity, 12f)
                })
            addView(UiButtons.create(this@MainActivity, "SETTINGS", UiButtonRole.PRIMARY,
                UiButtonSize.COMPACT) { toggleDrawer() },
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    rightMargin = UiKit.dp(this@MainActivity, 12f)
                    topMargin = UiKit.dp(this@MainActivity, 12f)
                })
        }
        screen.addView(topActions, FrameLayout.LayoutParams(-1, -1))
        // Show preview before binding the camera so the preview Surface has a parent.
        show(screen)
        startPreview()
    }

    // ---- Server: first-run setup (no sidebar) and Settings > Server.
    // The tablet serves the download page itself and exposes it with a Cloudflare tunnel; the desktop app only prints.
    private fun serverForm(onSaved: () -> Unit): View {
        val urlEt = field("https://photos.example.com").apply {
            setText(Net.publicUrl()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        val tokenEt = field("Paste the tunnel token").apply {
            setText(Net.tunnelToken()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val portEt = field("Local port", true).apply { setText(Net.serverPort().toString()) }
        val lanSwitch = UiControls.toggle(this).apply { text = "Also allow the local Wi-Fi (for testing)"; isChecked = Net.serverLan() }
        val printerEt = field("Print host, e.g. 192.168.1.20 (optional)").apply {
            setText(Net.printerAddr()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        val keyEt = field("Print host key (optional)").apply {
            setText(Net.printerKey()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val box = card(16f, 16f)
        fun label(t: String) = addTo(box, tv(t, 22f, Theme.TEXT_DARK, Theme.serifBold))
        fun hint(t: String) = addTo(box, tv(t, 15f, Theme.TEXT_DARK, Theme.sans))
        label("Public address"); addTo(box, urlEt)
        hint("The hostname of your Cloudflare tunnel, for example photos.example.com. Guests open it from the QR code.")
        label("Tunnel token"); addTo(box, tokenEt)
        hint("Cloudflare Zero Trust > Networks > Tunnels > your tunnel > the long token of the connector command.")
        label("Local port"); addTo(box, portEt)
        hint("In Cloudflare, set the tunnel's Public hostname service to http://127.0.0.1:<this port> (use the IP, not the word localhost). Default 5080.")
        addTo(box, lanSwitch)
        label("Print host (desktop app)"); addTo(box, printerEt); addTo(box, keyEt)
        addTo(box, pill("Find print host on this Wi-Fi", 18f) {
            busy("Looking for the print host...") {
                val f = Net.discover()
                runOnUiThread { if (f.isEmpty()) toast("No print host answered") else { printerEt.setText(f[0]); toast("Found ${f[0]}") } }
            }
        })
        addTo(box, pill("Test print host", 18f) {
            val addr = Net.normPrinter(printerEt.text.toString())
            busy("Testing the print host...") { toast(Net.testPrinter(addr)) }
        })
        addTo(box, primaryBtn("SAVE AND START") {
            val url = Net.normPublicUrl(urlEt.text.toString())
            val token = tokenEt.text.toString().trim()
            val port = portEt.text.toString().toIntOrNull() ?: 0
            when {
                url.isEmpty() -> toast("Enter the public address of the tunnel")
                token.length < 20 -> toast("Paste the full tunnel token")
                port !in 1024..65535 -> toast("The port must be between 1024 and 65535")
                else -> {
                    Net.saveServerConfig(url, token, port, lanSwitch.isChecked,
                        Net.normPrinter(printerEt.text.toString()), keyEt.text.toString().trim())
                    restartServer(); toast("Server settings saved"); onSaved()
                }
            }
        })
        return box
    }

    // Shown on the first start after installation, until a public address and a tunnel token are saved.
    private fun setupScreen() {
        cur = "setup"
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Theme.CREAM); setPadding(u(40f), u(24f), u(40f), u(24f)) }
        Theme.logo?.let { wrap.addView(ImageView(this).apply { setImageBitmap(it); adjustViewBounds = true }, lp(u(360f), -2).apply { bottomMargin = u(14f) }) }
        wrap.addView(tv("Set up the photobooth server", 32f, Theme.TEXT_DARK, Theme.serifBold), lp(-2, -2).apply { bottomMargin = u(6f) })
        wrap.addView(tv("This tablet serves the download page. Enter your tunnel details; you can change them later in Settings > Server.", 17f, Theme.TEXT_DARK, Theme.sans), lp(-2, -2).apply { bottomMargin = u(14f) })
        wrap.addView(serverForm { eventsScreen() }, lp(minOf(u(640f), resources.displayMetrics.widthPixels - u(48f)), -2))
        show(ScrollView(this).apply { isFillViewport = true; addView(wrap) })
    }

    private fun serverSettingsScreen() {
        cur = "settings"
        val statusLine = tv(statusText(), 16f, Theme.TEXT_DARK, Theme.sans)
        val status = card(16f, 16f)
        addTo(status, settingsTabs("server"))
        addTo(status, tv("Server", 28f, Theme.TEXT_DARK, Theme.serifBold))
        addTo(status, statusLine)
        addTo(status, pill("Restart server and tunnel", 18f) { restartServer(); toast("Restarting the server and tunnel") })
        addTo(status, tv("Tunnel output", 18f, Theme.TEXT_DARK, Theme.serifBold))
        addTo(status, tv(Tunnel.logTail().ifEmpty { "No output yet." }, 12f, Theme.TEXT_DARK, Theme.sans))
        val tools = card(16f, 16f)
        addTo(tools, pill("Disable battery optimization", 18f) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { toast("Not available on this device") }
        })
        addTo(tools, pill("Reset server settings", 18f, dark = true) {
            confirm("Reset the server settings? Download links stop working until you set them up again.") {
                Net.resetServerConfig(); Tunnel.stop(); LocalServer.stop(); setupScreen()
            }
        })
        val content = vbox()
        addTo(content, status)
        addTo(content, serverForm { serverSettingsScreen() })
        addTo(content, tools)
        showShell("settings", bodyPage(header("Settings", null), content)); detailTv = statusLine
    }
}
