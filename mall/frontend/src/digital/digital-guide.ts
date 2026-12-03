export type GuideTone = 'blue' | 'green' | 'red' | 'warning' | 'neutral'

export interface GuideOverviewItem {
  anchor: string
  badge: string
  label: string
  summary: string
  tone?: GuideTone
}

export interface GuideAlert {
  tone?: 'warning' | 'danger' | 'info'
  title: string
  body?: string
  bullets?: string[]
}

export interface SummaryListBlock {
  type: 'summary_list'
  title?: string
  tone?: GuideTone
  items: Array<{ icon: 'check' | 'cross' | 'warn' | 'info'; text: string }>
}

export interface CalloutBlock {
  type: 'callout'
  title: string
  tone?: GuideTone
  paragraphs?: string[]
  bullets?: string[]
}

export interface DeliveryFormatBlock {
  type: 'delivery_format'
  title: string
  template: string
  notes?: string[]
}

export interface StepsBlock {
  type: 'steps'
  title?: string
  items: Array<{ step: string; title: string; detail: string }>
}

export interface TableBlock {
  type: 'table'
  title?: string
  tone?: GuideTone
  columns: string[]
  rows: string[][]
}

export interface AccordionBlock {
  type: 'accordion'
  title?: string
  defaultOpenCount?: number
  items: Array<{ question: string; answer: string }>
}

export type GuideBlock =
  | SummaryListBlock
  | CalloutBlock
  | DeliveryFormatBlock
  | StepsBlock
  | TableBlock
  | AccordionBlock

export interface GuideSection {
  id: string
  badge?: string
  title: string
  subtitle?: string
  tone?: GuideTone
  blocks: GuideBlock[]
}

export interface DigitalGuideV1 {
  kind: 'digital_guide_v1'
  overview?: {
    title: string
    items: GuideOverviewItem[]
  }
  alerts?: GuideAlert[]
  sections: GuideSection[]
}

function asString(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

function asStringArray(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string' && item.length > 0) : []
}

function normalizeTone(value: unknown, fallback: GuideTone = 'neutral'): GuideTone {
  return value === 'blue' || value === 'green' || value === 'red' || value === 'warning' || value === 'neutral'
    ? value
    : fallback
}

function parseBlock(raw: unknown): GuideBlock | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const obj = raw as Record<string, unknown>
  switch (obj.type) {
    case 'summary_list': {
      const items = Array.isArray(obj.items)
        ? obj.items
            .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
            .map(item => ({
              icon: (item.icon === 'check' || item.icon === 'cross' || item.icon === 'warn' || item.icon === 'info'
                ? item.icon
                : 'info') as 'check' | 'cross' | 'warn' | 'info',
              text: asString(item.text),
            }))
            .filter(item => item.text.length > 0)
        : []
      return items.length ? { type: 'summary_list', title: asString(obj.title) || undefined, tone: normalizeTone(obj.tone), items } : null
    }
    case 'callout': {
      const title = asString(obj.title)
      const paragraphs = asStringArray(obj.paragraphs)
      const bullets = asStringArray(obj.bullets)
      return title && (paragraphs.length || bullets.length)
        ? { type: 'callout', title, tone: normalizeTone(obj.tone), paragraphs, bullets }
        : null
    }
    case 'delivery_format': {
      const title = asString(obj.title)
      const template = asString(obj.template)
      const notes = asStringArray(obj.notes)
      return title && template ? { type: 'delivery_format', title, template, notes } : null
    }
    case 'steps': {
      const items = Array.isArray(obj.items)
        ? obj.items
            .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
            .map((item, idx) => ({
              step: asString(item.step) || String(idx + 1),
              title: asString(item.title),
              detail: asString(item.detail),
            }))
            .filter(item => item.title.length > 0 || item.detail.length > 0)
        : []
      return items.length ? { type: 'steps', title: asString(obj.title) || undefined, items } : null
    }
    case 'table': {
      const columns = asStringArray(obj.columns)
      const rows = Array.isArray(obj.rows)
        ? obj.rows
            .filter((row): row is unknown[] => Array.isArray(row))
            .map(row => row.map(cell => (typeof cell === 'string' || typeof cell === 'number' ? String(cell) : '')))
            .filter(row => row.some(cell => cell.length > 0))
        : []
      return columns.length && rows.length
        ? { type: 'table', title: asString(obj.title) || undefined, tone: normalizeTone(obj.tone), columns, rows }
        : null
    }
    case 'accordion': {
      const items = Array.isArray(obj.items)
        ? obj.items
            .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
            .map(item => ({
              question: asString(item.question),
              answer: asString(item.answer),
            }))
            .filter(item => item.question.length > 0 && item.answer.length > 0)
        : []
      const defaultOpenCount = typeof obj.defaultOpenCount === 'number' && obj.defaultOpenCount >= 0 ? obj.defaultOpenCount : 0
      return items.length ? { type: 'accordion', title: asString(obj.title) || undefined, defaultOpenCount, items } : null
    }
    default:
      return null
  }
}

export function parseDigitalGuide(raw?: string | null): DigitalGuideV1 | null {
  const trimmed = raw?.trim()
  if (!trimmed || !trimmed.startsWith('{')) return null
  try {
    const parsed = JSON.parse(trimmed) as Record<string, unknown>
    if (!parsed || typeof parsed !== 'object' || parsed.kind !== 'digital_guide_v1') return null
    if (!Array.isArray(parsed.sections)) return null

    const sections: GuideSection[] = parsed.sections
      .filter((sec): sec is Record<string, unknown> => Boolean(sec && typeof sec === 'object'))
      .map((sec, index) => {
        const blocks = Array.isArray(sec.blocks)
          ? sec.blocks.map(parseBlock).filter((block): block is GuideBlock => block !== null)
          : []
        return {
          id: asString(sec.id) || `section-${index + 1}`,
          badge: asString(sec.badge) || undefined,
          title: asString(sec.title),
          subtitle: asString(sec.subtitle) || undefined,
          tone: normalizeTone(sec.tone, 'blue'),
          blocks,
        }
      })
      .filter(sec => sec.title.length > 0 && sec.blocks.length > 0)

    if (!sections.length) return null

    const rawOverview = parsed.overview && typeof parsed.overview === 'object' && !Array.isArray(parsed.overview)
      ? (parsed.overview as Record<string, unknown>)
      : undefined
    const overviewItems = rawOverview && Array.isArray(rawOverview.items)
      ? rawOverview.items
          .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
          .map(item => ({
            anchor: asString(item.anchor),
            badge: asString(item.badge),
            label: asString(item.label),
            summary: asString(item.summary),
            tone: normalizeTone(item.tone),
          }))
          .filter(item => item.anchor && item.label)
      : []

    const alerts: GuideAlert[] = Array.isArray(parsed.alerts)
      ? parsed.alerts
          .filter((alert): alert is Record<string, unknown> => Boolean(alert && typeof alert === 'object'))
          .map(alert => ({
            tone: (alert.tone === 'warning' || alert.tone === 'danger' || alert.tone === 'info' ? alert.tone : 'warning') as
              'warning' | 'danger' | 'info',
            title: asString(alert.title),
            body: asString(alert.body) || undefined,
            bullets: asStringArray(alert.bullets),
          }))
          .filter(alert => alert.title.length > 0)
      : []

    return {
      kind: 'digital_guide_v1',
      overview: rawOverview && overviewItems.length ? { title: asString(rawOverview.title) || '内容导览', items: overviewItems } : undefined,
      alerts: alerts.length ? alerts : undefined,
      sections,
    }
  } catch {
    return null
  }
}
