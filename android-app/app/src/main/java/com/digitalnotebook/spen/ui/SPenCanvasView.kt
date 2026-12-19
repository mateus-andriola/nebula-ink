package com.digitalnotebook.spen.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View
import com.digitalnotebook.spen.engine.StrokeGeometryMath
import com.digitalnotebook.spen.input.CanvasInteractionMode
import com.digitalnotebook.spen.input.CanvasToolOverlay
import com.digitalnotebook.spen.input.MotionEventRouter
import com.digitalnotebook.spen.input.ResolvedPointerRole
import com.digitalnotebook.spen.model.BoundingBox
import com.digitalnotebook.spen.model.DEFAULT_PAGE_HEIGHT
import com.digitalnotebook.spen.model.DEFAULT_PAGE_WIDTH
import com.digitalnotebook.spen.model.GridSettings
import com.digitalnotebook.spen.model.Stroke
import com.digitalnotebook.spen.model.ViewportTransform
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Android View customizada para captura de alta precisão da S Pen e renderização direta
 * acelerada por hardware (GPU) com:
 * 1. Cache de camada estática (Bitmap offscreen) para desenho incremental O(1) durante escrita e hover.
 * 2. Frustum Culling espacial pela BoundingBox lógica visível na viewport.
 * 3. Compilação e batching de segmentos em Paths por faixa de pressão e LOD dinâmico por zoom.
 * 4. Renderização de grade em lote único via drawPoints com recorte de viewport.
 */
class SPenCanvasView(context: Context) : View(context) {

    private class WidthBatch(
        val strokeWidth: Float,
        val path: Path
    )

    private class CompiledStroke(
        val strokeRef: Stroke,
        val boundingBox: BoundingBox,
        val resolvedColor: Int,
        val singlePointRadius: Float,
        val uniformPath: Path?,
        val avgStrokeWidth: Float,
        val lodPath: Path,
        val widthBatches: List<WidthBatch>
    )

    var motionRouter: MotionEventRouter? = null

    private var committedStrokes: List<Stroke> = emptyList()
    private var provisionalStroke: Stroke? = null
    private var viewport: ViewportTransform = ViewportTransform()
    private var gridSettings: GridSettings = GridSettings()
    private var pageWidth: Float = DEFAULT_PAGE_WIDTH
    private var pageHeight: Float = DEFAULT_PAGE_HEIGHT
    private var pageBackgroundColor: Int = Color.parseColor("#0F172A")
    private var eraserRadiusLogical: Float = 14.0f
    private var mirrorBoardMode: Boolean = false
    private var mirrorMonitorBounds: MotionEventRouter.MirrorNavigationBounds? = null
    private var toolOverlay: CanvasToolOverlay = CanvasToolOverlay()

    // Hover preview da S Pen
    private var hoverRole: ResolvedPointerRole? = null
    private var hoverLogicalX: Float = 0f
    private var hoverLogicalY: Float = 0f

    // Cache de traços compilados (evita recalcular Path, BoundingBox e Color.parseColor a cada frame)
    private val compiledStrokeCache = HashMap<String, CompiledStroke>(512)
    private val colorParseCache = HashMap<String, Int>(32)

    // Buffer offscreen da cena estática (Fundo + Folha + Grade + Traços Confirmados)
    private var staticLayerBitmap: Bitmap? = null
    private var staticLayerCanvas: Canvas? = null
    private var staticLayerDirty: Boolean = true
    private var lastHiddenSelectedVectorId: String? = null

    // Buffer reutilizável para desenho da grade em chamada única (drawPoints)
    private var gridPointsBuffer = FloatArray(4096)

    // Telemetria leve de performance de renderização
    var lastStaticRebuildMicros: Long = 0L
        private set
    var lastOnDrawMicros: Long = 0L
        private set
    var lastVisibleStrokeCount: Int = 0
        private set

    private val viewportBgPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#020617")
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.6f
    }

    private val pageShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#000000")
    }

    private val pageBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }

    private val pageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.parseColor("#334155")
    }

    private val hoverPreviewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = Color.parseColor("#EF4444")
    }

    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#38BDF8")
        pathEffect = DashPathEffect(floatArrayOf(9f, 6f), 0f)
    }

    private val selectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(42, 248, 113, 113)
    }

    private val vectorHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#38BDF8")
    }

    private val mirrorMonitorBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2DD4BF")
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setWillNotDraw(false)
    }

    fun setCommittedStrokes(strokes: List<Stroke>) {
        committedStrokes = strokes
        staticLayerDirty = true
        pruneCompiledCacheIfNeeded(strokes)
        invalidate()
    }

    /**
     * Adiciona incrementalmente um novo traço confirmado diretamente sobre o buffer estático
     * quando a viewport não mudou, evitando redesenhar os milhares de traços anteriores.
     */
    fun appendCommittedStrokeIncrementally(stroke: Stroke, updatedList: List<Stroke>) {
        committedStrokes = updatedList
        provisionalStroke = null

        val canvas = staticLayerCanvas
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val hiddenVectorId = if (toolOverlay.previewStroke != null) toolOverlay.selectedVector?.id else null

        if (!staticLayerDirty &&
            canvas != null &&
            viewW > 0f &&
            viewH > 0f &&
            hiddenVectorId == lastHiddenSelectedVectorId
        ) {
            val saveCount = canvas.save()
            canvas.clipRect(0f, 0f, viewW, viewH)
            canvas.translate(viewport.panX, viewport.panY)
            canvas.scale(viewport.scale, viewport.scale)
            val monitorBounds = if (mirrorBoardMode) mirrorMonitorBounds else null
            if (monitorBounds != null) {
                canvas.clipRect(monitorBounds.left, monitorBounds.top, monitorBounds.right, monitorBounds.bottom)
            }
            val (visMinX, visMinY, visMaxX, visMaxY) = computeVisibleLogicalBounds(viewW, viewH, monitorBounds)
            val compiled = getOrCompileStroke(stroke)
            if (intersectsLogicalBounds(compiled.boundingBox, visMinX, visMinY, visMaxX, visMaxY)) {
                drawCompiledStroke(canvas, compiled, viewport.scale)
            }
            canvas.restoreToCount(saveCount)
        } else {
            staticLayerDirty = true
        }
        invalidate()
    }

    fun setProvisionalStroke(stroke: Stroke?) {
        if (provisionalStroke !== stroke) {
            provisionalStroke = stroke
            invalidate()
        }
    }

    fun setViewportTransform(newViewport: ViewportTransform) {
        if (viewport != newViewport) {
            viewport = newViewport
            staticLayerDirty = true
            invalidate()
        }
    }

    fun setGridConfiguration(newGrid: GridSettings) {
        if (gridSettings != newGrid) {
            gridSettings = newGrid
            staticLayerDirty = true
            invalidate()
        }
    }

    fun setMirrorBoardMode(enabled: Boolean) {
        if (mirrorBoardMode != enabled) {
            mirrorBoardMode = enabled
            staticLayerDirty = true
            invalidate()
        }
    }

    fun setMirrorMonitorBounds(bounds: MotionEventRouter.MirrorNavigationBounds?) {
        if (mirrorMonitorBounds != bounds) {
            mirrorMonitorBounds = bounds
            staticLayerDirty = true
            invalidate()
        }
    }

    fun setToolOverlay(overlay: CanvasToolOverlay) {
        if (toolOverlay != overlay) {
            val newHiddenId = if (overlay.previewStroke != null) overlay.selectedVector?.id else null
            if (newHiddenId != lastHiddenSelectedVectorId) {
                staticLayerDirty = true
            }
            toolOverlay = overlay
            invalidate()
        }
    }

    fun setPageDimensions(width: Float, height: Float) {
        val safeW = if (width > 100f) width else DEFAULT_PAGE_WIDTH
        val safeH = if (height > 100f) height else DEFAULT_PAGE_HEIGHT
        if (pageWidth != safeW || pageHeight != safeH) {
            pageWidth = safeW
            pageHeight = safeH
            staticLayerDirty = true
            invalidate()
        }
    }

    fun setHoverPreview(role: ResolvedPointerRole?, logicalX: Float, logicalY: Float, eraserRadius: Float) {
        if (hoverRole != role || hoverLogicalX != logicalX || hoverLogicalY != logicalY || eraserRadiusLogical != eraserRadius) {
            hoverRole = role
            hoverLogicalX = logicalX
            hoverLogicalY = logicalY
            eraserRadiusLogical = eraserRadius
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        staticLayerDirty = true
        if (w > 0 && h > 0) {
            motionRouter?.setCanvasSize(w.toFloat(), h.toFloat())
            updateEdgeGestureExclusion(w, h)
            if (oldw == 0 && oldh == 0) {
                val fitScale = (w.toFloat() / pageWidth).coerceIn(0.25f, 3.0f)
                val fittedViewport = viewport.copy(scale = fitScale, panX = 0f, panY = 0f)
                viewport = fittedViewport
                motionRouter?.updateViewport(fittedViewport)
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        staticLayerCanvas = null
        staticLayerBitmap?.recycle()
        staticLayerBitmap = null
        staticLayerDirty = true
    }

    private fun updateEdgeGestureExclusion(w: Int, h: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val edgePx = (28f * resources.displayMetrics.density).roundToInt().coerceAtLeast(32)
            systemGestureExclusionRects = listOf(
                Rect(0, 0, edgePx, h),
                Rect((w - edgePx).coerceAtLeast(0), 0, w, h),
                Rect(0, (h - edgePx).coerceAtLeast(0), w, h)
            )
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        val router = motionRouter ?: return super.onTouchEvent(event)
        val routed = MotionEventRouter.fromAndroidMotionEvent(event)
        router.route(routed)
        provisionalStroke = router.getProvisionalStroke()
        invalidate()
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE ||
            event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
            event.actionMasked == MotionEvent.ACTION_HOVER_EXIT
        ) {
            val router = motionRouter ?: return super.onGenericMotionEvent(event)
            val routed = MotionEventRouter.fromAndroidMotionEvent(event)
            router.route(routed)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val drawStartNs = System.nanoTime()

        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val rootSave = canvas.save()
        canvas.clipRect(0f, 0f, viewW, viewH)

        // 1. Garantir buffer offscreen para a cena estática e reconstruir apenas se necessário
        ensureStaticLayerBuffer(width, height)
        val offscreenBitmap = staticLayerBitmap
        val offscreenCanvas = staticLayerCanvas
        if (offscreenBitmap != null && offscreenCanvas != null) {
            if (staticLayerDirty) {
                val rebuildStartNs = System.nanoTime()
                renderStaticLayer(offscreenCanvas, viewW, viewH)
                staticLayerDirty = false
                lastStaticRebuildMicros = (System.nanoTime() - rebuildStartNs) / 1_000L
            }
            canvas.drawBitmap(offscreenBitmap, 0f, 0f, null)
        } else {
            renderStaticLayer(canvas, viewW, viewH)
        }

        // 2. Desenhar elementos dinâmicos de baixa latência (Traço provisório, Overlay de seleção e Hover)
        canvas.save()
        canvas.translate(viewport.panX, viewport.panY)
        canvas.scale(viewport.scale, viewport.scale)

        val monitorBounds = if (mirrorBoardMode) mirrorMonitorBounds else null
        val strokeClipSave = canvas.save()
        if (monitorBounds != null) {
            canvas.clipRect(monitorBounds.left, monitorBounds.top, monitorBounds.right, monitorBounds.bottom)
        }

        val activeStroke = provisionalStroke
        if (activeStroke != null) {
            drawDynamicStroke(canvas, activeStroke)
        }

        val overlayPreview = toolOverlay.previewStroke
        if (overlayPreview != null) {
            drawDynamicStroke(canvas, overlayPreview)
        }

        val selection = toolOverlay.selectionBounds
        if (selection != null && toolOverlay.mode == CanvasInteractionMode.RECTANGLE_ERASE) {
            val borderSave = canvas.save()
            canvas.drawRect(selection.minX, selection.minY, selection.maxX, selection.maxY, selectionFillPaint)
            selectionPaint.color = Color.parseColor("#F87171")
            selectionPaint.strokeWidth = 2f / viewport.scale.coerceAtLeast(0.001f)
            canvas.drawRect(selection.minX, selection.minY, selection.maxX, selection.maxY, selectionPaint)
            selectionPaint.color = Color.parseColor("#38BDF8")
            canvas.restoreToCount(borderSave)
        } else if (toolOverlay.selectedVector != null && selection != null) {
            selectionPaint.strokeWidth = 2f / viewport.scale.coerceAtLeast(0.001f)
            canvas.drawRect(selection.minX, selection.minY, selection.maxX, selection.maxY, selectionPaint)
            val radius = 5f / viewport.scale.coerceAtLeast(0.001f)
            canvas.drawCircle(selection.minX, selection.minY, radius, vectorHandlePaint)
            canvas.drawCircle(selection.maxX, selection.minY, radius, vectorHandlePaint)
            canvas.drawCircle(selection.minX, selection.maxY, radius, vectorHandlePaint)
            canvas.drawCircle(selection.maxX, selection.maxY, radius, vectorHandlePaint)
        }

        val currentHover = hoverRole
        if (currentHover == ResolvedPointerRole.STYLUS_ERASER) {
            hoverPreviewPaint.strokeWidth = 1.5f / viewport.scale
            canvas.drawCircle(hoverLogicalX, hoverLogicalY, eraserRadiusLogical, hoverPreviewPaint)
        }

        canvas.restoreToCount(strokeClipSave)

        if (monitorBounds != null) {
            val zoomFactor = (motionRouter?.mirrorZoomFactor ?: 1f).coerceAtLeast(0.01f)
            val spacingFactor = sqrt(zoomFactor)
            val dashPx = (10f / spacingFactor).coerceIn(3f, 10f)
            val gapPx = (7f / spacingFactor).coerceIn(2f, 7f)
            val safeScale = viewport.scale.coerceAtLeast(0.001f)
            mirrorMonitorBorderPaint.strokeWidth = 2f / safeScale
            mirrorMonitorBorderPaint.pathEffect = DashPathEffect(
                floatArrayOf(dashPx / safeScale, gapPx / safeScale),
                0f
            )
            canvas.drawRect(
                monitorBounds.left,
                monitorBounds.top,
                monitorBounds.right,
                monitorBounds.bottom,
                mirrorMonitorBorderPaint
            )
            mirrorMonitorBorderPaint.pathEffect = null
        }

        canvas.restore()
        canvas.restoreToCount(rootSave)

        lastOnDrawMicros = (System.nanoTime() - drawStartNs) / 1_000L
    }

    private fun ensureStaticLayerBuffer(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val current = staticLayerBitmap
        if (current != null && !current.isRecycled && current.width == w && current.height == h) {
            return
        }
        current?.recycle()
        staticLayerBitmap = runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        staticLayerCanvas = staticLayerBitmap?.let { Canvas(it) }
        staticLayerDirty = true
    }

    private data class VisibleLogicalBounds(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    )

    private fun computeVisibleLogicalBounds(
        viewW: Float,
        viewH: Float,
        monitorBounds: MotionEventRouter.MirrorNavigationBounds?
    ): VisibleLogicalBounds {
        val (left, top) = viewport.screenToLogical(0f, 0f)
        val (right, bottom) = viewport.screenToLogical(viewW, viewH)
        var minX = min(left, right)
        var minY = min(top, bottom)
        var maxX = max(left, right)
        var maxY = max(top, bottom)
        if (monitorBounds != null) {
            minX = max(minX, monitorBounds.left)
            minY = max(minY, monitorBounds.top)
            maxX = min(maxX, monitorBounds.right)
            maxY = min(maxY, monitorBounds.bottom)
        }
        return VisibleLogicalBounds(minX, minY, maxX, maxY)
    }

    private fun intersectsLogicalBounds(
        bbox: BoundingBox,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float
    ): Boolean {
        return bbox.maxX >= minX && bbox.minX <= maxX &&
            bbox.maxY >= minY && bbox.minY <= maxY
    }

    private fun renderStaticLayer(canvas: Canvas, viewW: Float, viewH: Float) {
        val rootSave = canvas.save()
        canvas.clipRect(0f, 0f, viewW, viewH)

        // 1. Fundo da área de visualização (Dark Mode)
        canvas.drawRect(0f, 0f, viewW, viewH, viewportBgPaint)

        // 2. Transformação única da Página Lógica
        canvas.save()
        canvas.translate(viewport.panX, viewport.panY)
        canvas.scale(viewport.scale, viewport.scale)

        val monitorBounds = if (mirrorBoardMode) mirrorMonitorBounds else null
        val (visMinX, visMinY, visMaxX, visMaxY) = computeVisibleLogicalBounds(viewW, viewH, monitorBounds)

        if (mirrorBoardMode && gridSettings.enabled) {
            val (rawLeft, rawTop) = viewport.screenToLogical(0f, 0f)
            val (rawRight, rawBottom) = viewport.screenToLogical(viewW, viewH)
            drawViewportGrid(canvas, rawLeft, rawTop, rawRight, rawBottom)
        }

        val strokeClipSave = canvas.save()
        if (monitorBounds != null) {
            canvas.clipRect(monitorBounds.left, monitorBounds.top, monitorBounds.right, monitorBounds.bottom)
        }

        if (!mirrorBoardMode) {
            canvas.drawRect(4f, 6f, pageWidth + 4f, pageHeight + 6f, pageShadowPaint)
            pageBgPaint.color = pageBackgroundColor
            canvas.drawRect(0f, 0f, pageWidth, pageHeight, pageBgPaint)
            pageBorderPaint.strokeWidth = 1.5f / viewport.scale
            canvas.drawRect(0f, 0f, pageWidth, pageHeight, pageBorderPaint)

            if (gridSettings.enabled) {
                drawDottedGrid(canvas, visMinX, visMinY, visMaxX, visMaxY)
            }
        }

        // 3. Traços confirmados com Frustum Culling e Paths pré-compilados
        val hiddenVectorId = if (toolOverlay.previewStroke != null) toolOverlay.selectedVector?.id else null
        lastHiddenSelectedVectorId = hiddenVectorId
        var visibleCount = 0
        val currentScale = viewport.scale

        for (stroke in committedStrokes) {
            if (hiddenVectorId != null && stroke.id == hiddenVectorId) continue
            val compiled = getOrCompileStroke(stroke)
            if (!intersectsLogicalBounds(compiled.boundingBox, visMinX, visMinY, visMaxX, visMaxY)) {
                continue
            }
            visibleCount++
            drawCompiledStroke(canvas, compiled, currentScale)
        }
        lastVisibleStrokeCount = visibleCount

        canvas.restoreToCount(strokeClipSave)
        canvas.restore()
        canvas.restoreToCount(rootSave)
    }

    private fun drawDottedGrid(
        canvas: Canvas,
        visMinX: Float,
        visMinY: Float,
        visMaxX: Float,
        visMaxY: Float
    ) {
        val rawSpacing = gridSettings.spacing.coerceIn(10f, 100f)
        // Se o zoom estiver extremamente afastado, evita gerar dezenas de milhares de pontos sub-pixel
        val minLogicalSpacing = (6f / viewport.scale.coerceAtLeast(0.01f))
        val spacing = if (rawSpacing < minLogicalSpacing) {
            rawSpacing * ceil(minLogicalSpacing / rawSpacing)
        } else {
            rawSpacing
        }

        val startX = (ceil(max(spacing, visMinX) / spacing) * spacing).coerceAtLeast(spacing)
        val endX = min(pageWidth - 0.01f, visMaxX)
        val startY = (ceil(max(spacing, visMinY) / spacing) * spacing).coerceAtLeast(spacing)
        val endY = min(pageHeight - 0.01f, visMaxY)
        if (startX > endX || startY > endY) return

        val gridHex = if (gridSettings.color.equals("#CBD5E1", ignoreCase = true) ||
            gridSettings.color.equals("#E2E8F0", ignoreCase = true)
        ) {
            "#475569"
        } else {
            gridSettings.color
        }
        val baseColor = resolveColorCached(gridHex, "#475569")
        val alpha = (gridSettings.opacity.coerceIn(0.05f, 1.0f) * 255).toInt()
        gridPaint.color = Color.argb(
            alpha,
            Color.red(baseColor),
            Color.green(baseColor),
            Color.blue(baseColor)
        )
        gridPaint.strokeWidth = 2.6f

        val cols = ((endX - startX) / spacing).toInt() + 2
        val rows = ((endY - startY) / spacing).toInt() + 2
        val neededFloats = cols * rows * 2
        if (gridPointsBuffer.size < neededFloats) {
            gridPointsBuffer = FloatArray(max(neededFloats, gridPointsBuffer.size * 2))
        }

        var idx = 0
        var y = startY
        while (y <= endY) {
            var x = startX
            while (x <= endX) {
                gridPointsBuffer[idx++] = x
                gridPointsBuffer[idx++] = y
                x += spacing
            }
            y += spacing
        }
        if (idx > 0) {
            canvas.drawPoints(gridPointsBuffer, 0, idx, gridPaint)
        }
    }

    private fun drawViewportGrid(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        val rawSpacing = gridSettings.spacing.coerceIn(10f, 100f)
        val minLogicalSpacing = (6f / viewport.scale.coerceAtLeast(0.01f))
        val spacing = if (rawSpacing < minLogicalSpacing) {
            rawSpacing * ceil(minLogicalSpacing / rawSpacing)
        } else {
            rawSpacing
        }

        val baseColor = resolveColorCached(gridSettings.color, "#94A3B8")
        val alpha = (gridSettings.opacity.coerceIn(0.05f, 1.0f) * 255).toInt()
        gridPaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        gridPaint.strokeWidth = 2.6f

        val startX = floor(left / spacing) * spacing
        val startY = floor(top / spacing) * spacing
        val cols = ((right - startX) / spacing).toInt().coerceAtLeast(0) + 2
        val rows = ((bottom - startY) / spacing).toInt().coerceAtLeast(0) + 2
        val neededFloats = cols * rows * 2
        if (neededFloats <= 0) return
        if (gridPointsBuffer.size < neededFloats) {
            gridPointsBuffer = FloatArray(max(neededFloats, gridPointsBuffer.size * 2))
        }

        var idx = 0
        var y = startY
        while (y <= bottom) {
            var x = startX
            while (x <= right) {
                gridPointsBuffer[idx++] = x
                gridPointsBuffer[idx++] = y
                x += spacing
            }
            y += spacing
        }
        if (idx > 0) {
            canvas.drawPoints(gridPointsBuffer, 0, idx, gridPaint)
        }
    }

    private fun resolveColorCached(hex: String, fallbackHex: String): Int {
        val key = hex.trim().uppercase()
        return colorParseCache.getOrPut(key) {
            runCatching { Color.parseColor(key) }.getOrElse { Color.parseColor(fallbackHex) }
        }
    }

    private fun resolveDarkCanvasStrokeColor(hex: String): Int {
        val normalized = hex.trim().uppercase()
        if (normalized == "#111827" || normalized == "#000000" || normalized == "#0F172A") {
            return Color.parseColor("#F8FAFC")
        }
        return resolveColorCached(normalized, "#F8FAFC")
    }

    private fun pruneCompiledCacheIfNeeded(currentStrokes: List<Stroke>) {
        if (compiledStrokeCache.size <= currentStrokes.size + 64) return
        val activeIds = HashSet<String>(currentStrokes.size * 2)
        for (s in currentStrokes) {
            activeIds.add(s.id)
        }
        val iterator = compiledStrokeCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!activeIds.contains(entry.key)) {
                iterator.remove()
            }
        }
    }

    private fun getOrCompileStroke(stroke: Stroke): CompiledStroke {
        val existing = compiledStrokeCache[stroke.id]
        if (existing != null && existing.strokeRef === stroke) {
            return existing
        }
        val compiled = compileStroke(stroke)
        compiledStrokeCache[stroke.id] = compiled
        return compiled
    }

    private fun compileStroke(stroke: Stroke): CompiledStroke {
        val pts = stroke.points
        val bbox = StrokeGeometryMath.computeBoundingBox(stroke)
        val color = resolveDarkCanvasStrokeColor(stroke.color)

        if (pts.isEmpty()) {
            val emptyPath = Path()
            return CompiledStroke(
                strokeRef = stroke,
                boundingBox = bbox,
                resolvedColor = color,
                singlePointRadius = 0f,
                uniformPath = emptyPath,
                avgStrokeWidth = stroke.baseWidth,
                lodPath = emptyPath,
                widthBatches = emptyList()
            )
        }

        if (pts.size == 1) {
            val w = StrokeGeometryMath.computePointWidth(stroke.baseWidth, pts[0].pressure)
            val emptyPath = Path()
            return CompiledStroke(
                strokeRef = stroke,
                boundingBox = bbox,
                resolvedColor = color,
                singlePointRadius = w * 0.5f,
                uniformPath = null,
                avgStrokeWidth = w,
                lodPath = emptyPath,
                widthBatches = emptyList()
            )
        }

        val lodPath = Path()
        val first = pts[0]
        lodPath.moveTo(first.x, first.y)
        var pressureSum = first.pressure
        for (i in 1 until pts.size) {
            val pt = pts[i]
            lodPath.lineTo(pt.x, pt.y)
            pressureSum += pt.pressure
        }
        val avgPressure = pressureSum / pts.size.toFloat()
        val avgWidth = StrokeGeometryMath.computePointWidth(stroke.baseWidth, avgPressure)

        if (StrokeGeometryMath.hasUniformPressure(pts)) {
            return CompiledStroke(
                strokeRef = stroke,
                boundingBox = bbox,
                resolvedColor = color,
                singlePointRadius = 0f,
                uniformPath = lodPath,
                avgStrokeWidth = avgWidth,
                lodPath = lodPath,
                widthBatches = emptyList()
            )
        }

        // Agrupa segmentos por faixa quantizada de espessura (0.25f) para reduzir centenas de drawLine a ~6-10 drawPath
        val bucketPaths = LinkedHashMap<Int, Path>(12)
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val segPressure = (a.pressure + b.pressure) * 0.5f
            val segWidth = StrokeGeometryMath.computePointWidth(stroke.baseWidth, segPressure)
            val bucketKey = (segWidth * 4f).roundToInt().coerceAtLeast(2)
            val path = bucketPaths.getOrPut(bucketKey) { Path() }
            path.moveTo(a.x, a.y)
            path.lineTo(b.x, b.y)
        }

        val batches = ArrayList<WidthBatch>(bucketPaths.size)
        for ((bucketKey, path) in bucketPaths) {
            batches.add(WidthBatch(strokeWidth = bucketKey / 4f, path = path))
        }

        return CompiledStroke(
            strokeRef = stroke,
            boundingBox = bbox,
            resolvedColor = color,
            singlePointRadius = 0f,
            uniformPath = null,
            avgStrokeWidth = avgWidth,
            lodPath = lodPath,
            widthBatches = batches
        )
    }

    private fun drawCompiledStroke(canvas: Canvas, compiled: CompiledStroke, currentScale: Float) {
        val pts = compiled.strokeRef.points
        if (pts.isEmpty()) return

        strokePaint.color = compiled.resolvedColor

        if (pts.size == 1) {
            val p0 = pts[0]
            strokePaint.style = Paint.Style.FILL
            canvas.drawCircle(p0.x, p0.y, compiled.singlePointRadius, strokePaint)
            strokePaint.style = Paint.Style.STROKE
            return
        }

        val uniform = compiled.uniformPath
        if (uniform != null) {
            strokePaint.strokeWidth = compiled.avgStrokeWidth
            canvas.drawPath(uniform, strokePaint)
            return
        }

        // Level of Detail (LOD): se o zoom estiver afastado e a variação de pressão for sub-pixel,
        // desenha o traço inteiro em 1 única chamada drawPath
        if (currentScale * compiled.strokeRef.baseWidth < 1.6f) {
            strokePaint.strokeWidth = compiled.avgStrokeWidth
            canvas.drawPath(compiled.lodPath, strokePaint)
            return
        }

        for (batch in compiled.widthBatches) {
            strokePaint.strokeWidth = batch.strokeWidth
            canvas.drawPath(batch.path, strokePaint)
        }
    }

    private fun drawDynamicStroke(canvas: Canvas, stroke: Stroke) {
        val pts = stroke.points
        if (pts.isEmpty()) return

        strokePaint.color = resolveDarkCanvasStrokeColor(stroke.color)

        if (pts.size == 1) {
            val p0 = pts[0]
            val w = StrokeGeometryMath.computePointWidth(stroke.baseWidth, p0.pressure)
            strokePaint.style = Paint.Style.FILL
            canvas.drawCircle(p0.x, p0.y, w * 0.5f, strokePaint)
            strokePaint.style = Paint.Style.STROKE
            return
        }

        if (StrokeGeometryMath.hasUniformPressure(pts)) {
            val path = Path()
            path.moveTo(pts[0].x, pts[0].y)
            for (i in 1 until pts.size) {
                path.lineTo(pts[i].x, pts[i].y)
            }
            strokePaint.strokeWidth = StrokeGeometryMath.computePointWidth(stroke.baseWidth, pts[0].pressure)
            canvas.drawPath(path, strokePaint)
            return
        }

        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val avgPressure = (a.pressure + b.pressure) * 0.5f
            strokePaint.strokeWidth = StrokeGeometryMath.computePointWidth(stroke.baseWidth, avgPressure)
            canvas.drawLine(a.x, a.y, b.x, b.y, strokePaint)
        }
    }
}
