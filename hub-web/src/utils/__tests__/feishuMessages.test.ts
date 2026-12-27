import { describe, expect, it } from 'vitest'
import { feishuErrorText, feishuResultText } from '../feishuMessages'

describe('feishuMessages', () => {
  it('每个扫码结果编码都有文案', () => {
    expect(feishuResultText('applied')).toBe('已提交申请，等待管理员审批')
    expect(feishuResultText('pending')).toBe('申请正在审批中')
    expect(feishuResultText('rejected')).toBe('申请未通过，请联系管理员')
    expect(feishuResultText('disabled')).toBe('账号已停用，请联系管理员')
    expect(feishuResultText('bound')).toBe('已绑定飞书，下次可以扫码登录')
  })

  it('每个错误编码都有文案', () => {
    expect(feishuErrorText('state_mismatch')).toBe('登录已失效，请重新扫码')
    expect(feishuErrorText('code_invalid')).toBe('二维码已过期或已使用，请重新扫码')
    expect(feishuErrorText('no_permission')).toBe('你不在这个飞书应用的可用范围内，请联系管理员')
    expect(feishuErrorText('feishu_unavailable')).toBe('暂时连不上飞书，请稍后再试或改用账号密码登录')
    expect(feishuErrorText('pending_full')).toBe('待审批的申请过多，请联系管理员')
    expect(feishuErrorText('bind_conflict')).toBe('这个飞书账号已绑定其他账号或已提交申请')
    expect(feishuErrorText('bind_expired')).toBe('绑定已失效，请重新登录后再绑定')
    expect(feishuErrorText('too_many_attempts')).toBe('尝试次数过多，请稍后再试')
    expect(feishuErrorText('cancelled')).toBe('已取消飞书授权')
  })

  it('未知编码返回 null，两张表互不串用', () => {
    expect(feishuResultText('nope')).toBeNull()
    expect(feishuErrorText('nope')).toBeNull()
    expect(feishuResultText('no_permission')).toBeNull()
    expect(feishuErrorText('applied')).toBeNull()
  })
})
