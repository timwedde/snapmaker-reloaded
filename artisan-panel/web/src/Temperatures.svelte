<script lang="ts">
  import { onMount } from 'svelte'
  import type { Panel, Status } from './api'
  import Icon from './Icon.svelte'
  import TempModal from './TempModal.svelte'

  let { panel, status, connected }: { panel: Panel; status: Status; connected: boolean } = $props()

  const sensors = [
    { key: 'extruder', label: 'Left nozzle', color: 'var(--orange)' },
    { key: 'extruder1', label: 'Right nozzle', color: 'var(--blue)' },
    { key: 'heater_bed', label: 'Bed', color: 'var(--green)' },
  ] as const

  const windowMs = 5 * 60 * 1000
  type Sample = { time: number; values: number[] }
  let history = $state.raw<Sample[]>([])
  let now = $state(0)
  let hoverIdx = $state<number | null>(null)
  let editing = $state<number>()

  const machine = $derived(status.artisan)
  const canHeat = $derived(
    connected &&
    machine.controls_ready &&
    !machine.busy &&
    ['idle', 'starting', 'heating', 'printing', 'pausing', 'paused', 'resuming'].includes(machine.phase),
  )

  const x = (time: number) => 450 * (1 - (now - time) / windowMs)
  const y = (temperature: number) => 120 - Math.min(300, Math.max(0, temperature)) * 0.4
  const hovered = $derived(hoverIdx !== null ? history[hoverIdx] ?? null : null)
  const activeSample = $derived(hovered ?? (history.length ? history[history.length - 1] : null))
  const hoverAge = $derived.by(() => {
    if (!hovered) return ''
    const secs = Math.max(0, Math.round((now - hovered.time) / 1000))
    if (secs < 2) return 'Now'
    const mins = Math.floor(secs / 60)
    return mins > 0 ? `-${mins}m ${String(secs % 60).padStart(2, '0')}s` : `-${secs}s`
  })

  async function loadStore() {
    if (!connected) return
    try {
      const res = await panel.request<{ samples?: { age_ms: number; values: number[] }[] }>(
        '/server/temperature_store',
      )
      const fetchedAt = performance.now()
      const seeded = (res?.samples ?? [])
        .filter((s) => s.age_ms <= windowMs && s.values?.length >= 3)
        .map((s) => ({ time: fetchedAt - s.age_ms, values: s.values.slice(0, 3) }))
      if (seeded.length) {
        now = fetchedAt
        const current = sensors.map((sensor) => status[sensor.key].temperature)
        history = [...seeded, { time: fetchedAt, values: current }]
      }
    } catch {
      /* Fallback to client-side sampling if store is unavailable. */
    }
  }

  onMount(() => {
    const sample = () => {
      now = performance.now()
      const values = sensors.map((sensor) => status[sensor.key].temperature)
      history = connected ? [...history.filter((p) => p.time > now - windowMs), { time: now, values }] : []
    }
    sample()
    void loadStore()
    const timer = setInterval(sample, 2000)
    return () => clearInterval(timer)
  })

  function onChartMove(event: PointerEvent) {
    if (!history.length) return
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect()
    if (!rect.width) return
    const ratio = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width))
    const targetTime = now - (1 - ratio) * windowMs
    let best = 0
    let bestDist = Infinity
    for (let i = 0; i < history.length; i++) {
      const dist = Math.abs(history[i].time - targetTime)
      if (dist < bestDist) {
        bestDist = dist
        best = i
      }
    }
    hoverIdx = best
  }
</script>

<section class="screen thermals" aria-label="Temperatures">
  <div class="row spread">
    <h2>Temperature</h2>
    <span class="label muted">{hovered ? hoverAge : 'Last 5 min'}</span>
  </div>
  <div class="oled-rule" aria-hidden="true"></div>
  <div class="readings">
    {#each sensors as sensor, i}
      <button
        type="button"
        class="sensor-card"
        disabled={!canHeat}
        aria-label={'Set ' + sensor.label.toLowerCase() + ' target'}
        onclick={() => editing = i}
      >
        <span class="sensor row" style:color={sensor.color}>
          <Icon name={sensor.key === 'heater_bed' ? 'bed' : 'nozzle'} size={17}/>{sensor.label}
        </span>
        <span class="value">
          {Math.round(hovered ? hovered.values[i] : status[sensor.key].temperature)}°<span class="muted">
            / {status[sensor.key].target ? status[sensor.key].target + '°' : 'Off'}
          </span>
        </span>
      </button>
    {/each}
  </div>
  <div
    class="chart"
    role="img"
    aria-label="Temperature history over the last 5 minutes"
    onpointermove={onChartMove}
    onpointerdown={onChartMove}
    onpointerleave={() => hoverIdx = null}
    onpointercancel={() => hoverIdx = null}
  >
    {#each [300, 200, 100, 0] as temperature}
      <span class="label muted axis-tick" style:top={((300 - temperature) / 3) + '%'}>{temperature}</span>
    {/each}
    <svg viewBox="0 0 450 120" preserveAspectRatio="none" aria-hidden="true">
      <path d="M0 0H450 M0 40H450 M0 80H450 M0 120H450" stroke="var(--oled-line)" vector-effect="non-scaling-stroke"/>
      <path d="M90 0V120 M180 0V120 M270 0V120 M360 0V120" stroke="var(--oled-line)" stroke-dasharray="3 4" vector-effect="non-scaling-stroke"/>
      {#if hovered}
        <line
          x1={x(hovered.time)}
          y1="0"
          x2={x(hovered.time)}
          y2="120"
          stroke="var(--oled-dim)"
          stroke-width="1.5"
          stroke-dasharray="3 3"
          vector-effect="non-scaling-stroke"
        />
      {/if}
      {#each sensors as sensor, i}
        <polyline
          points={history.map((point) => x(point.time) + ',' + y(point.values[i])).join(' ')}
          stroke={sensor.color}
          stroke-width="2.5"
          vector-effect="non-scaling-stroke"
          fill="none"
        />
      {/each}
    </svg>
    {#if activeSample}
      {#each sensors as sensor, i}
        <span
          class={['chart-dot', { active: !!hovered }]}
          style:left={((hovered ? x(activeSample.time) : 450) / 450) * 100 + '%'}
          style:top={(y(activeSample.values[i]) / 120) * 100 + '%'}
          style:background={sensor.color}
          aria-hidden="true"
        ></span>
      {/each}
    {/if}
  </div>
</section>

{#if editing !== undefined}
  <TempModal {panel} {status} {connected} initialHeater={editing} close={() => editing = undefined}/>
{/if}

<style>
  .thermals{display:flex;flex-direction:column;gap:18px}
  h2{font-size:21px}
  .readings{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px}
  .sensor-card{
    display:flex;flex-direction:column;align-items:flex-start;justify-content:center;gap:6px;
    min-height:auto;padding:10px 11px;border-radius:12px;
    background:var(--oled-card);border:1px solid var(--oled-line);box-shadow:none;
    color:var(--oled-ink);text-align:left;
  }
  .sensor-card:hover:not(:disabled){background:#1b1f27;border-color:var(--oled-dim);filter:none}
  .sensor-card:active:not(:disabled){transform:none;box-shadow:none;filter:brightness(1.06)}
  .sensor-card:disabled{opacity:1;background:transparent;border-color:var(--oled-line);color:var(--oled-ink);box-shadow:none;cursor:default}
  .value{font:700 clamp(20px,2.2vw,28px) var(--mono);letter-spacing:-.07em;white-space:nowrap}
  .value span{font:600 13px var(--mono);color:var(--oled-dim);letter-spacing:0}
  .sensor{font-size:13px;font-weight:650;gap:5px;white-space:nowrap}
  .chart{position:relative;margin:10px 6px 10px 38px;flex:1;min-height:130px;cursor:crosshair;touch-action:pan-y}
  .chart svg{position:absolute;height:100%;width:100%;overflow:visible;pointer-events:none}
  .axis-tick{position:absolute;right:calc(100% + 10px);transform:translateY(-50%);pointer-events:none}
  .chart-dot{position:absolute;width:7px;height:7px;border-radius:50%;transform:translate(-50%,-50%);pointer-events:none}
  .chart-dot.active{width:9px;height:9px}
  @media(max-width:850px){.chart{min-height:92px}.thermals{gap:15px}.value{font-size:24px}}
  @media(max-width:500px){.sensor-card{padding:8px 8px}.sensor{font-size:11.5px;gap:3px}.value{font-size:18px}.value span{font-size:11.5px}}
  @media(max-width:375px){.sensor :global(svg){display:none}.value span{display:block}}
</style>
