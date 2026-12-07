package com.repoai.backend.services.ai;

import java.util.List;

import com.repoai.backend.dto.CitationDto;

public record RetrievedContext(
        List<CitationDto> citations,
        String contextText) {
}
