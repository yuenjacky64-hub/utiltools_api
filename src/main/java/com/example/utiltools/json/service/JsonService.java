package com.example.utiltools.json.service;

import com.example.utiltools.json.dto.JsonCanonicalizeRequest;
import com.example.utiltools.json.dto.JsonCanonicalizeResponse;
import com.example.utiltools.json.dto.JsonCsvRequest;
import com.example.utiltools.json.dto.JsonCsvResponse;
import com.example.utiltools.json.dto.JsonDiffDetail;
import com.example.utiltools.json.dto.JsonDiffRequest;
import com.example.utiltools.json.dto.JsonDiffResponse;
import com.example.utiltools.json.dto.JsonEscapeRequest;
import com.example.utiltools.json.dto.JsonEscapeResponse;
import com.example.utiltools.json.dto.JsonFlattenRequest;
import com.example.utiltools.json.dto.JsonFlattenResponse;
import com.example.utiltools.json.dto.JsonFormatRequest;
import com.example.utiltools.json.dto.JsonFormatResponse;
import com.example.utiltools.json.dto.JsonFromCsvRequest;
import com.example.utiltools.json.dto.JsonFromCsvResponse;
import com.example.utiltools.json.dto.JsonFromNdjsonRequest;
import com.example.utiltools.json.dto.JsonFromNdjsonResponse;
import com.example.utiltools.json.dto.JsonGeneratePatchRequest;
import com.example.utiltools.json.dto.JsonGeneratePatchResponse;
import com.example.utiltools.json.dto.JsonMergePatchGenerateRequest;
import com.example.utiltools.json.dto.JsonMergePatchGenerateResponse;
import com.example.utiltools.json.dto.JsonMergePatchRequest;
import com.example.utiltools.json.dto.JsonMergePatchResponse;
import com.example.utiltools.json.dto.JsonPatchOperation;
import com.example.utiltools.json.dto.JsonPatchRequest;
import com.example.utiltools.json.dto.JsonPatchResponse;
import com.example.utiltools.json.dto.JsonPointerRequest;
import com.example.utiltools.json.dto.JsonPointerResponse;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.dto.JsonSummaryRequest;
import com.example.utiltools.json.dto.JsonSummaryResponse;
import com.example.utiltools.json.dto.JsonQueryResponse;
import com.example.utiltools.json.dto.JsonToCsvRequest;
import com.example.utiltools.json.dto.JsonToCsvResponse;
import com.example.utiltools.json.dto.JsonToNdjsonRequest;
import com.example.utiltools.json.dto.JsonToNdjsonResponse;
import com.example.utiltools.json.dto.JsonUnescapeRequest;
import com.example.utiltools.json.dto.JsonUnescapeResponse;
import com.example.utiltools.json.dto.JsonUnflattenRequest;
import com.example.utiltools.json.dto.JsonUnflattenResponse;
import com.example.utiltools.json.dto.JsonValidateRequest;
import com.example.utiltools.json.dto.JsonValidateResponse;
import com.example.utiltools.json.exception.JsonPatchRollbackException;
import com.example.utiltools.resilience.AuditTrail;
import com.example.utiltools.resilience.CircuitBreaker;
import com.example.utiltools.resilience.CircuitBreakerConfig;
import com.example.utiltools.resilience.CircuitBreakerOpenException;
import com.example.utiltools.resilience.Fingerprints;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.PrettyPrinter;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class JsonService {

    private static final int DEFAULT_INDENT_WIDTH = 2;
    private static final int DEFAULT_AUDIT_CAPACITY = 1024;
    /** Separator used by flatten/unflatten when the request does not supply one. */
    static final String DEFAULT_SEPARATOR = ".";
    private static final int MAX_SEPARATOR_LENGTH = 8;
    /** Deepest accepted path: 64 keys joined by the separator. */
    static final int MAX_DEPTH = 64;
    /** Longest accepted RFC 6901 pointer, checked before tokenisation. */
    static final int MAX_POINTER_LENGTH = 1024;
    /** Deepest accepted RFC 6901 pointer: 64 reference tokens. */
    static final int MAX_POINTER_SEGMENTS = 64;
    /** Most leaves a flatten response, or keys a flat document, may carry. */
    static final int MAX_KEYS = 10000;
    /** Most cells (rows x columns) one CSV conversion may emit or import. */
    static final int MAX_CELLS = 1000000;
    /** Most NDJSON records one from-NDJSON conversion may import. */
    static final int MAX_NDJSON_RECORDS = 10000;
    /** Most nodes one summary traversal may visit before it refuses the document. */
    static final int MAX_SUMMARY_NODES = 100000;
    /** Most nodes one canonicalization walk may visit before it refuses the document. */
    static final int MAX_CANONICAL_NODES = 100000;
    /** Lowercase hex digits used by the JCS four-hex-digit escape for U+0000..U+001F. */
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    /** Most operations one generated patch may carry before generation refuses the pair. */
    static final int MAX_GENERATE_OPERATIONS = 100;
    /** Path reported by a diff when the two documents differ only in their root kind or value. */
    private static final String ROOT_PATH = "$";
    private static final int CSV_UNQUOTED = 0;
    private static final int CSV_QUOTED = 1;
    private static final int CSV_QUOTE_IN_QUOTED = 2;

    private final ObjectMapper objectMapper;
    private final CircuitBreaker circuitBreaker;
    private final JsonQueryFallbackCache fallbackCache;

    public JsonService(ObjectMapper objectMapper) {
        this(objectMapper, new CircuitBreaker("json-query", CircuitBreakerConfig.defaults(),
                new AuditTrail(DEFAULT_AUDIT_CAPACITY), Clock.systemUTC()));
    }

    public JsonService(ObjectMapper objectMapper, CircuitBreaker circuitBreaker) {
        this(objectMapper, circuitBreaker, JsonQueryFallbackCache.defaults());
    }

    @Autowired
    public JsonService(ObjectMapper objectMapper, CircuitBreaker circuitBreaker,
                       JsonQueryFallbackCache fallbackCache) {
        this.objectMapper = objectMapper;
        this.circuitBreaker = circuitBreaker;
        this.fallbackCache = fallbackCache;
    }

    public JsonFormatResponse format(JsonFormatRequest request) {
        try {
            JsonNode node = objectMapper.readTree(request.json());
            if (Boolean.TRUE.equals(request.sortKeys())) {
                node = sortKeysRecursively(node);
            }
            String formatted;
            if (Boolean.TRUE.equals(request.minify())) {
                formatted = objectMapper.writeValueAsString(node);
            } else {
                formatted = objectMapper.writer(prettyPrinter(request.indent())).writeValueAsString(node);
            }
            int sizeBytes = formatted.getBytes(StandardCharsets.UTF_8).length;
            return new JsonFormatResponse(formatted, sizeBytes);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON content: " + e.getOriginalMessage(), e);
        }
    }

    /**
     * Reports the structural shape of one JSON document: the root type, the maximum nesting depth
     * (the root counts as depth 1), the per-node-type counts, the leaf count and the number of
     * distinct object field names across the whole document.
     *
     * <p>The traversal is a pure function of the request, so re-running the same request yields an
     * identical response and replay can verify it. Documents that do not parse as exactly one JSON
     * value, that nest deeper than {@link #MAX_DEPTH} or that carry more than
     * {@link #MAX_SUMMARY_NODES} nodes are refused with {@link IllegalArgumentException}, which the
     * global handler maps to {@code 400 BAD_REQUEST}.</p>
     */
    public JsonSummaryResponse summary(JsonSummaryRequest request) {
        JsonNode root;
        try {
            // The parser-level trailing-token check refuses '{"a":1} {"b":2}', which readTree alone accepts.
            root = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(request.json());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("malformed JSON: " + e.getOriginalMessage(), e);
        }
        if (root == null || root.isMissingNode()) {
            throw new IllegalArgumentException("malformed JSON: document is empty");
        }
        SummaryTally tally = new SummaryTally();
        walkSummary(root, 1, tally);
        int leafCount = tally.stringCount + tally.numberCount + tally.booleanCount + tally.nullCount;
        return new JsonSummaryResponse(root.getNodeType().name(), tally.maxDepth, tally.totalNodes,
                tally.objectCount, tally.arrayCount, tally.stringCount, tally.numberCount,
                tally.booleanCount, tally.nullCount, leafCount, tally.distinctKeys.size());
    }

    private void walkSummary(JsonNode node, int depth, SummaryTally tally) {
        // The node budget trips before per-type accounting, so the refusal is order-independent.
        if (++tally.totalNodes > MAX_SUMMARY_NODES) {
            throw new IllegalArgumentException("document exceeds the maximum of " + MAX_SUMMARY_NODES + " nodes");
        }
        tally.maxDepth = Math.max(tally.maxDepth, depth);
        if (node.isObject()) {
            tally.objectCount++;
            Iterator<Map.Entry<String, JsonNode>> members = node.fields();
            while (members.hasNext()) {
                Map.Entry<String, JsonNode> member = members.next();
                tally.distinctKeys.add(member.getKey());
                walkSummaryChild(member.getValue(), depth, tally);
            }
        } else if (node.isArray()) {
            tally.arrayCount++;
            for (JsonNode element : node) {
                walkSummaryChild(element, depth, tally);
            }
        } else if (node.isTextual()) {
            tally.stringCount++;
        } else if (node.isNumber()) {
            tally.numberCount++;
        } else if (node.isBoolean()) {
            tally.booleanCount++;
        } else if (node.isNull()) {
            tally.nullCount++;
        }
    }

    /** The depth fence runs before descent, so the recursion never exceeds {@link #MAX_DEPTH} frames. */
    private void walkSummaryChild(JsonNode child, int depth, SummaryTally tally) {
        if (depth + 1 > MAX_DEPTH) {
            throw new IllegalArgumentException("maximum nesting depth of " + MAX_DEPTH + " exceeded");
        }
        walkSummary(child, depth + 1, tally);
    }

    /**
     * Rewrites the parsed tree so that every object's field names appear in ascending
     * {@link String#compareTo(String)} order. Array element order and scalar values are preserved;
     * the input node is never mutated, a new tree is returned instead.
     */
    private JsonNode sortKeysRecursively(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = objectMapper.createObjectNode();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            for (String name : names) {
                sorted.set(name, sortKeysRecursively(node.get(name)));
            }
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode sorted = objectMapper.createArrayNode();
            for (JsonNode element : node) {
                sorted.add(sortKeysRecursively(element));
            }
            return sorted;
        }
        return node;
    }

    private PrettyPrinter prettyPrinter(Integer indent) {
        int width = indent == null ? DEFAULT_INDENT_WIDTH : indent;
        if (width < 1 || width > 8) {
            throw new IllegalArgumentException("indent must be between 1 and 8");
        }
        return new DefaultPrettyPrinter()
                .withObjectIndenter(new DefaultIndenter(" ".repeat(width), "\n"));
    }

    /**
     * Serializes one JSON document in the RFC 8785 JSON Canonicalization Scheme (JCS) form: object
     * member names sorted by UTF-16 code units, array order preserved, no insignificant whitespace,
     * minimal string escaping (quote, backslash and U+0000..U+001F only) and ECMAScript
     * {@code Number::toString} number formatting. Any root type (object, array, string, number,
     * boolean or null) is accepted, so the result is a stable byte sequence for signatures,
     * checksums and equality checks.
     *
     * <p>The traversal is a pure function of the request, so re-running the same request yields an
     * identical response and replay can verify it. The strict reader is configured on the reader
     * only, never on the shared mapper, so {@code format}, {@code validate}, {@code diff} and
     * {@code to-csv} keep their behaviour. A document that does not parse as exactly one JSON value,
     * that repeats an object member name, that carries an unpaired UTF-16 surrogate, a number that
     * overflows binary64, a nesting depth above {@link #MAX_DEPTH} or more than
     * {@link #MAX_CANONICAL_NODES} nodes is refused with {@link IllegalArgumentException}, which the
     * global handler maps to {@code 400 BAD_REQUEST}. {@code sizeBytes} counts the UTF-8 bytes of
     * the canonical text.</p>
     */
    public JsonCanonicalizeResponse canonicalize(JsonCanonicalizeRequest request) {
        JsonNode root;
        try {
            // Both strictness flags live on the reader: FAIL_ON_TRAILING_TOKENS refuses
            // '{"a":1} {"b":2}' (readTree alone accepts it) and STRICT_DUPLICATE_DETECTION refuses
            // a repeated object member name instead of silently keeping the last one.
            root = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readTree(request.json());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("malformed JSON: " + e.getOriginalMessage(), e);
        }
        if (root == null || root.isMissingNode()) {
            throw new IllegalArgumentException("malformed JSON: document is empty");
        }
        StringBuilder canonical = new StringBuilder();
        walkCanonical(root, 1, canonical, new CanonicalTally());
        String canonicalJson = canonical.toString();
        int sizeBytes = canonicalJson.getBytes(StandardCharsets.UTF_8).length;
        return new JsonCanonicalizeResponse(canonicalJson, sizeBytes);
    }

    /**
     * Emits the JCS representation of {@code node} into {@code out}. The node budget and the depth
     * fence run before descent, so neither the recursion frames nor the output buffer can be driven
     * past {@link #MAX_DEPTH} / {@link #MAX_CANONICAL_NODES} by an untrusted document.
     */
    private void walkCanonical(JsonNode node, int depth, StringBuilder out, CanonicalTally tally) {
        if (++tally.nodes > MAX_CANONICAL_NODES) {
            throw new IllegalArgumentException("document exceeds the maximum of " + MAX_CANONICAL_NODES
                    + " nodes");
        }
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("document depth must not exceed " + MAX_DEPTH);
        }
        if (node.isObject()) {
            // String#compareTo compares UTF-16 code units, which is exactly the RFC 8785 §3.2.3 order.
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            out.append('{');
            boolean first = true;
            for (String name : names) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                appendCanonicalString(name, out);
                out.append(':');
                walkCanonical(node.get(name), depth + 1, out, tally);
            }
            out.append('}');
            return;
        }
        if (node.isArray()) {
            out.append('[');
            boolean first = true;
            for (JsonNode element : node) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                walkCanonical(element, depth + 1, out, tally);
            }
            out.append(']');
            return;
        }
        if (node.isTextual()) {
            appendCanonicalString(node.textValue(), out);
            return;
        }
        if (node.isNumber()) {
            double number = node.doubleValue();
            if (!Double.isFinite(number)) {
                throw new IllegalArgumentException("number overflows binary64: " + node.asText());
            }
            out.append(ecmaNumberToString(number));
            return;
        }
        if (node.isBoolean()) {
            out.append(node.booleanValue() ? "true" : "false");
            return;
        }
        if (node.isNull()) {
            out.append("null");
            return;
        }
        throw new IllegalArgumentException("unsupported JSON node type: " + node.getNodeType().name());
    }

    /**
     * Appends one JCS string literal: quote, backslash and U+0000..U+001F are escaped (short forms
     * where RFC 8785 defines them, a lowercase four-hex-digit escape otherwise) and everything else — solidus,
     * U+007F and every non-ASCII character — is emitted verbatim. An unpaired UTF-16 surrogate is
     * refused in member names as well as in values, because it has no UTF-8 encoding.
     */
    private static void appendCanonicalString(String value, StringBuilder out) {
        out.append('"');
        int length = value.length();
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= length || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException("unpaired UTF-16 surrogate at index " + i);
                }
                out.append(c).append(value.charAt(i + 1));
                i++;
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("unpaired UTF-16 surrogate at index " + i);
            }
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20) {
                        out.append("\\u00").append(HEX_DIGITS[(c >> 4) & 0xF])
                                .append(HEX_DIGITS[c & 0xF]);
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /**
     * Renders a finite binary64 value the way ECMAScript's {@code Number::toString} does (RFC 8785
     * §3.2.2.3), so the same number always produces the same bytes: {@code -0} becomes {@code 0},
     * integral values below 1e21 are written in full, decimal exponents below -6 switch to the
     * {@code e±n} form.
     */
    private static String ecmaNumberToString(double value) {
        if (value == 0.0d) {
            return "0";
        }
        StringBuilder out = new StringBuilder();
        if (value < 0) {
            out.append('-');
            value = -value;
        }
        // JDK 21 Double.toString already carries the shortest round-tripping digit string.
        String decimal = Double.toString(value);
        int exponent = 0;
        int eIndex = decimal.indexOf('E');
        if (eIndex >= 0) {
            exponent = Integer.parseInt(decimal.substring(eIndex + 1));
            decimal = decimal.substring(0, eIndex);
        }
        int pointIndex = decimal.indexOf('.');
        String integerPart = pointIndex < 0 ? decimal : decimal.substring(0, pointIndex);
        String fractionPart = pointIndex < 0 ? "" : decimal.substring(pointIndex + 1);
        String digits = integerPart + fractionPart;
        int start = 0;
        while (start < digits.length() - 1 && digits.charAt(start) == '0') {
            start++;
        }
        int end = digits.length();
        while (end > start + 1 && digits.charAt(end - 1) == '0') {
            end--;
        }
        String significant = digits.substring(start, end);
        int trailingZeros = digits.length() - end;
        int k = significant.length();
        int n = exponent + trailingZeros - fractionPart.length() + k;
        if (k <= n && n <= 21) {
            out.append(significant);
            out.append("0".repeat(n - k));
        } else if (0 < n && n <= 21) {
            out.append(significant, 0, n).append('.').append(significant, n, k);
        } else if (-6 < n && n <= 0) {
            out.append("0.").append("0".repeat(-n)).append(significant);
        } else {
            out.append(significant.charAt(0));
            if (k > 1) {
                out.append('.').append(significant, 1, k);
            }
            out.append('e').append(n - 1 >= 0 ? '+' : '-').append(Math.abs(n - 1));
        }
        return out.toString();
    }

    public JsonValidateResponse validate(JsonValidateRequest request) {
        try {
            JsonNode node = objectMapper.readTree(request.json());
            String type = node.getNodeType().name();
            return new JsonValidateResponse(true, null, null, null, type);
        } catch (JsonProcessingException e) {
            JsonLocation loc = e.getLocation();
            Integer line = loc != null ? loc.getLineNr() : null;
            Integer column = loc != null ? loc.getColumnNr() : null;
            return new JsonValidateResponse(false, e.getOriginalMessage(), line, column, null);
        }
    }

    /** Queries through the {@link Fingerprints#DEFAULT default} breaker machine. */
    public JsonQueryResponse query(JsonQueryRequest request) {
        return query(request, Fingerprints.DEFAULT);
    }

    /**
     * Queries through the breaker machine of {@code fingerprint}: while that machine is
     * {@code OPEN} only this caller's queries are fast-failed with {@code 503 CIRCUIT_OPEN}; every
     * other fingerprint and the default machine keep serving.
     *
     * <p>The key is re-normalized here (idempotent on an already-normalized key) so a direct caller
     * can never reach the breaker with a value the controller would have narrowed. The last-known-good
     * cache stays content-addressed on {@code (json, jsonPath)}: the fingerprint never enters the
     * cache key.</p>
     */
    public JsonQueryResponse query(JsonQueryRequest request, String fingerprint) {
        String key = Fingerprints.normalize(fingerprint);
        JsonQueryResponse live;
        try {
            live = circuitBreaker.execute(key, () -> queryInternal(request));
        } catch (CircuitBreakerOpenException open) {
            if (request == null || !request.staleFallbackRequested()) {
                throw open;
            }
            // Degraded path: a pure read of a side structure. No breaker call, no counter change,
            // no cooldown or probe-lease movement — the rethrown exception is the same instance.
            return serveFallbackQuietly(request).orElseThrow(() -> open);
        }
        rememberQuietly(request, live);
        return live;
    }

    /**
     * Replay entry point: runs a stored query directly through the query engine, never through the
     * live {@link CircuitBreaker}. A fingerprint that is {@code OPEN} at replay time therefore cannot
     * turn a previously {@code SUCCEEDED} entry into {@code FAILED}, and a replay moves no breaker
     * counter, takes no probe lease and populates no fallback cache entry.
     */
    public JsonQueryResponse queryForReplay(JsonQueryRequest request) {
        return queryInternal(request.liveOnly());
    }

    /**
     * Best effort: a cache fault must never turn a successful live query into a failure.
     */
    private void rememberQuietly(JsonQueryRequest request, JsonQueryResponse live) {
        if (request == null) {
            return;
        }
        try {
            fallbackCache.remember(request.json(), request.jsonPath(), live);
        } catch (RuntimeException ignored) {
            // the cache is an optimisation, never a new failure mode
        }
    }

    /**
     * Best effort: a cache fault must never mask the original {@code CIRCUIT_OPEN} exception.
     */
    private Optional<JsonQueryResponse> serveFallbackQuietly(JsonQueryRequest request) {
        try {
            return fallbackCache.serve(request.json(), request.jsonPath());
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private JsonQueryResponse queryInternal(JsonQueryRequest request) {
        try {
            Object result = JsonPath.read(request.json(), request.jsonPath());
            return new JsonQueryResponse(request.jsonPath(), result);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid JSONPath syntax: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to evaluate JSONPath: " + e.getMessage(), e);
        }
    }

    /**
     * Applies an ordered RFC 6902-style operation list to a deep copy of the caller's document.
     * All-or-nothing: on the first failing operation every previously applied change is reverted in
     * reverse order and {@link JsonPatchRollbackException} carries the full transition audit.
     */
    public JsonPatchResponse patch(JsonPatchRequest request) {
        JsonNode original;
        try {
            original = objectMapper.readTree(request.json());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON content: " + e.getOriginalMessage(), e);
        }
        if (original == null) {
            throw new IllegalArgumentException("Invalid JSON content: document is empty");
        }

        PatchDocument doc = new PatchDocument(original.deepCopy());
        boolean dryRun = Boolean.TRUE.equals(request.dryRun());

        List<JsonPatchOperation> inputs = request.operations();
        List<JsonPatchOperation> audit = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            JsonPatchOperation input = inputs.get(i);
            String op = input == null ? null : trimToNull(input.op());
            String path = input == null ? null : trimToNull(input.path());
            String from = input == null ? null : trimToNull(input.from());
            JsonNode value = input == null ? null : deepCopyOrNull(input.value());
            // Caller-supplied index / status / snapshots / error are ignored: the service re-derives them.
            audit.add(new JsonPatchOperation(i, op, path, from, value,
                    JsonPatchOperation.PENDING, null, null, null));
        }

        List<Runnable> inverses = new ArrayList<>(audit.size());
        for (int i = 0; i < audit.size(); i++) {
            JsonPatchOperation entry = audit.get(i);
            JsonNode before = deepCopyOrNull(doc.resolveQuietly(entry.path()));
            try {
                inverses.add(applyOperation(doc, entry));
                JsonNode after = deepCopyOrNull(doc.resolveQuietly(entry.path()));
                audit.set(i, entry.withAudit(dryRun ? JsonPatchOperation.VALIDATED
                        : JsonPatchOperation.APPLIED, before, after, null));
            } catch (PatchFailure | IllegalArgumentException e) {
                String reason = e.getMessage() == null ? "Operation failed" : e.getMessage();
                audit.set(i, entry.withAudit(JsonPatchOperation.FAILED, before, null, reason));

                int rolledBack = 0;
                for (int j = i - 1; j >= 0; j--) {
                    JsonPatchOperation previous = audit.get(j);
                    if (!JsonPatchOperation.APPLIED.equals(previous.status())
                            && !JsonPatchOperation.VALIDATED.equals(previous.status())) {
                        continue;
                    }
                    String inverseError = null;
                    try {
                        inverses.get(j).run();
                    } catch (Exception ignored) {
                        // A failing inverse must never surface as a 500 or leak a half-patched document.
                        inverseError = "Rollback failed: " + ignored.getMessage();
                    }
                    rolledBack++;
                    audit.set(j, previous.withAudit(JsonPatchOperation.ROLLED_BACK,
                            previous.beforeValue(), deepCopyOrNull(doc.resolveQuietly(previous.path())),
                            inverseError));
                }
                throw new JsonPatchRollbackException(i, entry.op(), entry.path(), rolledBack, audit, reason);
            }
        }

        int applied = dryRun ? 0 : audit.size();
        return new JsonPatchResponse(dryRun ? null : doc.root(), applied, 0, dryRun, List.copyOf(audit));
    }

    /**
     * Applies a declarative RFC 7396 merge-patch document to the target document.
     *
     * <p>A patch that is not an object replaces the whole target; when both sides are objects the
     * members are merged recursively, a {@code null} patch member deletes that key (counting it in
     * {@code removedKeys} only when the key was actually present), and arrays or scalars replace the
     * target value wholesale. Neither request string nor the trees parsed from them are mutated, so
     * re-running the same request yields an identical response and replay can verify it.</p>
     */
    public JsonMergePatchResponse mergePatch(JsonMergePatchRequest request) {
        JsonNode target = parseTree(request.json());
        JsonNode patch = parseTree(request.patch());
        if (depthOf(patch) > MAX_DEPTH) {
            throw new IllegalArgumentException("patch depth must not exceed " + MAX_DEPTH);
        }
        if (depthOf(target) > MAX_DEPTH) {
            throw new IllegalArgumentException("document depth must not exceed " + MAX_DEPTH);
        }
        MergeTally tally = new MergeTally();
        JsonNode merged = mergeInto(target.deepCopy(), patch, tally);
        String compact = writeCompact(merged);
        return new JsonMergePatchResponse(merged, compact.getBytes(StandardCharsets.UTF_8).length,
                !merged.equals(target), tally.removedKeys);
    }

    private JsonNode mergeInto(JsonNode target, JsonNode patch, MergeTally tally) {
        if (!patch.isObject()) {
            return patch.deepCopy();
        }
        ObjectNode result = target.isObject()
                ? ((ObjectNode) target).deepCopy()
                : objectMapper.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> members = patch.fields();
        while (members.hasNext()) {
            Map.Entry<String, JsonNode> member = members.next();
            String key = member.getKey();
            JsonNode value = member.getValue();
            if (value.isNull()) {
                // A null for an absent key is a no-op and is deliberately not counted.
                if (result.has(key)) {
                    result.remove(key);
                    tally.removedKeys++;
                }
            } else {
                result.set(key, mergeInto(result.path(key), value, tally));
            }
        }
        return result;
    }

    /** A scalar is depth 1; a container is 1 + the deepest child, so the fence is strict. */
    private static int depthOf(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return 0;
        }
        if (!node.isContainerNode()) {
            return 1;
        }
        int deepest = 0;
        Iterator<JsonNode> children = node.elements();
        while (children.hasNext()) {
            deepest = Math.max(deepest, depthOf(children.next()));
        }
        return 1 + deepest;
    }

    private String writeCompact(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize JSON content: " + e.getOriginalMessage(), e);
        }
    }

    /**
     * Collapses an object tree into dot-path key/value pairs. Insertion order is preserved, arrays
     * and empty objects stay untouched leaf values, and a key that is empty or already contains the
     * separator is rejected so that {@link #unflatten(JsonUnflattenRequest)} can always rebuild the tree.
     * Every emitted path is also re-split on the separator and must yield exactly the walked name
     * chain, which keeps the round trip exact for multi-character separators as well.
     */
    public JsonFlattenResponse flatten(JsonFlattenRequest request) {
        String separator = normaliseSeparator(request.separator());
        JsonNode root = parseTree(request.json());
        if (!root.isObject()) {
            throw new IllegalArgumentException("json root must be a JSON object");
        }

        ObjectNode flattened = objectMapper.createObjectNode();
        FlattenTally tally = new FlattenTally();
        walkFlatten((ObjectNode) root, new String[0], "", 1, separator, flattened, tally);
        if (tally.keyCount > MAX_KEYS) {
            throw new IllegalArgumentException(
                    "flattened document must contain at most " + MAX_KEYS + " keys");
        }
        return new JsonFlattenResponse(flattened, tally.keyCount, tally.maxDepth);
    }

    private void walkFlatten(ObjectNode node, String[] chain, String prefix, int depth, String separator,
                             ObjectNode flattened, FlattenTally tally) {
        Iterator<Map.Entry<String, JsonNode>> members = node.fields();
        while (members.hasNext()) {
            Map.Entry<String, JsonNode> member = members.next();
            String key = member.getKey();
            // An empty member name would flatten to a path with an empty segment, which unflatten rejects
            // (row 4), so it is refused here to keep the round-trip invariant true for every accepted document.
            if (key.isEmpty()) {
                throw new IllegalArgumentException("key must not be empty");
            }
            if (key.contains(separator)) {
                throw new IllegalArgumentException(
                        "key '" + key + "' must not contain the separator '" + separator + "'");
            }
            String path = prefix.isEmpty() ? key : prefix + separator + key;
            // A self-overlapping multi-character separator can swallow a join boundary: with "aa",
            // {"ba":{"b":1}} joins to "baaab", which unflatten re-splits as ["b","ab"] and rebuilds a
            // different document. Requiring the emitted path to split back into exactly the walked name
            // chain refuses those inputs here instead of corrupting them silently there.
            String[] expected = Arrays.copyOf(chain, chain.length + 1);
            expected[chain.length] = key;
            if (!Arrays.equals(path.split(Pattern.quote(separator), -1), expected)) {
                throw new IllegalArgumentException("ambiguous key path '" + path + "' for separator '"
                        + separator + "': it does not split back into its own key segments");
            }
            JsonNode value = member.getValue();
            if (value.isObject() && !value.isEmpty()) {
                if (depth + 1 > MAX_DEPTH) {
                    throw new IllegalArgumentException("document depth must not exceed " + MAX_DEPTH);
                }
                walkFlatten((ObjectNode) value, expected, path, depth + 1, separator, flattened, tally);
            } else {
                // Arrays, empty objects and scalars are leaves: they are stored verbatim as their own value.
                flattened.set(path, value);
                tally.keyCount++;
                tally.maxDepth = Math.max(tally.maxDepth, depth);
            }
        }
    }

    /**
     * Rebuilds a nested object from flat separator-delimited keys. Every reject is an
     * {@link IllegalArgumentException} whose message names the offending key or limit.
     */
    public JsonUnflattenResponse unflatten(JsonUnflattenRequest request) {
        String separator = normaliseSeparator(request.separator());
        JsonNode root = parseTree(request.json());
        if (!root.isObject()) {
            throw new IllegalArgumentException("json root must be a JSON object");
        }

        ObjectNode flat = (ObjectNode) root;
        List<String[]> paths = new ArrayList<>();
        List<JsonNode> values = new ArrayList<>();
        int maxDepth = 0;
        Iterator<Map.Entry<String, JsonNode>> members = flat.fields();
        while (members.hasNext()) {
            Map.Entry<String, JsonNode> member = members.next();
            String key = member.getKey();
            // -1 keeps trailing empty segments so that 'a.' is reported instead of silently dropped.
            String[] segments = key.split(Pattern.quote(separator), -1);
            for (String segment : segments) {
                if (segment.isEmpty()) {
                    throw new IllegalArgumentException("empty path segment in key '" + key + "'");
                }
            }
            if (segments.length > MAX_DEPTH) {
                throw new IllegalArgumentException("document depth must not exceed " + MAX_DEPTH);
            }
            maxDepth = Math.max(maxDepth, segments.length);
            paths.add(segments);
            values.add(member.getValue());
        }
        int keyCount = paths.size();
        if (keyCount > MAX_KEYS) {
            throw new IllegalArgumentException(
                    "flat document must contain at most " + MAX_KEYS + " keys");
        }

        ObjectNode nested = objectMapper.createObjectNode();
        // Identity set of nodes this call created as interior containers: a container that arrived as a
        // leaf value must never be descended into, otherwise a key like 'a' with value {} plus 'a.b'
        // would silently swallow the leaf.
        Set<ObjectNode> branches = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < paths.size(); i++) {
            String[] segments = paths.get(i);
            String key = String.join(separator, segments);
            ObjectNode current = nested;
            for (int s = 0; s < segments.length - 1; s++) {
                JsonNode child = current.get(segments[s]);
                if (child == null) {
                    ObjectNode created = current.putObject(segments[s]);
                    branches.add(created);
                    current = created;
                } else if (child.isObject() && branches.contains(child)) {
                    current = (ObjectNode) child;
                } else {
                    throw new IllegalArgumentException("conflicting path: '" + key
                            + "' cannot be nested under '" + String.join(separator,
                            Arrays.copyOf(segments, s + 1)) + "' which is already a leaf");
                }
            }
            String leaf = segments[segments.length - 1];
            if (current.has(leaf)) {
                throw new IllegalArgumentException("conflicting path: '" + key
                        + "' duplicates an existing key or leaf");
            }
            current.set(leaf, values.get(i));
        }
        return new JsonUnflattenResponse(nested, keyCount, maxDepth);
    }

    /**
     * Exports a JSON array of flat objects as RFC 4180 CSV: header from the union of keys in
     * first-seen order, CRLF record separators, quoting only where a field needs it.
     */
    public JsonToCsvResponse toCsv(JsonToCsvRequest request) {
        char delimiter = normaliseDelimiter(request.delimiter());
        JsonNode root = parseTree(request.json());
        if (!root.isArray()) {
            throw new IllegalArgumentException("json content must be an array of objects");
        }
        ArrayNode rows = (ArrayNode) root;
        Set<String> header = new LinkedHashSet<>();
        for (JsonNode element : rows) {
            if (!element.isObject()) {
                throw new IllegalArgumentException("json array must contain only objects");
            }
            Iterator<Map.Entry<String, JsonNode>> members = element.fields();
            while (members.hasNext()) {
                Map.Entry<String, JsonNode> member = members.next();
                if (member.getValue().isContainerNode()) {
                    throw new IllegalArgumentException("nested values are not supported in CSV export");
                }
                header.add(member.getKey());
            }
        }
        int rowCount = rows.size();
        int columnCount = header.size();
        enforceCsvBounds(rowCount, columnCount);

        List<String> headers = List.copyOf(header);
        StringBuilder csv = new StringBuilder();
        appendRecord(csv, headers, delimiter);
        for (JsonNode element : rows) {
            csv.append("\r\n");
            List<String> cells = new ArrayList<>(columnCount);
            for (String name : headers) {
                JsonNode value = element.get(name);
                cells.add(value == null || value.isNull() ? "" : value.asText());
            }
            appendRecord(csv, cells, delimiter);
        }
        String text = csv.toString();
        return new JsonToCsvResponse(text, rowCount, columnCount, headers,
                text.getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * Imports RFC 4180 CSV/TSV into a JSON array of string-valued objects. A single-character
     * delimiter keeps the CSV module stateless; values stay strings so the result is deterministic.
     */
    public JsonFromCsvResponse fromCsv(JsonFromCsvRequest request) {
        char delimiter = normaliseDelimiter(request.delimiter());
        List<List<String>> records = parseCsv(stripByteOrderMark(request.csv()), delimiter);
        if (records.isEmpty()) {
            throw new IllegalArgumentException("csv content is required");
        }
        boolean hasHeader = !Boolean.FALSE.equals(request.hasHeader());
        int dataStart;
        List<String> columns;
        if (hasHeader) {
            List<String> header = records.get(0);
            columns = new ArrayList<>(header.size());
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < header.size(); i++) {
                String name = header.get(i);
                if (name.isEmpty()) {
                    name = "column" + (i + 1);
                }
                if (!seen.add(name)) {
                    throw new IllegalArgumentException("duplicate header name: " + name);
                }
                columns.add(name);
            }
            dataStart = 1;
        } else {
            int width = records.get(0).size();
            columns = new ArrayList<>(width);
            for (int i = 0; i < width; i++) {
                columns.add("column" + (i + 1));
            }
            dataStart = 0;
        }
        applyHeaderMapping(columns, request.headerMapping());
        int rowCount = records.size() - dataStart;
        int columnCount = columns.size();
        enforceCsvBounds(rowCount, columnCount);

        ArrayNode resultJson = objectMapper.createArrayNode();
        for (int r = dataStart; r < records.size(); r++) {
            List<String> record = records.get(r);
            if (record.size() > columnCount) {
                throw new IllegalArgumentException("row " + (r + 1) + " has " + record.size()
                        + " fields but the header has " + columnCount);
            }
            ObjectNode row = resultJson.addObject();
            for (int i = 0; i < columnCount; i++) {
                row.put(columns.get(i), i < record.size() ? record.get(i) : "");
            }
        }
        return new JsonFromCsvResponse(resultJson, rowCount, columnCount, List.copyOf(columns));
    }

    /**
     * Imports RFC 4180 CSV into a JSON array of string-valued objects. The first record supplies the
     * object keys (blank names map to columnN) and {@code headerMapping} optionally renames a header
     * to a different JSON property name; values stay strings so the conversion is deterministic.
     */
    public JsonCsvResponse csvToJson(JsonCsvRequest request) {
        if (request.csvContent() == null || request.csvContent().isBlank()) {
            throw new IllegalArgumentException("csvContent is required");
        }
        char delimiter = normaliseDelimiter(request.delimiter());
        List<List<String>> records = parseCsv(stripByteOrderMark(request.csvContent()), delimiter);
        if (records.isEmpty()) {
            throw new IllegalArgumentException("csvContent is required");
        }
        List<String> header = records.get(0);
        List<String> headers = new ArrayList<>(header.size());
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i);
            if (name.isEmpty()) {
                name = "column" + (i + 1);
            }
            if (!seen.add(name)) {
                throw new IllegalArgumentException("duplicate header name: " + name);
            }
            headers.add(name);
        }
        applyHeaderMapping(headers, request.headerMapping());
        int rowCount = records.size() - 1;
        int columnCount = headers.size();
        enforceCsvBounds(rowCount, columnCount);

        ArrayNode resultJson = objectMapper.createArrayNode();
        for (int r = 1; r < records.size(); r++) {
            List<String> record = records.get(r);
            if (record.size() > columnCount) {
                throw new IllegalArgumentException("row " + (r + 1) + " has " + record.size()
                        + " fields but the header has " + columnCount);
            }
            ObjectNode row = resultJson.addObject();
            for (int i = 0; i < columnCount; i++) {
                row.put(headers.get(i), i < record.size() ? record.get(i) : "");
            }
        }
        return new JsonCsvResponse(resultJson, rowCount, columnCount, List.copyOf(headers));
    }

    /**
     * Renames resolved header names in place. Every mapping key must name an existing header, every
     * value must be non-blank and the renamed set must stay unique, so no column is ever lost.
     */
    private static void applyHeaderMapping(List<String> headers, Map<String, String> headerMapping) {
        if (headerMapping == null || headerMapping.isEmpty()) {
            return;
        }
        for (String key : headerMapping.keySet()) {
            if (!headers.contains(key)) {
                throw new IllegalArgumentException(
                        "headerMapping key '" + key + "' does not match any header");
            }
        }
        Map<String, String> sourceOf = new LinkedHashMap<>();
        List<String> renamed = new ArrayList<>(headers.size());
        for (String header : headers) {
            boolean mapped = headerMapping.containsKey(header);
            String value = headerMapping.get(header);
            if (mapped && (value == null || value.isBlank())) {
                throw new IllegalArgumentException(
                        "headerMapping value for '" + header + "' must not be blank");
            }
            String name = mapped ? value : header;
            String previous = sourceOf.putIfAbsent(name, header);
            if (previous != null) {
                String culprit = mapped ? header : previous;
                throw new IllegalArgumentException(
                        "headerMapping renames header '" + culprit + "' to duplicate key '" + name + "'");
            }
            renamed.add(name);
        }
        headers.clear();
        headers.addAll(renamed);
    }

    /**
     * Exports a JSON array as Newline Delimited JSON: one compact JSON value per line, joined by a
     * single newline with no trailing newline. The output depends only on the request body.
     */
    public JsonToNdjsonResponse toNdjson(JsonToNdjsonRequest request) {
        JsonNode root = parseTree(request.json());
        if (!root.isArray()) {
            throw new IllegalArgumentException("json content must be an array");
        }
        StringBuilder ndjson = new StringBuilder();
        int lineCount = 0;
        for (JsonNode element : root) {
            if (lineCount > 0) {
                ndjson.append('\n');
            }
            try {
                ndjson.append(objectMapper.writeValueAsString(element));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid JSON content: " + e.getOriginalMessage(), e);
            }
            lineCount++;
        }
        String text = ndjson.toString();
        return new JsonToNdjsonResponse(text, lineCount, text.getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * Imports Newline Delimited JSON: each non-blank physical line is one independent JSON value,
     * blank lines and CRLF endings are tolerated, input order is preserved and a malformed line is
     * reported with its 1-based physical line number. An empty document yields an empty array.
     */
    public JsonFromNdjsonResponse fromNdjson(JsonFromNdjsonRequest request) {
        String document = Optional.ofNullable(request)
                .map(JsonFromNdjsonRequest::ndjson)
                .orElse("");
        ArrayNode records = objectMapper.createArrayNode();
        int physicalLine = 0;
        for (String raw : document.split("\n", -1)) {
            physicalLine++;
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isBlank()) {
                continue;
            }
            try {
                records.add(objectMapper.readTree(line));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid JSON on line " + physicalLine + ": "
                        + e.getOriginalMessage(), e);
            }
            if (records.size() > MAX_NDJSON_RECORDS) {
                throw new IllegalArgumentException("records must not exceed " + MAX_NDJSON_RECORDS);
            }
        }
        return new JsonFromNdjsonResponse(records, records.size());
    }

    /**
     * Resolves a single RFC 6901 JSON Pointer against the supplied document.
     *
     * <p>The pointer grammar is the one {@code json/patch} already uses ({@link #parsePointer}): split on
     * {@code /}, unescape {@code ~1} to {@code /} then {@code ~0} to {@code ~}, and treat the empty
     * pointer as the whole document. The lookup is bounded before any traversal (at most
     * {@value #MAX_POINTER_LENGTH} characters and {@value #MAX_POINTER_SEGMENTS} reference tokens), so
     * the walk costs at most 64 object/array steps. A member or in-range index that does not exist is an
     * honest {@code found=false} result, while a malformed pointer or a walk that would step through a
     * scalar is rejected with {@link IllegalArgumentException} ({@code 400 BAD_REQUEST}) rather than
     * being reported as not-found. The document is parsed and read only; nothing is mutated, so replay
     * of the same request yields the same response.</p>
     */
    public JsonPointerResponse pointer(JsonPointerRequest request) {
        JsonNode document = parseTree(request.json());
        String pointer = request.pointer();
        if (pointer.length() > MAX_POINTER_LENGTH) {
            throw new IllegalArgumentException(
                    "JSON pointer must not exceed " + MAX_POINTER_LENGTH + " characters");
        }
        List<String> tokens;
        try {
            tokens = parsePointer(pointer);
        } catch (PatchFailure e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        if (tokens.size() > MAX_POINTER_SEGMENTS) {
            throw new IllegalArgumentException(
                    "JSON pointer must not exceed " + MAX_POINTER_SEGMENTS + " segments");
        }

        JsonNode current = document;
        StringBuilder traversed = new StringBuilder();
        for (String token : tokens) {
            if (!(current instanceof ObjectNode) && !(current instanceof ArrayNode)) {
                throw new IllegalArgumentException(
                        "Cannot traverse through a scalar value at '" + traversed + "'");
            }
            JsonNode next = pointerChild(current, token);
            if (next == null) {
                return new JsonPointerResponse(pointer, false, null, null);
            }
            current = next;
            traversed.append('/').append(token.replace("~", "~0").replace("/", "~1"));
        }
        return new JsonPointerResponse(pointer, true, current, current.getNodeType().name());
    }

    /**
     * Encodes arbitrary text as one complete, quoted JSON string literal.
     *
     * <p>The literal is produced by the shared {@link ObjectMapper}, so quotes, backslashes and
     * control characters are escaped exactly the way every other {@code json/*} route escapes them
     * and a hand-rolled escaper can never drift from that output. Non-ASCII characters are left
     * verbatim, because {@code ESCAPE_NON_ASCII} is not enabled on the shared bean. {@code length}
     * counts code points, so a surrogate pair counts once. The result is a pure function of the
     * request, which is why {@code JSON_ESCAPE} is a deterministic operation type.</p>
     *
     * @throws IllegalArgumentException if the text cannot be encoded (mapped to 400 BAD_REQUEST)
     */
    public JsonEscapeResponse escape(JsonEscapeRequest request) {
        String text = request.text();
        String escaped;
        try {
            escaped = objectMapper.writeValueAsString(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("text could not be encoded as a JSON string literal: "
                    + e.getOriginalMessage(), e);
        }
        return new JsonEscapeResponse(escaped, escaped.codePointCount(0, escaped.length()));
    }

    /**
     * Decodes exactly one JSON string token back into its raw text.
     *
     * <p>The token is read as a tree so a non-string node can be rejected instead of coerced:
     * {@code readerFor(String.class)} would silently turn {@code 123} or {@code true} into text.
     * {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS} is enabled on the reader, never on the
     * shared mapper, so {@code "a" "b"} is rejected without changing the behaviour of
     * {@code format}, {@code validate}, {@code diff} or {@code to-csv}. Every rejection is an
     * {@link IllegalArgumentException}, which {@code GlobalExceptionHandler} answers with 400
     * {@code BAD_REQUEST}. {@code length} counts code points of the decoded value.</p>
     */
    public JsonUnescapeResponse unescape(JsonUnescapeRequest request) {
        JsonNode node;
        try {
            node = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(request.json());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("json must be exactly one JSON string literal: "
                    + e.getOriginalMessage(), e);
        }
        if (node == null || !node.isTextual()) {
            throw new IllegalArgumentException("json must contain a JSON string value, not a "
                    + (node == null ? "null token" : node.getNodeType().name().toLowerCase(Locale.ROOT)));
        }
        String text = node.textValue();
        return new JsonUnescapeResponse(text, text.codePointCount(0, text.length()));
    }

    /**
     * One read-only pointer step. Object members are plain lookups; an array token must be an RFC 6901
     * index, and an index at or beyond the array size is a missing target rather than an error.
     */
    private JsonNode pointerChild(JsonNode node, String token) {
        if (node instanceof ObjectNode objectNode) {
            return objectNode.get(token);
        }
        ArrayNode arrayNode = (ArrayNode) node;
        int index;
        try {
            index = PatchDocument.parseIndex(token, arrayNode.size(), false);
        } catch (PatchFailure e) {
            if (e.getMessage().startsWith("Invalid array index")) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            // A syntactically valid index past the end of the array: the target is absent.
            return null;
        }
        return index >= arrayNode.size() ? null : arrayNode.get(index);
    }

    /**
     * Compares two JSON documents and reports the structural difference at every nesting level.
     *
     * <p>Objects are compared member by member (so member order is not a change), arrays position by
     * position, and any scalar or type mismatch is one {@code CHANGED} detail carrying both rendered
     * values. Neither parsed tree is mutated and every collection preserves discovery order, so the
     * same request always yields the same response and replay can verify it. Each change appends one
     * {@link JsonDiffDetail} to {@code changed} keyed by its injective path, and added/removed
     * changes additionally append that path to {@code added}/{@code removed}.</p>
     */
    public JsonDiffResponse diff(JsonDiffRequest request) {
        JsonNode a = parseTree(request.jsonA(), "jsonA");
        JsonNode b = parseTree(request.jsonB(), "jsonB");
        if (depthOf(a) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonA depth must not exceed " + MAX_DEPTH);
        }
        if (depthOf(b) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonB depth must not exceed " + MAX_DEPTH);
        }
        DiffTally tally = new DiffTally();
        walkDiff(a, b, "", tally);
        String summary = tally.added.isEmpty() && tally.removed.isEmpty() && tally.changed.isEmpty()
                ? "No differences found"
                : tally.added.size() + " added, " + tally.removed.size() + " removed, "
                        + tally.changedOnly + " changed";
        return new JsonDiffResponse(List.copyOf(tally.added), List.copyOf(tally.removed),
                Collections.unmodifiableMap(new LinkedHashMap<>(tally.changed)), summary);
    }

    private void walkDiff(JsonNode a, JsonNode b, String path, DiffTally tally) {
        if (a.equals(b)) {
            return;
        }
        if (a.isObject() && b.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> membersA = a.fields();
            while (membersA.hasNext()) {
                Map.Entry<String, JsonNode> member = membersA.next();
                String memberPath = childPath(path, member.getKey());
                JsonNode other = b.get(member.getKey());
                if (other == null) {
                    tally.record(memberPath, writeCompact(member.getValue()), null, JsonDiffDetail.REMOVED);
                } else {
                    walkDiff(member.getValue(), other, memberPath, tally);
                }
            }
            Iterator<Map.Entry<String, JsonNode>> membersB = b.fields();
            while (membersB.hasNext()) {
                Map.Entry<String, JsonNode> member = membersB.next();
                if (!a.has(member.getKey())) {
                    tally.record(childPath(path, member.getKey()), null, writeCompact(member.getValue()),
                            JsonDiffDetail.ADDED);
                }
            }
            return;
        }
        if (a.isArray() && b.isArray()) {
            int common = Math.min(a.size(), b.size());
            for (int i = 0; i < common; i++) {
                walkDiff(a.get(i), b.get(i), indexPath(path, i), tally);
            }
            for (int i = common; i < a.size(); i++) {
                tally.record(indexPath(path, i), writeCompact(a.get(i)), null, JsonDiffDetail.REMOVED);
            }
            for (int i = common; i < b.size(); i++) {
                tally.record(indexPath(path, i), null, writeCompact(b.get(i)), JsonDiffDetail.ADDED);
            }
            return;
        }
        // Scalar values and container/scalar type mismatches: one change at this path. A mismatch of
        // the two whole documents has no member path, so it is reported at the unreachable sentinel.
        tally.record(path.isEmpty() ? ROOT_PATH : path, writeCompact(a), writeCompact(b),
                JsonDiffDetail.CHANGED);
    }

    /**
     * Generates the ordered RFC 6902 operations that turn {@code jsonA} into {@code jsonB}.
     *
     * <p>Both documents go through the same {@link #parseTree} helper and {@link #MAX_DEPTH} fence
     * as {@link #diff}. Objects are walked member by member (a B-only member becomes an {@code add},
     * an A-only member a {@code remove}, a common member recurses), arrays by common index (surplus
     * trailing A indices are removed highest-first, missing trailing B elements appended ascending),
     * and any scalar or type change becomes a {@code replace} at its own path (the empty pointer
     * replaces the whole root). Object keys are escaped as RFC 6901 reference tokens ({@code ~} to
     * {@code ~0} first, then {@code /} to {@code ~1}) and are never re-parsed, so a key such as
     * {@code -} stays a member name. The walk only reads both trees, so the same request always
     * yields byte-identical operations and replay can verify it. More than
     * {@link #MAX_GENERATE_OPERATIONS} required operations is rejected.</p>
     */
    public JsonGeneratePatchResponse generatePatch(JsonGeneratePatchRequest request) {
        JsonNode a = parseTree(request.jsonA(), "jsonA");
        JsonNode b = parseTree(request.jsonB(), "jsonB");
        if (depthOf(a) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonA depth must not exceed " + MAX_DEPTH);
        }
        if (depthOf(b) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonB depth must not exceed " + MAX_DEPTH);
        }
        GenerateTally tally = new GenerateTally();
        walkGenerate(a, b, "", tally);
        String summary = tally.operations.isEmpty()
                ? "0 operations: identical documents"
                : tally.operations.size() + " operations: " + tally.adds + " add, " + tally.removes
                        + " remove, " + tally.replaces + " replace";
        return new JsonGeneratePatchResponse(List.copyOf(tally.operations), tally.operations.size(), summary);
    }

    private void walkGenerate(JsonNode a, JsonNode b, String pointer, GenerateTally tally) {
        if (a.equals(b)) {
            return;
        }
        if (a.isObject() && b.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> membersB = b.fields();
            while (membersB.hasNext()) {
                Map.Entry<String, JsonNode> member = membersB.next();
                String childPointer = pointer + "/" + escapeToken(member.getKey());
                if (!a.has(member.getKey())) {
                    tally.emit("add", childPointer, member.getValue());
                } else {
                    walkGenerate(a.get(member.getKey()), member.getValue(), childPointer, tally);
                }
            }
            Iterator<Map.Entry<String, JsonNode>> membersA = a.fields();
            while (membersA.hasNext()) {
                Map.Entry<String, JsonNode> member = membersA.next();
                if (!b.has(member.getKey())) {
                    tally.emit("remove", pointer + "/" + escapeToken(member.getKey()), null);
                }
            }
            return;
        }
        if (a.isArray() && b.isArray()) {
            int common = Math.min(a.size(), b.size());
            for (int i = 0; i < common; i++) {
                walkGenerate(a.get(i), b.get(i), pointer + "/" + i, tally);
            }
            for (int i = a.size() - 1; i >= common; i--) {
                tally.emit("remove", pointer + "/" + i, null);
            }
            for (int i = common; i < b.size(); i++) {
                tally.emit("add", pointer + "/" + i, b.get(i));
            }
            return;
        }
        // Scalar values and container/scalar type mismatches replace this node; the empty pointer
        // addresses the whole root.
        tally.emit("replace", pointer, b);
    }

    /**
     * <p>Generates the deterministic RFC 7396 JSON merge-patch document that turns {@code jsonA} into
     * {@code jsonB}. Both documents are parsed but never mutated: a member both documents carry with
     * an equal value is omitted, a member {@code jsonB} adds or changes is emitted in {@code jsonB}
     * order, a member only {@code jsonA} carries is emitted as a {@code null} deletion in
     * {@code jsonA} order, two objects recurse, and arrays and scalars replace the target value
     * wholesale. A non-object root on either side answers {@code jsonB} as a whole-document
     * replacement, so identical objects produce {@code {}} with {@code changed=false} while
     * identical non-object roots still answer an applicable replacement.</p>
     *
     * <p>Because RFC 7396 {@code null} means "delete" rather than "set to null", a {@code jsonB}
     * that would need a member created with JSON {@code null} is refused instead of answered: a key
     * absent from {@code jsonA} but {@code null} in {@code jsonB}, or a {@code null} nested inside
     * an object replacement. Deleting an existing {@code jsonA} member, and a {@code null} inside an
     * array replacement, stay legal. Malformed documents and documents nested deeper than
     * {@link #MAX_DEPTH} levels are rejected.</p>
     */
    public JsonMergePatchGenerateResponse generateMergePatch(JsonMergePatchGenerateRequest request) {
        JsonNode a = parseTree(request.jsonA(), "jsonA");
        JsonNode b = parseTree(request.jsonB(), "jsonB");
        if (depthOf(a) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonA depth must not exceed " + MAX_DEPTH);
        }
        if (depthOf(b) > MAX_DEPTH) {
            throw new IllegalArgumentException("jsonB depth must not exceed " + MAX_DEPTH);
        }
        JsonNode patch = a.isObject() && b.isObject()
                ? mergePatchFor(a, b, "")
                : valuePatch(b, "", true);
        return new JsonMergePatchGenerateResponse(patch, !a.equals(b));
    }

    /** Builds the merge-patch object for two objects; both arguments are guaranteed to be objects. */
    private JsonNode mergePatchFor(JsonNode a, JsonNode b, String pointer) {
        ObjectNode out = objectMapper.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> membersB = b.fields();
        while (membersB.hasNext()) {
            Map.Entry<String, JsonNode> member = membersB.next();
            String key = member.getKey();
            JsonNode bVal = member.getValue();
            String childPointer = pointer + "/" + escapeToken(key);
            if (!a.has(key)) {
                out.set(key, valuePatch(bVal, childPointer, false));
                continue;
            }
            JsonNode aVal = a.get(key);
            if (aVal.equals(bVal)) {
                continue;
            }
            if (bVal.isNull()) {
                throw unrepresentableNull(childPointer);
            }
            out.set(key, aVal.isObject() && bVal.isObject()
                    ? mergePatchFor(aVal, bVal, childPointer)
                    : valuePatch(bVal, childPointer, false));
        }
        // A jsonA-only member is a deletion, emitted in jsonA order and never for a shared member.
        Iterator<Map.Entry<String, JsonNode>> membersA = a.fields();
        while (membersA.hasNext()) {
            String key = membersA.next().getKey();
            if (!b.has(key)) {
                out.putNull(key);
            }
        }
        return out;
    }

    /** Emits one value wholesale, refusing any JSON null that RFC 7396 could not represent. */
    private JsonNode valuePatch(JsonNode value, String pointer, boolean atRoot) {
        requireRepresentable(value, pointer, atRoot);
        return value.deepCopy();
    }

    /** Rejects JSON nulls RFC 7396 would read as deletions; array contents are copied verbatim. */
    private void requireRepresentable(JsonNode value, String pointer, boolean atRoot) {
        if (value.isNull()) {
            if (!atRoot) {
                throw unrepresentableNull(pointer);
            }
            return;
        }
        if (!value.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> members = value.fields();
        while (members.hasNext()) {
            Map.Entry<String, JsonNode> member = members.next();
            String childPointer = pointer + "/" + escapeToken(member.getKey());
            requireRepresentable(member.getValue(), childPointer, false);
        }
    }

    private static IllegalArgumentException unrepresentableNull(String pointer) {
        return new IllegalArgumentException("merge patch cannot represent null at " + pointer
                + ": RFC 7396 null means delete rather than set");
    }

    /** Escapes one object member name as an RFC 6901 reference token. */
    private static String escapeToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    /**
     * Renders the path of an object member. A plain name extends a dotted path; any other name is
     * bracketed and quoted so that no two distinct structural paths can render identically.
     */
    private static String childPath(String parent, String member) {
        if (isPlainName(member)) {
            return parent.isEmpty() ? member : parent + "." + member;
        }
        StringBuilder rendered = new StringBuilder(parent).append("['");
        for (int i = 0; i < member.length(); i++) {
            char c = member.charAt(i);
            if (c == '\\' || c == '\'') {
                rendered.append('\\');
            }
            rendered.append(c);
        }
        return rendered.append("']").toString();
    }

    private static String indexPath(String parent, int index) {
        return parent + "[" + index + "]";
    }

    /** A name is plain when it needs no quoting and can never be confused with another path. */
    private static boolean isPlainName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '.' || c == '[' || c == ']' || c == '\'' || c == '\\' || c == '$') {
                return false;
            }
        }
        return true;
    }

    /**
     * Accepts the two-character escape {@code \t}, a literal tab, or any other single character;
     * null or blank means comma.
     */
    private static char normaliseDelimiter(String delimiter) {
        if (delimiter == null || delimiter.isEmpty()) {
            return ',';
        }
        if ("\\t".equals(delimiter) || "\t".equals(delimiter)) {
            return '\t';
        }
        if (delimiter.isBlank()) {
            return ',';
        }
        if (delimiter.length() != 1) {
            throw new IllegalArgumentException("delimiter must be a single character");
        }
        char delimiterChar = delimiter.charAt(0);
        if (delimiterChar == '"' || delimiterChar == '\r' || delimiterChar == '\n') {
            throw new IllegalArgumentException("delimiter must not be a quote or a line break");
        }
        return delimiterChar;
    }

    private static String stripByteOrderMark(String csv) {
        return csv != null && !csv.isEmpty() && csv.charAt(0) == '\uFEFF' ? csv.substring(1) : csv;
    }

    /** Rows, columns and their product are bounded so no request materialises a huge response. */
    private static void enforceCsvBounds(int rowCount, int columnCount) {
        if (rowCount > MAX_KEYS) {
            throw new IllegalArgumentException("rows must not exceed " + MAX_KEYS);
        }
        if (columnCount > MAX_KEYS) {
            throw new IllegalArgumentException("columns must not exceed " + MAX_KEYS);
        }
        if ((long) rowCount * columnCount > MAX_CELLS) {
            throw new IllegalArgumentException("conversion exceeds " + MAX_CELLS + " cells");
        }
    }

    private static void appendRecord(StringBuilder csv, List<String> cells, char delimiter) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                csv.append(delimiter);
            }
            appendField(csv, cells.get(i), delimiter);
        }
    }

    /** RFC 4180: quote when the field carries the delimiter, a double quote, CR or LF. */
    private static void appendField(StringBuilder csv, String value, char delimiter) {
        if (value.indexOf(delimiter) < 0 && value.indexOf('"') < 0
                && value.indexOf('\r') < 0 && value.indexOf('\n') < 0) {
            csv.append(value);
            return;
        }
        csv.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                csv.append('"');
            }
            csv.append(c);
        }
        csv.append('"');
    }

    /**
     * Splits RFC 4180 text into records: quoted fields keep embedded delimiters, newlines and
     * doubled quotes; LF, CRLF and CR all terminate a record; a trailing newline adds no record.
     */
    private static List<List<String>> parseCsv(String csv, char delimiter) {
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        int state = CSV_UNQUOTED;
        int index = 0;
        int length = csv.length();
        while (index < length) {
            char c = csv.charAt(index);
            if (state == CSV_QUOTED) {
                if (c == '"') {
                    state = CSV_QUOTE_IN_QUOTED;
                } else {
                    cell.append(c);
                }
                index++;
                continue;
            }
            if (state == CSV_QUOTE_IN_QUOTED) {
                if (c == '"') {
                    cell.append('"');
                    state = CSV_QUOTED;
                    index++;
                    continue;
                }
                if (c == delimiter) {
                    record.add(cell.toString());
                    cell.setLength(0);
                    state = CSV_UNQUOTED;
                    index++;
                    continue;
                }
                if (c == '\r' || c == '\n') {
                    record.add(cell.toString());
                    cell.setLength(0);
                    records.add(record);
                    record = new ArrayList<>();
                    state = CSV_UNQUOTED;
                    index += c == '\r' && index + 1 < length && csv.charAt(index + 1) == '\n' ? 2 : 1;
                    continue;
                }
                throw new IllegalArgumentException("unexpected character after closing quote");
            }
            if (c == delimiter) {
                record.add(cell.toString());
                cell.setLength(0);
                index++;
                continue;
            }
            if (c == '\r' || c == '\n') {
                record.add(cell.toString());
                cell.setLength(0);
                records.add(record);
                record = new ArrayList<>();
                index += c == '\r' && index + 1 < length && csv.charAt(index + 1) == '\n' ? 2 : 1;
                continue;
            }
            if (c == '"' && cell.length() == 0) {
                state = CSV_QUOTED;
                index++;
                continue;
            }
            cell.append(c);
            index++;
        }
        if (state == CSV_QUOTED) {
            throw new IllegalArgumentException("unterminated quoted field");
        }
        if (state == CSV_QUOTE_IN_QUOTED || cell.length() > 0) {
            record.add(cell.toString());
            records.add(record);
        }
        return records;
    }

    private static String normaliseSeparator(String separator) {
        String value = separator == null ? DEFAULT_SEPARATOR : separator;
        if (value.isBlank()) {
            throw new IllegalArgumentException("separator must not be blank");
        }
        if (value.length() > MAX_SEPARATOR_LENGTH) {
            throw new IllegalArgumentException(
                    "separator must be at most " + MAX_SEPARATOR_LENGTH + " characters");
        }
        return value;
    }

    private JsonNode parseTree(String json) {
        return parseTree(json, null);
    }

    /**
     * Parses a JSON document, optionally naming the request field it came from. A null label keeps the
     * legacy {@code Invalid JSON content: ...} wording used by every single-document endpoint.
     */
    private JsonNode parseTree(String json, String label) {
        String prefix = label == null ? "Invalid JSON content" : "Invalid JSON content in " + label;
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node == null) {
                throw new IllegalArgumentException(prefix + ": document is empty");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(prefix + ": " + e.getOriginalMessage(), e);
        }
    }

    /** Mutable counter for the canonicalization walk: the service bean itself stays stateless. */
    private static final class CanonicalTally {
        private int nodes;
    }

    /** Mutable counters for the summary walk: the service bean itself stays stateless. */
    private static final class SummaryTally {
        private int totalNodes;
        private int maxDepth;
        private int objectCount;
        private int arrayCount;
        private int stringCount;
        private int numberCount;
        private int booleanCount;
        private int nullCount;
        private final Set<String> distinctKeys = new LinkedHashSet<>();
    }

    /** Mutable counters for the flatten walk: the service bean itself stays stateless. */
    private static final class FlattenTally {
        private int keyCount;
        private int maxDepth;
    }

    /** Mutable counter for the merge-patch walk: the service bean itself stays stateless. */
    private static final class MergeTally {
        private int removedKeys;
    }

    /** Accumulates generated operations in walk order: the service bean itself stays stateless. */
    private static final class GenerateTally {
        private final List<JsonPatchOperation> operations = new ArrayList<>();
        private int adds;
        private int removes;
        private int replaces;

        private void emit(String op, String path, JsonNode value) {
            if (operations.size() + 1 > MAX_GENERATE_OPERATIONS) {
                throw new IllegalArgumentException(
                        "patch generation must not contain more than " + MAX_GENERATE_OPERATIONS
                                + " operations");
            }
            JsonNode payload = "remove".equals(op) ? null : value.deepCopy();
            operations.add(new JsonPatchOperation(null, op, path, null, payload, null, null, null, null));
            switch (op) {
                case "add" -> adds++;
                case "remove" -> removes++;
                default -> replaces++;
            }
        }
    }

    /** Accumulates diff details in discovery order: the service bean itself stays stateless. */
    private static final class DiffTally {
        private final List<String> added = new ArrayList<>();
        private final List<String> removed = new ArrayList<>();
        private final Map<String, JsonDiffDetail> changed = new LinkedHashMap<>();
        private int changedOnly;
        private int recorded;

        private void record(String path, String oldValue, String newValue, String changeType) {
            if (++recorded > MAX_KEYS) {
                throw new IllegalArgumentException("diff must not contain more than " + MAX_KEYS + " changes");
            }
            if (JsonDiffDetail.ADDED.equals(changeType)) {
                added.add(path);
            } else if (JsonDiffDetail.REMOVED.equals(changeType)) {
                removed.add(path);
            } else {
                changedOnly++;
            }
            changed.put(path, new JsonDiffDetail(path, oldValue, newValue, changeType));
        }
    }

    private Runnable applyOperation(PatchDocument doc, JsonPatchOperation entry) {
        String op = entry.op();
        String path = entry.path();
        if (op == null || op.isBlank()) {
            throw new PatchFailure("Unknown operation: " + op);
        }
        return switch (op) {
            case "add" -> doc.addNode(path, entry.value());
            case "remove" -> doc.removeNode(path);
            case "replace" -> doc.replaceNode(path, entry.value());
            case "test" -> doc.testNode(path, entry.value());
            case "move" -> doc.moveNode(entry.from(), path);
            case "copy" -> doc.copyNode(entry.from(), path);
            default -> throw new PatchFailure("Unknown operation: " + op);
        };
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? "" : trimmed;
    }

    private static JsonNode deepCopyOrNull(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        return node.deepCopy();
    }

    /** RFC 6901 pointer parsing with {@code ~1 -> /} then {@code ~0 -> ~} unescaping. */
    private static List<String> parsePointer(String pointer) {
        if (pointer == null) {
            throw new PatchFailure("Malformed JSON Pointer: pointer must not be null or blank");
        }
        if (pointer.isEmpty()) {
            return List.of();
        }
        if (pointer.isBlank()) {
            throw new PatchFailure("Malformed JSON Pointer: pointer must not be null or blank");
        }
        if (!pointer.startsWith("/")) {
            throw new PatchFailure("Malformed JSON Pointer: " + pointer);
        }
        String[] raw = pointer.substring(1).split("/", -1);
        List<String> tokens = new ArrayList<>(raw.length);
        for (String token : raw) {
            if (token.matches(".*~(?![01]).*")) {
                throw new PatchFailure("Malformed JSON Pointer: " + pointer);
            }
            tokens.add(token.replace("~1", "/").replace("~0", "~"));
        }
        return tokens;
    }

    /** Working copy holder: a {@link JsonNode} reference cannot be reassigned from a helper. */
    private static final class PatchDocument {

        private JsonNode root;

        private PatchDocument(JsonNode root) {
            this.root = root;
        }

        private JsonNode root() {
            return root;
        }

        private JsonNode resolveQuietly(String pointer) {
            try {
                return resolve(pointer);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private JsonNode resolve(String pointer) {
            List<String> tokens = parsePointer(pointer);
            JsonNode current = root;
            for (String token : tokens) {
                current = child(current, token);
                if (current == null) {
                    return null;
                }
            }
            return current;
        }

        private JsonNode child(JsonNode node, String token) {
            if (node instanceof ObjectNode objectNode) {
                return objectNode.get(token);
            }
            if (node instanceof ArrayNode arrayNode) {
                return arrayNode.get(parseIndex(token, arrayNode.size(), false));
            }
            return null;
        }

        private JsonNode requireParent(List<String> tokens, String pointer) {
            JsonNode current = root;
            for (int i = 0; i < tokens.size() - 1; i++) {
                current = child(current, tokens.get(i));
                if (current == null) {
                    throw new PatchFailure("Missing path: " + pointer);
                }
            }
            return current;
        }

        private Runnable addNode(String pointer, JsonNode value) {
            if (value == null) {
                throw new PatchFailure("'value' is required for add/replace/test");
            }
            List<String> tokens = parsePointer(pointer);
            JsonNode added = value.deepCopy();
            if (tokens.isEmpty()) {
                JsonNode previous = root;
                root = added;
                return () -> root = previous;
            }
            JsonNode parent = requireParent(tokens, pointer);
            String last = tokens.get(tokens.size() - 1);
            if (parent instanceof ObjectNode objectNode) {
                JsonNode previous = deepCopyOrNull(objectNode.get(last));
                objectNode.set(last, added);
                if (previous == null) {
                    return () -> objectNode.remove(last);
                }
                return () -> objectNode.set(last, previous);
            }
            if (parent instanceof ArrayNode arrayNode) {
                int index = parseIndex(last, arrayNode.size(), true);
                JsonNode previous = index < arrayNode.size() ? deepCopyOrNull(arrayNode.get(index)) : null;
                arrayNode.insert(index, added);
                if (previous == null) {
                    return () -> arrayNode.remove(index);
                }
                return () -> arrayNode.set(index, previous);
            }
            throw new PatchFailure("Missing path: " + pointer);
        }

        private Runnable removeNode(String pointer) {
            List<String> tokens = parsePointer(pointer);
            if (tokens.isEmpty()) {
                throw new PatchFailure("Cannot remove the root document");
            }
            JsonNode parent = requireParent(tokens, pointer);
            String last = tokens.get(tokens.size() - 1);
            if (parent instanceof ObjectNode objectNode) {
                JsonNode removed = objectNode.remove(last);
                if (removed == null) {
                    throw new PatchFailure("Missing path: " + pointer);
                }
                JsonNode snapshot = removed.deepCopy();
                return () -> objectNode.set(last, snapshot);
            }
            if (parent instanceof ArrayNode arrayNode) {
                int index = parseIndex(last, arrayNode.size(), false);
                JsonNode snapshot = arrayNode.get(index).deepCopy();
                arrayNode.remove(index);
                return () -> arrayNode.insert(index, snapshot);
            }
            throw new PatchFailure("Missing path: " + pointer);
        }

        private Runnable replaceNode(String pointer, JsonNode value) {
            if (value == null) {
                throw new PatchFailure("'value' is required for add/replace/test");
            }
            List<String> tokens = parsePointer(pointer);
            JsonNode replacement = value.deepCopy();
            if (tokens.isEmpty()) {
                JsonNode previous = root;
                root = replacement;
                return () -> root = previous;
            }
            JsonNode parent = requireParent(tokens, pointer);
            String last = tokens.get(tokens.size() - 1);
            if (parent instanceof ObjectNode objectNode) {
                JsonNode previous = objectNode.get(last);
                if (previous == null) {
                    throw new PatchFailure("Missing path: " + pointer);
                }
                JsonNode snapshot = previous.deepCopy();
                objectNode.set(last, replacement);
                return () -> objectNode.set(last, snapshot);
            }
            if (parent instanceof ArrayNode arrayNode) {
                int index = parseIndex(last, arrayNode.size(), false);
                JsonNode snapshot = arrayNode.get(index).deepCopy();
                arrayNode.set(index, replacement);
                return () -> arrayNode.set(index, snapshot);
            }
            throw new PatchFailure("Missing path: " + pointer);
        }

        private Runnable testNode(String pointer, JsonNode value) {
            if (value == null) {
                throw new PatchFailure("'value' is required for add/replace/test");
            }
            JsonNode target = resolve(pointer);
            if (target == null) {
                throw new PatchFailure("Missing path: " + pointer);
            }
            if (!target.equals(value)) {
                throw new PatchFailure("Test operation failed at " + pointer);
            }
            return () -> {
            };
        }

        private Runnable moveNode(String from, String path) {
            if (from == null || from.isBlank()) {
                throw new PatchFailure("'from' is required for move/copy");
            }
            if (path == null || path.isBlank()) {
                throw new PatchFailure("Malformed JSON Pointer: pointer must not be null or blank");
            }
            if (path.equals(from) || path.startsWith(from + "/")) {
                throw new PatchFailure("Cannot move a node into its own descendant");
            }
            JsonNode source = resolve(from);
            if (source == null) {
                throw new PatchFailure("Missing path: " + from);
            }
            JsonNode moved = source.deepCopy();
            validateAddTarget(path);
            removeNode(from);
            Runnable addInverse = addNode(path, moved);
            return () -> {
                addInverse.run();
                addNode(from, moved.deepCopy());
            };
        }

        private Runnable copyNode(String from, String path) {
            if (from == null || from.isBlank()) {
                throw new PatchFailure("'from' is required for move/copy");
            }
            JsonNode source = resolve(from);
            if (source == null) {
                throw new PatchFailure("Missing path: " + from);
            }
            return addNode(path, source.deepCopy());
        }

        private void validateAddTarget(String pointer) {
            List<String> tokens = parsePointer(pointer);
            if (tokens.isEmpty()) {
                return;
            }
            JsonNode parent = requireParent(tokens, pointer);
            String last = tokens.get(tokens.size() - 1);
            if (parent instanceof ObjectNode) {
                return;
            }
            if (parent instanceof ArrayNode arrayNode) {
                parseIndex(last, arrayNode.size(), true);
                return;
            }
            throw new PatchFailure("Missing path: " + pointer);
        }

        static int parseIndex(String token, int size, boolean allowAppend) {
            if ("-".equals(token)) {
                if (allowAppend) {
                    return size;
                }
                throw new PatchFailure("Invalid array index: -");
            }
            if (!token.matches("0|[1-9][0-9]*")) {
                throw new PatchFailure("Invalid array index: " + token);
            }
            int index;
            try {
                index = Integer.parseInt(token);
            } catch (NumberFormatException e) {
                throw new PatchFailure("Array index out of bounds: " + token);
            }
            if (allowAppend ? index > size : index >= size) {
                throw new PatchFailure("Array index out of bounds: " + token);
            }
            return index;
        }
    }

    /** Internal operation failure carrier: the message is the audit reason surfaced to the caller. */
    private static final class PatchFailure extends RuntimeException {

        private PatchFailure(String message) {
            super(message);
        }
    }
}
