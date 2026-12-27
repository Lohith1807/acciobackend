package com.tomato.delivery.auth;

import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.config.AppProperties;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
public class EvalActorsController {

    private final AppProperties properties;
    private final EvalActorsService evalActorsService;

    public EvalActorsController(AppProperties properties, EvalActorsService evalActorsService) {
        this.properties = properties;
        this.evalActorsService = evalActorsService;
    }

    @PostMapping("/actors")
    public ResponseEntity<EvalActorsDtos.EvalActorsResponse> createActors(
            @Valid @RequestBody EvalActorsDtos.EvalActorsRequest request
    ) {
        if (!properties.eval().enabled()) {
            throw DomainExceptions.forbidden(
                    "EVAL_DISABLED",
                    "Evaluation actor seeding endpoint is disabled in this environment"
            );
        }
        return ResponseEntity.ok(evalActorsService.seedActors(request));
    }
}
