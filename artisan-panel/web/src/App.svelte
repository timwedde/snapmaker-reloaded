<script lang="ts">
  import { onMount } from 'svelte'
  import { Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import Printer from './Printer.svelte'
  import Modal from './Modal.svelte'
  import Monitor from './Monitor.svelte'
  import Library from './Library.svelte'
  import History from './History.svelte'
  import Machine from './Machine.svelte'

  const tabs = ['Dashboard', 'Machine', 'History'] as const
  let tab = $state<typeof tabs[number]>('Dashboard')
  function openTab(next: typeof tab) {
    tab = next
    window.scrollTo({top:0})
  }


  const storage = 'artisan-key'
  let key = $state('')
  let hidden = $state(true)
  let remember = $state(false)
  let panel = $state.raw<Panel>()
  let status = $state.raw<Status>()
  let name = $state('Artisan Panel')
  let restoring = $state(true)
  let pending = $state(false)
  let connected = $state(false)
  let message = $state('')
  let confirmForget = $state(false)
  let storageWarning = $state(false)
  let revision = $state(0)

  function forget(reason = '') {
    panel?.close()
    panel = undefined
    restoring = connected = pending = confirmForget = false
    status = undefined
    name = 'Artisan Panel'
    tab = 'Dashboard'
    key = ''
    hidden = true
    remember = false
    message = reason
    try { localStorage.removeItem(storage) } catch { storageWarning = true }
  }

  let automatic = $state(false)

  async function pair(savedKey = '', token = '') {
    const credential = savedKey || key.trim()
    if ((!credential && !token) || pending) return
    automatic = !!token
    message = ''
    pending = true
    const client = new Panel(token ? {access_token: token} : {api_key: credential}, () => {
      if (panel === client) forget(token ? 'Session expired. Reload to reconnect.' : 'Invalid API key. Check Remote access on your printer.')
    })
    panel = client
    const timer = setTimeout(failed, 12000)
    function failed() {
      if (panel !== client) return
      client.close()
      restoring = pending = false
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
          if (!token) try {
            if (remember || savedKey) localStorage.setItem(storage, credential)
            else localStorage.removeItem(storage)
          } catch { storageWarning = true }
          key = ''
          restoring = pending = false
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
    // Snapmaker installs its fetch hook just after the page load event.
    const probe = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    const load = () => {
      timer = setTimeout(async () => {
        const timeout = setTimeout(() => probe.abort(), 3000)
        try {
          const res = await fetch('/access/session', {method:'POST', redirect:'error', signal:probe.signal})
          const session = res.ok && await res.json()
          if (session?.token && !probe.signal.aborted) void pair('', session.token)
        } catch { /* Fall through to manual sign-in. */ }
        finally {
          clearTimeout(timeout)
          if (!pending) restoring = false
        }
      }, 350)
    }
    let saved = ''
    try { saved = localStorage.getItem(storage)?.trim() || '' } catch { storageWarning=true }
    if (saved) void pair(saved)
    else if (document.readyState === 'complete') load()
    else window.addEventListener('load', load, {once:true})
    return () => {
      window.removeEventListener('load', load)
      clearTimeout(timer)
      probe.abort()
      panel?.close()
    }
  })
</script>

<svelte:head><title>{restoring ? 'Artisan Panel' : name + (connected ? ' · '+tab : ' · Connect')}</title></svelte:head>

{#if panel && status}
  <header class="row spread">
    <div class="row brand">
      <Icon name="layers" size={31}/>
      <h1>{name}</h1>
    </div>
    <nav aria-label="Printer">
      {#each tabs as page}
        <button aria-current={page===tab ? 'page' : undefined} onclick={() => openTab(page)}>{page}</button>
      {/each}
    </nav>
    <div class="row">
      <span class="label connection"><i class={{live:connected}}></i>{connected ? 'Live' : 'Offline'}</span>
      <button class="square" title="Forget printer" aria-label="Forget printer" onclick={() => confirmForget=true}><Icon name="logout"/></button>
    </div>
  </header>
  {#if message}<p class="notice" role="status">{message}</p>{/if}
  {#if storageWarning}<p class="notice">Browser storage unavailable. The key may need to be entered again.</p>{/if}
  <div hidden={tab!=='Dashboard'}>
    <Monitor {panel} {status} {connected} tune={() => openTab('Machine')}/>
    <Library {panel} {status} {connected} {revision} visible={tab==='Dashboard'}/>
  </div>
  {#if tab==='Machine'}
    <Machine {panel} {status} {connected} dashboard={() => openTab('Dashboard')}/>
  {:else if tab==='History'}
    <History {panel} {status} {connected} dashboard={() => openTab('Dashboard')}/>
  {/if}
  {#if confirmForget}
    <Modal title="Forget printer?" close={() => confirmForget=false}>
      <p>{automatic ? 'Disconnect this session. Orca will reconnect on reload using its saved key.' : 'Remove the API key from this browser. The printer will keep running.'}</p>
      <button class="dark" onclick={() => forget()}>Forget printer</button>
    </Modal>
  {/if}
{:else if restoring}
  <div class="center restoring">
    <div class="stack">
      <span class="label" role="status">Connecting…</span>
      {#if pending}<button onclick={() => forget()}>Cancel</button>{/if}
    </div>
  </div>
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

<style>
  header{display:grid;grid-template-columns:1fr auto 1fr}
  header>div:last-child{justify-self:end}
  nav{display:grid;grid-template-columns:repeat(3,1fr);background:#c9c8c0;padding:4px;border-radius:14px;box-shadow:inset 0 1px 3px #0002}
  nav button{border:0;box-shadow:none;background:none;min-height:40px;padding:8px 18px;font-size:15px}
  nav [aria-current]{background:#25262a;color:white;box-shadow:inset 0 1px #49494e,0 2px #121316}
  @media(max-width:850px){
    header{grid-template-columns:1fr auto;row-gap:14px}
    nav{grid-row:2;grid-column:span 2}
    nav button{padding:8px 3px}
  }
  /* Fast restores go straight from the chassis background to the dashboard. */
  .restoring { animation: show 0s 800ms backwards }
  @keyframes show { from { visibility: hidden } to { visibility: visible } }
</style>
