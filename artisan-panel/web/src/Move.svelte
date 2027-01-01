<script lang="ts">
  import { untrack } from 'svelte'
  import { displayName, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'
  import { swipeSelect } from './swipe'

  let { panel, status, connected, openFiles }: {
    panel: Panel; status: Status; connected: boolean; openFiles: () => void
  } = $props()

  type MoveCmd = { action: 'jog'; axis: 'x' | 'y' | 'z'; mm: number }
  type Command = MoveCmd | { action: 'home' } | { action: 'live_z'; tool: number; delta: number }

  let step = $state(10)
  let mode = $state<'step' | 'hold'>('step')
  let holdPercent = $state(50)
  let modePreview = $state<'step' | 'hold' | null>(null)
  let stepPreview = $state<number | null>(null)
  let holdPreview = $state<number | null>(null)
  let zStepPreview = $state<number | null>(null)
  let activeHold = $state('')
  let activeMask = 0
  let holdTimer: ReturnType<typeof setInterval> | undefined
  let zStep = $state(0.02)
  let confirm = $state<{ title: string; hint: string; command: MoveCmd }>()
  let pending = $state('')
  let issue = $state('')

  const stepOptions = [0.1, 1, 10, 100] as const
  const modeOptions = ['step', 'hold'] as const
  const zStepOptions = [0.02, 0.05, 0.1] as const
  const displayMode = $derived(modePreview ?? mode)
  const displayStep = $derived(stepPreview ?? step)
  const displayHoldPercent = $derived(holdPreview ?? holdPercent)
  const displayZStep = $derived(zStepPreview ?? zStep)

  const holdBits: Record<string, number> = {
    'x+': 1 << 0,
    'x-': 1 << 1,
    'y+': 1 << 2,
    'y-': 1 << 3,
    'z+': 1 << 4,
    'z-': 1 << 5,
  }
  const holdOptions = [10, 25, 50, 100]
  const machine = $derived(status.artisan)
  const tool = $derived(status.toolhead.extruder === 'extruder1' ? 1 : 0)
  const labels = ['Left nozzle', 'Right nozzle']
  const homed = $derived(status.toolhead.homed_axes === 'xyz')
  const active = $derived(['printing', 'paused'].includes(status.print_stats.state))
  const idle = $derived(machine.phase === 'idle')
  const tuning = $derived(['printing', 'paused'].includes(machine.phase))
  const ready = $derived(connected && machine.controls_ready && !machine.busy && !pending)
  const offset = $derived(machine.z_offsets[tool])
  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)

  // Never carry a pending confirmation or hold jog into a new job, mode, or session.
  $effect(() => {
    connected; phase; filename; tool; mode; homed; idle
    untrack(() => {
      stopHold()
      dismiss()
    })
  })

  $effect(() => {
    if (!activeHold) return
    const axis = activeHold[0] as MoveCmd['axis']
    const direction = activeHold[1] === '+' ? 1 : -1
    if (clampedDelta(axis, direction, 0.1) === null) untrack(stopHold)
  })

  $effect(() => {
    return () => untrack(stopHold)
  })

  function clampedDelta(axis: MoveCmd['axis'], direction: -1 | 1, distance: number): number | null {
    const current = status.toolhead.position?.['xyz'.indexOf(axis)]
    if (current == null) return null
    let d: number
    if (direction < 0) {
      if (current <= 0.05) return null
      d = -Math.min(distance, current)
    } else {
      if (current >= 399.95) return null
      d = Math.min(distance, 400 - current)
    }
    const rounded = Math.trunc(d * 100) / 100
    return Math.abs(rounded) >= 0.05 ? rounded : null
  }

  function canJogStep(axis: MoveCmd['axis'], direction: -1 | 1) {
    return ready && idle && homed && clampedDelta(axis, direction, step) !== null
  }

  function holdKey(axis: MoveCmd['axis'], direction: -1 | 1) {
    return `${axis}${direction > 0 ? '+' : '-'}`
  }

  function canJogHold(axis: MoveCmd['axis'], direction: -1 | 1) {
    const key = holdKey(axis, direction)
    if (clampedDelta(axis, direction, 0.1) === null) return false
    if (activeHold === key) {
      return connected && idle && homed
    }
    return connected && !pending && idle && homed && machine.controls_ready && !machine.busy
  }

  function stopHold() {
    if (holdTimer !== undefined) {
      clearInterval(holdTimer)
      holdTimer = undefined
    }
    if (activeHold) {
      panel.holdJog(0, 0)
      activeHold = ''
      activeMask = 0
    }
  }

  function startHold(event: PointerEvent, axis: MoveCmd['axis'], direction: -1 | 1) {
    if (mode !== 'hold') return
    if (event.pointerType === 'mouse' && event.button !== 0) return
    if (!canJogHold(axis, direction)) return
    event.preventDefault()
    stopHold()
    const key = holdKey(axis, direction)
    const bit = holdBits[key]
    activeHold = key
    activeMask = bit
    issue = ''
    if (!panel.holdJog(bit, holdPercent)) {
      stopHold()
      return
    }
    holdTimer = setInterval(() => {
      if (!activeHold || !connected || !idle || !homed || clampedDelta(axis, direction, 0.1) === null) {
        stopHold()
        return
      }
      if (!panel.holdJog(activeMask, holdPercent)) stopHold()
    }, 45)
  }

  function setMode(next: 'step' | 'hold') {
    if (mode === next) return
    stopHold()
    mode = next
  }

  function jog(axis: MoveCmd['axis'], direction: -1 | 1) {
    const mm = clampedDelta(axis, direction, step)
    if (!ready || !idle || !homed || mm === null) return
    const move: MoveCmd = { action: 'jog', axis, mm }
    if (Math.abs(mm) === 100) {
      issue = ''
      confirm = {
        command: move,
        title: 'Move ' + axis.toUpperCase() + ' by ' + mm + ' mm?',
        hint: 'Check the full travel path before moving the printer.',
      }
    } else {
      void send(move)
    }
  }

  function canConfirmMove(move: MoveCmd) {
    return ready && idle && homed && clampedDelta(move.axis, move.mm > 0 ? 1 : -1, Math.abs(move.mm)) === move.mm
  }

  async function send(command: Command) {
    if (!ready) return
    pending = command.action
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', command)
      confirm = undefined
    } catch (e) {
      issue = e instanceof Error ? e.message : 'Command failed. Check the printer before retrying.'
    } finally {
      pending = ''
    }
  }

  function dismiss() {
    confirm = undefined
    issue = ''
  }
</script>

<svelte:window onblur={stopHold}/>

<div class="move stack">
  {#if active}
    <div class="job row spread">
      <strong>{displayName(status.print_stats.filename)}</strong>
      <button type="button" class="compact" onclick={openFiles}>
        Files <Icon name="arrow" size={16}/>
      </button>
    </div>
  {/if}

  {#if issue && !confirm}
    <div class="notice row spread" role="alert">
      <span>{issue}</span>
      <button class="square compact" aria-label="Dismiss error" onclick={() => issue = ''}>
        <Icon name="close"/>
      </button>
    </div>
  {:else if status.webhooks.state !== 'ready' || status.print_stats.message}
    <p class="notice" role="status">{status.print_stats.message || status.webhooks.state_message}</p>
  {:else if ['complete', 'cancelled', 'error'].includes(status.print_stats.state)}
    <p class="terminal">Clear the bed and dismiss the print result on the touchscreen to move the axes.</p>
  {:else if !machine.controls_ready && !machine.busy && !pending}
    <p class="notice" role="status">Machine controls are unavailable. Check the printer panel.</p>
  {/if}

  {#if active}
    <section class="live-z stack" aria-label="Live Z offset">
      <div class="screen stack">
        <div class="row spread label muted">
          <span>LIVE Z OFFSET</span>
          <span>{labels[tool]}</span>
        </div>
        <div class="oled-rule" aria-hidden="true"></div>
        <strong class="offset">{offset >= 0 ? '+' : ''}{offset.toFixed(2)} mm</strong>
      </div>

      <div
        class="step-row swipeable"
        aria-label="Z offset step"
        role="group"
        {@attach swipeSelect(() => ({
          preview: (idx) => zStepPreview = idx === null ? null : zStepOptions[idx],
          commit: (idx) => zStep = zStepOptions[idx],
        }))}
      >
        {#each zStepOptions as mm}
          <button type="button" class="step-btn" aria-pressed={displayZStep === mm} onclick={() => zStep = mm}>
            {mm.toFixed(2)} mm
          </button>
        {/each}
      </div>

      <div class="z-actions">
        {#each [-1, 1] as direction}
          <button
            type="button"
            class="blue z-tune-btn"
            disabled={!ready || !tuning || Math.abs(Math.round((offset + direction * zStep) * 100)) > 50}
            onclick={() => send({ action: 'live_z', tool, delta: direction * zStep })}
          >
            {direction < 0 ? '− Closer' : '+ Farther'}
          </button>
        {/each}
      </div>

      <p>Changes apply immediately to the active nozzle (±0.50 mm limit).</p>
    </section>
  {:else}
    <div class="move-grid">
      <section class="move-left stack">
        <HoldKey
          compact
          variant={homed ? 'dark' : 'blue'}
          tag={pending === 'home' ? 'HOMING…' : homed ? 'HOLD TO RE-HOME' : 'HOLD TO HOME'}
          label="Home all axes"
          disabled={!ready || !idle}
          busy={pending === 'home'}
          busyTag="HOMING…"
          onconfirm={() => send({ action: 'home' })}
        />

        <div class="screen pos-screen stack">
          <div class="row spread label muted">
            <span>POSITION · MM</span>
            <span class="row pos-state" role="status">
              {#if homed && !machine.busy && pending !== 'home'}
                <i class="live" aria-hidden="true"></i>
                <span class="homed-text">HOMED</span>
              {:else}
                <span>{machine.busy || pending === 'home' ? 'BUSY' : 'UNHOMED'}</span>
              {/if}
            </span>
          </div>

          <div class="oled-rule" aria-hidden="true"></div>

          <div class="axis-rows">
            {#each ['X', 'Y', 'Z'] as axis, index}
              {#if index > 0}
                <div class="oled-rule" aria-hidden="true"></div>
              {/if}
              <div class="axis-row row spread">
                <span class="axis-name">{axis}</span>
                <strong class="axis-val">{status.toolhead.position?.[index]?.toFixed(1) ?? '—'}</strong>
              </div>
            {/each}
          </div>
        </div>

        <div
          class="mode-row swipeable"
          aria-label="Jog mode"
          role="group"
          {@attach swipeSelect(() => ({
            preview: (idx) => modePreview = idx === null ? null : modeOptions[idx],
            commit: (idx) => setMode(modeOptions[idx]),
          }))}
        >
          <button type="button" class="step-btn" aria-pressed={displayMode === 'step'} onclick={() => setMode('step')}>
            Step
          </button>
          <button type="button" class="step-btn" aria-pressed={displayMode === 'hold'} onclick={() => setMode('hold')}>
            Hold
          </button>
        </div>
      </section>

      <section class="move-right stack">
        {#if mode === 'step'}
          <div
            class="step-row swipeable"
            aria-label="Jog step"
            role="group"
            {@attach swipeSelect(() => ({
              preview: (idx) => stepPreview = idx === null ? null : stepOptions[idx],
              commit: (idx) => step = stepOptions[idx],
            }))}
          >
            {#each stepOptions as mm}
              <button type="button" class="step-btn" aria-pressed={displayStep === mm} onclick={() => step = mm}>
                {mm} mm
              </button>
            {/each}
          </div>
        {:else}
          <div
            class="step-row swipeable"
            aria-label="Hold speed"
            role="group"
            {@attach swipeSelect(() => ({
              preview: (idx) => holdPreview = idx === null ? null : holdOptions[idx],
              commit: (idx) => holdPercent = holdOptions[idx],
            }))}
          >
            {#each holdOptions as pct}
              <button type="button" class="step-btn" aria-pressed={displayHoldPercent === pct} onclick={() => holdPercent = pct}>
                {pct}%
              </button>
            {/each}
          </div>
        {/if}

        <div class="well jog-well" role="group" aria-label="Jog axes">
          <div class="xy-grid">
            <button
              type="button"
              class="pad"
              style:grid-column="2"
              style:grid-row="1"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('y', -1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('y', -1) : !canJogStep('y', -1)}
              onclick={mode === 'step' ? () => jog('y', -1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'y', -1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >Y−</button>

            <button
              type="button"
              class="pad"
              style:grid-column="1"
              style:grid-row="2"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('x', -1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('x', -1) : !canJogStep('x', -1)}
              onclick={mode === 'step' ? () => jog('x', -1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'x', -1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >X−</button>

            <span class="center-badge" style:grid-column="2" style:grid-row="2" aria-hidden="true">
              <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M12 3V21M3 12H21M9 6L12 3L15 6M9 18L12 21L15 18M6 9L3 12L6 15M18 9L21 12L18 15"/>
              </svg>
            </span>

            <button
              type="button"
              class="pad"
              style:grid-column="3"
              style:grid-row="2"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('x', 1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('x', 1) : !canJogStep('x', 1)}
              onclick={mode === 'step' ? () => jog('x', 1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'x', 1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >X+</button>

            <button
              type="button"
              class="pad"
              style:grid-column="2"
              style:grid-row="3"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('y', 1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('y', 1) : !canJogStep('y', 1)}
              onclick={mode === 'step' ? () => jog('y', 1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'y', 1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >Y+</button>
          </div>

          <span class="jog-divider" aria-hidden="true"></span>

          <div class="z-grid">
            <button
              type="button"
              class="blue pad"
              style:grid-row="1"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('z', 1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('z', 1) : !canJogStep('z', 1)}
              onclick={mode === 'step' ? () => jog('z', 1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'z', 1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >Z+</button>

            <span class="center-badge" style:grid-row="2" aria-hidden="true">
              <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M12 3V21M8 7L12 3L16 7M8 17L12 21L16 17"/>
              </svg>
            </span>

            <button
              type="button"
              class="blue pad"
              style:grid-row="3"
              aria-pressed={mode === 'hold' ? activeHold === holdKey('z', -1) : undefined}
              disabled={mode === 'hold' ? !canJogHold('z', -1) : !canJogStep('z', -1)}
              onclick={mode === 'step' ? () => jog('z', -1) : undefined}
              onpointerdown={mode === 'hold' ? (e) => startHold(e, 'z', -1) : undefined}
              onpointerup={stopHold}
              onpointerleave={stopHold}
              onpointercancel={stopHold}
              onblur={stopHold}
            >Z−</button>
          </div>
        </div>
      </section>
    </div>
  {/if}
</div>

{#if confirm}
  <Modal title={confirm.title} close={dismiss} locked={!!pending}>
    <p>{confirm.hint}</p>
    {#if issue}<p role="alert" class="notice">{issue}</p>{/if}
    <HoldKey
      compact
      variant="orange"
      tag="HOLD TO MOVE"
      label="Move {confirm.command.axis.toUpperCase()} {confirm.command.mm > 0 ? '+' : ''}{confirm.command.mm} mm"
      disabled={!canConfirmMove(confirm.command)}
      busy={!!pending}
      busyTag="MOVING…"
      onconfirm={() => {
        if (confirm && canConfirmMove(confirm.command)) void send(confirm.command)
      }}
    />
  </Modal>
{/if}

<style>
  .move { gap: 16px; }
  .terminal { color: var(--dim); }
  .job { overflow-wrap: anywhere; }
  .job button { flex-shrink: 0; }

  /* Active print Live Z panel */
  .live-z { max-width: 560px; gap: 16px; }
  .offset {
    display: block;
    font: 700 clamp(38px, 6vw, 56px)/1.1 var(--mono);
    letter-spacing: -0.05em;
    color: var(--blue);
    text-align: center;
    padding: 18px 0;
  }
  .z-actions { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
  .z-tune-btn { min-height: 92px; font-size: 20px; }

  /* Idle 2-column Move layout */
  .move-grid {
    display: grid;
    grid-template-columns: 380px 1fr;
    gap: 14px;
    align-items: stretch;
  }
  .move-left, .move-right { gap: 14px; }

  .pos-screen { gap: 14px; flex: 1; }
  .pos-state { gap: 7px; }
  .homed-text { color: var(--green); }
  .axis-rows { display: flex; flex-direction: column; gap: 12px; flex: 1; justify-content: center; }
  .axis-row { padding: 4px 0; }
  .axis-name {
    font: 700 22px/1 var(--mono);
    color: var(--blue);
  }
  .axis-val {
    font: 700 42px/1 var(--mono);
    letter-spacing: -0.05em;
    color: var(--oled-ink);
  }

  .swipeable { touch-action: pan-y; user-select: none; }
  .mode-row {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }
  .step-row {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(0, 1fr));
    gap: 10px;
  }
  .step-btn {
    min-height: 68px;
    padding-inline: 8px;
    font: 700 16px/1 var(--mono);
  }

  .jog-well {
    --pad: clamp(72px, 8.5vw, 112px);
    flex: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    gap: clamp(16px, 3vw, 34px);
    padding: clamp(16px, 2.5vw, 26px);
  }

  .xy-grid {
    display: grid;
    grid-template-columns: repeat(3, var(--pad));
    grid-template-rows: repeat(3, var(--pad));
    gap: 10px;
  }
  .z-grid {
    display: grid;
    grid-template-columns: var(--pad);
    grid-template-rows: repeat(3, var(--pad));
    gap: 10px;
  }

  .pad {
    width: var(--pad);
    height: var(--pad);
    min-height: 0;
    padding: 0;
    font-size: 22px;
    font-weight: 750;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    touch-action: none;
    user-select: none;
  }

  .center-badge {
    width: 72%;
    height: 72%;
    border-radius: 50%;
    border: 2px solid var(--seam);
    place-self: center;
    display: grid;
    place-items: center;
    color: var(--dim);
  }

  .jog-divider {
    width: 2px;
    height: calc(var(--pad) * 2.2);
    border-radius: 1px;
    background: var(--seam);
    flex-shrink: 0;
  }

  @media (max-width: 900px) {
    .move-grid { grid-template-columns: 1fr; }
    .axis-val { font-size: 36px; }
  }
  @media (max-width: 520px) {
    .jog-well {
      --pad: clamp(54px, 15.5vw, 72px);
      gap: 12px;
      padding: 14px 10px;
    }
    .xy-grid, .z-grid { gap: 8px; }
    .pad { font-size: 18px; }
    .step-btn { min-height: 58px; font-size: 14px; padding-inline: 4px; }
    .step-row { gap: 6px; }
    .axis-val { font-size: 30px; }
  }
</style>
