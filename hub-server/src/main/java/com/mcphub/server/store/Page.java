package com.mcphub.server.store;

import java.util.List;

/**
 * 分页结果。
 *
 * @param items 当前页数据
 * @param total 总条数
 * @param page  页码，从 1 开始
 * @param size  每页条数
 */
public record Page<T>(List<T> items, long total, int page, int size) {
}
