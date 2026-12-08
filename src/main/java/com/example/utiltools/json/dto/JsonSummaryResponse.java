package com.example.utiltools.json.dto;

/**
 * Structural shape of one JSON document.
 *
 * @param rootType     the root node type: OBJECT, ARRAY, STRING, NUMBER, BOOLEAN or NULL
 * @param maxDepth     deepest nesting level reached, the root counting as depth 1
 * @param totalNodes   every visited node, the root included
 * @param objectCount  number of object nodes
 * @param arrayCount   number of array nodes
 * @param stringCount  number of string leaves
 * @param numberCount  number of number leaves
 * @param booleanCount number of boolean leaves
 * @param nullCount    number of null leaves
 * @param leafCount    the four scalar counters summed, never counted independently
 * @param distinctKeys distinct object field names across the whole document
 */
public record JsonSummaryResponse(
        String rootType,
        int maxDepth,
        int totalNodes,
        int objectCount,
        int arrayCount,
        int stringCount,
        int numberCount,
        int booleanCount,
        int nullCount,
        int leafCount,
        int distinctKeys) { }
