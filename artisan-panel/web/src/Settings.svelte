<script lang="ts">
  import type { Panel, Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Mesh from './Mesh.svelte'
  import { swipeSelect } from './swipe'

  let {
    panel,
    status,
    connected,
    name,
    automatic,
    forget,
  }: {
    panel: Panel
    status: Status
    connected: boolean
    name: string
    automatic: boolean
    forget: () => void
  } = $props()

  let mesh = $state(false)
  let pending = $state('')
  let issue = $state('')
  let lightPreview = $state<number | null>(null)
  let pendingLight = $state<number | null>(null)

  const machine = $derived(status.artisan)
  const idle = $derived(machine.phase === 'idle')
  const tuning = $derived(['printing', 'paused'].includes(machine.phase))
  const ready = $derived(connected && !pending && machine.controls_ready && !machine.busy)
  const canAdjust = $derived(ready && (idle || tuning || machine.phase === 'heating'))
  const showAdjust = $derived(canAdjust || (pendingLight !== null && connected))
  const levels = [20, 40, 60, 80, 100] as const
  const displayBrightness = $derived(lightPreview ?? pendingLight ?? machine.brightness)

  $effect(() => {
    if (!connected) mesh = false
  })

  async function send(command: { action: 'light'; brightness: number } | { action: 'auto_standby'; enabled: boolean }) {
    if (!canAdjust) return
    pending = command.action
    if (command.action === 'light') pendingLight = command.brightness
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', command)
    } catch (error) {
      issue = error instanceof Error ? error.message : 'Command failed. Check the printer before retrying.'
    } finally {
      pending = ''
      pendingLight = null
    }
  }
</script>

<section class="settings stack" aria-label="Settings">
  {#if issue}
    <div class="notice row spread" role="alert">
      <span>{issue}</span>
      <button class="square compact" aria-label="Dismiss error" onclick={() => issue = ''}><Icon name="close" size={16}/></button>
    </div>
  {/if}

  {#if machine.has_light}
    <div class="setting-row light-row">
      <div class="meta">
        <strong>Enclosure light</strong>
        <span class="sub">{displayBrightness != null ? `${displayBrightness}% brightness` : 'Unavailable'}</span>
      </div>
      <div
        class="light-bar swipeable"
        role="group"
        aria-label="Enclosure light brightness"
        {@attach swipeSelect(() => ({
          disabled: !canAdjust,
          preview: (idx) => lightPreview = idx === null ? null : idx * 20,
          commit: (idx) => {
            const brightness = idx * 20
            if (brightness !== machine.brightness) void send({ action: 'light', brightness })
          },
        }))}
      >
        <button
          type="button"
          class="compact off-key"
          aria-pressed={displayBrightness === 0}
          disabled={!showAdjust}
          onclick={() => send({ action: 'light', brightness: 0 })}
        >Off</button>
        {#each levels as level}
          <button
            type="button"
            class={['compact', 'level-key', { accent: (displayBrightness ?? 0) >= level }]}
            aria-label={`${level}% brightness`}
            disabled={!showAdjust}
            onclick={() => send({ action: 'light', brightness: level })}
          ></button>
        {/each}
      </div>
    </div>
  {/if}

  <button
    type="button"
    class="setting-row"
    role="switch"
    aria-checked={machine.auto_standby}
    disabled={!showAdjust}
    onclick={() => send({ action: 'auto_standby', enabled: !machine.auto_standby })}
  >
    <span class="meta">
      <strong>Auto standby</strong>
      <span class="sub">Power down peripherals after print completes</span>
    </span>
    <span class="switch-pill" aria-hidden="true"></span>
  </button>

  <button
    type="button"
    class="setting-row"
    disabled={!connected || !machine.mesh_available}
    onclick={() => mesh = true}
  >
    <span class="meta">
      <strong>Bed mesh</strong>
      <span class="sub">{machine.mesh_available ? 'Inspect saved leveling grid' : 'No saved mesh available'}</span>
    </span>
    <span class="label view-tag">VIEW →</span>
  </button>

  <div class="setting-row session-row">
    <div class="meta">
      <strong>{name}</strong>
      <span class="sub row">
        <i class={{ live: connected }}></i>
        {connected ? 'Connected' : 'Offline'} · {automatic ? 'Automatic Orca session' : 'Saved API key'}
      </span>
    </div>
    <div class="forget-wrap">
      <HoldKey
        label="Forget printer"
        tag="HOLD"
        variant="stop"
        compact
        onconfirm={forget}
      />
    </div>
  </div>
</section>

{#if mesh}
  <Mesh {panel} close={() => mesh = false}/>
{/if}

<style>
  .settings {
    max-width: 920px;
    margin: 0 auto;
    gap: 14px;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .meta strong {
    font-size: 19px;
    font-weight: 750;
    letter-spacing: -0.025em;
  }
  .sub {
    font-size: 14px;
    font-weight: 500;
    color: var(--dim);
  }
  .light-bar {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-shrink: 0;
    touch-action: pan-y;
    user-select: none;
  }
  .off-key {
    min-width: 60px;
  }
  .level-key {
    width: 44px;
    min-height: 44px;
    padding: 0;
    border-radius: 12px;
  }
  .view-tag {
    color: var(--blue);
    white-space: nowrap;
    flex-shrink: 0;
  }
  .session-row {
    align-items: center;
  }
  .forget-wrap {
    width: 210px;
    flex-shrink: 0;
  }
  @media (max-width: 680px) {
    .light-row,
    .session-row {
      flex-direction: column;
      align-items: stretch;
    }
    .light-bar {
      justify-content: flex-start;
    }
    .forget-wrap {
      width: 100%;
    }
  }
</style>
