<script lang="ts">
  import { onMount, type Snippet } from 'svelte'
  import Icon from './Icon.svelte'
  let { title, close, children, locked=false }: {
    title: string; close: () => void; children: Snippet; locked?: boolean
  } = $props()
  let dialog: HTMLDialogElement
  onMount(() => {
    dialog.showModal()
    return () => dialog.close()
  })
</script>
<dialog bind:this={dialog} aria-label={title} oncancel={e => { e.preventDefault(); if (!locked) close() }}
  onpointerdown={e => { if (!locked && e.target === dialog) close() }}>
  <section class="stack">
    <div class="row spread modal-head"><h2>{title}</h2><button class="square compact" aria-label="Close" onclick={close} disabled={locked}><Icon name="close"/></button></div>
    {@render children()}
  </section>
</dialog>

<style>
  .modal-head { align-items: center; }
</style>
