package com.example.utiltools.json.dto;

import com.fasterxml.jackson.databind.JsonNode;

/** The RFC 7396 merge-patch document that turns {@code jsonA} into {@code jsonB}, plus a change flag. */
public record JsonMergePatchGenerateResponse(
        JsonNode patch,
        boolean changed
) {}
