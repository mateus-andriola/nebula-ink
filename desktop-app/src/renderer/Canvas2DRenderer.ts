/**
 * Renderizador Incremental Canvas 2D para o Aplicativo Desktop.
 *
 * Otimizado para páginas com grande volume de traços:
 * 1. Detecção automática de append incremental no buffer offscreen (`committedLayer`), evitando
 *    redesenhar traços antigos quando um novo traço é confirmado em `page.updated`.
 * 2. Frustum Culling espacial pela `BoundingBox` lógica visível na janela.
 * 3. Cache de geometria compilada (`Path2D`) agrupada por faixas quantizadas de pressão e LOD dinâmico.
 * 4. Suporte a camada de papel/grade via CSS (`background-repeat: repeat`) com `transparent: true` ou fallback vetorial com Frustum Culling.
 */

import {
  type BoundingBox,
  DEFAULT_PAGE_HEIGHT,
  DEFAULT_PAGE_WIDTH,
  type GridSettings,
  type Stroke,
  type ViewportTransform,
  computePointWidth,
  computeStrokeBoundingBox,
  hasUniformPressure,
} from '../../../protocol/src/index.ts';

interface WidthBatch2D {
  strokeWidth: number;
  path: Path2D;
}

interface CompiledCanvasStroke {
  strokeRef: Stroke;
  boundingBox: BoundingBox;
  resolvedColor: string;
  singlePointRadius: number;
  avgStrokeWidth: number;
  uniformPath: Path2D | null;
  lodPath: Path2D | null;
  widthBatches: WidthBatch2D[];
}

export class Canvas2DRenderer {
  private committedLayer: HTMLCanvasElement | null = null;
  private committedCtx: CanvasRenderingContext2D | null = null;
  private committedDirty = true;
  private lastWidth = 0;
  private lastHeight = 0;
  private lastScale = -1;
  private lastPanX = Number.NaN;
  private lastPanY = Number.NaN;
  private lastProjectionScaleX = Number.NaN;
  private lastProjectionScaleY = Number.NaN;
  private lastPageWidth = DEFAULT_PAGE_WIDTH;
  private lastPageHeight = DEFAULT_PAGE_HEIGHT;
  private lastStrokesRef: Stroke[] | null = null;
  private lastStrokeIds: string[] = [];

  private readonly compiledStrokeCache = new Map<string, CompiledCanvasStroke>();

  public lastRenderDurationMs = 0;
  public lastRebuildDurationMs = 0;
  public lastVisibleStrokeCount = 0;

  public markCommittedDirty(): void {
    this.committedDirty = true;
  }

  public render(options: {
    canvas: HTMLCanvasElement;
    committedStrokes: Stroke[];
    provisionalStrokes: Map<string, Stroke>;
    grid: GridSettings;
    backgroundColor: string;
    viewport: ViewportTransform;
    pageWidth?: number;
    pageHeight?: number;
    viewportProjection?: { scaleX: number; scaleY: number };
    eraserPreview?: { x: number; y: number; radius: number } | null;
    transparent?: boolean;
  }): void {
    const renderStart = typeof performance !== 'undefined' ? performance.now() : Date.now();
    const {
      canvas,
      committedStrokes,
      provisionalStrokes,
      grid,
      backgroundColor,
      viewport,
      pageWidth = DEFAULT_PAGE_WIDTH,
      pageHeight = DEFAULT_PAGE_HEIGHT,
      viewportProjection = { scaleX: 1, scaleY: 1 },
      eraserPreview,
      transparent = false,
    } = options;

    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const width = canvas.width;
    const height = canvas.height;
    if (width <= 0 || height <= 0) return;

    const effectiveScaleX = viewport.scale * viewportProjection.scaleX;
    const effectiveScaleY = viewport.scale * viewportProjection.scaleY;
    const effectiveScale = Math.max(0.001, Math.min(effectiveScaleX, effectiveScaleY));

    const applyViewport = (target: CanvasRenderingContext2D): void => {
      target.translate(
        viewport.panX * viewportProjection.scaleX,
        viewport.panY * viewportProjection.scaleY
      );
      target.scale(effectiveScaleX, effectiveScaleY);
    };

    const visBounds = this.computeVisibleLogicalBounds(
      width,
      height,
      viewport,
      viewportProjection
    );

    if (
      (!this.committedLayer || this.lastWidth !== width || this.lastHeight !== height) &&
      typeof document !== 'undefined'
    ) {
      this.committedLayer = document.createElement('canvas');
      this.committedLayer.width = width;
      this.committedLayer.height = height;
      this.committedCtx = this.committedLayer.getContext('2d');
      this.lastWidth = width;
      this.lastHeight = height;
      this.committedDirty = true;
    }

    const transformOrPageChanged =
      this.lastScale !== viewport.scale ||
      this.lastPanX !== viewport.panX ||
      this.lastPanY !== viewport.panY ||
      this.lastProjectionScaleX !== viewportProjection.scaleX ||
      this.lastProjectionScaleY !== viewportProjection.scaleY ||
      this.lastPageWidth !== pageWidth ||
      this.lastPageHeight !== pageHeight;

    if (transformOrPageChanged) {
      this.committedDirty = true;
      this.lastScale = viewport.scale;
      this.lastPanX = viewport.panX;
      this.lastPanY = viewport.panY;
      this.lastProjectionScaleX = viewportProjection.scaleX;
      this.lastProjectionScaleY = viewportProjection.scaleY;
      this.lastPageWidth = pageWidth;
      this.lastPageHeight = pageHeight;
      this.lastStrokesRef = committedStrokes;
    } else if (this.lastStrokesRef !== committedStrokes) {
      this.lastStrokesRef = committedStrokes;
      if (!this.committedDirty && this.committedCtx && this.isIncrementalAppend(committedStrokes)) {
        // Desenha apenas os novos traços adicionados ao final sem reconstruir toda a camada!
        const startIdx = this.lastStrokeIds.length;
        if (startIdx < committedStrokes.length) {
          this.committedCtx.save();
          applyViewport(this.committedCtx);
          for (let i = startIdx; i < committedStrokes.length; i++) {
            const stroke = committedStrokes[i]!;
            const compiled = this.getOrCompileStroke(stroke);
            if (this.intersectsBounds(compiled.boundingBox, visBounds)) {
              this.drawCompiledStroke(this.committedCtx, compiled, effectiveScale);
            }
            this.lastStrokeIds.push(stroke.id);
          }
          this.committedCtx.restore();
        }
      } else {
        this.committedDirty = true;
      }
      this.pruneCompiledCacheIfNeeded(committedStrokes);
    }

    // 1. Limpar área externa da viewport (Modo Dark)
    ctx.clearRect(0, 0, width, height);
    if (!transparent) {
      ctx.fillStyle = '#020617';
      ctx.fillRect(0, 0, width, height);
    }

    // 2. Desenhar a folha apenas no modo caderno; o espelho mantém fundo transparente.
    ctx.save();
    applyViewport(ctx);

    if (!transparent) {
      ctx.fillStyle = 'rgba(0, 0, 0, 0.55)';
      ctx.fillRect(6, 8, pageWidth, pageHeight);

      const isLightDefaultBg =
        !backgroundColor ||
        backgroundColor.toUpperCase() === '#FFFFFF' ||
        backgroundColor.toUpperCase() === '#F8FAFC';
      ctx.fillStyle = isLightDefaultBg ? '#0F172A' : backgroundColor;
      ctx.fillRect(0, 0, pageWidth, pageHeight);

      ctx.strokeStyle = '#334155';
      ctx.lineWidth = 1.5 / viewport.scale;
      ctx.strokeRect(0, 0, pageWidth, pageHeight);

      if (grid.enabled) {
        this.drawDottedGrid(ctx, grid, pageWidth, pageHeight, visBounds);
      }
    }
    ctx.restore();

    // 3. Reconstruir camada incremental de traços confirmados apenas quando necessário
    if (this.committedDirty && this.committedCtx && this.committedLayer) {
      const rebuildStart = typeof performance !== 'undefined' ? performance.now() : Date.now();
      this.committedCtx.clearRect(0, 0, width, height);
      this.committedCtx.save();
      applyViewport(this.committedCtx);

      let visibleCount = 0;
      this.lastStrokeIds = new Array<string>(committedStrokes.length);
      for (let i = 0; i < committedStrokes.length; i++) {
        const stroke = committedStrokes[i]!;
        this.lastStrokeIds[i] = stroke.id;
        const compiled = this.getOrCompileStroke(stroke);
        if (!this.intersectsBounds(compiled.boundingBox, visBounds)) {
          continue;
        }
        visibleCount++;
        this.drawCompiledStroke(this.committedCtx, compiled, effectiveScale);
      }

      this.committedCtx.restore();
      this.committedDirty = false;
      this.lastVisibleStrokeCount = visibleCount;
      const rebuildEnd = typeof performance !== 'undefined' ? performance.now() : Date.now();
      this.lastRebuildDurationMs = rebuildEnd - rebuildStart;
    } else if (!this.committedLayer) {
      // Fallback para ambientes de teste sem DOM (document.createElement)
      ctx.save();
      applyViewport(ctx);
      let visibleCount = 0;
      for (const stroke of committedStrokes) {
        const compiled = this.getOrCompileStroke(stroke);
        if (!this.intersectsBounds(compiled.boundingBox, visBounds)) {
          continue;
        }
        visibleCount++;
        this.drawCompiledStroke(ctx, compiled, effectiveScale);
      }
      this.lastVisibleStrokeCount = visibleCount;
      ctx.restore();
    }

    if (this.committedLayer) {
      ctx.drawImage(this.committedLayer, 0, 0);
    }

    // 4. Desenhar traços provisórios (em andamento em tempo real via WebSocket ou S Pen local)
    if (provisionalStrokes.size > 0) {
      ctx.save();
      applyViewport(ctx);
      for (const stroke of provisionalStrokes.values()) {
        this.drawDynamicStroke(ctx, stroke);
      }
      ctx.restore();
    }

    // 5. Indicador de raio da borracha por traço inteiro
    if (eraserPreview) {
      ctx.save();
      applyViewport(ctx);
      ctx.beginPath();
      ctx.arc(eraserPreview.x, eraserPreview.y, eraserPreview.radius, 0, Math.PI * 2);
      ctx.strokeStyle = '#EF4444';
      ctx.lineWidth = 1.5 / viewport.scale;
      ctx.stroke();
      ctx.fillStyle = 'rgba(239, 68, 68, 0.08)';
      ctx.fill();
      ctx.restore();
    }

    const renderEnd = typeof performance !== 'undefined' ? performance.now() : Date.now();
    this.lastRenderDurationMs = renderEnd - renderStart;
  }

  /**
   * Adiciona incrementalmente apenas um novo traço confirmado ao buffer existente,
   * evitando redesenhar toda a página.
   */
  public appendCommittedStroke(stroke: Stroke, viewport: ViewportTransform): void {
    if (!this.committedCtx || this.committedDirty) {
      this.committedDirty = true;
      return;
    }
    this.committedCtx.save();
    this.committedCtx.translate(viewport.panX, viewport.panY);
    this.committedCtx.scale(viewport.scale, viewport.scale);
    const compiled = this.getOrCompileStroke(stroke);
    this.drawCompiledStroke(this.committedCtx, compiled, viewport.scale);
    this.lastStrokeIds.push(stroke.id);
    this.committedCtx.restore();
  }

  private isIncrementalAppend(newStrokes: Stroke[]): boolean {
    if (newStrokes.length < this.lastStrokeIds.length) {
      return false;
    }
    for (let i = 0; i < this.lastStrokeIds.length; i++) {
      if (newStrokes[i]!.id !== this.lastStrokeIds[i]) {
        return false;
      }
    }
    return true;
  }

  private computeVisibleLogicalBounds(
    width: number,
    height: number,
    viewport: ViewportTransform,
    projection: { scaleX: number; scaleY: number }
  ): BoundingBox {
    const sx = Math.max(0.0001, viewport.scale * projection.scaleX);
    const sy = Math.max(0.0001, viewport.scale * projection.scaleY);
    const tx = viewport.panX * projection.scaleX;
    const ty = viewport.panY * projection.scaleY;

    const minX = -tx / sx;
    const minY = -ty / sy;
    const maxX = (width - tx) / sx;
    const maxY = (height - ty) / sy;

    return {
      minX: Math.min(minX, maxX),
      minY: Math.min(minY, maxY),
      maxX: Math.max(minX, maxX),
      maxY: Math.max(minY, maxY),
    };
  }

  private intersectsBounds(a: BoundingBox, b: BoundingBox): boolean {
    return a.maxX >= b.minX && a.minX <= b.maxX && a.maxY >= b.minY && a.minY <= b.maxY;
  }

  private drawDottedGrid(
    ctx: CanvasRenderingContext2D,
    grid: GridSettings,
    pageWidth: number,
    pageHeight: number,
    visBounds: BoundingBox
  ): void {
    const spacing = Math.max(10, Math.min(100, Math.round(grid.spacing)));
    ctx.save();
    ctx.fillStyle = '#475569';
    ctx.globalAlpha = Math.max(0.15, Math.min(1.0, grid.opacity));

    const dotRadius = 1.35;
    const startX = Math.max(spacing, Math.ceil(visBounds.minX / spacing) * spacing);
    const endX = Math.min(pageWidth - 0.01, visBounds.maxX);
    const startY = Math.max(spacing, Math.ceil(visBounds.minY / spacing) * spacing);
    const endY = Math.min(pageHeight - 0.01, visBounds.maxY);

    ctx.beginPath();
    for (let y = startY; y <= endY; y += spacing) {
      for (let x = startX; x <= endX; x += spacing) {
        ctx.moveTo(x + dotRadius, y);
        ctx.arc(x, y, dotRadius, 0, Math.PI * 2);
      }
    }
    ctx.fill();
    ctx.restore();
  }

  private resolveDarkCanvasStrokeColor(hex: string): string {
    const upper = (hex || '').trim().toUpperCase();
    if (upper === '#111827' || upper === '#000000' || upper === '#0F172A') {
      return '#F8FAFC';
    }
    return hex;
  }

  private pruneCompiledCacheIfNeeded(currentStrokes: Stroke[]): void {
    if (this.compiledStrokeCache.size <= currentStrokes.length + 64) return;
    const activeIds = new Set<string>();
    for (const s of currentStrokes) {
      activeIds.add(s.id);
    }
    for (const id of this.compiledStrokeCache.keys()) {
      if (!activeIds.has(id)) {
        this.compiledStrokeCache.delete(id);
      }
    }
  }

  private getOrCompileStroke(stroke: Stroke): CompiledCanvasStroke {
    const existing = this.compiledStrokeCache.get(stroke.id);
    if (existing && existing.strokeRef === stroke) {
      return existing;
    }
    const compiled = this.compileStroke(stroke);
    this.compiledStrokeCache.set(stroke.id, compiled);
    return compiled;
  }

  private compileStroke(stroke: Stroke): CompiledCanvasStroke {
    const pts = stroke.points;
    const boundingBox = computeStrokeBoundingBox(stroke);
    const resolvedColor = this.resolveDarkCanvasStrokeColor(stroke.color);

    if (pts.length === 0) {
      return {
        strokeRef: stroke,
        boundingBox,
        resolvedColor,
        singlePointRadius: 0,
        avgStrokeWidth: stroke.baseWidth,
        uniformPath: null,
        lodPath: null,
        widthBatches: [],
      };
    }

    if (pts.length === 1) {
      const w = computePointWidth(stroke.baseWidth, pts[0]!.pressure);
      return {
        strokeRef: stroke,
        boundingBox,
        resolvedColor,
        singlePointRadius: w * 0.5,
        avgStrokeWidth: w,
        uniformPath: null,
        lodPath: null,
        widthBatches: [],
      };
    }

    let pressureSum = pts[0]!.pressure;
    for (let i = 1; i < pts.length; i++) {
      pressureSum += pts[i]!.pressure;
    }
    const avgPressure = pressureSum / pts.length;
    const avgStrokeWidth = computePointWidth(stroke.baseWidth, avgPressure);

    if (typeof Path2D === 'undefined') {
      return {
        strokeRef: stroke,
        boundingBox,
        resolvedColor,
        singlePointRadius: 0,
        avgStrokeWidth,
        uniformPath: null,
        lodPath: null,
        widthBatches: [],
      };
    }

    const lodPath = new Path2D();
    lodPath.moveTo(pts[0]!.x, pts[0]!.y);
    for (let i = 1; i < pts.length; i++) {
      lodPath.lineTo(pts[i]!.x, pts[i]!.y);
    }

    if (hasUniformPressure(pts)) {
      return {
        strokeRef: stroke,
        boundingBox,
        resolvedColor,
        singlePointRadius: 0,
        avgStrokeWidth,
        uniformPath: lodPath,
        lodPath,
        widthBatches: [],
      };
    }

    const bucketPaths = new Map<number, Path2D>();
    for (let i = 0; i < pts.length - 1; i++) {
      const a = pts[i]!;
      const b = pts[i + 1]!;
      const segPressure = (a.pressure + b.pressure) * 0.5;
      const segWidth = computePointWidth(stroke.baseWidth, segPressure);
      const bucketKey = Math.max(2, Math.round(segWidth * 4));
      let path = bucketPaths.get(bucketKey);
      if (!path) {
        path = new Path2D();
        bucketPaths.set(bucketKey, path);
      }
      path.moveTo(a.x, a.y);
      path.lineTo(b.x, b.y);
    }

    const widthBatches: WidthBatch2D[] = [];
    for (const [bucketKey, path] of bucketPaths.entries()) {
      widthBatches.push({ strokeWidth: bucketKey / 4, path });
    }

    return {
      strokeRef: stroke,
      boundingBox,
      resolvedColor,
      singlePointRadius: 0,
      avgStrokeWidth,
      uniformPath: null,
      lodPath,
      widthBatches,
    };
  }

  private drawCompiledStroke(
    ctx: CanvasRenderingContext2D,
    compiled: CompiledCanvasStroke,
    effectiveScale: number
  ): void {
    const pts = compiled.strokeRef.points;
    if (pts.length === 0) return;

    ctx.save();
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    ctx.strokeStyle = compiled.resolvedColor;
    ctx.fillStyle = compiled.resolvedColor;

    if (pts.length === 1) {
      const p0 = pts[0]!;
      ctx.beginPath();
      ctx.arc(p0.x, p0.y, compiled.singlePointRadius, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
      return;
    }

    if (compiled.uniformPath) {
      ctx.lineWidth = compiled.avgStrokeWidth;
      ctx.stroke(compiled.uniformPath);
      ctx.restore();
      return;
    }

    if (compiled.lodPath && effectiveScale * compiled.strokeRef.baseWidth < 1.6) {
      ctx.lineWidth = compiled.avgStrokeWidth;
      ctx.stroke(compiled.lodPath);
      ctx.restore();
      return;
    }

    if (compiled.widthBatches.length > 0) {
      for (const batch of compiled.widthBatches) {
        ctx.lineWidth = batch.strokeWidth;
        ctx.stroke(batch.path);
      }
      ctx.restore();
      return;
    }

    ctx.restore();
    this.drawDynamicStroke(ctx, compiled.strokeRef);
  }

  private drawDynamicStroke(ctx: CanvasRenderingContext2D, stroke: Stroke): void {
    const pts = stroke.points;
    if (pts.length === 0) return;

    const displayColor = this.resolveDarkCanvasStrokeColor(stroke.color);
    ctx.save();
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    ctx.strokeStyle = displayColor;
    ctx.fillStyle = displayColor;

    if (pts.length === 1) {
      const p0 = pts[0]!;
      const r = computePointWidth(stroke.baseWidth, p0.pressure) * 0.5;
      ctx.beginPath();
      ctx.arc(p0.x, p0.y, r, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
      return;
    }

    if (hasUniformPressure(pts)) {
      ctx.lineWidth = computePointWidth(stroke.baseWidth, pts[0]!.pressure);
      ctx.beginPath();
      ctx.moveTo(pts[0]!.x, pts[0]!.y);
      for (let i = 1; i < pts.length; i++) {
        ctx.lineTo(pts[i]!.x, pts[i]!.y);
      }
      ctx.stroke();
      ctx.restore();
      return;
    }

    for (let i = 0; i < pts.length - 1; i++) {
      const a = pts[i]!;
      const b = pts[i + 1]!;
      const avgPressure = (a.pressure + b.pressure) * 0.5;
      ctx.lineWidth = computePointWidth(stroke.baseWidth, avgPressure);
      ctx.beginPath();
      ctx.moveTo(a.x, a.y);
      ctx.lineTo(b.x, b.y);
      ctx.stroke();
    }

    ctx.restore();
  }
}
