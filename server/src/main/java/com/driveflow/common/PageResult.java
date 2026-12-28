package com.driveflow.common;

import java.util.List;

/** 统一分页响应：page 从 1 开始，size 为页大小。 */
public record PageResult<T>(List<T> items, int page, int size, long total) {}
