package com.example.busbooking.business.paging;

import com.example.busbooking.domain.exception.InvalidPageRequestException;

/**
 * A validated page request: zero-based {@code page} and {@code size} between 1 and {@link #MAX_SIZE}.
 * Kept free of Spring Data types so business ports stay persistence-agnostic.
 */
public record PageQuery(int page, int size) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;

    public PageQuery {
        if (page < 0) {
            throw new InvalidPageRequestException("page", "Page must be zero or greater");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new InvalidPageRequestException("size", "Size must be between 1 and " + MAX_SIZE);
        }
    }

    /** Builds a query from optional request parameters, applying defaults for missing values. */
    public static PageQuery of(Integer page, Integer size) {
        return new PageQuery(page == null ? 0 : page, size == null ? DEFAULT_SIZE : size);
    }

    public long offset() {
        return (long) page * size;
    }
}
