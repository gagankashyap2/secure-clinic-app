package io.github.gagankashyap2.clinic.appointment;

import io.github.gagankashyap2.clinic.audit.Actor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SlotController {

    /** No doctor id: the owner is always the signed-in doctor. */
    record NewSlot(@NotNull Instant start, @NotNull Instant end) {
    }

    private final SlotService slots;

    SlotController(SlotService slots) {
        this.slots = slots;
    }

    @PostMapping("/api/slots")
    @ResponseStatus(HttpStatus.CREATED)
    SlotService.SlotView publish(Authentication doctor, @Valid @RequestBody NewSlot slot) {
        return slots.publish(Actor.requireId(doctor), slot.start(), slot.end());
    }

    @DeleteMapping("/api/slots/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Authentication doctor, @PathVariable UUID id) {
        slots.remove(Actor.requireId(doctor), id);
    }

    @GetMapping("/api/slots")
    List<SlotService.SlotView> available(@Valid Paging paging) {
        return slots.available(paging.pageable());
    }

    @GetMapping("/api/doctor/slots")
    List<SlotService.SlotView> own(Authentication doctor, @Valid Paging paging) {
        return slots.upcoming(Actor.requireId(doctor), paging.pageable());
    }
}
