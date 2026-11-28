package com.example.busbooking.business.paging;

import java.util.List;
import java.util.function.Function;

/** One page of results plus the total count of matching items. */
public record PageResult<T>(List<T> items, int page, int size, long totalElements) {

    public PageResult {
        items = List.copyOf(items);
    }

    public PageResult(List<T> items, PageQuery query, long totalElements) {
        this(items, query.page(), query.size(), totalElements);
    }

    public int totalPages() {
        return (int) ((totalElements + size - 1) / size);
    }

    public boolean hasNext() {
        return (long) (page + 1) * size < totalElements;
    }

    public <R> PageResult<R> map(Function<? super T, ? extends R> mapper) {
        return new PageResult<>(items.stream().<R>map(mapper).toList(), page, size, totalElements);
    }
}
