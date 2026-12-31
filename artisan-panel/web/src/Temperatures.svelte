<script lang="ts">
  import { onMount } from 'svelte'
  import type { Status } from './api'
  import Icon from './Icon.svelte'
  let { status, connected }: {status: Status; connected: boolean} = $props()
  const sensors = [
    {key:'extruder', label:'Left nozzle', color:'var(--orange)'},
    {key:'extruder1', label:'Right nozzle', color:'var(--blue)'},
    {key:'heater_bed', label:'Bed', color:'var(--green)'},
  ] as const
  const windowMs = 5 * 60 * 1000
  let history = $state.raw<{time:number; values:number[]}[]>([])
  let now = $state(0)
  const x = (time:number) => 450 * (1-(now-time)/windowMs)
  const y = (temperature: number) => 120 - Math.min(300,Math.max(0,temperature)) * .4
  onMount(() => {
    const sample = () => {
      now = performance.now()
      const values = sensors.map(sensor => status[sensor.key].temperature)
      history = connected ? [...history.filter(p => p.time > now-windowMs), {time:now, values}] : []
    }
    sample()
    const timer = setInterval(sample,2000)
    return () => clearInterval(timer)
  })
</script>
<section class="screen thermals" aria-label="Temperatures">
  <div class="row spread"><h2>Temperature</h2><span class="label muted">Last 5 min · °C</span></div>
  <div class="oled-rule" aria-hidden="true"></div>
  <div class="readings">
    {#each sensors as sensor}
      <div>
        <div class="sensor row" style:color={sensor.color}>
          <Icon name={sensor.key==='heater_bed'?'bed':'nozzle'} size={18}/>{sensor.label}
        </div>
        <div class="value">{Math.round(status[sensor.key].temperature)}°<span class="muted"> / {status[sensor.key].target ? status[sensor.key].target+'°' : 'Off'}</span></div>
      </div>
    {/each}
  </div>
  <div class="chart">
    {#each [300,200,100,0] as temperature}
      <span class="label muted" style:top={((300-temperature)/3)+'%'}>{temperature}</span>
    {/each}
    <svg viewBox="0 0 450 120" preserveAspectRatio="none" aria-hidden="true">
      <path d="M0 0H450 M0 40H450 M0 80H450 M0 120H450" stroke="var(--oled-line)" vector-effect="non-scaling-stroke"/>
      <path d="M90 0V120 M180 0V120 M270 0V120 M360 0V120" stroke="var(--oled-line)" stroke-dasharray="3 4" vector-effect="non-scaling-stroke"/>
      {#each sensors as sensor, i}
        <polyline points={history.map(point => x(point.time)+','+y(point.values[i])).join(' ')}
          stroke={sensor.color} stroke-width="2.5" vector-effect="non-scaling-stroke" fill="none"/>
        {#if history.length}
          <circle cx="450" cy={y(history[history.length-1].values[i])} r="3" fill={sensor.color}/>
        {/if}
      {/each}
    </svg>
  </div>
</section>
<style>
  .thermals{display:flex;flex-direction:column;gap:22px}
  h2{font-size:21px}
  .readings{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
  .value{font:700 clamp(21px,2.4vw,32px) var(--mono);letter-spacing:-.07em;margin-top:8px}
  .value span{font:600 14px var(--mono);color:var(--oled-dim);letter-spacing:0}
  .sensor{font-size:14px;font-weight:650;gap:6px;white-space:nowrap}
  .chart{position:relative;margin:10px 6px 10px 38px;flex:1;min-height:130px}
  .chart svg{position:absolute;height:100%;width:100%;overflow:visible}
  .chart span{position:absolute;right:calc(100% + 10px);transform:translateY(-50%)}
  @media(max-width:850px){.chart{min-height:92px}.thermals{gap:15px}.value{font-size:25px}}
  @media(max-width:500px){.sensor{font-size:12px;gap:3px}.value{font-size:20px}.value span{font-size:12px}}
  @media(max-width:375px){.sensor :global(svg){display:none}.value span{display:block}}
</style>
