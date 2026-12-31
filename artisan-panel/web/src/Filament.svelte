<script lang="ts">
  import type { Panel, Status } from './api'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'

  let { panel, status, connected, openMove }: {
    panel: Panel; status: Status; connected: boolean; openMove: () => void
  } = $props()

  type Command =
    | { action: 'switch'; tool: number }
    | { action: 'feed'; tool: number; unload: boolean }
    | { action: 'target'; heater: number; celsius: number }

  let selectedTool = $state(0)
  let lastHardwareTool: number | null = null
  let heater = $state<number>()
  let target = $state<number>(0)
  let pending = $state('')
  let issue = $state('')

  const machine = $derived(status.artisan)
  const tool = $derived(status.toolhead.extruder === 'extruder1' ? 1 : 0)
  const heaters = $derived([status.extruder, status.extruder1, status.heater_bed])
  const labels = $derived(['Left nozzle', 'Right nozzle', machine.whole_bed ? 'Whole bed' : 'Inner bed'])
  const cardLabels = ['T0 · LEFT NOZZLE', 'T1 · RIGHT NOZZLE']
  const tempHeaders = ['LEFT NOZZLE TARGET', 'RIGHT NOZZLE TARGET', 'BED TARGET']
  const maxTemp = $derived(heater === 2 ? (machine.whole_bed ? 80 : 110) : 300)
  const over = $derived(heater !== undefined && target > maxTemp)
  const homed = $derived(status.toolhead.homed_axes === 'xyz')
  const idle = $derived(machine.phase === 'idle')
  const tuning = $derived(['printing', 'paused'].includes(machine.phase))
  const ready = $derived(connected && !pending && machine.controls_ready && !machine.busy)
  const canHeat = $derived(ready && (idle || tuning))
  const canFeed = $derived(
    ready &&
    (idle || machine.phase === 'paused') &&
    heaters[tool].temperature > 180 &&
    heaters[tool].temperature <= 300 &&
    Math.abs(heaters[tool].temperature - heaters[tool].target) <= 3
  )
  const canSwitch = $derived(ready && idle && homed)
  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)
  const wholeBed = $derived(machine.whole_bed)
  const selectedHeater = $derived(heaters[selectedTool])
  const selectedLabel = $derived(selectedTool === 0 ? 'T0 · Left' : 'T1 · Right')

  const switching = $derived(
    pending === 'switch' || machine.busy || (homed && idle && selectedTool !== tool)
  )
  const oledStatus = $derived.by(() => {
    if (!connected) return { text: 'OFFLINE', tone: 'warn' }
    if (switching) return { text: 'SWITCHING NOZZLE…', tone: 'warn' }
    if (pending) return { text: 'MACHINE BUSY', tone: 'warn' }
    if (canFeed && selectedTool === tool) return { text: 'READY TO FEED', tone: 'ready' }
    if (!homed && idle && selectedTool !== tool) return { text: 'HOME AXES IN MOVE TO SWITCH', tone: 'warn' }
    if (heaters[tool].temperature <= 180) return { text: 'HEAT > 180 °C TO FEED', tone: 'warn' }
    return { text: 'WAITING FOR TARGET', tone: 'warn' }
  })

  // Follow hardware active nozzle when it actually changes.
  $effect(() => {
    const hw = tool
    if (lastHardwareTool !== hw) {
      lastHardwareTool = hw
      selectedTool = hw
    }
  })

  // Never carry a pending temperature draft into a new job or session.
  $effect(() => {
    connected; phase; filename; tool; wholeBed
    dismiss()
  })

  function selectCard(index: number) {
    if (switching) return
    selectedTool = index
    if (ready && idle && homed && tool !== index) {
      void send({ action: 'switch', tool: index })
    }
  }

  function edit(index: number) {
    if (!canHeat) return
    issue = ''
    heater = index
    target = Math.round(heaters[index].target)
  }

  async function send(command: Command) {
    if (!ready) return
    pending = command.action
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', command)
      heater = undefined
    } catch (e) {
      if (command.action === 'switch') selectedTool = tool
      issue = e instanceof Error ? e.message : 'Command failed. Check the printer before retrying.'
    } finally {
      pending = ''
    }
  }

  function dismiss() {
    heater = undefined
    issue = ''
  }

  function onTempInput(e: Event) {
    const raw = (e.currentTarget as HTMLInputElement).value.trim()
    target = raw === '' ? 0 : Math.max(0, Math.min(999, parseInt(raw, 10) || 0))
  }
</script>

<div class="filament stack">
  {#if issue && heater === undefined}
    <div class="notice row spread" role="alert">
      <span>{issue}</span>
      <button class="square compact" aria-label="Dismiss error" onclick={() => issue = ''}>
        <Icon name="close"/>
      </button>
    </div>
  {:else if status.webhooks.state !== 'ready' || status.print_stats.message}
    <p class="notice" role="status">{status.print_stats.message || status.webhooks.state_message}</p>
  {:else if ['complete', 'cancelled', 'error'].includes(status.print_stats.state)}
    <p class="terminal">Clear the bed and dismiss the print result on the touchscreen to use filament controls.</p>
  {:else if !machine.controls_ready && !machine.busy && !pending}
    <p class="notice" role="status">Machine controls are unavailable. Check the printer panel.</p>
  {/if}

  <section class="screen oled stack" aria-label="Dual extruder temperatures">
    <div class="row spread oled-head">
      <span class="label muted">DUAL EXTRUDER</span>
      <span class={['label', 'oled-status', { ready: oledStatus.tone === 'ready' }]} role="status">
        {oledStatus.text}
      </span>
    </div>

    <div class="oled-rule" aria-hidden="true"></div>

    <div class="nozzle-grid" role="group" aria-label="Nozzle selector">
      {#each [0, 1] as i}
        <button
          type="button"
          class={['nozzle-card', { selected: selectedTool === i }]}
          aria-pressed={selectedTool === i}
          disabled={switching && selectedTool !== i}
          onclick={() => selectCard(i)}
        >
          <span class="card-top row spread">
            <span class="label card-name">{cardLabels[i]}</span>
            <span class="label card-state row">
              {#if tool === i}
                <i class="live" aria-hidden="true"></i>
                <span>ACTIVE</span>
              {:else}
                <span>STANDBY</span>
              {/if}
            </span>
          </span>

          <span class="card-reading">
            <span class="temp-now">{Math.round(heaters[i].temperature)}°</span>
            <span class="temp-target">/ {heaters[i].target > 0 ? heaters[i].target + '°C' : 'Off'}</span>
          </span>

          <span class="bar-track" aria-hidden="true">
            <span
              class={['bar-fill', { hot: heaters[i].temperature > 180 }]}
              style:width="{Math.max(0, Math.min(100, (heaters[i].temperature / 260) * 100))}%"
            ></span>
          </span>
        </button>
      {/each}
    </div>

    {#if !homed && idle && selectedTool !== tool}
      <div class="move-hint row spread">
        <span class="label">Home axes before switching nozzles</span>
        <button type="button" class="compact dark" onclick={openMove}>
          Open Move <Icon name="arrow" size={16}/>
        </button>
      </div>
    {/if}

    <div class="oled-rule" aria-hidden="true"></div>

    <button
      type="button"
      class="bed-strip row spread"
      disabled={!canHeat}
      aria-label={'Set ' + labels[2].toLowerCase() + ' target'}
      onclick={() => edit(2)}
    >
      <span class="row bed-label">
        <Icon name="bed" size={18}/>
        <span class="label">HEATED BED · {machine.whole_bed ? 'WHOLE' : 'INNER'}</span>
      </span>
      <span class="row bed-value">
        <span class="bed-temp">{Math.round(heaters[2].temperature)}°</span>
        <span class="bed-target">/ {heaters[2].target > 0 ? heaters[2].target + '°C' : 'Off'}</span>
        <Icon name="edit" size={16}/>
      </span>
    </button>
  </section>

  <div class="deck" role="group" aria-label="Filament actions">
    <button
      type="button"
      class="accent keycap"
      disabled={!canHeat}
      onclick={() => edit(selectedTool)}
    >
      <span class="ring" aria-hidden="true"></span>
      <span class="key-meta">
        <span class="key-title">{selectedHeater.target > 0 ? 'Set temp' : 'Heat'}</span>
        <span class="key-sub">{selectedLabel} · {selectedHeater.target > 0 ? selectedHeater.target + '°' : 'Off'}</span>
      </span>
    </button>

    <button
      type="button"
      class="dark keycap"
      disabled={!canHeat || selectedHeater.target === 0}
      onclick={() => send({ action: 'target', heater: selectedTool, celsius: 0 })}
    >
      <span
        class={['dot', 'cooldown-dot', { lit: selectedHeater.target > 0 && canHeat }]}
        aria-hidden="true"
      ></span>
      <span class="key-meta">
        <span class="key-title">Cooldown</span>
        <span class="key-sub">Heater off</span>
      </span>
    </button>

    <button
      type="button"
      class="green keycap"
      disabled={!canFeed || selectedTool !== tool}
      onclick={() => send({ action: 'feed', tool, unload: false })}
    >
      <span class="ring" aria-hidden="true"></span>
      <span class="key-meta">
        <span class="key-title">Load</span>
        <span class="key-sub">Feed filament</span>
      </span>
    </button>

    <button
      type="button"
      class="keycap"
      disabled={!canFeed || selectedTool !== tool}
      onclick={() => send({ action: 'feed', tool, unload: true })}
    >
      <span class="ring" aria-hidden="true"></span>
      <span class="key-meta">
        <span class="key-title">Unload</span>
        <span class="key-sub">Retract filament</span>
      </span>
    </button>
  </div>
</div>

{#if heater !== undefined}
  <Modal title={labels[heater] + ' target'} bare close={dismiss} locked={!!pending}>
    <form class="stack temp-modal" onsubmit={e => {
      e.preventDefault()
      if (canHeat && !over && heater !== undefined) {
        void send({ action: 'target', heater, celsius: target })
      }
    }}>
      <div class="screen temp-oled">
        <div class="temp-oled-meta">
          <span class="temp-oled-label">{tempHeaders[heater]}</span>
          <span class="temp-oled-sub">Current {Math.round(heaters[heater].temperature)} °C · Max {maxTemp} °C</span>
        </div>
        <div class={['temp-oled-input-wrap', { over }]}>
          <input
            aria-label={labels[heater] + ' target temperature'}
            type="number"
            min="0"
            max="999"
            inputmode="numeric"
            placeholder="Off"
            value={target > 0 ? target : ''}
            oninput={onTempInput}
          />{#if target > 0}<span class="temp-oled-unit" aria-hidden="true">°</span>{/if}
        </div>
      </div>

      <div class="presets">
        {#each heater === 2 ? [0, 50, 60, 80] : [0, 200, 210, 235] as n}
          <button
            type="button"
            class={['preset-key', { dark: target === n }]}
            aria-pressed={target === n}
            onclick={() => target = n}
          >
            {n === 0 ? 'Off' : n + '°'}
          </button>
        {/each}
      </div>

      {#if issue}<p class="notice" role="alert">{issue}</p>{/if}

      <div class="temp-actions">
        <button type="button" onclick={dismiss} disabled={!!pending}>Cancel</button>
        <button class="accent" type="submit" disabled={!canHeat || over}>
          {over ? 'Maximum ' + maxTemp + ' °C' : pending ? 'Setting…' : 'Apply'}
        </button>
      </div>
    </form>
  </Modal>
{/if}

<style>
  .filament { gap: 16px; }
  .terminal { color: var(--dim); }
  .oled { gap: 16px; }
  .oled-head { flex-wrap: wrap; gap: 8px; }
  .oled-status { color: var(--orange); }
  .oled-status.ready { color: var(--green); }

  .nozzle-grid {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 14px;
  }

  .nozzle-card {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    justify-content: space-between;
    gap: 18px;
    min-height: 160px;
    padding: 18px 20px;
    border-radius: 14px;
    background: #0f1115;
    border: 2px solid #22262e;
    box-shadow: none;
    color: var(--oled-ink);
    text-align: left;
    transform: none;
  }
  .nozzle-card:active:not(:disabled) {
    transform: none;
    box-shadow: none;
    filter: brightness(1.06);
  }
  .nozzle-card[aria-pressed=true],
  .nozzle-card.selected {
    background: #15181f;
    border: 2px solid var(--orange);
    box-shadow: none;
    transform: none;
  }
  .nozzle-card:hover:not(:disabled) { filter: brightness(1.08); }

  .card-top { width: 100%; gap: 8px; }
  .card-name { color: var(--oled-dim); }
  .nozzle-card.selected .card-name { color: var(--orange); }
  .card-state { color: var(--oled-dim); gap: 7px; }
  .card-state i.live { width: 8px; height: 8px; }

  .card-reading {
    display: flex;
    align-items: baseline;
    gap: 10px;
    font-family: var(--mono);
  }
  .temp-now {
    font-size: clamp(42px, 5vw, 72px);
    font-weight: 700;
    line-height: 1;
    letter-spacing: -0.05em;
    color: #7e8490;
  }
  .nozzle-card.selected .temp-now { color: var(--oled-ink); }
  .temp-target {
    font-size: 20px;
    font-weight: 700;
    color: var(--oled-dim);
  }

  .bar-track {
    display: block;
    width: 100%;
    height: 12px;
    background: var(--track);
    border-radius: 4px;
    overflow: hidden;
  }
  .bar-fill {
    display: block;
    height: 100%;
    background: #4b515e;
    border-radius: 4px;
    transition: width 240ms var(--ease), background-color 180ms var(--ease);
  }
  .bar-fill.hot { background: var(--orange); }

  .move-hint {
    background: #15181f;
    border: 1px solid var(--oled-line);
    border-radius: 12px;
    padding: 10px 14px;
    color: var(--orange);
    flex-wrap: wrap;
    gap: 10px;
  }

  .bed-strip {
    width: 100%;
    min-height: 54px;
    padding: 12px 16px;
    border-radius: 12px;
    background: var(--oled-card);
    border: 1px solid var(--oled-line);
    box-shadow: none;
    color: var(--oled-ink);
  }
  .bed-strip:hover:not(:disabled) { background: #1b1f27; filter: none; }
  .bed-strip:active:not(:disabled) { transform: none; box-shadow: none; }
  .bed-strip:disabled {
    opacity: 1;
    background: transparent;
    color: var(--oled-ink);
    border-color: var(--oled-line);
    box-shadow: none;
  }
  .bed-strip:disabled :global(svg:last-child) { visibility: hidden; }
  .bed-label { color: var(--green); gap: 8px; }
  .bed-value { font-family: var(--mono); gap: 8px; color: var(--green); }
  .bed-temp { font-size: 20px; font-weight: 700; }
  .bed-target { font-size: 15px; font-weight: 700; color: var(--oled-dim); }

  .deck {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    gap: 14px;
  }

  .keycap {
    min-height: 148px;
    padding: 18px;
    flex-direction: column;
    justify-content: space-between;
    align-items: flex-start;
    text-align: left;
  }

  .ring {
    display: inline-block;
    width: 12px;
    height: 12px;
    border-radius: 50%;
    border: 2px solid currentColor;
    flex: none;
  }
  .cooldown-dot { background: #6c727f; }
  .cooldown-dot.lit { background: var(--blue); }

  .key-meta {
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .key-title {
    font-size: 22px;
    font-weight: 800;
    line-height: 1.08;
    letter-spacing: -0.035em;
  }
  .key-sub {
    font: 700 12px/1.2 var(--mono);
    letter-spacing: 0.02em;
    opacity: 0.85;
  }

  .temp-modal { gap: 12px; }
  .temp-oled {
    display: flex;
    flex-direction: row;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    padding: 18px 20px;
    min-height: 100px;
  }
  .temp-oled-meta {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
  }
  .temp-oled-label {
    font: 600 13px/1.2 var(--mono);
    letter-spacing: 0.04em;
    color: var(--oled-dim);
    text-transform: uppercase;
  }
  .temp-oled-sub {
    font-size: 14px;
    font-weight: 550;
    color: var(--oled-dim);
  }
  .temp-oled-input-wrap {
    display: inline-flex;
    align-items: baseline;
    justify-content: flex-end;
    color: var(--oled-ink);
    flex: none;
  }
  .temp-oled-input-wrap.over {
    color: var(--orange);
  }
  .temp-oled-input-wrap input {
    width: 3.1ch;
    min-width: 0;
    padding: 0;
    border: 0;
    background: transparent;
    box-shadow: none;
    color: inherit;
    font: 700 44px/1 var(--mono);
    letter-spacing: -0.04em;
    text-align: right;
    appearance: textfield;
    -moz-appearance: textfield;
  }
  .temp-oled-input-wrap input::placeholder {
    color: var(--oled-ink);
    opacity: 0.9;
  }
  .temp-oled-input-wrap input::-webkit-outer-spin-button,
  .temp-oled-input-wrap input::-webkit-inner-spin-button {
    -webkit-appearance: none;
    margin: 0;
  }
  .temp-oled-input-wrap input:focus {
    outline: none;
    box-shadow: none;
  }
  .temp-oled-unit {
    font: 700 44px/1 var(--mono);
    letter-spacing: -0.04em;
    color: inherit;
  }

  .presets {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    gap: 10px;
  }
  .preset-key {
    height: 64px;
    padding: 0 8px;
    font: 700 18px/1 var(--mono);
  }

  .temp-actions {
    display: grid;
    grid-template-columns: 1fr 2fr;
    gap: 12px;
  }
  .temp-actions button {
    min-height: 62px;
  }

  @media (max-width: 820px) {
    .nozzle-grid { grid-template-columns: 1fr; }
    .deck { grid-template-columns: repeat(2, 1fr); }
    .keycap { min-height: 128px; padding: 16px; }
  }
  @media (max-width: 470px) {
    .deck { gap: 10px; }
    .key-title { font-size: 19px; }
    .bed-strip { padding: 10px 12px; }
    .bed-temp { font-size: 17px; }
    .temp-target { font-size: 16px; }
  }
</style>
