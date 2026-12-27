import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn() } }))

import { ElMessage } from 'element-plus'
import { ApiError } from '../../api/http'
import { notifyError } from '../errors'

describe('notifyError', () => {
  beforeEach(() => vi.mocked(ElMessage.error).mockClear())

  it('合并相同的报错，避免连续失败时叠出多条一样的提示', () => {
    notifyError(new TypeError('Failed to fetch'))
    expect(ElMessage.error).toHaveBeenCalledWith({ message: '请求失败，请检查网络后重试', grouping: true })
  })

  it('401 不弹提示，交给未授权处理统一跳转', () => {
    notifyError(new ApiError(401, 'UNAUTHORIZED', '未登录'))
    expect(ElMessage.error).not.toHaveBeenCalled()
  })
})
