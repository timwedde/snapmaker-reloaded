<script lang="ts">
  import { untrack } from 'svelte'
  import type { Panel, Status } from './api'
  import Modal from './Modal.svelte'
  import { swipeSelect } from './swipe'

  let { panel, status, connected, initialTool, close }: {
    panel: Panel
    status: Status
    connected: boolean
    initialTool: number
    close: () => void
  } = $props()

  const stepOptions = [0.02, 0.05, 0.1] as const

  let tool = $state(untrack(() => initialTool))
  let step = $state<number>(0.02)
  let stepPreview = $state<number | null>(null)
  let pending = $state(false)
  let issue = $state('')

  const machine = $derived(status.artisan)
  const activeTool = $derived(status.toolhead.extruder === 'extruder1' ? 1 : 0)
  const inJob = $derived(['starting', 'heating', 'printing', 'pausing', 'paused', 'resuming'].includes(machine.phase))
  const dualJob = $derived(inJob && status.extruder.target > 0 && status.extruder1.target > 0)
  const offset = $derived(machine.z_offsets[tool] ?? 0)
  const displayStep = $derived(stepPreview ?? step)
  const ready = $derived(connected && !pending && machine.controls_ready && !machine.busy && inJob)
  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)

  let initialized = false
  $effect(() => {
    connected; phase; filename
    if (!initialized) {
      initialized = true
      return
    }
    if (!connected || !inJob) untrack(close)
  })

  function fmtOffset(mm: number) {
    return `${mm >= 0 ? '+' : ''}${mm.toFixed(2)}`
  }

  function canNudge(sign: -1 | 1) {
    if (!ready || !(dualJob || activeTool === tool)) return false
    const next = Math.round((offset + sign * step) * 100) / 100
    return Math.abs(next) <= 0.5
  }

  async function nudge(sign: -1 | 1) {
    if (!canNudge(sign)) return
    pending = true
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', {
        action: 'live_z',
        tool,
        delta: Math.round(sign * step * 100) / 100,
      })
    } catch (err) {
      issue = err instanceof Error ? err.message : 'Command failed. Check the printer before retrying.'
    } finally {
      pending = false
    }
  }
</script>

<Modal title="Live Z offset" bare {close} locked={pending}>
  <div class="stack z-modal">
    {#if dualJob}
      <div class="switcher" role="group" aria-label="Select nozzle">
        {#each ['Left nozzle', 'Right nozzle'] as name, i}
          <button
            type="button"
            class="switch-key"
            aria-pressed={tool === i}
            disabled={pending}
            onclick={() => { tool = i; issue = '' }}
          >
            <span class="switch-name">{name}</span>
            <span class="switch-val">{fmtOffset(machine.z_offsets[i] ?? 0)}</span>
          </button>
        {/each}
      </div>
    {/if}

    <div class="screen z-oled">
      <div class="row spread">
        <span class="label muted">LIVE Z OFFSET</span>
        <span class="label muted">{tool === 0 ? 'LEFT NOZZLE' : 'RIGHT NOZZLE'}</span>
      </div>
      <div class="z-readout">{fmtOffset(offset)} mm</div>
    </div>

    <div
      class="steps"
      role="group"
      aria-label="Live Z step size"
      {@attach swipeSelect(() => ({
        disabled: pending,
        preview: (i) => { stepPreview = i !== null ? stepOptions[i] : null },
        commit: (i) => { stepPreview = null; step = stepOptions[i] },
      }))}
    >
      {#each stepOptions as s}
        <button
          type="button"
          class="step-key"
          aria-pressed={displayStep === s}
          disabled={pending}
          onclick={() => step = s}
        >
          {s.toFixed(2)} mm
        </button>
      {/each}
    </div>

    {#if issue}<p class="notice" role="alert">{issue}</p>{/if}

    <div class="nudge-grid">
      <button
        type="button"
        class="blue nudge-key"
        disabled={!canNudge(-1)}
        onclick={() => nudge(-1)}
      >
        <span class="nudge-sym">−</span>
        <span class="nudge-sub">Closer</span>
      </button>
      <button
        type="button"
        class="blue nudge-key"
        disabled={!canNudge(1)}
        onclick={() => nudge(1)}
      >
        <span class="nudge-sym">+</span>
        <span class="nudge-sub">Farther</span>
      </button>
    </div>
  </div>
</Modal>

<style>
  .z-modal { gap: 14px; }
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

  .z-oled {
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    min-height: 144px;
    padding: 18px 20px;
    gap: 8px;
  }
  .z-readout {
    flex: 1;
    display: grid;
    place-items: center;
    font: 700 clamp(38px, 6vw, 52px)/1 var(--mono);
    letter-spacing: -0.04em;
    color: var(--blue);
  }

  .steps {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 10px;
  }
  .step-key {
    height: 64px;
    padding: 0 8px;
    font: 700 16px/1 var(--mono);
  }

  .nudge-grid {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 12px;
  }
  .nudge-key {
    min-height: 108px;
    flex-direction: column;
    gap: 2px;
    padding: 14px;
  }
  .nudge-sym {
    font-size: 40px;
    font-weight: 800;
    line-height: 1;
  }
  .nudge-sub {
    font-size: 15px;
    font-weight: 650;
    opacity: 0.88;
  }
</style>
