<script lang="ts">
  import { untrack } from 'svelte'
  import { bytes, displayName, type Entry, type Folder, type Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import FileDialog from './FileDialog.svelte'
  import Thumbnail from './Thumbnail.svelte'

  let { panel, status, connected, revision, visible }: { panel:Panel; status:Status; connected:boolean; revision:number; visible:boolean } = $props()
  let folder = $state('')
  let content = $state.raw<Folder>()
  let selected = $state.raw<Entry>()
  let loading = $state(false)
  let issue = $state('')
  let notice = $state('')
  let progress = $state<number>()
  let dragging = $state(false)
  let picker: HTMLInputElement
  const files = $derived((content?.files || []).slice().sort((a,b) => b.modified-a.modified))
  const dirs = $derived((content?.dirs || []).map(x => x.dirname).sort((a,b) => a.localeCompare(b)))
  const busy = $derived(loading || !connected || progress != null)
  const path = (name:string) => folder ? folder + '/' + name : name

  $effect(() => {
    revision
    selected = undefined
    if (connected) untrack(() => void refresh(folder))
  })

  let version = 0
  async function refresh(next: string) {
    const request = ++version
    issue = ''
    loading = true
    if (folder !== next) {
      content = undefined
      notice = ''
      folder = next
    }
    try {
      const root = next ? 'gcodes/'+next : 'gcodes'
      const listing = await panel.request<Folder>('/server/files/directory?path=' + encodeURIComponent(root))
      if (request === version) content = listing
    } catch (error) {
      if (request === version) issue = error instanceof Error ? error.message : 'Cannot read this folder.'
    } finally { if (request === version) loading = false }
  }

  async function upload(chosen: FileList | null) {
    dragging = false
    if (!visible || busy || !chosen?.length || selected) return
    const queue = Array.from(chosen)
    picker.value = ''
    notice = issue = ''
    if (queue.some(file => !/\.g(co|code)$/i.test(file.name) || !file.size || file.size > 512*1024*1024)) {
      issue = 'Choose nonempty .gcode or .gco files up to 512 MB each.'
      return
    }
    let failure = ''
    try {
      for (const [i, file] of queue.entries()) {
        progress = 0
        notice = (queue.length>1 ? (i+1)+'/'+queue.length+' · ' : '') + file.name
        const saved = await panel.upload(file, folder, p => progress=p)
        notice = queue.length===1 ? 'Uploaded '+displayName(saved) : (i+1)+' files uploaded'
      }
    } catch (error) {
      failure = error instanceof Error ? error.message : 'Upload failed'
      notice = ''
    } finally {
      progress = undefined
      await refresh(folder)
      if (failure) issue = failure
    }
  }

  function drag(event: DragEvent) {
    if (!event.dataTransfer?.types.includes('Files')) return
    event.preventDefault()
    if (visible && !busy && !selected) dragging = true
  }
</script>

<svelte:window ondragover={drag}
  ondragleave={e => { if (!e.relatedTarget) dragging=false }}
  ondrop={e => { e.preventDefault(); void upload(e.dataTransfer?.files || null) }}/>

<section class="library stack" aria-label="Files">
  <div class="row spread">
    <div class="row title">
      <h2>Files</h2>
      {#if content}<span class="label">{bytes(content.disk_usage.free)} free</span>{/if}
    </div>
    <div class="row toolbar">
      <button class="square" title="Refresh files" aria-label="Refresh files" disabled={busy} onclick={() => refresh(folder)}>
        <Icon name="refresh"/>
      </button>
      <button class="accent upload" disabled={busy} onclick={() => picker.click()}><Icon name="upload"/>Upload</button>
      <input hidden type="file" accept=".gcode,.gco" multiple bind:this={picker} onchange={() => upload(picker.files)}/>
    </div>
  </div>
  {#if folder}
    <nav class="row" aria-label="Current folder">
      <button class="square" aria-label="Up one folder" disabled={busy} onclick={() => refresh(folder.split('/').slice(0,-1).join('/'))}><Icon name="back"/></button>
      <button class="link" disabled={busy} onclick={() => refresh('')}>Local</button>
      {#each folder.split('/') as part, index}
        <span>/</span>
        <button class="link" disabled={busy} onclick={() => refresh(folder.split('/').slice(0,index+1).join('/'))}>{part}</button>
      {/each}
    </nav>
  {/if}
  {#if progress != null}
    <div class="transfer stack" role="status">
      <div class="row spread"><strong>{notice}</strong><span class="label">{progress===100?'Checking…':progress+'%'}</span></div>
      <progress value={progress} max="100" aria-label="Upload progress"></progress>
    </div>
  {:else if issue || notice}
    <div class={['row spread feedback',{notice: !!issue}]} role="status">
      {issue || notice}
      <button class="square" aria-label="Dismiss" onclick={() => issue=notice=''}><Icon name="close"/></button>
    </div>
  {/if}
  <div class="files" aria-busy={loading}>
    {#each dirs as dir (dir)}
      <button class="tile" disabled={busy} onclick={() => refresh(path(dir))} title={dir}>
        <span class="folder"><Icon name="folder" size={40}/></span>
        <span class="tile-name">{dir}</span>
        <span class="label">Folder</span>
      </button>
    {/each}
    {#each files as file (path(file.filename)+'-'+file.modified)}
      <button class="tile" disabled={busy} title={displayName(file.filename)} onclick={() => {selected=file;issue=notice=''}}>
        <div class="preview"><Thumbnail {panel} path={path(file.filename)} size={38}/></div>
        <span class="tile-name">{displayName(file.filename)}</span>
        <span class="label row spread">{bytes(file.size)}<span>{new Date(file.modified*1000).toLocaleDateString(undefined,{month:'short',day:'numeric'})}</span></span>
      </button>
    {/each}
    {#if !loading && !issue}
      <button class={['drop',{empty:!files.length && !dirs.length}]} disabled={busy} onclick={() => picker.click()}>
        <Icon name="upload" size={27}/>
        <strong>Drop G-code here</strong>
        <span>.gcode or .gco · 512 MB max</span>
      </button>
    {/if}
  </div>
  {#if loading && !content}<p role="status">Reading files…</p>{/if}
</section>
{#if dragging}
  <div class="overlay"><div class="stack"><Icon name="upload" size={48}/>Drop to upload to {folder || 'Local'}</div></div>
{/if}
{#if selected}
  <FileDialog {panel} {status} {connected} entry={selected} file={path(selected.filename)}
    close={() => selected=undefined}
    updated={(text) => {selected=undefined; notice=text; void refresh(folder)}}/>
{/if}

<style>
  .library{margin-top:27px;border-top:1.5px solid var(--seam);padding-top:21px}
  .title{gap:15px;align-items:baseline}
  .title .label{color:var(--dim)}
  .toolbar button,.upload{min-height:50px}
  nav{flex-wrap:wrap}
  .link{min-height:36px;padding:4px 8px;border-radius:8px;box-shadow:none;background:none;border:0;text-align:left;overflow-wrap:anywhere}
  .link:hover:not(:disabled){background:var(--well)}
  .link:active:not(:disabled),.link:disabled{transform:none;box-shadow:none;background:none}
  .files{display:grid;grid-template-columns:repeat(auto-fill, minmax(min(204px, 100%),1fr));gap:16px}
  .tile,.drop{display:flex;flex-direction:column;align-items:stretch;gap:8px;min-width:0;border-radius:16px;text-align:left}
  .tile{padding:12px;border:1.5px solid var(--key-border);box-shadow:0 5px 0 var(--key-edge),inset 0 1.5px 0 var(--key-hi)}
  .tile-name{font-weight:750;letter-spacing:-.025em;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;line-height:1.3}
  .tile .label{color:var(--dim);font-size:11px;letter-spacing:.04em;gap:6px;white-space:nowrap}
  .preview,.folder{height:120px;border-radius:10px;overflow:hidden}
  .preview{background:var(--tile-thumb);padding:5px}
  .folder{display:grid;place-items:center;background:var(--well);color:var(--dim)}
  .drop{border:2px dashed var(--seam);background:transparent;box-shadow:none;color:var(--dim);align-items:center;justify-content:center;text-align:center;padding:20px 8px;min-height:160px}
  .drop:hover:not(:disabled){border-color:var(--dim);color:var(--ink)}
  .drop:active:not(:disabled),.drop:disabled{transform:none;box-shadow:none;background:transparent;border-color:var(--seam)}
  .drop.empty{grid-column:1/-1}
  .drop span{font-size:13px;font-weight:500}
  .feedback,.transfer{overflow-wrap:anywhere}
  .transfer{gap:8px}
  .transfer .label{white-space:nowrap}
  .overlay{position:fixed;inset:0;display:grid;place-items:center;background:rgba(8,9,11,.82);color:#fff;font-size:24px;pointer-events:none}
  .overlay .stack{max-width:90vw;align-items:center;border:2px dashed var(--orange);border-radius:16px;padding:30px;overflow-wrap:anywhere}
  @media(max-width:520px){.files{grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.title{display:block}.tile-name{font-size:14px}.tile .label{font-size:11px}.preview,.folder{height:100px}.drop:not(.empty){font-size:14px}}
</style>
