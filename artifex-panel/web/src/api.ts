export type Heater = { temperature: number; target: number }
export type Status = {
  print_stats: { filename: string; state: string; print_duration: number; message: string }
  virtual_sdcard: { progress: number }
  webhooks: { state: string; state_message: string }
  toolhead: { extruder: string; position: number[] | null; homed_axes: string }
  artisan: {
    usb: boolean
    estimated_time: number | null
    remaining_time?: number | null
    whole_bed: boolean
    busy: boolean
    phase: string
    controls_ready: boolean
    has_light: boolean
    brightness: number | null
    mesh_available: boolean
    z_offsets: number[]
    auto_standby: boolean
    panel_version: string
    machine_name?: string
    panel_dark?: boolean
    jog_speed?: [number, number]
    idle_minutes?: number
    standby_default?: boolean
    standby_delay?: number
    can_standby_now?: boolean
    startup_video?: boolean | null
    firmware?: string | null
    wifi_ssid?: string
    wifi_ip?: string
    files_revision?: number
  }
  extruder: Heater
  extruder1: Heater
  heater_bed: Heater
}
export type Entry = { filename: string; size: number; modified: number }
export type Folder = {
  dirs: { dirname: string }[]
  files: Entry[]
  disk_usage: { free: number }
}
export type Details = Entry & {
  estimated_time: number | null
  filament_weight_total: number | null
  filament_type: string | null
  layer_count: number | null
  bed_temperature: number | null
  nozzle_temperature: number | null
}

const objects: Record<keyof Status, null> = {
  print_stats: null, virtual_sdcard: null, webhooks: null, toolhead: null,
  artisan: null, extruder: null, extruder1: null, heater_bed: null,
}

export const basename = (path: string) => path.slice(path.lastIndexOf('/') + 1)
export const displayName = (path: string) => basename(path).replace(/\.(gcode|gco)$/i, '')
export function duration(seconds: number | null) {
  if (seconds == null || !Number.isFinite(seconds)) return '—'
  const minutes = Math.floor(seconds / 60)
  return minutes >= 60 ? Math.floor(minutes / 60) + 'h ' + minutes % 60 + 'm'
    : minutes ? minutes + 'm ' + Math.floor(seconds % 60) + 's' : Math.floor(seconds) + 's'
}

export function bytes(n: number) {
  const scale = n ? Math.min(3, Math.floor(Math.log(n) / Math.log(1024))) : 0
  return (n / 1024 ** scale).toFixed(scale && n < 100 * 1024 ** scale ? 1 : 0) +
    ' ' + ['B', 'KB', 'MB', 'GB'][scale]
}

export class Panel {
  private ws?: WebSocket
  private lifetime = new AbortController()
  // Slicer webviews add X-API-Key independently to fetch and sometimes XHR.
  // Keep the dashboard credential separate, including for manual sign-in.
  private authorization: string
  constructor(private credential: {api_key:string} | {access_token:string}, private unauthorized: () => void) {
    this.authorization = 'Bearer ' + ('api_key' in credential ? credential.api_key : credential.access_token)
  }

  close() {
    this.lifetime.abort()
  }

  holdJog(mask: number, percent: number): boolean {
    if (this.ws?.readyState !== WebSocket.OPEN) return false
    this.ws.send(JSON.stringify({
      jsonrpc: '2.0',
      method: 'artisan.hold_jog',
      params: { mask, percent },
    }))
    return true
  }

  async request<T = unknown>(path: string, method = 'GET', data?: unknown): Promise<T> {
    const response = await fetch(path, {
      method,
      signal: this.lifetime.signal,
      headers: { Authorization: this.authorization, ...(data ? {'Content-Type': 'application/json'} : {}) },
      body: JSON.stringify(data),
      redirect: 'error',
    })
    if (response.status === 401) this.unauthorized()
    const value = await response.json().catch(() => null)
    if (!response.ok || !value) throw new Error(value?.error?.message || 'Request failed (' + response.status + ')')
    return value.result
  }

  // The printer has two reader slots. Leave one available for directory and metadata requests.
  private nextThumbnail: Promise<unknown> = Promise.resolve()
  thumbnail(path: string, signal: AbortSignal) {
    const pending = this.nextThumbnail.then(async () => {
      if (signal.aborted || this.lifetime.signal.aborted) return
      const response = await fetch('/server/files/thumbnail?filename=' + encodeURIComponent(path), {
        signal, headers: { Authorization: this.authorization }, redirect: 'error',
      })
      if (response.status === 401) this.unauthorized()
      if (response.ok) return response.blob()
    })
    this.nextThumbnail = pending.catch(() => {})
    return pending
  }

  upload(file: File, path: string, progress: (percent: number) => void): Promise<string> {
    const form = new FormData()
    form.set('root', 'gcodes')
    form.set('path', path)
    form.set('print', 'false')
    form.set('file', file)
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest()
      const abort = () => xhr.abort()
      this.lifetime.signal.addEventListener('abort', abort, { once: true })
      xhr.onloadend = () => this.lifetime.signal.removeEventListener('abort', abort)
      xhr.open('POST', '/server/files/upload')
      xhr.setRequestHeader('Authorization', this.authorization)
      xhr.responseType = 'json'
      xhr.upload.onprogress = e => { if (e.lengthComputable) progress(Math.round(e.loaded / e.total * 100)) }
      xhr.onload = () => {
        if (xhr.status === 401) this.unauthorized()
        if (xhr.status === 201 && xhr.response?.item?.path) resolve(xhr.response.item.path)
        else reject(new Error(xhr.response?.error?.message || 'Upload failed (' + xhr.status + ')'))
      }
      xhr.onerror = xhr.onabort = () => reject(new Error('Upload interrupted. Refresh Files before retrying.'))
      xhr.send(form)
    })
  }

  subscribe(onStatus: (value: Status) => void, offline: () => void) {
    const { signal } = this.lifetime
    let retry = 1000
    const connect = () => {
      if (signal.aborted) return
      const ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/websocket')
      this.ws = ws
      const close = () => ws.close()
      signal.addEventListener('abort', close, { once: true })
      function call(id: number, method: string, params = {}) {
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
      }
      let status: Status
      let last = Date.now()
      const heartbeat = setInterval(() => {
        if (Date.now() - last > 35000) close()
        else if (ws.readyState === WebSocket.OPEN) call(3, 'server.info')
      }, 15000)
      ws.onopen = () => call(1, 'server.connection.identify', this.credential)
      ws.onmessage = event => {
        if (signal.aborted) return
        last = Date.now()
        const {id, result, method, params, error} = JSON.parse(event.data)
        if (error?.code === 401) return this.unauthorized()
        if (error) return close()
        if (id === 1) call(2, 'printer.objects.subscribe', {objects})
        if (id === 2) {
          retry = 1000
          status = result.status
          onStatus(status)
        }
        if (method === 'notify_status_update' && status) {
          const delta = params[0]
          for (const name of Object.keys(objects) as (keyof Status)[]) {
            if (delta[name]) status = { ...status, [name]: { ...status[name], ...delta[name] } }
          }
          onStatus(status)
        }
      }
      ws.onclose = () => {
        if (this.ws === ws) this.ws = undefined
        clearInterval(heartbeat)
        signal.removeEventListener('abort', close)
        if (signal.aborted) return
        offline()
        setTimeout(connect, retry)
        retry = Math.min(10000, retry * 2)
      }
    }
    connect()
  }
}
