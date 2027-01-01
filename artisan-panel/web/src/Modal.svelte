<script lang="ts">
  import { onMount, type Snippet } from 'svelte'
  import Icon from './Icon.svelte'
  let { title, close, children, locked=false, wide=false, xl=false, bare=false }: {
    title: string; close: () => void; children: Snippet; locked?: boolean; wide?: boolean; xl?: boolean; bare?: boolean
  } = $props()
  let dialog: HTMLDialogElement
  onMount(() => {
    dialog.showModal()
    return () => dialog.close()
  })
</script>
<dialog bind:this={dialog} class={[wide && 'wide', xl && 'xl']} aria-label={title} oncancel={e => { e.preventDefault(); if (!locked) close() }}
  onpointerdown={e => { if (!locked && e.target === dialog) close() }}>
  <section class="stack">
    {#if !bare}
      <div class="row spread modal-head"><h2>{title}</h2><button class="square compact" aria-label="Close" onclick={close} disabled={locked}><Icon name="close"/></button></div>
    {/if}
    {@render children()}
  </section>
</dialog>

<style>
  dialog.wide { width: min(580px, calc(100vw - 24px)); }
  dialog.xl { width: min(920px, calc(100vw - 24px)); }
  .modal-head { align-items: center; }
</style>
