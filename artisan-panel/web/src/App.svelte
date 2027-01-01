<script lang="ts">
  import { onMount } from 'svelte'
  import { Panel, type Status } from './api'
  import Icon from './Icon.svelte'
  import Printer from './Printer.svelte'
  import Monitor from './Monitor.svelte'
  import Library from './Library.svelte'
  import Filament from './Filament.svelte'
  import Move from './Move.svelte'
  import History from './History.svelte'
  import Settings from './Settings.svelte'
  import Toasts from './Toasts.svelte'
  import { notifications, notify } from './notifications.svelte'

  const tabs = [
    { name: 'Files', dot: 'var(--orange)' },
    { name: 'Filament', dot: 'var(--orange)' },
    { name: 'Move', dot: 'var(--blue)' },
    { name: 'History', dot: 'var(--green)' },
    { name: 'Settings', dot: 'var(--pressed-ink)' },
  ] as const
  type Tab = typeof tabs[number]['name']
  let tab = $state<Tab>('Files')
  function openTab(next: Tab) {
    tab = next
    window.scrollTo({top:0})
  }

  const storage = 'artisan-key'
  const themeStorage = 'artisan-theme'
  function readTheme() {
    try { return localStorage.getItem(themeStorage) === 'dark' } catch { return false }
  }
  let webDark = $state(readTheme())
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
  let storageWarning = $state(false)
  let revision = $state(0)

  const displayMachineName = $derived(status?.artisan.machine_name || name)

  $effect(() => {
    document.documentElement.dataset.theme = webDark ? 'dark' : 'bright'
    const meta = document.querySelector('meta[name="theme-color"]')
    if (meta) meta.setAttribute('content', webDark ? '#131417' : '#dcdbd5')
    try { localStorage.setItem(themeStorage, webDark ? 'dark' : 'bright') } catch { /* ignore */ }
  })

  $effect(() => {
    if (storageWarning && panel && status) {
      notify('Browser storage unavailable. The key may need to be entered again.', 'warn')
    }
  })

  function forget(reason = '') {
    panel?.close()
    panel = undefined
    restoring = connected = pending = false
    status = undefined
    name = 'Artisan Panel'
    tab = 'Files'
    key = ''
    hidden = true
    remember = false
    message = reason
    notifications.clear()
    notifications.upload = null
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

<svelte:head><title>{restoring ? 'Artisan Panel' : displayMachineName + (connected ? ' · '+tab : ' · Connect')}</title></svelte:head>

{#if panel && status}
  <header class="row spread">
    <div class="row brand">
      <Icon name="layers" size={31}/>
      <h1>{displayMachineName}</h1>
    </div>
    <nav aria-label="Printer">
      {#each tabs as page}
        <button aria-current={page.name===tab ? 'page' : undefined} style:--dock-dot={page.dot} onclick={() => openTab(page.name)}>
          <span>{page.name}</span>
          <span class="dot" aria-hidden="true"></span>
        </button>
      {/each}
    </nav>
    <div class="row status">
      {#if connected}
        <span class="label connection"><i class="live"></i>Live</span>
      {:else}
        <span class="label conn-pill warn" role="status"><i class="warn-dot"></i>Reconnecting…</span>
      {/if}
    </div>
  </header>
  <div hidden={tab!=='Files'}>
    <Monitor {panel} {status} {connected}/>
    <Library {panel} {status} {connected} {revision} visible={tab==='Files'}/>
  </div>
  {#if tab==='Filament'}
    <Filament {panel} {status} {connected} openMove={() => openTab('Move')}/>
  {:else if tab==='Move'}
    <Move {panel} {status} {connected} openFiles={() => openTab('Files')}/>
  {:else if tab==='History'}
    <History {panel} {status} {connected} dashboard={() => openTab('Files')}/>
  {:else if tab==='Settings'}
    <Settings
      {panel}
      {status}
      {connected}
      {name}
      {automatic}
      {webDark}
      setWebDark={(dark: boolean) => webDark = dark}
      forget={() => forget()}
    />
  {/if}
  <Toasts/>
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
  header{display:grid;grid-template-columns:1fr auto 1fr;align-items:center;gap:14px}
  header .status{justify-self:end}
  .conn-pill{display:inline-flex;align-items:center;gap:7px;padding:6px 10px;border-radius:10px;background:rgba(255,85,25,0.14);color:var(--orange);border:1px solid rgba(255,85,25,0.35)}
  .warn-dot{display:inline-block;width:8px;height:8px;border-radius:50%;background:var(--orange)}
  nav{display:grid;grid-template-columns:repeat(5,auto);gap:10px}
  nav button{min-height:48px;padding:0 16px;justify-content:space-between;font-size:15px;white-space:nowrap}
  nav [aria-current]{
    background:var(--pressed-bg);
    color:var(--pressed-ink);
    border-color:var(--pressed-border);
    transform:translateY(2px);
    box-shadow:0 2px 0 var(--pressed-edge),inset 0 2px 4px rgba(0,0,0,0.22);
  }
  nav [aria-current] .dot{background:var(--dock-dot)}
  @media(max-width:900px){
    header{grid-template-columns:1fr auto;row-gap:14px}
    nav{grid-row:2;grid-column:span 2;grid-template-columns:repeat(5,1fr);gap:8px}
    nav button{padding:0 10px;font-size:14px}
  }
  @media(max-width:540px){
    nav{display:flex;flex-wrap:wrap;gap:8px}
    nav button{flex:1 1 auto;min-width:calc(33.333% - 6px);padding:0 12px}
  }
  /* Fast restores go straight from the chassis background to the dashboard. */
  .restoring { animation: show 0s 800ms backwards }
  @keyframes show { from { visibility: hidden } to { visibility: visible } }
</style>
