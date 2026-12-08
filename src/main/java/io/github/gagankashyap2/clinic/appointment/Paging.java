package io.github.gagankashyap2.clinic.appointment;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

/** The {@code page} and {@code size} query parameters of every list. */
public record Paging(@Min(0) @Max(10_000) Integer page, @Min(1) @Max(Paging.MAX_SIZE) Integer size) {

    static final int MAX_SIZE = 50;

    public Pageable pageable() {
        return PageRequest.of(page == null ? 0 : page, size == null ? MAX_SIZE : size);
    }
}
