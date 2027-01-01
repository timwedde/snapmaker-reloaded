<script lang="ts">
  import Icon from './Icon.svelte'
  import { notifications } from './notifications.svelte'
</script>

{#if notifications.upload || notifications.toasts.length}
  <div class="toast-stack" aria-live="polite">
    {#if notifications.upload}
      <div class="toast upload" role="status">
        <div class="row spread">
          <span class="label row">
            <span class="dot" style:background="var(--orange)" aria-hidden="true"></span>
            {notifications.upload.progress >= 100
              ? 'CHECKING…'
              : `UPLOADING · ${notifications.upload.progress}%`}
          </span>
          <span class="label muted">TRANSFER</span>
        </div>
        <div class="toast-name" title={notifications.upload.name}>{notifications.upload.name}</div>
        <progress value={notifications.upload.progress} max="100" aria-label="Upload progress"></progress>
      </div>
    {/if}

    {#each notifications.toasts as toast (toast.id)}
      <div class={['toast', toast.tone]} role="alert">
        <div class="row spread">
          <span class="label row toast-title">
            <span class="dot" aria-hidden="true"></span>
            {toast.title}
          </span>
          <button
            type="button"
            class="toast-close"
            aria-label="Dismiss message"
            onclick={() => notifications.dismiss(toast.id)}
          >
            <Icon name="close" size={14}/>
          </button>
        </div>
        <div class="toast-msg">{toast.message}</div>
      </div>
    {/each}
  </div>
{/if}

<style>
  .toast-stack {
    position: fixed;
    right: 20px;
    bottom: 20px;
    width: min(340px, calc(100vw - 32px));
    display: flex;
    flex-direction: column;
    gap: 10px;
    z-index: 40;
    pointer-events: none;
  }

  .toast {
    pointer-events: auto;
    background: var(--oled);
    color: var(--oled-ink);
    border: 2px solid var(--oled-bezel);
    border-radius: 16px;
    padding: 13px 15px;
    box-shadow: 0 14px 34px rgba(0, 0, 0, 0.44);
    display: flex;
    flex-direction: column;
    gap: 8px;
    animation: toast-in 180ms var(--ease) both;
  }

  .toast.error { border-color: var(--red); }
  .toast.error .toast-title { color: var(--red); }
  .toast.error .dot { background: var(--red); }

  .toast.warn { border-color: var(--orange); }
  .toast.warn .toast-title { color: var(--orange); }
  .toast.warn .dot { background: var(--orange); }

  .toast.info .dot { background: var(--blue); }

  .toast-name {
    font: 700 14px/1.2 var(--sans);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    color: var(--oled-ink);
  }

  .toast-msg {
    font: 550 14px/1.35 var(--sans);
    color: var(--oled-ink);
    overflow-wrap: anywhere;
  }

  .toast-close {
    min-height: 26px;
    width: 26px;
    height: 26px;
    padding: 0;
    border-radius: 8px;
    background: var(--oled-card);
    border: 1px solid var(--oled-line);
    box-shadow: none;
    color: var(--oled-dim);
  }
  .toast-close:hover { color: var(--oled-ink); border-color: var(--oled-dim); filter: none; }
  .toast-close:active { transform: none; box-shadow: none; }

  .upload progress {
    height: 10px;
  }

  @keyframes toast-in {
    from { opacity: 0; transform: translateY(10px) scale(0.98); }
    to { opacity: 1; transform: translateY(0) scale(1); }
  }

  @media (max-width: 540px) {
    .toast-stack {
      right: 12px;
      bottom: calc(82px + env(safe-area-inset-bottom, 0px));
      width: calc(100vw - 24px);
    }
  }
</style>
