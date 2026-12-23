package dev.karadurmus.metergrid.api;

import java.sql.SQLException;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.detect.AlarmStore;
import dev.karadurmus.metergrid.ingest.FlowLedger;

@RestController
@RequestMapping("/api")
@Profile("!sim")
class GridController {

    private final City city;
    private final LiveService live;
    private final FrameStore frames;
    private final AlarmStore alarms;
    private final SimLink sim;
    private final FlowLedger flow;

    GridController(City city, LiveService live, FrameStore frames, AlarmStore alarms, SimLink sim,
            FlowLedger flow) {
        this.flow = flow;
        this.city = city;
        this.live = live;
        this.frames = frames;
        this.alarms = alarms;
        this.sim = sim;
    }

    @GetMapping("/city")
    CityView city() {
        return CityView.of(city);
    }

    @GetMapping("/frames")
    List<Frame> frames(@RequestParam(defaultValue = "0") long after) {
        return live.frames(after);
    }

    @GetMapping("/stats")
    PipelineStats stats() {
        PipelineStats stats = live.stats();
        if (stats == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "not measured yet");
        }
        return stats;
    }

    @GetMapping("/alarms")
    List<AlarmStore.Alarm> alarms(@RequestParam(required = false) @Min(0) Long after) throws SQLException {
        // Without a cursor the current state, with one a page of the history.
        return after == null ? alarms.current(0) : alarms.page(after);
    }

    @GetMapping("/devices/{device}/readings")
    List<FrameStore.Point> readings(@PathVariable int device, @RequestParam long from, @RequestParam long to)
            throws SQLException {
        if (device < 0 || device >= city.deviceCount()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such device");
        }
        if (from < 0 || to < from || to - from > 7 * 86_400_000L) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "from and to must span at most seven days");
        }
        return frames.series(device, from, to);
    }

    @PostMapping("/control")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void control(@Valid @RequestBody ControlRequest request) throws SQLException {
        if (Boolean.TRUE.equals(request.writeOff())) {
            flow.writeOff();
        }
        sim.control(request.speed(), request.credit(), request.running());
    }

    @GetMapping("/stream")
    SseEmitter stream() {
        return live.watch();
    }
}
