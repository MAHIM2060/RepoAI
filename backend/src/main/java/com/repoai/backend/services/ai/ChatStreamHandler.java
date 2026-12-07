package com.repoai.backend.services.ai;

import java.util.List;
import java.util.UUID;
import java.time.Duration;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.repoai.backend.dto.ChatMessageResponse;
import com.repoai.backend.dto.CitationDto;
import com.repoai.backend.entity.ChatMessage;
import com.repoai.backend.entity.MessageRole;
import com.repoai.backend.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.util.retry.Retry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generation step: call OpenAI via Spring AI and stream tokens to the browser over SSE.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ChatStreamHandler {

    private final ChatModel chatModel;
    private final ChatMessageRepository chatMessageRepository;
    private final CitationMapper citationMapper;
    private final JsonMapper jsonMapper;

    public SseEmitter createEmitter() {
        return new SseEmitter(RagSettings.STREAM_TIMEOUT_MS);
    }

    public SseEmitter failed(String message, Throwable cause) {
        SseEmitter emitter = createEmitter();
        fail(emitter, message, cause);
        return emitter;
    }

    public boolean sendUserMessage(SseEmitter emitter, ChatMessageResponse savedUserMessage) {
        try {
            emitter.send(SseEmitter.event()
                    .name("user_message")
                    .data(savedUserMessage));
            return true;
        } catch (Exception ex) {
            fail(emitter, "The chat connection ended before processing could start. Please retry.", ex);
            return false;
        }
    }

    public void stream(
            SseEmitter emitter,
            UUID sessionId,
            List<CitationDto> citations,
            String systemPrompt,
            String userPrompt) {
        StringBuilder fullReply = new StringBuilder();

        try {
            ChatClient.builder(chatModel)
                    .build()
                    .prompt()
                    .system(systemPrompt)
                    .user(userPrompt)
                    .stream()
                    .content()
                    .timeout(Duration.ofSeconds(30))
                    .retryWhen(Retry.backoff(2, Duration.ofSeconds(2))
                            .maxBackoff(Duration.ofSeconds(8))
                            .filter(err -> fullReply.isEmpty() && isServiceUnavailable(err))
                            .doBeforeRetry(signal -> log.warn(
                                    "Gemini returned 503; retrying chat generation (attempt {})",
                                    signal.totalRetries() + 1))
                            .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                    .doOnNext(token -> appendToken(emitter, fullReply, token))
                    .doOnError(err -> {
                        log.error("Chat stream error", err);
                        String message = err instanceof java.util.concurrent.TimeoutException
                                ? "Gemini took too long to respond. Please retry your question."
                                : isServiceUnavailable(err)
                                        ? "Gemini is temporarily overloaded. Wait a short time, then resend your question."
                                        : "Gemini could not generate a reply. Check the model/API configuration and try again.";
                        fail(emitter, message, err);
                    })
                    .doOnComplete(() -> completeStream(
                            emitter, sessionId, fullReply, citations))
                    .subscribe();
        } catch (Exception ex) {
            fail(emitter,
                    "Gemini could not start a reply. Check the model/API configuration and try again.",
                    ex);
        }

    }

    public void fail(SseEmitter emitter, String message, Throwable cause) {
        sendError(emitter, message, cause);
    }

    private boolean isServiceUnavailable(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.contains("503") || message.contains("UNAVAILABLE"))) {
                return true;
            }
        }
        return false;
    }

    private void appendToken(SseEmitter emitter, StringBuilder fullReply, String token) {
        fullReply.append(token);
        try {
            emitter.send(SseEmitter.event()
                    .name("token")
                    .data(jsonMapper.writeValueAsString(token), MediaType.APPLICATION_JSON));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void completeStream(
            SseEmitter emitter,
            UUID sessionId,
            StringBuilder fullReply,
            List<CitationDto> citations) {
        try {
            ChatMessage assistant = chatMessageRepository.save(ChatMessage.builder()
                    .sessionId(sessionId)
                    .role(MessageRole.ASSISTANT)
                    .content(fullReply.toString())
                    .citations(citationMapper.toJson(citations))
                    .build());

            emitter.send(SseEmitter.event()
                    .name("assistant_message")
                    .data(toMessageResponse(assistant)));
            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();
        } catch (Exception ex) {
            fail(emitter,
                    "The reply was generated but could not be saved. Please retry.",
                    ex);
        }
    }

    private void sendError(SseEmitter emitter, String message, Throwable cause) {
        try {
            emitter.send(SseEmitter.event().name("error").data(message));
            emitter.complete();
        } catch (Exception sendError) {
            log.warn("Could not send chat stream error to client", sendError);
            emitter.completeWithError(cause);
        }
    }

    private ChatMessageResponse toMessageResponse(ChatMessage message) {
        return new ChatMessageResponse(
                message.getId(),
                message.getRole(),
                message.getContent(),
                citationMapper.fromJson(message.getCitations()),
                message.getCreatedAt());
    }
}
