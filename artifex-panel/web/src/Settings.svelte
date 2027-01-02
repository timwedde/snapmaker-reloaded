<script lang="ts">
  import type { Panel, Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Mesh from './Mesh.svelte'
  import Modal from './Modal.svelte'
  import { swipeSelect } from './swipe'
  import { notify } from './notifications.svelte'

  type ControlCommand =
    | { action: 'machine_name'; name: string }
    | { action: 'light'; brightness: number }
    | { action: 'jog_speed'; group: 0 | 1; speed: number }
    | { action: 'idle_timeout'; minutes: number }
    | { action: 'standby_default'; enabled: boolean }
    | { action: 'auto_standby'; enabled: boolean }
    | { action: 'standby_delay'; seconds: number }
    | { action: 'standby_now' }
    | { action: 'wake_now' }
    | { action: 'startup_video'; enabled: boolean }

  let {
    panel,
    status,
    connected,
    name,
    automatic,
    webDark,
    setWebDark,
    forget,
  }: {
    panel: Panel
    status: Status
    connected: boolean
    name: string
    automatic: boolean
    webDark: boolean
    setWebDark: (dark: boolean) => void
    forget: () => void
  } = $props()

  const xySpeeds = [30, 60, 90, 120, 160, 200] as const
  const zSpeeds = [20, 30, 40] as const
  const idleOptions = [0, 5, 15, 30, 60] as const
  const delayOptions = [
    { seconds: 15, label: '15 s' },
    { seconds: 30, label: '30 s' },
    { seconds: 60, label: '1 min' },
    { seconds: 120, label: '2 min' },
    { seconds: 300, label: '5 min' },
  ] as const
  const lightLevels = [20, 40, 60, 80, 100] as const

  let cat = $state(0)
  let mesh = $state(false)
  let nameModal = $state(false)
  let nameDraft = $state('')
  let pending = $state('')
  let copied = $state('')
  let copyTimer: ReturnType<typeof setTimeout> | undefined

  // Optimistic pending values so controls never flash grey during round-trips.
  let pendingLight = $state<number | null>(null)
  let pendingXySpeed = $state<number | null>(null)
  let pendingZSpeed = $state<number | null>(null)
  let pendingIdleMinutes = $state<number | null>(null)
  let pendingStandbyDefault = $state<boolean | null>(null)
  let pendingAutoStandby = $state<boolean | null>(null)
  let pendingStandbyDelay = $state<number | null>(null)
  let pendingStartupVideo = $state<boolean | null>(null)

  // Swipe preview indices for multi-option selectors.
  let webThemePreview = $state<number | null>(null)
  let lightPreview = $state<number | null>(null)
  let xyPreview = $state<number | null>(null)
  let zPreview = $state<number | null>(null)
  let idlePreview = $state<number | null>(null)
  let delayPreview = $state<number | null>(null)

  const machine = $derived(status.artisan)
  const machineName = $derived(machine.machine_name || name)
  const activePrint = $derived(['printing', 'heating', 'paused'].includes(machine.phase))
  const inStandby = $derived(machine.phase === 'standby' || machine.phase === 'waking')
  const controlsReady = $derived(connected && machine.controls_ready && !machine.busy)
  const canAdjust = $derived(controlsReady && !pending)
  const showControls = $derived(
    controlsReady || (pending !== '' && pending !== 'standby_now' && pending !== 'wake_now' && connected),
  )

  const displayWebDark = $derived(webThemePreview !== null ? webThemePreview === 1 : webDark)
  const displayBrightness = $derived(lightPreview ?? pendingLight ?? machine.brightness)
  const jogSpeed = $derived<[number, number]>(machine.jog_speed ?? [90, 30])
  const displayXySpeed = $derived(
    xyPreview !== null ? xySpeeds[xyPreview] : pendingXySpeed ?? jogSpeed[0],
  )
  const displayZSpeed = $derived(
    zPreview !== null ? zSpeeds[zPreview] : pendingZSpeed ?? jogSpeed[1],
  )
  const idleMinutes = $derived(machine.idle_minutes ?? 0)
  const displayIdleMinutes = $derived(
    idlePreview !== null ? idleOptions[idlePreview] : pendingIdleMinutes ?? idleMinutes,
  )
  const displayStandbyDefault = $derived(pendingStandbyDefault ?? machine.standby_default ?? false)
  const displayAutoStandby = $derived(pendingAutoStandby ?? machine.auto_standby)
  const standbyDelay = $derived(machine.standby_delay ?? 30)
  const displayStandbyDelay = $derived(
    delayPreview !== null ? delayOptions[delayPreview].seconds : pendingStandbyDelay ?? standbyDelay,
  )
  const displayStartupVideo = $derived(pendingStartupVideo ?? machine.startup_video ?? false)

  const categories = $derived([
    { label: 'General', sub: machineName, dot: 'var(--orange)' },
    { label: 'Wi-Fi', sub: machine.wifi_ssid || (connected ? 'Connected' : 'Disconnected'), dot: 'var(--blue)' },
    { label: 'Hardware', sub: `XY ${displayXySpeed} · Z ${displayZSpeed} mm/s`, dot: 'var(--green)' },
    {
      label: 'Standby',
      sub: displayIdleMinutes === 0 ? 'Idle timeout off' : `After ${displayIdleMinutes} min idle`,
      dot: 'var(--blue)',
    },
    { label: 'System', sub: 'Boot & firmware', dot: 'var(--pressed-ink)' },
    { label: 'Remote access', sub: connected ? 'Connected' : 'Offline', dot: 'var(--blue)' },
  ])

  const hostname = $derived(typeof location !== 'undefined' ? location.hostname : '')
  const host = $derived(typeof location !== 'undefined' ? location.host : '')
  const savingName = $derived(pending === 'machine_name')
  const standbySub = $derived(
    !connected
      ? 'Printer offline'
      : !machine.can_standby_now
        ? 'Available when idle and cooled'
        : 'Hold to enter standby immediately',
  )

  $effect(() => {
    if (!connected) {
      mesh = false
      nameModal = false
    }
  })

  async function copyApiKey() {
    if (!connected) return
    try {
      const res = await panel.request<{ api_key?: string }>('/access/api_key')
      if (res?.api_key) await copyText('key', res.api_key)
    } catch (e) {
      notify(e instanceof Error ? e.message : 'Unable to read API key.')
    }
  }

  function openNameModal() {
    if (!connected) return
    nameDraft = machineName
    nameModal = true
  }

  function copyText(key: string, text: string) {
    if (!text) return
    const done = () => {
      copied = key
      clearTimeout(copyTimer)
      copyTimer = setTimeout(() => { if (copied === key) copied = '' }, 1500)
    }
    if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text).then(done, () => fallbackCopy(text, done))
    } else {
      fallbackCopy(text, done)
    }
  }

  function fallbackCopy(text: string, done: () => void) {
    const el = document.createElement('textarea')
    el.value = text
    el.style.position = 'fixed'
    el.style.opacity = '0'
    document.body.appendChild(el)
    el.select()
    try { if (document.execCommand('copy')) done() } finally { el.remove() }
  }

  async function send(command: ControlCommand) {
    if (!connected) return
    if (command.action === 'standby_now') {
      if (!machine.can_standby_now || pending) return
    } else if (command.action === 'wake_now') {
      if (machine.phase !== 'standby' || pending) return
    } else if (!canAdjust) {
      return
    }
    pending = command.action
    if (command.action === 'light') pendingLight = command.brightness
    if (command.action === 'jog_speed') {
      if (command.group === 0) pendingXySpeed = command.speed
      else pendingZSpeed = command.speed
    }
    if (command.action === 'idle_timeout') pendingIdleMinutes = command.minutes
    if (command.action === 'standby_default') pendingStandbyDefault = command.enabled
    if (command.action === 'auto_standby') pendingAutoStandby = command.enabled
    if (command.action === 'standby_delay') pendingStandbyDelay = command.seconds
    if (command.action === 'startup_video') pendingStartupVideo = command.enabled
    try {
      await panel.request('/printer/controls', 'POST', command)
      if (command.action === 'machine_name') nameModal = false
    } catch (error) {
      notify(error instanceof Error ? error.message : 'Command failed. Check the printer before retrying.')
    } finally {
      pending = ''
      pendingLight = null
      pendingXySpeed = null
      pendingZSpeed = null
      pendingIdleMinutes = null
      pendingStandbyDefault = null
      pendingAutoStandby = null
      pendingStandbyDelay = null
      pendingStartupVideo = null
    }
  }

  function submitName(e: SubmitEvent) {
    e.preventDefault()
    const trimmed = nameDraft.trim()
    if (!trimmed) return
    void send({ action: 'machine_name', name: trimmed })
  }
</script>

<section class="settings-shell" aria-label="Settings">
  <div class="cat-rail" role="group" aria-label="Settings categories">
    {#each categories as item, i}
      <button
        type="button"
        class="cat-key"
        aria-pressed={cat === i}
        style:--cat-dot={item.dot}
        onclick={() => cat = i}
      >
        <span class="cat-meta">
          <span class="cat-label">{item.label}</span>
          <span class="cat-sub">{item.sub}</span>
        </span>
        <span class="dot" aria-hidden="true"></span>
      </button>
    {/each}
  </div>

  <div class="settings-pane stack">
    {#if cat === 0}
      <button
        type="button"
        class="setting-row action-row"
        disabled={!controlsReady && pending !== 'machine_name'}
        onclick={openNameModal}
      >
        <span class="meta">
          <strong>Machine name</strong>
          <span class="sub">{machineName}</span>
        </span>
        <span class="label view-tag">EDIT →</span>
      </button>

      <div class="setting-row control-row inline-row">
        <div class="meta">
          <strong>Appearance</strong>
          <span class="sub">Bright aluminum or dark obsidian</span>
        </div>
        <div
          class="seg-bar"
          role="group"
          aria-label="Appearance"
          {@attach swipeSelect(() => ({
            disabled: false,
            preview: (idx) => webThemePreview = idx,
            commit: (idx) => setWebDark(idx === 1),
          }))}
        >
          <button
            type="button"
            class="compact seg-key"
            aria-pressed={!displayWebDark}
            onclick={() => setWebDark(false)}
          >Bright</button>
          <button
            type="button"
            class="compact seg-key"
            aria-pressed={displayWebDark}
            onclick={() => setWebDark(true)}
          >Dark</button>
        </div>
      </div>
    {:else if cat === 1}
      <div class="setting-row">
        <div class="meta">
          <strong>{machine.wifi_ssid || (connected ? 'Connected' : 'Not connected')}</strong>
          <span class="sub">Connected Wi-Fi network · Manage on touchscreen</span>
        </div>
        <span class={['label', 'wifi-state', { live: !!machine.wifi_ssid || connected }]}>
          <i class={{ live: !!machine.wifi_ssid || connected }}></i>
          {machine.wifi_ssid || connected ? 'CONNECTED' : 'OFFLINE'}
        </span>
      </div>

      <button
        type="button"
        class="setting-row action-row"
        onclick={() => copyText('ip', machine.wifi_ip || hostname)}
      >
        <span class="meta">
          <strong>IPv4 address</strong>
          <span class="sub">Current printer network address · Click to copy</span>
        </span>
        <span class={['mono-val', { 'fw-online': copied === 'ip' }]}>
          {copied === 'ip' ? 'COPIED' : (machine.wifi_ip || hostname)}
        </span>
      </button>
    {:else if cat === 2}
      {#if machine.has_light}
        <div class="setting-row control-row">
          <div class="meta">
            <strong>Enclosure light</strong>
            <span class="sub">{displayBrightness != null ? `${displayBrightness}% brightness` : 'Unavailable'}</span>
          </div>
          <div
            class="light-bar"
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
              disabled={!showControls}
              onclick={() => send({ action: 'light', brightness: 0 })}
            >Off</button>
            {#each lightLevels as level}
              <button
                type="button"
                class={['compact', 'level-key', { accent: (displayBrightness ?? 0) >= level }]}
                aria-label={`${level}% brightness`}
                disabled={!showControls}
                onclick={() => send({ action: 'light', brightness: level })}
              ></button>
            {/each}
          </div>
        </div>
      {/if}

      <div class="setting-row control-row">
        <div class="meta">
          <strong>XY jog speed</strong>
          <span class="sub">Manual gantry feed rate in mm/s</span>
        </div>
        <div
          class="seg-bar wrap-bar"
          role="group"
          aria-label="XY jog speed"
          {@attach swipeSelect(() => ({
            disabled: !canAdjust,
            preview: (idx) => xyPreview = idx,
            commit: (idx) => {
              const speed = xySpeeds[idx]
              if (speed !== jogSpeed[0]) void send({ action: 'jog_speed', group: 0, speed })
            },
          }))}
        >
          {#each xySpeeds as speed}
            <button
              type="button"
              class="compact num-key"
              aria-pressed={displayXySpeed === speed}
              disabled={!showControls}
              onclick={() => send({ action: 'jog_speed', group: 0, speed })}
            >{speed}</button>
          {/each}
        </div>
      </div>

      <div class="setting-row control-row">
        <div class="meta">
          <strong>Z jog speed</strong>
          <span class="sub">Manual bed height feed rate in mm/s</span>
        </div>
        <div
          class="seg-bar"
          role="group"
          aria-label="Z jog speed"
          {@attach swipeSelect(() => ({
            disabled: !canAdjust,
            preview: (idx) => zPreview = idx,
            commit: (idx) => {
              const speed = zSpeeds[idx]
              if (speed !== jogSpeed[1]) void send({ action: 'jog_speed', group: 1, speed })
            },
          }))}
        >
          {#each zSpeeds as speed}
            <button
              type="button"
              class="compact num-key"
              aria-pressed={displayZSpeed === speed}
              disabled={!showControls}
              onclick={() => send({ action: 'jog_speed', group: 1, speed })}
            >{speed}</button>
          {/each}
        </div>
      </div>

      <button
        type="button"
        class="setting-row action-row"
        disabled={!connected || !machine.mesh_available}
        onclick={() => mesh = true}
      >
        <span class="meta">
          <strong>Bed mesh</strong>
          <span class="sub">{machine.mesh_available ? 'Inspect saved leveling grid' : 'No saved mesh available'}</span>
        </span>
        <span class="label view-tag">VIEW →</span>
      </button>
    {:else if cat === 3}
      <div class="setting-row control-row">
        <div class="meta">
          <strong>Idle timeout</strong>
          <span class="sub">Minutes without activity</span>
        </div>
        <div
          class="seg-bar wrap-bar"
          role="group"
          aria-label="Idle timeout"
          {@attach swipeSelect(() => ({
            disabled: !canAdjust,
            preview: (idx) => idlePreview = idx,
            commit: (idx) => {
              const minutes = idleOptions[idx]
              if (minutes !== idleMinutes) void send({ action: 'idle_timeout', minutes })
            },
          }))}
        >
          {#each idleOptions as minutes}
            <button
              type="button"
              class="compact num-key"
              aria-pressed={displayIdleMinutes === minutes}
              disabled={!controlsReady && pending !== 'idle_timeout'}
              onclick={() => send({ action: 'idle_timeout', minutes })}
            >{minutes === 0 ? 'Off' : minutes}</button>
          {/each}
        </div>
      </div>

      <button
        type="button"
        class="setting-row"
        role="switch"
        aria-checked={displayStandbyDefault}
        disabled={!controlsReady && pending !== 'standby_default'}
        onclick={() => send({ action: 'standby_default', enabled: !displayStandbyDefault })}
      >
        <span class="meta">
          <strong>Standby after printing</strong>
          <span class="sub">Default for new prints</span>
        </span>
        <span class="switch-pill" aria-hidden="true"></span>
      </button>

      {#if activePrint}
        <button
          type="button"
          class="setting-row"
          role="switch"
          aria-checked={displayAutoStandby}
          disabled={!controlsReady && pending !== 'auto_standby'}
          onclick={() => send({ action: 'auto_standby', enabled: !displayAutoStandby })}
        >
          <span class="meta">
            <strong>Auto standby (active print)</strong>
            <span class="sub">Override for current print</span>
          </span>
          <span class="switch-pill" aria-hidden="true"></span>
        </button>
      {/if}

      <div class="setting-row control-row">
        <div class="meta">
          <strong>Countdown</strong>
          <span class="sub">Before automatic standby</span>
        </div>
        <div
          class="seg-bar wrap-bar"
          role="group"
          aria-label="Standby countdown"
          {@attach swipeSelect(() => ({
            disabled: !canAdjust,
            preview: (idx) => delayPreview = idx,
            commit: (idx) => {
              const seconds = delayOptions[idx].seconds
              if (seconds !== standbyDelay) void send({ action: 'standby_delay', seconds })
            },
          }))}
        >
          {#each delayOptions as opt}
            <button
              type="button"
              class="compact seg-key"
              aria-pressed={displayStandbyDelay === opt.seconds}
              disabled={!controlsReady && pending !== 'standby_delay'}
              onclick={() => send({ action: 'standby_delay', seconds: opt.seconds })}
            >{opt.label}</button>
          {/each}
        </div>
      </div>

      {#if inStandby}
        <HoldKey
          variant="green"
          tag={machine.phase === 'waking' || pending === 'wake_now' ? 'WAKING…' : 'HOLD'}
          label="Wake now"
          sub="Restart controller and wake panel"
          disabled={!connected || machine.phase === 'waking' || !!pending}
          busy={machine.phase === 'waking' || pending === 'wake_now'}
          busyTag="WAKING…"
          onconfirm={() => send({ action: 'wake_now' })}
        />
      {:else}
        <HoldKey
          variant="dark"
          tag="HOLD"
          label="Standby now"
          sub={standbySub}
          disabled={!machine.can_standby_now || !connected}
          busy={pending === 'standby_now'}
          onconfirm={() => send({ action: 'standby_now' })}
        />
      {/if}
    {:else if cat === 4}
      <button
        type="button"
        class="setting-row"
        role="switch"
        aria-checked={displayStartupVideo}
        disabled={machine.startup_video == null || (!controlsReady && pending !== 'startup_video')}
        onclick={() => send({ action: 'startup_video', enabled: !displayStartupVideo })}
      >
        <span class="meta">
          <strong>Startup video</strong>
          <span class="sub">
            {machine.startup_video == null
              ? 'Available on Artisan Android hardware'
              : 'Play the Snapmaker animation and sound on the next boot'}
          </span>
        </span>
        <span class="switch-pill" aria-hidden="true"></span>
      </button>

      <div class="setting-row">
        <div class="meta">
          <strong>Panel build</strong>
          <span class="sub">Artifex Panel · TE Field · GLES 3</span>
        </div>
        <span class="mono-val">v{machine.panel_version}</span>
      </div>

      <div class="setting-row">
        <div class="meta">
          <strong>Controller firmware</strong>
          <span class="sub">{connected ? 'Online' : 'Offline'}</span>
        </div>
        <span class={['mono-val', { 'fw-online': connected && !!machine.firmware }]}>
          {machine.firmware || '—'}
        </span>
      </div>
    {:else}
      <button
        type="button"
        class="setting-row action-row"
        onclick={() => copyText('host', host)}
      >
        <span class="meta">
          <strong>Printer address</strong>
          <span class="sub">Select Klipper in your slicer · Click to copy</span>
        </span>
        <span class={['mono-val', { 'fw-online': copied === 'host' }]}>
          {copied === 'host' ? 'COPIED' : host}
        </span>
      </button>

      <button
        type="button"
        class="setting-row action-row"
        disabled={!connected}
        onclick={() => void copyApiKey()}
      >
        <span class="meta">
          <strong>API key</strong>
          <span class="sub">Paste into OrcaSlicer or Home Assistant · Click to copy</span>
        </span>
        <span class={['mono-val', { 'fw-online': copied === 'key' }]}>
          {copied === 'key' ? 'COPIED' : '•••• •••• ••••'}
        </span>
      </button>

      <div class="setting-row control-row">
        <div class="meta">
          <strong>Browser session</strong>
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
    {/if}
  </div>
</section>

{#if nameModal}
  <Modal title="Machine name" close={() => { if (!savingName) nameModal = false }} locked={savingName}>
    <form class="stack" onsubmit={submitName}>
      <div>
        <label for="machine-name-input">Printer name</label>
        <input
          id="machine-name-input"
          type="text"
          maxlength={32}
          bind:value={nameDraft}
          disabled={savingName}
          placeholder="Artisan A400"
          required
          {@attach (el) => { requestAnimationFrame(() => { el.focus(); el.select() }) }}
        />
      </div>
      <div class="row modal-actions">
        <button type="button" disabled={savingName} onclick={() => nameModal = false}>Cancel</button>
        <button type="submit" class="accent" disabled={savingName || !nameDraft.trim()}>
          {savingName ? 'Saving…' : 'Save'}
        </button>
      </div>
    </form>
  </Modal>
{/if}

{#if mesh}
  <Mesh {panel} close={() => mesh = false}/>
{/if}

<style>
  .settings-shell {
    display: grid;
    grid-template-columns: 300px 1fr;
    gap: 14px;
    align-items: start;
  }

  .cat-rail {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .cat-key {
    min-height: 76px;
    padding: 14px 18px;
    justify-content: space-between;
    text-align: left;
    width: 100%;
    gap: 12px;
  }

  .cat-meta {
    display: flex;
    flex-direction: column;
    gap: 3px;
    min-width: 0;
  }

  .cat-label {
    font-size: 18px;
    font-weight: 750;
    letter-spacing: -0.025em;
    line-height: 1.15;
  }

  .cat-sub {
    font-size: 13px;
    font-weight: 500;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .cat-key[aria-pressed=true] .cat-sub {
    color: var(--pressed-dim);
  }

  .cat-key[aria-pressed=true] .dot {
    background: var(--cat-dot);
  }

  .settings-pane {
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
    line-height: 1.15;
  }

  .sub {
    font-size: 14px;
    font-weight: 500;
    color: var(--dim);
  }

  .setting-row.action-row:not(:disabled) {
    cursor: pointer;
  }

  .seg-bar,
  .light-bar {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-shrink: 0;
    touch-action: pan-y;
    user-select: none;
  }

  .seg-key {
    min-width: 68px;
    padding: 8px 14px;
    white-space: nowrap;
  }

  .num-key {
    min-width: 52px;
    padding: 8px 12px;
    font-family: var(--mono);
    font-size: 14px;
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

  .wifi-state {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    color: var(--dim);
    white-space: nowrap;
    flex-shrink: 0;
  }

  .wifi-state.live {
    color: var(--green);
  }

  .mono-val {
    font: 700 15px/1.2 var(--mono);
    white-space: nowrap;
    flex-shrink: 0;
  }

  .fw-online {
    color: var(--green);
  }

  .forget-wrap {
    width: 210px;
    flex-shrink: 0;
  }

  .modal-actions {
    justify-content: flex-end;
  }

  @media (max-width: 820px) {
    .settings-shell {
      grid-template-columns: 1fr;
    }

    .cat-rail {
      display: grid;
      grid-template-columns: repeat(2, 1fr);
      gap: 8px;
    }

    .cat-key {
      min-height: 66px;
      padding: 12px 14px;
    }

    .control-row:not(.inline-row) {
      flex-direction: column;
      align-items: stretch;
    }

    .inline-row {
      gap: 12px;
    }

    .inline-row .seg-key {
      min-width: 60px;
      padding: 8px 12px;
      font-size: 14px;
    }

    .seg-bar,
    .light-bar {
      justify-content: flex-start;
    }

    .wrap-bar {
      flex-wrap: wrap;
    }

    .forget-wrap {
      width: 100%;
    }
  }
</style>
