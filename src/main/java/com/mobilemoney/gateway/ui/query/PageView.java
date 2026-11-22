package com.mobilemoney.gateway.ui.query;

import java.util.List;

/** One page of rows and the total row count across all pages. */
public record PageView<T>(List<T> items, int page, int size, long total) {
}
