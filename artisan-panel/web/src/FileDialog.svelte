<script lang="ts">
  import { onMount } from 'svelte'
  import { bytes, displayName, duration, type Details, type Entry, type Panel, type Status } from './api'
  import HoldKey from './HoldKey.svelte'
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
  let nameInput = $state<HTMLInputElement>()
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

  $effect(() => {
    if (mode === 'rename' && nameInput) {
      nameInput.focus()
      nameInput.select()
    }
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
      updated('Deleted '+displayName(entry.filename))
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

<Modal title={mode==='rename' ? 'Rename file' : 'File details'} wide {close} locked={!!busy}>
  {#if mode==='details'}
    <div class="screen file-oled">
      <div class="oled-top">
        <span>LOCAL FILE</span>
        <span>{meta?.filament_type || 'FDM'}</span>
      </div>
      <div class="oled-rule" aria-hidden="true"></div>
      <div class="preview"><Thumbnail {panel} path={file} size={64}/></div>
      <strong class="oled-name">{displayName(entry.filename)}</strong>
      {#if meta}
        <div class="oled-rule" aria-hidden="true"></div>
        <dl class="metrics">
          <div><dt>DURATION</dt><dd>{duration(meta.estimated_time)}</dd></div>
          <div><dt>FILAMENT</dt><dd>{meta.filament_type || '—'}{meta.filament_weight_total ? ' · '+Math.round(meta.filament_weight_total)+' g' : ''}</dd></div>
          <div><dt>LAYERS</dt><dd>{meta.layer_count || '—'}</dd></div>
          <div><dt>SIZE</dt><dd>{bytes(meta.size)}</dd></div>
          <div><dt>NOZZLE</dt><dd>{meta.nozzle_temperature ? meta.nozzle_temperature+' °C' : '—'}</dd></div>
          <div><dt>BED</dt><dd>{meta.bed_temperature ? meta.bed_temperature+' °C' : '—'}</dd></div>
        </dl>
      {:else if !error}
        <p class="reading">Reading file…</p>
      {/if}
    </div>

    {#if !idle}<p class="status-note">{activeFile ? 'This file is printing.' : 'Printing requires an idle printer.'}</p>{/if}
    {#if !connected || error}<p class="notice" role="alert">{connected ? error : 'Printer disconnected'}</p>{/if}

    <div class="actions">
      <button
        type="button"
        class="rename-row"
        disabled={disabled}
        onclick={() => { name = entry.filename.slice(0, -extension.length); mode = 'rename'; error = '' }}
      >
        <span class="rename-label">Rename file</span>
        <span class="rename-tag">EDIT →</span>
      </button>
      <div class="hold-row">
        <HoldKey
          compact
          variant="stop"
          tag="HOLD"
          label="Delete"
          disabled={!connected || !!busy || activeFile}
          busy={busy==='delete'}
          busyTag="DELETING…"
          onconfirm={remove}
        />
        <HoldKey
          compact
          variant="orange"
          tag="HOLD TO PRINT"
          label="Print"
          sub={status.artisan.whole_bed ? 'Auto bed zone' : 'Start job'}
          disabled={!canPrint}
          busy={busy==='print'}
          busyTag="STARTING…"
          onconfirm={startPrint}
        />
      </div>
    </div>
  {:else}
    <strong class="name">{displayName(entry.filename)}</strong>
    {#if !connected || error}<p class="notice" role="alert">{connected ? error : 'Printer disconnected'}</p>{/if}
    <form class="stack" onsubmit={e => {e.preventDefault(); void rename()}}>
      <div>
        <label for="name">New name</label>
        <div class="row"><input id="name" bind:this={nameInput} required bind:value={name} disabled={disabled}/><span>{extension}</span></div>
      </div>
      <div class="rename-actions">
        <button type="button" disabled={!!busy} onclick={() => {mode='details';error=''}}>Cancel</button>
        <button class="dark" disabled={disabled || !name.trim() || /[\\/]/.test(name) || filename===entry.filename}>
          {busy==='rename' ? 'Saving…' : 'Save name'}
        </button>
      </div>
    </form>
  {/if}
</Modal>

<style>
  .file-oled {
    display: flex;
    flex-direction: column;
    gap: 12px;
    padding: 16px 18px;
  }
  .oled-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    font: 600 12px/1.2 var(--mono);
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--oled-dim);
  }
  .preview {
    height: 168px;
    display: flex;
    align-items: center;
    justify-content: center;
    background: #0d0f13;
    border-radius: 10px;
    overflow: hidden;
    padding: 8px;
  }
  .oled-name {
    font-size: 18px;
    font-weight: 750;
    line-height: 1.25;
    letter-spacing: -0.02em;
    color: var(--oled-ink);
    overflow-wrap: anywhere;
  }
  .metrics {
    margin: 0;
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 12px 14px;
  }
  .metrics dt {
    font: 600 11px/1.2 var(--mono);
    letter-spacing: 0.04em;
    color: var(--oled-dim);
  }
  .metrics dd {
    margin: 3px 0 0;
    font: 700 16px/1.2 var(--mono);
    letter-spacing: -0.02em;
    color: var(--oled-ink);
    overflow-wrap: anywhere;
  }
  .reading {
    margin: 0;
    font: 600 13px/1.3 var(--mono);
    color: var(--oled-dim);
  }
  .status-note {
    margin: 0;
    font-size: 14px;
    color: var(--dim);
  }
  .name {
    font-size: 18px;
    font-weight: 750;
    letter-spacing: -0.02em;
    overflow-wrap: anywhere;
  }
  .actions {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .rename-row {
    width: 100%;
    height: 54px;
    padding: 0 18px;
    display: flex;
    align-items: center;
    justify-content: space-between;
  }
  .rename-label {
    font-size: 16px;
    font-weight: 750;
  }
  .rename-tag {
    font: 700 13px/1 var(--mono);
    color: var(--blue);
    letter-spacing: 0.03em;
  }
  .hold-row {
    display: grid;
    grid-template-columns: 1fr 1.65fr;
    gap: 12px;
    align-items: stretch;
  }
  .rename-actions {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }
  .rename-actions button {
    height: 54px;
  }
</style>
