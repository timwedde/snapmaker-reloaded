// Keep the File in the browser so uploads do not copy the job into WASM memory.
const picker = document.querySelector('input[type=file]');
window.pickFile = () => picker.click();
window.forceCpu = () => new URLSearchParams(location.search).get('cpu') === '1';
window.panelReady = (notify) => {
  document.querySelector('#status').hidden = true;
  performance.mark('panel-ready');
  let uploading = false;
  function upload(files) {
    if (!files?.length || uploading) return;
    const file = files[0];
    if (files.length !== 1 || !/\.gcode$/i.test(file.name)) return notify('error', 'Choose one .gcode file.', 0);
    if (!file.size || file.size > 64 * 1024 * 1024) return notify('error', file.size ? 'Maximum file size is 64 MiB.' : 'The file is empty.', 0);

    uploading = true;
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload');
    xhr.responseType = 'json';
    xhr.timeout = 60000;
    notify('progress', file.name, 0);
    xhr.upload.onprogress = e => notify('progress', file.name, Math.round(100 * e.loaded / file.size));
    xhr.onloadend = () => {
      uploading = false;
      if (xhr.status === 200 && xhr.response?.bytes === file.size) notify('done', file.name, file.size);
      else notify('error', 'Upload failed · Try again', 0);
    };
    xhr.send(file);
  }
  picker.onchange = () => { upload(picker.files); picker.value = ''; };
  let over = false;
  function highlight(active) {
    if (active !== over && !uploading) {
      over = active;
      notify('over', '', Number(over));
    }
  }
  for (const type of ['dragenter', 'dragover', 'dragleave', 'drop']) {
    window.addEventListener(type, event => {
      event.preventDefault();
      event.stopImmediatePropagation();
      if (type === 'drop') {
        highlight(false);
        upload(event.dataTransfer.files);
      } else if (type !== 'dragleave' || !event.relatedTarget) highlight(type !== 'dragleave');
    }, true);
  }
};
