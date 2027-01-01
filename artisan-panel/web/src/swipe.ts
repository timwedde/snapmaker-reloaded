import type { Attachment } from 'svelte/attachments'

export type SwipeOptions = {
  disabled?: boolean
  preview: (index: number | null) => void
  commit: (index: number) => void
}

export function swipeSelect(getOptions: () => SwipeOptions): Attachment<HTMLElement> {
  return (node) => {
    let pointerId: number | null = null
    let currentIndex: number | null = null
    let suppressClick = false

    function indexAt(clientX: number): number | null {
      const buttons = Array.from(node.querySelectorAll<HTMLButtonElement>('button'))
      if (!buttons.length) return null
      for (let i = 0; i < buttons.length - 1; i++) {
        const a = buttons[i].getBoundingClientRect()
        const b = buttons[i + 1].getBoundingClientRect()
        if (clientX < (a.right + b.left) / 2) return i
      }
      return buttons.length - 1
    }

    function onPointerDown(e: PointerEvent) {
      const opts = getOptions()
      if (opts.disabled) return
      if (e.pointerType === 'mouse' && e.button !== 0) return
      const idx = indexAt(e.clientX)
      if (idx === null) return
      pointerId = e.pointerId
      currentIndex = idx
      suppressClick = false
      node.setPointerCapture(e.pointerId)
      opts.preview(idx)
    }

    function onPointerMove(e: PointerEvent) {
      if (pointerId !== e.pointerId) return
      const opts = getOptions()
      if (opts.disabled) {
        finish(e, false)
        return
      }
      const idx = indexAt(e.clientX)
      if (idx !== null && idx !== currentIndex) {
        currentIndex = idx
        suppressClick = true
        opts.preview(idx)
      }
    }

    function finish(e: PointerEvent, apply: boolean) {
      if (pointerId !== e.pointerId) return
      const opts = getOptions()
      const idx = currentIndex
      pointerId = null
      currentIndex = null
      if (node.hasPointerCapture(e.pointerId)) {
        node.releasePointerCapture(e.pointerId)
      }
      opts.preview(null)
      if (apply && idx !== null && !opts.disabled) {
        suppressClick = true
        opts.commit(idx)
      }
    }

    function onPointerUp(e: PointerEvent) { finish(e, true) }
    function onPointerCancel(e: PointerEvent) { finish(e, false) }
    function onClick(e: MouseEvent) {
      if (suppressClick) {
        suppressClick = false
        e.preventDefault()
        e.stopPropagation()
      }
    }

    node.addEventListener('pointerdown', onPointerDown)
    node.addEventListener('pointermove', onPointerMove)
    node.addEventListener('pointerup', onPointerUp)
    node.addEventListener('pointercancel', onPointerCancel)
    node.addEventListener('click', onClick, true)

    return () => {
      node.removeEventListener('pointerdown', onPointerDown)
      node.removeEventListener('pointermove', onPointerMove)
      node.removeEventListener('pointerup', onPointerUp)
      node.removeEventListener('pointercancel', onPointerCancel)
      node.removeEventListener('click', onClick, true)
    }
  }
}
