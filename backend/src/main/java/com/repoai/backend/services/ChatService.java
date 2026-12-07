package com.repoai.backend.services;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.repoai.backend.dto.ChatMessageResponse;
import com.repoai.backend.dto.ChatSessionResponse;
import com.repoai.backend.dto.CreateChatSessionRequest;
import com.repoai.backend.entity.ChatMessage;
import com.repoai.backend.entity.ChatSession;
import com.repoai.backend.entity.IndexStatus;
import com.repoai.backend.entity.MessageRole;
import com.repoai.backend.entity.Repository;
import com.repoai.backend.exceptions.BadRequestException;
import com.repoai.backend.exceptions.NotFoundException;
import com.repoai.backend.repository.ChatMessageRepository;
import com.repoai.backend.repository.ChatSessionRepository;
import com.repoai.backend.services.ai.ChatPromptBuilder;
import com.repoai.backend.services.ai.ChatStreamHandler;
import com.repoai.backend.services.ai.CitationMapper;
import com.repoai.backend.services.ai.CodeContextRetriever;
import com.repoai.backend.services.ai.RetrievedContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Chat sessions and the RAG chat pipeline entry point.
 *
 * <p>{@link #streamReply} orchestrates the full flow:
 * validate → save user message → retrieve code context → build prompts → stream AI reply.
 * Each step is implemented in a dedicated class under {@code service.ai}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

    private final ChatSessionRepository chatSessionRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final RepoService repoService;
    private final CodeContextRetriever codeContextRetriever;
    private final ChatPromptBuilder chatPromptBuilder;
    private final ChatStreamHandler chatStreamHandler;
    private final CitationMapper citationMapper;
    private final Executor chatExecutor;

    @Transactional
    public ChatSessionResponse createSession(UUID userId, CreateChatSessionRequest request) {
        Repository repo = repoService.requireOwned(request.repositoryId(), userId);
        if (repo.getIndexStatus() != IndexStatus.READY) {
            throw new BadRequestException("Repository must be indexed before chatting");
        }

        String title = request.title() != null && !request.title().isBlank()
                ? request.title()
                : "Chat with " + repo.getFullName();

        ChatSession session = ChatSession.builder()
                .userId(userId)
                .repositoryId(repo.getId())
                .title(title)
                .build();
        session = chatSessionRepository.save(session);
        return toSessionResponse(session);
    }

    @Transactional(readOnly = true)
    public List<ChatSessionResponse> listSessions(UUID userId, UUID repositoryId) {
        repoService.requireOwned(repositoryId, userId);
        return chatSessionRepository
                .findByUserIdAndRepositoryIdOrderByCreatedAtDesc(userId, repositoryId)
                .stream()
                .map(this::toSessionResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ChatMessageResponse> getMessages(UUID userId, UUID sessionId) {
        ChatSession session = requireSession(userId, sessionId);
        return chatMessageRepository.findBySessionIdOrderByCreatedAtAsc(session.getId()).stream()
                .map(this::toMessageResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ChatSession requireSession(UUID userId, UUID sessionId) {
        return chatSessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new NotFoundException("Chat session not found"));
    }

    public SseEmitter streamReply(UUID userId, UUID sessionId, String userContent) {
        // 1. Ensure the session exists and the repo is indexed
        ChatSession session = requireSession(userId, sessionId);
        Repository repo = repoService.requireOwned(session.getRepositoryId(), userId);
        if (repo.getIndexStatus() != IndexStatus.READY) {
            throw new BadRequestException("Repository is not ready for chat");
        }

        // 2. Persist the user's message
        ChatMessage userMessage = chatMessageRepository.save(ChatMessage.builder()
                .sessionId(session.getId())
                .role(MessageRole.USER)
                .content(userContent)
                .build());

        // 3. RAG retrieval — find code chunks similar to the question
        SseEmitter emitter = chatStreamHandler.createEmitter();
        ChatMessageResponse savedUserMessage = toMessageResponse(userMessage);
        try {
            if (!chatStreamHandler.sendUserMessage(emitter, savedUserMessage)) {
                return emitter;
            }
            log.info("Starting repository context lookup for chat session {}", session.getId());
            CompletableFuture
                    .supplyAsync(
                            () -> codeContextRetriever.retrieve(repo.getId(), userContent),
                            chatExecutor)
                    .orTimeout(30, TimeUnit.SECONDS)
                    .whenComplete((retrievedContext, error) -> {
                        if (error != null) {
                            Throwable cause = error.getCause() != null ? error.getCause() : error;
                            log.warn("Chat context lookup failed for repository {}", repo.getId(), cause);
                            String message = isQuotaExceeded(cause)
                                    ? "Gemini's embedding API quota is temporarily exhausted. Wait for the quota to reset, then resend your question."
                                    : cause instanceof java.util.concurrent.TimeoutException
                                            ? "Repository search took too long. Please retry in a moment."
                                            : "RepoAI could not search this repository. Please try again shortly.";
                            chatStreamHandler.fail(emitter, message, cause);
                            return;
                        }

                        try {
                            String systemPrompt = chatPromptBuilder.systemPrompt(repo.getFullName());
                            String userPrompt = chatPromptBuilder.userPrompt(retrievedContext.contextText(), userContent);
                            chatStreamHandler.stream(
                                    emitter,
                                    session.getId(),
                                    retrievedContext.citations(),
                                    systemPrompt,
                                    userPrompt);
                        } catch (Exception ex) {
                            log.warn("Chat preparation failed for repository {}", repo.getId(), ex);
                            chatStreamHandler.fail(
                                    emitter,
                                    "RepoAI could not prepare the repository context. Please retry.",
                                    ex);
                        }
                    });
        } catch (RejectedExecutionException ex) {
            chatStreamHandler.fail(emitter, "RepoAI is busy right now. Please retry in a moment.", ex);
        }
        return emitter;
    }

    private boolean isQuotaExceeded(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.toLowerCase().contains("quota")
                    || message.contains("embed_content_free_tier_requests"))) {
                return true;
            }
        }
        return false;
    }

    private ChatSessionResponse toSessionResponse(ChatSession session) {
        return new ChatSessionResponse(
                session.getId(),
                session.getRepositoryId(),
                session.getTitle(),
                session.getCreatedAt());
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
