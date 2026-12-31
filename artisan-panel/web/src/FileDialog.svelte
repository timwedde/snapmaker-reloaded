<script lang="ts">
  import { onMount } from 'svelte'
  import { bytes, duration, type Details, type Entry, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'
  import Thumbnail from './Thumbnail.svelte'

  let { panel, status, connected, entry, file, close, updated }: {
    panel: Panel; status: Status; connected: boolean; entry: Entry; file: string
    close: () => void; updated: (message: string) => void
  } = $props()
  let mode = $state<'details'|'rename'>('details')
  let meta = $state.raw<Details>()
  let error = $state('')
  let busy = $state<''|'print'|'delete'|'rename'>('')
  let name = $state('')
  const extension = $derived(entry.filename.slice(entry.filename.lastIndexOf('.')))
  const filename = $derived(name.trim() + extension)
  const job = $derived(status.print_stats)
  const activeFile = $derived(['printing','paused'].includes(job.state) && job.filename===file && !status.artisan.usb)
  const idle = $derived(job.state==='standby' && !status.artisan.busy && status.webhooks.state==='ready')
  const disabled = $derived(!connected || activeFile || !!busy)
  const canPrint = $derived(!disabled && idle && !!meta)

  onMount(() => {
    panel.request<Details>('/server/files/metadata?filename=' + encodeURIComponent(file))
      .then(data => meta=data)
      .catch(e => error=e.message)
  })

  async function startPrint() {
    if (!canPrint) return
    error = ''
    busy = 'print'
    try {
      await panel.request('/printer/print/start', 'POST', { filename: file })
      close()
      window.scrollTo({top:0})
    } catch (e) {
      error = e instanceof Error ? e.message : 'Request failed'
    } finally { busy = '' }
  }

  async function remove() {
    if (!connected || !!busy || activeFile) return
    error = ''
    busy = 'delete'
    try {
      await panel.request('/server/files/gcodes/' + file.split('/').map(encodeURIComponent).join('/'), 'DELETE')
      updated('Deleted '+entry.filename)
    } catch (e) {
      error = e instanceof Error ? e.message : 'Request failed'
    } finally { busy = '' }
  }

  async function rename() {
    if (disabled || !name.trim() || /[\\/]/.test(name)) return
    error = ''
    busy = 'rename'
    try {
      const dest = file.slice(0,-entry.filename.length) + filename
      await panel.request('/server/files/move', 'POST', {source:'gcodes/'+file, dest:'gcodes/'+dest})
      updated('Renamed to '+filename)
    } catch (e) {
      error = e instanceof Error ? e.message : 'Request failed'
    } finally { busy = '' }
  }
</script>

<Modal title={mode==='rename' ? 'Rename file' : 'File details'} {close} locked={!!busy}>
  {#if mode==='details'}
    <div class="screen preview"><Thumbnail {panel} path={file} size={64}/></div>
  {/if}
  <strong class="name">{entry.filename}</strong>
  {#if mode==='details'}
    {#if meta}
      <div class="oled-rule" aria-hidden="true"></div>
      <dl>
        <div><dt>Duration</dt><dd>{duration(meta.estimated_time)}</dd></div>
        <div><dt>Filament</dt><dd>{meta.filament_type || '—'}{meta.filament_weight_total ? ' · '+Math.round(meta.filament_weight_total)+' g' : ''}</dd></div>
        <div><dt>Layers</dt><dd>{meta.layer_count || '—'}</dd></div>
        <div><dt>File size</dt><dd>{bytes(meta.size)}</dd></div>
        <div><dt>Nozzle</dt><dd>{meta.nozzle_temperature ? meta.nozzle_temperature+' °C' : '—'}</dd></div>
        <div><dt>Bed</dt><dd>{meta.bed_temperature ? meta.bed_temperature+' °C' : '—'}</dd></div>
      </dl>
    {:else if !error}<p>Reading file…</p>{/if}
    {#if !idle}<p>{activeFile?'This file is printing.':'Printing requires an idle printer.'}</p>{/if}
    <div class="actions">
      <HoldKey
        variant="orange"
        tag="HOLD TO PRINT"
        label="Print"
        sub={status.artisan.whole_bed ? 'Auto bed zone' : 'Start job'}
        disabled={!canPrint}
        busy={busy==='print'}
        busyTag="STARTING…"
        onconfirm={startPrint}
      />
      <div class="row secondary">
        <button class="compact rename" disabled={disabled}
          onclick={() => {name=entry.filename.slice(0,-extension.length);mode='rename';error=''}}>
          <Icon name="edit"/>Rename
        </button>
        <HoldKey
          compact
          variant="stop"
          tag="HOLD TO DELETE"
          label="Delete file"
          disabled={!connected || !!busy || activeFile}
          busy={busy==='delete'}
          busyTag="DELETING…"
          onconfirm={remove}
        />
      </div>
    </div>
  {:else}
    <form class="stack" onsubmit={e => {e.preventDefault(); void rename()}}>
      <div>
        <label for="name">New name</label>
        <div class="row"><input id="name" required bind:value={name} disabled={disabled}/><span>{extension}</span></div>
      </div>
      <div class="row">
        <button type="button" disabled={!!busy} onclick={() => {mode='details';error=''}}>Cancel</button>
        <button class="dark save" disabled={disabled || !name.trim() || /[\\/]/.test(name) || filename===entry.filename}>
          {busy==='rename' ? 'Saving…' : 'Save name'}
        </button>
      </div>
    </form>
  {/if}
  {#if !connected || error}<p class="notice" role="alert">{connected ? error : 'Printer disconnected'}</p>{/if}
</Modal>
<style>
  .preview{height:clamp(110px,25vh,220px);padding:10px}
  .name{font-size:20px;letter-spacing:-.03em;overflow-wrap:anywhere}
  .actions{display:flex;flex-direction:column;gap:12px}
  .secondary{display:grid;grid-template-columns:1fr 1.25fr;gap:10px}
  .rename{min-height:50px}
  .save{flex:1}
  dl{margin:0;display:grid;grid-template-columns:1fr 1fr;gap:14px}
  dt{font-size:13px;color:var(--dim)}
  dd{font:700 16px var(--mono);letter-spacing:-.03em;margin:2px 0 0;overflow-wrap:anywhere}
</style>
