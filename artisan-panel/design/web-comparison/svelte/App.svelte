<script lang="ts">
  import { onMount, tick } from 'svelte';
  import helix from '../../../assets/helix.png';
  import { send } from './upload';

  let paused = $state(false);
  let standby = $state(false);
  let progress = $state(64);
  let target = $state(210);
  let actual = $state(210);
  let draft = $state<number>();
  let invalid = $derived(draft === undefined || !Number.isInteger(draft) || draft < 0 || draft > 300);
  let editor: HTMLDialogElement;
  let input: HTMLInputElement;
  let picker: HTMLInputElement;
  let files = $state([
    { name: 'Helix vase.gcode', size: '14.2 MB' },
    { name: 'Cable clip.gcode', size: '3.8 MB' },
    { name: 'Desk tray.gcode', size: '21.6 MB' }
  ]);
  let upload = $state<number | null>(null);
  let notice = $state('');
  let error = $state(false);
  let dragging = $state(false);
  let step = 0;

  onMount(() => {
    requestAnimationFrame(() => performance.mark('panel-ready'));
    const timer = setInterval(() => {
      if (!paused) progress = Math.min(100, progress + 1 / 80);
      const goal = Math.max(target, 24);
      const diff = goal - actual;
      actual += Math.sign(diff) * Math.min(3, Math.abs(diff));
      if (target >= 100 && !diff && ++step % 5 === 4) actual--;
    }, 1000);
    return () => clearInterval(timer);
  });

  async function openEditor() {
    draft = target;
    await tick();
    editor.showModal();
    input.focus();
    input.select();
  }

  function apply(event: SubmitEvent) {
    event.preventDefault();
    if (invalid || draft === undefined) return;
    target = draft;
    editor.close();
  }

  function size(bytes: number) {
    if (bytes < 1000) return bytes + ' B';
    if (bytes < 1e6) return (bytes / 1000).toFixed(1) + ' KB';
    return (bytes / 1e6).toFixed(1) + ' MB';
  }

  async function accept(list: FileList | null) {
    if (!list?.length || upload !== null) return;
    const file = list[0];
    error = true;
    if (list.length !== 1 || !/\.gcode$/i.test(file.name)) {
      notice = 'Choose one .gcode file.';
      return;
    }
    if (!file.size || file.size > 64 * 1024 * 1024) {
      notice = file.size ? 'Maximum file size is 64 MiB.' : 'The file is empty.';
      return;
    }
    error = false;
    upload = 0;
    notice = '';
    try {
      await send(file, fraction => upload = fraction);
      files.unshift({ name: file.name, size: size(file.size) });
      notice = 'Uploaded · ' + size(file.size);
    } catch (reason) {
      error = true;
      notice = reason instanceof Error ? reason.message : 'Upload failed.';
    } finally {
      upload = null;
    }
  }

  function drag(event: DragEvent) {
    if (!event.dataTransfer?.types.includes('Files')) return;
    event.preventDefault();
    dragging = true;
    event.dataTransfer.dropEffect = 'copy';
  }

  function drop(event: DragEvent) {
    event.preventDefault();
    dragging = false;
    if (!editor.open) void accept(event.dataTransfer?.files ?? null);
  }
</script>

<svelte:window ondragover={drag} ondragleave={e => { if (!e.relatedTarget) dragging = false; }} ondrop={drop} />

<main>
  <header>
    <h1>Artisan A400</h1>
    <span class="online mono"><i></i>Online</span>
  </header>

  <div class="columns">
    <section class="job" aria-label="Active print">
      <div class="display">
        <div class="status mono">
          <span class={{paused}}><i></i>{progress >= 100 ? 'Complete' : paused ? 'Paused' : 'Printing'}</span>
          <span>Inner bed</span>
        </div>
        <div class="preview">
          <img src={helix} alt="Helix vase" draggable="false" />
          <div class="details">
            <h2>Helix vase.gcode</h2>
            <strong class="percent mono">{Math.floor(progress)}%</strong>
            <progress class={{paused}} value={progress} max="100" aria-label="Print progress"></progress>
            <div class="material">
              <b>{Math.ceil((100 - progress) * 4 / 3)} min left</b>
              <span class="mono">PLA · 84 g</span>
            </div>
          </div>
        </div>
        <dl class="readings mono">
          {#each [['Left nozzle', actual, target], ['Right nozzle', 24, 0], ['Bed', 60, 60]] as [label, current, goal]}
            <div><dt>{label}</dt><dd>{current}°<span> / {goal ? goal + '°' : 'Off'}</span></dd></div>
          {/each}
        </dl>
      </div>
      <div class="controls">
        <button class="dark" disabled={progress >= 100} onclick={() => paused = !paused}>
          <i class={{active: paused}}></i>{paused ? 'Resume' : 'Pause'}
        </button>
        <button class="orange" onclick={openEditor}><i></i>Set nozzle</button>
        <button role="switch" aria-checked={standby} onclick={() => standby = !standby}>
          <i class={{lit: standby}}></i>Auto standby
        </button>
      </div>
    </section>

    <section class="library" aria-label="Files">
      <div class="file-title">
        <h2>Files</h2>
        <input bind:this={picker} type="file" accept=".gcode" hidden onchange={() => {
          void accept(picker.files);
          picker.value = '';
        }} />
        <button class="orange" disabled={upload !== null} onclick={() => picker.click()}>Browse</button>
      </div>
      <div class={{drop: true, dragging, error}} aria-live="polite">
        {#if upload !== null}
          <b>Uploading · {Math.round(upload * 100)}%</b>
          <progress value={upload} max="1" aria-label="Upload progress"></progress>
        {:else}
          <b>{dragging ? 'Release to upload' : notice || 'Drop a .gcode file here'}</b>
          <small class="mono">G-CODE · 64 MiB MAX</small>
        {/if}
      </div>
      <ul>
        {#each files as file}
          <li><b title={file.name}>{file.name}</b><span class="mono">{file.size}</span></li>
        {/each}
      </ul>
    </section>
  </div>
</main>

<dialog bind:this={editor} aria-labelledby="modal-title">
  <form onsubmit={apply} novalidate>
    <h2 id="modal-title"><label for="target">Left nozzle target</label></h2>
    <input id="target" bind:this={input} type="number" bind:value={draft}
      aria-label="Left nozzle target" aria-describedby="range" aria-invalid={invalid}
      min="0" max="300" step="1" inputmode="numeric" required />
    <small id="range" class={{error: invalid}}>{invalid ? 'Enter a whole number from 0 to 300.' : '0 turns the heater off · 300 °C max'}</small>
    <div class="actions">
      <button type="button" onclick={() => editor.close()}>Cancel</button>
      <button class="orange" disabled={invalid}>Apply</button>
    </div>
  </form>
</dialog>
