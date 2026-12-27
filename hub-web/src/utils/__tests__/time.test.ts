import { describe, expect, it } from 'vitest'
import { formatLoginInfo, formatTime, toIsoUtc } from '../time'

describe('time', () => {
  it('formats ISO UTC in local time', () => {
    expect(formatTime('2026-12-09T01:02:03Z')).toBe('2026-12-09 09:02:03')
  })
  it('formats null as dash', () => {
    expect(formatTime(null)).toBe('-')
    expect(formatTime(undefined)).toBe('-')
    expect(formatTime('')).toBe('-')
  })
  it('converts Date to ISO with Z', () => {
    expect(toIsoUtc(new Date(Date.UTC(2026, 11, 9, 1, 2, 3)))).toBe('2026-12-09T01:02:03.000Z')
  })
})

describe('formatLoginInfo', () => {
  const at = (iso: string) => new Date(iso)
  it('today, whole hours left', () => {
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T01:12:00Z')))
      .toBe('登录于 今天 09:12，12 小时后需重新登录')
  })
  it('rounds hours down', () => {
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T02:00:00Z')))
      .toBe('登录于 今天 09:12，11 小时后需重新登录')
  })
  it('minutes when less than an hour is left', () => {
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T12:30:30Z')))
      .toBe('登录于 今天 09:12，42 分钟后需重新登录')
  })
  it('59–60 minutes left shows minutes, never 0 hours', () => {
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T12:12:30Z')))
      .toBe('登录于 今天 09:12，60 分钟后需重新登录')
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T12:12:00Z')))
      .toBe('登录于 今天 09:12，1 小时后需重新登录')
  })
  it('yesterday across midnight', () => {
    expect(formatLoginInfo('2026-12-09T13:00:00Z', '2026-12-10T01:00:00Z', at('2026-12-09T17:00:00Z')))
      .toBe('登录于 昨天 21:00，8 小时后需重新登录')
  })
  it('a date when older than yesterday', () => {
    expect(formatLoginInfo('2026-12-07T01:12:00Z', '2026-12-11T01:12:00Z', at('2026-12-10T01:12:00Z')))
      .toBe('登录于 12月7日 09:12，24 小时后需重新登录')
  })
  it('expired session', () => {
    expect(formatLoginInfo('2026-12-10T01:12:00Z', '2026-12-10T13:12:00Z', at('2026-12-10T13:12:00Z')))
      .toBe('登录于 今天 09:12，会话已到期，请重新登录')
  })
  it('empty when the server did not send the times', () => {
    expect(formatLoginInfo(undefined, undefined)).toBe('')
    expect(formatLoginInfo('bad', '2026-12-10T13:12:00Z')).toBe('')
  })
})
