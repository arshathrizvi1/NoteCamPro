package com.notecam.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.exifinterface.media.ExifInterface
import com.notecam.pro.databinding.ActivityPhotoEditorBinding
import com.notecam.pro.processing.AiEnhanceStrength
import com.notecam.pro.processing.AiPhotoEngine
import com.notecam.pro.processing.CubeLut3D
import com.notecam.pro.processing.CubeLutEngine
import com.notecam.pro.processing.MediaStoreSaver
import com.notecam.pro.processing.PhotoExifInfo
import com.notecam.pro.processing.PhotoStyleFilter
import com.notecam.pro.processing.ProColorGrade
import com.notecam.pro.processing.SharpnessProfile
import com.notecam.pro.processing.SmoothnessLevel
import com.notecam.pro.processing.WatermarkRenderer
import com.notecam.pro.processing.WatermarkStyle
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Built-in NoteCam Pro Studio Photo Editor & EXIF Inspector (v6.0):
 * - Pinch-to-zoom (up to 6x 1:1 inspection), pan, and double-tap reset
 * - Press-and-hold BEFORE / AFTER comparison
 * - Full EXIF Telemetry + Photo Specs Inspector
 * - Non-destructive re-grading with all 22 AI/Studio Styles, 7 Pro Tone Sliders,
 *   Custom `.cube` 3D LUTs, and Leica Classic / Cinema Dark / Minimal EXIF Watermarks!
 */
class PhotoEditorActivity : AppCompatActivity() {

    private enum class EditorTab { STYLES, TUNE, LUT_FRAME }
    private enum class TuneParam(val label: String) {
        EXPOSURE("Exposure"),
        CONTRAST("Contrast"),
        HIGHLIGHTS("Highlights"),
        SHADOWS("Shadows"),
        SATURATION("Saturation"),
        WARMTH("Warmth"),
        TINT("Tint"),
        SILKY("Silky")
    }

    private lateinit var binding: ActivityPhotoEditorBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderExecutor = Executors.newSingleThreadExecutor()
    private val renderGeneration = AtomicInteger(0)

    private var sourceUri: Uri? = null
    private var sourceBytes: ByteArray? = null
    private var originalPreviewBmp: Bitmap? = null
    private var renderedPreviewBmp: Bitmap? = null
    private var parsedExifInfo: PhotoExifInfo = PhotoExifInfo()
    private var exifReportText: String = "Inspecting EXIF..."

    // Non-destructive edit state
    private var activeTab: EditorTab = EditorTab.STYLES
    private var activeTuneParam: TuneParam = TuneParam.EXPOSURE
    private var selectedFilter: PhotoStyleFilter = PhotoStyleFilter.ORIGINAL
    private var filterIntensity: Int = 80
    private var smoothnessLevel: SmoothnessLevel = SmoothnessLevel.OFF
    private var colorGrade: ProColorGrade = ProColorGrade.NEUTRAL
    private var activeLut: CubeLut3D? = null
    private var watermarkStyle: WatermarkStyle = WatermarkStyle.NONE
    private var isShowingBefore: Boolean = false
    private var updatingSlider = false

    // Zoom & pan state
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastDragX = 0f
    private var lastDragY = 0f
    private var isDragging = false

    private val importLutLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        renderExecutor.execute {
            val loaded = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "custom.cube"
                    CubeLutEngine.importCustomCubeLut(this, name, stream)
                }
            } catch (_: Exception) {
                null
            }
            mainHandler.post {
                if (loaded != null) {
                    activeLut = loaded
                    buildLutRow()
                    schedulePreviewRender()
                    Toast.makeText(this, "Imported 3D LUT: ${loaded.title}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Invalid .cube 3D LUT file", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        binding = ActivityPhotoEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.editorRoot.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        val uriStr = intent.getStringExtra(EXTRA_PHOTO_URI)
        sourceUri = uriStr?.let { Uri.parse(it) }
        if (sourceUri == null) {
            finish()
            return
        }

        setupZoomAndPan()
        setupControls()
        buildStyleRow()
        buildTuneParamRow()
        buildLutRow()
        buildWatermarkRow()
        selectTab(EditorTab.STYLES)
        loadPhotoAsync(sourceUri!!)
    }

    override fun onDestroy() {
        renderExecutor.shutdownNow()
        originalPreviewBmp?.recycle()
        renderedPreviewBmp?.recycle()
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupZoomAndPan() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 6f)
                    if (zoomScale <= 1.02f) {
                        zoomScale = 1f; panX = 0f; panY = 0f
                    }
                    applyImageTransform()
                    return true
                }
            }
        )
        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (zoomScale > 1.2f) {
                        zoomScale = 1f; panX = 0f; panY = 0f
                    } else {
                        zoomScale = 2.8f
                    }
                    applyImageTransform()
                    return true
                }
            }
        )

        binding.imgEditorPreview.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            if (zoomScale > 1.02f && !scaleDetector.isInProgress) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastDragX = event.x; lastDragY = event.y; isDragging = true
                    }
                    MotionEvent.ACTION_MOVE -> if (isDragging && event.pointerCount == 1) {
                        val dx = event.x - lastDragX
                        val dy = event.y - lastDragY
                        lastDragX = event.x; lastDragY = event.y
                        val maxPanX = binding.imgEditorPreview.width * (zoomScale - 1f) * 0.5f
                        val maxPanY = binding.imgEditorPreview.height * (zoomScale - 1f) * 0.5f
                        panX = (panX + dx).coerceIn(-maxPanX, maxPanX)
                        panY = (panY + dy).coerceIn(-maxPanY, maxPanY)
                        applyImageTransform()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isDragging = false
                }
            }
            true
        }
    }

    private fun applyImageTransform() {
        binding.imgEditorPreview.scaleX = zoomScale
        binding.imgEditorPreview.scaleY = zoomScale
        binding.imgEditorPreview.translationX = panX
        binding.imgEditorPreview.translationY = panY
        if (zoomScale > 1.05f) {
            binding.txtEditorBadge.text = String.format(Locale.US, "ZOOM %.1f× · Double-tap reset", zoomScale)
        } else {
            binding.txtEditorBadge.text = if (isShowingBefore) "ORIGINAL (BEFORE)" else "Pinch to zoom · Double-tap reset"
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnEditorBack.setOnClickListener { finish() }
        binding.btnEditorExif.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Photo EXIF & Optics Inspector")
                .setMessage(exifReportText)
                .setPositiveButton("Close", null)
                .show()
        }
        binding.btnEditorGallery.setOnClickListener {
            val uri = sourceUri ?: return@setOnClickListener
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Share Photo"))
        }
        binding.btnEditorSave.setOnClickListener { saveEditedCopy() }

        binding.btnEditorBeforeAfter.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isShowingBefore = true
                    originalPreviewBmp?.let { binding.imgEditorPreview.setImageBitmap(it) }
                    binding.txtEditorBadge.text = "ORIGINAL (BEFORE)"
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isShowingBefore = false
                    (renderedPreviewBmp ?: originalPreviewBmp)?.let { binding.imgEditorPreview.setImageBitmap(it) }
                    applyImageTransform()
                    true
                }
                else -> false
            }
        }

        binding.tabEditorStyles.setOnClickListener { selectTab(EditorTab.STYLES) }
        binding.tabEditorTune.setOnClickListener { selectTab(EditorTab.TUNE) }
        binding.tabEditorLutFrame.setOnClickListener { selectTab(EditorTab.LUT_FRAME) }

        binding.seekEditorFilterInt.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                filterIntensity = progress
                binding.txtEditorFilterInt.text = "$progress%"
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.btnEditorTuneReset.setOnClickListener {
            colorGrade = ProColorGrade.NEUTRAL
            smoothnessLevel = SmoothnessLevel.OFF
            syncTuneSlider()
            schedulePreviewRender()
        }

        binding.seekEditorTune.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSlider) return
                val centered = (progress - 50) / 50f // -1..+1
                when (activeTuneParam) {
                    TuneParam.EXPOSURE -> colorGrade = colorGrade.copy(exposure = centered * 1.0f)
                    TuneParam.CONTRAST -> colorGrade = colorGrade.copy(contrast = centered * 0.40f)
                    TuneParam.HIGHLIGHTS -> colorGrade = colorGrade.copy(highlights = centered * 0.50f)
                    TuneParam.SHADOWS -> colorGrade = colorGrade.copy(shadows = centered * 0.50f)
                    TuneParam.SATURATION -> colorGrade = colorGrade.copy(saturation = centered * 0.50f)
                    TuneParam.WARMTH -> colorGrade = colorGrade.copy(warmth = centered * 0.50f)
                    TuneParam.TINT -> colorGrade = colorGrade.copy(tint = centered * 0.50f)
                    TuneParam.SILKY -> smoothnessLevel = when {
                        progress < 20 -> SmoothnessLevel.OFF
                        progress < 50 -> SmoothnessLevel.NATURAL
                        progress < 80 -> SmoothnessLevel.IPHONE_SILKY
                        else -> SmoothnessLevel.ULTRA_CREAMY
                    }
                }
                syncTuneValueLabel()
                schedulePreviewRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun selectTab(tab: EditorTab) {
        activeTab = tab
        binding.panelEditorStyles.visibility = if (tab == EditorTab.STYLES) View.VISIBLE else View.GONE
        binding.panelEditorTune.visibility = if (tab == EditorTab.TUNE) View.VISIBLE else View.GONE
        binding.panelEditorLutFrame.visibility = if (tab == EditorTab.LUT_FRAME) View.VISIBLE else View.GONE
        styleTab(binding.tabEditorStyles, tab == EditorTab.STYLES)
        styleTab(binding.tabEditorTune, tab == EditorTab.TUNE)
        styleTab(binding.tabEditorLutFrame, tab == EditorTab.LUT_FRAME)
        if (tab == EditorTab.TUNE) syncTuneSlider()
    }

    private fun styleTab(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_pill_amber else R.drawable.bg_pill_glass)
        tv.setTextColor(ContextCompat.getColor(this, if (selected) R.color.amber_accent else R.color.text_secondary))
    }

    private fun buildStyleRow() {
        val row = binding.editorFilterRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        val dotPx = (8f * d).roundToInt().coerceAtLeast(10)
        PhotoStyleFilter.entries.forEach { style ->
            val dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(style.swatchColor)
                setStroke(1, 0xCCFFFFFF.toInt())
                setBounds(0, 0, dotPx, dotPx)
            }
            val tv = TextView(this).apply {
                text = style.displayName
                textSize = 11f
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                compoundDrawablePadding = (5 * d).roundToInt()
                setCompoundDrawablesRelative(dot, null, null, null)
                tag = style
                setOnClickListener {
                    selectedFilter = style
                    refreshPillRowSelection(row, style)
                    schedulePreviewRender()
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = 4; marginEnd = 4
            }
            row.addView(tv, lp)
        }
        refreshPillRowSelection(row, selectedFilter)
    }

    private fun buildTuneParamRow() {
        val row = binding.editorTuneParamRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        TuneParam.entries.forEach { param ->
            val tv = TextView(this).apply {
                text = param.label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = param
                setOnClickListener {
                    activeTuneParam = param
                    refreshPillRowSelection(row, param)
                    syncTuneSlider()
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = 4; marginEnd = 4
            }
            row.addView(tv, lp)
        }
        refreshPillRowSelection(row, activeTuneParam)
    }

    private fun buildLutRow() {
        val row = binding.editorLutRow
        row.removeAllViews()
        val d = resources.displayMetrics.density

        fun addChip(label: String, tagObj: Any?, selected: Boolean, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = tagObj
                setBackgroundResource(if (selected) R.drawable.bg_pill_amber else R.drawable.bg_pill_glass)
                setTextColor(ContextCompat.getColor(this@PhotoEditorActivity, if (selected) R.color.amber_accent else R.color.text_primary))
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = 4; marginEnd = 4
            }
            row.addView(tv, lp)
        }

        addChip("+ Import .cube", "IMPORT", false) {
            importLutLauncher.launch(arrayOf("*/*"))
        }
        addChip("No LUT", null, activeLut == null) {
            activeLut = null
            buildLutRow()
            schedulePreviewRender()
        }
        CubeLutEngine.listAvailableLuts(this).forEach { lut ->
            addChip(lut.title, lut.id, activeLut?.id == lut.id) {
                activeLut = lut
                buildLutRow()
                schedulePreviewRender()
            }
        }
    }

    private fun buildWatermarkRow() {
        val row = binding.editorWatermarkRow
        row.removeAllViews()
        val d = resources.displayMetrics.density
        WatermarkStyle.entries.forEach { wm ->
            val tv = TextView(this).apply {
                text = "Frame: ${wm.label}"
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding((10 * d).roundToInt(), (4 * d).roundToInt(), (10 * d).roundToInt(), (4 * d).roundToInt())
                tag = wm
                setOnClickListener {
                    watermarkStyle = wm
                    refreshPillRowSelection(row, wm)
                    schedulePreviewRender()
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = 4; marginEnd = 4
            }
            row.addView(tv, lp)
        }
        refreshPillRowSelection(row, watermarkStyle)
    }

    private fun refreshPillRowSelection(row: LinearLayout, activeTag: Any?) {
        for (i in 0 until row.childCount) {
            val tv = row.getChildAt(i) as? TextView ?: continue
            val sel = tv.tag == activeTag
            tv.setBackgroundResource(if (sel) R.drawable.bg_pill_amber else R.drawable.bg_pill_glass)
            tv.setTextColor(ContextCompat.getColor(this, if (sel) R.color.amber_accent else R.color.text_primary))
        }
    }

    private fun syncTuneSlider() {
        updatingSlider = true
        val progress = when (activeTuneParam) {
            TuneParam.EXPOSURE -> (50 + (colorGrade.exposure / 1.0f) * 50f).roundToInt()
            TuneParam.CONTRAST -> (50 + (colorGrade.contrast / 0.40f) * 50f).roundToInt()
            TuneParam.HIGHLIGHTS -> (50 + (colorGrade.highlights / 0.50f) * 50f).roundToInt()
            TuneParam.SHADOWS -> (50 + (colorGrade.shadows / 0.50f) * 50f).roundToInt()
            TuneParam.SATURATION -> (50 + (colorGrade.saturation / 0.50f) * 50f).roundToInt()
            TuneParam.WARMTH -> (50 + (colorGrade.warmth / 0.50f) * 50f).roundToInt()
            TuneParam.TINT -> (50 + (colorGrade.tint / 0.50f) * 50f).roundToInt()
            TuneParam.SILKY -> when (smoothnessLevel) {
                SmoothnessLevel.OFF -> 0
                SmoothnessLevel.NATURAL -> 35
                SmoothnessLevel.IPHONE_SILKY -> 68
                SmoothnessLevel.ULTRA_CREAMY -> 100
            }
        }.coerceIn(0, 100)
        binding.seekEditorTune.progress = progress
        syncTuneValueLabel()
        updatingSlider = false
    }

    private fun syncTuneValueLabel() {
        binding.txtEditorTuneVal.text = when (activeTuneParam) {
            TuneParam.EXPOSURE -> String.format(Locale.US, "%+.1f", colorGrade.exposure)
            TuneParam.CONTRAST -> String.format(Locale.US, "%+d", (colorGrade.contrast * 100).roundToInt())
            TuneParam.HIGHLIGHTS -> String.format(Locale.US, "%+d", (colorGrade.highlights * 100).roundToInt())
            TuneParam.SHADOWS -> String.format(Locale.US, "%+d", (colorGrade.shadows * 100).roundToInt())
            TuneParam.SATURATION -> String.format(Locale.US, "%+d", (colorGrade.saturation * 100).roundToInt())
            TuneParam.WARMTH -> String.format(Locale.US, "%+d", (colorGrade.warmth * 100).roundToInt())
            TuneParam.TINT -> String.format(Locale.US, "%+d", (colorGrade.tint * 100).roundToInt())
            TuneParam.SILKY -> smoothnessLevel.shortBadge
        }
    }

    private fun loadPhotoAsync(uri: Uri) {
        binding.editorSpinner.visibility = View.VISIBLE
        renderExecutor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@execute
                sourceBytes = bytes

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val fullW = bounds.outWidth
                val fullH = bounds.outHeight
                val mp = (fullW.toLong() * fullH.toLong()) / 1_000_000.0
                val kb = bytes.size / 1024.0

                // Read EXIF metadata for Inspector & Watermark rendering
                val exif = try {
                    ExifInterface(bytes.inputStream())
                } catch (_: Exception) {
                    null
                }
                val iso = exif?.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1)?.takeIf { it > 0 }
                val expSec = exif?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0)?.takeIf { it > 0 }
                val expNs = expSec?.let { (it * 1_000_000_000.0).toLong() }
                val aperture = exif?.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0)?.takeIf { it > 0 }?.toFloat()
                val focal = exif?.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0)?.takeIf { it > 0 }?.toFloat()
                val model = exif?.getAttribute(ExifInterface.TAG_MODEL) ?: Build.MODEL
                val software = exif?.getAttribute(ExifInterface.TAG_SOFTWARE) ?: "NoteCam Pro"

                parsedExifInfo = PhotoExifInfo(
                    orientationDegrees = 0,
                    iso = iso,
                    exposureTimeNs = expNs,
                    aperture = aperture,
                    focalLengthMm = focal,
                    modeTag = "STUDIO_EDIT"
                )

                exifReportText = buildString {
                    appendLine("Resolution: ${fullW} × ${fullH} (${String.format(Locale.US, "%.1f", mp)} MP)")
                    appendLine("File Size: ${String.format(Locale.US, "%.2f", kb / 1024.0)} MB")
                    appendLine("Camera: $model")
                    appendLine("Pipeline: $software")
                    appendLine("Optics: ${WatermarkRenderer.formatExifSpecsLine(parsedExifInfo)}")
                }

                // Decode compact 1440px preview bitmap for snappy real-time slider feedback
                var sample = 1
                var longEdge = max(fullW, fullH)
                while (longEdge > 1440) {
                    sample *= 2
                    longEdge /= 2
                }
                val decOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
                originalPreviewBmp = preview

                mainHandler.post {
                    binding.editorSpinner.visibility = View.GONE
                    if (preview != null) {
                        binding.imgEditorPreview.setImageBitmap(preview)
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    binding.editorSpinner.visibility = View.GONE
                    Toast.makeText(this, "Could not open photo", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun schedulePreviewRender() {
        val gen = renderGeneration.incrementAndGet()
        val orig = originalPreviewBmp ?: return
        val filterSnap = selectedFilter
        val intSnap = filterIntensity / 100f
        val smoothSnap = smoothnessLevel
        val gradeSnap = colorGrade
        val lutSnap = activeLut
        val wmSnap = watermarkStyle

        renderExecutor.execute {
            if (gen != renderGeneration.get()) return@execute
            try {
                val w = orig.width
                val h = orig.height
                val pixels = IntArray(w * h)
                orig.getPixels(pixels, 0, w, 0, 0, w, h)

                val needsPixelWork = filterSnap != PhotoStyleFilter.ORIGINAL ||
                    smoothSnap != SmoothnessLevel.OFF ||
                    !gradeSnap.isNeutral ||
                    lutSnap != null

                if (needsPixelWork) {
                    AiPhotoEngine.enhancePixelsInPlace(
                        pixels = pixels,
                        width = w,
                        height = h,
                        enableAi = false,
                        aiStrength = AiEnhanceStrength.NATURAL,
                        filter = filterSnap,
                        filterIntensity = intSnap,
                        sharpnessProfile = SharpnessProfile.NATURAL_SOFT,
                        smoothnessLevel = smoothSnap,
                        proColorGrade = gradeSnap,
                        cubeLut = lutSnap,
                        lutIntensity = 0.85f
                    )
                }

                var outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                outBmp.setPixels(pixels, 0, w, 0, 0, w, h)
                if (wmSnap != WatermarkStyle.NONE) {
                    val framed = WatermarkRenderer.applyToBitmap(outBmp, wmSnap, parsedExifInfo)
                    if (framed !== outBmp) {
                        outBmp.recycle()
                        outBmp = framed
                    }
                }

                if (gen != renderGeneration.get()) {
                    outBmp.recycle()
                    return@execute
                }
                mainHandler.post {
                    val old = renderedPreviewBmp
                    renderedPreviewBmp = outBmp
                    if (!isShowingBefore) {
                        binding.imgEditorPreview.setImageBitmap(outBmp)
                    }
                    if (old != null && old !== orig && old !== outBmp) old.recycle()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveEditedCopy() {
        val bytes = sourceBytes ?: return
        binding.editorSpinner.visibility = View.VISIBLE
        binding.btnEditorSave.isEnabled = false

        val filterSnap = selectedFilter
        val intSnap = filterIntensity / 100f
        val smoothSnap = smoothnessLevel
        val gradeSnap = colorGrade
        val lutSnap = activeLut
        val wmSnap = watermarkStyle
        val exifSnap = parsedExifInfo

        renderExecutor.execute {
            try {
                val editedBytes = regradePreservingAspect(
                    bytes = bytes,
                    filter = filterSnap,
                    intensity = intSnap,
                    smooth = smoothSnap,
                    grade = gradeSnap,
                    lut = lutSnap,
                    wm = wmSnap,
                    exif = exifSnap
                )
                val uri = if (editedBytes != null) {
                    MediaStoreSaver.saveUprightJpeg(
                        context = this,
                        uprightJpegBytes = editedBytes,
                        suffix = "_EDIT",
                        exifInfo = exifSnap
                    )
                } else null
                mainHandler.post {
                    binding.editorSpinner.visibility = View.GONE
                    binding.btnEditorSave.isEnabled = true
                    if (uri != null) {
                        Toast.makeText(this, "Studio Edit Saved to DCIM/NoteCamPro", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Failed to save edited copy", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    binding.editorSpinner.visibility = View.GONE
                    binding.btnEditorSave.isEnabled = true
                    Toast.makeText(this, "Save error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun regradePreservingAspect(
        bytes: ByteArray,
        filter: PhotoStyleFilter,
        intensity: Float,
        smooth: SmoothnessLevel,
        grade: ProColorGrade,
        lut: CubeLut3D?,
        wm: WatermarkStyle,
        exif: PhotoExifInfo
    ): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        var longEdge = max(bounds.outWidth, bounds.outHeight)
        while (longEdge > 4096) {
            sample *= 2
            longEdge /= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            AiPhotoEngine.enhancePixelsInPlace(
                pixels = pixels,
                width = w,
                height = h,
                enableAi = false,
                aiStrength = AiEnhanceStrength.NATURAL,
                filter = filter,
                filterIntensity = intensity,
                sharpnessProfile = SharpnessProfile.NATURAL_SOFT,
                smoothnessLevel = smooth,
                proColorGrade = grade,
                cubeLut = lut,
                lutIntensity = 0.85f
            )
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            if (wm != WatermarkStyle.NONE) {
                val framed = WatermarkRenderer.applyToBitmap(bmp, wm, exif)
                if (framed !== bmp) {
                    bmp.recycle()
                    bmp = framed
                }
            }
            val baos = java.io.ByteArrayOutputStream(bytes.size)
            bmp.compress(Bitmap.CompressFormat.JPEG, 98, baos)
            baos.toByteArray()
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    companion object {
        const val EXTRA_PHOTO_URI = "extra_photo_uri"
    }
}
