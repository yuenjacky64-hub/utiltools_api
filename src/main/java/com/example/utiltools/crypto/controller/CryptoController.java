package com.example.utiltools.crypto.controller;

import com.example.utiltools.audit.service.AuditedOperations;
import com.example.utiltools.common.ApiResponse;
import com.example.utiltools.crypto.dto.Base32Request;
import com.example.utiltools.crypto.dto.Base32Response;
import com.example.utiltools.crypto.dto.AesDecryptRequest;
import com.example.utiltools.crypto.dto.AesDecryptResponse;
import com.example.utiltools.crypto.dto.AesEncryptRequest;
import com.example.utiltools.crypto.dto.AesEncryptResponse;
import com.example.utiltools.crypto.dto.Base58Request;
import com.example.utiltools.crypto.dto.Base58Response;
import com.example.utiltools.crypto.dto.Base85Request;
import com.example.utiltools.crypto.dto.Base85Response;
import com.example.utiltools.crypto.dto.Base45Request;
import com.example.utiltools.crypto.dto.Base45Response;
import com.example.utiltools.crypto.dto.Base64Request;
import com.example.utiltools.crypto.dto.Base64Response;
import com.example.utiltools.crypto.dto.ChecksumRequest;
import com.example.utiltools.crypto.dto.ChecksumResponse;
import com.example.utiltools.crypto.dto.HashRequest;
import com.example.utiltools.crypto.dto.HexRequest;
import com.example.utiltools.crypto.dto.HexResponse;
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.dto.HmacVerifyRequest;
import com.example.utiltools.crypto.dto.HmacVerifyResponse;
import com.example.utiltools.crypto.dto.IdnRequest;
import com.example.utiltools.crypto.dto.IdnResponse;
import com.example.utiltools.crypto.dto.JwtDecodeRequest;
import com.example.utiltools.crypto.dto.JwtDecodeResponse;
import com.example.utiltools.crypto.dto.JwtSignRequest;
import com.example.utiltools.crypto.dto.JwtSignResponse;
import com.example.utiltools.crypto.dto.JwtVerifyRequest;
import com.example.utiltools.crypto.dto.JwtVerifyResponse;
import com.example.utiltools.crypto.dto.Pbkdf2Request;
import com.example.utiltools.crypto.dto.Pbkdf2Response;
import com.example.utiltools.crypto.dto.RandomResponse;
import com.example.utiltools.crypto.dto.TotpRequest;
import com.example.utiltools.crypto.dto.TotpResponse;
import com.example.utiltools.crypto.dto.UrlParseRequest;
import com.example.utiltools.crypto.dto.UrlParseResponse;
import com.example.utiltools.crypto.dto.UrlRequest;
import com.example.utiltools.crypto.dto.UrlResponse;
import com.example.utiltools.crypto.dto.UuidInspectResponse;
import com.example.utiltools.crypto.dto.UuidResponse;
import com.example.utiltools.crypto.dto.UuidV3Request;
import com.example.utiltools.crypto.dto.UuidV3Response;
import com.example.utiltools.crypto.dto.UuidV5Request;
import com.example.utiltools.crypto.dto.UuidV5Response;
import com.example.utiltools.crypto.service.CryptoService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/utils/crypto")
@Tag(name = "Crypto & Encoding Utility", description = "Endpoints for cryptographic hashing, HMAC signatures, CRC32/CRC32C/Adler32 checksums, Base58 encoding/decoding, RFC 4648 hexadecimal encoding/decoding, Base32 encoding/decoding, Base64 encoding/decoding, URL percent-encoding/decoding, decode-only JWT inspection, RFC 6238 TOTP generation/verification, UUID generation and UUIDv3/UUIDv5 name-based derivation, PBKDF2 password-based key derivation, and AES-GCM authenticated encryption/decryption")
public class CryptoController {

    private final AuditedOperations auditedOperations;
    private final CryptoService cryptoService;

    public CryptoController(AuditedOperations auditedOperations, CryptoService cryptoService) {
        this.auditedOperations = auditedOperations;
        this.cryptoService = cryptoService;
    }

    @PostMapping("/hash")
    @Operation(summary = "Generate cryptographic hash digest", description = "Computes SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1 or HMAC digests")
    public ApiResponse<HashResponse> hash(@Valid @RequestBody HashRequest request) {
        HashResponse result = auditedOperations.hash(request);
        return ApiResponse.success(result, "Hash generated successfully");
    }

    @PostMapping("/hmac/verify")
    @Operation(summary = "Verify an HMAC signature in constant time", description = "Computes HmacSHA-224/256/384/512, HmacSHA512/224/256, HmacSHA3-256/384/512, HmacSHA-1 or HmacMD5 over the UTF-8 content with the UTF-8 secretKey and compares it to the presented hex signature with MessageDigest.isEqual; answers valid=true only on an exact match")
    public ApiResponse<HmacVerifyResponse> hmacVerify(@Valid @RequestBody HmacVerifyRequest request) {
        HmacVerifyResponse result = auditedOperations.hmacVerify(request);
        return ApiResponse.success(result, "HMAC verification complete");
    }

    @PostMapping("/pbkdf2")
    @Operation(summary = "Derive a key from a password with PBKDF2", description = "Deterministic PBKDF2-HMAC-SHA256 or PBKDF2-HMAC-SHA512 derivation (iterations 1..1000000, key 16..128 bytes) returning the lowercase hex key and the effective JCE algorithm")
    public ResponseEntity<ApiResponse<Pbkdf2Response>> pbkdf2(@Valid @RequestBody Pbkdf2Request request) {
        return ResponseEntity.ok(ApiResponse.success(auditedOperations.pbkdf2(request)));
    }

    @PostMapping("/base64")
    @Operation(summary = "Encode or decode Base64 strings", description = "Supports standard Base64 and URL-safe Base64 with UTF-8 encoding; a decode whose bytes are not valid UTF-8 is rejected with 400 BAD_REQUEST")
    public ApiResponse<Base64Response> base64(@Valid @RequestBody Base64Request request) {
        Base64Response result = auditedOperations.base64(request);
        return ApiResponse.success(result, "Base64 operation completed successfully");
    }

    @PostMapping("/base32")
    @Operation(summary = "Encode or decode Base32 strings", description = "Deterministic RFC 4648 Base32 (alphabet A-Z2-7) over UTF-8 bytes; encoding emits uppercase padded output, decoding accepts padded or unpadded input case-insensitively")
    public ApiResponse<Base32Response> base32(@Valid @RequestBody Base32Request request) {
        Base32Response result = auditedOperations.base32(request);
        return ApiResponse.success(result, "Base32 operation completed successfully");
    }

    @PostMapping("/base58")
    @Operation(summary = "Encode or decode Base58 strings",
            description = "Deterministic Bitcoin-alphabet Base58 over UTF-8 bytes; encoding emits one leading '1' "
                    + "per leading NUL byte, decoding preserves leading-zero bytes and rejects any character outside "
                    + "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz or invalid UTF-8 with 400 BAD_REQUEST")
    public ApiResponse<Base58Response> base58(@Valid @RequestBody Base58Request request) {
        Base58Response result = auditedOperations.base58(request);
        return ApiResponse.success(result, "Base58 operation completed successfully");
    }

    @PostMapping("/base85")
    @Operation(summary = "Encode or decode RFC 1924 Base85 strings",
            description = "Deterministic RFC 1924 Base85 over UTF-8 bytes (alphabet "
                    + "0-9A-Za-z!#$%&()*+-;<=>?@^_`{|}~); encoding consumes 4-byte big-endian groups and emits "
                    + "5 characters each, zero-padding a final partial group and emitting ceil(5n/4) characters "
                    + "overall, decoding pads the final group with the digit 'u' and rounds the reconstructed "
                    + "group to the nearest multiple of 256^r (r = missing bytes, so 256^3 for a 1-byte tail) "
                    + "before keeping its leading bytes, and off-alphabet "
                    + "characters or bytes that are not valid UTF-8 are rejected with "
                    + "400 BAD_REQUEST. Content is capped at 8192 characters.")
    public ApiResponse<Base85Response> base85(@Valid @RequestBody Base85Request request) {
        Base85Response result = auditedOperations.base85(request);
        return ApiResponse.success(result, "Base85 operation completed successfully");
    }

    @PostMapping("/base45")
    @Operation(summary = "Encode or decode RFC 9285 Base45 strings",
            description = "Deterministic RFC 9285 Base45 over UTF-8 bytes (alphabet "
                    + "0-9A-Z $%*+-./:); encoding emits three characters per byte pair, "
                    + "least-significant digit first, and two characters for a final single byte, "
                    + "decoding rejects a length of 3k+1 characters, out-of-range groups, characters "
                    + "outside the alphabet (lowercase included) and byte sequences that are not valid "
                    + "UTF-8 with 400 BAD_REQUEST. Content is capped at 8192 characters.")
    public ApiResponse<Base45Response> base45(@Valid @RequestBody Base45Request request) {
        Base45Response result = auditedOperations.base45(request);
        return ApiResponse.success(result, "Base45 operation completed successfully");
    }

    @PostMapping("/hex")
    @Operation(summary = "RFC 4648 hexadecimal encode/decode",
            description = "Deterministic RFC 4648 hexadecimal codec over UTF-8 bytes; encoding emits exactly two "
                    + "uppercase hex digits per byte, decoding accepts either case after trimming outer whitespace "
                    + "and rejects odd-length input, non-hex characters or byte sequences that are not valid UTF-8 "
                    + "with 400 BAD_REQUEST. Content is capped at 8192 characters.")
    public ApiResponse<HexResponse> hex(@Valid @RequestBody HexRequest request) {
        HexResponse result = auditedOperations.hex(request);
        return ApiResponse.success(result, "Hex operation completed successfully");
    }

    @PostMapping("/checksum")
    @Operation(summary = "Compute CRC32, CRC32C or Adler32 checksum",
            description = "Deterministic fast non-cryptographic checksum over the UTF-8 bytes of content; "
                    + "algorithm is one of CRC32, CRC32C or ADLER32 (case-insensitive) and the response carries "
                    + "the normalised uppercase algorithm, exactly eight uppercase zero-padded hex digits and the "
                    + "matching unsigned 32-bit decimal value. Blank content, content over 8192 characters or an "
                    + "unsupported algorithm is rejected with 400 VALIDATION_ERROR before any checksum runs.")
    public ApiResponse<ChecksumResponse> checksum(@Valid @RequestBody ChecksumRequest request) {
        ChecksumResponse result = auditedOperations.checksum(request);
        return ApiResponse.success(result, "Checksum operation completed successfully");
    }

    @PostMapping("/url")
    @Operation(summary = "Percent-encode or decode URL components", description = "Deterministic UTF-8 percent-encoding for COMPONENT (RFC 3986 unreserved bytes, space as %20), PATH (additionally preserves /) and FORM (application/x-www-form-urlencoded, space as +) modes. Content is capped at 8192 characters.")
    public ApiResponse<UrlResponse> url(@Valid @RequestBody UrlRequest request) {
        UrlResponse result = auditedOperations.url(request);
        return ApiResponse.success(result, "URL operation completed successfully");
    }

    @PostMapping("/url/parse")
    @Operation(summary = "Parse a URL into its components",
            description = "Decomposes an absolute or relative hierarchical URL into scheme, userInfo, host, port, "
                    + "raw path, raw query, fragment, and an ordered, duplicate-preserving decoded query-parameter "
                    + "list. '+' decodes as space, empty values stay empty strings, absent components are null, and "
                    + "userInfo/path/query/fragment are returned still percent-encoded. At most 128 query parameters "
                    + "are accepted. Opaque URIs, malformed URIs, illegal ports, bad percent escapes, invalid UTF-8 "
                    + "or more than 128 query parameters return 400 BAD_REQUEST.")
    public ApiResponse<UrlParseResponse> parseUrl(@Valid @RequestBody UrlParseRequest request) {
        UrlParseResponse result = auditedOperations.parseUrl(request);
        return ApiResponse.success(result, "URL parse completed successfully");
    }

    @PostMapping("/idn")
    @Operation(summary = "Convert IDN domains between Unicode and Punycode (xn--)",
            description = "Converts an internationalized domain name with java.net.IDN: ENCODE returns the "
                    + "ASCII/Punycode form (IDN.toASCII with STD3 ASCII rules), DECODE returns the Unicode form "
                    + "(IDN.toUnicode). The response always carries both ascii and unicode so a round trip can be "
                    + "checked in one call; changed reports whether input differs from result. Journalled as "
                    + "CRYPTO_IDN.")
    public ApiResponse<IdnResponse> idn(@Valid @RequestBody IdnRequest request) {
        IdnResponse result = auditedOperations.idn(request);
        return ApiResponse.success(result, "IDN conversion completed successfully");
    }

    @PostMapping("/jwt/decode")
    @Operation(summary = "Decode a compact JWT without verifying it",
            description = "Strict RFC 7519/7515 compact-token decoder: exactly three dot-separated base64url segments, "
                    + "JSON-object header and payload, header.alg required and header.typ optional. Decode-only: the "
                    + "signature is never verified and is reported only as signaturePresent/signatureBytes, so "
                    + "verified is always false. The raw token and signature value are never echoed.")
    public ApiResponse<JwtDecodeResponse> jwtDecode(@Valid @RequestBody JwtDecodeRequest request) {
        JwtDecodeResponse result = auditedOperations.jwtDecode(request);
        return ApiResponse.success(result, "JWT decoded successfully (signature not verified)");
    }

    @PostMapping("/jwt/verify")
    @Operation(summary = "Verify an HS256/HS384/HS512 JWT signature in constant time",
            description = "Strict RFC 7519/7515 compact-token parse with the same rules as /jwt/decode: exactly "
                    + "three dot-separated unpadded base64url segments, strict UTF-8, JSON-object header and "
                    + "payload, header.alg required. Only the JWS MAC is verified: header.alg must be HS256, "
                    + "HS384 or HS512 (alg=none, RS*, ES*, PS* and unknown algorithms are 400 BAD_REQUEST), and "
                    + "HmacSHA256/HmacSHA384/HmacSHA512 is computed over the exact ASCII header.payload signing "
                    + "input with the UTF-8 secretKey, then compared with MessageDigest.isEqual. A well-formed "
                    + "token whose signature is wrong or empty answers 200 with valid=false; malformed tokens "
                    + "and disallowed algorithms are 400 BAD_REQUEST; blank or oversized token/secretKey are "
                    + "400 VALIDATION_ERROR before any journal entry. Returns algorithm, type, header, payload, "
                    + "valid and signatureBytes; the raw token, signature segment and secret are never echoed. "
                    + "Journalled as CRYPTO_JWT_VERIFY with token and secretKey redacted.")
    public ApiResponse<JwtVerifyResponse> jwtVerify(@Valid @RequestBody JwtVerifyRequest request) {
        JwtVerifyResponse result = auditedOperations.jwtVerify(request);
        return ApiResponse.success(result, "JWT signature verification complete");
    }

    @PostMapping("/jwt/sign")
    @Operation(summary = "Sign a JSON payload into an HS256/HS384/HS512 compact JWT",
            description = "Deterministic HMAC JWT minting: payload is the JSON text of the claims object "
                    + "(required, non-blank, at most 10000 characters), parsed and re-serialised compactly "
                    + "with member order preserved, and secretKey is the raw UTF-8 HMAC key (required, "
                    + "non-blank, at most 8192 characters, never trimmed). algorithm is optional and "
                    + "defaults to HS256, accepting HS256/HS384/HS512 case-insensitively; type is optional "
                    + "and defaults to JWT, restricted to printable ASCII. The header is built as "
                    + "{\"alg\":\"<alg>\",\"typ\":\"<type>\"}, header and payload are unpadded base64url, "
                    + "and HmacSHA256/HmacSHA384/HmacSHA512 runs over the exact ASCII header.payload "
                    + "signing input. No clock and no randomness enter the answer, so the same request "
                    + "returns the byte-identical token. Malformed or non-object payload, a blank or "
                    + "unsupported algorithm and a blank or non-printable type are 400 BAD_REQUEST; blank "
                    + "or oversized request fields are 400 VALIDATION_ERROR before any journal entry. "
                    + "Returns token, algorithm, type, header, payload and signatureBytes; secretKey is "
                    + "never echoed. Journalled as CRYPTO_JWT_SIGN with secretKey redacted.")
    public ApiResponse<JwtSignResponse> jwtSign(@Valid @RequestBody JwtSignRequest request) {
        JwtSignResponse result = auditedOperations.jwtSign(request);
        return ApiResponse.success(result, "JWT signed successfully");
    }

    @PostMapping("/totp")
    @Operation(summary = "Generate or verify an RFC 6238 TOTP code",
            description = "RFC 6238 time-based one-time passwords over a Base32 secret: counter = floor(epochSeconds / "
                    + "periodSeconds), HMAC-SHA1/256/512 (default SHA1) over the 8-byte big-endian counter, dynamic "
                    + "truncation of the low 31 bits and a zero-padded 6-8 digit code. GENERATE returns the code for the "
                    + "resolved step; VERIFY compares the presented code against offsets 0, -1, +1, ... up to "
                    + "windowSteps with a constant-time compare, so a well-formed mismatch answers valid=false instead "
                    + "of an error. The secret is never echoed and is redacted in the audit journal; TOTP is "
                    + "non-deterministic and therefore non-replayable.")
    public ApiResponse<TotpResponse> totp(@Valid @RequestBody TotpRequest request) {
        TotpResponse result = auditedOperations.totp(request);
        return ApiResponse.success(result, "TOTP operation completed successfully");
    }

    @GetMapping("/uuid")
    @Operation(summary = "Generate random UUIDs", description = "Generates single or batch UUIDs with optional compact 32-character format; version selects random UUIDv4 (default), time-ordered RFC 9562 UUIDv7, time-ordered RFC 9562 UUIDv8 (48-bit unix-millisecond prefix plus a per-process monotonic counter), or RFC 4122 UUIDv1 / RFC 9562 UUIDv6 built from the 60-bit Gregorian 100 ns timestamp with a random per-service node (MAC address never read)")
    public ApiResponse<UuidResponse> uuid(
            @RequestParam(value = "count", required = false, defaultValue = "1") int count,
            @RequestParam(value = "compact", required = false, defaultValue = "false") boolean compact,
            @RequestParam(value = "version", required = false, defaultValue = "V4") String version) {
        UuidResponse result = auditedOperations.uuid(count, compact, version);
        return ApiResponse.success(result, "UUIDs generated successfully");
    }

    @GetMapping("/uuid/inspect")
    @Operation(summary = "Inspect an existing UUID", description = "Validates an existing UUID in canonical (8-4-4-4-12) or compact (32-hex) form, case-insensitively, and reports the normalised canonical and compact forms, version (0-15), variant (RFC_4122/NCS/MICROSOFT/FUTURE) and, for versions 1, 6 and 7, the unixTimestampMillis (v1 and v6 recovered from the 60-bit Gregorian 100 ns timestamp, v7 from the 48-bit millisecond prefix), while version 8 stays vendor-specific and reports no timestamp; read-only, not journalled")
    public ApiResponse<UuidInspectResponse> uuidInspect(
            @RequestParam(value = "value", required = false) String value) {
        UuidInspectResponse result = cryptoService.inspectUuid(value);
        return ApiResponse.success(result, "UUID inspected successfully");
    }

    @PostMapping("/uuid/v3")
    @Operation(summary = "Derive a deterministic UUIDv3 from a namespace and name",
            description = "RFC 9562 UUIDv3: MD5 over the 16 namespace bytes followed by the raw UTF-8 name "
                    + "bytes, with the version nibble set to 3 and the RFC 4122/9562 variant bits applied. "
                    + "namespace accepts canonical 8-4-4-4-12 or compact 32-hex form, case-insensitively, "
                    + "trimmed, and is capped at 64 characters (as received, untrimmed) — an over-limit "
                    + "namespace returns 400 VALIDATION_ERROR before the operation is journalled; name is "
                    + "hashed as received (no trimming, no normalisation) and is capped at "
                    + "8192 characters. Deterministic: identical inputs always yield the same uuid. MD5 is "
                    + "collision-broken, so this route exists for RFC 9562 interoperability only — prefer "
                    + "UUIDv5 wherever collisions matter. Returns canonical (lowercase 8-4-4-4-12), compact "
                    + "(32 hex) and version \"V3\".")
    public ApiResponse<UuidV3Response> uuidV3(@Valid @RequestBody UuidV3Request request) {
        UuidV3Response result = auditedOperations.uuidV3(request);
        return ApiResponse.success(result, "UUIDv3 derived successfully");
    }

    @PostMapping("/uuid/v5")
    @Operation(summary = "Derive a deterministic UUIDv5 from a namespace and name",
            description = "RFC 9562 UUIDv5: SHA-1 over the 16 namespace bytes followed by the raw UTF-8 name "
                    + "bytes, with the version nibble set to 5 and the RFC 4122/9562 variant bits applied. "
                    + "namespace accepts canonical 8-4-4-4-12 or compact 32-hex form, case-insensitively, "
                    + "trimmed, and is capped at 64 characters (as received, untrimmed) — an over-limit "
                    + "namespace returns 400 VALIDATION_ERROR before the operation is journalled; name is "
                    + "hashed as received (no trimming, no normalisation) and is capped at "
                    + "8192 characters. Deterministic: identical inputs always yield the same uuid. Returns "
                    + "canonical (lowercase 8-4-4-4-12), compact (32 hex) and version \"V5\".")
    public ApiResponse<UuidV5Response> uuidV5(@Valid @RequestBody UuidV5Request request) {
        UuidV5Response result = auditedOperations.uuidV5(request);
        return ApiResponse.success(result, "UUIDv5 derived successfully");
    }

    @GetMapping("/random")
    @Operation(summary = "Generate bounded cryptographically secure random bytes", description = "Draws length (1-1024, default 16) random bytes from a single SecureRandom instance and returns them as value in the requested encoding; encoding accepts HEX (default, uppercase two-digit groups), BASE64 (standard padded alphabet) or BASE64URL (URL-safe, padding stripped), case-insensitively; read-only, not journalled")
    public ApiResponse<RandomResponse> random(
            @RequestParam(value = "length", required = false, defaultValue = "16") int length,
            @RequestParam(value = "encoding", required = false, defaultValue = "HEX") String encoding) {
        RandomResponse result = cryptoService.random(length, encoding);
        return ApiResponse.success(result, "Random bytes generated successfully");
    }

    @PostMapping("/aes/encrypt")
    @Operation(summary = "Encrypt UTF-8 plaintext with AES-GCM",
            description = "AES/GCM/NoPadding with a 128-bit authentication tag and a fresh 12-byte IV drawn from "
                    + "SecureRandom on every call (a caller-supplied ivBase64 is refused). keyBase64 is standard "
                    + "Base64 decoding to 16, 24 or 32 bytes and selects AES-128-GCM / AES-192-GCM / AES-256-GCM "
                    + "with keyBits 128 / 192 / 256; plaintext is UTF-8 of at most 8192 bytes (the empty string is "
                    + "valid) and the optional aad is UTF-8 of at most 4096 bytes. Returns ivBase64, ciphertextBase64 "
                    + "(ciphertext followed by the 16-byte tag), algorithm, keyBits, tagBits and aadBytes; the key "
                    + "is never echoed. Journalled as CRYPTO_AES_ENCRYPT with keyBase64 and plaintext redacted, and "
                    + "non-replayable because every call draws a new IV.")
    public ApiResponse<AesEncryptResponse> aesEncrypt(@Valid @RequestBody AesEncryptRequest request) {
        AesEncryptResponse result = auditedOperations.aesEncrypt(request);
        return ApiResponse.success(result, "AES-GCM encryption completed successfully");
    }

    @PostMapping("/aes/decrypt")
    @Operation(summary = "Decrypt AES-GCM ciphertext",
            description = "Decrypts an AES/GCM/NoPadding payload (128-bit tag): ciphertextBase64 decodes to between "
                    + "16 and 8208 bytes (ciphertext followed by the 16-byte tag), keyBase64 to 16, 24 or 32 bytes, "
                    + "ivBase64 to exactly 12 bytes and the optional aad must repeat the exact value used on "
                    + "encrypt. Returns the strictly decoded UTF-8 plaintext plus algorithm, keyBits, ivBase64 and "
                    + "aadBytes. Every authentication failure (tampered ciphertext, tag, IV or AAD, wrong key) "
                    + "collapses to one normalized 400 BAD_REQUEST that names none of them; the key is never echoed. "
                    + "Journalled as CRYPTO_AES_DECRYPT with the key redacted and the plaintext masked, and "
                    + "non-replayable.")
    public ApiResponse<AesDecryptResponse> aesDecrypt(@Valid @RequestBody AesDecryptRequest request) {
        AesDecryptResponse result = auditedOperations.aesDecrypt(request);
        return ApiResponse.success(result, "AES-GCM decryption completed successfully");
    }
}
