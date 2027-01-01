<script lang="ts">
  import { displayName, duration, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import LiveZModal from './LiveZModal.svelte'
  import Printer from './Printer.svelte'
  import Temperatures from './Temperatures.svelte'
  import Thumbnail from './Thumbnail.svelte'
  import { notify } from './notifications.svelte'
  import { swipeSelect } from './swipe'

  let { panel, status, connected }: {
    panel: Panel; status: Status; connected: boolean
  } = $props()
  let busy = $state('')
  let zModal = $state(false)
  let printOptions = $state(false)
  let standbyBusy = $state(false)
  let pendingAutoStandby = $state<boolean | null>(null)
  let standbyPreview = $state<boolean | null>(null)
  let lastJobMessage = ''

  const machine = $derived(status.artisan)
  const job = $derived(status.print_stats)
  const active = $derived(['printing','paused'].includes(job.state))
  const paused = $derived(job.state==='paused')
  const tool = $derived(status.toolhead.extruder === 'extruder1' ? 1 : 0)
  const offset = $derived(machine.z_offsets[tool] ?? 0)
  const progress = $derived(Math.min(1, Math.max(0, status.virtual_sdcard.progress)))
  const remaining = $derived(machine.remaining_time ?? null)
  const finish = $derived(remaining != null ? new Date(Date.now() + remaining * 1000) : null)
  const unavailable = $derived(status.webhooks.state !== 'ready')
  const dual = $derived(status.extruder.target > 0 && status.extruder1.target > 0)
  const phaseTitles: Record<string,string> = {
    starting: 'Starting',
    heating: 'Heating',
    printing: 'Printing',
    pausing: 'Pausing',
    paused: 'Paused',
    resuming: 'Resuming',
    stopping: 'Stopping',
    complete: 'Print complete',
    stopped: 'Print stopped',
    failed: 'Print failed',
  }
  const jobPhase = $derived(
    unavailable ? status.webhooks.state
    : phaseTitles[machine.phase] || (job.state === 'complete' ? 'Print complete'
      : job.state === 'cancelled' ? 'Print stopped'
      : job.state === 'error' ? 'Print failed'
      : machine.busy ? 'Busy' : 'Ready')
  )
  const bedZone = $derived(machine.whole_bed ? 'Whole bed' : 'Inner bed')
  const statusTone = $derived<'green' | 'orange' | 'blue' | 'red'>(
    !connected || unavailable || job.state === 'error' || machine.phase === 'failed' ? 'red'
    : paused ? 'blue'
    : active || machine.busy || job.state === 'cancelled' || machine.phase === 'stopped' ? 'orange'
    : 'green'
  )
  const nozzleLabel = $derived(dual ? 'Dual nozzle' : tool === 0 ? 'Left nozzle' : 'Right nozzle')
  const enabled = $derived(connected && !busy && !machine.busy)
  const canStandby = $derived(connected && !standbyBusy && machine.controls_ready && !machine.busy)
  const committedAutoStandby = $derived(pendingAutoStandby ?? machine.auto_standby)
  const displayAutoStandby = $derived(standbyPreview ?? committedAutoStandby)

  $effect(() => {
    if (pendingAutoStandby !== null && machine.auto_standby === pendingAutoStandby) {
      pendingAutoStandby = null
    }
  })

  $effect(() => {
    if (!active) {
      printOptions = false
      standbyPreview = null
    }
  })

  $effect(() => {
    const msg = job.message || ''
    if (msg && msg !== lastJobMessage) notify(msg, 'error')
    lastJobMessage = msg
  })

  async function command(action: string) {
    if (!enabled) return
    busy = action
    try {
      await panel.request('/printer/print/' + action, 'POST')
    } catch (error) {
      notify(error instanceof Error ? error.message : 'Command failed')
    } finally { busy = '' }
  }

  async function setAutoStandby(next: boolean) {
    if (!canStandby || next === committedAutoStandby) return
    pendingAutoStandby = next
    standbyBusy = true
    try {
      await panel.request('/printer/controls', 'POST', { action: 'auto_standby', enabled: next })
    } catch (error) {
      pendingAutoStandby = null
      notify(error instanceof Error ? error.message : 'Command failed')
    } finally { standbyBusy = false }
  }
</script>

<div class="dashboard">
  <section class="monitor" aria-label="Print monitor">
    <div class="screen job">
      <div class="row spread job-top-bar">
        <span class={['label', 'row', 'status-badge', statusTone]}>
          <i class={{live: statusTone === 'green', paused: statusTone === 'blue', error: statusTone === 'red'}}></i>
          {active ? `${jobPhase} · ${bedZone}` : jobPhase}
        </span>
        <span class="label muted">{job.filename ? `${machine.usb ? 'USB' : 'Local'} · ${nozzleLabel}` : 'FDM · Dual nozzle'}</span>
      </div>
      <div class="job-info">
        <div class={['model', { interactive: active }]}>
          {#if active}
            <div class="preview-stage">
              <div class={['stage-pane', 'preview-pane', { visible: !printOptions }]}>
                <button
                  type="button"
                  class="preview-hit"
                  aria-label="Open print options"
                  tabindex={printOptions ? -1 : 0}
                  onclick={() => { printOptions = true; standbyPreview = null }}
                >
                  <Thumbnail {panel} path={machine.usb ? '' : job.filename} size={66}/>
                </button>
              </div>
              <div class={['stage-pane', 'options-pane', { visible: printOptions }]} aria-hidden={!printOptions}>
                <span class="label options-title">PRINT OPTIONS</span>
                <div class="option-card">
                  <div class="option-meta">
                    <strong>Auto standby</strong>
                    <span class="label muted">AFTER COOLDOWN</span>
                  </div>
                  <div
                    class={['rocker', { on: displayAutoStandby }]}
                    role="group"
                    aria-label="Auto standby"
                    {@attach swipeSelect(() => ({
                      disabled: !canStandby,
                      preview: (i) => { standbyPreview = i !== null ? i === 1 : null },
                      commit: (i) => { standbyPreview = null; void setAutoStandby(i === 1) },
                    }))}
                  >
                    <span class={['rocker-thumb', { on: displayAutoStandby }]} aria-hidden="true"></span>
                    <button
                      type="button"
                      class="rocker-half"
                      aria-pressed={!displayAutoStandby}
                      disabled={!canStandby && !standbyBusy}
                      tabindex={printOptions ? 0 : -1}
                      onclick={() => void setAutoStandby(false)}
                    >OFF</button>
                    <button
                      type="button"
                      class="rocker-half"
                      aria-pressed={displayAutoStandby}
                      disabled={!canStandby && !standbyBusy}
                      tabindex={printOptions ? 0 : -1}
                      onclick={() => void setAutoStandby(true)}
                    >ON</button>
                  </div>
                </div>
              </div>
              <button
                type="button"
                class={['options-toggle', { open: printOptions }]}
                aria-label={printOptions ? 'Close print options' : 'Open print options'}
                aria-expanded={printOptions}
                onclick={() => { printOptions = !printOptions; standbyPreview = null }}
              >
                <span class={['toggle-ico', 'sliders-ico', { shown: !printOptions }]} aria-hidden="true">
                  <Icon name="sliders" size={20}/>
                </span>
                <span class={['toggle-ico', 'close-ico', { shown: printOptions }]} aria-hidden="true">
                  <Icon name="close" size={20}/>
                </span>
                <span class={['toggle-dot', { shown: committedAutoStandby && !printOptions }]} aria-hidden="true"></span>
              </button>
            </div>
          {:else if job.filename}
            <Thumbnail {panel} path={machine.usb?'':job.filename} size={66}/>
          {:else}
            <Printer/>
          {/if}
        </div>
        <div class="stack">
          {#if job.filename}
            <h2 title={displayName(job.filename)}>{displayName(job.filename)}</h2>
            <strong class="percent">{Math.floor(progress*100)}<small>%</small></strong>
            <div class="times">
              <div><span class="label muted">Elapsed</span><strong>{duration(job.print_duration)}</strong></div>
              {#if active}
                <div><span class="label muted">Remaining</span><strong>{duration(remaining)}</strong></div>
              {/if}
            </div>
            {#if active && committedAutoStandby}
              <button
                type="button"
                class="disarm-badge"
                disabled={!canStandby && !standbyBusy}
                onclick={() => void setAutoStandby(false)}
              >
                <Icon name="power" size={16}/>
                <span class="disarm-text">Standby after cooldown</span>
                <span class="disarm-sep" aria-hidden="true"></span>
                <Icon name="close" size={14}/>
              </button>
            {/if}
          {:else}
            <h2 class="idle">{unavailable ? status.webhooks.state_message : machine.busy ? 'Printer busy' : 'Ready to print'}</h2>
            <p>{unavailable || machine.busy ? 'Check the printer panel.' : 'Choose a file below or upload a G-code job.'}</p>
          {/if}
        </div>
      </div>
      {#if job.filename}
        <div class="oled-rule" aria-hidden="true"></div>
        <progress class={{paused}} value={progress} max="1" aria-label="Print progress"></progress>
        {#if active && !paused && finish}
          <div class="label muted spread row">
            <span>Estimated finish</span>
            <span>{finish.toLocaleString([], {weekday:'short',hour:'2-digit',minute:'2-digit'})}</span>
          </div>
        {/if}
      {/if}
    </div>
    {#if active}
      <div class="controls" role="group" aria-label="Print controls">
        <button class="deck-key" disabled={!connected || unavailable} onclick={() => zModal = true}>
          <span class="deck-top">
            <span class="dot" style:background="var(--blue)" aria-hidden="true"></span>
            <span class="label deck-tag muted-dark">LIVE Z</span>
          </span>
          <span class="deck-bottom">
            <strong class="deck-label">Z offset</strong>
            <span class="deck-sub z-val">{offset >= 0 ? '+' : ''}{offset.toFixed(2)} mm</span>
          </span>
        </button>
        {#if paused}
          <button class="dark deck-key" disabled={!enabled || unavailable} onclick={() => command('resume')}>
            <span class="deck-top">
              <span class="dot" style:background="var(--blue)" aria-hidden="true"></span>
              <span class="label deck-tag">{busy==='resume'?'RESUMING':'PAUSED'}</span>
            </span>
            <span class="deck-bottom">
              <strong class="deck-label">{busy==='resume'?'Resuming…':'Resume'}</strong>
              <span class="deck-sub">Continue print</span>
            </span>
          </button>
        {:else}
          <HoldKey
            variant="dark"
            tag="HOLD"
            label="Pause"
            sub="Pause print"
            busy={busy==='pause'}
            busyTag="PAUSING…"
            disabled={!enabled || unavailable}
            onconfirm={() => command('pause')}
          />
        {/if}
        <HoldKey
          variant="stop"
          tag="HOLD"
          label="Stop"
          sub="Cancel print"
          busy={busy==='cancel'}
          busyTag="STOPPING…"
          disabled={!enabled}
          onconfirm={() => command('cancel')}
        />
      </div>
    {/if}
  </section>
  <Temperatures {panel} {status} {connected}/>
</div>

{#if zModal && active}
  <LiveZModal {panel} {status} {connected} initialTool={tool} close={() => zModal = false}/>
{/if}

<style>
  .dashboard{display:grid;grid-template-columns:1.26fr 1fr;gap:18px}
  .monitor{display:flex;flex-direction:column;gap:12px}
  .job{flex:1;display:flex;flex-direction:column;gap:14px}
  .job-top-bar{min-height:20px}
  .status-badge{gap:8px}
  .status-badge.green{color:var(--green)}
  .status-badge.orange{color:var(--orange)}
  .status-badge.blue{color:var(--blue)}
  .status-badge.red{color:var(--red)}
  .job-info{display:grid;grid-template-columns:46% 1fr;align-items:center;gap:4%;flex:1}
  .model{height:clamp(192px,19vw,240px);display:grid;place-items:center;position:relative}
  .job-info .stack{gap:12px}
  h2:not(.idle){white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
  h2.idle{font-size:clamp(28px,3vw,42px);line-height:1.05;letter-spacing:-.05em;overflow:hidden;display:-webkit-box;line-clamp:3;-webkit-line-clamp:3;-webkit-box-orient:vertical}
  .job p{color:var(--oled-dim);font-size:16px;max-width:22ch}
  .percent{font:700 clamp(38px,5vw,66px)/1 var(--mono);letter-spacing:-.05em}
  small{font-size:.55em;margin-left:.15em}
  .times{display:flex;gap:24px}
  .times strong{display:block;font:700 16px var(--mono);margin-top:5px}

  /* Rune Print Options glide drawer inside preview slot */
  .preview-stage{position:relative;width:100%;height:100%;overflow:hidden}
  .stage-pane{
    position:absolute;inset:0;
    transition:transform 210ms var(--ease-glide),opacity 210ms ease;
    pointer-events:none;opacity:0;
  }
  .preview-pane{transform:translateY(-18px);display:grid;place-items:center}
  .options-pane{
    transform:translateY(24px);display:flex;flex-direction:column;gap:12px;
    padding-bottom:52px;container-type:inline-size;
  }
  .stage-pane.visible{transform:translateY(0);opacity:1;pointer-events:auto}
  .preview-hit{
    width:100%;height:100%;min-height:0;padding:0;
    background:transparent;border:0;box-shadow:none;border-radius:12px;
    display:grid;place-items:center;
  }
  .preview-hit:hover,.preview-hit:active{background:transparent;box-shadow:none;transform:none;filter:none}

  .options-title{color:var(--oled-ink);font-size:13px;letter-spacing:.05em}
  .option-card{
    background:var(--oled-card);border-radius:14px;padding:12px 13px;
    display:flex;flex-direction:row;align-items:center;justify-content:space-between;gap:10px;
  }
  .option-meta{display:flex;flex-direction:column;gap:4px;min-width:0}
  .option-meta strong{font-size:16px;font-weight:750;color:var(--oled-ink);line-height:1.12;white-space:nowrap}
  .option-meta .label{font-size:10px;font-weight:600;white-space:nowrap}

  /* Rune OFF/ON spring rocker switch */
  .rocker{
    position:relative;display:grid;grid-template-columns:1fr 1fr;
    width:96px;height:46px;flex:none;padding:3px;border-radius:10px;background:#0b0c0e;
    touch-action:none;user-select:none;
  }
  .rocker-thumb{
    position:absolute;top:3px;left:3px;width:calc(50% - 3px);height:calc(100% - 6px);
    border-radius:7px;background:#f3f2ed;
    transition:transform 210ms var(--ease-snap),background-color 180ms var(--ease-glide);
    pointer-events:none;
  }
  .rocker-thumb.on{transform:translateX(100%);background:var(--orange)}
  .rocker-half{
    position:relative;z-index:1;min-height:0;height:100%;padding:0;
    background:transparent;border:0;box-shadow:none;border-radius:7px;
    font:700 13px/1 var(--mono);letter-spacing:.04em;color:#a5a9b0;
  }
  .rocker-half:hover:not(:disabled),.rocker-half:active:not(:disabled){background:transparent;box-shadow:none;transform:none;filter:none}
  .rocker-half:disabled{background:transparent;border:0;box-shadow:none;opacity:.5}
  .rocker-half[aria-pressed=true]{background:transparent;border:0;box-shadow:none;transform:none;color:#141518}
  .rocker.on .rocker-half[aria-pressed=true]{color:#fff}
  .rocker-half:focus:not(:focus-visible){outline:none}
  .rocker-half:focus-visible{outline:2px solid var(--oled-ink);outline-offset:-2px}
  @container (max-width: 215px){
    .option-card{flex-direction:column;align-items:stretch}
    .rocker{width:100%;height:42px}
  }

  /* Corner sliders/close toggle matching Rune options::preview */
  .options-toggle{
    position:absolute;left:0;bottom:0;z-index:2;
    width:44px;height:44px;min-height:44px;padding:0;border-radius:11px;
    background:#212327;border:0;box-shadow:none;color:#d0d2d7;
  }
  .options-toggle:hover{background:#2b2e34;filter:none}
  .options-toggle:active{transform:none;box-shadow:none;background:#2f333a}
  .toggle-ico{
    position:absolute;inset:0;display:grid;place-items:center;
    opacity:0;transition:transform 210ms var(--ease-glide),opacity 210ms var(--ease-glide);
  }
  .sliders-ico{transform:rotate(60deg)}
  .close-ico{transform:rotate(-60deg)}
  .toggle-ico.shown{transform:rotate(0deg);opacity:1}
  .toggle-dot{
    position:absolute;top:6px;right:6px;width:7px;height:7px;border-radius:50%;
    background:var(--orange);opacity:0;transition:opacity 210ms var(--ease-glide);
  }
  .toggle-dot.shown{opacity:1}

  /* Rune disarm badge (options::badge) */
  .disarm-badge{
    align-self:flex-start;min-height:36px;padding:7px 12px;border-radius:10px;gap:8px;
    background:#2a1b13;border:0;box-shadow:none;color:#ff854e;
    font:700 12px/1 var(--mono);letter-spacing:.02em;
    animation:badge-pop 180ms var(--ease-pop) both;
  }
  .disarm-badge:hover:not(:disabled){background:#362218;filter:none}
  .disarm-badge:active:not(:disabled){transform:none;box-shadow:none}
  .disarm-badge:disabled{background:#2a1b13;color:#ff854e;opacity:.55;box-shadow:none}
  .disarm-badge :global(svg:first-child){color:var(--orange)}
  .disarm-sep{width:1px;height:16px;background:#794329;flex:none}
  @keyframes badge-pop{from{opacity:0;transform:scale(.82)}to{opacity:1;transform:scale(1)}}

  .controls{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:11px;align-items:stretch}
  .deck-key{min-height:92px;padding:12px 14px;display:flex;flex-direction:column;justify-content:space-between;align-items:flex-start;text-align:left;gap:10px}
  .deck-top{display:flex;align-items:center;justify-content:space-between;width:100%;gap:8px}
  .deck-tag{font-size:11px;letter-spacing:.06em;opacity:.78}
  .muted-dark{color:var(--dim);opacity:1}
  .deck-bottom{display:flex;flex-direction:column;gap:2px}
  .deck-label{font-size:19px;font-weight:750;letter-spacing:-.03em;line-height:1.08}
  .deck-sub{font-size:12px;font-weight:500;opacity:.72;line-height:1.2}
  .z-val{font-family:var(--mono);font-weight:700;opacity:.85}
  @media(max-width:850px){.dashboard{grid-template-columns:1fr}.model{height:196px}.job-info{grid-template-columns:42% 1fr}.percent{font-size:50px}}
  @media(max-width:520px){.job-info{grid-template-columns:40% 1fr;gap:4%}.model{height:175px}.times{gap:12px}.times strong{font-size:13px}.job p{font-size:14px}.percent{font-size:40px}.job-info h2:not(.idle){font-size:18px}.job-info .stack{gap:8px}.controls{gap:8px}.deck-key{min-height:84px;padding:10px 10px}.deck-label{font-size:16px}.deck-sub{font-size:11px}.disarm-text{display:none}}
  @media(max-width:375px){.times{flex-wrap:wrap;gap:4px 10px}.job .label{font-size:10px}}
</style>
