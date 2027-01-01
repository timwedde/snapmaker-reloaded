<script lang="ts">
  import { displayName, duration, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import LiveZModal from './LiveZModal.svelte'
  import Printer from './Printer.svelte'
  import Temperatures from './Temperatures.svelte'
  import Thumbnail from './Thumbnail.svelte'

  let { panel, status, connected }: {
    panel: Panel; status: Status; connected: boolean
  } = $props()
  let busy = $state('')
  let issue = $state('')
  let zModal = $state(false)
  let standbyBusy = $state(false)
  let pendingAutoStandby = $state<boolean | null>(null)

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
  const phase: Record<string,string> = { paused: 'Paused', printing: 'Printing', complete:'Complete', cancelled:'Stopped', error:'Print failed' }
  const enabled = $derived(connected && !busy && !machine.busy)
  const canStandby = $derived(connected && !standbyBusy && machine.controls_ready && !machine.busy)
  const displayAutoStandby = $derived(pendingAutoStandby ?? machine.auto_standby)

  $effect(() => {
    if (pendingAutoStandby !== null && machine.auto_standby === pendingAutoStandby) {
      pendingAutoStandby = null
    }
  })

  async function command(action: string) {
    if (!enabled) return
    busy = action
    issue = ''
    try {
      await panel.request('/printer/print/' + action, 'POST')
    } catch (error) {
      issue = error instanceof Error ? error.message : 'Command failed'
    } finally { busy = '' }
  }

  async function toggleAutoStandby() {
    if (!canStandby) return
    const next = !displayAutoStandby
    pendingAutoStandby = next
    standbyBusy = true
    issue = ''
    try {
      await panel.request('/printer/controls', 'POST', { action: 'auto_standby', enabled: next })
    } catch (error) {
      pendingAutoStandby = null
      issue = error instanceof Error ? error.message : 'Command failed'
    } finally { standbyBusy = false }
  }
</script>

<div class="dashboard">
  <section class="monitor" aria-label="Print monitor">
    <div class="screen job">
      <div class="row spread">
        <span class="label row"><i class={{live:connected && !unavailable && !paused && job.state!=='error' && job.state!=='cancelled', paused:connected && !unavailable && paused, error:unavailable || job.state==='error' || job.state==='cancelled'}}></i>
          {unavailable ? status.webhooks.state : phase[job.state] || (machine.busy ? 'Busy' : 'Ready')}
        </span>
        {#if active}
          <button
            type="button"
            class={['standby-pill', { on: displayAutoStandby }]}
            aria-pressed={displayAutoStandby}
            disabled={!canStandby && !standbyBusy}
            onclick={toggleAutoStandby}
          >
            <span>Auto standby</span>
            <span class="pill-track" aria-hidden="true"></span>
          </button>
        {:else}
          <span class="label muted">{job.filename ? (machine.usb?'USB':'Local') : 'FDM'} · {job.filename ? (machine.whole_bed?'Whole bed':'Inner bed') : 'Dual nozzle'}</span>
        {/if}
      </div>
      <div class="oled-rule" aria-hidden="true"></div>
      <div class="job-info">
        <div class="model">
          {#if job.filename}<Thumbnail {panel} path={machine.usb?'':job.filename} size={66}/>
          {:else}<Printer/>{/if}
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
          {:else}
            <h2 class="idle">{unavailable ? status.webhooks.state_message : machine.busy ? 'Printer busy' : 'Ready to print'}</h2>
            <p>{unavailable || machine.busy ? 'Check the printer panel.' : 'Choose a file below or upload a G-code job.'}</p>
          {/if}
        </div>
      </div>
      {#if job.filename}
        <div class="oled-rule" aria-hidden="true"></div>
        <progress class={{paused}} value={progress} max="1" aria-label="Print progress"></progress>
        {#if active}
          <div class="label muted spread row">
            <span>{machine.usb ? 'USB' : 'Local'} · {machine.whole_bed ? 'Whole bed' : 'Inner bed'}</span>
            {#if !paused && finish}
              <span>Est. finish {finish.toLocaleString([], {weekday:'short',hour:'2-digit',minute:'2-digit'})}</span>
            {/if}
          </div>
        {/if}
      {/if}
    </div>
    {#if active}
      <div class="controls" role="group" aria-label="Print controls">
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
{#if issue || job.message}
  <div class="notice row spread" role="alert">{issue || job.message}
    {#if issue}<button class="square" aria-label="Dismiss error" onclick={() => issue=''}><Icon name="close"/></button>{/if}
  </div>
{/if}

{#if zModal && active}
  <LiveZModal {panel} {status} {connected} initialTool={tool} close={() => zModal = false}/>
{/if}

<style>
  .dashboard{display:grid;grid-template-columns:1.26fr 1fr;gap:18px}
  .monitor{display:flex;flex-direction:column;gap:12px}
  .job{flex:1;display:flex;flex-direction:column;gap:14px}
  .job-info{display:grid;grid-template-columns:42% 1fr;align-items:center;gap:5%;flex:1}
  .model{height:clamp(182px,18vw,235px);display:grid;place-items:center}
  .job-info .stack{gap:12px}
  h2:not(.idle){white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
  h2.idle{font-size:clamp(28px,3vw,42px);line-height:1.05;letter-spacing:-.05em;overflow:hidden;display:-webkit-box;line-clamp:3;-webkit-line-clamp:3;-webkit-box-orient:vertical}
  .job p{color:var(--oled-dim);font-size:16px;max-width:22ch}
  .percent{font:700 clamp(38px,5vw,66px)/1 var(--mono);letter-spacing:-.05em}
  small{font-size:.55em;margin-left:.15em}
  .times{display:flex;gap:24px}
  .times strong{display:block;font:700 16px var(--mono);margin-top:5px}

  .standby-pill{
    min-height:28px;padding:4px 9px;border-radius:8px;gap:7px;
    background:var(--oled-card);border:1px solid var(--oled-line);box-shadow:none;
    color:var(--oled-ink);font:700 11px/1 var(--mono);letter-spacing:.04em;text-transform:uppercase;
  }
  .standby-pill:hover:not(:disabled){border-color:var(--oled-dim);filter:none}
  .standby-pill:active:not(:disabled){transform:none;box-shadow:none}
  .standby-pill[aria-pressed=true]{
    background:var(--oled-card);color:var(--oled-ink);border-color:rgba(20,184,118,.55);
    box-shadow:none;transform:none;
  }
  .standby-pill:disabled{opacity:.5;background:var(--oled-card);color:var(--oled-dim);border-color:var(--oled-line);box-shadow:none}
  .pill-track{
    width:24px;height:13px;border-radius:999px;background:#2b303a;position:relative;
    transition:background 140ms var(--ease);flex:none;
  }
  .standby-pill.on .pill-track{background:var(--green)}
  .pill-track::after{
    content:"";position:absolute;top:2px;left:2px;width:9px;height:9px;border-radius:50%;
    background:#fff;transition:transform 140ms var(--ease);
  }
  .standby-pill.on .pill-track::after{transform:translateX(11px)}

  .controls{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:11px;align-items:stretch}
  .deck-key{min-height:92px;padding:12px 14px;display:flex;flex-direction:column;justify-content:space-between;align-items:flex-start;text-align:left;gap:10px}
  .deck-top{display:flex;align-items:center;justify-content:space-between;width:100%;gap:8px}
  .deck-tag{font-size:11px;letter-spacing:.06em;opacity:.78}
  .muted-dark{color:var(--dim);opacity:1}
  .deck-bottom{display:flex;flex-direction:column;gap:2px}
  .deck-label{font-size:19px;font-weight:750;letter-spacing:-.03em;line-height:1.08}
  .deck-sub{font-size:12px;font-weight:500;opacity:.72;line-height:1.2}
  .z-val{font-family:var(--mono);font-weight:700;opacity:.85}
  @media(max-width:850px){.dashboard{grid-template-columns:1fr}.model{height:190px}.job-info{grid-template-columns:38% 1fr}.percent{font-size:50px}}
  @media(max-width:520px){.job-info{grid-template-columns:34% 1fr;gap:4%}.model{height:155px}.times{gap:12px}.times strong{font-size:13px}.job p{font-size:14px}.percent{font-size:40px}.job-info h2:not(.idle){font-size:18px}.job-info .stack{gap:8px}.controls{gap:8px}.deck-key{min-height:84px;padding:10px 10px}.deck-label{font-size:16px}.deck-sub{font-size:11px}}
  @media(max-width:375px){.times{flex-wrap:wrap;gap:4px 10px}.job .label{font-size:10px}}
</style>
