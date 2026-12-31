<script lang="ts">
  import { basename, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'

  let { panel, status, connected, openFiles }: {
    panel: Panel; status: Status; connected: boolean; openFiles: () => void
  } = $props()

  type MoveCmd = { action: 'jog'; axis: 'x' | 'y' | 'z'; mm: number }
  type Command = MoveCmd | { action: 'home' } | { action: 'live_z'; tool: number; delta: number }

  let step = $state(10)
  let mode = $state<'step' | 'hold'>('step')
  let holdPercent = $state(50)
  let activeHold = $state('')
  let holdToken = 0
  let zStep = $state(0.02)
  let confirm = $state<{ title: string; hint: string; command: MoveCmd }>()
  let pending = $state('')
  let issue = $state('')

  const holdOptions = [10, 25, 50, 100]
  const machine = $derived(status.artisan)
  const tool = $derived(status.toolhead.extruder === 'extruder1' ? 1 : 0)
  const labels = ['Left nozzle', 'Right nozzle']
  const homed = $derived(status.toolhead.homed_axes === 'xyz')
  const active = $derived(['printing', 'paused'].includes(status.print_stats.state))
  const idle = $derived(machine.phase === 'idle')
  const tuning = $derived(['printing', 'paused'].includes(machine.phase))
  const baseReady = $derived(connected && machine.controls_ready && !machine.busy)
  const ready = $derived(baseReady && !pending)
  const offset = $derived(machine.z_offsets[tool])
  const phase = $derived(machine.phase)
  const filename = $derived(status.print_stats.filename)

  // Never carry a pending confirmation or hold jog into a new job, mode, or session.
  $effect(() => {
    connected; phase; filename; tool; mode; homed; idle
    stopHold()
    dismiss()
  })

  $effect(() => {
    return () => stopHold()
  })

  function inRange(current: number | undefined, mm: number) {
    if (current == null) return false
    const next = current + mm
    return (next >= 0 && next <= 400) || (current < 0 && mm > 0 && next <= 400) || (current > 400 && mm < 0 && next >= 0)
  }

  function canJog(axis: MoveCmd['axis'], mm: number) {
    const current = status.toolhead.position?.['xyz'.indexOf(axis)]
    return ready && idle && homed && inRange(current, mm)
  }

  function holdStep(axis: MoveCmd['axis'], direction: -1 | 1): number | null {
    const current = status.toolhead.position?.['xyz'.indexOf(axis)]
    const preferred = holdPercent >= 50 ? 10 : 1
    if (inRange(current, direction * preferred)) return preferred
    if (preferred !== 1 && inRange(current, direction * 1)) return 1
    return null
  }

  function holdKey(axis: MoveCmd['axis'], direction: -1 | 1) {
    return `${axis}${direction > 0 ? '+' : '-'}`
  }

  function canHoldJog(axis: MoveCmd['axis'], direction: -1 | 1) {
    const key = holdKey(axis, direction)
    return (activeHold === key || ready) && baseReady && idle && homed && holdStep(axis, direction) !== null
  }

  function holdDelay() {
    if (holdPercent === 100) return 0
    if (holdPercent === 50) return 60
    if (holdPercent === 25) return 40
    return 140
  }

  function stopHold() {
    holdToken++
    activeHold = ''
  }

  function sleep(ms: number) {
    return new Promise<void>(resolve => setTimeout(resolve, ms))
  }

  async function startHold(event: PointerEvent, axis: MoveCmd['axis'], direction: -1 | 1) {
    if (mode !== 'hold') return
    if (event.pointerType === 'mouse' && event.button !== 0) return
    if (!canHoldJog(axis, direction)) return
    event.preventDefault()
    stopHold()
    const key = holdKey(axis, direction)
    const token = ++holdToken
    activeHold = key
    issue = ''
    try {
      while (token === holdToken && activeHold === key) {
        if (!connected || !idle || !homed || !machine.controls_ready) break
        const mm = holdStep(axis, direction)
        if (mm == null) break
        pending = 'jog'
        try {
          await panel.request('/printer/controls', 'POST', { action: 'jog', axis, mm: direction * mm })
        } catch (e) {
          if (token === holdToken) {
            issue = e instanceof Error ? e.message : 'Command failed. Check the printer before retrying.'
          }
          break
        } finally {
          pending = ''
        }
        if (token !== holdToken || activeHold !== key) break
        const delay = holdDelay()
        if (delay > 0) await sleep(delay)
      }
    } finally {
      if (token === holdToken) activeHold = ''
    }
  }

  function setMode(next: 'step' | 'hold') {
    if (mode === next) return
    stopHold()
    mode = next
  }

  function jog(axis: MoveCmd['axis'], mm: number) {
    const move: MoveCmd = { action: 'jog', axis, mm }
    if (!canJog(axis, mm)) return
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

<div class="move stack">
  {#if active}
    <div class="job row spread">
      <strong>{basename(status.print_stats.filename)}</strong>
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

      <div class="step-row" aria-label="Z offset step" role="group">
        {#each [0.02, 0.05, 0.1] as mm}
          <button type="button" class="step-btn" aria-pressed={zStep === mm} onclick={() => zStep = mm}>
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

        <div class="mode-row" aria-label="Jog mode" role="group">
          <button type="button" class="step-btn" aria-pressed={mode === 'step'} onclick={() => setMode('step')}>
            Step
          </button>
          <button type="button" class="step-btn" aria-pressed={mode === 'hold'} onclick={() => setMode('hold')}>
            Hold
          </button>
        </div>
      </section>

      <section class="move-right stack">
        {#if mode === 'step'}
          <div class="step-row" aria-label="Jog step" role="group">
            {#each [0.1, 1, 10, 100] as mm}
              <button type="button" class="step-btn" aria-pressed={step === mm} onclick={() => step = mm}>
                {mm} mm
              </button>
            {/each}
          </div>
        {:else}
          <div class="step-row" aria-label="Hold speed" role="group">
            {#each holdOptions as pct}
              <button type="button" class="step-btn" aria-pressed={holdPercent === pct} onclick={() => holdPercent = pct}>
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
              disabled={mode === 'hold' ? !canHoldJog('y', -1) : !canJog('y', -step)}
              onclick={mode === 'step' ? () => jog('y', -step) : undefined}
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
              disabled={mode === 'hold' ? !canHoldJog('x', -1) : !canJog('x', -step)}
              onclick={mode === 'step' ? () => jog('x', -step) : undefined}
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
              disabled={mode === 'hold' ? !canHoldJog('x', 1) : !canJog('x', step)}
              onclick={mode === 'step' ? () => jog('x', step) : undefined}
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
              disabled={mode === 'hold' ? !canHoldJog('y', 1) : !canJog('y', step)}
              onclick={mode === 'step' ? () => jog('y', step) : undefined}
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
              disabled={mode === 'hold' ? !canHoldJog('z', 1) : !canJog('z', step)}
              onclick={mode === 'step' ? () => jog('z', step) : undefined}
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
              disabled={mode === 'hold' ? !canHoldJog('z', -1) : !canJog('z', -step)}
              onclick={mode === 'step' ? () => jog('z', -step) : undefined}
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
      disabled={!canJog(confirm.command.axis, confirm.command.mm)}
      busy={!!pending}
      busyTag="MOVING…"
      onconfirm={() => {
        if (confirm && canJog(confirm.command.axis, confirm.command.mm)) void send(confirm.command)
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
