package com.digitalnotebook.spen.input

import android.view.MotionEvent
import com.digitalnotebook.spen.engine.PageDocumentEngine
import com.digitalnotebook.spen.engine.WholeStrokeEraserSession
import com.digitalnotebook.spen.model.ActiveUiTool
import com.digitalnotebook.spen.model.BoundingBox
import com.digitalnotebook.spen.model.EraseOperationRecord
import com.digitalnotebook.spen.model.FingerMode
import com.digitalnotebook.spen.model.InputPreferences
import com.digitalnotebook.spen.model.ScrollMode
import com.digitalnotebook.spen.model.ShapeGeometryGenerator
import com.digitalnotebook.spen.model.ShapeToolKind
import com.digitalnotebook.spen.model.Stroke
import com.digitalnotebook.spen.model.StrokePoint
import com.digitalnotebook.spen.model.ViewportTransform
import com.digitalnotebook.spen.engine.StrokeGeometryMath
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.min
import kotlin.math.sqrt

enum class NativeToolKind {
    STYLUS,
    ERASER,
    FINGER,
    UNKNOWN
}

enum class ResolvedPointerRole {
    STYLUS_PEN,
    STYLUS_ERASER,
    FINGER_NAVIGATION,
    IGNORED
}

enum class CanvasInteractionMode {
    DRAW,
    RECTANGLE_ERASE,
    VECTOR_EDIT
}

data class CanvasToolOverlay(
    val mode: CanvasInteractionMode = CanvasInteractionMode.DRAW,
    val selectionBounds: BoundingBox? = null,
    val selectedVector: Stroke? = null,
    val previewStroke: Stroke? = null
)

enum class RouterMotionAction {
    ACTION_DOWN,
    ACTION_POINTER_DOWN,
    ACTION_MOVE,
    ACTION_POINTER_UP,
    ACTION_UP,
    ACTION_CANCEL,
    ACTION_HOVER_MOVE
}

data class HistoricalPointSample(
    val screenX: Float,
    val screenY: Float,
    val pressure: Float,
    val tilt: Float? = null,
    val orientation: Float? = null,
    val eventTimeMs: Long
)

data class PointerInputSample(
    val pointerId: Int,
    val toolKind: NativeToolKind,
    val screenX: Float,
    val screenY: Float,
    val pressure: Float,
    val tilt: Float? = null,
    val orientation: Float? = null,
    val stylusButtonPressed: Boolean = false,
    val historicalSamples: List<HistoricalPointSample> = emptyList()
)

data class RoutedMotionEvent(
    val action: RouterMotionAction,
    val actionPointerId: Int? = null,
    val downTimeMs: Long,
    val eventTimeMs: Long,
    val flagCanceled: Boolean = false,
    val pointers: List<PointerInputSample>
)

interface MotionRouterCallbacks {
    fun onProvisionalStrokeBegin(stroke: Stroke, operationId: String)
    fun onProvisionalStrokePoints(strokeId: String, seq: Int, addedPoints: List<StrokePoint>)
    fun onProvisionalStrokeCancelled(strokeId: String, operationId: String)
    fun onStrokeCommitted(stroke: Stroke, operationId: String)
    fun onStrokesErased(eraseRecord: EraseOperationRecord)
    fun onViewportUpdated(viewport: ViewportTransform)
    fun onHoverPreview(role: ResolvedPointerRole, logicalX: Float, logicalY: Float)
    fun onToolOverlayChanged(overlay: CanvasToolOverlay) {}
}

object ToolClassifier {
    /**
     * Distingue explicitamente a ferramenta de entrada antes de qualquer processamento:
     * 1. Dedo (FINGER) -> FINGER_NAVIGATION (nunca desenha nem apaga).
     * 2. Borracha nativa (ERASER) -> STYLUS_ERASER.
     * 3. S Pen (STYLUS) com botão físico lateral pressionado -> STYLUS_ERASER.
     * 4. S Pen (STYLUS) com botão solto -> STYLUS_PEN (ou STYLUS_ERASER se selecionado na UI).
     */
    fun classify(pointer: PointerInputSample, activeUiTool: ActiveUiTool): ResolvedPointerRole {
        return when (pointer.toolKind) {
            NativeToolKind.FINGER -> ResolvedPointerRole.FINGER_NAVIGATION
            NativeToolKind.ERASER -> ResolvedPointerRole.STYLUS_ERASER
            NativeToolKind.STYLUS -> {
                if (pointer.stylusButtonPressed || activeUiTool == ActiveUiTool.ERASER) {
                    ResolvedPointerRole.STYLUS_ERASER
                } else {
                    ResolvedPointerRole.STYLUS_PEN
                }
            }
            NativeToolKind.UNKNOWN -> ResolvedPointerRole.IGNORED
        }
    }
}

class MotionEventRouter(
    private var pageEngine: PageDocumentEngine,
    private val callbacks: MotionRouterCallbacks
) {
    var preferences: InputPreferences = InputPreferences()
        set(value) {
            field = value
            if (value.scrollMode == ScrollMode.FREE) {
                lockedAxis = null
            }
        }

    var viewport: ViewportTransform = ViewportTransform()
        private set

    private var canvasWidth = 0f
    private var canvasHeight = 0f
    private var mirrorBounds: MirrorNavigationBounds? = null
    private var mirrorFitScale = 1f

    val mirrorZoomFactor: Float
        get() = if (mirrorBounds == null) 1f else (viewport.scale / mirrorFitScale.coerceAtLeast(0.001f)).coerceAtLeast(0.01f)

    val mirrorNavigationBounds: MirrorNavigationBounds?
        get() = mirrorBounds

    data class MirrorNavigationBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = (right - left).coerceAtLeast(1f)
        val height: Float get() = (bottom - top).coerceAtLeast(1f)
    }

    var activeUiTool: ActiveUiTool = ActiveUiTool.PEN
    var activeShapeTool: ShapeToolKind = ShapeToolKind.NONE
    var interactionMode: CanvasInteractionMode = CanvasInteractionMode.DRAW
        private set
    var currentToolOverlay: CanvasToolOverlay = CanvasToolOverlay()
        private set
    var polygonSides: Int = 5
    var penColor: String = "#F8FAFC"
    var penBaseWidth: Float = 3.5f

    private var eraserSession = WholeStrokeEraserSession(pageEngine.spatialIndex, 14.0f)

    // Estado provisório da S Pen (Rejeição de Palma e Cancelamento)
    private var activeStylusPointerId: Int? = null
    private var activeStylusRole: ResolvedPointerRole? = null
    private var provisionalStroke: Stroke? = null
    private var provisionalOperationId: String? = null
    private var provisionalSeq: Int = 0
    private var strokeDownTimeMs: Long = 0L
    private var shapeStartLogical: Pair<Float, Float>? = null
    private var toolPointerId: Int? = null
    private var rectangleStart: Pair<Float, Float>? = null
    private var rectangleCurrent: Pair<Float, Float>? = null
    private var selectedVector: Stroke? = null
    private var vectorOriginal: Stroke? = null
    private var vectorPreview: Stroke? = null
    private var vectorDragStart: Pair<Float, Float>? = null
    private var vectorResizeAnchor: Pair<Float, Float>? = null
    private var vectorResizeCorner: Pair<Float, Float>? = null
    private var lastStylusHoverTimeMs: Long = -10_000L

    // Estado de gestos do dedo (Pan e Pinch Zoom)
    private val activeFingerPositions = LinkedHashMap<Int, Pair<Float, Float>>()
    private val initialFingerOrigins = HashMap<Int, Pair<Float, Float>>()
    private var lockedAxis: Char? = null // 'x' ou 'y'
    private var lastPinchDistance: Float? = null
    private var lastPinchCenter: Pair<Float, Float>? = null

    fun attachPageEngine(newEngine: PageDocumentEngine) {
        cancelAllActiveInteractions()
        pageEngine = newEngine
        selectedVector = null
        publishToolOverlay()
        eraserSession = WholeStrokeEraserSession(pageEngine.spatialIndex, eraserSession.eraserRadius)
    }

    fun setEraserRadius(radius: Float) {
        eraserSession.eraserRadius = radius
    }

    fun setInteractionMode(mode: CanvasInteractionMode) {
        if (interactionMode == mode) return
        interactionMode = mode
        toolPointerId = null
        rectangleStart = null
        rectangleCurrent = null
        vectorOriginal = null
        vectorPreview = null
        vectorDragStart = null
        vectorResizeAnchor = null
        vectorResizeCorner = null
        if (mode != CanvasInteractionMode.VECTOR_EDIT) selectedVector = null
        publishToolOverlay()
    }

    fun updateViewport(newViewport: ViewportTransform) {
        viewport = constrainMirrorViewport(newViewport)
        callbacks.onViewportUpdated(viewport)
    }

    fun setCanvasSize(width: Float, height: Float) {
        canvasWidth = width.coerceAtLeast(0f)
        canvasHeight = height.coerceAtLeast(0f)
        if (mirrorBounds != null) updateViewport(viewport)
    }

    fun setMirrorNavigationBounds(bounds: MirrorNavigationBounds?, fitToBounds: Boolean = false) {
        mirrorBounds = bounds
        if (bounds != null) {
            mirrorFitScale = min(canvasWidth / bounds.width, canvasHeight / bounds.height)
                .takeIf { it.isFinite() && it > 0f } ?: viewport.scale
            if (fitToBounds && canvasWidth > 0f && canvasHeight > 0f) {
                val fitScale = mirrorFitScale
                updateViewport(viewport.copy(scale = fitScale, panX = -bounds.left * fitScale, panY = -bounds.top * fitScale))
            } else {
                updateViewport(viewport)
            }
        }
    }

    private fun constrainMirrorViewport(candidate: ViewportTransform): ViewportTransform {
        val bounds = mirrorBounds ?: return candidate
        if (canvasWidth <= 0f || canvasHeight <= 0f) return candidate
        val fitScale = min(canvasWidth / bounds.width, canvasHeight / bounds.height).coerceAtLeast(0.001f)
        mirrorFitScale = fitScale
        // O monitor inteiro continua visível, com zoom out limitado a 150% do enquadramento inicial.
        val minScale = (fitScale / 1.5f).coerceAtLeast(0.001f)
        val scale = candidate.scale.coerceIn(minScale, fitScale * 128f)
        val visibleWidth = canvasWidth / scale
        val visibleHeight = canvasHeight / scale
        val left = if (visibleWidth >= bounds.width) bounds.left + (bounds.width - visibleWidth) / 2f
            else ( -candidate.panX / scale).coerceIn(bounds.left, bounds.right - visibleWidth)
        val top = if (visibleHeight >= bounds.height) bounds.top + (bounds.height - visibleHeight) / 2f
            else ( -candidate.panY / scale).coerceIn(bounds.top, bounds.bottom - visibleHeight)
        return candidate.copy(scale = scale, panX = -left * scale, panY = -top * scale)
    }

    private fun isInsideMirrorBounds(x: Float, y: Float): Boolean {
        val bounds = mirrorBounds ?: return true
        return x >= bounds.left && x <= bounds.right && y >= bounds.top && y <= bounds.bottom
    }

    private fun screenToLogicalForInput(screenX: Float, screenY: Float): Pair<Float, Float> {
        val logical = viewport.screenToLogical(screenX, screenY)
        val bounds = mirrorBounds ?: return logical
        return Pair(
            logical.first.coerceIn(bounds.left, bounds.right),
            logical.second.coerceIn(bounds.top, bounds.bottom)
        )
    }

    fun getProvisionalStroke(): Stroke? = provisionalStroke

    /**
     * Ponto de entrada principal para qualquer evento (Android MotionEvent convertido ou teste).
     */
    fun route(event: RoutedMotionEvent) {
        // 1. Respeitar imediatamente ACTION_CANCEL e FLAG_CANCELED (Política de Rejeição de Palma)
        if (event.action == RouterMotionAction.ACTION_CANCEL || event.flagCanceled) {
            cancelAllActiveInteractions()
            return
        }

        // 2. Identificar se há ponteiro de S Pen / Borracha
        val stylusPointer = event.pointers.firstOrNull {
            it.toolKind == NativeToolKind.STYLUS || it.toolKind == NativeToolKind.ERASER
        }

        if (interactionMode != CanvasInteractionMode.DRAW && stylusPointer != null) {
            handleSelectionTool(event, stylusPointer)
            return
        }

        if (event.action == RouterMotionAction.ACTION_HOVER_MOVE && stylusPointer != null) {
            lastStylusHoverTimeMs = event.eventTimeMs
            val role = ToolClassifier.classify(stylusPointer, activeUiTool)
            val (lx, ly) = screenToLogicalForInput(stylusPointer.screenX, stylusPointer.screenY)
            callbacks.onHoverPreview(role, lx, ly)
            if (preferences.palmRejection && activeFingerPositions.isNotEmpty()) {
                resetFingerState()
            }
            return
        }

        if (stylusPointer != null) {
            if (preferences.palmRejection && activeFingerPositions.isNotEmpty()) {
                resetFingerState()
            }
            handleStylusInput(event, stylusPointer)
            return
        }

        // 3. Bloquear gestos de dedo se a S Pen estiver escrevendo ou em hover recente (<150ms)
        if (activeStylusPointerId != null ||
            (preferences.palmRejection && (event.eventTimeMs - lastStylusHoverTimeMs) < 150L)
        ) {
            return
        }

        // 4. Processar navegação com dedo (Scroll / Zoom por pinça)
        if (interactionMode != CanvasInteractionMode.DRAW) {
            val finger = event.pointers.firstOrNull { it.toolKind == NativeToolKind.FINGER }
            if (finger != null) {
                handleSelectionTool(event, finger)
                return
            }
        }
        handleFingerNavigation(event)
    }

    private fun handleSelectionTool(event: RoutedMotionEvent, pointer: PointerInputSample) {
        val activeId = toolPointerId
        val sample = if (activeId == null) pointer else event.pointers.firstOrNull { it.pointerId == activeId } ?: pointer
        val (x, y) = screenToLogicalForInput(sample.screenX, sample.screenY)
        when (event.action) {
            RouterMotionAction.ACTION_DOWN, RouterMotionAction.ACTION_POINTER_DOWN -> {
                if (toolPointerId != null) return
                toolPointerId = sample.pointerId
                if (interactionMode == CanvasInteractionMode.RECTANGLE_ERASE) {
                    rectangleStart = Pair(x, y)
                    rectangleCurrent = Pair(x, y)
                } else {
                    beginVectorEdit(x, y)
                }
                publishToolOverlay()
            }
            RouterMotionAction.ACTION_MOVE -> {
                if (toolPointerId == null) return
                if (interactionMode == CanvasInteractionMode.RECTANGLE_ERASE) {
                    rectangleCurrent = Pair(x, y)
                } else {
                    updateVectorEdit(x, y)
                }
                publishToolOverlay()
            }
            RouterMotionAction.ACTION_UP, RouterMotionAction.ACTION_POINTER_UP -> {
                val releasedId = if (event.action == RouterMotionAction.ACTION_POINTER_UP) event.actionPointerId ?: sample.pointerId else sample.pointerId
                if (toolPointerId != sample.pointerId || toolPointerId != releasedId) return
                if (interactionMode == CanvasInteractionMode.RECTANGLE_ERASE) {
                    eraseRectangleSelection(event.eventTimeMs)
                } else {
                    commitVectorEdit(event.eventTimeMs)
                }
                clearToolGesture()
                publishToolOverlay()
            }
            RouterMotionAction.ACTION_CANCEL -> {
                clearToolGesture()
                publishToolOverlay()
            }
            else -> Unit
        }
    }

    private fun clearToolGesture() {
        toolPointerId = null
        rectangleStart = null
        rectangleCurrent = null
        vectorOriginal = null
        vectorPreview = null
        vectorDragStart = null
        vectorResizeAnchor = null
        vectorResizeCorner = null
    }

    private fun beginVectorEdit(x: Float, y: Float) {
        val current = selectedVector
        val bounds = current?.let(StrokeGeometryMath::computeBoundingBox)
        val handleRadius = 22f / viewport.scale.coerceAtLeast(0.001f)
        val corners = bounds?.let {
            listOf(
                Triple(Pair(it.minX, it.minY), Pair(it.maxX, it.maxY), Pair(it.minX, it.minY)),
                Triple(Pair(it.maxX, it.minY), Pair(it.minX, it.maxY), Pair(it.maxX, it.minY)),
                Triple(Pair(it.minX, it.maxY), Pair(it.maxX, it.minY), Pair(it.minX, it.maxY)),
                Triple(Pair(it.maxX, it.maxY), Pair(it.minX, it.minY), Pair(it.maxX, it.maxY))
            )
        }
        val resize = corners?.firstOrNull { (corner, _, _) -> kotlin.math.hypot(x - corner.first, y - corner.second) <= handleRadius }
        if (current != null && resize != null) {
            vectorOriginal = current
            vectorResizeCorner = resize.first
            vectorResizeAnchor = resize.second
            return
        }

        val hit = findStrokeAt(x, y)
        selectedVector = hit
        vectorOriginal = hit
        vectorDragStart = if (hit != null) Pair(x, y) else null
    }

    private fun findStrokeAt(x: Float, y: Float): Stroke? {
        val hitRadius = 20f / viewport.scale.coerceAtLeast(0.001f)
        return pageEngine.getStrokes().asReversed().firstOrNull { stroke ->
            val points = stroke.points
            if (points.isEmpty()) return@firstOrNull false
            val radius = hitRadius + stroke.baseWidth
            val bbox = pageEngine.spatialIndex.getBoundingBox(stroke.id)
            if (bbox != null) {
                if (x < bbox.minX - hitRadius || x > bbox.maxX + hitRadius ||
                    y < bbox.minY - hitRadius || y > bbox.maxY + hitRadius
                ) {
                    return@firstOrNull false
                }
            }
            if (points.size == 1) {
                kotlin.math.hypot(x - points[0].x, y - points[0].y) <= radius
            } else {
                (0 until points.lastIndex).any { index ->
                    val a = points[index]
                    val b = points[index + 1]
                    StrokeGeometryMath.distancePointToSegment(x, y, a.x, a.y, b.x, b.y) <= radius
                }
            }
        }
    }

    private fun updateVectorEdit(x: Float, y: Float) {
        val original = vectorOriginal ?: return
        val anchor = vectorResizeAnchor
        val corner = vectorResizeCorner
        vectorPreview = if (anchor != null && corner != null) {
            val dx = corner.first - anchor.first
            val dy = corner.second - anchor.second
            val safeDx = if (kotlin.math.abs(dx) < 0.01f) if (dx < 0f) -0.01f else 0.01f else dx
            val safeDy = if (kotlin.math.abs(dy) < 0.01f) if (dy < 0f) -0.01f else 0.01f else dy
            val sx = ((x - anchor.first) / safeDx).coerceIn(0.05f, 20f)
            val sy = ((y - anchor.second) / safeDy).coerceIn(0.05f, 20f)
            original.copy(points = original.points.map { point ->
                point.copy(x = anchor.first + (point.x - anchor.first) * sx, y = anchor.second + (point.y - anchor.second) * sy)
            }, baseWidth = original.baseWidth * sqrt(sx * sy))
        } else {
            val start = vectorDragStart ?: return
            var moveX = x - start.first
            var moveY = y - start.second
            mirrorBounds?.let { bounds ->
                val box = StrokeGeometryMath.computeBoundingBox(original)
                val minX = bounds.left - box.minX
                val maxX = bounds.right - box.maxX
                val minY = bounds.top - box.minY
                val maxY = bounds.bottom - box.maxY
                moveX = if (minX <= maxX) moveX.coerceIn(minX, maxX) else 0f
                moveY = if (minY <= maxY) moveY.coerceIn(minY, maxY) else 0f
            }
            original.copy(points = original.points.map { point -> point.copy(x = point.x + moveX, y = point.y + moveY) })
        }
    }

    private fun commitVectorEdit(timestamp: Long) {
        val original = vectorOriginal ?: return
        val updated = vectorPreview ?: return
        if (updated.points == original.points) return
        val eraseId = "op_vector_remove_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val removed = pageEngine.applyEraseStrokes(eraseId, listOf(original.id), listOf(original))
        if (removed.isNotEmpty()) {
            callbacks.onStrokesErased(
                EraseOperationRecord(eraseId, pageEngine.notebookId, pageEngine.pageId, listOf(original.id), removed, timestamp)
            )
        }
        val moved = updated.copy(id = "stk_${UUID.randomUUID().toString().replace("-", "").take(12)}", createdAt = timestamp)
        val addId = "op_vector_add_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        callbacks.onProvisionalStrokeBegin(moved, addId)
        callbacks.onProvisionalStrokePoints(moved.id, 1, moved.points)
        pageEngine.applyAddStroke(addId, moved)
        callbacks.onStrokeCommitted(moved, addId)
        selectedVector = moved
    }

    private fun eraseRectangleSelection(timestamp: Long) {
        val start = rectangleStart ?: return
        val end = rectangleCurrent ?: return
        val bounds = BoundingBox(
            minOf(start.first, end.first), minOf(start.second, end.second),
            maxOf(start.first, end.first), maxOf(start.second, end.second)
        )
        if (bounds.maxX - bounds.minX < 2f || bounds.maxY - bounds.minY < 2f) return
        val candidates = pageEngine.spatialIndex.queryViewport(
            bounds.minX - 25f,
            bounds.minY - 25f,
            bounds.maxX + 25f,
            bounds.maxY + 25f
        )
        emitEraseOperationIfAny(candidates.filter { strokeIntersectsRectangle(it, bounds) }, timestamp)
    }

    private fun strokeIntersectsRectangle(stroke: Stroke, bounds: BoundingBox): Boolean {
        val points = stroke.points
        if (points.isEmpty()) return false
        val tolerance = stroke.baseWidth * 0.75f
        val expanded = BoundingBox(
            bounds.minX - tolerance, bounds.minY - tolerance,
            bounds.maxX + tolerance, bounds.maxY + tolerance
        )
        val sBox = pageEngine.spatialIndex.getBoundingBox(stroke.id)
        if (sBox != null) {
            if (sBox.maxX < expanded.minX || sBox.minX > expanded.maxX ||
                sBox.maxY < expanded.minY || sBox.minY > expanded.maxY
            ) {
                return false
            }
            if (sBox.minX >= expanded.minX && sBox.maxX <= expanded.maxX &&
                sBox.minY >= expanded.minY && sBox.maxY <= expanded.maxY
            ) {
                return true
            }
        }
        if (points.any { it.x in expanded.minX..expanded.maxX && it.y in expanded.minY..expanded.maxY }) return true
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            var tMin = 0f
            var tMax = 1f
            val dx = b.x - a.x
            val dy = b.y - a.y
            val p = floatArrayOf(-dx, dx, -dy, dy)
            val q = floatArrayOf(a.x - expanded.minX, expanded.maxX - a.x, a.y - expanded.minY, expanded.maxY - a.y)
            var intersects = true
            for (j in 0..3) {
                if (kotlin.math.abs(p[j]) < 0.00001f) {
                    if (q[j] < 0f) intersects = false
                } else {
                    val ratio = q[j] / p[j]
                    if (p[j] < 0f) tMin = maxOf(tMin, ratio) else tMax = minOf(tMax, ratio)
                    if (tMin > tMax) intersects = false
                }
            }
            if (intersects) return true
        }
        return false
    }

    private fun publishToolOverlay() {
        val bounds = if (interactionMode == CanvasInteractionMode.RECTANGLE_ERASE) {
            val start = rectangleStart
            val end = rectangleCurrent
            if (start != null && end != null) {
                BoundingBox(minOf(start.first, end.first), minOf(start.second, end.second), maxOf(start.first, end.first), maxOf(start.second, end.second))
            } else null
        } else (vectorPreview ?: selectedVector)?.let(StrokeGeometryMath::computeBoundingBox)
        currentToolOverlay = CanvasToolOverlay(
            mode = interactionMode,
            selectionBounds = bounds,
            selectedVector = if (interactionMode == CanvasInteractionMode.VECTOR_EDIT) selectedVector else null,
            previewStroke = vectorPreview
        )
        callbacks.onToolOverlayChanged(currentToolOverlay)
    }

    private fun handleStylusInput(event: RoutedMotionEvent, pointer: PointerInputSample) {
        val currentRole = ToolClassifier.classify(pointer, activeUiTool)
        if (currentRole != ResolvedPointerRole.STYLUS_PEN &&
            currentRole != ResolvedPointerRole.STYLUS_ERASER
        ) {
            return
        }

        when (event.action) {
            RouterMotionAction.ACTION_DOWN,
            RouterMotionAction.ACTION_POINTER_DOWN -> {
                activeStylusPointerId = pointer.pointerId
                activeStylusRole = currentRole
                strokeDownTimeMs = if (event.downTimeMs > 0) event.downTimeMs else event.eventTimeMs

                if (currentRole == ResolvedPointerRole.STYLUS_PEN) {
                    val rawStart = viewport.screenToLogical(pointer.screenX, pointer.screenY)
                    if (!isInsideMirrorBounds(rawStart.first, rawStart.second)) {
                        provisionalStroke = null
                        provisionalOperationId = null
                        shapeStartLogical = null
                        return
                    }
                    val startPt = toLogicalPoint(
                        pointer.screenX,
                        pointer.screenY,
                        pointer.pressure,
                        pointer.tilt,
                        pointer.orientation,
                        event.eventTimeMs
                    )
                    shapeStartLogical = Pair(startPt.x, startPt.y)
                    val strokeId = "stk_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                    val opId = "op_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                    val stroke = Stroke(
                        id = strokeId,
                        pageId = pageEngine.pageId,
                        notebookId = pageEngine.notebookId,
                        color = penColor,
                        baseWidth = penBaseWidth,
                        toolType = "pen",
                        points = listOf(startPt),
                        createdAt = event.eventTimeMs
                    )
                    provisionalStroke = stroke
                    provisionalOperationId = opId
                    provisionalSeq = 0
                    callbacks.onProvisionalStrokeBegin(stroke, opId)
                } else {
                    // Botão lateral da S Pen pressionado -> Borracha por traço inteiro imediata
                    val (lx, ly) = screenToLogicalForInput(pointer.screenX, pointer.screenY)
                    val erased = eraserSession.beginPass(lx, ly)
                    emitEraseOperationIfAny(erased, event.eventTimeMs)
                }
            }

            RouterMotionAction.ACTION_MOVE -> {
                // Caso o botão lateral da S Pen seja pressionado durante o traço, descarta o traço provisório
                // e entra em modo borracha por traço inteiro
                if (activeStylusRole == ResolvedPointerRole.STYLUS_PEN &&
                    currentRole == ResolvedPointerRole.STYLUS_ERASER
                ) {
                    val cancelledStroke = provisionalStroke
                    val cancelledOpId = provisionalOperationId
                    provisionalStroke = null
                    provisionalOperationId = null
                    if (cancelledStroke != null && cancelledOpId != null) {
                        callbacks.onProvisionalStrokeCancelled(cancelledStroke.id, cancelledOpId)
                    }
                    activeStylusRole = ResolvedPointerRole.STYLUS_ERASER
                    val (lx, ly) = screenToLogicalForInput(pointer.screenX, pointer.screenY)
                    val erased = eraserSession.beginPass(lx, ly)
                    emitEraseOperationIfAny(erased, event.eventTimeMs)
                    return
                }

                val samples = ArrayList<HistoricalPointSample>(pointer.historicalSamples.size + 1)
                samples.addAll(pointer.historicalSamples)
                samples.add(
                    HistoricalPointSample(
                        screenX = pointer.screenX,
                        screenY = pointer.screenY,
                        pressure = pointer.pressure,
                        tilt = pointer.tilt,
                        orientation = pointer.orientation,
                        eventTimeMs = event.eventTimeMs
                    )
                )

                if (activeStylusRole == ResolvedPointerRole.STYLUS_PEN) {
                    val currentProvisional = provisionalStroke ?: return
                    val shapeOrigin = shapeStartLogical
                    if (activeShapeTool != ShapeToolKind.NONE && shapeOrigin != null) {
                        val (endLx, endLy) = screenToLogicalForInput(pointer.screenX, pointer.screenY)
                        val elapsed = (event.eventTimeMs - strokeDownTimeMs).coerceAtLeast(1L)
                        val shapePoints = ShapeGeometryGenerator.generateShapePoints(
                            shape = activeShapeTool,
                            x0 = shapeOrigin.first,
                            y0 = shapeOrigin.second,
                            x1 = endLx,
                            y1 = endLy,
                            polygonSides = polygonSides,
                            elapsedMs = elapsed
                        )
                        provisionalStroke = currentProvisional.copy(points = shapePoints)
                        return
                    }
                    val newPoints = ArrayList<StrokePoint>(samples.size)
                    for (sample in samples) {
                        newPoints.add(
                            toLogicalPoint(
                                sample.screenX,
                                sample.screenY,
                                sample.pressure,
                                sample.tilt,
                                sample.orientation,
                                sample.eventTimeMs
                            )
                        )
                    }
                    val updatedStroke = currentProvisional.copy(
                        points = currentProvisional.points + newPoints
                    )
                    provisionalStroke = updatedStroke
                    provisionalSeq += 1
                    callbacks.onProvisionalStrokePoints(updatedStroke.id, provisionalSeq, newPoints)
                } else if (activeStylusRole == ResolvedPointerRole.STYLUS_ERASER) {
                    val removedInMove = ArrayList<Stroke>()
                    for (sample in samples) {
                        val (lx, ly) = screenToLogicalForInput(sample.screenX, sample.screenY)
                        val erased = eraserSession.stepTo(lx, ly)
                        if (erased.isNotEmpty()) {
                            removedInMove.addAll(erased)
                        }
                    }
                    emitEraseOperationIfAny(removedInMove, event.eventTimeMs)
                }
            }

            RouterMotionAction.ACTION_UP,
            RouterMotionAction.ACTION_POINTER_UP -> {
                if (activeStylusRole == ResolvedPointerRole.STYLUS_PEN) {
                    val currentProvisional = provisionalStroke
                    val opId = provisionalOperationId
                    val shapeOrigin = shapeStartLogical
                    provisionalStroke = null
                    provisionalOperationId = null
                    shapeStartLogical = null
                    if (currentProvisional != null && opId != null) {
                        val finalPoints = if (activeShapeTool != ShapeToolKind.NONE && shapeOrigin != null) {
                            val (endLx, endLy) = screenToLogicalForInput(pointer.screenX, pointer.screenY)
                            val elapsed = (event.eventTimeMs - strokeDownTimeMs).coerceAtLeast(1L)
                            ShapeGeometryGenerator.generateShapePoints(
                                shape = activeShapeTool,
                                x0 = shapeOrigin.first,
                                y0 = shapeOrigin.second,
                                x1 = endLx,
                                y1 = endLy,
                                polygonSides = polygonSides,
                                elapsedMs = elapsed
                            )
                        } else {
                            val endPt = toLogicalPoint(
                                pointer.screenX,
                                pointer.screenY,
                                pointer.pressure,
                                pointer.tilt,
                                pointer.orientation,
                                event.eventTimeMs
                            )
                            val lastPt = currentProvisional.points.lastOrNull()
                            val rawPoints = if (lastPt == null ||
                                hypot(lastPt.x - endPt.x, lastPt.y - endPt.y) > 0.01f
                            ) {
                                currentProvisional.points + endPt
                            } else {
                                currentProvisional.points
                            }
                            StrokeGeometryMath.simplifyStrokePoints(rawPoints)
                        }
                        val committed = currentProvisional.copy(points = finalPoints)
                        pageEngine.applyAddStroke(opId, committed)
                        callbacks.onStrokeCommitted(committed, opId)
                    }
                } else if (activeStylusRole == ResolvedPointerRole.STYLUS_ERASER) {
                    val (lx, ly) = screenToLogicalForInput(pointer.screenX, pointer.screenY)
                    val erased = eraserSession.stepTo(lx, ly)
                    emitEraseOperationIfAny(erased, event.eventTimeMs)
                    eraserSession.endPass()
                }
                activeStylusPointerId = null
                activeStylusRole = null
            }

            else -> Unit
        }
    }

    private fun handleFingerNavigation(event: RoutedMotionEvent) {
        val fingers = event.pointers.filter { it.toolKind == NativeToolKind.FINGER }
        if (fingers.isEmpty()) return

        when (event.action) {
            RouterMotionAction.ACTION_DOWN,
            RouterMotionAction.ACTION_POINTER_DOWN -> {
                for (fp in fingers) {
                    val pos = Pair(fp.screenX, fp.screenY)
                    activeFingerPositions[fp.pointerId] = pos
                    if (!initialFingerOrigins.containsKey(fp.pointerId)) {
                        initialFingerOrigins[fp.pointerId] = pos
                    }
                }
                lockedAxis = null
                if (fingers.size >= 2) {
                    val p1 = fingers[0]
                    val p2 = fingers[1]
                    lastPinchDistance = hypot(p2.screenX - p1.screenX, p2.screenY - p1.screenY)
                    lastPinchCenter = Pair(
                        (p1.screenX + p2.screenX) * 0.5f,
                        (p1.screenY + p2.screenY) * 0.5f
                    )
                }
            }

            RouterMotionAction.ACTION_MOVE -> {
                if (fingers.size >= 2) {
                    val p1 = fingers[0]
                    val p2 = fingers[1]
                    val currentDist = hypot(p2.screenX - p1.screenX, p2.screenY - p1.screenY)
                    val currentCenter = Pair(
                        (p1.screenX + p2.screenX) * 0.5f,
                        (p1.screenY + p2.screenY) * 0.5f
                    )
                    val prevDist = lastPinchDistance
                    val prevCenter = lastPinchCenter

                    if (preferences.pinchZoom && prevDist != null && prevDist > 5f && prevCenter != null) {
                        val scaleFactor = currentDist / prevDist
                        val (panDx, panDy) = filterPanDelta(
                            currentCenter.first - prevCenter.first,
                            currentCenter.second - prevCenter.second
                        )
                        updateViewport(viewport.applyPinchZoom(
                            scaleFactor = scaleFactor,
                            focalScreenX = currentCenter.first,
                            focalScreenY = currentCenter.second,
                            panDeltaX = panDx,
                            panDeltaY = panDy
                        ))
                    }

                    lastPinchDistance = currentDist
                    lastPinchCenter = currentCenter
                    for (fp in fingers) {
                        activeFingerPositions[fp.pointerId] = Pair(fp.screenX, fp.screenY)
                    }
                    return
                }

                // Scroll com 1 dedo
                val fp = fingers[0]
                val prev = activeFingerPositions[fp.pointerId]
                activeFingerPositions[fp.pointerId] = Pair(fp.screenX, fp.screenY)

                if (prev == null || preferences.fingerMode == FingerMode.NONE) return

                val rawDx = fp.screenX - prev.first
                val rawDy = fp.screenY - prev.second

                if (preferences.scrollMode == ScrollMode.AXIS_LOCKED && lockedAxis == null) {
                    val origin = initialFingerOrigins[fp.pointerId] ?: prev
                    val totalDx = abs(fp.screenX - origin.first)
                    val totalDy = abs(fp.screenY - origin.second)
                    if (totalDx > 6f || totalDy > 6f) {
                        lockedAxis = if (totalDx >= totalDy) 'x' else 'y'
                    }
                }

                val (dx, dy) = filterPanDelta(rawDx, rawDy)
                if (dx != 0f || dy != 0f) {
                    updateViewport(viewport.copy(
                        panX = viewport.panX + dx,
                        panY = viewport.panY + dy
                    ))
                }
            }

            RouterMotionAction.ACTION_POINTER_UP -> {
                event.actionPointerId?.let {
                    activeFingerPositions.remove(it)
                    initialFingerOrigins.remove(it)
                }
                lastPinchDistance = null
                lastPinchCenter = null
            }

            RouterMotionAction.ACTION_UP -> {
                resetFingerState()
            }

            else -> Unit
        }
    }

    private fun filterPanDelta(rawDx: Float, rawDy: Float): Pair<Float, Float> {
        if (preferences.fingerMode == FingerMode.NONE) return Pair(0f, 0f)

        var dx = rawDx
        var dy = rawDy

        when (preferences.fingerMode) {
            FingerMode.HORIZONTAL -> dy = 0f
            FingerMode.VERTICAL -> dx = 0f
            else -> Unit
        }

        if (preferences.scrollMode == ScrollMode.AXIS_LOCKED && lockedAxis != null) {
            if (lockedAxis == 'x') dy = 0f else dx = 0f
        }

        return Pair(dx, dy)
    }

    private fun toLogicalPoint(
        screenX: Float,
        screenY: Float,
        pressure: Float,
        tilt: Float?,
        orientation: Float?,
        eventTimeMs: Long
    ): StrokePoint {
        val (lx, ly) = screenToLogicalForInput(screenX, screenY)
        val clampedPressure = pressure.coerceIn(0.01f, 1.0f)
        return StrokePoint(
            x = (lx * 1000f).roundToInt() / 1000f,
            y = (ly * 1000f).roundToInt() / 1000f,
            pressure = (clampedPressure * 10000f).roundToInt() / 10000f,
            tiltX = tilt,
            orientation = orientation,
            t = (eventTimeMs - strokeDownTimeMs).coerceAtLeast(0L)
        )
    }

    private fun emitEraseOperationIfAny(erasedStrokes: List<Stroke>, timestamp: Long) {
        if (erasedStrokes.isEmpty()) return
        val opId = "op_erase_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val targetIds = erasedStrokes.map { it.id }
        pageEngine.applyEraseStrokes(opId, targetIds, erasedStrokes)
        val record = EraseOperationRecord(
            operationId = opId,
            notebookId = pageEngine.notebookId,
            pageId = pageEngine.pageId,
            targetStrokeIds = targetIds,
            removedStrokes = erasedStrokes,
            timestamp = timestamp
        )
        callbacks.onStrokesErased(record)
    }

    private fun cancelAllActiveInteractions() {
        val cancelledStroke = provisionalStroke
        val cancelledOpId = provisionalOperationId
        provisionalStroke = null
        provisionalOperationId = null
        shapeStartLogical = null
        if (cancelledStroke != null && cancelledOpId != null) {
            callbacks.onProvisionalStrokeCancelled(cancelledStroke.id, cancelledOpId)
        }
        eraserSession.endPass()
        clearToolGesture()
        publishToolOverlay()
        activeStylusPointerId = null
        activeStylusRole = null
        resetFingerState()
    }

    private fun resetFingerState() {
        activeFingerPositions.clear()
        initialFingerOrigins.clear()
        lockedAxis = null
        lastPinchDistance = null
        lastPinchCenter = null
    }

    companion object {
        /**
         * Converte um android.view.MotionEvent real (com pontos históricos de 240Hz da S Pen)
         * para o modelo estruturado RoutedMotionEvent.
         */
        fun fromAndroidMotionEvent(event: MotionEvent): RoutedMotionEvent {
            val actionMasked = event.actionMasked
            val mappedAction = when (actionMasked) {
                MotionEvent.ACTION_DOWN -> RouterMotionAction.ACTION_DOWN
                MotionEvent.ACTION_POINTER_DOWN -> RouterMotionAction.ACTION_POINTER_DOWN
                MotionEvent.ACTION_MOVE -> RouterMotionAction.ACTION_MOVE
                MotionEvent.ACTION_POINTER_UP -> RouterMotionAction.ACTION_POINTER_UP
                MotionEvent.ACTION_UP -> RouterMotionAction.ACTION_UP
                MotionEvent.ACTION_CANCEL -> RouterMotionAction.ACTION_CANCEL
                MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_EXIT -> RouterMotionAction.ACTION_HOVER_MOVE
                else -> RouterMotionAction.ACTION_MOVE
            }

            val isFlagCanceled = (event.flags and MotionEvent.FLAG_CANCELED) != 0
            val stylusButtonPressed =
                (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ||
                (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0

            val pointerCount = event.pointerCount
            val historySize = event.historySize
            val pointers = ArrayList<PointerInputSample>(pointerCount)

            for (pIndex in 0 until pointerCount) {
                val nativeTool = when (event.getToolType(pIndex)) {
                    MotionEvent.TOOL_TYPE_STYLUS -> NativeToolKind.STYLUS
                    MotionEvent.TOOL_TYPE_ERASER -> NativeToolKind.ERASER
                    MotionEvent.TOOL_TYPE_FINGER -> NativeToolKind.FINGER
                    else -> NativeToolKind.UNKNOWN
                }

                val historical = ArrayList<HistoricalPointSample>(historySize)
                if (mappedAction == RouterMotionAction.ACTION_MOVE && historySize > 0) {
                    for (h in 0 until historySize) {
                        historical.add(
                            HistoricalPointSample(
                                screenX = event.getHistoricalX(pIndex, h),
                                screenY = event.getHistoricalY(pIndex, h),
                                pressure = event.getHistoricalPressure(pIndex, h),
                                tilt = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pIndex, h),
                                orientation = event.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, pIndex, h),
                                eventTimeMs = event.getHistoricalEventTime(h)
                            )
                        )
                    }
                }

                pointers.add(
                    PointerInputSample(
                        pointerId = event.getPointerId(pIndex),
                        toolKind = nativeTool,
                        screenX = event.getX(pIndex),
                        screenY = event.getY(pIndex),
                        pressure = event.getPressure(pIndex),
                        tilt = event.getAxisValue(MotionEvent.AXIS_TILT, pIndex),
                        orientation = event.getAxisValue(MotionEvent.AXIS_ORIENTATION, pIndex),
                        stylusButtonPressed = stylusButtonPressed,
                        historicalSamples = historical
                    )
                )
            }

            val actionPointerId = if (
                actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
                actionMasked == MotionEvent.ACTION_POINTER_UP
            ) {
                event.getPointerId(event.actionIndex)
            } else {
                null
            }

            return RoutedMotionEvent(
                action = mappedAction,
                actionPointerId = actionPointerId,
                downTimeMs = event.downTime,
                eventTimeMs = event.eventTime,
                flagCanceled = isFlagCanceled,
                pointers = pointers
            )
        }
    }
}
