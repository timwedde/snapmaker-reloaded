<script lang="ts">
  import { displayName, duration, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Printer from './Printer.svelte'
  import Temperatures from './Temperatures.svelte'
  import Thumbnail from './Thumbnail.svelte'

  let { panel, status, connected, tune, openFilament }: {
    panel: Panel; status: Status; connected: boolean; tune: () => void; openFilament?: () => void
  } = $props()
  let busy = $state('')
  let issue = $state('')
  const job = $derived(status.print_stats)
  const active = $derived(['printing','paused'].includes(job.state))
  const paused = $derived(job.state==='paused')
  const progress = $derived(Math.min(1, Math.max(0, status.virtual_sdcard.progress)))
  const total = $derived(status.artisan.estimated_time || (progress > .01 ? job.print_duration/progress : null))
  const remaining = $derived(total ? Math.max(0, total - job.print_duration) : null)
  const finish = $derived(remaining ? new Date(Date.now()+remaining*1000) : null)
  const unavailable = $derived(status.webhooks.state !== 'ready')
  const phase: Record<string,string> = { paused: 'Paused', printing: 'Printing', complete:'Complete', cancelled:'Stopped', error:'Print failed' }
  const enabled = $derived(connected && !busy && !status.artisan.busy)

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
</script>

<div class="dashboard">
  <section class="monitor" aria-label="Print monitor">
    <div class="screen job">
      <div class="row spread">
        <span class="label row"><i class={{live:connected && !unavailable && !paused && job.state!=='error' && job.state!=='cancelled', paused:connected && !unavailable && paused, error:unavailable || job.state==='error' || job.state==='cancelled'}}></i>
          {unavailable ? status.webhooks.state : phase[job.state] || (status.artisan.busy ? 'Busy' : 'Ready')}
        </span>
        <span class="label muted">{job.filename ? (status.artisan.usb?'USB':'Local') : 'FDM'} · {job.filename ? (status.artisan.whole_bed?'Whole bed':'Inner bed') : 'Dual nozzle'}</span>
      </div>
      <div class="oled-rule" aria-hidden="true"></div>
      <div class="job-info">
        <div class="model">
          {#if job.filename}<Thumbnail {panel} path={status.artisan.usb?'':job.filename} size={66}/>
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
            <h2 class="idle">{unavailable ? status.webhooks.state_message : status.artisan.busy ? 'Printer busy' : 'Ready to print'}</h2>
            <p>{unavailable || status.artisan.busy ? 'Check the printer panel.' : 'Choose a file below or upload a G-code job.'}</p>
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
        <button class="dark deck-key" disabled={!enabled || unavailable} onclick={() => command(paused?'resume':'pause')}>
          <span class="deck-top">
            <span class="dot" style:background={paused ? 'var(--blue)' : 'var(--orange)'} aria-hidden="true"></span>
            <span class="label deck-tag">{busy==='pause'?'PAUSING':busy==='resume'?'RESUMING':paused?'PAUSED':'LIVE'}</span>
          </span>
          <span class="deck-bottom">
            <strong class="deck-label">{busy==='pause'?'Pausing…':busy==='resume'?'Resuming…':paused?'Resume':'Pause'}</strong>
            <span class="deck-sub">{paused?'Continue print':'Hold job'}</span>
          </span>
        </button>
        <button class="deck-key" onclick={tune}>
          <span class="deck-top">
            <span class="label deck-tag muted-dark">CALIBRATE</span>
          </span>
          <span class="deck-bottom">
            <strong class="deck-label">Tune</strong>
            <span class="deck-sub">Live Z &amp; move</span>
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

<style>
  .dashboard{display:grid;grid-template-columns:1.26fr 1fr;gap:18px}
  .monitor{display:flex;flex-direction:column;gap:12px}
  .job{flex:1;display:flex;flex-direction:column;gap:14px}
  .job-info{display:grid;grid-template-columns:42% 1fr;align-items:center;gap:5%;flex:1}
  .model{height:clamp(182px,18vw,235px);display:grid;place-items:center}
  .job-info .stack{gap:12px}
  h2{overflow:hidden;display:-webkit-box;line-clamp:2;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow-wrap:anywhere}
  h2.idle{font-size:clamp(28px,3vw,42px);line-height:1.05;letter-spacing:-.05em;line-clamp:3;-webkit-line-clamp:3}
  .job p{color:var(--oled-dim);font-size:16px;max-width:22ch}
  .percent{font:700 clamp(38px,5vw,66px)/1 var(--mono);letter-spacing:-.05em}
  small{font-size:.55em;margin-left:.15em}
  .times{display:flex;gap:24px}
  .times strong{display:block;font:700 16px var(--mono);margin-top:5px}
  .controls{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:11px;align-items:stretch}
  .deck-key{min-height:92px;padding:12px 14px;display:flex;flex-direction:column;justify-content:space-between;align-items:flex-start;text-align:left;gap:10px}
  .deck-top{display:flex;align-items:center;justify-content:space-between;width:100%;gap:8px}
  .deck-tag{font-size:11px;letter-spacing:.06em;opacity:.78}
  .muted-dark{color:var(--dim);opacity:1}
  .deck-bottom{display:flex;flex-direction:column;gap:2px}
  .deck-label{font-size:19px;font-weight:750;letter-spacing:-.03em;line-height:1.08}
  .deck-sub{font-size:12px;font-weight:500;opacity:.72;line-height:1.2}
  @media(max-width:850px){.dashboard{grid-template-columns:1fr}.model{height:190px}.job-info{grid-template-columns:38% 1fr}.percent{font-size:50px}}
  @media(max-width:520px){.job-info{grid-template-columns:34% 1fr;gap:4%}.model{height:155px}.times{gap:12px}.times strong{font-size:13px}.job p{font-size:14px}.percent{font-size:40px}.job-info h2:not(.idle){font-size:18px}.job-info .stack{gap:8px}.controls{gap:8px}.deck-key{min-height:84px;padding:10px 10px}.deck-label{font-size:16px}.deck-sub{font-size:11px}}
  @media(max-width:375px){.times{flex-wrap:wrap;gap:4px 10px}.job .label{font-size:10px}}
</style>
