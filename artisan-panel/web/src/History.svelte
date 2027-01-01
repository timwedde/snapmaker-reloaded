<script lang="ts">
  import { untrack } from 'svelte'
  import { displayName, duration, type Details, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'
  import Thumbnail from './Thumbnail.svelte'
  import { notify } from './notifications.svelte'

  const outcomes = {
    in_progress:'In progress', completed:'Completed', cancelled:'Stopped',
    interrupted:'Interrupted', error:'Failed'
  }
  type Job = {
    job_id: string
    filename: string
    usb: boolean
    status: keyof typeof outcomes
    start_time: number
    print_duration: number
    metadata: Pick<Details,'estimated_time'|'filament_weight_total'|'filament_type'>
    can_reprint: boolean
  }
  type Listing = {count:number; jobs:Job[]}

  let { panel, status, connected, dashboard }: {
    panel: Panel; status: Status; connected: boolean; dashboard: () => void
  } = $props()
  const limit = 15
  const printState = $derived(status.print_stats.state)
  const filesRev = $derived(status.artisan.files_revision ?? 0)
  const ready = $derived(connected && status.artisan.controls_ready && status.artisan.phase === 'idle')
  let results = $state.raw<Listing>()
  let selected = $state.raw<Job>()
  let start = $state(0)
  let loading = $state(false)
  let starting = $state(false)
  let error = $state('')
  let generation = 0

  $effect(() => {
    printState
    filesRev
    selected = undefined
    if (connected) untrack(() => void read(start))
  })

  function onFocus() {
    if (connected && !loading && !selected && document.visibilityState === 'visible') {
      void read(start)
    }
  }

  async function read(offset: number) {
    const n = ++generation
    loading = true
    error = ''
    try {
      const data = await panel.request<Listing>('/server/history/list?start=' + offset + '&limit=' + limit)
      if (n === generation) {
        results = data
        start = offset
      }
    } catch (e) {
      if (n === generation) notify(e instanceof Error ? e.message : 'Cannot read print history.')
    } finally { if (n === generation) loading = false }
  }

  async function reprint() {
    if (!selected || !ready || starting) return
    starting = true
    try {
      await panel.request('/server/history/reprint', 'POST', {job_id:selected.job_id})
      dashboard()
    } catch (e) {
      error = e instanceof Error ? e.message : 'Reprint failed.'
    } finally { starting = false }
  }
</script>

<svelte:window onfocus={onFocus} onvisibilitychange={onFocus}/>

<section class="stack" aria-label="Print history">
  <div class="row spread">
    <h2>Print history</h2>
  </div>
  {#if results?.count}
    {#if ['complete','cancelled','error'].includes(printState)}
      <p class="guidance">Clear the bed and dismiss the print result on the touchscreen before reprinting.</p>
    {/if}
    <div class="list" aria-busy={loading}>
      {#each results.jobs as job (job.job_id)}
        <article>
          <div class="row file">
            <div class="preview">
              {#if job.can_reprint}
                <Thumbnail {panel} path={job.filename} size={29}/>
              {:else}<Icon name="layers" size={27}/>{/if}
            </div>
            <div>
              <h3 title={displayName(job.filename)}>{displayName(job.filename)}</h3>
              <span class="date meta-line">
                <strong class={['inline-outcome', job.status]}>
                  <span class="status-led" aria-hidden="true"></span>{outcomes[job.status]}
                </strong>
                <span class="inline-sep" aria-hidden="true">·</span>
                <span>{new Date(job.start_time*1000).toLocaleString([], {month:'short',day:'numeric',year:'numeric',hour:'2-digit',minute:'2-digit'})} · {job.usb?'USB':'Local'}</span>
              </span>
            </div>
          </div>
          <strong class={['outcome',job.status]}>
            <span class="status-led" aria-hidden="true"></span>{outcomes[job.status]}
          </strong>
          <dl>
            <div><dt>Actual</dt><dd>{duration(job.status==='in_progress' ? status.print_stats.print_duration : job.print_duration)}</dd></div>
            <div><dt>Estimate</dt><dd>{duration(job.metadata.estimated_time)}</dd></div>
            <div>
              <dt>Filament est.</dt>
              <dd class="filament-val">
                <span>{job.metadata.filament_weight_total != null ? job.metadata.filament_weight_total.toFixed(1)+' g' : '—'}</span>
                {#if job.metadata.filament_type}<span class="mat">{job.metadata.filament_type}</span>{/if}
              </dd>
            </div>
          </dl>
          <div class="action">
            {#if job.can_reprint}
              <button
                class="compact reprint-btn"
                aria-label="Reprint"
                title="Reprint"
                disabled={!ready || loading}
                onclick={() => {error='';selected=job}}
              >
                <Icon name="refresh" size={16}/>
                <span class="reprint-lbl">Reprint</span>
              </button>
            {:else if job.status !== 'in_progress'}
              <span class="date unavail">{job.usb ? 'USB on printer' : 'File unavailable'}</span>
            {/if}
          </div>
        </article>
      {/each}
    </div>
    {#if results.count > limit}
      <div class="row spread">
        <button disabled={loading || !connected || !start} onclick={() => read(start-limit)}>Previous</button>
        <span class="label">{start+1}–{start+results.jobs.length} of {results.count}</span>
        <button disabled={loading || !connected || start+limit>=results.count} onclick={() => read(start+limit)}>Next</button>
      </div>
    {/if}
  {:else if !error}
    <div class="screen empty">{loading ? 'Reading history…' : 'No print jobs yet.'}</div>
  {/if}
</section>
{#if selected}
  <Modal title="Reprint file?" locked={starting} close={() => {selected=undefined;error=''}}>
    <strong class="name">{displayName(selected.filename)}</strong>
    <p>Make sure the bed is clear and the correct filament is loaded. Heating will start automatically.</p>
    {#if error}<p class="notice" role="alert">{error}</p>{/if}
    <HoldKey
      variant="orange"
      tag="HOLD TO PRINT"
      label="Print again"
      disabled={!ready || starting}
      busy={starting}
      busyTag="STARTING…"
      onconfirm={reprint}
    />
  </Modal>
{/if}

<style>
  .guidance{color:var(--ink);font-weight:600}
  .empty{text-align:center;padding:64px 14px}
  .list{border-radius:16px;background:var(--key);border:1.5px solid var(--key-border);box-shadow:0 4px 0 var(--key-edge),inset 0 1.5px 0 var(--key-hi)}
  article{display:grid;grid-template-columns: minmax(0,1.3fr) 116px minmax(275px,1fr) 124px;gap:16px;padding:18px;align-items:center}
  article+article{border-top:1px solid var(--seam)}
  h3{margin:0 0 4px;font-size:18px;line-height:1.13;letter-spacing:-.03em;overflow-wrap:anywhere}
  .date,dt{font-size:14px;color:var(--dim);overflow-wrap:anywhere}
  .name{overflow-wrap:anywhere}
  dl{display:grid;grid-template-columns:repeat(3,1fr);margin:0;gap:8px;align-self:start;padding-top:6px}
  dd{margin:4px 0 0;font:700 15px var(--mono);letter-spacing:-.045em}
  .filament-val{display:flex;align-items:baseline;gap:5px;flex-wrap:wrap}
  .mat{font:600 12px/1 var(--sans);color:var(--dim);letter-spacing:0}
  .preview{width:80px;height:66px;background:var(--tile-thumb);border-radius:10px;padding:5px;flex-shrink:0;display:grid;place-items:center;color:var(--orange)}
  .action{text-align:center}
  .action button{width:100%;padding-inline:10px}
  .outcome,.inline-outcome{display:inline-flex;align-items:center;gap:6px;font-size:14px;color:#b83407}
  .inline-outcome,.inline-sep{display:none}
  .status-led{width:7px;height:7px;border-radius:50%;background:currentColor;flex:none}
  .completed{color:#0a7d50}
  .error,.interrupted{color:var(--red)}
  .error .status-led,.interrupted .status-led{border-radius:2px}
  .in_progress{color:#1158b8}
  @media(max-width:950px){
    article{grid-template-columns:1fr 132px}
    .outcome{justify-content:center}
    dl{padding:0}
  }
  @media(max-width:540px){
    article{grid-template-columns:minmax(0,1fr) auto;gap:8px 10px;padding:11px 12px;align-items:start}
    .file{grid-row:1;grid-column:1;gap:10px}
    .action{grid-row:1;grid-column:2;text-align:right;align-self:start}
    .reprint-btn{width:38px;height:38px;min-height:38px;padding:0;border-radius:10px}
    .reprint-lbl{display:none}
    .unavail{display:block;font-size:11px;line-height:1.2;text-align:right}
    .outcome{display:none}
    .meta-line{display:flex;align-items:center;flex-wrap:wrap;gap:0 5px}
    .inline-outcome{display:inline-flex;font-size:12px;gap:5px}
    .inline-sep{display:inline}
    dl{grid-column:span 2;gap:6px}
    .preview{width:48px;height:40px;border-radius:8px;padding:4px}
    h3{font-size:15px;margin:0 0 2px}
    .date,dt{font-size:12px}
    dd{margin-top:2px;font-size:13px}
    .mat{font-size:11px}
  }
</style>
