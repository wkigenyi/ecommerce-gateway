package com.mobilemoney.gateway.web;

import java.util.List;

import org.springframework.web.util.UriComponentsBuilder;

/**
 * One page of rows plus what the pagination controls need. {@code requestUri} is the current path and
 * query (already encoded), so page links keep the active filters.
 */
public record PageView<T>(List<T> items, int page, int size, long total, String requestUri) {

    public int totalPages() {
        return total == 0 ? 1 : (int) ((total + size - 1) / size);
    }

    public boolean hasPrevious() {
        return page > 0;
    }

    public boolean hasNext() {
        return page + 1 < totalPages();
    }

    /** 1-based index of the first row on this page (0 when empty). */
    public long firstRow() {
        return items.isEmpty() ? 0 : (long) page * size + 1;
    }

    public long lastRow() {
        return (long) page * size + items.size();
    }

    public String url(int targetPage) {
        return UriComponentsBuilder.fromUriString(requestUri)
                .replaceQueryParam("page", targetPage)
                .build(true)
                .toUriString();
    }
}
