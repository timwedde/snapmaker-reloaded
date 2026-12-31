export function send(file: File, progress: (fraction: number) => void): Promise<void> {
  const request = new XMLHttpRequest();
  return new Promise((resolve, reject) => {
    request.open('POST', '/upload');
    request.responseType = 'json';
    request.timeout = 60_000;
    request.upload.onprogress = e => progress(e.loaded / file.size);
    request.onerror = request.ontimeout = () => reject(new Error('Upload interrupted. Try again.'));
    request.onload = () => {
      if (request.status === 200 && request.response?.bytes === file.size) resolve();
      else reject(new Error('Upload failed. Try again.'));
    };
    request.send(file);
  });
}
