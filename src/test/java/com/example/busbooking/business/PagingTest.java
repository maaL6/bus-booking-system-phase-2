package com.example.busbooking.business;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.domain.exception.InvalidPageRequestException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PagingTest {

    @Test
    void missingParametersUseFirstPageAndDefaultSize() {
        PageQuery query = PageQuery.of(null, null);

        assertThat(query.page()).isZero();
        assertThat(query.size()).isEqualTo(PageQuery.DEFAULT_SIZE);
        assertThat(query.offset()).isZero();
    }

    @Test
    void offsetIsPageTimesSizeWithoutIntOverflow() {
        assertThat(PageQuery.of(3, 25).offset()).isEqualTo(75L);
        assertThat(PageQuery.of(Integer.MAX_VALUE, PageQuery.MAX_SIZE).offset())
                .isEqualTo((long) Integer.MAX_VALUE * PageQuery.MAX_SIZE);
    }

    @Test
    void acceptsBoundaryValues() {
        assertThat(PageQuery.of(0, 1).size()).isEqualTo(1);
        assertThat(PageQuery.of(0, PageQuery.MAX_SIZE).size()).isEqualTo(PageQuery.MAX_SIZE);
    }

    @Test
    void rejectsNegativePage() {
        assertThatThrownBy(() -> PageQuery.of(-1, 20))
                .isInstanceOfSatisfying(InvalidPageRequestException.class,
                        e -> assertThat(e.getField()).isEqualTo("page"));
    }

    @Test
    void rejectsSizeOutsideRange() {
        assertThatThrownBy(() -> PageQuery.of(0, 0))
                .isInstanceOfSatisfying(InvalidPageRequestException.class,
                        e -> assertThat(e.getField()).isEqualTo("size"));
        assertThatThrownBy(() -> PageQuery.of(0, PageQuery.MAX_SIZE + 1))
                .isInstanceOfSatisfying(InvalidPageRequestException.class,
                        e -> assertThat(e.getField()).isEqualTo("size"));
    }

    @Test
    void resultComputesTotalPagesAndHasNext() {
        PageResult<String> middle = new PageResult<>(List.of("a", "b"), PageQuery.of(1, 2), 5);
        assertThat(middle.totalPages()).isEqualTo(3);
        assertThat(middle.hasNext()).isTrue();

        PageResult<String> last = new PageResult<>(List.of("e"), PageQuery.of(2, 2), 5);
        assertThat(last.hasNext()).isFalse();

        PageResult<String> empty = new PageResult<>(List.of(), PageQuery.of(0, 20), 0);
        assertThat(empty.totalPages()).isZero();
        assertThat(empty.hasNext()).isFalse();

        PageResult<String> beyondEnd = new PageResult<>(List.of(), PageQuery.of(9, 2), 5);
        assertThat(beyondEnd.totalPages()).isEqualTo(3);
        assertThat(beyondEnd.hasNext()).isFalse();
    }

    @Test
    void mapKeepsPagingMetadata() {
        PageResult<Integer> mapped = new PageResult<>(List.of("a", "bb"), PageQuery.of(1, 2), 5).map(String::length);

        assertThat(mapped.items()).containsExactly(1, 2);
        assertThat(mapped.page()).isEqualTo(1);
        assertThat(mapped.size()).isEqualTo(2);
        assertThat(mapped.totalElements()).isEqualTo(5);
    }
}
