package com.repoai.backend.controllers;

import java.util.List;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.repoai.backend.dto.ChatMessageRequest;
import com.repoai.backend.dto.ChatMessageResponse;
import com.repoai.backend.dto.ChatSessionResponse;
import com.repoai.backend.dto.CreateChatSessionRequest;
import com.repoai.backend.security.CurrentUser;
import com.repoai.backend.exceptions.UnauthorizedException;
import com.repoai.backend.services.ChatService;
import com.repoai.backend.services.ai.ChatStreamHandler;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
@Slf4j
public class ChatController {

    private final CurrentUser currentUser;
    private final ChatService chatService;
    private final ChatStreamHandler chatStreamHandler;

    @PostMapping("/sessions")
    public ResponseEntity<ChatSessionResponse> createSession(
            @Valid @RequestBody CreateChatSessionRequest request) {
        UUID userId = currentUser.require().getId();
        return ResponseEntity.ok(chatService.createSession(userId, request));
    }

    @GetMapping("/sessions")
    public List<ChatSessionResponse> listSessions(@RequestParam UUID repositoryId) {
        UUID userId = currentUser.require().getId();
        return chatService.listSessions(userId, repositoryId);
    }

    @GetMapping("/sessions/{id}")
    public List<ChatMessageResponse> getMessages(@PathVariable UUID id) {
        UUID userId = currentUser.require().getId();
        return chatService.getMessages(userId, id);
    }

    @PostMapping(value = "/sessions/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter sendMessage(
            @PathVariable UUID id,
            @Valid @RequestBody ChatMessageRequest request) {
        try {
            UUID userId = currentUser.require().getId();
            return chatService.streamReply(userId, id, request.content());
        } catch (Exception ex) {
            log.warn("Could not start chat stream", ex);
            String message = ex instanceof UnauthorizedException
                    ? "Your GitHub session expired. Sign in again, then resend your question."
                    : "RepoAI could not start the reply. Please retry your question.";
            return chatStreamHandler.failed(message, ex);
        }
    }
}
