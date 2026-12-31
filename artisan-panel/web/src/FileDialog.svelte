<script lang="ts">
  import { onMount } from 'svelte'
  import { bytes, duration, type Details, type Entry, type Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import Modal from './Modal.svelte'
  import Thumbnail from './Thumbnail.svelte'

  let { panel, status, connected, entry, file, close, updated }: {
    panel: Panel; status: Status; connected: boolean; entry: Entry; file: string
    close: () => void; updated: (message: string) => void
  } = $props()
  let mode = $state<'details'|'rename'|'delete'|'print'>('details')
  let meta = $state.raw<Details>()
  let error = $state('')
  let busy = $state(false)
  let name = $state('')
  const extension = $derived(entry.filename.slice(entry.filename.lastIndexOf('.')))
  const filename = $derived(name.trim() + extension)
  const job = $derived(status.print_stats)
  const active = $derived(['printing','paused'].includes(job.state) && job.filename===file && !status.artisan.usb)
  const idle = $derived(job.state==='standby' && !status.artisan.busy && status.webhooks.state==='ready')
  const disabled = $derived(!connected || active || busy)
  const title = { details:'File details', rename:'Rename file', delete:'Delete file?', print:'Start print?' }

  onMount(() => {
    panel.request<Details>('/server/files/metadata?filename=' + encodeURIComponent(file))
      .then(data => meta=data)
      .catch(e => error=e.message)
  })
  async function submit() {
    if (disabled) return
    error = ''
    busy = true
    try {
      if (mode === 'print' && idle) {
        await panel.request('/printer/print/start', 'POST', { filename: file })
        close()
        window.scrollTo({top:0})
      } else if (mode === 'delete') {
        await panel.request('/server/files/gcodes/' + file.split('/').map(encodeURIComponent).join('/'), 'DELETE')
        updated('Deleted '+entry.filename)
      } else if (mode === 'rename' && name.trim() && !/[\\/]/.test(name)) {
        const dest = file.slice(0,-entry.filename.length) + filename
        await panel.request('/server/files/move', 'POST', {source:'gcodes/'+file, dest:'gcodes/'+dest})
        updated('Renamed to '+filename)
      }
    } catch (e) {
      error = e instanceof Error ? e.message : 'Request failed'
    } finally { busy = false }
  }
</script>

<Modal title={title[mode]} {close} locked={busy}>
  {#if mode==='details' || mode==='print'}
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
    {#if !idle}<p>{active?'This file is printing.':'Printing requires an idle printer.'}</p>{/if}
    <div class="row">
      <button class="square" title="Rename" aria-label="Rename" disabled={disabled}
        onclick={() => {name=entry.filename.slice(0,-extension.length);mode='rename';error=''}}><Icon name="edit"/></button>
      <button class="square danger" title="Delete" aria-label="Delete" disabled={disabled}
        onclick={() => {mode='delete';error=''}}><Icon name="trash"/></button>
      <button class="accent" disabled={disabled || !idle || !meta} onclick={() => mode='print'}><Icon name="play"/>Print</button>
    </div>
  {:else if mode==='rename'}
    <form class="stack" onsubmit={e => {e.preventDefault(); void submit()}}>
      <div>
        <label for="name">New name</label>
        <div class="row"><input id="name" required bind:value={name} disabled={disabled}/><span>{extension}</span></div>
      </div>
      <button class="dark" disabled={disabled || !name.trim() || /[\\/]/.test(name) || filename===entry.filename}>Save name</button>
    </form>
  {:else if mode==='delete'}
    <p>This will permanently remove the file from the printer.</p>
    <button class="destructive" disabled={disabled} onclick={submit}><Icon name="trash"/>{busy?'Deleting…':'Delete file'}</button>
  {:else}
    <p>Make sure the bed is clear and the correct filament is loaded. Heating will start automatically.</p>
    <button class="accent" disabled={disabled || !idle} onclick={submit}><Icon name="play"/>{busy?'Starting…':'Start print'}</button>
  {/if}
  {#if !connected || error}<p class="notice" role="alert">{connected ? error : 'Printer disconnected'}</p>{/if}
</Modal>
<style>
  .preview{height:clamp(110px,25vh,220px);padding:10px}
  .name{font-size:20px;letter-spacing:-.03em;overflow-wrap:anywhere}
  .accent{flex:1}
  dl{margin:0;display:grid;grid-template-columns:1fr 1fr;gap:14px}
  dt{font-size:13px;color:var(--dim)}
  dd{font:700 16px var(--mono);letter-spacing:-.03em;margin:2px 0 0;overflow-wrap:anywhere}
</style>
