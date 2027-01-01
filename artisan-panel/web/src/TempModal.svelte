<script lang="ts">
  import { onMount, untrack } from 'svelte'
  import type { Panel, Status } from './api'
  import Modal from './Modal.svelte'
  import { swipeSelect } from './swipe'

  let { panel, status, connected, initialHeater, close }: {
    panel: Panel
    status: Status
    connected: boolean
    initialHeater: number
    close: () => void
  } = $props()

  let heater = $state(untrack(() => initialHeater))
  let target = $state(0)
  let presetPreview = $state<number | null>(null)
  let pending = $state(false)
  let issue = $state('')
  let inputEl = $state<HTMLInputElement>()

  const machine = $derived(status.artisan)
  const heaters = $derived([status.extruder, status.extruder1, status.heater_bed])
  const labels = $derived(['Left nozzle', 'Right nozzle', machine.whole_bed ? 'Whole bed' : 'Inner bed'])
  const headers = ['LEFT NOZZLE TARGET', 'RIGHT NOZZLE TARGET', 'BED TARGET']
  const presets = $derived(heater === 2 ? [0, 50, 60, 80] : [0, 200, 210, 235])
  const maxTemp = $derived(heater === 2 ? (machine.whole_bed ? 80 : 110) : 300)
  const over = $derived(target > maxTemp)
  const inJob = $derived(['starting', 'heating', 'printing', 'pausing', 'paused', 'resuming'].includes(machine.phase))
  const dualJob = $derived(inJob && status.extruder.target > 0 && status.extruder1.target > 0)
  const ready = $derived(connected && !pending && machine.controls_ready && !machine.busy)
  const canApply = $derived(ready && !over && (machine.phase === 'idle' || inJob))
  const displayTarget = $derived(presetPreview ?? target)

  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)
  const wholeBed = $derived(machine.whole_bed)

  let initialized = false
  $effect(() => {
    connected; phase; filename; wholeBed
    if (!initialized) {
      initialized = true
      return
    }
    untrack(close)
  })

  onMount(() => {
    target = Math.round(heaters[heater].target)
    inputEl?.focus()
    inputEl?.select()
  })

  function switchNozzle(index: number) {
    if (pending || heater === index) return
    heater = index
    target = Math.round(heaters[index].target)
    presetPreview = null
    issue = ''
    inputEl?.focus()
    inputEl?.select()
  }

  function onTempInput(e: Event) {
    const raw = (e.currentTarget as HTMLInputElement).value.trim()
    target = raw === '' ? 0 : Math.max(0, Math.min(999, parseInt(raw, 10) || 0))
  }

  async function apply(e: Event) {
    e.preventDefault()
    if (!canApply) return
    pending = true
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', { action: 'target', heater, celsius: target })
      close()
    } catch (err) {
      issue = err instanceof Error ? err.message : 'Command failed. Check the printer before retrying.'
    } finally {
      pending = false
    }
  }
</script>

<Modal title={labels[heater] + ' target'} bare {close} locked={pending}>
  <form class="stack temp-modal" onsubmit={apply}>
    {#if dualJob && heater < 2}
      <div class="switcher" role="group" aria-label="Select nozzle">
        {#each ['Left nozzle', 'Right nozzle'] as name, i}
          <button
            type="button"
            class="switch-key"
            aria-pressed={heater === i}
            disabled={pending}
            onclick={() => switchNozzle(i)}
          >
            <span class="switch-name">{name}</span>
            <span class="switch-val">{Math.round(heaters[i].temperature)}°</span>
          </button>
        {/each}
      </div>
    {/if}

    <div class="screen temp-oled">
      <div class="temp-oled-meta">
        <span class="temp-oled-label">{headers[heater]}</span>
        <span class="temp-oled-sub">Current {Math.round(heaters[heater].temperature)} °C · Max {maxTemp} °C</span>
      </div>
      <div class={['temp-oled-input-wrap', { over }]}>
        <input
          bind:this={inputEl}
          aria-label={labels[heater] + ' target temperature'}
          type="number"
          min="0"
          max="999"
          inputmode="numeric"
          placeholder="Off"
          value={displayTarget > 0 ? displayTarget : ''}
          oninput={onTempInput}
        />{#if displayTarget > 0}<span class="temp-oled-unit" aria-hidden="true">°</span>{/if}
      </div>
    </div>

    <div
      class="presets"
      role="group"
      aria-label="Temperature presets"
      {@attach swipeSelect(() => ({
        disabled: pending,
        preview: (i) => { presetPreview = i !== null ? presets[i] : null },
        commit: (i) => { presetPreview = null; target = presets[i] },
      }))}
    >
      {#each presets as n}
        <button
          type="button"
          class="preset-key"
          aria-pressed={displayTarget === n}
          disabled={pending}
          onclick={() => target = n}
        >
          {n === 0 ? 'Off' : n + '°'}
        </button>
      {/each}
    </div>

    {#if issue}<p class="notice" role="alert">{issue}</p>{/if}

    <button class="accent apply-key" type="submit" disabled={!canApply}>
      {over ? 'Maximum ' + maxTemp + ' °C' : pending ? 'Setting…' : 'Apply'}
    </button>
  </form>
</Modal>

<style>
  .temp-modal { gap: 14px; }
  .switcher {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 12px;
  }
  .switch-key {
    min-height: 62px;
    padding: 0 18px;
    justify-content: space-between;
  }
  .switch-name { font-size: 17px; font-weight: 750; }
  .switch-val { font: 650 15px var(--mono); opacity: 0.78; }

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
  .temp-oled-input-wrap.over { color: var(--orange); }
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

  .apply-key {
    width: 100%;
    min-height: 66px;
    font-size: 18px;
  }
</style>
