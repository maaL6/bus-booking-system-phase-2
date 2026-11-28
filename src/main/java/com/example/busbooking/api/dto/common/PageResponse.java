package com.example.busbooking.api.dto.common;

import com.example.busbooking.business.paging.PageResult;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.function.Function;

@Schema(description = "One page of results. Pages are zero-based.")
public record PageResponse<T>(
        List<T> content,
        @Schema(description = "Zero-based page number", example = "0") int page,
        @Schema(description = "Requested page size", example = "20") int size,
        @Schema(description = "Number of matching items across all pages") long totalElements,
        int totalPages,
        boolean hasNext) {

    public static <S, T> PageResponse<T> of(PageResult<S> result, Function<? super S, ? extends T> mapper) {
        PageResult<T> mapped = result.map(mapper);
        return new PageResponse<>(mapped.items(), mapped.page(), mapped.size(), mapped.totalElements(),
                mapped.totalPages(), mapped.hasNext());
    }
}
