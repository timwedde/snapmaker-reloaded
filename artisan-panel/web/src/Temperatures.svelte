<script lang="ts">
  import { onMount } from 'svelte'
  import type { Panel, Status } from './api'
  import Icon from './Icon.svelte'

  let { panel, status, connected }: { panel: Panel; status: Status; connected: boolean } = $props()

  const sensors = [
    { key: 'extruder', label: 'Left nozzle', short: 'L', color: 'var(--orange)' },
    { key: 'extruder1', label: 'Right nozzle', short: 'R', color: 'var(--blue)' },
    { key: 'heater_bed', label: 'Bed', short: 'B', color: 'var(--green)' },
  ] as const

  const windowMs = 5 * 60 * 1000
  type Sample = { time: number; values: number[] }
  let history = $state.raw<Sample[]>([])
  let now = $state(0)
  let hoverIdx = $state<number | null>(null)

  const x = (time: number) => 450 * (1 - (now - time) / windowMs)
  const y = (temperature: number) => 120 - Math.min(300, Math.max(0, temperature)) * 0.4
  const hovered = $derived(hoverIdx !== null ? history[hoverIdx] ?? null : null)
  const hoverPct = $derived(hovered ? Math.max(12, Math.min(88, (x(hovered.time) / 450) * 100)) : 50)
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
      <div>
        <div class="sensor row" style:color={sensor.color}>
          <Icon name={sensor.key === 'heater_bed' ? 'bed' : 'nozzle'} size={18}/>{sensor.label}
        </div>
        <div class="value">
          {Math.round(hovered ? hovered.values[i] : status[sensor.key].temperature)}°<span class="muted">
            / {status[sensor.key].target ? status[sensor.key].target + '°' : 'Off'}
          </span>
        </div>
      </div>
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
        {#if hovered}
          <circle cx={x(hovered.time)} cy={y(hovered.values[i])} r="4" fill={sensor.color}/>
        {:else if history.length}
          <circle cx="450" cy={y(history[history.length - 1].values[i])} r="3" fill={sensor.color}/>
        {/if}
      {/each}
    </svg>
    {#if hovered}
      <div class="tooltip" style:left={hoverPct + '%'}>
        <span class="tt-age">{hoverAge}</span>
        {#each sensors as sensor, i}
          <span class="tt-item" style:color={sensor.color}>{sensor.short} {hovered.values[i].toFixed(1)}°</span>
        {/each}
      </div>
    {/if}
  </div>
</section>

<style>
  .thermals{display:flex;flex-direction:column;gap:22px}
  h2{font-size:21px}
  .readings{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
  .value{font:700 clamp(21px,2.4vw,32px) var(--mono);letter-spacing:-.07em;margin-top:8px}
  .value span{font:600 14px var(--mono);color:var(--oled-dim);letter-spacing:0}
  .sensor{font-size:14px;font-weight:650;gap:6px;white-space:nowrap}
  .chart{position:relative;margin:10px 6px 10px 38px;flex:1;min-height:130px;cursor:crosshair;touch-action:pan-y}
  .chart svg{position:absolute;height:100%;width:100%;overflow:visible;pointer-events:none}
  .axis-tick{position:absolute;right:calc(100% + 10px);transform:translateY(-50%);pointer-events:none}
  .tooltip{
    position:absolute;top:6px;transform:translateX(-50%);
    display:flex;align-items:center;gap:8px;
    padding:5px 9px;border-radius:8px;
    background:rgba(11,12,14,.92);border:1px solid var(--oled-line);
    font:700 11px/1 var(--mono);white-space:nowrap;pointer-events:none;z-index:2
  }
  .tt-age{color:var(--oled-dim)}
  @media(max-width:850px){.chart{min-height:92px}.thermals{gap:15px}.value{font-size:25px}}
  @media(max-width:500px){.sensor{font-size:12px;gap:3px}.value{font-size:20px}.value span{font-size:12px}.tooltip{gap:6px;font-size:10px}}
  @media(max-width:375px){.sensor :global(svg){display:none}.value span{display:block}}
</style>
