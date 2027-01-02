package com.example.utiltools.audit.service;

import com.example.utiltools.audit.model.AuditEntry;
import com.example.utiltools.audit.model.JsonQueryJournalRequest;
import com.example.utiltools.audit.model.OperationType;
import com.example.utiltools.common.RequestContext;
import com.example.utiltools.common.ReplayConflictException;
import com.example.utiltools.crypto.dto.Base32Request;
import com.example.utiltools.crypto.dto.Base32Response;
import com.example.utiltools.crypto.dto.AesDecryptRequest;
import com.example.utiltools.crypto.dto.AesDecryptResponse;
import com.example.utiltools.crypto.dto.AesEncryptRequest;
import com.example.utiltools.crypto.dto.AesEncryptResponse;
import com.example.utiltools.crypto.dto.Base58Request;
import com.example.utiltools.crypto.dto.Base58Response;
import com.example.utiltools.crypto.dto.Base45Request;
import com.example.utiltools.crypto.dto.Base45Response;
import com.example.utiltools.crypto.dto.Base85Request;
import com.example.utiltools.crypto.dto.Base85Response;
import com.example.utiltools.crypto.dto.Base64Request;
import com.example.utiltools.crypto.dto.Base64Response;
import com.example.utiltools.crypto.dto.ChecksumRequest;
import com.example.utiltools.crypto.dto.ChecksumResponse;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HexRequest;
import com.example.utiltools.crypto.dto.HexResponse;
import com.example.utiltools.crypto.dto.HmacVerifyRequest;
import com.example.utiltools.crypto.dto.HmacVerifyResponse;
import com.example.utiltools.crypto.dto.IdnRequest;
import com.example.utiltools.crypto.dto.IdnResponse;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.dto.JwtDecodeRequest;
import com.example.utiltools.crypto.dto.JwtDecodeResponse;
import com.example.utiltools.crypto.dto.JwtSignRequest;
import com.example.utiltools.crypto.dto.JwtSignResponse;
import com.example.utiltools.crypto.dto.JwtVerifyRequest;
import com.example.utiltools.crypto.dto.JwtVerifyResponse;
import com.example.utiltools.crypto.dto.Pbkdf2Request;
import com.example.utiltools.crypto.dto.Pbkdf2Response;
import com.example.utiltools.crypto.dto.TotpRequest;
import com.example.utiltools.crypto.dto.TotpResponse;
import com.example.utiltools.crypto.dto.UrlParseRequest;
import com.example.utiltools.crypto.dto.UrlParseResponse;
import com.example.utiltools.crypto.dto.UrlRequest;
import com.example.utiltools.crypto.dto.UrlResponse;
import com.example.utiltools.crypto.dto.UuidResponse;
import com.example.utiltools.crypto.dto.UuidV3Request;
import com.example.utiltools.crypto.dto.UuidV3Response;
import com.example.utiltools.crypto.dto.UuidV5Request;
import com.example.utiltools.crypto.dto.UuidV5Response;
import com.example.utiltools.crypto.service.CryptoService;
import com.example.utiltools.datetime.dto.CurrentTimeResponse;
import com.example.utiltools.datetime.dto.DateTimeBusinessDaysBetweenRequest;
import com.example.utiltools.datetime.dto.DateTimeBusinessDaysBetweenResponse;
import com.example.utiltools.datetime.dto.DateTimeBusinessDaysRequest;
import com.example.utiltools.datetime.dto.DateTimeBusinessDaysResponse;
import com.example.utiltools.datetime.dto.DateTimeConvertRequest;
import com.example.utiltools.datetime.dto.DateTimeConvertResponse;
import com.example.utiltools.datetime.dto.DateTimeCronRequest;
import com.example.utiltools.datetime.dto.DateTimeCronResponse;
import com.example.utiltools.datetime.dto.DateTimeDiffRequest;
import com.example.utiltools.datetime.dto.DateTimeDiffResponse;
import com.example.utiltools.datetime.dto.DateTimeOverlapRequest;
import com.example.utiltools.datetime.dto.DateTimeParseRequest;
import com.example.utiltools.datetime.dto.DateTimeParseResponse;
import com.example.utiltools.datetime.dto.DateTimeOverlapResponse;
import com.example.utiltools.datetime.dto.DateTimeDurationRequest;
import com.example.utiltools.datetime.dto.DateTimeDurationResponse;
import com.example.utiltools.datetime.dto.DateTimeRangeRequest;
import com.example.utiltools.datetime.dto.DateTimeRangeResponse;
import com.example.utiltools.datetime.dto.DateTimeShiftRequest;
import com.example.utiltools.datetime.dto.DateTimeShiftResponse;
import com.example.utiltools.datetime.service.DateTimeService;
import com.example.utiltools.json.dto.JsonCanonicalizeRequest;
import com.example.utiltools.json.dto.JsonCanonicalizeResponse;
import com.example.utiltools.json.dto.JsonCsvRequest;
import com.example.utiltools.json.dto.JsonCsvResponse;
import com.example.utiltools.json.dto.JsonDiffRequest;
import com.example.utiltools.json.dto.JsonDiffResponse;
import com.example.utiltools.json.dto.JsonGeneratePatchRequest;
import com.example.utiltools.json.dto.JsonGeneratePatchResponse;
import com.example.utiltools.json.dto.JsonMergePatchGenerateRequest;
import com.example.utiltools.json.dto.JsonMergePatchGenerateResponse;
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
import com.example.utiltools.json.dto.JsonMergePatchRequest;
import com.example.utiltools.json.dto.JsonMergePatchResponse;
import com.example.utiltools.json.dto.JsonPointerRequest;
import com.example.utiltools.json.dto.JsonPointerResponse;
import com.example.utiltools.json.dto.JsonQueryRequest;
import com.example.utiltools.json.dto.JsonUnescapeRequest;
import com.example.utiltools.json.dto.JsonUnescapeResponse;
import com.example.utiltools.json.dto.JsonUnflattenRequest;
import com.example.utiltools.json.dto.JsonUnflattenResponse;
import com.example.utiltools.json.dto.JsonQueryResponse;
import com.example.utiltools.json.dto.JsonSummaryRequest;
import com.example.utiltools.json.dto.JsonSummaryResponse;
import com.example.utiltools.json.dto.JsonToCsvRequest;
import com.example.utiltools.json.dto.JsonToCsvResponse;
import com.example.utiltools.json.dto.JsonToNdjsonRequest;
import com.example.utiltools.json.dto.JsonToNdjsonResponse;
import com.example.utiltools.json.dto.JsonValidateRequest;
import com.example.utiltools.json.dto.JsonValidateResponse;
import com.example.utiltools.json.service.JsonService;
import com.example.utiltools.scheduling.MaintenanceRejectionRecorder;
import com.example.utiltools.scheduling.MaintenanceTaskRejection;
import com.example.utiltools.text.dto.TextDiffRequest;
import com.example.utiltools.text.dto.TextDiffResponse;
import com.example.utiltools.text.dto.TextHtmlEntitiesRequest;
import com.example.utiltools.text.dto.TextHtmlEntitiesResponse;
import com.example.utiltools.text.dto.TextLinesRequest;
import com.example.utiltools.text.dto.TextLinesResponse;
import com.example.utiltools.text.dto.TextMatchRequest;
import com.example.utiltools.text.dto.TextMatchResponse;
import com.example.utiltools.text.dto.TextNormalizeRequest;
import com.example.utiltools.text.dto.TextNormalizeResponse;
import com.example.utiltools.text.dto.TextPadRequest;
import com.example.utiltools.text.dto.TextPadResponse;
import com.example.utiltools.text.dto.TextReplaceRequest;
import com.example.utiltools.text.dto.TextReplaceResponse;
import com.example.utiltools.text.dto.TextStatsRequest;
import com.example.utiltools.text.dto.TextStatsResponse;
import com.example.utiltools.text.dto.TextTransformRequest;
import com.example.utiltools.text.dto.TextTransformResponse;
import com.example.utiltools.text.dto.TextTruncateRequest;
import com.example.utiltools.text.dto.TextTruncateResponse;
import com.example.utiltools.text.dto.TextSimilarityRequest;
import com.example.utiltools.text.dto.TextSimilarityResponse;
import com.example.utiltools.text.dto.TextWordFrequencyRequest;
import com.example.utiltools.text.dto.TextWordFrequencyResponse;
import com.example.utiltools.text.dto.TextWrapRequest;
import com.example.utiltools.text.dto.TextWrapResponse;
import com.example.utiltools.text.exception.RegexTimeoutException;
import com.example.utiltools.text.service.TextService;
import com.example.utiltools.resilience.Fingerprints;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Journalling facade over the journalled utility operations.
 *
 * <p>Every journalled call begins a PENDING entry, invokes the underlying service once,
 * and records SUCCEEDED or FAILED before returning/rethrowing. The original exception is
 * never masked. {@link #replayInvoke(OperationType, Object)} re-dispatches the same calls
 * without journalling, so replay can never append an entry.</p>
 */
@Service
public class AuditedOperations implements MaintenanceRejectionRecorder {

    private static final String BAD_REQUEST = "BAD_REQUEST";
    private static final String INTERNAL_SERVER_ERROR = "INTERNAL_SERVER_ERROR";
    /** Bounded-budget regex evaluation abort; the journal detail stays empty as on other failures. */
    private static final String REGEX_TIMEOUT = "REGEX_TIMEOUT";
    private static final String REPLAY_CONFLICT = "REPLAY_CONFLICT";
    private static final String NOT_FOUND = "NOT_FOUND";

    private final DateTimeService dateTimeService;
    private final CryptoService cryptoService;
    private final JsonService jsonService;
    private final TextService textService;
    private final AuditJournalService journal;

    public AuditedOperations(DateTimeService dateTimeService,
                             CryptoService cryptoService,
                             JsonService jsonService,
                             TextService textService,
                             AuditJournalService journal) {
        this.dateTimeService = dateTimeService;
        this.cryptoService = cryptoService;
        this.jsonService = jsonService;
        this.textService = textService;
        this.journal = journal;
    }

    public DateTimeConvertResponse convert(DateTimeConvertRequest request) {
        return record(OperationType.DATETIME_CONVERT, request, () -> dateTimeService.convert(request));
    }

    public DateTimeDiffResponse diff(DateTimeDiffRequest request) {
        return record(OperationType.DATETIME_DIFF, request, () -> dateTimeService.diff(request));
    }

    public DateTimeShiftResponse shift(DateTimeShiftRequest request) {
        return record(OperationType.DATETIME_SHIFT, request, () -> dateTimeService.shift(request));
    }

    public DateTimeBusinessDaysResponse businessDays(DateTimeBusinessDaysRequest request) {
        return record(OperationType.DATETIME_BUSINESS_DAYS, request,
                () -> dateTimeService.businessDays(request));
    }

    public DateTimeBusinessDaysBetweenResponse businessDaysBetween(
            DateTimeBusinessDaysBetweenRequest request) {
        return record(OperationType.DATETIME_BUSINESS_DAYS_BETWEEN, request,
                () -> dateTimeService.businessDaysBetween(request));
    }

    public DateTimeRangeResponse range(DateTimeRangeRequest request) {
        return record(OperationType.DATETIME_RANGE, request, () -> dateTimeService.range(request));
    }

    public DateTimeOverlapResponse overlap(DateTimeOverlapRequest request) {
        return record(OperationType.DATETIME_OVERLAP, request, () -> dateTimeService.overlap(request));
    }

    public DateTimeCronResponse cronNext(DateTimeCronRequest request) {
        return record(OperationType.DATETIME_CRON_NEXT, request, () -> dateTimeService.cronNext(request));
    }

    public DateTimeParseResponse parseDateTime(DateTimeParseRequest request) {
        return record(OperationType.DATETIME_PARSE, request, () -> dateTimeService.parseDateTime(request));
    }

    public DateTimeDurationResponse duration(DateTimeDurationRequest request) {
        return record(OperationType.DATETIME_DURATION, request, () -> dateTimeService.duration(request));
    }

    public CurrentTimeResponse current(String timeZone) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("timeZone", timeZone);
        return record(OperationType.DATETIME_CURRENT, request, () -> dateTimeService.getCurrentTime(timeZone));
    }

    public HashResponse hash(HashRequest request) {
        return record(OperationType.CRYPTO_HASH, request, () -> cryptoService.hash(request));
    }

    // The journal redacts secretKey (SENSITIVE_FIELDS) and the signature is a presented value, not a
    // result: the entry stores both so a replay can re-run the same verification and compare the verdict.
    public HmacVerifyResponse hmacVerify(HmacVerifyRequest request) {
        return record(OperationType.CRYPTO_HMAC_VERIFY, request, () -> cryptoService.hmacVerify(request));
    }

    /**
     * PBKDF2 key derivation. The request object is journalled as-is, so the existing {@code password}
     * redaction in {@code AuditJournalService.SENSITIVE_FIELDS} hides the password from the served entry
     * while the retained original request still lets replay re-derive the key (see
     * {@link #replayInvoke(OperationType, Object)}). The journal stores the masked projection
     * ({@link Pbkdf2Response#journalView()}) rather than the derived key, so the audit read API never
     * publishes a password verifier; the caller still receives the real key.
     */
    public Pbkdf2Response pbkdf2(Pbkdf2Request request) {
        return record(OperationType.CRYPTO_PBKDF2, request, () -> cryptoService.pbkdf2(request),
                Pbkdf2Response::journalView);
    }

    public Base64Response base64(Base64Request request) {
        return record(OperationType.CRYPTO_BASE64, request, () -> cryptoService.base64(request));
    }

    // The journal redacts the Base32 secret (SENSITIVE_FIELDS "secret") and refuses replay because a TOTP
    // step is non-deterministic.
    public TotpResponse totp(TotpRequest request) {
        return record(OperationType.CRYPTO_TOTP, request, () -> cryptoService.totp(request));
    }

    /**
     * AES-GCM authenticated encryption. The request is journalled as-is, so the {@code keybase64} and
     * {@code plaintext} entries added to {@code AuditJournalService.SENSITIVE_FIELDS} hide the key and the
     * message from the served entry, while the deterministic flag is {@code false} so replay refuses the
     * entry instead of minting a second IV and ciphertext.
     */
    public AesEncryptResponse aesEncrypt(AesEncryptRequest request) {
        return record(OperationType.CRYPTO_AES_ENCRYPT, request, () -> cryptoService.aesEncrypt(request));
    }

    /**
     * AES-GCM authenticated decryption. The caller receives the real plaintext, while the journal stores
     * the masked projection ({@link AesDecryptResponse#journalView()}) so decrypted data never reaches the
     * audit read API; the retained request still keeps {@code ciphertextBase64}, {@code ivBase64} and the
     * redacted key/metadata for auditability. Non-replayable.
     */
    public AesDecryptResponse aesDecrypt(AesDecryptRequest request) {
        return record(OperationType.CRYPTO_AES_DECRYPT, request, () -> cryptoService.aesDecrypt(request),
                AesDecryptResponse::journalView);
    }

    public Base32Response base32(Base32Request request) {
        return record(OperationType.CRYPTO_BASE32, request, () -> cryptoService.base32(request));
    }

    public Base58Response base58(Base58Request request) {
        return record(OperationType.CRYPTO_BASE58, request, () -> cryptoService.base58(request));
    }

    public Base85Response base85(Base85Request request) {
        return record(OperationType.CRYPTO_BASE85, request, () -> cryptoService.base85(request));
    }

    public Base45Response base45(Base45Request request) {
        return record(OperationType.CRYPTO_BASE45, request, () -> cryptoService.base45(request));
    }

    public HexResponse hex(HexRequest request) {
        return record(OperationType.CRYPTO_HEX, request, () -> cryptoService.hex(request));
    }

    public ChecksumResponse checksum(ChecksumRequest request) {
        return record(OperationType.CRYPTO_CHECKSUM, request, () -> cryptoService.checksum(request));
    }

    public UrlResponse url(UrlRequest request) {
        return record(OperationType.CRYPTO_URL, request, () -> cryptoService.url(request));
    }

    public UrlParseResponse parseUrl(UrlParseRequest request) {
        return record(OperationType.CRYPTO_URL_PARSE, request, () -> cryptoService.parseUrl(request));
    }

    public IdnResponse idn(IdnRequest request) {
        return record(OperationType.CRYPTO_IDN, request, () -> cryptoService.idn(request));
    }

    public UuidResponse uuid(int count, boolean compact, String version) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("count", count);
        request.put("compact", compact);
        request.put("version", version);
        return record(OperationType.CRYPTO_UUID, request,
                () -> cryptoService.generateUuids(count, compact, version));
    }

    /**
     * Journals a UUIDv3 derivation as {@link OperationType#CRYPTO_UUID_V3} and returns the derived
     * identifier. The journalled request carries only the caller-supplied namespace and name, so
     * {@link #replayInvoke(OperationType, Object)} re-derives byte-identical canonical and compact values
     * instead of trusting the stored response.
     */
    public UuidV3Response uuidV3(UuidV3Request request) {
        Map<String, Object> journalled = new LinkedHashMap<>();
        journalled.put("namespace", request.namespace());
        journalled.put("name", request.name());
        return record(OperationType.CRYPTO_UUID_V3, journalled, () -> cryptoService.generateUuidV3(request));
    }

    /**
     * Journals a UUIDv5 derivation as {@link OperationType#CRYPTO_UUID_V5} and returns the derived
     * identifier. The journalled request carries only the caller-supplied namespace and name, so
     * {@link #replayInvoke(OperationType, Object)} re-derives byte-identical canonical and compact values
     * instead of trusting the stored response.
     */
    public UuidV5Response uuidV5(UuidV5Request request) {
        Map<String, Object> journalled = new LinkedHashMap<>();
        journalled.put("namespace", request.namespace());
        journalled.put("name", request.name());
        return record(OperationType.CRYPTO_UUID_V5, journalled, () -> cryptoService.generateUuidV5(request));
    }

    public JwtDecodeResponse jwtDecode(JwtDecodeRequest request) {
        return record(OperationType.CRYPTO_JWT_DECODE, request, () -> cryptoService.jwtDecode(request));
    }

    /**
     * Journals a constant-time JWT signature verification as {@link OperationType#CRYPTO_JWT_VERIFY}.
     * The journalled request keeps the caller-supplied token and secret only in the retained original
     * used by replay; {@code AuditJournalService.SENSITIVE_FIELDS} already redacts {@code token} and
     * {@code secretKey} in the served request tree, and the recorded response carries no token,
     * signature segment or secret.
     */
    public JwtVerifyResponse jwtVerify(JwtVerifyRequest request) {
        return record(OperationType.CRYPTO_JWT_VERIFY, request, () -> cryptoService.jwtVerify(request));
    }

    /**
     * Journals deterministic HMAC JWT signing as {@link OperationType#CRYPTO_JWT_SIGN}.
     * The whole request record is journalled so {@code payload}, {@code algorithm} and {@code type}
     * stay available for replay, while {@code AuditJournalService.SENSITIVE_FIELDS} already redacts
     * {@code secretKey} in the served request tree; the recorded response carries no secret.
     */
    public JwtSignResponse jwtSign(JwtSignRequest request) {
        return record(OperationType.CRYPTO_JWT_SIGN, request, () -> cryptoService.jwtSign(request));
    }

    public JsonFormatResponse format(JsonFormatRequest request) {
        return record(OperationType.JSON_FORMAT, request, () -> jsonService.format(request));
    }

    public JsonValidateResponse validate(JsonValidateRequest request) {
        return record(OperationType.JSON_VALIDATE, request, () -> jsonService.validate(request));
    }

    /**
     * The journal type is chosen once, before the call, from the request's opt-in flag: an
     * opted-in call may be answered from the last-known-good cache, so it is journalled as the
     * non-deterministic {@link OperationType#JSON_QUERY_FALLBACK} and can never replay as a live
     * deterministic result.
     */
    public JsonQueryResponse query(JsonQueryRequest request) {
        return query(request, Fingerprints.DEFAULT);
    }

    /**
     * Journalled JSONPath query executed on the breaker machine of {@code fingerprint}.
     *
     * <p>The effective key is normalized once here and journalled with the query in an internal
     * {@link JsonQueryJournalRequest} wrapper, so the entry records which caller was served without
     * touching the public {@link JsonQueryRequest} body schema. Only the normalized key is stored:
     * a raw, blank or malformed header value can never reach the journal.</p>
     */
    public JsonQueryResponse query(JsonQueryRequest request, String fingerprint) {
        OperationType type = request != null && request.staleFallbackRequested()
                ? OperationType.JSON_QUERY_FALLBACK
                : OperationType.JSON_QUERY;
        String key = Fingerprints.normalize(fingerprint);
        JsonQueryJournalRequest journalled = new JsonQueryJournalRequest(request, key);
        return record(type, journalled, () -> jsonService.query(request, key));
    }

    public JsonFlattenResponse flatten(JsonFlattenRequest request) {
        return record(OperationType.JSON_FLATTEN, request, () -> jsonService.flatten(request));
    }

    public JsonUnflattenResponse unflatten(JsonUnflattenRequest request) {
        return record(OperationType.JSON_UNFLATTEN, request, () -> jsonService.unflatten(request));
    }

    public JsonMergePatchResponse mergePatch(JsonMergePatchRequest request) {
        return record(OperationType.JSON_MERGE_PATCH, request, () -> jsonService.mergePatch(request));
    }

    public JsonMergePatchGenerateResponse generateMergePatch(JsonMergePatchGenerateRequest request) {
        return record(OperationType.JSON_MERGE_PATCH_GENERATE, request,
                () -> jsonService.generateMergePatch(request));
    }

    public JsonToCsvResponse toCsv(JsonToCsvRequest request) {
        return record(OperationType.JSON_TO_CSV, request, () -> jsonService.toCsv(request));
    }

    public JsonFromCsvResponse fromCsv(JsonFromCsvRequest request) {
        return record(OperationType.JSON_FROM_CSV, request, () -> jsonService.fromCsv(request));
    }

    public JsonCsvResponse csvToJson(JsonCsvRequest request) {
        return record(OperationType.JSON_CSV_TO_JSON, request, () -> jsonService.csvToJson(request));
    }

    public JsonToNdjsonResponse toNdjson(JsonToNdjsonRequest request) {
        return record(OperationType.JSON_TO_NDJSON, request, () -> jsonService.toNdjson(request));
    }

    public JsonFromNdjsonResponse fromNdjson(JsonFromNdjsonRequest request) {
        return record(OperationType.JSON_FROM_NDJSON, request, () -> jsonService.fromNdjson(request));
    }

    public JsonDiffResponse diff(JsonDiffRequest request) {
        return record(OperationType.JSON_DIFF, request, () -> jsonService.diff(request));
    }

    public JsonGeneratePatchResponse generatePatch(JsonGeneratePatchRequest request) {
        return record(OperationType.JSON_PATCH_GENERATE, request,
                () -> jsonService.generatePatch(request));
    }

    public JsonPointerResponse pointer(JsonPointerRequest request) {
        return record(OperationType.JSON_POINTER, request, () -> jsonService.pointer(request));
    }

    public JsonEscapeResponse escape(JsonEscapeRequest request) {
        return record(OperationType.JSON_ESCAPE, request, () -> jsonService.escape(request));
    }

    public JsonUnescapeResponse unescape(JsonUnescapeRequest request) {
        return record(OperationType.JSON_UNESCAPE, request, () -> jsonService.unescape(request));
    }

    public JsonSummaryResponse summary(JsonSummaryRequest request) {
        return record(OperationType.JSON_SUMMARY, request, () -> jsonService.summary(request));
    }

    public JsonCanonicalizeResponse canonicalize(JsonCanonicalizeRequest request) {
        return record(OperationType.JSON_CANONICALIZE, request, () -> jsonService.canonicalize(request));
    }

    public TextTransformResponse transform(TextTransformRequest request) {
        return record(OperationType.TEXT_TRANSFORM, request, () -> textService.transform(request));
    }

    public TextStatsResponse stats(TextStatsRequest request) {
        return record(OperationType.TEXT_STATS, request, () -> textService.stats(request));
    }

    public TextNormalizeResponse normalize(TextNormalizeRequest request) {
        return record(OperationType.TEXT_NORMALIZE, request, () -> textService.normalize(request));
    }

    public TextReplaceResponse replace(TextReplaceRequest request) {
        return record(OperationType.TEXT_REPLACE, request, () -> textService.replace(request));
    }

    public TextHtmlEntitiesResponse htmlEntities(TextHtmlEntitiesRequest request) {
        return record(OperationType.TEXT_HTML_ENTITIES, request, () -> textService.htmlEntities(request));
    }

    public TextWordFrequencyResponse wordFrequency(TextWordFrequencyRequest request) {
        return record(OperationType.TEXT_WORD_FREQUENCY, request, () -> textService.wordFrequency(request));
    }

    public TextSimilarityResponse similarity(TextSimilarityRequest request) {
        return record(OperationType.TEXT_SIMILARITY, request, () -> textService.similarity(request));
    }

    public TextDiffResponse textDiff(TextDiffRequest request) {
        return record(OperationType.TEXT_DIFF, request, () -> textService.diff(request));
    }

    public TextMatchResponse matches(TextMatchRequest request) {
        return record(OperationType.TEXT_REGEX_MATCHES, request, () -> textService.matches(request));
    }

    public TextTruncateResponse truncate(TextTruncateRequest request) {
        return record(OperationType.TEXT_TRUNCATE, request, () -> textService.truncate(request));
    }

    public TextWrapResponse wrap(TextWrapRequest request) {
        return record(OperationType.TEXT_WRAP, request, () -> textService.wrap(request));
    }

    public TextLinesResponse lines(TextLinesRequest request) {
        return record(OperationType.TEXT_LINES, request, () -> textService.lines(request));
    }

    public TextPadResponse pad(TextPadRequest request) {
        return record(OperationType.TEXT_PAD, request, () -> textService.pad(request));
    }

    /**
     * UTILTOOLS-198 / REQ-01: journals one refused maintenance submission as
     * {@code MAINTENANCE_SCHEDULER_REJECT}.
     *
     * <p>Called on the submitting thread by {@code MaintenanceSchedulerRejectHandler}, so the entry
     * inherits the caller's {@code requestId}. The stored request is the bounded
     * {@link MaintenanceTaskRejection} snapshot (five scalars, no payload) and the stored result is
     * the same snapshot, so the entry is payload-free like every other journalled row. Journalling
     * failures are swallowed by the handler, which is why this method may simply throw the journal's
     * own exceptions.</p>
     */
    @Override
    public void recordRejection(MaintenanceTaskRejection rejection) {
        record(OperationType.MAINTENANCE_SCHEDULER_REJECT, rejection, () -> rejection);
    }

    /**
     * Re-runs a stored operation without journalling; the single entry point used by replay.
     */
    public Object replayInvoke(OperationType operation, Object request) {
        return switch (operation) {
            case DATETIME_CONVERT -> dateTimeService.convert((DateTimeConvertRequest) request);
            case DATETIME_DIFF -> dateTimeService.diff((DateTimeDiffRequest) request);
            case DATETIME_SHIFT -> dateTimeService.shift((DateTimeShiftRequest) request);
            case DATETIME_DURATION -> dateTimeService.duration((DateTimeDurationRequest) request);
            case DATETIME_BUSINESS_DAYS -> dateTimeService.businessDays((DateTimeBusinessDaysRequest) request);
            case DATETIME_BUSINESS_DAYS_BETWEEN ->
                    dateTimeService.businessDaysBetween((DateTimeBusinessDaysBetweenRequest) request);
            case DATETIME_RANGE -> dateTimeService.range((DateTimeRangeRequest) request);
            case DATETIME_OVERLAP -> dateTimeService.overlap((DateTimeOverlapRequest) request);
            case DATETIME_CRON_NEXT -> dateTimeService.cronNext((DateTimeCronRequest) request);
            case DATETIME_PARSE -> dateTimeService.parseDateTime((DateTimeParseRequest) request);
            case DATETIME_CURRENT -> dateTimeService.getCurrentTime(timeZoneOf(request));
            case CRYPTO_HASH -> cryptoService.hash((HashRequest) request);
            case CRYPTO_HMAC_VERIFY -> cryptoService.hmacVerify((HmacVerifyRequest) request);
            // PBKDF2 is deterministic: replay re-derives the key from the retained request instead of
            // trusting the stored result, so a successful entry replays as VERIFIED.
            // The replay path returns the same masked projection the write path journalled.
            case CRYPTO_PBKDF2 -> cryptoService.pbkdf2((Pbkdf2Request) request).journalView();
            case CRYPTO_BASE64 -> cryptoService.base64((Base64Request) request);
            case CRYPTO_BASE32 -> cryptoService.base32((Base32Request) request);
            case CRYPTO_BASE58 -> cryptoService.base58((Base58Request) request);
            case CRYPTO_BASE85 -> cryptoService.base85((Base85Request) request);
            case CRYPTO_BASE45 -> cryptoService.base45((Base45Request) request);
            case CRYPTO_HEX -> cryptoService.hex((HexRequest) request);
            case CRYPTO_CHECKSUM -> cryptoService.checksum((ChecksumRequest) request);
            case CRYPTO_URL -> cryptoService.url((UrlRequest) request);
            case CRYPTO_URL_PARSE -> cryptoService.parseUrl((UrlParseRequest) request);
            case CRYPTO_IDN -> cryptoService.idn((IdnRequest) request);
            case CRYPTO_UUID -> cryptoService.generateUuids(intOf(request, "count"), booleanOf(request, "compact"),
                    stringOf(request, "version"));
            // UUIDv3 is a pure function of the journalled namespace and name: replay re-derives both the
            // canonical and compact forms, so VERIFIED proves the stored pair is reproducible byte-for-byte.
            case CRYPTO_UUID_V3 -> cryptoService.generateUuidV3(new UuidV3Request(
                    stringOf(request, "namespace"), stringOf(request, "name")));
            // UUIDv5 is a pure function of the journalled namespace and name: replay re-derives both the
            // canonical and compact forms, so VERIFIED proves the stored pair is reproducible byte-for-byte.
            case CRYPTO_UUID_V5 -> cryptoService.generateUuidV5(new UuidV5Request(
                    stringOf(request, "namespace"), stringOf(request, "name")));
            case CRYPTO_JWT_DECODE -> cryptoService.jwtDecode((JwtDecodeRequest) request);
            // Re-verifies the retained token instead of trusting the stored verdict, so a stored
            // valid=true cannot survive a request that no longer verifies.
            case CRYPTO_JWT_VERIFY -> cryptoService.jwtVerify((JwtVerifyRequest) request);
            // Re-signs the retained request instead of trusting the stored token, so a stored
            // token cannot survive a request that no longer re-derives it byte-for-byte.
            case CRYPTO_JWT_SIGN -> cryptoService.jwtSign((JwtSignRequest) request);
            // A TOTP step is wall-clock dependent: claimReplay already refuses the non-deterministic
            // operation, and this arm is the defence-in-depth refusal behind it.
            case CRYPTO_TOTP -> throw new ReplayConflictException(null,
                    "a TOTP step is wall-clock dependent and non-replayable");
            case CRYPTO_AES_ENCRYPT -> throw new ReplayConflictException(null,
                    "an AES-GCM encryption draws a fresh IV per call and is non-replayable");
            case CRYPTO_AES_DECRYPT -> throw new ReplayConflictException(null,
                    "an AES-GCM decryption is journalled for auditability only and is non-replayable");
            case JSON_FORMAT -> jsonService.format((JsonFormatRequest) request);
            case JSON_VALIDATE -> jsonService.validate((JsonValidateRequest) request);
            // liveOnly() strips the opt-in flag: replaying a stored opt-in request must never serve
            // stale data or emit fallback metadata. Replay runs through the query engine directly
            // (JsonService.queryForReplay), never through the live breaker: a fingerprint that is
            // OPEN now must not flip a previously SUCCEEDED entry to FAILED, and replay moves no
            // counter, takes no probe lease and populates no fallback cache entry.
            case JSON_QUERY -> jsonService.queryForReplay(unwrapJsonQuery(request));
            case JSON_FLATTEN -> jsonService.flatten((JsonFlattenRequest) request);
            case JSON_UNFLATTEN -> jsonService.unflatten((JsonUnflattenRequest) request);
            case JSON_MERGE_PATCH -> jsonService.mergePatch((JsonMergePatchRequest) request);
            case JSON_MERGE_PATCH_GENERATE -> jsonService.generateMergePatch(
                    (JsonMergePatchGenerateRequest) request);
            case JSON_TO_CSV -> jsonService.toCsv((JsonToCsvRequest) request);
            case JSON_FROM_CSV -> jsonService.fromCsv((JsonFromCsvRequest) request);
            case JSON_CSV_TO_JSON -> jsonService.csvToJson((JsonCsvRequest) request);
            case JSON_TO_NDJSON -> jsonService.toNdjson((JsonToNdjsonRequest) request);
            case JSON_FROM_NDJSON -> jsonService.fromNdjson((JsonFromNdjsonRequest) request);
            case JSON_DIFF -> jsonService.diff((JsonDiffRequest) request);
            case JSON_PATCH_GENERATE -> jsonService.generatePatch(
                    (JsonGeneratePatchRequest) request);
            case JSON_POINTER -> jsonService.pointer((JsonPointerRequest) request);
            case JSON_ESCAPE -> jsonService.escape((JsonEscapeRequest) request);
            case JSON_UNESCAPE -> jsonService.unescape((JsonUnescapeRequest) request);
            case JSON_SUMMARY -> jsonService.summary((JsonSummaryRequest) request);
            case JSON_CANONICALIZE -> jsonService.canonicalize(
                    (JsonCanonicalizeRequest) request);
            case TEXT_TRANSFORM -> textService.transform((TextTransformRequest) request);
            case TEXT_STATS -> textService.stats((TextStatsRequest) request);
            case TEXT_REPLACE -> textService.replace((TextReplaceRequest) request);
            case TEXT_NORMALIZE -> textService.normalize((TextNormalizeRequest) request);
            case TEXT_HTML_ENTITIES -> textService.htmlEntities((TextHtmlEntitiesRequest) request);
            case TEXT_TRUNCATE -> textService.truncate((TextTruncateRequest) request);
            case TEXT_WORD_FREQUENCY -> textService.wordFrequency((TextWordFrequencyRequest) request);
            case TEXT_SIMILARITY -> textService.similarity((TextSimilarityRequest) request);
            case TEXT_DIFF -> textService.diff((TextDiffRequest) request);
            case TEXT_REGEX_MATCHES -> textService.matches((TextMatchRequest) request);
            case TEXT_WRAP -> textService.wrap((TextWrapRequest) request);
            case TEXT_LINES -> textService.lines((TextLinesRequest) request);
            case TEXT_PAD -> textService.pad((TextPadRequest) request);
            // Asynchronous batch hashing is audit-only: a BATCH_HASH entry can never be replayed,
            // because there is no servlet-bound payload to re-run and the operation is
            // non-deterministic. Defence in depth: claimReplay refuses the same entries.
            case JSON_QUERY_FALLBACK -> throw new ReplayConflictException(null,
                    "a last-known-good fallback is non-replayable");
            case BATCH_HASH -> throw new ReplayConflictException(null,
                    "batch hashing runs asynchronously and is non-replayable");
            // A refusal is an observation of saturation at one instant, with no retained request to
            // re-run. Defence in depth: claimReplay already refuses non-deterministic entries.
            case MAINTENANCE_SCHEDULER_REJECT -> throw new ReplayConflictException(null,
                    "a maintenance scheduler refusal is journalled for visibility only and is non-replayable");
            case CONTACT_SUBMIT -> throw new ReplayConflictException(null,
                    "a contact submission is queued, fenced and non-replayable");
            // A lease renewal is wall-clock state on a live attempt: replaying it would extend a
            // lease the reaper has already decided about, so it is audit-only.
            case CONTACT_HEARTBEAT -> throw new ReplayConflictException(null,
                    "a contact dispatch lease heartbeat is non-replayable");
            // Operator replay-claim transitions are visibility-only and never replayable.
            case AUDIT_REPLAY_SUSPEND -> throw new ReplayConflictException(null,
                    "a replay suspension is an operator transition and is non-replayable");
            case AUDIT_REPLAY_RESUME -> throw new ReplayConflictException(null,
                    "a replay resume is an operator transition and is non-replayable");
            case AUDIT_REPLAY_BACKOFF_RESET -> throw new ReplayConflictException(null,
                    "a replay backoff reset is an operator transition and is non-replayable");
        };
    }

    /**
     * Journals a replay-claim suspension (REQ-04): PENDING entry with
     * {@code AUDIT_REPLAY_SUSPEND} → {@code journal.suspendReplay} → SUCCEEDED,
     * or FAILED with {@code REPLAY_CONFLICT} / {@code NOT_FOUND} on the guard
     * exceptions.
     */
    public com.example.utiltools.audit.model.AuditEntry suspendReplay(String id, String reason) {
        com.example.utiltools.audit.model.AuditEntry entry =
                beginQuietly(OperationType.AUDIT_REPLAY_SUSPEND, reason);
        String entryId = entry == null ? null : entry.id();
        try {
            com.example.utiltools.audit.model.AuditEntry result = journal.suspendReplay(id, reason);
            recordSuccess(entryId, result);
            return result;
        } catch (ReplayConflictException e) {
            recordFailure(entryId, REPLAY_CONFLICT);
            throw e;
        } catch (com.example.utiltools.common.AuditEntryNotFoundException e) {
            recordFailure(entryId, NOT_FOUND);
            throw e;
        } catch (RuntimeException e) {
            recordFailure(entryId, INTERNAL_SERVER_ERROR);
            throw e;
        }
    }

    /**
     * Journals an operator replay-backoff clear (REQ-05): PENDING entry with
     * {@code AUDIT_REPLAY_BACKOFF_RESET} → {@code journal.resetReplayBackoff} → SUCCEEDED,
     * or FAILED with {@code REPLAY_CONFLICT} / {@code NOT_FOUND} on the guard exceptions.
     *
     * <p>The entry's request is the two-key payload the operator sent — the fence instant and the
     * optional reason — and never the target entry's request or result.</p>
     */
    public AuditEntry resetReplayBackoff(String id, java.time.Instant expectedNextRetryAt,
                                         String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("expectedNextRetryAt",
                expectedNextRetryAt == null ? null : expectedNextRetryAt.toString());
        payload.put("reason", reason);
        AuditEntry entry = beginQuietly(OperationType.AUDIT_REPLAY_BACKOFF_RESET, payload);
        String entryId = entry == null ? null : entry.id();
        try {
            AuditEntry result = journal.resetReplayBackoff(id, expectedNextRetryAt, reason);
            recordSuccess(entryId, result);
            return result;
        } catch (ReplayConflictException e) {
            recordFailure(entryId, REPLAY_CONFLICT);
            throw e;
        } catch (com.example.utiltools.common.AuditEntryNotFoundException e) {
            recordFailure(entryId, NOT_FOUND);
            throw e;
        } catch (RuntimeException e) {
            recordFailure(entryId, INTERNAL_SERVER_ERROR);
            throw e;
        }
    }

    /**
     * Journals a replay-claim resume (REQ-05): PENDING entry with
     * {@code AUDIT_REPLAY_RESUME} → {@code journal.resumeReplay} → SUCCEEDED,
     * or FAILED with {@code REPLAY_CONFLICT} / {@code NOT_FOUND} on the guard
     * exceptions.
     */
    public com.example.utiltools.audit.model.AuditEntry resumeReplay(String id,
                                                                      String reason) {
        com.example.utiltools.audit.model.AuditEntry entry =
                beginQuietly(OperationType.AUDIT_REPLAY_RESUME, reason);
        String entryId = entry == null ? null : entry.id();
        try {
            com.example.utiltools.audit.model.AuditEntry result =
                    journal.resumeReplay(id, reason);
            recordSuccess(entryId, result);
            return result;
        } catch (ReplayConflictException e) {
            recordFailure(entryId, REPLAY_CONFLICT);
            throw e;
        } catch (com.example.utiltools.common.AuditEntryNotFoundException e) {
            recordFailure(entryId, NOT_FOUND);
            throw e;
        } catch (RuntimeException e) {
            recordFailure(entryId, INTERNAL_SERVER_ERROR);
            throw e;
        }
    }

    private <T> T record(OperationType operation, Object request, Supplier<T> call) {
        return record(operation, request, call, result -> result);
    }

    /**
     * Journalling variant for operations whose result must not be published verbatim: the caller still
     * receives {@code call}'s return value, while the entry stores {@code journalView.apply(result)}.
     * The replay path must return the same projection so replay compares like with like.
     */
    private <T> T record(OperationType operation, Object request, Supplier<T> call,
                         Function<T, Object> journalView) {
        AuditEntry entry = beginQuietly(operation, request);
        String id = entry == null ? null : entry.id();
        T result;
        try {
            result = call.get();
        } catch (IllegalArgumentException e) {
            recordFailure(id, BAD_REQUEST);
            throw e;
        } catch (RegexTimeoutException e) {
            recordFailure(id, REGEX_TIMEOUT);
            throw e;
        } catch (RuntimeException e) {
            recordFailure(id, INTERNAL_SERVER_ERROR);
            throw e;
        }
        recordSuccess(id, journalView.apply(result));
        return result;
    }

    /**
     * Journalling is best effort end-to-end: a failure while beginning the entry (unserialisable
     * request payload, for instance) yields a {@code null} entry and the operation still runs.
     */
    private AuditEntry beginQuietly(OperationType operation, Object request) {
        try {
            return journal.tryBegin(operation, request, RequestContext.get()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * A journal fault (no entry, entry evicted by a concurrent burst, or already advanced) is
     * swallowed: the operation outcome is what the caller asked for and must never be masked by
     * the journal writing 500s over a success or over a legitimate {@code BAD_REQUEST}.
     */
    private void recordSuccess(String id, Object result) {
        if (id == null) {
            return;
        }
        try {
            journal.succeed(id, result);
        } catch (RuntimeException e) {
            // best effort: the journal must not change the operation outcome
        }
    }

    private void recordFailure(String id, String errorCode) {
        if (id == null) {
            return;
        }
        try {
            journal.fail(id, errorCode);
        } catch (RuntimeException e) {
            // best effort: the original exception is rethrown by the caller
        }
    }

    private static String timeZoneOf(Object request) {
        if (request instanceof Map<?, ?> map) {
            Object value = map.get("timeZone");
            return value == null ? null : value.toString();
        }
        return null;
    }

    private static int intOf(Object request, String key) {
        if (request instanceof Map<?, ?> map && map.get(key) instanceof Number number) {
            return number.intValue();
        }
        return 0;
    }

    /**
     * Recovers the query from the internal journal wrapper. The stored journal tree is deliberately
     * not used: replay resolves the in-memory value, so an entry written before this wiring (a bare
     * {@link JsonQueryRequest}) still replays, and no type discriminator is published to clients.
     */
    private static JsonQueryRequest unwrapJsonQuery(Object request) {
        if (request instanceof JsonQueryJournalRequest journalled && journalled.request() != null) {
            return journalled.request().liveOnly();
        }
        if (request instanceof JsonQueryRequest query) {
            return query.liveOnly();
        }
        throw new ReplayConflictException(null,
                "a stored JSON query payload could not be resolved to a JSONPath query");
    }

    private static String stringOf(Object request, String key) {
        if (request instanceof Map<?, ?> map && map.get(key) != null) {
            return map.get(key).toString();
        }
        return null;
    }

    private static boolean booleanOf(Object request, String key) {
        if (request instanceof Map<?, ?> map && map.get(key) instanceof Boolean value) {
            return value;
        }
        return false;
    }
}
