export type ToastTone = 'error' | 'warn' | 'info'
export type Toast = {
  id: number
  title: string
  message: string
  tone: ToastTone
}
export type UploadState = {
  name: string
  progress: number
}

let nextId = 1
const timers = new Map<number, ReturnType<typeof setTimeout>>()

class NotificationStore {
  toasts = $state<Toast[]>([])
  upload = $state<UploadState | null>(null)

  push(message: string, tone: ToastTone = 'error', title = 'PANEL MESSAGE') {
    const clean = message.trim()
    if (!clean) return
    const existing = this.toasts.find((t) => t.message === clean && t.tone === tone)
    if (existing) {
      this.schedule(existing.id)
      return
    }
    const id = nextId++
    this.toasts = [...this.toasts.slice(-3), { id, title, message: clean, tone }]
    this.schedule(id)
  }

  dismiss(id: number) {
    const timer = timers.get(id)
    if (timer) {
      clearTimeout(timer)
      timers.delete(id)
    }
    this.toasts = this.toasts.filter((t) => t.id !== id)
  }

  clear() {
    for (const timer of timers.values()) clearTimeout(timer)
    timers.clear()
    this.toasts = []
  }

  private schedule(id: number) {
    const prev = timers.get(id)
    if (prev) clearTimeout(prev)
    timers.set(
      id,
      setTimeout(() => {
        timers.delete(id)
        this.toasts = this.toasts.filter((t) => t.id !== id)
      }, 8000),
    )
  }
}

export const notifications = new NotificationStore()
export const notify = (message: string, tone: ToastTone = 'error', title = 'PANEL MESSAGE') =>
  notifications.push(message, tone, title)
