<script lang="ts">
  import type { Panel } from './api'
  import Icon from './Icon.svelte'
  import Printer from './Printer.svelte'
  let { panel, path, size=48 }: { panel: Panel; path: string; size?: number } = $props()
  let frame: HTMLDivElement
  let src = $state('')
  $effect(() => {
    const controller = new AbortController()
    const file = path
    const client = panel
    let url = ''
    src = ''
    if (!file) return
    const observer = new IntersectionObserver(([entry]) => {
      if (!entry.isIntersecting) return
      observer.disconnect()
      client.thumbnail(file,controller.signal).then(blob => {
        if (blob && !controller.signal.aborted) {
          url = URL.createObjectURL(blob)
          src = url
        }
      }).catch(() => {})
    }, { rootMargin: '90px' })
    observer.observe(frame)
    return () => {
      observer.disconnect()
      controller.abort()
      if (url) URL.revokeObjectURL(url)
    }
  })
</script>
<div class="thumb" bind:this={frame}>
  {#if src}<img alt="" {src} onerror={() => src=''}/>
  {:else if !path}<Printer/>
  {:else}<Icon name="layers" {size}/>{/if}
</div>
<style>
  .thumb{color:var(--orange);width:100%;height:100%;display:grid;place-items:center;overflow:hidden}
  img{width:100%;height:100%;object-fit:contain;min-height:0;min-width:0}
</style>
