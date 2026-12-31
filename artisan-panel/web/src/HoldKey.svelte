<script lang="ts">
  const HOLD_FEEDBACK = 400
  const RADIUS = 11
  const CIRCUMFERENCE = 2 * Math.PI * RADIUS

  type Variant = 'normal' | 'orange' | 'blue' | 'green' | 'dark' | 'stop' | 'danger'

  let {
    label,
    tag = 'HOLD',
    sub = '',
    variant = 'normal',
    disabled = false,
    busy = false,
    busyTag = 'WORKING…',
    compact = false,
    duration = 550,
    onconfirm,
  }: {
    label: string
    tag?: string
    sub?: string
    variant?: Variant
    disabled?: boolean
    busy?: boolean
    busyTag?: string
    compact?: boolean
    duration?: number
    onconfirm: () => void | Promise<void>
  } = $props()

  const variantClass: Record<Variant, string> = {
    normal: '',
    orange: 'accent',
    blue: 'blue',
    green: 'green',
    dark: 'dark',
    stop: 'danger',
    danger: 'destructive',
  }

  let holding = $state(false)
  let progress = $state(0)
  let done = $state(false)
  let rafId = 0
  let feedbackTimer: ReturnType<typeof setTimeout> | undefined
  let startTime = 0
  let keyHeld = false

  const displayProgress = $derived(done ? 1 : progress)
  const tagText = $derived(done ? 'DONE' : busy ? busyTag : holding ? 'HOLDING…' : tag)
  const dashOffset = $derived(CIRCUMFERENCE * (1 - displayProgress))
  const inactive = $derived(disabled || busy)

  function stopFrame() {
    if (rafId) {
      cancelAnimationFrame(rafId)
      rafId = 0
    }
  }

  function clearFeedback() {
    if (feedbackTimer) {
      clearTimeout(feedbackTimer)
      feedbackTimer = undefined
    }
  }

  function cancel() {
    keyHeld = false
    holding = false
    stopFrame()
    if (!done) progress = 0
  }

  function complete() {
    stopFrame()
    holding = false
    keyHeld = false
    progress = 1
    done = true
    clearFeedback()
    feedbackTimer = setTimeout(() => {
      done = false
      progress = 0
      feedbackTimer = undefined
    }, HOLD_FEEDBACK)
    void onconfirm()
  }

  function tick(now: number) {
    if (!holding) return
    const next = Math.min(1, (now - startTime) / Math.max(1, duration))
    progress = next
    if (next >= 1) complete()
    else rafId = requestAnimationFrame(tick)
  }

  function start() {
    if (inactive || done || holding) return
    holding = true
    startTime = performance.now()
    progress = 0
    stopFrame()
    rafId = requestAnimationFrame(tick)
  }

  function handlePointerDown(event: PointerEvent) {
    if (event.button !== 0 || inactive || done) return
    start()
  }

  function handleKeyDown(event: KeyboardEvent) {
    if (event.key !== ' ' && event.key !== 'Enter') return
    event.preventDefault()
    if (event.repeat || keyHeld || inactive || done) return
    keyHeld = true
    start()
  }

  function handleKeyUp(event: KeyboardEvent) {
    if (event.key !== ' ' && event.key !== 'Enter') return
    event.preventDefault()
    if (keyHeld) cancel()
  }

  $effect(() => {
    if (inactive) cancel()
  })

  $effect(() => {
    return () => {
      stopFrame()
      clearFeedback()
    }
  })
</script>

<button
  type="button"
  class={['hold-key', variantClass[variant], { compact, holding, done }]}
  data-variant={variant}
  disabled={inactive}
  aria-busy={busy || undefined}
  onpointerdown={handlePointerDown}
  onpointerup={cancel}
  onpointerleave={cancel}
  onpointercancel={cancel}
  onkeydown={handleKeyDown}
  onkeyup={handleKeyUp}
  onblur={cancel}
  onclick={e => e.preventDefault()}
>
  <span class="hold-fill" style:width={`${displayProgress * 100}%`} aria-hidden="true"></span>
  <span class="hold-top">
    <svg class="hold-ring" width="28" height="28" viewBox="0 0 28 28" aria-hidden="true">
      <circle cx="14" cy="14" r={RADIUS} fill="none" stroke="currentColor" opacity="0.32" stroke-width="3" />
      {#if done}
        <path d="M9 14.5l3.5 3.5 6.5-7" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" />
      {:else if displayProgress > 0}
        <circle
          cx="14"
          cy="14"
          r={RADIUS}
          fill="none"
          stroke="currentColor"
          stroke-width="3.5"
          stroke-linecap="round"
          stroke-dasharray={CIRCUMFERENCE}
          stroke-dashoffset={dashOffset}
          transform="rotate(-90 14 14)"
        />
      {/if}
    </svg>
    <span class="hold-tag">{tagText}</span>
  </span>
  <span class="hold-bottom">
    <span class="hold-title">{label}</span>
    {#if sub}<span class="hold-sub">{sub}</span>{/if}
  </span>
</button>

<style>
  .hold-key {
    position: relative;
    overflow: hidden;
    flex-direction: column;
    justify-content: space-between;
    align-items: stretch;
    text-align: left;
    min-height: 112px;
    padding: 14px 18px;
    width: 100%;
    user-select: none;
    -webkit-user-select: none;
    --hold-fill: rgba(11, 12, 14, 0.24);
  }
  .hold-key.compact {
    min-height: 84px;
    padding: 12px 16px;
  }
  .hold-key[data-variant="normal"] { --hold-fill: rgba(24, 25, 28, 0.16); }
  .hold-key[data-variant="dark"] { --hold-fill: rgba(244, 244, 240, 0.18); }
  .hold-key[data-variant="stop"] { --hold-fill: rgba(224, 49, 36, 0.28); }

  .hold-fill {
    position: absolute;
    inset: 0 auto 0 0;
    background: var(--hold-fill);
    pointer-events: none;
    z-index: 0;
  }

  .hold-top,
  .hold-bottom {
    position: relative;
    z-index: 1;
  }
  .hold-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }
  .hold-tag {
    font: 700 12px/1.2 var(--mono);
    letter-spacing: 0.04em;
    text-transform: uppercase;
  }
  .hold-bottom {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .hold-title {
    font-size: 22px;
    font-weight: 800;
    letter-spacing: -0.03em;
    line-height: 1.1;
  }
  .hold-key.compact .hold-title {
    font-size: 20px;
  }
  .hold-sub {
    font-size: 14px;
    font-weight: 600;
    opacity: 0.78;
    line-height: 1.25;
  }

  .hold-key.holding:not(:disabled) {
    transform: translateY(3px);
    filter: brightness(0.97);
    box-shadow: 0 2px 0 var(--key-edge), inset 0 1px 0 var(--key-hi);
  }
  .hold-key.accent.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--orange-edge), inset 0 1px 0 var(--orange-hi);
  }
  .hold-key.blue.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--blue-edge), inset 0 1px 0 var(--blue-hi);
  }
  .hold-key.green.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--green-edge), inset 0 1px 0 var(--green-hi);
  }
  .hold-key.dark.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--dark-edge), inset 0 1px 0 var(--dark-hi);
  }
  .hold-key.danger.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--stop-edge), inset 0 1px 0 rgba(255, 255, 255, 0.12);
  }
  .hold-key.destructive.holding:not(:disabled) {
    box-shadow: 0 2px 0 var(--danger-edge), inset 0 1px 0 var(--danger-hi);
  }
</style>
