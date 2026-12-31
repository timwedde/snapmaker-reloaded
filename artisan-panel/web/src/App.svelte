<script lang="ts">
  import { onMount } from 'svelte'
  import { Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import Printer from './Printer.svelte'
  import Modal from './Modal.svelte'
  import Monitor from './Monitor.svelte'
  import Library from './Library.svelte'

  const storage = 'artisan-key'
  let key = $state('')
  let hidden = $state(true)
  let remember = $state(false)
  let panel = $state.raw<Panel>()
  let status = $state.raw<Status>()
  let name = $state('Artisan Panel')
  let pending = $state(false)
  let connected = $state(false)
  let message = $state('')
  let confirmForget = $state(false)
  let storageWarning = $state(false)
  let revision = $state(0)

  function forget(reason = '') {
    panel?.close()
    panel = undefined
    connected = pending = confirmForget = false
    status = undefined
    name = 'Artisan Panel'
    key = ''
    hidden = true
    remember = false
    message = reason
    try { localStorage.removeItem(storage) } catch { storageWarning = true }
  }

  async function pair(savedKey = '') {
    const credential = savedKey || key.trim()
    if (!credential || pending) return
    message = ''
    pending = true
    const client = new Panel(credential, () => {
      if (panel === client) forget('Invalid API key. Check Remote access on your printer.')
    })
    panel = client
    const timer = setTimeout(failed, 12000)
    function failed() {
      if (panel !== client) return
      client.close()
      pending = false
      panel = undefined
      message = savedKey ? 'Printer unavailable. Reload to reconnect or enter a new key.'
        : 'Cannot connect. Check the network and try again.'
    }
    try {
      const info = await client.request<{hostname:string}>('/printer/info')
      if (panel !== client) return
      name = info.hostname || 'Artisan Panel'
      client.subscribe(next => {
        if (panel !== client) return
        if (pending) {
          clearTimeout(timer)
          try {
            if (remember || savedKey) localStorage.setItem(storage, credential)
            else localStorage.removeItem(storage)
          } catch { storageWarning = true }
          key = ''
          pending = false
        }
        if (!connected) revision++
        status = next
        connected = true
        message = ''
      }, () => {
        connected = false
        message = 'Connection lost. Reconnecting…'
      })
    } catch {
      clearTimeout(timer)
      failed()
    }
  }
  onMount(() => {
    try {
      const saved = localStorage.getItem(storage)
      if (saved) void pair(saved)
    } catch { storageWarning=true }
    return () => panel?.close()
  })
</script>

<svelte:head><title>{name} · {connected ? 'Dashboard' : 'Connect'}</title></svelte:head>

{#if panel && status}
  <header class="row spread">
    <div class="row brand">
      <Icon name="layers" size={31}/>
      <h1>{name}</h1>
    </div>
    <div class="row">
      <span class="label connection"><i class={{live:connected}}></i>{connected ? 'Live' : 'Offline'}</span>
      <button class="square" title="Forget printer" aria-label="Forget printer" onclick={() => confirmForget=true}><Icon name="logout"/></button>
    </div>
  </header>
  {#if message}<p class="notice" role="status">{message}</p>{/if}
  {#if storageWarning}<p class="notice">Browser storage unavailable. The key may need to be entered again.</p>{/if}
  <Monitor {panel} {status} {connected}/>
  <Library {panel} {status} {connected} {revision}/>
  {#if confirmForget}
    <Modal title="Forget printer?" close={() => confirmForget=false}>
      <p>Remove the API key from this browser. The printer will keep running.</p>
      <button class="dark" onclick={() => forget()}>Forget printer</button>
    </Modal>
  {/if}
{:else}
  <div class="center">
    <form class="pair stack" onsubmit={e => {e.preventDefault(); void pair()}}>
      <div class="screen pairing">
        <div class="stack">
          <Icon name="layers" size={36}/>
          <strong>Artisan<br/>Panel</strong>
          <span class="label">Remote access</span>
        </div>
        <Printer/>
      </div>
      <h1>Connect to printer</h1>
      <p>Find the API key on your printer under <b>Settings → Remote access</b>.</p>
      <div>
        <label for="key">API key</label>
        <div class="row">
          <input id="key" bind:value={key} type={hidden?'password':'text'} autocomplete="off" spellcheck="false"
            autocapitalize="off" disabled={pending} placeholder="Enter your key" required/>
          <button type="button" class="square" aria-label={hidden?'Show key':'Hide key'} aria-pressed={!hidden}
            onclick={() => hidden=!hidden}><Icon name={hidden?'eye':'hidden'}/></button>
        </div>
      </div>
      <label class="row"><input type="checkbox" bind:checked={remember} disabled={pending}/> Remember on this browser</label>
      {#if message}<p role="alert" class="notice">{message}</p>{/if}
      <button class="accent" disabled={pending || !key.trim()}>{pending ? 'Connecting…' : 'Connect'} <Icon name="arrow"/></button>
      {#if pending}<button type="button" onclick={() => forget()}>Cancel</button>{/if}
    </form>
  </div>
{/if}
