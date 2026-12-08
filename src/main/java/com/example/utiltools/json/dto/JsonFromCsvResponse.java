package com.example.utiltools.json.dto;

import com.fasterxml.jackson.databind.node.ArrayNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

public record JsonFromCsvResponse(
        ArrayNode resultJson,
        int rowCount,
        int columnCount,
        List<String> columns,
        int sizeBytes
) {

    /** Keeps the four-argument call sites source-compatible, deriving sizeBytes from resultJson. */
    public JsonFromCsvResponse(ArrayNode resultJson, int rowCount, int columnCount, List<String> columns) {
        this(resultJson, rowCount, columnCount, columns,
                resultJson.toString().getBytes(StandardCharsets.UTF_8).length);
    }
}
