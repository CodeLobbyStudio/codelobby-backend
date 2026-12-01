package pl.codelobby.lobby;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public: how much grading the server does now, so hosts know what to expect before they plan a session. */
@RestController
class CapacityController {
    private final GradingCapacity capacity;

    CapacityController(GradingCapacity capacity) {
        this.capacity = capacity;
    }

    @GetMapping("/api/capacity")
    GradingCapacity.Capacity capacity() {
        return capacity.current();
    }
}
