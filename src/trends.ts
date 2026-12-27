// 可复现趋势口径（trend_v1 / training_v1）。所有日历按请求时区（默认 Asia/Shanghai）的自然日计算。

import type { ToolContext, ToolOutcome } from './mcp'
import { parseRange, type Range, readSnapshot, resolveProfile, VISIBLE } from './queries'
import { addDays, isoInZone, KtError, localDate, zonedMidnight } from './util'
import { readStoredEntry, type StoredEntry } from './workouts'

export const BODY_FORMULA_VERSION = 'trend_v1'
export const TRAINING_FORMULA_VERSION = 'training_v1'
const MAX_POINTS = 1000
const TRAINING_TOTALS_PER_PERIOD = 7
const POINTS_PER_SERIES = 4
const MAX_DAYS = { day: 366, week: 104 * 7, month: 60 * 31 } as const
type Interval = keyof typeof MAX_DAYS

export interface TrendPoint {
  period_start: string
  period_end: string
  group_key: string
  metric: string
  value: number | null
  unit: string
  samples: number
  valid_days: number
  missing_count: number
  quality_flags: string[]
}

// ───────────── 日历 ─────────────
export const median = (values: number[]): number => {
  const sorted = [...values].sort((a, b) => a - b)
  const mid = Math.floor(sorted.length / 2)
  return sorted.length % 2
    ? (sorted[mid] as number)
    : ((sorted[mid - 1] as number) + (sorted[mid] as number)) / 2
}
const mean = (values: number[]) => values.reduce((a, b) => a + b, 0) / values.length

const weekday = (date: string) => {
  const [y, m, d] = date.split('-').map(Number) as [number, number, number]
  return (new Date(Date.UTC(y, m - 1, d)).getUTCDay() + 6) % 7 // 周一 = 0
}

function periodStartDate(date: string, interval: Interval): string {
  if (interval === 'week') return addDays(date, -weekday(date))
  if (interval === 'month') return `${date.slice(0, 7)}-01`
  return date
}

function nextPeriodDate(start: string, interval: Interval): string {
  if (interval === 'day') return addDays(start, 1)
  if (interval === 'week') return addDays(start, 7)
  const [y, m] = start.split('-').map(Number) as [number, number]
  return m === 12 ? `${y + 1}-01-01` : `${y}-${String(m + 1).padStart(2, '0')}-01`
}

interface Period {
  startDate: string
  endDate: string
  startMs: number
  endMs: number
  clipped: boolean
  period_start: string
  period_end: string
}

/** 按日历切周期（周从周一开始），与请求区间 [start,end) 求交；被截断的周期标 partial_period。 */
export function periods(range: Range, interval: Interval): Period[] {
  const out: Period[] = []
  let cursor = periodStartDate(localDate(range.startMs, range.timezone), interval)
  let calStart = zonedMidnight(cursor, range.timezone)
  while (calStart < range.endMs) {
    const next = nextPeriodDate(cursor, interval)
    const calEnd = zonedMidnight(next, range.timezone)
    const startMs = Math.max(calStart, range.startMs)
    const endMs = Math.min(calEnd, range.endMs)
    if (startMs < endMs) {
      out.push({
        startDate: cursor,
        endDate: next,
        startMs,
        endMs,
        clipped: startMs !== calStart || endMs !== calEnd,
        period_start: isoInZone(startMs, range.timezone),
        period_end: isoInZone(endMs, range.timezone),
      })
    }
    cursor = next
    calStart = calEnd
  }
  return out
}

function parseTrendRange(args: { start: string; end: string; timezone?: string; interval?: Interval }) {
  const interval = args.interval ?? 'week'
  const range = parseRange(args, MAX_DAYS[interval])
  return { interval, range }
}

const point = (p: Period, rest: Omit<TrendPoint, 'period_start' | 'period_end'>) => ({
  period_start: p.period_start,
  period_end: p.period_end,
  ...rest,
})

// ───────────── 体测趋势 ─────────────
export const BODY_METRICS = ['weight_kg', 'body_fat_pct', 'fat_mass_kg', 'fat_free_mass_kg'] as const
type BodyMetric = (typeof BODY_METRICS)[number]
const BODY_UNITS: Record<BodyMetric, string> = {
  weight_kg: 'kg',
  body_fat_pct: '%',
  fat_mass_kg: 'kg',
  fat_free_mass_kg: 'kg',
}

export interface BodySample {
  measuredMs: number
  weightKg: number | null
  bodyFatPct: number | null
}

/**
 * 单次测量先算派生值（fat_mass = weight × bfr / 100）。缺 bfr 或 bfr≤0（仅称重、未测体脂）时，
 * 体脂率与派生值都不参与聚合、不以 0 填补；raw 与索引仍保留原值 0。
 */
function sampleValue(sample: BodySample, metric: BodyMetric): number | null {
  const { weightKg: w, bodyFatPct: f } = sample
  if (metric === 'weight_kg') return w
  if (f === null || f <= 0) return null
  if (metric === 'body_fat_pct') return f
  if (w === null) return null
  const fat = (w * f) / 100
  return metric === 'fat_mass_kg' ? fat : w - fat
}

function lookbackDate(start: string, interval: Interval): string {
  if (interval === 'month') return periodStartDate(addDays(start, -1), 'month')
  return addDays(start, interval === 'day' ? -6 : -7)
}

export function computeBodyTrend(
  samples: BodySample[],
  range: Range,
  interval: Interval,
  metrics: readonly BodyMetric[],
  windows = periods(range, interval),
): TrendPoint[] {
  const tz = range.timezone
  // 各指标与重叠窗口共享同一批测量的本地日期。
  const dated = samples.map((s) => ({ sample: s, day: localDate(s.measuredMs, tz) }))
  // 窗口 [from,to) 内：先按自然日取中位数，再对有数据的日等权平均；缺该指标的测量计入 missing。
  const windowStats = (metric: BodyMetric, fromMs: number, toMs: number) => {
    const byDay = new Map<string, number[]>()
    let missing = 0
    let count = 0
    for (const { sample: s, day } of dated) {
      if (s.measuredMs < fromMs || s.measuredMs >= toMs) continue
      const v = sampleValue(s, metric)
      if (v === null) {
        missing++
        continue
      }
      const values = byDay.get(day)
      if (values) values.push(v)
      else byDay.set(day, [v])
      count++
    }
    const medians = [...byDay.values()].map(median)
    return { value: medians.length ? mean(medians) : null, days: medians.length, samples: count, missing }
  }

  const out: TrendPoint[] = []
  for (const period of windows) {
    const from = zonedMidnight(lookbackDate(period.startDate, interval), tz)
    const to = interval === 'day' ? period.endMs : zonedMidnight(period.startDate, tz)
    for (const metric of metrics) {
      const unit = BODY_UNITS[metric]
      const flags = period.clipped ? ['partial_period'] : []
      const current = windowStats(metric, period.startMs, period.endMs)
      if (current.days === 0) flags.push('no_data')
      out.push(
        point(period, {
          group_key: 'period',
          metric,
          value: current.value,
          unit,
          samples: current.samples,
          valid_days: current.days,
          missing_count: current.missing,
          quality_flags: flags,
        }),
      )
      if (interval === 'day') {
        // 7 日均线：最近 7 个日历日（含当日）中有数据日的均值，不是最近 7 次测量。
        const ma = windowStats(metric, from, to)
        out.push(
          point(period, {
            group_key: 'ma7',
            metric,
            value: ma.value,
            unit,
            samples: ma.samples,
            valid_days: ma.days,
            missing_count: ma.missing,
            quality_flags: ma.days < 4 ? ['sparse_window'] : [],
          }),
        )
      } else {
        // 环比：与上一个完整日历周期的等权日均值比较。
        const prev = windowStats(metric, from, to)
        const change = current.value !== null && prev.value !== null ? current.value - prev.value : null
        const pct =
          change !== null && prev.value !== null && prev.value !== 0 ? (change / prev.value) * 100 : null
        const base = {
          samples: current.samples,
          valid_days: current.days,
          missing_count: current.missing,
          quality_flags: [
            ...flags,
            `previous_valid_days:${prev.days}`,
            ...(prev.value === 0 ? ['previous_zero'] : []),
          ],
        }
        out.push(point(period, { ...base, group_key: 'pop_change', metric, value: change, unit }))
        out.push(point(period, { ...base, group_key: 'pop_change_pct', metric, value: pct, unit: '%' }))
      }
    }
  }
  return out
}

async function bodySamples(ctx: ToolContext, fromMs: number, toMs: number, profileRef?: string) {
  const db = ctx.env.DB
  const snap = await readSnapshot(db, ctx.ownerId, ctx.deps.now())
  const profile = await resolveProfile(db, ctx.ownerId, profileRef)
  const rows = await db
    .prepare(
      `SELECT v.measured_at, v.metrics_json FROM raw_record_versions v WHERE ${VISIBLE} AND v.owner_id = ?2
       AND v.dataset = 'weight' AND v.is_deleted = 0 AND v.measured_at >= ?3 AND v.measured_at < ?4
       ${profile ? 'AND v.profile_ref = ?5' : 'AND ?5 IS NULL'}`,
    )
    .bind(snap.generation, ctx.ownerId, Math.floor(fromMs / 1000), Math.ceil(toMs / 1000), profile)
    .all<{ measured_at: number; metrics_json: string }>()
  const samples: BodySample[] = rows.results
    .map((r) => {
      const m = JSON.parse(r.metrics_json) as Record<string, number | null>
      return {
        measuredMs: r.measured_at * 1000,
        weightKg: m.weight_kg ?? null,
        bodyFatPct: m.body_fat_pct ?? null,
      }
    })
    .filter((s) => s.measuredMs >= fromMs && s.measuredMs < toMs)
  return { snap, samples }
}

const lookbackStart = (range: Range, interval: Interval) => {
  const first = periodStartDate(localDate(range.startMs, range.timezone), interval)
  const back = lookbackDate(first, interval)
  return Math.min(range.startMs, zonedMidnight(back, range.timezone))
}

function assertPointBudget(count: number) {
  if (count > MAX_POINTS) throw new KtError('INVALID_RANGE', { category: 'too_many_points' })
}

interface BodyTrendArgs {
  start: string
  end: string
  timezone?: string
  interval?: Interval
  profile_ref?: string
  metrics?: BodyMetric[]
  cursor?: string
}

export async function getTrend(args: BodyTrendArgs, ctx: ToolContext): Promise<ToolOutcome> {
  if (args.cursor) throw new KtError('CURSOR_INVALID')
  const { interval, range } = parseTrendRange(args)
  const metrics = args.metrics ?? BODY_METRICS
  const windows = periods(range, interval)
  assertPointBudget(windows.length * metrics.length * (interval === 'day' ? 2 : 3))
  const { snap, samples } = await bodySamples(
    ctx,
    lookbackStart(range, interval),
    range.endMs,
    args.profile_ref,
  )
  const points = computeBodyTrend(samples, range, interval, metrics, windows)
  return {
    data: {
      start: isoInZone(range.startMs, range.timezone),
      end: isoInZone(range.endMs, range.timezone),
      interval,
      timezone: range.timezone,
      formula_version: BODY_FORMULA_VERSION,
      points,
    },
    stale: snap.stale,
    syncedAt: snap.syncedAt,
    summary: `体测趋势 ${points.length} 个点（${interval}，${range.timezone}）。观察结果，不作因果或医疗判断。`,
  }
}

// ───────────── 训练趋势 ─────────────
export interface TrainingEntry {
  sessionId: string
  sessionOpen: boolean
  sessionFacility: string | null
  occurredMs: number
  entry: StoredEntry
}

const normalizeName = (text: string) => text.normalize('NFKC').trim().toLowerCase().replace(/\s+/g, ' ')

function seriesField(value: string): string {
  return value
    .replaceAll('%', '%25')
    .replaceAll('|', '%7C')
    .replace(/^unknown_(?=facility$|equipment@)/, 'unknown%5F')
}

/** 力量序列键：动作 + 场馆 + 器械 + 负重口径。器械未知时附会话 ID，绝不把未知器械合并成同一条曲线。 */
export function seriesKey(item: TrainingEntry, basis: string): { key: string; flags: string[] } {
  const e = item.entry
  const exercise = e.exercise_id ?? normalizeName(e.exercise_name_raw)
  const facilityKnown = e.facility ?? item.sessionFacility
  const facility = facilityKnown ?? 'unknown_facility'
  const equipmentKnown = e.equipment_ref ?? (e.equipment_label ? normalizeName(e.equipment_label) : null)
  const equipment = equipmentKnown ?? `unknown_equipment@${item.sessionId}`
  const flags = equipmentKnown ? [] : ['equipment_unknown_not_comparable']
  const place = facilityKnown == null ? facility : seriesField(facility)
  const device = equipmentKnown == null ? equipment : seriesField(equipment)
  const key = `series:${seriesField(exercise)}|${place}|${device}|${basis}`
  if (key.length <= 128) return { key, flags }
  // 超长时用完整键的 64 位哈希，绝不截断（截断会把尾部的器械/会话丢掉、把不同序列合并）；可读部分放进标记。
  const label = (name: string, value: string) => `${name}:${value}`.slice(0, 128)
  return {
    key: `series:h:${fnv64(key)}`,
    flags: [
      ...flags,
      label('exercise', exercise),
      label('facility', facility),
      label('equipment', equipment),
      label('basis', basis),
    ],
  }
}

/** 64 位 FNV-1a（两个不同偏移的 32 位 FNV 拼接），只用于生成稳定分组键，不作安全用途。 */
function fnv64(text: string): string {
  let a = 0x811c9dc5
  let b = 0x01000193 ^ 0x9e3779b9
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i)
    a = Math.imul(a ^ c, 0x01000193) >>> 0
    b = Math.imul(b ^ c, 0x01000193) >>> 0
  }
  return a.toString(16).padStart(8, '0') + b.toString(16).padStart(8, '0')
}

const epley = (kg: number, reps: number) =>
  reps === 1 ? kg : reps >= 2 && reps <= 10 ? kg * (1 + reps / 30) : null

export function computeTrainingTrend(
  items: TrainingEntry[],
  range: Range,
  interval: Interval,
  includeSeries: boolean,
  windows = periods(range, interval),
): TrendPoint[] {
  const tz = range.timezone
  const out: TrendPoint[] = []
  let pointCount = windows.length * TRAINING_TOTALS_PER_PERIOD
  assertPointBudget(pointCount)
  for (const period of windows) {
    const inPeriod = items.filter((i) => i.occurredMs >= period.startMs && i.occurredMs < period.endMs)
    const base = period.clipped ? ['partial_period'] : []
    const days = new Set<string>()
    const sessions = new Set<string>()
    let hasOpenSession = false

    let workingSets = 0
    let warmupSets = 0
    const workingDays = new Set<string>()
    const warmupDays = new Set<string>()
    let volume = 0
    let volumeSets = 0
    let volumeMissing = 0
    let cardioSeconds = 0
    let cardioSegments = 0
    let durationSamples = 0
    let distanceSamples = 0
    let cardioDistance = 0
    const volumeDays = new Set<string>()
    const durationDays = new Set<string>()
    const distanceDays = new Set<string>()
    const series = new Map<
      string,
      {
        flags: Set<string>
        volume: number
        sets: number
        best: number | null
        e1rm: number | null
        days: Set<string>
        loadSets: number
        loadDays: Set<string>
        estimateSets: number
        estimateDays: Set<string>
      }
    >()

    for (const item of inPeriod) {
      const day = localDate(item.occurredMs, tz)
      days.add(day)
      sessions.add(item.sessionId)
      hasOpenSession ||= item.sessionOpen
      const e = item.entry
      e.sets.forEach((set, index) => {
        const norm = e.normalized_sets[index]
        if (e.category === 'cardio') {
          cardioSegments++
          if (set.duration_seconds !== undefined) {
            cardioSeconds += set.duration_seconds
            durationSamples++
            durationDays.add(day)
          }
          if (norm?.distance_m != null) {
            cardioDistance += norm.distance_m
            distanceSamples++
            distanceDays.add(day)
          }
          return
        }
        if (e.category !== 'strength') return
        if (set.set_type === 'warmup') {
          warmupSets++
          warmupDays.add(day)
          return
        }
        workingSets++
        workingDays.add(day)
        const basis = set.load_basis ?? 'unspecified'
        const kg = norm?.load_kg ?? null
        const reps = set.reps ?? null
        const externalLoad = basis === 'unspecified' || basis === 'total_external'
        const measurable = kg !== null && reps !== null && reps > 0
        if (externalLoad) {
          if (measurable) {
            volume += kg * reps
            volumeSets++
            volumeDays.add(day)
          } else volumeMissing++
        }
        if (!includeSeries) return
        const { key, flags } = seriesKey(item, basis)
        const existing = series.get(key)
        if (!existing) {
          pointCount += POINTS_PER_SERIES
          assertPointBudget(pointCount)
        }
        const s = existing ?? {
          flags: new Set<string>(),
          volume: 0,
          sets: 0,
          best: null,
          e1rm: null,
          days: new Set<string>(),
          loadSets: 0,
          loadDays: new Set<string>(),
          estimateSets: 0,
          estimateDays: new Set<string>(),
        }
        for (const f of flags) s.flags.add(f)
        if (item.sessionOpen) s.flags.add('provisional_session')
        s.sets++
        s.days.add(day)
        if (measurable && basis !== 'bodyweight' && basis !== 'assisted') {
          s.loadSets++
          s.loadDays.add(day)
          s.volume += kg * reps
          s.best = Math.max(s.best ?? kg, kg)
          const est = epley(kg, reps)
          if (est !== null) {
            s.estimateSets++
            s.estimateDays.add(day)
            s.e1rm = Math.max(s.e1rm ?? est, est)
          }
        }
        series.set(key, s)
      })
    }

    const add = (
      group: string,
      metric: string,
      value: number | null,
      unit: string,
      samples: number,
      validDays: number,
      missing: number,
      flags: string[] = [],
    ) =>
      out.push(
        point(period, {
          group_key: group,
          metric,
          value,
          unit,
          samples,
          valid_days: validDays,
          missing_count: missing,
          quality_flags: [...base, ...flags],
        }),
      )
    const provisional = hasOpenSession ? ['provisional_session'] : []
    add('all', 'sessions', sessions.size, 'count', inPeriod.length, days.size, 0, provisional)
    add('all', 'training_days', days.size, 'day', inPeriod.length, days.size, 0, provisional)
    add('all', 'working_sets', workingSets, 'set', workingSets, workingDays.size, 0, provisional)
    add('all', 'warmup_sets', warmupSets, 'set', warmupSets, warmupDays.size, 0, provisional)
    add('all', 'volume_kg', volumeSets ? volume : null, 'kg', volumeSets, volumeDays.size, volumeMissing, [
      'external_load_only',
      ...provisional,
    ])
    add(
      'all',
      'cardio_duration_seconds',
      durationSamples ? cardioSeconds : null,
      's',
      durationSamples,
      durationDays.size,
      cardioSegments - durationSamples,
      provisional,
    )
    add(
      'all',
      'cardio_distance_m',
      distanceSamples ? cardioDistance : null,
      'm',
      distanceSamples,
      distanceDays.size,
      cardioSegments - distanceSamples,
      provisional,
    )
    if (includeSeries) {
      for (const [key, s] of [...series].sort(([a], [b]) => (a < b ? -1 : 1))) {
        const flags = [...s.flags]
        const missing = s.sets - s.loadSets
        add(key, 'volume_kg', s.loadSets ? s.volume : null, 'kg', s.loadSets, s.loadDays.size, missing, flags)
        add(key, 'working_sets', s.sets, 'set', s.sets, s.days.size, 0, flags)
        add(key, 'best_load_kg', s.best, 'kg', s.loadSets, s.loadDays.size, missing, flags)
        add(
          key,
          'e1rm_epley_kg',
          s.e1rm,
          'kg',
          s.estimateSets,
          s.estimateDays.size,
          s.sets - s.estimateSets,
          ['estimate', 'epley_v1', ...flags],
        )
      }
    }
  }
  return out
}

async function trainingItems(
  ctx: ToolContext,
  range: Range,
  filters: { exercise_id?: string; equipment_ref?: string },
) {
  const rows = await ctx.env.DB.prepare(
    `SELECT ev.session_id, ev.occurred_at_ms, ev.entry_json, s.status, s.facility FROM workout_entry_versions ev
     JOIN workout_sessions s ON s.id = ev.session_id
     WHERE ev.owner_id = ?1 AND ev.occurred_at_ms >= ?2 AND ev.occurred_at_ms < ?3 AND ev.state = 'active'
     AND ev.version = (SELECT MAX(x.version) FROM workout_entry_versions x WHERE x.entry_id = ev.entry_id)
     AND (?4 IS NULL OR json_extract(ev.entry_json, '$.exercise_id') = ?4)
     AND (?5 IS NULL OR json_extract(ev.entry_json, '$.equipment_ref') = ?5)`,
  )
    .bind(ctx.ownerId, range.startMs, range.endMs, filters.exercise_id ?? null, filters.equipment_ref ?? null)
    .all<{
      session_id: string
      occurred_at_ms: number
      entry_json: string
      status: string
      facility: string | null
    }>()
  return rows.results.map((r) => ({
    sessionId: r.session_id,
    sessionOpen: r.status === 'open',
    sessionFacility: r.facility,
    occurredMs: r.occurred_at_ms,
    entry: readStoredEntry(r.entry_json),
  }))
}

interface TrainingTrendArgs {
  start: string
  end: string
  timezone?: string
  interval?: Interval
  exercise_id?: string
  equipment_ref?: string
  cursor?: string
}

export async function getTrainingTrend(args: TrainingTrendArgs, ctx: ToolContext): Promise<ToolOutcome> {
  if (args.cursor) throw new KtError('CURSOR_INVALID')
  const { interval, range } = parseTrendRange(args)
  const windows = periods(range, interval)
  assertPointBudget(windows.length * TRAINING_TOTALS_PER_PERIOD)
  const items = await trainingItems(ctx, range, args)
  const points = computeTrainingTrend(items, range, interval, true, windows)
  assertPointBudget(points.length)
  return {
    data: {
      start: isoInZone(range.startMs, range.timezone),
      end: isoInZone(range.endMs, range.timezone),
      interval,
      timezone: range.timezone,
      formula_version: TRAINING_FORMULA_VERSION,
      points,
    },
    summary: `训练趋势 ${points.length} 个点（${interval}）。e1RM 为 Epley 估算值。`,
  }
}

export async function getProgressOverview(
  args: {
    start: string
    end: string
    timezone?: string
    interval?: Interval
    profile_ref?: string
    cursor?: string
  },
  ctx: ToolContext,
): Promise<ToolOutcome> {
  if (args.cursor) throw new KtError('CURSOR_INVALID')
  const { interval, range } = parseTrendRange(args)
  const windows = periods(range, interval)
  assertPointBudget(
    windows.length * (BODY_METRICS.length * (interval === 'day' ? 2 : 3) + TRAINING_TOTALS_PER_PERIOD),
  )
  const { snap, samples } = await bodySamples(
    ctx,
    lookbackStart(range, interval),
    range.endMs,
    args.profile_ref,
  )
  const items = await trainingItems(ctx, range, {})
  const frame = {
    start: isoInZone(range.startMs, range.timezone),
    end: isoInZone(range.endMs, range.timezone),
    interval,
    timezone: range.timezone,
  }
  return {
    data: {
      body: {
        ...frame,
        formula_version: BODY_FORMULA_VERSION,
        points: computeBodyTrend(samples, range, interval, BODY_METRICS, windows),
      },
      training: {
        ...frame,
        formula_version: TRAINING_FORMULA_VERSION,
        points: computeTrainingTrend(items, range, interval, false, windows),
      },
    },
    stale: snap.stale,
    syncedAt: snap.syncedAt,
    summary: '体测与训练同期并列结果，仅为观察，不代表因果。',
  }
}
