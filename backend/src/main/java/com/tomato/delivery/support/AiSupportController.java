package com.tomato.delivery.support;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class AiSupportController {

    private final AiSupportService aiSupportService;

    public AiSupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/ask")
    public ResponseEntity<AiSupportService.AskResponse> ask(
            @Valid @RequestBody AiSupportService.AskRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        return ResponseEntity.ok(aiSupportService.answerQuestion(request, principal));
    }
}
