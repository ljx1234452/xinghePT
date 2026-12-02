export async function copyText(value: string): Promise<boolean> {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(value)
      return true
    } catch { /* Legacy WebViews may block the Clipboard API. */ }
  }
  const previous = document.activeElement
  const selection = document.getSelection()
  const range = selection?.rangeCount ? selection.getRangeAt(0).cloneRange() : undefined
  const field = document.createElement('textarea')
  field.value = value
  field.readOnly = true
  field.style.cssText = 'position:fixed;top:0;left:0;opacity:0;pointer-events:none'
  document.body.append(field)
  try {
    field.focus({ preventScroll: true })
    field.select()
    field.setSelectionRange(0, value.length)
    return document.execCommand('copy')
  } catch { return false }
  finally {
    field.remove()
    if (previous instanceof HTMLElement) previous.focus({ preventScroll: true })
    if (range && selection) {
      selection.removeAllRanges()
      selection.addRange(range)
    }
  }
}
