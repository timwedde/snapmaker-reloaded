<script lang="ts">
  import type { Panel } from './api'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'
  import { swipeSelect } from './swipe'

  type MeshData = { nx: number; ny: number; heights: number[] }
  type RGB = [number, number, number]

  const DEFAULT_ANGLES: [number, number] = [-0.62, 0.56]
  const W = 680
  const H = 580
  const HALF = 184
  const TAU = Math.PI * 2
  const MIN_TILT = (15 * Math.PI) / 180
  const MAX_TILT = (75 * Math.PI) / 180

  let { panel, close }: { panel: Panel; close: () => void } = $props()

  let surface = $state(false)
  let modePreview = $state<boolean | null>(null)
  let angles = $state<[number, number]>([...DEFAULT_ANGLES])
  let dragging = $state(false)
  let dragStart: { id: number; x: number; y: number; angles: [number, number] } | null = null
  let mesh = $state.raw<LoadedMesh | null>()
  let loadError = $state('')

  type LoadedMesh = {
    nx: number
    ny: number
    heights: number[]
    rows: { value: number; color: string }[][]
    low: number
    high: number
    mid: number
    span: number
  }

  const showSurface = $derived(modePreview ?? surface)
  const plot = $derived(mesh && showSurface ? buildSurface(mesh, angles) : null)

  // Rune diverging 3-stop RGB heatmap (Heights::shade in src/view/calibrate.rs).
  function shadeRgb(t: number): RGB {
    const end: RGB = t < 0 ? [38, 132, 255] : [255, 85, 25]
    const k = Math.abs(t) * 2
    const base: RGB = [20, 184, 118]
    return [
      Math.max(0, Math.min(255, Math.round(base[0] + (end[0] - base[0]) * k))),
      Math.max(0, Math.min(255, Math.round(base[1] + (end[1] - base[1]) * k))),
      Math.max(0, Math.min(255, Math.round(base[2] + (end[2] - base[2]) * k))),
    ]
  }

  function rgbCss([r, g, b]: RGB) {
    return `rgb(${r}, ${g}, ${b})`
  }

  function mixOled([r, g, b]: RGB, t: number) {
    return `rgb(${Math.round(11 + (r - 11) * t)}, ${Math.round(12 + (g - 12) * t)}, ${Math.round(14 + (b - 14) * t)})`
  }

  $effect(() => {
    let cancelled = false
    mesh = undefined
    loadError = ''
    panel.request<MeshData | null>('/printer/mesh').then(raw => {
      if (cancelled) return
      if (!raw || raw.nx <= 1 || raw.ny <= 1 || raw.heights.length !== raw.nx * raw.ny) {
        mesh = null
        return
      }
      const { nx, ny, heights } = raw
      const low = Math.min(...heights)
      const high = Math.max(...heights)
      const span = Math.max(high - low, 0.001)
      const mid = (low + high) * 0.5
      const colorOf = (v: number) => shadeRgb((v - mid) / span)
      const cells = heights.map(value => ({ value, color: rgbCss(colorOf(value)) }))
      // Controller rows begin at the front. Reverse rows so front edge is at bottom.
      const rows = Array.from({ length: ny }, (_, i) => cells.slice(i * nx, (i + 1) * nx)).reverse()
      mesh = { nx, ny, heights, rows, low, high, mid, span }
    }).catch(err => {
      if (!cancelled) loadError = err instanceof Error ? err.message : 'Unable to read saved mesh.'
    })
    return () => { cancelled = true }
  })

  // Exact port of Heights::surface in artifex-panel/src/view/calibrate/surface.rs.
  function buildSurface(
    mesh: { nx: number; ny: number; heights: number[]; low: number; high: number; mid: number; span: number },
    [yaw, tilt]: [number, number],
  ) {
    const { nx, ny, heights, low, high, mid, span } = mesh
    const sin = Math.sin(yaw)
    const cos = Math.cos(yaw)
    const rise = Math.sin(tilt)
    const run = Math.cos(tilt)
    const project = (x: number, y: number, z: number): [number, number] => {
      const depth = x * sin + y * cos
      return [W / 2 + x * cos - y * sin, H / 2 - depth * rise - z * run]
    }
    const scale = 120 / Math.max(high - low, 0.05)

    const vertices: { p: [number, number]; base: [number, number]; rgb: RGB; css: string }[] = []
    const baseLines: [number, number, number, number][] = []
    const dropLines: [number, number, number, number][] = []

    for (let i = 0; i < heights.length; i++) {
      const x = HALF * ((2 * (i % nx)) / (nx - 1) - 1)
      const y = HALF * ((2 * Math.floor(i / nx)) / (ny - 1) - 1)
      const base = project(x, y, -80)
      const p = project(x, y, (heights[i] - mid) * scale)
      const rgb = shadeRgb((heights[i] - mid) / span)
      vertices.push({ p, base, rgb, css: rgbCss(rgb) })
      dropLines.push([base[0], base[1], p[0], p[1]])
      if (i % nx > 0) {
        const prev = vertices[i - 1].base
        baseLines.push([prev[0], prev[1], base[0], base[1]])
      }
      if (i >= nx) {
        const prev = vertices[i - nx].base
        baseLines.push([prev[0], prev[1], base[0], base[1]])
      }
    }

    type Tri = {
      pts: string
      face: string
      edges: { x1: number; y1: number; x2: number; y2: number; color: string }[]
      dots: { cx: number; cy: number; color: string }[]
    }
    const tris: Tri[] = []
    const upperFirst = sin * (nx - 1) + cos * (ny - 1) > 0

    for (let row = 0; row < ny - 1; row++) {
      const y = cos > 0 ? ny - 2 - row : row
      for (let col = 0; col < nx - 1; col++) {
        const x = sin > 0 ? nx - 2 - col : col
        const a = y * nx + x
        const b = a + 1
        const d = a + nx
        const e = d + 1
        for (const i of upperFirst ? [e, a] : [a, e]) {
          const avg = (heights[i] + heights[b] + heights[d]) / 3
          const face = mixOled(shadeRgb((avg - mid) / span), 0.24)
          const vi = vertices[i]
          const vb = vertices[b]
          const vd = vertices[d]
          const pts = `${vi.p[0].toFixed(1)},${vi.p[1].toFixed(1)} ${vb.p[0].toFixed(1)},${vb.p[1].toFixed(1)} ${vd.p[0].toFixed(1)},${vd.p[1].toFixed(1)}`
          const edges: Tri['edges'] = []
          for (const other of [vb, vd]) {
            const mx = (vi.p[0] + other.p[0]) * 0.5
            const my = (vi.p[1] + other.p[1]) * 0.5
            edges.push(
              { x1: vi.p[0], y1: vi.p[1], x2: mx, y2: my, color: vi.css },
              { x1: mx, y1: my, x2: other.p[0], y2: other.p[1], color: other.css },
            )
          }
          tris.push({
            pts,
            face,
            edges,
            dots: [vi, vb, vd].map(v => ({ cx: v.p[0], cy: v.p[1], color: v.css })),
          })
        }
      }
    }

    const len = Math.hypot(sin * rise, cos) || 1
    const dx = (sin * rise) / len
    const dy = cos / len
    const offset = 80 * run * Math.abs(dy) + 36 * Math.abs(dx) + 14 * Math.abs(dy) + 7
    const [fx, fy] = project(0, -HALF, 0)
    const front = { x: fx + dx * offset, y: fy + dy * offset }

    return { baseLines, dropLines, tris, front }
  }

  function onPointerDown(e: PointerEvent) {
    const el = e.currentTarget as HTMLElement
    el.setPointerCapture(e.pointerId)
    dragging = true
    dragStart = { id: e.pointerId, x: e.clientX, y: e.clientY, angles: [...angles] }
  }

  function onPointerMove(e: PointerEvent) {
    if (!dragStart || dragStart.id !== e.pointerId) return
    const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
    const scaleX = rect.width ? W / rect.width : 1
    const scaleY = rect.height ? H / rect.height : 1
    const dx = (e.clientX - dragStart.x) * scaleX
    const dy = (e.clientY - dragStart.y) * scaleY
    const yaw = (((dragStart.angles[0] + (TAU * dx) / W) % TAU) + TAU) % TAU
    const tilt = Math.max(MIN_TILT, Math.min(MAX_TILT, dragStart.angles[1] + (2 * dy) / H))
    angles = [yaw, tilt]
  }

  function onPointerUp(e: PointerEvent) {
    if (!dragStart || dragStart.id !== e.pointerId) return
    dragging = false
    dragStart = null
  }
</script>

<Modal title="Saved bed mesh" xl bare {close}>
  {#if loadError}
    <p class="notice" role="alert">{loadError}</p>
    <button type="button" class="close-key" onclick={close}>Back</button>
  {:else if mesh === undefined}
    <div class="screen loading-box">
      <span class="label muted" role="status">Reading mesh…</span>
    </div>
  {:else if mesh}
    <div class="mesh-shell">
        <div class="screen mesh-left">
          <div class="row spread label muted">
            <span>BED MESH · {mesh.nx}×{mesh.ny}</span>
            <span>UNITS · MM</span>
          </div>

          <div class="viewport">
            {#if showSurface && plot}
              <div
                class={['surface-stage', { dragging }]}
                role="img"
                aria-label="3D bed mesh surface. Drag to rotate."
                onpointerdown={onPointerDown}
                onpointermove={onPointerMove}
                onpointerup={onPointerUp}
                onpointercancel={onPointerUp}
              >
                <svg viewBox="0 0 {W} {H}" preserveAspectRatio="xMidYMid meet">
                  {#each plot.baseLines as [x1, y1, x2, y2]}
                    <line {x1} {y1} {x2} {y2} stroke="#323944" stroke-width="1.5" stroke-linecap="round"/>
                  {/each}
                  {#each plot.dropLines as [x1, y1, x2, y2]}
                    <line {x1} {y1} {x2} {y2} stroke="#363c46" stroke-width="1.5" stroke-linecap="round"/>
                  {/each}
                  {#each plot.tris as tri}
                    <polygon points={tri.pts} fill={tri.face}/>
                    {#each tri.edges as edge}
                      <line
                        x1={edge.x1} y1={edge.y1} x2={edge.x2} y2={edge.y2}
                        stroke={edge.color} stroke-width="3.5" stroke-linecap="round"
                      />
                    {/each}
                    {#each tri.dots as dot}
                      <circle cx={dot.cx} cy={dot.cy} r="5" fill={dot.color}/>
                    {/each}
                  {/each}
                  <g transform="translate({plot.front.x - 36}, {plot.front.y - 14})">
                    <rect width="72" height="28" rx="6" fill="#21262d"/>
                    <text
                      x="36" y="18.5"
                      text-anchor="middle"
                      fill="#f0f1f3"
                      font-family="var(--mono)"
                      font-size="14"
                      font-weight="700"
                    >FRONT</text>
                  </g>
                </svg>
              </div>
            {:else}
              <div class="grid" aria-label="Measured heights, front edge at bottom">
                {#each mesh.rows as row}
                  <div class="samples">
                    {#each row as cell}
                      <div class="cell" style:background={cell.color}>
                        <span>{cell.value.toFixed(3)}</span>
                      </div>
                    {/each}
                  </div>
                {/each}
              </div>
            {/if}
          </div>

          <div class="row spread mesh-foot">
            {#if showSurface}
              <span class="label muted">DRAG TO ROTATE · HEIGHT EXAGGERATED</span>
              <button
                type="button"
                class="reset-btn"
                onclick={() => angles = [...DEFAULT_ANGLES]}
              >
                <Icon name="refresh" size={16}/>
                <span>Reset view</span>
              </button>
            {:else}
              <span class="label muted">FRONT EDGE ↓</span>
            {/if}
          </div>
        </div>

        <div class="mesh-right">
          <div
            class="mode-bar"
            role="group"
            aria-label="Mesh view mode"
            {@attach swipeSelect(() => ({
              preview: (i) => { modePreview = i !== null ? i === 1 : null },
              commit: (i) => { modePreview = null; surface = i === 1 },
            }))}
          >
            <button
              type="button"
              class="mode-key"
              aria-pressed={!showSurface}
              onclick={() => surface = false}
            >Heights</button>
            <button
              type="button"
              class="mode-key"
              aria-pressed={showSurface}
              onclick={() => surface = true}
            >3D</button>
          </div>

          <div class="screen stats-oled">
            <div class="row spread">
              <span class="label saved-tag">SAVED MESH</span>
              <span class="label muted">{mesh.nx}×{mesh.ny}</span>
            </div>
            <div class="oled-rule" aria-hidden="true"></div>
            <div class="row spread stat-row">
              <span class="stat-label">Range</span>
              <span class="stat-val">{(mesh.high - mesh.low).toFixed(3)} mm</span>
            </div>
            <div class="oled-rule" aria-hidden="true"></div>
            <div class="row spread stat-row">
              <span class="stat-label">Lowest</span>
              <span class="stat-val low">{mesh.low.toFixed(3)} mm</span>
            </div>
            <div class="row spread stat-row">
              <span class="stat-label">Highest</span>
              <span class="stat-val high">{mesh.high.toFixed(3)} mm</span>
            </div>
            <div class="scale-wrap">
              <div class="scale-bar" aria-hidden="true"></div>
              <div class="row spread label muted">
                <span>LOW</span>
                <span>HIGH</span>
              </div>
            </div>
          </div>

          <button type="button" class="close-key" onclick={close}>Back</button>
        </div>
      </div>
    {:else}
      <div class="screen loading-box">
        <span class="label muted">No saved mesh is available.</span>
      </div>
      <button type="button" class="close-key" onclick={close}>Back</button>
    {/if}
</Modal>

<style>
  .loading-box {
    min-height: 220px;
    display: grid;
    place-items: center;
  }

  .mesh-shell {
    display: grid;
    grid-template-columns: 1.55fr 1fr;
    gap: 14px;
    align-items: stretch;
  }

  .mesh-left {
    display: flex;
    flex-direction: column;
    gap: 12px;
    padding: 18px 20px;
  }

  .viewport {
    flex: 0 0 420px;
    height: 420px;
    display: grid;
    place-items: center;
    overflow: hidden;
  }

  .grid {
    width: min(100%, 416px);
    height: min(100%, 416px);
    display: flex;
    flex-direction: column;
    gap: var(--mesh-gap, 5px);
    background: var(--oled-card);
    border: 1px solid #2a2e38;
    border-radius: 12px;
    padding: 8px;
  }

  .samples {
    flex: 1;
    display: flex;
    gap: var(--mesh-gap, 5px);
    min-height: 0;
  }

  .cell {
    flex: 1;
    display: grid;
    place-items: center;
    border-radius: 7px;
    color: var(--oled);
    font: 700 13px var(--mono);
    letter-spacing: -0.05em;
    container-type: inline-size;
    user-select: none;
  }

  .cell span {
    /* Fit a signed height such as -0.123 in a 9×9 grid. */
    font-size: min(13px, 27cqw);
    white-space: nowrap;
  }

  .surface-stage {
    width: 100%;
    height: 100%;
    cursor: grab;
    touch-action: none;
    user-select: none;
  }
  .surface-stage.dragging { cursor: grabbing; }
  .surface-stage svg {
    width: 100%;
    height: 100%;
    display: block;
  }

  .mesh-foot {
    flex: 0 0 36px;
    height: 36px;
    gap: 10px;
  }

  .reset-btn {
    min-height: 34px;
    padding: 6px 12px;
    border-radius: 10px;
    background: var(--oled-card);
    border: 1px solid var(--oled-line);
    box-shadow: none;
    color: var(--oled-ink);
    font-size: 14px;
    font-weight: 700;
  }
  .reset-btn:hover { background: #1b1f27; border-color: var(--oled-dim); filter: none; }
  .reset-btn:active { transform: none; box-shadow: none; }

  .mesh-right {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }

  .mode-bar {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 10px;
  }
  .mode-key {
    min-height: 64px;
    font-size: 18px;
  }

  .stats-oled {
    flex: 1;
    display: flex;
    flex-direction: column;
    gap: 14px;
    padding: 18px 20px;
  }
  .saved-tag { color: var(--green); }
  .stat-row { gap: 10px; }
  .stat-label {
    font-size: 16px;
    font-weight: 600;
    color: var(--oled-dim);
  }
  .stat-val {
    font: 700 20px var(--mono);
    letter-spacing: -0.04em;
    color: var(--oled-ink);
  }
  .stat-val.low { color: var(--blue); }
  .stat-val.high { color: var(--orange); }

  .scale-wrap {
    margin-top: auto;
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding-top: 8px;
  }
  .scale-bar {
    height: 8px;
    border-radius: 4px;
    background: linear-gradient(90deg, var(--blue) 0%, var(--green) 50%, var(--orange) 100%);
  }

  .close-key {
    width: 100%;
    min-height: 64px;
    font-size: 18px;
  }

  @media (max-width: 780px) {
    .mesh-shell { grid-template-columns: 1fr; }
    .mesh-right { display: contents; }
    .stats-oled { order: 1; }
    .mode-bar { order: 2; }
    .mesh-left { order: 3; }
    .close-key { order: 4; }
    .viewport { flex: 0 0 300px; height: 300px; }
    .grid {
      --mesh-gap: 2px;
      padding: 4px;
      width: min(100%, 296px);
      height: min(100%, 296px);
    }
  }
</style>
