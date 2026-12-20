package com.scenic.ai.controller;

import com.scenic.ai.agent.tools.TripPlanner;
import com.scenic.ai.dto.Result;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/spot")
public class TripController {
    private final TripPlanner planner;
    public TripController(TripPlanner planner) { this.planner=planner; }

    @PostMapping("/plan")
    public Result<TripPlanner.Plan> plan(@RequestBody TripPlanner.Request request) {
        try { return Result.success(planner.solve(request)); }
        catch (IllegalArgumentException e) { return Result.error(400,e.getMessage()); }
    }
}
