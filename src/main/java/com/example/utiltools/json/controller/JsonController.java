package com.example.utiltools.json.controller;

import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.json.dto.JsonCanonicalizeRequest;
import com.example.utiltools.json.dto.JsonCanonicalizeResponse;
import com.example.utiltools.json.dto.JsonCsvRequest;
import com.example.utiltools.json.dto.JsonCsvResponse;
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
import com.example.utiltools.json.dto.JsonPatchRequest;
import com.example.utiltools.json.dto.JsonPatchResponse;
import com.example.utiltools.json.dto.JsonPointerRequest;
import com.example.utiltools.json.dto.JsonPointerResponse;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.dto.JsonQueryResponse;
import com.example.utiltools.json.dto.JsonSummaryRequest;
import com.example.utiltools.json.dto.JsonSummaryResponse;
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
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.resilience.Fingerprints;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/utils/json")
@Tag(name = "JSON & Data Processor Utility", description = "Endpoints for formatting, minifying, validating, querying, flattening, unflattening, atomically patching JSON structures, converting between JSON arrays and CSV/TSV tables, and converting between JSON arrays and NDJSON / JSON Lines, and diffing two JSON documents")
public class JsonController {

    private final AuditedOperations auditedOperations;
    private final JsonService jsonService;

    public JsonController(AuditedOperations auditedOperations, JsonService jsonService) {
        this.auditedOperations = auditedOperations;
        this.jsonService = jsonService;
    }

    @PostMapping("/format")
    @Operation(summary = "Pretty print or minify JSON", description = "Formats JSON with indentation or minifies it into a compact single-line string. "
            + "sortKeys=true recursively orders object field names in ascending String order for both "
            + "minified and pretty output; array element order and scalar values are preserved. "
            + "sortKeys is optional and defaults to false. "
            + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonFormatResponse> format(@Valid @RequestBody JsonFormatRequest request) {
        JsonFormatResponse result = auditedOperations.format(request);
        return ApiResponse.success(result, "JSON formatted successfully");
    }

    @PostMapping("/validate")
    @Operation(summary = "Validate JSON syntax", description = "Checks whether JSON is syntactically valid and returns node type or precise error location. "
            + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonValidateResponse> validate(@Valid @RequestBody JsonValidateRequest request) {
        JsonValidateResponse result = auditedOperations.validate(request);
        return ApiResponse.success(result, result.valid() ? "JSON is valid" : "JSON syntax is invalid");
    }

    @PostMapping("/query")
    @Operation(summary = "Query JSON using JSONPath",
            description = "Extracts nodes, objects, or arrays matching a standard JSONPath expression. "
                    + "The optional X-Client-Fingerprint header ([A-Za-z0-9_.:-]{1,64}) selects the isolated "
                    + "circuit breaker machine for this caller: an OPEN machine fast-fails only that fingerprint "
                    + "with 503 CIRCUIT_OPEN. An absent, blank or malformed header uses the default machine; "
                    + "the header is never a 400 and never part of the request body. "
                    + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR. "
                    + "A jsonPath longer than 4096 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonQueryResponse> query(@Valid @RequestBody JsonQueryRequest request,
            @RequestHeader(value = Fingerprints.HEADER, required = false) String fingerprintHeader) {
        JsonQueryResponse result = auditedOperations.query(request, Fingerprints.normalize(fingerprintHeader));
        return ApiResponse.success(result, "JSONPath executed successfully");
    }

    @PostMapping("/flatten")
    @Operation(summary = "Flatten JSON into dot-path keys", description = "Collapses an object tree into separator-joined key/value pairs while preserving insertion order. "
            + "Arrays and empty objects stay untouched leaf values, keyCount counts leaves and maxDepth counts path segments; "
            + "a key that already contains the separator is rejected so the result can always be unflattened back. "
            + "The optional separator defaults to '.', is limited to 8 characters, and a blank or over-8-character "
            + "separator is rejected with 400 VALIDATION_ERROR before the call is journalled. "
            + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonFlattenResponse> flatten(@Valid @RequestBody JsonFlattenRequest request) {
        JsonFlattenResponse result = auditedOperations.flatten(request);
        return ApiResponse.success(result, "JSON flattened successfully");
    }

    @PostMapping("/unflatten")
    @Operation(summary = "Unflatten dot-path keys into JSON", description = "Rebuilds a nested object from separator-joined keys. "
            + "The optional separator defaults to '.', is limited to 8 characters, and a blank or over-8-character "
            + "separator is rejected with 400 VALIDATION_ERROR before the call is journalled. "
            + "Empty path segments, non-object roots, conflicting paths such as 'a' together with 'a.b', "
            + "depth above 64 and more than 10000 keys are rejected with 400 BAD_REQUEST. "
            + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonUnflattenResponse> unflatten(@Valid @RequestBody JsonUnflattenRequest request) {
        JsonUnflattenResponse result = auditedOperations.unflatten(request);
        return ApiResponse.success(result, "JSON unflattened successfully");
    }

    @PostMapping("/merge-patch")
    @Operation(summary = "Apply an RFC 7396 JSON merge patch",
            description = "Applies a declarative merge-patch document to the target JSON: a null member deletes that key "
                    + "(counted in removedKeys), objects merge recursively, and arrays or scalars replace the target value wholesale. "
                    + "A non-object patch such as 7, \"abc\" or [1,2] replaces the whole target. Both documents are parsed but never mutated; "
                    + "malformed JSON returns 400 BAD_REQUEST and a patch nested beyond 64 object levels is rejected. "
                    + "A json or patch field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonMergePatchResponse> mergePatch(@Valid @RequestBody JsonMergePatchRequest request) {
        JsonMergePatchResponse result = auditedOperations.mergePatch(request);
        return ApiResponse.success(result, "JSON merge patch applied successfully");
    }

    @PostMapping("/merge-patch/generate")
    @Operation(summary = "Generate the RFC 7396 JSON merge patch between two documents",
            description = "Compares jsonA with jsonB and returns the deterministic RFC 7396 merge-patch "
                    + "document that turns jsonA into jsonB as patch, plus changed. Two objects recurse: a "
                    + "member both documents carry with an equal value is omitted, an added or changed "
                    + "member is emitted in jsonB order, a member only jsonA carries becomes a null "
                    + "deletion in jsonA order, and arrays and scalars replace the target value wholesale. "
                    + "A non-object root on either side answers jsonB as a whole-document replacement, so "
                    + "identical objects answer {} with changed=false and identical non-object roots answer "
                    + "an applicable replacement with changed=false. Because RFC 7396 null means delete "
                    + "rather than set, a jsonB that would need a member created with JSON null (a key "
                    + "absent from jsonA but null in jsonB, or a null nested inside an object replacement) "
                    + "is refused with 400 BAD_REQUEST; deleting an existing jsonA member and a null inside "
                    + "an array replacement stay legal. Malformed jsonA or jsonB and a document nested "
                    + "deeper than 64 levels return 400 BAD_REQUEST. An accepted call is journalled as "
                    + "JSON_MERGE_PATCH_GENERATE and replays to the same patch. "
                    + "A jsonA or jsonB field longer than 1000000 characters is rejected with "
                    + "400 VALIDATION_ERROR.")
    public ApiResponse<JsonMergePatchGenerateResponse> generateMergePatch(
            @Valid @RequestBody JsonMergePatchGenerateRequest request) {
        JsonMergePatchGenerateResponse result = auditedOperations.generateMergePatch(request);
        return ApiResponse.success(result, "JSON merge patch generated successfully");
    }

    @PostMapping("/patch")
    @Operation(summary = "Apply an atomic JSON Patch", description = "Applies an ordered RFC 6902-style operation list (add, remove, replace, test, move, copy) to a deep copy of the document. "
            + "On the first failure every previously applied operation is rolled back in reverse order and the request fails with 422 PATCH_ROLLBACK carrying the full audit trail. "
            + "dryRun=true validates the whole operation list and returns resultJson=null. "
            + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonPatchResponse> patch(@Valid @RequestBody JsonPatchRequest request) {
        JsonPatchResponse result = jsonService.patch(request);
        String message = result.dryRun()
                ? "JSON patch validated (dry run)"
                : "JSON patch applied successfully";
        return ApiResponse.success(result, message);
    }

    @PostMapping("/pointer")
    @Operation(summary = "Resolve an RFC 6901 JSON Pointer",
            description = "Resolves a single RFC 6901 JSON Pointer against the supplied document and returns the "
                    + "addressed node. The empty pointer \"\" addresses the whole document; otherwise the pointer "
                    + "must start with '/' and use ~1 for '/' and ~0 for '~'. found=false with value=null and "
                    + "valueType=null means the member or array index does not exist, while valueType is one of "
                    + "OBJECT, ARRAY, STRING, NUMBER, BOOLEAN or NULL when found is true. A malformed pointer, one "
                    + "longer than 1024 characters, one deeper than 64 segments, or a walk that would step through "
                    + "a scalar value returns 400 BAD_REQUEST. "
                    + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonPointerResponse> pointer(@Valid @RequestBody JsonPointerRequest request) {
        JsonPointerResponse result = auditedOperations.pointer(request);
        return ApiResponse.success(result, "JSON pointer resolved successfully");
    }

    @PostMapping("/escape")
    @Operation(summary = "Escape text into a JSON string literal",
            description = "Wraps arbitrary text in a complete, quoted JSON string literal with quotes, "
                    + "backslashes and control characters escaped, and reports its code-point length. "
                    + "Non-ASCII characters are left verbatim. Blank or over-1000000-character text is "
                    + "rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonEscapeResponse> escape(@Valid @RequestBody JsonEscapeRequest request) {
        JsonEscapeResponse result = auditedOperations.escape(request);
        return ApiResponse.success(result, "JSON string escaped successfully");
    }

    @PostMapping("/unescape")
    @Operation(summary = "Unescape a JSON string literal",
            description = "Decodes exactly one JSON string token back into its raw text; non-string values, "
                    + "malformed escapes and trailing tokens are rejected with 400 BAD_REQUEST, and blank or "
                    + "over-1000000-character json is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonUnescapeResponse> unescape(@Valid @RequestBody JsonUnescapeRequest request) {
        JsonUnescapeResponse result = auditedOperations.unescape(request);
        return ApiResponse.success(result, "JSON string unescaped successfully");
    }

    @PostMapping("/to-csv")
    @Operation(summary = "Convert a JSON array of flat objects to CSV/TSV",
            description = "Exports a JSON array of flat objects as RFC 4180 text. The header is the union of keys in "
                    + "first-seen order, records are separated by CRLF, and any field carrying the delimiter, a double quote, "
                    + "CR or LF is quoted with doubled quotes. null or absent fields become empty cells; nested objects or "
                    + "arrays, a non-array document and more than 10000 rows or columns are rejected with 400 BAD_REQUEST.")
    public ApiResponse<JsonToCsvResponse> toCsv(@Valid @RequestBody JsonToCsvRequest request) {
        JsonToCsvResponse result = auditedOperations.toCsv(request);
        return ApiResponse.success(result, "JSON converted to CSV successfully");
    }

    @PostMapping("/from-csv")
    @Operation(summary = "Convert CSV/TSV to a JSON array",
            description = "Imports RFC 4180 CSV or TSV into a JSON array of string-valued objects. Quoted fields may carry "
                    + "the delimiter, LF, CRLF or CR newlines and doubled quotes; a UTF-8 BOM is tolerated. hasHeader=true "
                    + "(the default) uses the first record for property names, mapping blank names to columnN, while "
                    + "hasHeader=false uses column1..N. headerMapping optionally renames a header to a different JSON "
                    + "property name (keys must match a header, values must be non-blank and the renamed set must stay "
                    + "unique). Duplicate header names, an unterminated quote, malformed text and more than 10000 rows "
                    + "or columns are rejected with 400 BAD_REQUEST.")
    public ApiResponse<JsonFromCsvResponse> fromCsv(@Valid @RequestBody JsonFromCsvRequest request) {
        JsonFromCsvResponse result = auditedOperations.fromCsv(request);
        return ApiResponse.success(result, "CSV converted to JSON successfully");
    }

    @PostMapping("/csv-to-json")
    @Operation(summary = "Convert CSV to a JSON array",
            description = "Imports RFC 4180 CSV into a JSON array of string-valued objects. csvContent is the CSV text; "
                    + "delimiter is optional and defaults to comma (a single character, '\\t' or a literal tab for TSV). "
                    + "The first record is the header and supplies the object keys, blank header names map to columnN; "
                    + "headerMapping optionally renames a header to a different JSON property name and must stay unique. "
                    + "Quoted fields may carry the delimiter, LF, CRLF or CR, doubled quotes and a UTF-8 BOM are tolerated. "
                    + "Duplicate header names, an unterminated quote, malformed text and more than 10000 rows or columns "
                    + "are rejected with 400 BAD_REQUEST.")
    public ApiResponse<JsonCsvResponse> csvToJson(@Valid @RequestBody JsonCsvRequest request) {
        JsonCsvResponse result = auditedOperations.csvToJson(request);
        return ApiResponse.success(result, "CSV converted to JSON successfully");
    }

    @PostMapping("/to-ndjson")
    @Operation(summary = "Convert a JSON array to NDJSON / JSON Lines",
            description = "Exports a JSON array as Newline Delimited JSON: one compact JSON value per line, joined by "
                    + "a single newline with no trailing newline. lineCount reports the record count and sizeBytes the "
                    + "UTF-8 byte size. An empty array returns an empty string with lineCount 0; malformed JSON or a "
                    + "non-array document is rejected with 400 BAD_REQUEST.")
    public ApiResponse<JsonToNdjsonResponse> toNdjson(@Valid @RequestBody JsonToNdjsonRequest request) {
        JsonToNdjsonResponse result = auditedOperations.toNdjson(request);
        return ApiResponse.success(result, "JSON converted to NDJSON successfully");
    }

    @PostMapping("/from-ndjson")
    @Operation(summary = "Convert NDJSON / JSON Lines to a JSON array",
            description = "Imports Newline Delimited JSON: each non-blank physical line is parsed as one independent "
                    + "JSON value (objects, arrays or scalars) in input order; blank lines and CRLF line endings are "
                    + "tolerated. An empty document yields an empty array, a malformed line is rejected with 400 "
                    + "BAD_REQUEST naming its 1-based physical line number, and more than 10000 records is rejected.")
    public ApiResponse<JsonFromNdjsonResponse> fromNdjson(@Valid @RequestBody JsonFromNdjsonRequest request) {
        JsonFromNdjsonResponse result = auditedOperations.fromNdjson(request);
        return ApiResponse.success(result, "NDJSON converted to JSON successfully");
    }

    @PostMapping("/diff")
    @Operation(summary = "Diff two JSON documents",
            description = "Compares jsonA with jsonB and reports added, removed and changed paths. Objects are "
                    + "compared member by member in first-seen order, arrays position by position ([0], [1], ...), "
                    + "and a scalar or type change is reported at its own path; a whole-root mismatch is reported at "
                    + "'$'. changed maps each path to a JsonDiffDetail whose changeType is ADDED, REMOVED or CHANGED, "
                    + "carrying compact JSON oldValue/newValue (null on the missing side), and summary reads '<n> "
                    + "added, <n> removed, <n> changed' or 'No differences found'. Malformed jsonA or jsonB returns "
                    + "400 BAD_REQUEST naming that field, and a document nested deeper than 64 levels or producing "
                    + "more than 10000 changes is rejected. "
                    + "A jsonA or jsonB field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonDiffResponse> diff(@Valid @RequestBody JsonDiffRequest request) {
        JsonDiffResponse result = auditedOperations.diff(request);
        return ApiResponse.success(result, "JSON documents diffed successfully");
    }

    @PostMapping("/patch/generate")
    @Operation(summary = "Generate an RFC 6902 JSON Patch from two documents",
            description = "Compares jsonA with jsonB and returns the ordered RFC 6902 operations that transform "
                    + "jsonA into jsonB, so the result can be applied through POST /api/v1/utils/json/patch. "
                    + "Objects are compared member by member: a member only in jsonB becomes an add, a member "
                    + "only in jsonA a remove, and a common member recurses. Arrays are compared by common "
                    + "index: surplus trailing jsonA elements are removed highest index first, then missing "
                    + "trailing jsonB elements are appended in ascending index order. Any scalar or type change "
                    + "at a path becomes a replace there, and a whole-root change replaces the empty pointer "
                    + "\"\". Object keys are escaped per RFC 6901 (~ becomes ~0, then / becomes ~1). Each "
                    + "operation carries op (add, remove or replace), an RFC 6901 path and value for add and "
                    + "replace only; operationCount equals operations.size() and summary reads '<n> operations: "
                    + "<a> add, <r> remove, <p> replace' or '0 operations: identical documents'. Malformed "
                    + "jsonA or jsonB, a document nested deeper than 64 levels and documents requiring more "
                    + "than 100 operations return 400 BAD_REQUEST. "
                    + "A jsonA or jsonB field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonGeneratePatchResponse> generatePatch(
            @Valid @RequestBody JsonGeneratePatchRequest request) {
        JsonGeneratePatchResponse result = auditedOperations.generatePatch(request);
        return ApiResponse.success(result, "JSON patch generated successfully");
    }

    @PostMapping("/summary")
    @Operation(summary = "Summarise JSON document shape",
            description = "Parses one JSON document and reports its root type (OBJECT, ARRAY, STRING, NUMBER, "
                    + "BOOLEAN or NULL), maximum nesting depth (the root counts as depth 1), total node count, "
                    + "per-node-type counts, leaf count (strings, numbers, booleans and nulls) and the number of "
                    + "distinct object field names across the whole document. Malformed JSON, a document deeper "
                    + "than 64 and a document with more than 100000 nodes are rejected with 400 BAD_REQUEST.")
    public ApiResponse<JsonSummaryResponse> summary(@Valid @RequestBody JsonSummaryRequest request) {
        JsonSummaryResponse result = auditedOperations.summary(request);
        return ApiResponse.success(result, "JSON summarised successfully");
    }

    @PostMapping("/canonicalize")
    @Operation(summary = "Canonicalize JSON per RFC 8785",
            description = "Serializes one JSON document in the RFC 8785 JSON Canonicalization Scheme "
                    + "form as canonicalJson, with sizeBytes its UTF-8 byte length: object member names "
                    + "are sorted by UTF-16 code units, array order is preserved, no insignificant "
                    + "whitespace is emitted, strings are minimally escaped (quote, backslash and "
                    + "U+0000..U+001F only) and numbers use ECMAScript Number::toString formatting, so "
                    + "the result is a stable byte sequence for signatures, checksums and equality "
                    + "checks. Malformed JSON, trailing tokens, duplicate member names, unpaired UTF-16 "
                    + "surrogates, numbers that overflow binary64, depth above 64 or more than 100000 "
                    + "nodes are rejected with 400 BAD_REQUEST. Any root type (object, array, string, "
                    + "number, boolean or null) is accepted. "
                    + "A json field longer than 1000000 characters is rejected with 400 VALIDATION_ERROR.")
    public ApiResponse<JsonCanonicalizeResponse> canonicalize(
            @Valid @RequestBody JsonCanonicalizeRequest request) {
        JsonCanonicalizeResponse result = auditedOperations.canonicalize(request);
        return ApiResponse.success(result, "JSON canonicalized successfully");
    }
}
