<script lang="ts">
  import { basename, type Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import Mesh from './Mesh.svelte'
  import Modal from './Modal.svelte'

  let { panel, status, connected, dashboard }: {
    panel: Panel; status: Status; connected: boolean; dashboard: () => void
  } = $props()

  type Move = {action:'jog'; axis:'x'|'y'|'z'; mm:number}
  type Confirmed = Move | {action:'home'} | {action:'switch'; tool:number} |
    {action:'feed'; tool:number; unload:boolean}
  type Command = Confirmed | {action:'target'; heater:number; celsius:number} |
    {action:'light'; brightness:number} | {action:'live_z'; tool:number; delta:number} |
    {action:'auto_standby'; enabled:boolean}

  let step = $state(10)
  let zStep = $state(.02)
  let confirm = $state<{title:string; hint:string; command:Confirmed}>()
  let heater = $state<number>()
  let target = $state<number>()
  let mesh = $state(false)
  let pending = $state('')
  let issue = $state('')

  const machine = $derived(status.artisan)
  const tool = $derived(status.toolhead.extruder==='extruder1' ? 1 : 0)
  const heaters = $derived([status.extruder, status.extruder1, status.heater_bed])
  const labels = $derived(['Left nozzle','Right nozzle', machine.whole_bed?'Whole bed':'Inner bed'])
  const maxTemp = $derived(heater===2 ? machine.whole_bed ? 80 : 110 : 300)
  const homed = $derived(status.toolhead.homed_axes==='xyz')
  const active = $derived(['printing','paused'].includes(status.print_stats.state))
  const idle = $derived(machine.phase==='idle')
  const tuning = $derived(['printing','paused'].includes(machine.phase))
  const ready = $derived(connected && !pending && machine.controls_ready && !machine.busy)
  const canHeat = $derived(ready && (idle || tuning))
  const canFeed = $derived(ready && (idle || machine.phase==='paused') && heaters[tool].temperature>180 &&
    heaters[tool].temperature<=300 && Math.abs(heaters[tool].temperature-heaters[tool].target)<=3)
  const canAdjust = $derived(ready && (idle || tuning || machine.phase==='heating'))
  const offset = $derived(machine.z_offsets[tool])
  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)
  const wholeBed = $derived(machine.whole_bed)
  // Never carry a pending confirmation or temperature draft into a new job or session.
  $effect(() => {
    connected; phase; filename; tool; wholeBed
    dismiss()
    mesh = false
  })
  const points = [
    {axis:'y',direction:-1,cell:'up'}, {axis:'z',direction:1,cell:'raise'},
    {axis:'x',direction:-1,cell:'left'}, {axis:'x',direction:1,cell:'right'},
    {axis:'y',direction:1,cell:'down'}, {axis:'z',direction:-1,cell:'lower'},
  ] as const

  function allowed(command: Confirmed) {
    if (!ready) return false
    if (command.action==='feed') return canFeed && command.tool===tool
    if (command.action==='switch') return idle && homed && command.tool!==tool
    if (command.action==='home') return idle
    return canJog(command.axis, command.mm)
  }

  function canJog(axis:Move['axis'], mm:number) {
    const current = status.toolhead.position?.['xyz'.indexOf(axis)]
    return ready && idle && homed && current!=null && current+mm>=0 && current+mm<=400
  }

  function ask(command: Confirmed, title: string, hint: string) {
    issue = ''
    confirm = { command, title, hint }
  }

  function jog(axis: Move['axis'], mm: number) {
    const move: Move = {action:'jog',axis,mm}
    if (!allowed(move)) return
    if (Math.abs(mm)===100) {
      ask(move, 'Move '+axis.toUpperCase()+' by '+mm+' mm?', 'Check the full travel path before moving the printer.')
    } else void send(move)
  }

  function edit(index:number) {
    issue = ''
    heater = index
    target = heaters[index].target
  }

  async function send(command: Command) {
    if (!ready) return
    pending = command.action
    issue = ''
    try {
      await panel.request('/printer/controls','POST',command)
      confirm = undefined
      heater = undefined
    } catch (e) {
      issue = e instanceof Error ? e.message : 'Command failed. Check the printer before retrying.'
    } finally { pending = '' }
  }

  function dismiss() {
    confirm = undefined
    heater = undefined
    issue = ''
  }
</script>

{#if active}
  <div class="job row spread">
    <strong>{basename(status.print_stats.filename)}</strong>
    <button onclick={dashboard}>Print controls <Icon name="arrow" size={16}/></button>
  </div>
{/if}
{#if issue && !confirm && heater===undefined}
  <div class="notice row spread" role="alert">{issue}
    <button class="square" aria-label="Dismiss error" onclick={() => issue=''}><Icon name="close"/></button>
  </div>
{:else if status.webhooks.state!=='ready' || status.print_stats.message}
  <p class="notice" role="status">{status.print_stats.message || status.webhooks.state_message}</p>
{:else if ['complete','cancelled','error'].includes(status.print_stats.state)}
  <p class="terminal">Clear the bed and dismiss the print result on the touchscreen to use machine controls.</p>
{:else if !machine.controls_ready && !machine.busy && !pending}
  <p class="notice" role="status">Machine controls are unavailable. Check the printer panel.</p>
{/if}

<div class="machine">
  {#if active}
    <section class="stack">
      <div class="screen stack">
        <div class="row spread label muted"><span>Live Z offset</span><span>{labels[tool]}</span></div>
        <div class="oled-rule" aria-hidden="true"></div>
        <strong class="offset">{offset>=0?'+':''}{offset.toFixed(2)} mm</strong>
      </div>
      <div class="choices" aria-label="Z offset step" role="group">
        {#each [.02,.05,.1] as mm}
          <button aria-pressed={zStep===mm} onclick={() => zStep=mm}>{mm.toFixed(2)} mm</button>
        {/each}
      </div>
      <div class="choices">
        {#each [-1,1] as direction}
          <button class="blue" disabled={!ready || !tuning || Math.abs(Math.round((offset+direction*zStep)*100))>50}
            onclick={() => send({action:'live_z', tool, delta:direction*zStep})}>
            {direction<0?'− Closer':'+ Farther'}
          </button>
        {/each}
      </div>
      <p>Changes apply immediately to the active nozzle.</p>
      <button class="spread standby" role="switch" aria-checked={machine.auto_standby}
        disabled={!canAdjust} onclick={() => send({action:'auto_standby',enabled:!machine.auto_standby})}>
        <span>Auto standby</span><span class="slider"></span>
      </button>
    </section>
  {:else}
    <section class="stack">
      <div class="screen stack">
        <div class="row spread label muted">
          <span>Position · mm</span>
          <span class="row" role="status"><i class={{live:homed && !machine.busy}}></i>
            {machine.busy || pending==='home' ? 'Busy' : homed ? 'Homed' : 'Not homed'}
          </span>
        </div>
        <div class="oled-rule" aria-hidden="true"></div>
        <div class="axes">
          {#each ['X','Y','Z'] as axis,index}
            <div><span class="label">{axis}</span>
              <strong>{status.toolhead.position?.[index]?.toFixed(1) ?? '—'}</strong>
            </div>
          {/each}
        </div>
      </div>
      <div class="choices" aria-label="Jog step" role="group">
        {#each [.1,1,10,100] as mm}
          <button aria-pressed={step===mm} onclick={() => step=mm}>{mm} mm</button>
        {/each}
      </div>
      <div class="well jog-well">
        <div class="arrows" role="group" aria-label="Jog axes">
          {#each points as point}
            <button class={{blue:point.axis==='z'}} style:grid-area={point.cell}
              disabled={!canJog(point.axis,point.direction*step)} onclick={() => jog(point.axis,point.direction*step)}>
              {point.axis.toUpperCase()}{point.direction>0?'+':'−'}
            </button>
          {/each}
          <span class="label xy-badge" aria-hidden="true">XY</span>
        </div>
      </div>
      <button class="dark" disabled={!ready || !idle}
        onclick={() => ask({action:'home'},'Home all axes?', 'The bed and toolhead will move. Make sure the machine is clear.')}>
        Home all axes
      </button>
    </section>
  {/if}

  <section class="stack">
    <div class="screen stack">
      <div class="row spread label muted"><span>Temperature · °C</span><span>Actual / target</span></div>
      <div class="oled-rule" aria-hidden="true"></div>
      {#each heaters as reading,index}
        <button class="sensor spread" disabled={!canHeat} aria-label={'Set '+labels[index].toLowerCase()+' target'} onclick={() => edit(index)}>
          <span class="row"><Icon name={index===2?'bed':'nozzle'}/>{labels[index]}</span>
          <span class="row">{Math.round(reading.temperature)}° <span class="muted">/ {reading.target ? reading.target+'°':'Off'}</span><Icon name="edit" size={16}/></span>
        </button>
      {/each}
    </div>
    <div class="row spread">
      <h2>Filament</h2>
      <span class="label">{labels[tool]} active</span>
    </div>
    <div class="choices">
      {#each [0,1] as index}
        <button aria-pressed={tool===index} disabled={!ready || !idle || !homed || tool===index}
          onclick={() => ask({action:'switch',tool:index}, 'Switch to '+labels[index].toLowerCase()+'?', 'Check that the toolhead can move freely.')}>
          {labels[index]}
        </button>
      {/each}
    </div>
    <div class="choices">
      {#each [false,true] as unload}
        <button disabled={!canFeed} onclick={() => ask({action:'feed',tool,unload},
          (unload?'Unload':'Load')+' filament?', 'Feed motor will run on the '+labels[tool].toLowerCase()+'. Check the filament path.')}>
          {unload?'Unload':'Load'}
        </button>
      {/each}
    </div>
    <p>{!homed && idle ? 'Home the axes before switching nozzles.' : active && machine.phase!=='paused' ? 'Pause the print to load or unload.' : canFeed ? 'Nozzle ready.' : 'Heat the active nozzle above 180 °C and wait for it to stabilize.'}</p>
  </section>
</div>

<div class="extras">
  {#if machine.has_light}
    <div class="stack">
      <div class="row spread"><h2>Enclosure light</h2><span class="label">{machine.brightness ?? '—'}%</span></div>
      <div role="group" aria-label="Brightness" class="choices light">
        {#each [0,20,40,60,80,100] as level}
          <button class={['compact', {accent: level > 0 && (machine.brightness ?? 0) >= level}]}
            aria-pressed={level === 0 ? machine.brightness === 0 : (machine.brightness ?? 0) >= level}
            disabled={!canAdjust}
            onclick={() => send({action:'light',brightness:level})}>{level ? level+'%' : 'Off'}</button>
        {/each}
      </div>
    </div>
  {/if}
  <button class="dark" disabled={!connected || !machine.mesh_available} onclick={() => mesh=true}>
    <Icon name="layers"/>View mesh
  </button>
</div>

{#if mesh}
  <Mesh {panel} close={() => mesh=false}/>
{:else if confirm}
  <Modal title={confirm.title} close={dismiss} locked={!!pending}>
    <p>{confirm.hint}</p>
    {#if issue}<p role="alert" class="notice">{issue}</p>{/if}
    <button class="accent" disabled={!allowed(confirm.command)} onclick={() => confirm && allowed(confirm.command) && send(confirm.command)}>
      {pending?'Working…':'Confirm'}
    </button>
  </Modal>
{:else if heater!==undefined}
  <Modal title={labels[heater]+' target'} close={dismiss} locked={!!pending}>
    <form class="stack" onsubmit={e => {
      e.preventDefault()
      if (canHeat && target!==undefined && heater!==undefined) void send({action:'target',heater,celsius:target})
    }}>
      <label for="temperature">Temperature (0–{maxTemp} °C)</label>
      <div class="row">
        <input id="temperature" type="number" min="0" max={maxTemp} required inputmode="numeric" bind:value={target}/>
        <button type="button" onclick={() => target=0}>Off</button>
      </div>
      <div class="choices">
        {#each heater===2 ? [40,60,70,80] : [180,200,215,240] as temp}
          <button type="button" aria-pressed={target===temp} onclick={() => target=temp}>{temp}°</button>
        {/each}
      </div>
      {#if issue}<p class="notice" role="alert">{issue}</p>{/if}
      <button class="accent" disabled={!canHeat}>{pending?'Setting…':'Set target'}</button>
    </form>
  </Modal>
{/if}

<style>
  .machine,.extras{display:grid;grid-template-columns:1fr 1fr;gap:26px}
  .machine section{gap:16px}
  .job,.notice,.terminal{margin-bottom:18px;overflow-wrap:anywhere}
  .job button{flex-shrink:0}
  .axes,.choices{display:flex;gap:10px}
  .axes>div,.choices button{flex:1}
  .axes strong,.offset{display:block;font:700 clamp(24px,3.8vw,42px)/1.2 var(--mono);letter-spacing:-.06em}
  .axes .label,.offset{color:var(--blue)}
  .offset{text-align:center;padding:18px 0}
  .choices button{padding-inline:6px}
  .jog-well{padding:16px;border-radius:20px;display:flex;flex:1}
  .arrows{display:grid;grid-template-areas:". up . raise" "left xy right raise" "left xy right lower" ". down . lower";grid-template-rows:1fr .5fr .5fr 1fr;grid-template-columns:1fr 1fr 1fr 1fr;gap:10px;flex:1;min-height:184px}
  .arrows button{padding:10px;font-size:21px}
  .arrows .blue{margin-left:6px}
  .xy-badge{grid-area:xy;place-self:center;border:2px solid var(--seam);border-radius:50%;width:52px;height:52px;display:grid;place-items:center;color:var(--dim)}
  .screen{gap:13px}
  .sensor{background:var(--oled-card);color:var(--oled-ink);border:1px solid var(--oled-line);border-radius:12px;box-shadow:none;padding:12px;min-height:52px;transition:background-color 140ms var(--ease)}
  .sensor:hover:not(:disabled){background:#1b1f27}
  .sensor:active:not(:disabled){transform:none;box-shadow:none}
  .sensor:disabled{opacity:1;background:transparent;color:var(--oled-ink);border-color:var(--oled-line);box-shadow:none}
  .sensor:disabled>span:last-child :global(svg){visibility:hidden}
  .sensor>span:last-child{font-family:var(--mono)}
  .sensor:nth-of-type(1)>span:first-child{color:var(--orange)}
  .sensor:nth-of-type(2)>span:first-child{color:var(--blue)}
  .sensor:nth-of-type(3)>span:first-child{color:var(--green)}
  .extras{margin-top:24px;padding-top:20px;border-top:1.5px solid var(--seam);align-items:end}
  .extras .stack{gap:12px}
  h2{font-size:21px}
  .standby{min-height:62px;padding:14px 18px;font-size:18px}
  .slider{display:block;border-radius:20px;padding:3px;width:54px;border:2px solid var(--seam);background:var(--well);transition:background-color 210ms var(--ease),border-color 210ms var(--ease)}
  .slider::after{content:'';display:block;width:23px;height:23px;background:#fff;border-radius:50%;box-shadow:0 2px 3px rgba(0,0,0,.22);transition:transform 210ms var(--ease-snap)}
  [aria-checked=true] .slider{background:var(--green);border-color:var(--green-border)}
  [aria-checked=true] .slider::after{transform:translateX(21px)}
  @media(max-width:950px){.light{gap:6px}.light button{font-size:14px}}
  @media(max-width:800px){.machine,.extras{grid-template-columns:1fr}.machine section{gap:14px}.arrows{min-height:170px}.axes strong{font-size:29px}}
  @media(max-width:470px){
    .choices{gap:6px}.choices button{font-size:14px;padding-inline:2px}.light button{font-size:12px}
    .job button{padding-inline:9px;font-size:14px}
    .sensor{padding:8px;font-size:14px}
    .sensor>span{gap:5px}
    .screen{padding:13px}
    .axes strong{font-size:24px}
  }
</style>
