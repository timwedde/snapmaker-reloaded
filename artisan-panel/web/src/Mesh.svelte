<script lang="ts">
  import type { Panel } from './api'
  import Modal from './Modal.svelte'
  type Mesh = { nx:number; ny:number; heights:number[] }
  let { panel, close }: { panel:Panel; close:()=>void } = $props()
  let selected = $state(0)
  const data = $derived(panel.request<Mesh | null>('/printer/mesh').then(mesh => {
    if (!mesh) return null
    const { nx, ny, heights } = mesh
    const low = Math.min(...heights)
    const high = Math.max(...heights)
    // Rune diverging 3-stop RGB heatmap (Heights::shade in src/view/calibrate.rs).
    function shade(t: number) {
      const end = t < 0 ? [38, 132, 255] : [255, 85, 25]
      const k = Math.abs(t) * 2
      const [r, g, b] = [20, 184, 118].map((a, i) =>
        Math.max(0, Math.min(255, Math.round(a + (end[i] - a) * k)))
      )
      return `rgb(${r}, ${g}, ${b})`
    }
    const span = Math.max(high - low, 0.001)
    const mid = (low + high) * 0.5
    // Controller rows begin at the front. Reverse rows, preserving X within each row.
    const cells = heights.map((value, index) => {
      const color = shade((value - mid) / span)
      const point = 'X'+(index%nx+1)+' · Y'+(Math.floor(index/nx)+1)
      return {color, point, value, index}
    })
    const rows = Array.from({length:ny}, (_,i) => cells.slice(i*nx,(i+1)*nx)).reverse()
    return {nx, ny, cells, rows, low, high}
  }))

  function navigate(event: KeyboardEvent, nx:number) {
    const offsets: Record<string,number> = {ArrowLeft:-1, ArrowRight:1, ArrowUp:nx, ArrowDown:-nx}
    const step = offsets[event.key]
    if (!step) return
    event.preventDefault()
    if (Math.abs(step)===1 && Math.floor((selected+step)/nx)!==Math.floor(selected/nx)) return
    document.getElementById('sample-'+(selected+step))?.focus()
  }
</script>

<Modal title="Saved bed mesh" {close}>
  {#await data}
    <p role="status">Reading mesh…</p>
  {:then mesh}
    {#if mesh}
      <div class="screen stack">
        <div class="row spread label muted">
          <span>{mesh.nx} × {mesh.ny}</span>
          <span>Range {(mesh.high-mesh.low).toFixed(3)} mm</span>
        </div>
        <div class="oled-rule" aria-hidden="true"></div>
        <div class="grid" role="group" aria-label="Measured heights, front edge at bottom">
          {#each mesh.rows as row}
            <div class="samples">
              {#each row as cell}
                <button id={'sample-'+cell.index} style:background={cell.color}
                  aria-label={cell.point+', '+cell.value.toFixed(3)+' mm'} aria-pressed={selected===cell.index}
                  tabindex={selected===cell.index?0:-1} onclick={() => selected=cell.index} onfocus={() => selected=cell.index}
                  onkeydown={e => navigate(e,mesh.nx)}>
                  <span>{cell.value.toFixed(2)}</span>
                </button>
              {/each}
            </div>
          {/each}
        </div>
        <div class="row spread label">
          <span class="low">Low</span><span class="muted">Front</span><span class="high">High</span>
        </div>
      </div>
      <div class="row spread" aria-live="polite">
        <strong>{mesh.cells[selected].point}</strong>
        <strong>{mesh.cells[selected].value.toFixed(3)} mm</strong>
      </div>
      <p>Tap a point or use the arrow keys to inspect its measured height.</p>
    {:else}<p>No saved mesh is available.</p>{/if}
  {:catch error}
    <p class="notice" role="alert">{error.message}</p>
  {/await}
</Modal>
<style>
  .screen{padding:12px}
  .grid{display:flex;flex-direction:column;gap:4px;background:var(--oled-card);border:1px solid #2a2e38;border-radius:12px;padding:8px}
  .samples{display:flex;gap:4px}
  button{flex:1;display:grid;place-items:center;aspect-ratio:1.04;min-height:0;padding:0;border:0;border-radius:6px;box-shadow:none;
    color:var(--oled);font:700 13px var(--mono);letter-spacing:-.05em;container-type:inline-size}
  button:active:not(:disabled){transform:none;box-shadow:none;filter:brightness(.94)}
  button[aria-pressed=true]{color:var(--oled);outline:2.5px solid #fff;outline-offset:-2.5px;transform:none;box-shadow:none}
  @container (width < 44px){button span{display:none}}
  .low{color:var(--blue)}.high{color:var(--orange)}
</style>
