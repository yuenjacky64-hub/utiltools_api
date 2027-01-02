package com.example.utiltools.crypto.service;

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
import com.example.utiltools.crypto.dto.HashResponse;
import com.example.utiltools.crypto.dto.HexRequest;
import com.example.utiltools.crypto.dto.HexResponse;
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

import com.example.utiltools.crypto.dto.UuidInspectResponse;
import com.example.utiltools.crypto.dto.UuidResponse;
import com.example.utiltools.crypto.dto.UuidV3Request;
import com.example.utiltools.crypto.dto.UuidV3Response;
import com.example.utiltools.crypto.dto.UuidV5Request;
import com.example.utiltools.crypto.dto.UuidV5Response;
import com.example.utiltools.crypto.dto.UrlParseRequest;
import com.example.utiltools.crypto.dto.UrlParseResponse;
import com.example.utiltools.crypto.dto.UrlQueryParameter;
import com.example.utiltools.crypto.dto.UrlRequest;
import com.example.utiltools.crypto.dto.UrlResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.Checksum;

@Service
public class CryptoService {

    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    private static final char[] BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
    private static final int BASE32_BLOCK_CHARS = 8;
    private static final int[] BASE32_SPARE_BITS = {0, 0, 2, 0, 4, 1, 0, 3};
    private static final int[] BASE32_DECODE_TABLE = new int[128];

    static {
        Arrays.fill(BASE32_DECODE_TABLE, -1);
        for (int i = 0; i < BASE32_ALPHABET.length; i++) {
            BASE32_DECODE_TABLE[BASE32_ALPHABET[i]] = i;
            BASE32_DECODE_TABLE[Character.toLowerCase(BASE32_ALPHABET[i])] = i;
        }
    }

    private static final char[] BASE58_ALPHABET =
            "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".toCharArray(); // 58 chars, no 0 O I l
    private static final int BASE58_RADIX = 58;
    // One documented cap for every char-taking codec in this service. Mirrors @Size(max = 8192) on the
    // Base64/Base32/Base58 request DTOs, so a direct (non-HTTP) caller cannot push unbounded content
    // into an encode/decode allocation.
    private static final int CRYPTO_MAX_CONTENT_LENGTH = 8192;
    private static final int BASE58_MAX_CONTENT_LENGTH = CRYPTO_MAX_CONTENT_LENGTH; // Javadoc {@value} + guard unchanged
    private static final char[] BASE85_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~".toCharArray(); // 85 chars
    private static final int BASE85_RADIX = 85;
    private static final int BASE85_GROUP_BYTES = 4;
    private static final int BASE85_GROUP_CHARS = 5;
    /**
     * Decode padding digit mandated by the contract. It is the literal character {@code 'u'} = alphabet
     * index {@value #BASE85_PAD_VALUE}, which is <em>not</em> the alphabet maximum ({@code '~'} = 84), so the
     * padding leaves a signed residual that the decode rounding step in {@link #readBase85Group} removes.
     */
    private static final char BASE85_PAD_DIGIT = 'u';
    /** Alphabet index of {@link #BASE85_PAD_DIGIT}; part of the documented remainder arithmetic. */
    private static final int BASE85_PAD_VALUE = 56;
    private static final int BASE85_MAX_CONTENT_LENGTH = CRYPTO_MAX_CONTENT_LENGTH; // Javadoc {@value} + guard unchanged
    private static final char[] BASE45_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:".toCharArray(); // 45 chars, index 36 = ' ', 44 = ':'
    private static final int BASE45_RADIX = 45;
    private static final int BASE45_GROUP_BYTES = 2;
    private static final int BASE45_GROUP_CHARS = 3;
    private static final int BASE45_MAX_CONTENT_LENGTH = CRYPTO_MAX_CONTENT_LENGTH; // Javadoc {@value} + guard unchanged
    private static final int HEX_MAX_CONTENT_LENGTH = CRYPTO_MAX_CONTENT_LENGTH; // Javadoc {@value} + guard unchanged
    private static final int CHECKSUM_MAX_CONTENT_LENGTH = CRYPTO_MAX_CONTENT_LENGTH; // Javadoc {@value} + guard unchanged
    private static final int[] BASE58_INDEX = new int[128];
    private static final int[] BASE85_INDEX = new int[128];
    private static final int[] BASE45_INDEX = new int[128];

    static {
        Arrays.fill(BASE58_INDEX, -1);
        for (int i = 0; i < BASE58_RADIX; i++) {
            BASE58_INDEX[BASE58_ALPHABET[i]] = i;
        }
        Arrays.fill(BASE85_INDEX, -1);
        for (int i = 0; i < BASE85_RADIX; i++) {
            BASE85_INDEX[BASE85_ALPHABET[i]] = i;
        }
        // No lowercase seeding: the RFC 9285 alphabet is case-sensitive, so lowercase letters stay -1.
        Arrays.fill(BASE45_INDEX, -1);
        for (int i = 0; i < BASE45_RADIX; i++) {
            BASE45_INDEX[BASE45_ALPHABET[i]] = i;
        }
    }

    // Bounds the journalled result tree: the 8192-char request cap bounds the parameter count but not
    // the bytes the decoded list adds, so the count is capped here too and over-cap requests are rejected.
    private static final int URL_PARSE_MAX_PARAMETERS = 128;

    // The JDK's Punycode encoder raises a plain RuntimeException ("input too long: N UTF-16 code units")
    // once a single label reaches 1001 code units. No label that long can be a valid hostname, so the
    // service rejects it up front instead of letting it fall through to the 500 handler.
    private static final int IDN_MAX_LABEL_CODE_UNITS = 1000;
    // Mirrors @Size(max = 128) on HmacVerifyRequest.signature: an HMAC-SHA512 signature is 64 bytes, i.e.
    // 128 hex characters, so a longer string cannot be a signature for any supported algorithm.
    private static final int HMAC_SIGNATURE_MAX_LENGTH = 128;

    /** PBKDF2 bounds, mirrored by {@code Pbkdf2Request}: password/salt chars, iterations and key bytes. */
    private static final int PBKDF2_MAX_SECRET_LENGTH = CRYPTO_MAX_CONTENT_LENGTH;
    private static final int PBKDF2_MIN_ITERATIONS = 1;
    private static final int PBKDF2_MAX_ITERATIONS = 1000000;
    private static final int PBKDF2_MIN_KEY_LENGTH = 16;
    private static final int PBKDF2_MAX_KEY_LENGTH = 128;
    private static final String PBKDF2_SHA256 = "SHA-256";
    private static final String PBKDF2_SHA512 = "SHA-512";
    // TOTP (RFC 6238) bounds. Every one mirrors the corresponding bean-validation constraint on
    // TotpRequest, so a direct (non-HTTP) caller gets the identical rejection instead of an unbounded
    // HMAC loop: at most 2 * 10 + 1 = 21 HMACs over a key of at most 320 decoded bytes.
    private static final int TOTP_SECRET_MAX_LENGTH = 512;
    private static final int TOTP_MIN_DIGITS = 6;
    private static final int TOTP_MAX_DIGITS = 8;
    private static final int TOTP_DEFAULT_DIGITS = 6;
    private static final int TOTP_MIN_PERIOD_SECONDS = 1;
    private static final int TOTP_MAX_PERIOD_SECONDS = 300;
    private static final int TOTP_DEFAULT_PERIOD_SECONDS = 30;
    private static final int TOTP_MIN_WINDOW_STEPS = 0;
    private static final int TOTP_MAX_WINDOW_STEPS = 10;
    private static final int TOTP_DEFAULT_WINDOW_STEPS = 1;
    private static final int TOTP_COUNTER_BYTES = 8;

    // AES-GCM bounds. Every one mirrors the corresponding bean-validation constraint on
    // AesEncryptRequest / AesDecryptRequest, so a direct (non-HTTP) caller gets the identical rejection
    // instead of an unbounded decode or cipher allocation. The ciphertext ceiling is the UTF-8 plaintext
    // ceiling plus the 16-byte GCM tag, and the floor is the tag alone (the encryption of the empty
    // plaintext).
    private static final int AES_PLAINTEXT_MAX_BYTES = CRYPTO_MAX_CONTENT_LENGTH;
    private static final int AES_AAD_MAX_BYTES = 4096;
    private static final int AES_IV_BYTES = 12;
    private static final int AES_TAG_BITS = 128;
    private static final int AES_TAG_BYTES = 16;
    private static final int AES_MIN_CIPHERTEXT_BYTES = AES_TAG_BYTES;
    private static final int AES_MAX_CIPHERTEXT_BYTES = AES_PLAINTEXT_MAX_BYTES + AES_TAG_BYTES;
    private static final String AES_TRANSFORMATION = "AES/GCM/NoPadding";
    // One normalized message for every authentication failure. A message that separated "bad tag" from
    // "bad key" from "bad IV" would turn the decrypt route into an authentication oracle, so no branch may
    // name which input was wrong and no key, ciphertext or plaintext byte may appear in it.
    private static final String AES_AUTH_FAILURE =
            "AES-GCM authentication failed: ciphertext, tag, IV, AAD or key is incorrect";
    private static final String AES_IV_SUPPLIED_ON_ENCRYPT =
            "ivBase64 must not be supplied on encrypt: the server generates a fresh 12-byte IV for every call";

    // Bounded random-byte generation. The cap is enforced before the byte[] is allocated, so a direct
    // (non-HTTP) caller cannot ask for an unbounded allocation; the three encodings are the only ones the
    // contract publishes and a blank encoding defaults to HEX.
    private static final int RANDOM_MIN_LENGTH = 1;
    private static final int RANDOM_MAX_LENGTH = 1024;
    private static final String RANDOM_DEFAULT_ENCODING = "HEX";
    private static final Set<String> RANDOM_ENCODINGS = Set.of("HEX", "BASE64", "BASE64URL");
    // One thread-safe SecureRandom per JVM: the single random source for this service (never Math.random,
    // never the non-cryptographic Random, never a UUID-derived value).
    private static final SecureRandom RANDOM_SOURCE = new SecureRandom();

    private static final String UUID_VERSION_V1 = "V1";
    private static final String UUID_VERSION_V4 = "V4";
    private static final String UUID_VERSION_V6 = "V6";
    private static final String UUID_VERSION_V7 = "V7";
    private static final String UUID_VERSION_V8 = "V8";
    private static final String UUID_VERSION_V3 = "V3";
    private static final String UUID_VERSION_V5 = "V5";

    // Mirrors @Size(max = 8192) on UuidV3Request.name: both layers count UTF-16 code units, so the bean
    // path and the direct service path can never disagree about the bound.
    private static final int UUID_V3_NAME_MAX_LENGTH = 8192;

    // Mirrors @Size(max = 8192) on UuidV5Request.name: both layers count UTF-16 code units, so the bean
    // path and the direct service path can never disagree about the bound.
    private static final int UUID_V5_NAME_MAX_LENGTH = 8192;

    private static final long SEQ_BITS = 16;
    private static final long SEQ_MASK = (1L << SEQ_BITS) - 1;
    private static final long MILLIS_MASK = (1L << 48) - 1;
    private static final long LOW_58_MASK = (1L << 58) - 1;
    private static final long UUID_V7_VERSION_BITS = 0x7000L;
    private static final long UUID_V7_VARIANT_BITS = 0x8000000000000000L;
    private static final long UUID_V8_VERSION_BITS = 0x8000L;
    private static final long UUID_V8_VARIANT_BITS = 0x8000000000000000L;
    private static final long NEVER_MINTED = -1L;

    // 100 ns intervals between the Gregorian epoch (1582-10-15) and the unix epoch (1970-01-01).
    private static final long GREGORIAN_UNIX_EPOCH_100NS = 122_192_928_000_000_000L;
    private static final long UUID_TICKS_PER_MILLI = 10_000L;
    private static final long UUID_TIME_HI_MASK = 0xFFFL;
    private static final long UUID_TIME_MID_MASK = 0xFFFFL;

    // RFC 4122 UUIDv1 / RFC 9562 UUIDv6 layout constants.
    private static final long UUID_V1_VERSION_BITS = 0x1000L;                    // nibble 1 at bits 12..15
    private static final long UUID_V6_VERSION_BITS = 0x6000L;                    // nibble 6 at bits 12..15
    private static final long UUID_TIME_BASED_VARIANT_BITS = 0x8000000000000000L; // variant 10xx
    private static final long UUID_NODE_MULTICAST_BIT = 0x0000_0100_0000_0000L;  // node bit 40
    private static final long UUID_NODE_RANDOM_MASK = 0x0000_FFFF_FFFF_FFFFL;    // 48-bit node
    private static final long UUID_CLOCK_SEQ_MASK = 0x3FFFL;                     // 14 bits
    private static final long UUID_TIME_LOW_MASK = 0xFFFF_FFFFL;                 // 32 bits
    private static final int UUID_TIME_MID_SHIFT = 16;
    private static final int UUID_TIME_HI_SHIFT = 32;
    private static final long NEVER_TICKED = Long.MIN_VALUE;

    private static final int JWT_MAX_TOKEN_LENGTH = 16384;
    private static final int JWT_SEGMENT_COUNT = 3;
    private static final String JWT_SEGMENT_SEPARATOR_REGEX = "\\.";
    private static final int JWT_SIGN_MAX_PAYLOAD_LENGTH = 10000;
    private static final String JWT_SIGN_DEFAULT_ALGORITHM = "HS256";
    private static final String JWT_SIGN_DEFAULT_TYPE = "JWT";
    private static final int JWT_SIGN_MAX_TYPE_LENGTH = 256;
    private static final int JWT_SIGN_MIN_PRINTABLE = 0x21;
    private static final int JWT_SIGN_MAX_PRINTABLE = 0x7E;
    private static final String JWT_SIGN_SEPARATOR = ".";

    private static final ObjectMapper JWT_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Clock clock;
    private final AtomicLong counter = new AtomicLong(NEVER_MINTED);

    // Per-service UUIDv1/v6 state: one monitor guards the read-clamp-write of (lastTimeBasedTicks,
    // timeBasedClockSequence), so ordering and uniqueness live in exactly one place.
    private final Object timeBasedUuidLock = new Object();
    private final long uuidNode;                 // random per service, multicast bit set
    private final int uuidInitialClockSequence;  // random per service, 14 bits
    private long lastTimeBasedTicks = NEVER_TICKED;
    private int timeBasedClockSequence;

    public CryptoService() {
        this(Clock.systemUTC());
    }

    public CryptoService(Clock clock) {
        this.clock = clock;
        SecureRandom nodeRandom = new SecureRandom();
        this.uuidNode = (nodeRandom.nextLong() & UUID_NODE_RANDOM_MASK) | UUID_NODE_MULTICAST_BIT;
        this.uuidInitialClockSequence = nodeRandom.nextInt((int) UUID_CLOCK_SEQ_MASK + 1);
        this.timeBasedClockSequence = this.uuidInitialClockSequence;
    }

    public HashResponse hash(HashRequest request) {
        // Length caps mirror @Size(max = 8192) on HashRequest.content / HashRequest.secretKey so a direct
        // (non-HTTP) caller cannot force unbounded digest work or HMAC key allocation.
        if (request.content() != null && request.content().length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException("content must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        if (request.secretKey() != null && request.secretKey().length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "secretKey must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        String rawAlgorithm = request.algorithm().trim().toUpperCase(Locale.ROOT);
        String standardAlg = normalizeAlgorithm(rawAlgorithm);

        byte[] contentBytes = request.content().getBytes(StandardCharsets.UTF_8);

        if (request.secretKey() != null && !request.secretKey().isBlank()) {
            String hmacAlg = hmacAlgorithmFor(standardAlg);
            try {
                Mac mac = Mac.getInstance(hmacAlg);
                SecretKeySpec secretKey = new SecretKeySpec(request.secretKey().getBytes(StandardCharsets.UTF_8), hmacAlg);
                mac.init(secretKey);
                byte[] hmacBytes = mac.doFinal(contentBytes);
                return new HashResponse(hmacAlg, HEX_FORMAT.formatHex(hmacBytes), true);
            } catch (Exception e) {
                throw new IllegalArgumentException("Failed to generate HMAC with algorithm " + hmacAlg + ": " + e.getMessage(), e);
            }
        } else {
            try {
                MessageDigest md = MessageDigest.getInstance(standardAlg);
                byte[] digestBytes = md.digest(contentBytes);
                return new HashResponse(standardAlg, HEX_FORMAT.formatHex(digestBytes), false);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalArgumentException("Unsupported hash algorithm: " + rawAlgorithm, e);
            }
        }
    }

    /**
     * Verifies a presented HMAC signature over {@code content} in constant time.
     *
     * <p>Reuses {@link #hash} algorithm normalisation, so the accepted aliases are identical: {@code SHA-256},
     * {@code SHA256}, {@code SHA-224}, {@code SHA224}, {@code SHA-384}, {@code SHA-512}, {@code SHA512/224},
     * {@code SHA-512/224}, {@code SHA512/256}, {@code SHA-512/256}, {@code SHA-1},
     * {@code MD5}. The digest is {@code HmacS...} over the UTF-8 {@code content} keyed with the UTF-8
     * {@code secretKey}; the hex {@code signature} (trimmed, case-insensitive, even length) is decoded
     * strictly and compared with {@link MessageDigest#isEqual(byte[], byte[])} — never with
     * {@code String.equals} / {@code Arrays.equals}, so a mismatch never short-circuits on the first
     * differing byte. Malformed hex (non-hex digit, odd length, over 128 characters) throws
     * {@link IllegalArgumentException}; a well-formed but non-matching signature answers {@code valid=false}.
     *
     * @param request algorithm, content, secretKey and hex signature
     * @return the JCE HMAC algorithm actually used ({@code HmacSHA256}, ...) and the constant-time verdict
     */
    public HmacVerifyResponse hmacVerify(HmacVerifyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String content = request.content() == null ? "" : request.content();
        if (content.length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException("content must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        String secretKey = request.secretKey() == null ? "" : request.secretKey();
        if (secretKey.isBlank()) {
            throw new IllegalArgumentException("secretKey is required");
        }
        if (secretKey.length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "secretKey must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        // Algorithm normalisation is reused from hash(), so the accepted aliases are identical.
        String standardAlg = normalizeAlgorithm(request.algorithm().trim().toUpperCase(Locale.ROOT));
        String hmacAlg = hmacAlgorithmFor(standardAlg);
        byte[] signature = decodeHexSignature(request.signature());
        byte[] expectedBytes;
        try {
            Mac mac = Mac.getInstance(hmacAlg);
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), hmacAlg));
            expectedBytes = mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "Failed to generate HMAC with algorithm " + hmacAlg + ": " + e.getMessage(), e);
        }
        // Constant-time comparison of the recomputed MAC and the decoded presented signature.
        return new HmacVerifyResponse(hmacAlg, MessageDigest.isEqual(expectedBytes, signature));
    }

    /**
     * Strict hex decode of a presented signature: accepts only the characters {@code 0-9a-fA-F}, upper or
     * lower case, and requires an even length so a half byte is a client error rather than a silent
     * truncation. The {@value #HMAC_SIGNATURE_MAX_LENGTH}-character cap bounds the allocation for a direct
     * (non-HTTP) caller; {@code HmacVerifyRequest} mirrors that cap with {@code @Size}.
     */
    private static byte[] decodeHexSignature(String signature) {
        String trimmed = signature == null ? "" : signature.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("signature is required");
        }
        if (trimmed.length() > HMAC_SIGNATURE_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "signature must be at most " + HMAC_SIGNATURE_MAX_LENGTH + " characters");
        }
        if ((trimmed.length() & 1) != 0) {
            throw new IllegalArgumentException("Invalid signature: must be an even-length hexadecimal string");
        }
        try {
            return HEX_FORMAT.parseHex(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid signature: must be an even-length hexadecimal string", e);
        }
    }

    /**
     * Derives a key from a password with PBKDF2-HMAC-SHA256 or PBKDF2-HMAC-SHA512.
     *
     * <p>Every bound the HTTP layer enforces is re-checked here — in the same order and with the same
     * messages — so a direct (non-HTTP) caller cannot bypass validation, and all of them run before a
     * {@link SecretKeyFactory} or a {@link PBEKeySpec} exists. {@code algorithm} is optional and
     * case-insensitive: absent or blank means {@code SHA-256}. The salt contributes its UTF-8 bytes, which
     * keeps Unicode salts stable; the password is copied into a {@code char[]} that is zeroed (and the
     * spec's own copy cleared) once the derivation finishes, so the password does not linger on the heap.
     * The result is the lowercase hex key plus the effective JCE transform, so a caller that omitted the
     * PRF still sees which one was used.
     *
     * @param request password, salt, iterations, key length in bytes and the optional PRF
     * @return the lowercase hex derived key, the effective {@code PBKDF2WithHmacSHA*} name and the echoes
     */
    public Pbkdf2Response pbkdf2(Pbkdf2Request request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        if (request.password() == null || request.password().isBlank()) {
            throw new IllegalArgumentException("password is required");
        }
        if (request.salt() == null || request.salt().isBlank()) {
            throw new IllegalArgumentException("salt is required");
        }
        if (request.password().length() > PBKDF2_MAX_SECRET_LENGTH) {
            throw new IllegalArgumentException(
                    "password must be at most " + PBKDF2_MAX_SECRET_LENGTH + " characters");
        }
        if (request.salt().length() > PBKDF2_MAX_SECRET_LENGTH) {
            throw new IllegalArgumentException(
                    "salt must be at most " + PBKDF2_MAX_SECRET_LENGTH + " characters");
        }
        Integer iterations = request.iterations();
        if (iterations == null || iterations < PBKDF2_MIN_ITERATIONS || iterations > PBKDF2_MAX_ITERATIONS) {
            throw new IllegalArgumentException(
                    "iterations must be between " + PBKDF2_MIN_ITERATIONS + " and " + PBKDF2_MAX_ITERATIONS);
        }
        Integer keyLength = request.keyLengthBytes();
        if (keyLength == null || keyLength < PBKDF2_MIN_KEY_LENGTH || keyLength > PBKDF2_MAX_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "keyLengthBytes must be between " + PBKDF2_MIN_KEY_LENGTH + " and " + PBKDF2_MAX_KEY_LENGTH);
        }
        // Algorithm resolution runs before any KeySpec allocation, so an unsupported PRF never derives.
        String algorithm = request.algorithm() == null ? "" : request.algorithm().trim().toUpperCase(Locale.ROOT);
        String jceAlgorithm;
        if (algorithm.isEmpty() || PBKDF2_SHA256.equals(algorithm)) {
            jceAlgorithm = "PBKDF2WithHmacSHA256";
        } else if (PBKDF2_SHA512.equals(algorithm)) {
            jceAlgorithm = "PBKDF2WithHmacSHA512";
        } else {
            throw new IllegalArgumentException("algorithm must be SHA-256 or SHA-512");
        }
        char[] passwordChars = request.password().toCharArray();
        PBEKeySpec spec = new PBEKeySpec(passwordChars, request.salt().getBytes(StandardCharsets.UTF_8),
                iterations, keyLength * 8);
        try {
            byte[] derived = factoryFor(jceAlgorithm).generateSecret(spec).getEncoded();
            return new Pbkdf2Response(HEX_FORMAT.formatHex(derived), jceAlgorithm, iterations, keyLength);
        } catch (GeneralSecurityException e) {
            // Unreachable for the two whitelisted names on any supported JDK: a broken JCE is an
            // internal error, not a caller fault, so it must not surface as a 400.
            throw new IllegalStateException("PBKDF2 algorithm unavailable: " + jceAlgorithm, e);
        } finally {
            spec.clearPassword();
            Arrays.fill(passwordChars, '\0');
        }
    }

    /**
     * Resolves the JCE factory for a whitelisted PBKDF2 transform. It is the single point where
     * {@code getInstance} is called, and it is {@code protected} (not {@code public}) so a test can
     * observe that a rejected request never reaches the factory at all without widening the public API.
     *
     * @param jceAlgorithm one of {@code PBKDF2WithHmacSHA256} / {@code PBKDF2WithHmacSHA512}
     * @return the platform {@link SecretKeyFactory} for that transform
     * @throws NoSuchAlgorithmException if the JDK does not ship the transform
     */
    protected SecretKeyFactory factoryFor(String jceAlgorithm) throws NoSuchAlgorithmException {
        return SecretKeyFactory.getInstance(jceAlgorithm);
    }

    /**
     * AES-GCM authenticated encryption ({@code AES/GCM/NoPadding}, 128-bit tag, fresh 12-byte IV).
     *
     * <p>The key is standard Base64 decoding to exactly 16, 24 or 32 bytes and the effective algorithm is
     * derived from the decoded length ({@code AES-128-GCM}, {@code AES-192-GCM}, {@code AES-256-GCM}).
     * The IV is always 12 fresh bytes from the JVM's single {@link SecureRandom} ({@code RANDOM_SOURCE}):
     * a caller-supplied {@code ivBase64} is refused before any crypto work, because nonce reuse is
     * catastrophic for GCM. {@code plaintext} is UTF-8 (at most 8192 bytes, the empty string included) and
     * {@code aad} is optional UTF-8 (at most 4096 bytes); JCE appends the 16-byte tag to the ciphertext, so
     * the returned {@code ciphertextBase64} is the ciphertext followed by the tag.
     *
     * <p>Neither the key nor the plaintext is echoed in the response, and every rejection message names a
     * field rather than a value.
     *
     * @param request UTF-8 plaintext, optional AAD and the Base64 key; must not carry an IV
     * @return the fresh IV, ciphertext plus tag, effective algorithm, key size, tag size and AAD length
     */
    public AesEncryptResponse aesEncrypt(AesEncryptRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String plaintext = request.plaintext();
        if (plaintext == null) {
            throw new IllegalArgumentException("plaintext is required");
        }
        if (request.ivBase64() != null) {
            throw new IllegalArgumentException(AES_IV_SUPPLIED_ON_ENCRYPT);
        }
        byte[] plaintextBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        if (plaintextBytes.length > AES_PLAINTEXT_MAX_BYTES) {
            throw new IllegalArgumentException(
                    "plaintext must be at most " + AES_PLAINTEXT_MAX_BYTES + " bytes");
        }
        byte[] aadBytes = aesAadBytes(request.aad());
        byte[] key = aesKey(decodeStrictBase64(request.keyBase64(), "keyBase64"));
        int keyBits = key.length * 8;
        byte[] iv = new byte[AES_IV_BYTES];
        RANDOM_SOURCE.nextBytes(iv);
        byte[] sealed;
        try {
            Cipher cipher = Cipher.getInstance(AES_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(AES_TAG_BITS, iv));
            if (aadBytes.length > 0) {
                cipher.updateAAD(aadBytes);
            }
            sealed = cipher.doFinal(plaintextBytes);
        } catch (GeneralSecurityException e) {
            // Unreachable for AES/GCM/NoPadding on any supported JDK: a broken JCE is an internal error,
            // not a caller fault, so it must not surface as a 400 — and the cause stays out of the message.
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
        return new AesEncryptResponse(
                Base64.getEncoder().encodeToString(iv),
                Base64.getEncoder().encodeToString(sealed),
                aesAlgorithm(keyBits),
                keyBits,
                AES_TAG_BITS,
                aadBytes.length);
    }

    /**
     * AES-GCM authenticated decryption ({@code AES/GCM/NoPadding}, 128-bit tag, 12-byte IV).
     *
     * <p>All three Base64 fields are decoded with the strict RFC 4648 decoder, then guarded before any
     * cipher work: the key must decode to 16, 24 or 32 bytes, the IV to exactly 12 bytes and the ciphertext
     * payload (ciphertext followed by the tag) to between 16 and 8208 bytes. {@code aad} must repeat the
     * exact AAD used on encrypt.
     *
     * <p>Every authentication failure — tampered ciphertext, tag, IV or AAD, a wrong key, a truncated tag —
     * collapses to one {@link IllegalArgumentException} carrying {@code AES-AUTH-FAILURE} so the route
     * cannot act as an oracle. UTF-8 validation runs only <em>after</em> authentication succeeded, so it
     * leaks nothing about the key or tag. The plaintext is decoded with {@code CodingErrorAction.REPORT},
     * never a lossy {@code new String(bytes, UTF_8)}.
     *
     * @param request the ciphertext plus tag, the Base64 key, the 12-byte IV and the optional AAD
     * @return the decrypted UTF-8 plaintext, effective algorithm, key size, canonical IV and AAD length
     */
    public AesDecryptResponse aesDecrypt(AesDecryptRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        byte[] ciphertext = decodeStrictBase64(request.ciphertextBase64(), "ciphertextBase64");
        byte[] key = decodeStrictBase64(request.keyBase64(), "keyBase64");
        byte[] iv = decodeStrictBase64(request.ivBase64(), "ivBase64");
        if (key.length != 16 && key.length != 24 && key.length != 32) {
            throw new IllegalArgumentException("keyBase64 must decode to 16, 24 or 32 bytes");
        }
        if (iv.length != AES_IV_BYTES) {
            throw new IllegalArgumentException(
                    "ivBase64 must decode to exactly " + AES_IV_BYTES + " bytes");
        }
        if (ciphertext.length < AES_MIN_CIPHERTEXT_BYTES || ciphertext.length > AES_MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("ciphertextBase64 must decode to between "
                    + AES_MIN_CIPHERTEXT_BYTES + " and " + AES_MAX_CIPHERTEXT_BYTES + " bytes");
        }
        byte[] aadBytes = aesAadBytes(request.aad());
        byte[] plaintext;
        try {
            Cipher cipher = Cipher.getInstance(AES_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(AES_TAG_BITS, iv));
            if (aadBytes.length > 0) {
                cipher.updateAAD(aadBytes);
            }
            plaintext = cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            // AEADBadTagException and every other authentication failure collapse onto one message; the
            // cause is deliberately not interpolated so nothing about the key, tag or ciphertext leaks.
            throw new IllegalArgumentException(AES_AUTH_FAILURE, e);
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String decoded;
        try {
            decoded = decoder.decode(ByteBuffer.wrap(plaintext)).toString();
        } catch (CharacterCodingException e) {
            // Reachable only after a successful authentication, so this message distinguishes no key.
            throw new IllegalArgumentException("decrypted plaintext is not valid UTF-8", e);
        }
        int keyBits = key.length * 8;
        return new AesDecryptResponse(
                decoded,
                aesAlgorithm(keyBits),
                keyBits,
                Base64.getEncoder().encodeToString(iv),
                aadBytes.length);
    }

    private byte[] decodeStrictBase64(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required");
        }
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(fieldName + " is not valid standard Base64", e);
        }
    }

    private byte[] aesKey(byte[] key) {
        if (key.length != 16 && key.length != 24 && key.length != 32) {
            throw new IllegalArgumentException("keyBase64 must decode to 16, 24 or 32 bytes");
        }
        return key;
    }

    private byte[] aesAadBytes(String aad) {
        byte[] bytes = aad == null ? new byte[0] : aad.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > AES_AAD_MAX_BYTES) {
            throw new IllegalArgumentException("aad must be at most " + AES_AAD_MAX_BYTES + " bytes");
        }
        return bytes;
    }

    private String aesAlgorithm(int keyBits) {
        return "AES-" + keyBits + "-GCM";
    }

    /**
     * RFC 6238 TOTP generation or windowed verification. The {@code counter} is
     * {@code floor(epochSeconds / periodSeconds)}, the HMAC key is the raw bytes of the Base32
     * {@code secret}, the message is the 8-byte big-endian counter and the dynamic truncation keeps the
     * low 31 bits, formatted modulo {@code 10^digits} as a zero-padded decimal string.
     *
     * <p>{@code GENERATE} returns the code for the resolved time step. {@code VERIFY} compares the presented
     * {@code code} against offsets {@code 0, -1, +1, -2, +2, ...} up to {@code windowSteps} using
     * {@link MessageDigest#isEqual} on equal-length ASCII digit bytes; a well-formed mismatch answers
     * {@code valid=false} with both matched fields null and never throws. Every input is bounded here as well
     * as on {@link TotpRequest}; malformed input (including a {@code code} that is not exactly
     * {@code digits} digits) is an {@link IllegalArgumentException}. The {@code secret} is never echoed.
     *
     * @param request action, Base32 secret, optional algorithm/digits/period/window/timestamp and code
     * @return the effective parameters, the current-step counter and the code or verification verdict
     */
    public TotpResponse totp(TotpRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String action = request.action() == null ? "" : request.action().trim().toUpperCase(Locale.ROOT);
        if (!"GENERATE".equals(action) && !"VERIFY".equals(action)) {
            throw new IllegalArgumentException(
                    "Invalid action: " + request.action() + ". Expected GENERATE or VERIFY.");
        }
        String secret = request.secret() == null ? "" : request.secret().trim();
        if (secret.isEmpty()) {
            throw new IllegalArgumentException("secret is required");
        }
        if (secret.length() > TOTP_SECRET_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "secret must be at most " + TOTP_SECRET_MAX_LENGTH + " characters");
        }
        // Binary-safe decode: the key is raw bytes, not a UTF-8 string like the /crypto/base32 endpoint.
        byte[] key = decodeBase32Bytes(secret);
        if (key.length == 0) {
            throw new IllegalArgumentException("secret must decode to at least 1 byte");
        }
        String hmacAlg = resolveTotpAlgorithm(request.algorithm());
        int digits = boundedTotpValue(request.digits(), TOTP_DEFAULT_DIGITS, TOTP_MIN_DIGITS,
                TOTP_MAX_DIGITS, "digits");
        int periodSeconds = boundedTotpValue(request.periodSeconds(), TOTP_DEFAULT_PERIOD_SECONDS,
                TOTP_MIN_PERIOD_SECONDS, TOTP_MAX_PERIOD_SECONDS, "periodSeconds");
        int windowSteps = boundedTotpValue(request.windowSteps(), TOTP_DEFAULT_WINDOW_STEPS,
                TOTP_MIN_WINDOW_STEPS, TOTP_MAX_WINDOW_STEPS, "windowSteps");
        long timestampEpochSeconds = request.timestampEpochSeconds() == null
                ? clock.instant().getEpochSecond()
                : request.timestampEpochSeconds();
        if (timestampEpochSeconds < 0) {
            throw new IllegalArgumentException("timestampEpochSeconds must be non-negative");
        }
        // floorDiv, not '/', so the RFC 6238 floor semantics are explicit (and stay correct if the
        // non-negative guard above is ever relaxed).
        long counter = Math.floorDiv(timestampEpochSeconds, periodSeconds);

        if ("GENERATE".equals(action)) {
            String code = totpCode(hmacAlg, key, counter, digits);
            return new TotpResponse("GENERATE", hmacAlg, digits, periodSeconds, timestampEpochSeconds,
                    counter, code, true, null, null);
        }

        byte[] presented = totpPresentedCode(request.code(), digits);
        Integer matchedOffsetStep = null;
        Long matchedCounter = null;
        for (int step = 0; step <= windowSteps && matchedOffsetStep == null; step++) {
            // 0, then -step/+step pairs: the current step wins, then the previous one, then the next.
            int[] offsets = step == 0 ? new int[] {0} : new int[] {-step, step};
            for (int offset : offsets) {
                long candidateCounter = counter + offset;
                if (candidateCounter < 0) {
                    continue;
                }
                byte[] candidate = totpCode(hmacAlg, key, candidateCounter, digits)
                        .getBytes(StandardCharsets.US_ASCII);
                if (MessageDigest.isEqual(candidate, presented)) {
                    matchedOffsetStep = offset;
                    matchedCounter = candidateCounter;
                    break;
                }
            }
        }
        return new TotpResponse("VERIFY", hmacAlg, digits, periodSeconds, timestampEpochSeconds, counter,
                null, matchedOffsetStep != null, matchedOffsetStep, matchedCounter);
    }

    private static String resolveTotpAlgorithm(String rawAlgorithm) {
        if (rawAlgorithm == null) {
            return "HmacSHA1";
        }
        return switch (rawAlgorithm.trim().toUpperCase(Locale.ROOT)) {
            case "SHA1" -> "HmacSHA1";
            case "SHA256" -> "HmacSHA256";
            case "SHA512" -> "HmacSHA512";
            default -> throw new IllegalArgumentException("Unsupported TOTP algorithm: " + rawAlgorithm);
        };
    }

    private static int boundedTotpValue(Integer value, int defaultValue, int min, int max, String field) {
        if (value == null) {
            return defaultValue;
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        }
        return value;
    }

    /**
     * The presented code must be exactly {@code digits} ASCII digits: a short, long or non-numeric string is a
     * malformed request (400), not a failed verdict, and the fixed length keeps the comparison constant-time.
     */
    private static byte[] totpPresentedCode(String code, int digits) {
        String trimmed = code == null ? "" : code.trim();
        boolean wellFormed = trimmed.length() == digits;
        for (int i = 0; wellFormed && i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            wellFormed = ch >= '0' && ch <= '9';
        }
        if (!wellFormed) {
            throw new IllegalArgumentException("code must be exactly " + digits + " digits");
        }
        return trimmed.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * One RFC 6238 code: JCE HMAC over the 8-byte big-endian counter, dynamic truncation of the low 31 bits,
     * then the value modulo {@code 10^digits} zero-padded to {@code digits} characters.
     */
    private static String totpCode(String hmacAlg, byte[] key, long counter, int digits) {
        byte[] message = new byte[TOTP_COUNTER_BYTES];
        long remaining = counter;
        for (int i = TOTP_COUNTER_BYTES - 1; i >= 0; i--) {
            message[i] = (byte) (remaining & 0xFF);
            remaining >>>= 8;
        }
        byte[] mac;
        try {
            Mac hmac = Mac.getInstance(hmacAlg);
            hmac.init(new SecretKeySpec(key, hmacAlg));
            mac = hmac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "Failed to generate TOTP with algorithm " + hmacAlg + ": " + e.getMessage(), e);
        }
        // RFC 4226 dynamic truncation: the low 4 bits of the last MAC byte select the 4-byte window.
        int offset = mac[mac.length - 1] & 0x0F;
        long binary = ((long) (mac[offset] & 0x7F) << 24)
                | ((long) (mac[offset + 1] & 0xFF) << 16)
                | ((long) (mac[offset + 2] & 0xFF) << 8)
                | (long) (mac[offset + 3] & 0xFF);
        String code = Long.toString(binary % totpModulus(digits));
        return "0".repeat(digits - code.length()) + code;
    }

    private static long totpModulus(int digits) {
        long modulus = 1L;
        for (int i = 0; i < digits; i++) {
            modulus *= 10L;
        }
        return modulus;

    }

    public Base64Response base64(Base64Request request) {
        if (request.content() != null && request.content().length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        boolean urlSafe = Boolean.TRUE.equals(request.urlSafe());
        String action = request.action().trim().toUpperCase(Locale.ROOT);

        if ("ENCODE".equals(action)) {
            Base64.Encoder encoder = urlSafe ? Base64.getUrlEncoder() : Base64.getEncoder();
            String encoded = encoder.encodeToString(request.content().getBytes(StandardCharsets.UTF_8));
            return new Base64Response("ENCODE", encoded);
        } else if ("DECODE".equals(action)) {
            Base64.Decoder decoder = urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder();
            byte[] decodedBytes;
            try {
                decodedBytes = decoder.decode(request.content().trim());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid Base64 content: " + e.getMessage(), e);
            }
            String decoded = decodeUtf8(decodedBytes,
                    "Invalid Base64 content: decoded bytes are not valid UTF-8");
            return new Base64Response("DECODE", decoded);
        } else {
            throw new IllegalArgumentException("Invalid action: " + request.action() + ". Expected ENCODE or DECODE.");
        }
    }

    public Base32Response base32(Base32Request request) {
        if (request.content() != null && request.content().length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);

        if ("ENCODE".equals(action)) {
            byte[] bytes = request.content().getBytes(StandardCharsets.UTF_8);
            return new Base32Response("ENCODE", encodeBase32(bytes));
        } else if ("DECODE".equals(action)) {
            return new Base32Response("DECODE", decodeBase32(request.content()));
        } else {
            throw new IllegalArgumentException("Invalid action: " + request.action() + ". Expected ENCODE or DECODE.");
        }
    }

    /**
     * Canonical RFC 4648 Base32: uppercase alphabet A-Z2-7, '=' padding to a multiple of 8 characters.
     */
    private String encodeBase32(byte[] bytes) {
        if (bytes.length == 0) {
            return "";
        }
        StringBuilder encoded = new StringBuilder((bytes.length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte raw : bytes) {
            buffer = (buffer << 8) | (raw & 0xFF);
            bits += 8;
            while (bits >= 5) {
                encoded.append(BASE32_ALPHABET[(buffer >>> (bits - 5)) & 0x1F]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            encoded.append(BASE32_ALPHABET[(buffer << (5 - bits)) & 0x1F]);
        }
        while (encoded.length() % BASE32_BLOCK_CHARS != 0) {
            encoded.append('=');
        }
        return encoded.toString();
    }

    /**
     * Tolerant on form (case, optional padding) but strict on validity: the alphabet, padding
     * placement, group length, non-zero trailing bits and the decoded UTF-8 sequence are all gated.
     */
    private String decodeBase32(String content) {
        byte[] decoded = decodeBase32Bytes(content);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "Invalid Base32 content: invalid UTF-8 sequence in decoded content: " + e.getMessage(), e);
        }
    }

    /**
     * Binary-safe RFC 4648 Base32 decode: the same trim, misplaced-padding, group-length, padding-count,
     * trailing-bit and alphabet gates as {@link #decodeBase32(String)}, but the raw bytes are returned
     * instead of being interpreted as UTF-8. TOTP secrets are HMAC keys, so a key whose bytes are not valid
     * UTF-8 must survive decoding unchanged.
     */
    private byte[] decodeBase32Bytes(String content) {
        String input = content.trim();
        int end = input.length();
        while (end > 0 && input.charAt(end - 1) == '=') {
            end--;
        }
        String body = input.substring(0, end);

        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '=') {
                // Deferred to the padding gate below so '=' is reported as misplaced padding,
                // while 'MZXW6YTBOI=====!' still fails on the alphabet gate first.
                continue;
            }
            if (ch >= 128 || BASE32_DECODE_TABLE[ch] < 0) {
                throw new IllegalArgumentException(
                        "Invalid Base32 content: unexpected character '" + ch + "' at index " + i);
            }
        }
        if (body.indexOf('=') >= 0) {
            throw new IllegalArgumentException(
                    "Invalid Base32 content: misplaced padding '=' inside the encoded body");
        }
        if (!isLegalBase32Length(body.length())) {
            throw new IllegalArgumentException("Invalid Base32 content: invalid length " + body.length()
                    + "; Base32 data must be a multiple of 8 characters or end after 2, 4, 5 or 7 characters");
        }
        int padding = input.length() - end;
        if (padding > 0 && padding != expectedBase32Padding(body.length())) {
            throw new IllegalArgumentException("Invalid Base32 content: incorrect padding; expected "
                    + expectedBase32Padding(body.length()) + " '=' characters but found " + padding);
        }

        int spareBits = BASE32_SPARE_BITS[body.length() % BASE32_BLOCK_CHARS];
        if (!body.isEmpty() && spareBits > 0) {
            int last = BASE32_DECODE_TABLE[body.charAt(body.length() - 1)];
            if ((last & ((1 << spareBits) - 1)) != 0) {
                throw new IllegalArgumentException("Invalid Base32 content: non-zero trailing bits "
                        + "in the final character '" + body.charAt(body.length() - 1) + "'");
            }
        }

        byte[] decoded = new byte[body.length() * 5 / 8];
        int buffer = 0;
        int bits = 0;
        int written = 0;
        for (int i = 0; i < body.length(); i++) {
            buffer = (buffer << 5) | BASE32_DECODE_TABLE[body.charAt(i)];
            bits += 5;
            if (bits >= 8) {
                decoded[written++] = (byte) ((buffer >>> (bits - 8)) & 0xFF);
                bits -= 8;
            }
        }

        return decoded;
    }

    private static int expectedBase32Padding(int length) {
        return switch (length % BASE32_BLOCK_CHARS) {
            case 0 -> 0;
            case 2 -> 6;
            case 4 -> 4;
            case 5 -> 3;
            default -> 1;
        };
    }

    private static boolean isLegalBase32Length(int length) {
        return switch (length % BASE32_BLOCK_CHARS) {
            case 0, 2, 4, 5, 7 -> true;
            default -> false;
        };
    }

    /**
     * Bitcoin-alphabet Base58 codec. Input is capped at {@value #BASE58_MAX_CONTENT_LENGTH} characters by
     * this guard as well as by {@code @Size(max = 8192)} on the DTO, so a direct caller cannot push
     * unbounded content into the O(n^2) {@code BigInteger} fold.
     *
     * <p>Documented limits, inherited from the base64/base32 posture: the invariant
     * {@code decode(encode(x)) == x} holds for valid UTF-8 text. Content whose UTF-16 form carries an
     * unpaired surrogate is not rejected — {@link String#getBytes(java.nio.charset.Charset)} substitutes
     * {@code '?'} (0x3F), so such input round-trips lossily. Content made only of NUL characters is
     * accepted here and round-trips as {@code "1"}, but is unreachable over HTTP because
     * {@code @NotBlank} is trim-based and rejects it as a validation error.
     */
    public Base58Response base58(Base58Request request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (request.content() == null || request.content().isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        if (request.content().length() > BASE58_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + BASE58_MAX_CONTENT_LENGTH + " characters");
        }
        return switch (request.action().trim().toUpperCase(Locale.ROOT)) {
            case "ENCODE" -> new Base58Response("ENCODE",
                    encodeBase58(request.content().getBytes(StandardCharsets.UTF_8)));
            case "DECODE" -> new Base58Response("DECODE", decodeBase58(request.content()));
            default -> throw new IllegalArgumentException(
                    "action must be ENCODE or DECODE, got: " + request.action());
        };
    }

    /**
     * Bitcoin-alphabet Base58: one leading {@code '1'} per leading {@code 0x00} byte, then the
     * big-endian base-58 digits of the remaining magnitude. {@code BigInteger} discards leading
     * zeros, so they are re-emitted explicitly.
     */
    private static String encodeBase58(byte[] bytes) {
        int zeros = 0;
        while (zeros < bytes.length && bytes[zeros] == 0) {
            zeros++;
        }
        StringBuilder encoded = new StringBuilder();
        if (zeros < bytes.length) {
            BigInteger value = new BigInteger(1, Arrays.copyOfRange(bytes, zeros, bytes.length));
            while (value.signum() > 0) {
                BigInteger[] quotientAndRemainder = value.divideAndRemainder(BigInteger.valueOf(BASE58_RADIX));
                encoded.append(BASE58_ALPHABET[quotientAndRemainder[1].intValue()]);
                value = quotientAndRemainder[0];
            }
        }
        for (int i = 0; i < zeros; i++) {
            encoded.append(BASE58_ALPHABET[0]);
        }
        return encoded.reverse().toString();
    }

    /**
     * Strict decoder: the alphabet is gated character by character (no trimming, no case folding —
     * the alphabet is case-sensitive), leading {@code '1'}s become leading zero bytes, and the
     * decoded bytes must be well-formed UTF-8.
     */
    private static String decodeBase58(String content) {
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch >= 128 || BASE58_INDEX[ch] < 0) {
                throw new IllegalArgumentException(
                        "content contains a character outside the Bitcoin Base58 alphabet: " + ch);
            }
        }
        int zeros = 0;
        while (zeros < content.length() && content.charAt(zeros) == BASE58_ALPHABET[0]) {
            zeros++;
        }
        BigInteger value = BigInteger.ZERO;
        for (int i = zeros; i < content.length(); i++) {
            value = value.multiply(BigInteger.valueOf(BASE58_RADIX))
                    .add(BigInteger.valueOf(BASE58_INDEX[content.charAt(i)]));
        }
        byte[] magnitude = value.signum() == 0 ? new byte[0] : value.toByteArray();
        if (magnitude.length > 1 && magnitude[0] == 0) {
            magnitude = Arrays.copyOfRange(magnitude, 1, magnitude.length);
        }
        byte[] decoded = new byte[zeros + magnitude.length];
        System.arraycopy(magnitude, 0, decoded, zeros, magnitude.length);

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "content decodes to bytes that are not valid UTF-8: " + e.getMessage(), e);
        }
    }

    /**
     * RFC 4648 hexadecimal codec. {@code ENCODE} emits exactly two uppercase hex digits per UTF-8 byte (so
     * leading zero bytes survive); {@code DECODE} accepts hex case-insensitively after trimming outer
     * whitespace and rejects odd-length input, characters outside {@code 0-9 a-f A-F}, and byte sequences
     * that are not well-formed UTF-8. Input is capped at {@value #HEX_MAX_CONTENT_LENGTH} characters by this
     * guard as well as by {@code @Size(max = 8192)} on the DTO, so a direct caller cannot push unbounded
     * content into the decode allocation.
     *
     * <p>Documented limits, inherited from the base58 posture: the invariant {@code decode(encode(x)) == x}
     * holds for valid UTF-8 text. Content whose UTF-16 form carries an unpaired surrogate is not rejected —
     * {@link String#getBytes(java.nio.charset.Charset)} substitutes {@code '?'} (0x3F), so such input
     * round-trips lossily. Empty (or whitespace-only) content is unreachable over HTTP because
     * {@code @NotBlank} is trim-based and rejects it as a validation error; a direct call with {@code ""}
     * returns an empty result instead of throwing, matching the codec's zero-length semantics.
     */
    public HexResponse hex(HexRequest request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (request.content() == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        if (request.content().length() > HEX_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + HEX_MAX_CONTENT_LENGTH + " characters");
        }
        return switch (request.action().trim().toUpperCase(Locale.ROOT)) {
            case "ENCODE" -> new HexResponse("ENCODE",
                    encodeHex(request.content().getBytes(StandardCharsets.UTF_8)));
            case "DECODE" -> new HexResponse("DECODE", decodeHex(request.content()));
            default -> throw new IllegalArgumentException(
                    "action must be ENCODE or DECODE, got: " + request.action());
        };
    }

    /** Two uppercase digits per byte, reusing the shared {@link #HEX_DIGITS} alphabet. */
    private static String encodeHex(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            encoded.append(HEX_DIGITS[(b >> 4) & 0x0F]);
            encoded.append(HEX_DIGITS[b & 0x0F]);
        }
        return encoded.toString();
    }

    /**
     * Strict decoder: outer whitespace is trimmed, the length must be even, every character must be ASCII
     * {@code 0-9 a-f A-F}, and the decoded bytes must be well-formed UTF-8.
     */
    private static String decodeHex(String content) {
        String trimmed = content.trim();
        if ((trimmed.length() & 1) == 1) {
            throw new IllegalArgumentException(
                    "content must contain an even number of hexadecimal digits, got: " + trimmed.length());
        }
        byte[] decoded = new byte[trimmed.length() / 2];
        for (int i = 0; i < decoded.length; i++) {
            int high = hexNibble(trimmed.charAt(2 * i));
            int low = hexNibble(trimmed.charAt(2 * i + 1));
            decoded[i] = (byte) ((high << 4) | low);
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "content decodes to bytes that are not valid UTF-8: " + e.getMessage(), e);
        }
    }

    /** ASCII-only hexadecimal nibble; {@code Character.digit} is gated on {@code ch < 128} for RFC 4648 strictness. */
    private static int hexNibble(char ch) {
        if (ch >= 128) {
            throw new IllegalArgumentException("content contains a non-hexadecimal character: " + ch);
        }
        int value = Character.digit(ch, 16);
        if (value < 0) {
            throw new IllegalArgumentException("content contains a non-hexadecimal character: " + ch);
        }
        return value;
    }

    /**
     * RFC 1924 Base85 codec over the 85-character alphabet
     * {@code 0-9A-Za-z!#$%&()*+-;<=>?@^_`{|}~}. {@code ENCODE} consumes the UTF-8 bytes four at a time as a
     * big-endian group and emits five digits per full group; a final partial group of {@code k} bytes
     * ({@code k} in 1..3) is zero-padded on the right, and only its first {@code k + 1} digits are emitted, so
     * the output length is exactly {@code ceil(5 * n / 4)} characters for {@code n} bytes and {@code ""} for
     * empty input. {@code DECODE} pads a 2/3/4-character final group with {@value #BASE85_PAD_DIGIT}
     * (alphabet index {@value #BASE85_PAD_VALUE}) and then rounds the reconstructed group to the nearest
     * multiple of {@code 256^r} ({@code r} = dropped bytes) before keeping its first {@code m - 1} bytes.
     * The padding digit alone is <em>not</em> exact: {@code 'u'} is index 56 rather than the alphabet maximum
     * 84, so the residual it leaves is signed ({@code e} in {@code (pad - 85^r, pad]}) and can borrow into a
     * retained byte; the rounding step is what makes {@code decode(encode(x)) == x} hold on every partial
     * group, because {@code |e| < 256^r / 2} for every {@code r} in 1..3.
     *
     * <p>Off-alphabet characters ({@code ch >= 128} included) and a {@code len % 5 == 1} input are rejected
     * before any arithmetic, and decoded bytes must be well-formed UTF-8 ({@link CharsetDecoder} with
     * {@code CodingErrorAction.REPORT}, exactly as {@code decodeBase58}). Input is capped at
     * {@value #BASE85_MAX_CONTENT_LENGTH} characters by this guard as well as by {@code @Size(max = 8192)} on
     * the DTO, so a direct (non-HTTP) caller cannot push unbounded content into the encoder.
     *
     * <p>Documented limits, inherited from the base58 posture: the invariant {@code decode(encode(x)) == x}
     * holds for valid UTF-8 text. Content whose UTF-16 form carries an unpaired surrogate is not rejected —
     * {@link String#getBytes(java.nio.charset.Charset)} substitutes {@code '?'} (0x3F), so such input
     * round-trips lossily. Unlike {@code base58}, an empty {@code content} is accepted at the service level
     * because the codec's zero-length semantics ("" ⇄ "") must be reachable, while trim-based
     * {@code @NotBlank} still rejects it over HTTP; content made only of NUL characters is likewise
     * unreachable over HTTP but accepted here.
     *
     * <p>This method is a pure function of {@code (action, content)} — no clock, no randomness, no
     * locale-sensitive formatting — which is precisely what makes a {@code CRYPTO_BASE85} journal entry
     * replayable.
     */
    public Base85Response base85(Base85Request request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (request.content() == null || (request.content().isBlank() && !request.content().isEmpty())) {
            throw new IllegalArgumentException("content must not be blank");
        }
        if (request.content().length() > BASE85_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + BASE85_MAX_CONTENT_LENGTH + " characters");
        }
        return switch (request.action().trim().toUpperCase(Locale.ROOT)) {
            case "ENCODE" -> new Base85Response("ENCODE",
                    encodeBase85(request.content().getBytes(StandardCharsets.UTF_8)));
            case "DECODE" -> new Base85Response("DECODE", decodeBase85(request.content()));
            default -> throw new IllegalArgumentException(
                    "action must be ENCODE or DECODE, got: " + request.action());
        };
    }

    /**
     * RFC 1924 encoder: five big-endian base-85 digits per 4-byte group, with a zero-padded final partial
     * group emitting only {@code k + 1} digits so the total is {@code ceil(5 * n / 4)} characters.
     */
    private static String encodeBase85(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(
                (bytes.length / BASE85_GROUP_BYTES) * BASE85_GROUP_CHARS + BASE85_GROUP_CHARS);
        int offset = 0;
        while (offset + BASE85_GROUP_BYTES <= bytes.length) {
            appendBase85Group(encoded, base85GroupValue(bytes, offset), BASE85_GROUP_CHARS);
            offset += BASE85_GROUP_BYTES;
        }
        int remaining = bytes.length - offset;
        if (remaining > 0) {
            int value = 0;
            for (int i = 0; i < BASE85_GROUP_BYTES; i++) {
                value = (value << 8) | (i < remaining ? (bytes[offset + i] & 0xFF) : 0);
            }
            appendBase85Group(encoded, value, remaining + 1);
        }
        return encoded.toString();
    }

    /** Big-endian 32-bit value of the four bytes starting at {@code offset}. */
    private static int base85GroupValue(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    /** Appends the {@code digits} most significant base-85 digits of an unsigned 32-bit {@code value}. */
    private static void appendBase85Group(StringBuilder encoded, int value, int digits) {
        char[] group = new char[BASE85_GROUP_CHARS];
        long remainder = Integer.toUnsignedLong(value);
        for (int i = BASE85_GROUP_CHARS - 1; i >= 0; i--) {
            group[i] = BASE85_ALPHABET[(int) (remainder % BASE85_RADIX)];
            remainder /= BASE85_RADIX;
        }
        encoded.append(group, 0, digits);
    }

    /**
     * Strict RFC 1924 decoder: the alphabet is gated character by character first (no trimming, no case
     * folding — the alphabet is case-sensitive), {@code len % 5 == 1} is rejected as unrepresentable, a
     * 2/3/4-character final group is padded with {@value #BASE85_PAD_DIGIT}, round-to-nearest-{@code 256^r}
     * corrected and reduced to its leading bytes, and the accumulated bytes must be well-formed UTF-8.
     */
    private static String decodeBase85(String content) {
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch >= 128 || BASE85_INDEX[ch] < 0) {
                throw new IllegalArgumentException(
                        "content contains a character outside the RFC 1924 Base85 alphabet: " + ch);
            }
        }
        int length = content.length();
        int remainderChars = length % BASE85_GROUP_CHARS;
        if (remainderChars == 1) {
            throw new IllegalArgumentException(
                    "content is not a valid RFC 1924 Base85 length: a final group of 1 character cannot be "
                            + "produced by the encoder, got: " + length + " characters");
        }
        byte[] decoded = new byte[(length / BASE85_GROUP_CHARS) * BASE85_GROUP_BYTES
                + (remainderChars == 0 ? 0 : remainderChars - 1)];
        int written = 0;
        int offset = 0;
        while (offset + BASE85_GROUP_CHARS <= length) {
            writeBase85Group(decoded, written, readBase85Group(content, offset, BASE85_GROUP_CHARS),
                    BASE85_GROUP_BYTES);
            written += BASE85_GROUP_BYTES;
            offset += BASE85_GROUP_CHARS;
        }
        if (remainderChars > 0) {
            writeBase85Group(decoded, written, readBase85Group(content, offset, remainderChars),
                    remainderChars - 1);
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "content decodes to bytes that are not valid UTF-8: " + e.getMessage(), e);
        }
    }

    /**
     * Value of one group: the {@code digits} present characters then {@value #BASE85_PAD_DIGIT} for the
     * remainder, folded most-significant first.
     *
     * <p>Because {@code 'u'} is alphabet index {@value #BASE85_PAD_VALUE} rather than the maximum 84, the
     * padding contributes a signed residual to the reconstructed group. A partial group therefore rounds to
     * the nearest multiple of {@code 256^r} for {@code r = 4 - (digits - 1)} dropped bytes, which recovers
     * the encoder's zero-padded group exactly. The result is masked to 32 bits so that a group only
     * non-canonical input can reach (above {@code 2^32}) stays a total, deterministic transform instead of
     * overflowing a narrowing conversion. {@code long} is required throughout: {@code 85^5 - 1} exceeds
     * {@code Integer.MAX_VALUE}.
     */
    private static long readBase85Group(String content, int offset, int digits) {
        long value = 0;
        for (int i = 0; i < BASE85_GROUP_CHARS; i++) {
            int digit = i < digits ? BASE85_INDEX[content.charAt(offset + i)] : BASE85_PAD_VALUE;
            value = value * BASE85_RADIX + digit;
        }
        int droppedBytes = BASE85_GROUP_BYTES - (digits - 1); // 0 for a full 5-character group
        if (droppedBytes > 0) {
            long half = 1L << (8 * droppedBytes - 1);
            value = ((value + half) >>> (8 * droppedBytes)) << (8 * droppedBytes); // nearest 256^r
        }
        return value & 0xFFFF_FFFFL;
    }

    /** Writes the {@code count} most significant bytes of the big-endian 32-bit {@code value}. */
    private static void writeBase85Group(byte[] decoded, int offset, long value, int count) {
        for (int i = 0; i < count; i++) {
            decoded[offset + i] = (byte) (value >>> (8 * (BASE85_GROUP_BYTES - 1 - i)));
        }
    }

    /**
     * RFC 9285 Base45 codec over the 45-character alphabet
     * {@code 0-9A-Z $%*+-./:} (index 36 = {@code ' '}, index 44 = {@code ':'}). {@code ENCODE} consumes the UTF-8
     * bytes two at a time as a big-endian group and emits three digits per full group, <em>least-significant
     * digit first</em> (the opposite of {@code base85}); a final single byte is emitted as two digits with the
     * same least-significant-first order, so the output length is exactly
     * {@code 3 * (n / 2) + 2 * (n % 2)} characters for {@code n} bytes and {@code ""} for empty input.
     * {@code DECODE} folds 3 characters as {@code c0 + 45 * c1 + 2025 * c2} and 2 characters as
     * {@code c0 + 45 * c1}.
     *
     * <p>Off-alphabet characters ({@code ch >= 128} included; the alphabet is case-sensitive, so lowercase
     * letters are off-alphabet), a {@code len % 3 == 1} input, a 3-character group above {@code 0xFFFF} and a
     * 2-character tail above {@code 0xFF} are rejected before use — the last two instead of silently
     * truncating, so a group the encoder cannot produce is never accepted — and decoded bytes must be
     * well-formed UTF-8 ({@link CharsetDecoder} with {@code CodingErrorAction.REPORT}, exactly as
     * {@code decodeBase85}). Input is capped at {@value #BASE45_MAX_CONTENT_LENGTH} characters by this guard as
     * well as by {@code @Size(max = 8192)} on the DTO, so a direct (non-HTTP) caller cannot push unbounded
     * content into the encoder.
     *
     * <p>The cap is on {@code content} <em>characters</em>, not on the encoded result: 8192 characters of
     * 4-byte UTF-8 text is 32,768 bytes and encodes to 49,152 Base45 characters, so there is no separate
     * output cap. Documented limits, inherited from the base58 posture: the invariant
     * {@code decode(encode(x)) == x} holds for valid UTF-8 text. Content whose UTF-16 form carries an unpaired
     * surrogate is not rejected — {@link String#getBytes(java.nio.charset.Charset)} substitutes {@code '?'}
     * (0x3F), so such input round-trips lossily. Unlike {@code base58}, an empty {@code content} is accepted at
     * the service level because the codec's zero-length semantics ("" ⇄ "") must be reachable, while
     * trim-based {@code @NotBlank} still rejects it over HTTP; content made only of NUL characters is likewise
     * unreachable over HTTP but accepted here.
     *
     * <p>This method is a pure function of {@code (action, content)} — no clock, no randomness, no
     * locale-sensitive formatting — which is precisely what makes a {@code CRYPTO_BASE45} journal entry
     * replayable.
     */
    public Base45Response base45(Base45Request request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (request.content() == null || (request.content().isBlank() && !request.content().isEmpty())) {
            throw new IllegalArgumentException("content must not be blank");
        }
        if (request.content().length() > BASE45_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + BASE45_MAX_CONTENT_LENGTH + " characters");
        }
        return switch (request.action().trim().toUpperCase(Locale.ROOT)) {
            case "ENCODE" -> new Base45Response("ENCODE",
                    encodeBase45(request.content().getBytes(StandardCharsets.UTF_8)));
            case "DECODE" -> new Base45Response("DECODE", decodeBase45(request.content()));
            default -> throw new IllegalArgumentException(
                    "action must be ENCODE or DECODE, got: " + request.action());
        };
    }

    /**
     * RFC 9285 encoder: three least-significant-first base-45 digits per 2-byte big-endian group, and two
     * digits for a final single byte, so the total is {@code 3 * (n / 2) + 2 * (n % 2)} characters.
     */
    private static String encodeBase45(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(
                (bytes.length / BASE45_GROUP_BYTES) * BASE45_GROUP_CHARS
                        + (bytes.length % BASE45_GROUP_BYTES) * 2);
        int offset = 0;
        while (offset + BASE45_GROUP_BYTES <= bytes.length) {
            int value = ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
            encoded.append(BASE45_ALPHABET[value % BASE45_RADIX]);
            value /= BASE45_RADIX;
            encoded.append(BASE45_ALPHABET[value % BASE45_RADIX]);
            encoded.append(BASE45_ALPHABET[value / BASE45_RADIX]);
            offset += BASE45_GROUP_BYTES;
        }
        if (offset < bytes.length) {
            int value = bytes[offset] & 0xFF;
            encoded.append(BASE45_ALPHABET[value % BASE45_RADIX]);
            encoded.append(BASE45_ALPHABET[value / BASE45_RADIX]);
        }
        return encoded.toString();
    }

    /**
     * Strict RFC 9285 decoder: the alphabet is gated character by character first (no trimming, no case
     * folding — the alphabet is case-sensitive and {@code ' '} is a legal digit), {@code len % 3 == 1} is
     * rejected as unrepresentable, 3-character groups above {@code 0xFFFF} and a 2-character tail above
     * {@code 0xFF} are rejected instead of truncated, and the accumulated bytes must be well-formed UTF-8.
     */
    private static String decodeBase45(String content) {
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch >= 128 || BASE45_INDEX[ch] < 0) {
                throw new IllegalArgumentException(
                        "content contains a character outside the RFC 9285 Base45 alphabet: " + ch);
            }
        }
        int length = content.length();
        int tailChars = length % BASE45_GROUP_CHARS;
        if (tailChars == 1) {
            throw new IllegalArgumentException(
                    "content is not a valid RFC 9285 Base45 length: a final group of 1 character cannot be "
                            + "produced by the encoder, got: " + length + " characters");
        }
        byte[] decoded = new byte[(length / BASE45_GROUP_CHARS) * BASE45_GROUP_BYTES + (tailChars == 0 ? 0 : 1)];
        int written = 0;
        int offset = 0;
        while (offset + BASE45_GROUP_CHARS <= length) {
            int value = BASE45_INDEX[content.charAt(offset)]
                    + BASE45_RADIX * BASE45_INDEX[content.charAt(offset + 1)]
                    + BASE45_RADIX * BASE45_RADIX * BASE45_INDEX[content.charAt(offset + 2)];
            if (value > 0xFFFF) {
                throw new IllegalArgumentException(
                        "Base45 group is out of range: "
                                + content.substring(offset, offset + BASE45_GROUP_CHARS));
            }
            decoded[written++] = (byte) (value >>> 8);
            decoded[written++] = (byte) value;
            offset += BASE45_GROUP_CHARS;
        }
        if (tailChars == 2) {
            int value = BASE45_INDEX[content.charAt(offset)]
                    + BASE45_RADIX * BASE45_INDEX[content.charAt(offset + 1)];
            if (value > 0xFF) {
                throw new IllegalArgumentException(
                        "Base45 final group is out of range: " + content.substring(offset, offset + 2));
            }
            decoded[written] = (byte) value;
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "content decodes to bytes that are not valid UTF-8: " + e.getMessage(), e);
        }
    }

    /**
     * Fast non-cryptographic checksum over the UTF-8 bytes of {@code content}: {@code CRC32} (IEEE 802.3),
     * {@code CRC32C} (Castagnoli) or {@code ADLER32} (zlib). The algorithm is matched case-insensitively and
     * never trimmed, so {@code " crc32 "} is rejected exactly like the whitespace-strict
     * {@code @Pattern} on {@link ChecksumRequest}. Content is capped at {@value #CHECKSUM_MAX_CONTENT_LENGTH}
     * characters by this guard as well as by {@code @Size(max = 8192)} on the DTO, so a direct caller — and
     * replay, which re-enters this method — cannot compute over an over-cap payload.
     *
     * <p>Both outputs come from one 32-bit value, so {@code value == Long.parseLong(checksum, 16)} always
     * holds: {@code java.util.zip.CRC32#getValue}, {@code CRC32C#getValue} and {@code Adler32#getValue}
     * already return the unsigned 32-bit result widened to {@code long}. Content whose UTF-16 form carries an
     * unpaired surrogate is not rejected — {@link String#getBytes(java.nio.charset.Charset)} substitutes
     * {@code '?'} (0x3F), the same posture as the sibling {@code hex} / {@code base64} codecs.
     *
     * <p>This method is a pure function of {@code (algorithm, content)} — no clock, no randomness, no static
     * mutable state — which is precisely what makes a {@code CRYPTO_CHECKSUM} journal entry replayable.
     */
    public ChecksumResponse checksum(ChecksumRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        if (request.algorithm() == null || request.algorithm().isBlank()) {
            throw new IllegalArgumentException("algorithm is required");
        }
        if (request.content() == null) {
            throw new IllegalArgumentException("content is required");
        }
        if (request.content().length() > CHECKSUM_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + CHECKSUM_MAX_CONTENT_LENGTH + " characters");
        }

        String normalized = request.algorithm().toUpperCase(Locale.ROOT);
        Checksum engine = switch (normalized) {
            case "CRC32" -> new CRC32();
            case "CRC32C" -> new CRC32C();
            case "ADLER32" -> new Adler32();
            default -> throw new IllegalArgumentException(
                    "algorithm must be one of CRC32, CRC32C or ADLER32, got: " + request.algorithm());
        };

        byte[] bytes = request.content().getBytes(StandardCharsets.UTF_8);
        engine.update(bytes, 0, bytes.length);
        long value = engine.getValue();
        return new ChecksumResponse(normalized, formatChecksum(value), value);
    }

    /** Exactly eight uppercase hex digits, most-significant first, so leading zeros survive. */
    private static String formatChecksum(long value) {
        char[] digits = new char[8];
        for (int i = 7; i >= 0; i--) {
            digits[i] = HEX_DIGITS[(int) (value & 0x0F)];
            value >>>= 4;
        }
        return new String(digits);
    }

    /**
     * URL percent-encode/decode. Input is capped at {@value #CRYPTO_MAX_CONTENT_LENGTH} characters by this
     * guard as well as by {@code @Size(max = 8192)} on the DTO, so a direct caller cannot push unbounded
     * content into the encoder's threefold expansion of every UTF-8 byte.
     */
    public UrlResponse url(UrlRequest request) {
        if (request.content() != null && request.content().length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "content must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        String mode = resolveUrlMode(request.mode());

        if ("ENCODE".equals(action)) {
            return new UrlResponse("ENCODE", mode, encodeUrl(request.content(), mode));
        } else if ("DECODE".equals(action)) {
            return new UrlResponse("DECODE", mode, decodeUrl(request.content(), mode));
        } else {
            throw new IllegalArgumentException("Invalid action: " + request.action() + ". Expected ENCODE or DECODE.");
        }
    }

    private String resolveUrlMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return "COMPONENT";
        }
        String mode = rawMode.trim().toUpperCase(Locale.ROOT);
        return switch (mode) {
            case "COMPONENT", "PATH", "FORM" -> mode;
            default -> throw new IllegalArgumentException(
                    "Invalid mode: " + rawMode + ". Expected COMPONENT, PATH or FORM.");
        };
    }

    private String encodeUrl(String content, String mode) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte raw : bytes) {
            int value = raw & 0xFF;
            if (isUnreservedUrlByte(value) || ("PATH".equals(mode) && value == '/')) {
                encoded.append((char) value);
            } else if (value == ' ' && "FORM".equals(mode)) {
                encoded.append('+');
            } else {
                encoded.append('%')
                        .append(HEX_DIGITS[value >>> 4])
                        .append(HEX_DIGITS[value & 0x0F]);
            }
        }
        return encoded.toString();
    }

    private String decodeUrl(String content, String mode) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream decoded = new ByteArrayOutputStream(bytes.length);
        int index = 0;
        while (index < bytes.length) {
            int value = bytes[index] & 0xFF;
            if (value == '%') {
                if (index + 2 >= bytes.length) {
                    throw new IllegalArgumentException(
                            "Invalid percent-encoding at index " + index + ": truncated escape sequence");
                }
                int high = hexValue(bytes[index + 1]);
                int low = hexValue(bytes[index + 2]);
                if (high < 0 || low < 0) {
                    throw new IllegalArgumentException(
                            "Invalid percent-encoding at index " + index + ": expected two hexadecimal digits");
                }
                decoded.write((high << 4) | low);
                index += 3;
            } else if (value == '+' && "FORM".equals(mode)) {
                decoded.write(' ');
                index++;
            } else {
                decoded.write(value);
                index++;
            }
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(decoded.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid UTF-8 sequence in decoded content: " + e.getMessage(), e);
        }
    }

    private static boolean isUnreservedUrlByte(int value) {
        return (value >= 'A' && value <= 'Z')
                || (value >= 'a' && value <= 'z')
                || (value >= '0' && value <= '9')
                || value == '-' || value == '.' || value == '_' || value == '~';
    }

    private static int hexValue(byte raw) {
        int value = raw & 0xFF;
        if (value >= '0' && value <= '9') {
            return value - '0';
        }
        if (value >= 'A' && value <= 'F') {
            return value - 'A' + 10;
        }
        if (value >= 'a' && value <= 'f') {
            return value - 'a' + 10;
        }
        return -1;
    }

    public UrlParseResponse parseUrl(UrlParseRequest request) {
        if (request == null || request.url() == null || request.url().isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        URI uri;
        try {
            uri = new URI(request.url());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Malformed URL: " + e.getReason(), e);
        }
        if (uri.isOpaque()) {
            throw new IllegalArgumentException("Opaque URIs are not supported: " + request.url());
        }
        int rawPort = uri.getPort();
        // java.net.URI parses the port digits without a range check, so validate it here.
        if (rawPort > 65535) {
            throw new IllegalArgumentException("Illegal port number: " + rawPort);
        }
        String rawUserInfo = uri.getRawUserInfo();
        String rawPath = uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        String rawFragment = uri.getRawFragment();
        // Every raw component is validated before any component is emitted, so a malformed escape
        // or an undecodable byte sequence can never yield a partially decoded result.
        validateRawComponent(rawUserInfo);
        validateRawComponent(rawPath);
        validateRawComponent(rawFragment);
        List<UrlQueryParameter> parameters = parseQueryParameters(rawQuery);
        return new UrlParseResponse(
                uri.getScheme(),
                emptyToNull(rawUserInfo),
                uri.getHost(),
                rawPort >= 0 ? Integer.valueOf(rawPort) : null,
                emptyToNull(rawPath),
                emptyToNull(rawQuery),
                emptyToNull(rawFragment),
                parameters);
    }

    /**
     * Converts an internationalized domain name between its Unicode and ASCII/Punycode ({@code xn--}) form
     * with {@link IDN}. {@code ascii} is always {@code IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES)} and
     * {@code unicode} is always {@code IDN.toUnicode(domain)}, so both representations are reported
     * regardless of {@code action}; {@code result} is the one {@code action} selected.
     *
     * <p>Known JDK asymmetry: {@code IDN.toUnicode} returns an input that contains no {@code xn--} label
     * unchanged, so {@code DECODE} of an already-Unicode name reports {@code changed = false} instead of
     * failing. Because the journal replay path deserializes a stored payload and calls this method directly,
     * every guard is enforced here as well as on {@link IdnRequest}.
     *
     * <p>Every JDK conversion failure is reported as {@link IllegalArgumentException} (HTTP 400), including
     * the unchecked, non-{@code IllegalArgumentException} error the Punycode encoder raises for an oversized
     * label, so an unconvertible name never surfaces as a 500 through the generic handler.
     */
    public IdnResponse idn(IdnRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        if (request.action() == null || request.action().isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (request.domain() == null || request.domain().isBlank()) {
            throw new IllegalArgumentException("domain must not be blank");
        }
        String action = request.action().trim().toUpperCase(Locale.ROOT);
        if (!action.equals("ENCODE") && !action.equals("DECODE")) {
            throw new IllegalArgumentException("Invalid action: " + request.action() + ". Expected ENCODE or DECODE.");
        }
        String input = request.domain().trim();
        for (String label : input.split("\\.", -1)) {
            if (label.length() > IDN_MAX_LABEL_CODE_UNITS) {
                throw new IllegalArgumentException("Invalid domain: label exceeds "
                        + IDN_MAX_LABEL_CODE_UNITS + " UTF-16 code units");
            }
        }
        String ascii;
        String unicode;
        try {
            ascii = IDN.toASCII(input, IDN.USE_STD3_ASCII_RULES);
            unicode = IDN.toUnicode(input);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid domain: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            // IDN's internals can also raise an unchecked error that is not an IllegalArgumentException
            // (e.g. "input too long: N UTF-16 code units" from the Punycode encoder). A caller-supplied
            // domain that cannot be converted is a request fault, not a server fault.
            throw new IllegalArgumentException("Invalid domain: " + e.getMessage(), e);
        }
        if (ascii.length() > 253) {
            throw new IllegalArgumentException("domain must be at most 253 characters in ASCII form");
        }
        String result = "ENCODE".equals(action) ? ascii : unicode;
        return new IdnResponse(action, input, result, ascii, unicode, !input.equals(result));
    }

    private List<UrlQueryParameter> parseQueryParameters(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return List.of();
        }
        List<UrlQueryParameter> parameters = new ArrayList<>();
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                // "a=1&&b=2" and a trailing "&" carry no parameter.
                continue;
            }
            int separator = pair.indexOf('=');
            String rawName = separator < 0 ? pair : pair.substring(0, separator);
            // A key without "=" (e.g. "?flag") keeps an empty-string value, like "?q=" does.
            String rawValue = separator < 0 ? "" : pair.substring(separator + 1);
            if (parameters.size() == URL_PARSE_MAX_PARAMETERS) {
                // Reject rather than truncate: truncating would silently break the duplicate/order contract.
                throw new IllegalArgumentException(
                        "url must not contain more than " + URL_PARSE_MAX_PARAMETERS + " query parameters");
            }
            parameters.add(new UrlQueryParameter(
                    decodeUtf8(percentDecode(rawName, true), "Invalid UTF-8 sequence in query parameter name"),
                    decodeUtf8(percentDecode(rawValue, true), "Invalid UTF-8 sequence in query parameter value")));
        }
        return List.copyOf(parameters);
    }

    private void validateRawComponent(String rawComponent) {
        if (rawComponent == null) {
            return;
        }
        decodeUtf8(percentDecode(rawComponent, false), "Invalid UTF-8 sequence in URL component");
    }

    private static byte[] percentDecode(String raw, boolean plusAsSpace) {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream decoded = new ByteArrayOutputStream(bytes.length);
        int index = 0;
        while (index < bytes.length) {
            int value = bytes[index] & 0xFF;
            if (value == '%') {
                if (index + 2 >= bytes.length) {
                    throw new IllegalArgumentException(
                            "Invalid percent-encoding at index " + index + ": truncated escape sequence");
                }
                int high = hexValue(bytes[index + 1]);
                int low = hexValue(bytes[index + 2]);
                if (high < 0 || low < 0) {
                    throw new IllegalArgumentException(
                            "Invalid percent-encoding at index " + index + ": expected two hexadecimal digits");
                }
                decoded.write((high << 4) | low);
                index += 3;
            } else if (value == '+' && plusAsSpace) {
                decoded.write(' ');
                index++;
            } else {
                decoded.write(value);
                index++;
            }
        }
        return decoded.toByteArray();
    }

    private static String decodeUtf8(byte[] bytes, String message) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(message + ": " + e.getMessage(), e);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    public UuidResponse generateUuids(int count, boolean compact) {
        return generateUuids(count, compact, UUID_VERSION_V4);
    }

    public UuidResponse generateUuids(int count, boolean compact, String version) {
        if (count < 1 || count > 100) {
            throw new IllegalArgumentException("UUID count must be between 1 and 100");
        }
        String resolvedVersion = version == null ? UUID_VERSION_V4 : version.trim().toUpperCase(Locale.ROOT);
        if (!UUID_VERSION_V1.equals(resolvedVersion)
                && !UUID_VERSION_V4.equals(resolvedVersion)
                && !UUID_VERSION_V6.equals(resolvedVersion)
                && !UUID_VERSION_V7.equals(resolvedVersion)
                && !UUID_VERSION_V8.equals(resolvedVersion)) {
            throw new IllegalArgumentException(
                    "Invalid version: " + version + ". Expected V1, V4, V6, V7 or V8.");
        }
        List<String> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID uuid = switch (resolvedVersion) {
                case UUID_VERSION_V1 -> generateUuidV1();
                case UUID_VERSION_V4 -> UUID.randomUUID();
                case UUID_VERSION_V6 -> generateUuidV6();
                case UUID_VERSION_V7 -> generateUuidV7();
                case UUID_VERSION_V8 -> generateUuidV8();
                default -> throw new IllegalArgumentException(
                        "Invalid version: " + version + ". Expected V1, V4, V6, V7 or V8.");
            };
            result.add(compact ? uuid.toString().replace("-", "") : uuid.toString());
        }
        return new UuidResponse(count, result, resolvedVersion);
    }

    /**
     * Validates and decodes an existing UUID. The input may be given in either the canonical
     * {@code 8-4-4-4-12} or the compact 32-hex form, case-insensitively, and surrounding
     * whitespace is trimmed. Blank input and any string whose hex digits are not exactly 32 —
     * including misplaced hyphens — are rejected with an {@link IllegalArgumentException}.
     *
     * <p>Reported fields: the normalised lowercase {@code canonical} form, the lowercase
     * {@code compact} form, the version nibble (0-15), the variant per RFC 4122/9562
     * ({@code RFC_4122}, {@code NCS}, {@code MICROSOFT} or {@code FUTURE}) and {@code unixTimestampMillis}:
     * for version 7 the 48-bit unix-millisecond prefix; for versions 1 and 6 the recovered 60-bit
     * Gregorian timestamp converted with {@link Math#floorDiv(long, long)}, which is negative for
     * identifiers minted before 1970-01-01; every other version, including version 8 whose layout
     * RFC 9562 leaves vendor-defined, reports {@code null}.
     *
     * <p>Read-only: this method never writes an audit journal entry.
     */
    public UuidInspectResponse inspectUuid(String value) {
        UUID uuid = parseFlexibleUuid(value, "value");
        long mostSignificantBits = uuid.getMostSignificantBits();
        long leastSignificantBits = uuid.getLeastSignificantBits();
        String canonical = uuid.toString();
        String compact = canonical.replace("-", "");
        int version = (int) ((mostSignificantBits >>> 12) & 0xF);
        String variant = uuidVariantName((int) ((leastSignificantBits >>> 60) & 0xF));
        Long unixTimestampMillis = uuidTimestampMillis(mostSignificantBits, version);
        return new UuidInspectResponse(canonical, compact, version, variant, unixTimestampMillis);
    }

    /**
     * Draws {@code length} cryptographically secure random bytes and renders them in {@code encoding}.
     *
     * <p>Bytes come from a single JVM-wide {@link SecureRandom} instance ({@code RANDOM_SOURCE}); no
     * seeded, deterministic or derived-from-input mode exists, and the value is never reused. The bound
     * {@code 1..1024} is checked before the byte array is allocated. A {@code null} or blank
     * {@code encoding} defaults to {@code HEX}; {@code HEX}, {@code BASE64} and {@code BASE64URL} are
     * accepted case-insensitively and the response echoes the canonical uppercase token. {@code HEX}
     * renders uppercase two-digit groups ({@code 2 * length} chars), {@code BASE64} the standard padded
     * alphabet and {@code BASE64URL} the URL-safe alphabet with the {@code =} padding stripped.
     *
     * <p>Read-only: this method never writes an audit journal entry, so generated values — which callers
     * may use as secrets — never reach the journal.
     *
     * @throws IllegalArgumentException if {@code length} is outside {@code 1..1024} or
     *                                  {@code encoding} is not a supported token
     */
    public RandomResponse random(int length, String encoding) {
        if (length < RANDOM_MIN_LENGTH || length > RANDOM_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "length must be between " + RANDOM_MIN_LENGTH + " and " + RANDOM_MAX_LENGTH);
        }
        String resolvedEncoding = encoding == null || encoding.isBlank()
                ? RANDOM_DEFAULT_ENCODING
                : encoding.trim().toUpperCase(Locale.ROOT);
        if (!RANDOM_ENCODINGS.contains(resolvedEncoding)) {
            throw new IllegalArgumentException(
                    "Unsupported random encoding: expected HEX, BASE64 or BASE64URL");
        }
        byte[] bytes = new byte[length];
        RANDOM_SOURCE.nextBytes(bytes);
        String value = switch (resolvedEncoding) {
            case "BASE64" -> Base64.getEncoder().encodeToString(bytes);
            case "BASE64URL" -> Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            default -> HexFormat.of().withUpperCase().formatHex(bytes);
        };
        return new RandomResponse(resolvedEncoding, length, value);
    }

    /**
     * Derives a deterministic RFC 9562 UUIDv3 from a namespace UUID and a raw UTF-8 name.
     *
     * <p>The namespace is parsed in either the canonical {@code 8-4-4-4-12} or the compact 32-hex form,
     * case-insensitively, after trimming surrounding whitespace. MD5 is fed with the 16 namespace bytes
     * (big-endian, most-significant half first) followed by the UTF-8 bytes of {@code name} exactly as
     * received, then the version nibble is forced to {@code 3} and the RFC 4122/9562 variant bits are
     * applied to the first 16 digest bytes. No clock, no randomness and no locale-dependent formatting is
     * involved, so the same inputs always produce the same identifier.
     *
     * <p>MD5 is collision-broken: this route exists for RFC 9562 interoperability, and UUIDv5 should be
     * preferred wherever collisions matter.
     *
     * <p>A malformed namespace, a blank name or a name longer than 8192 UTF-16 code units is rejected with
     * an {@link IllegalArgumentException} before any digest is produced.
     *
     * @param request the namespace and name to derive the identifier from
     * @return the lowercase {@code canonical} form, the 32-hex {@code compact} form and {@code "V3"}
     */
    public UuidV3Response generateUuidV3(UuidV3Request request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        UUID namespace = parseFlexibleUuid(request.namespace(), "namespace");
        String name = request.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (name.length() > UUID_V3_NAME_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "name must be at most " + UUID_V3_NAME_MAX_LENGTH + " characters");
        }
        byte[] digest;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(ByteBuffer.allocate(16)
                    .putLong(namespace.getMostSignificantBits())
                    .putLong(namespace.getLeastSignificantBits())
                    .array());
            digest = md.digest(name.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("MD5 is not available", e);
        }
        digest[6] = (byte) ((digest[6] & 0x0F) | 0x30);   // version nibble -> 3
        digest[8] = (byte) ((digest[8] & 0x3F) | 0x80);   // RFC 4122/9562 variant bits -> 10xx
        ByteBuffer uuidBytes = ByteBuffer.wrap(digest, 0, 16);
        UUID uuid = new UUID(uuidBytes.getLong(), uuidBytes.getLong());
        String canonical = uuid.toString().toLowerCase(Locale.ROOT);
        return new UuidV3Response(canonical, canonical.replace("-", ""), UUID_VERSION_V3);
    }

    /**
     * Derives a deterministic RFC 9562 UUIDv5 from a namespace UUID and a raw UTF-8 name.
     *
     * <p>The namespace is parsed in either the canonical {@code 8-4-4-4-12} or the compact 32-hex form,
     * case-insensitively, after trimming surrounding whitespace. SHA-1 is fed with the 16 namespace bytes
     * (big-endian, most-significant half first) followed by the UTF-8 bytes of {@code name} exactly as
     * received, then the version nibble is forced to {@code 5} and the RFC 4122/9562 variant bits are
     * applied to the first 16 digest bytes. No clock, no randomness and no locale-dependent formatting is
     * involved, so the same inputs always produce the same identifier.
     *
     * <p>A malformed namespace, a blank name or a name longer than 8192 UTF-16 code units is rejected with
     * an {@link IllegalArgumentException} before any digest is produced.
     *
     * @param request the namespace and name to derive the identifier from
     * @return the lowercase {@code canonical} form, the 32-hex {@code compact} form and {@code "V5"}
     */
    public UuidV5Response generateUuidV5(UuidV5Request request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        UUID namespace = parseFlexibleUuid(request.namespace(), "namespace");
        String name = request.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (name.length() > UUID_V5_NAME_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "name must be at most " + UUID_V5_NAME_MAX_LENGTH + " characters");
        }
        byte[] digest;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(ByteBuffer.allocate(16)
                    .putLong(namespace.getMostSignificantBits())
                    .putLong(namespace.getLeastSignificantBits())
                    .array());
            digest = md.digest(name.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("SHA-1 is not available", e);
        }
        digest[6] = (byte) ((digest[6] & 0x0F) | 0x50);   // version nibble -> 5
        digest[8] = (byte) ((digest[8] & 0x3F) | 0x80);   // RFC 4122/9562 variant bits -> 10xx
        ByteBuffer uuidBytes = ByteBuffer.wrap(digest, 0, 16);
        UUID uuid = new UUID(uuidBytes.getLong(), uuidBytes.getLong());
        String canonical = uuid.toString().toLowerCase(Locale.ROOT);
        return new UuidV5Response(canonical, canonical.replace("-", ""), UUID_VERSION_V5);
    }

    /**
     * Parses a UUID supplied in the canonical {@code 8-4-4-4-12} or compact 32-hex form,
     * case-insensitively, after trimming surrounding whitespace. Blank input and any string whose hex
     * digits are not exactly 32 — including misplaced hyphens — are rejected with an
     * {@link IllegalArgumentException} naming the offending field.
     *
     * @param raw       the caller-supplied value, possibly {@code null}
     * @param fieldName the field name used in the rejection message
     * @return the parsed UUID
     */
    private static UUID parseFlexibleUuid(String raw, String fieldName) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isBlank()) {
            throw new IllegalArgumentException(
                    fieldName + " must be a UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        }
        String compact = trimmed.replace("-", "").toLowerCase(Locale.ROOT);
        if (compact.length() != 32
                || !compact.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw new IllegalArgumentException(
                    fieldName + " must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        }
        if (trimmed.indexOf('-') >= 0
                && !trimmed.matches("^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$")) {
            throw new IllegalArgumentException(
                    fieldName + " must be a valid UUID in canonical (8-4-4-4-12) or compact (32-hex) form");
        }
        return new UUID(
                Long.parseUnsignedLong(compact, 0, 16, 16),
                Long.parseUnsignedLong(compact, 16, 32, 16));
    }

    private static Long uuidTimestampMillis(long mostSignificantBits, int version) {
        if (version == 7) {
            return mostSignificantBits >>> 16;                 // unchanged v7 behaviour
        }
        long gregorian100ns;
        if (version == 1) {
            long timeLow = mostSignificantBits >>> 32;                             // bits 63-32
            long timeMid = (mostSignificantBits >>> 16) & UUID_TIME_MID_MASK;      // bits 31-16
            long timeHi = mostSignificantBits & UUID_TIME_HI_MASK;                 // low 12 of 15-0
            gregorian100ns = (timeHi << 48) | (timeMid << 32) | timeLow;
        } else if (version == 6) {
            long timeHigh = mostSignificantBits >>> 16;                            // top 48 timestamp bits
            long timeLow = mostSignificantBits & UUID_TIME_HI_MASK;                // low 12 timestamp bits
            gregorian100ns = (timeHigh << 12) | timeLow;
        } else {
            return null;                                       // v2, v3, v4, v5, v8 and the rest stay opaque
        }
        return Math.floorDiv(gregorian100ns - GREGORIAN_UNIX_EPOCH_100NS, UUID_TICKS_PER_MILLI);
    }

    private static String uuidVariantName(int variantNibble) {
        return switch (variantNibble) {
            case 8, 9, 10, 11 -> "RFC_4122";
            case 2, 3 -> "MICROSOFT";
            case 0, 1 -> "NCS";
            default -> "FUTURE";
        };
    }

    /**
     * Mints an RFC 4122 UUIDv1 from the injected {@link Clock}: the 60-bit Gregorian 100-nanosecond
     * timestamp, the RFC 4122 variant bits, the 14-bit per-service clock sequence and a 48-bit node
     * that is random per service with the multicast bit set (the host MAC address is never read).
     *
     * <p>Mints are serialised on a per-service monitor that clamps a backwards clock to the last
     * emitted timestamp, advances the clock sequence on same-or-backward ticks and consumes one
     * 100 ns tick when the sequence wraps, so no two mints ever share a
     * {@code (timestamp, clockSequence)} pair.
     *
     * @return the next UUIDv1
     */
    public UUID generateUuidV1() {
        return buildTimeBased(1);
    }

    /**
     * Mints an RFC 9562 UUIDv6 from the injected {@link Clock}: the same 60-bit Gregorian
     * 100-nanosecond timestamp as UUIDv1, but with {@code time_high} in the most significant 32 bits
     * so canonical strings order lexicographically with time.
     *
     * <p>Shares the UUIDv1 state machine — clamped clock, sequence bump, wrap-by-one-tick — with the
     * same random per-service multicast node.
     *
     * @return the next UUIDv6
     */
    public UUID generateUuidV6() {
        return buildTimeBased(6);
    }

    /**
     * Builds the next time-based identifier for {@code version} (1 or 6) from the 60-bit Gregorian
     * 100-nanosecond tick claimed under {@link #timeBasedUuidLock}.
     *
     * @param version 1 for RFC 4122 UUIDv1, 6 for RFC 9562 UUIDv6
     * @return the next time-based identifier
     */
    private UUID buildTimeBased(int version) {
        long ticks;
        int clockSequence;
        synchronized (timeBasedUuidLock) {
            long nowTicks = (clock.millis() * UUID_TICKS_PER_MILLI) + GREGORIAN_UNIX_EPOCH_100NS;
            if (lastTimeBasedTicks == NEVER_TICKED || nowTicks > lastTimeBasedTicks) {
                lastTimeBasedTicks = nowTicks;
            } else if (timeBasedClockSequence < (int) UUID_CLOCK_SEQ_MASK) {
                timeBasedClockSequence++;               // same or backward tick: bump the sequence
            } else {
                timeBasedClockSequence = 0;             // sequence wrap: consume one 100-ns tick
                lastTimeBasedTicks = lastTimeBasedTicks + 1;
            }
            ticks = lastTimeBasedTicks;
            clockSequence = timeBasedClockSequence;
        }
        long leastSignificantBits = UUID_TIME_BASED_VARIANT_BITS
                | ((long) clockSequence << 48)
                | uuidNode;
        long mostSignificantBits = version == 6
                ? ((ticks >>> 28) << UUID_TIME_HI_SHIFT)                          // time_hi bits 28..59
                | (((ticks >>> 12) & UUID_TIME_MID_MASK) << UUID_TIME_MID_SHIFT)  // time_mid bits 12..27
                | UUID_V6_VERSION_BITS
                | (ticks & UUID_TIME_HI_MASK)                                     // time_low bits 0..11
                : ((ticks & UUID_TIME_LOW_MASK) << UUID_TIME_HI_SHIFT)            // time_low bits 0..31
                | (((ticks >>> 32) & UUID_TIME_MID_MASK) << UUID_TIME_MID_SHIFT)  // time_mid bits 32..43
                | UUID_V1_VERSION_BITS
                | ((ticks >>> 48) & UUID_TIME_HI_MASK);                           // time_hi bits 44..59
        return new UUID(mostSignificantBits, leastSignificantBits);
    }

    public UUID generateUuidV7() {
        long next = nextMonotonicState();
        long sequenceMillis = next >>> SEQ_BITS;
        long sequence = next & SEQ_MASK;

        long mostSignificantBits = (sequenceMillis << 16)
                | UUID_V7_VERSION_BITS
                | ((sequence >>> 4) & 0x0FFFL);
        long leastSignificantBits = UUID_V7_VARIANT_BITS
                | ((sequence & 0x0FL) << 58)
                | (ThreadLocalRandom.current().nextLong() & LOW_58_MASK);
        return new UUID(mostSignificantBits, leastSignificantBits);
    }

    /**
     * Mints the next state of the shared per-process monotonic {@link #counter}: the upper 48 bits
     * hold the unix-millisecond timestamp (never moving backwards) and the low 16 bits hold a
     * strictly ascending sequence that rolls over into the millisecond on saturation.
     *
     * @return the claimed {@code (millis << 16) | sequence} state
     */
    private long nextMonotonicState() {
        long millis = clock.millis() & MILLIS_MASK;
        long current;
        long next;
        do {
            current = counter.get();
            long currentMillis = current < 0 ? -1 : (current >>> SEQ_BITS);
            long currentSeq = current < 0 ? SEQ_MASK : (current & SEQ_MASK);
            if (currentMillis < millis) {
                next = millis << SEQ_BITS;
            } else if (currentSeq < SEQ_MASK) {
                next = current + 1;
            } else {
                next = (currentMillis + 1) << SEQ_BITS;
            }
        } while (!counter.compareAndSet(current, next));
        return next;
    }

    /**
     * Mints a time-ordered RFC 9562 UUIDv8 from the shared monotonic counter, so ids produced in the
     * same millisecond stay strictly ascending and unique.
     *
     * @return the next UUIDv8
     */
    public UUID generateUuidV8() {
        long next = nextMonotonicState();
        return buildUuidV8(next >>> SEQ_BITS, next & SEQ_MASK);
    }

    /**
     * Builds a UUIDv8 for the current clock reading and the caller-supplied logical counter, whose
     * low 16 bits become the last 16 bits of the id. Pure: it never reads or advances the shared
     * monotonic counter.
     *
     * @param counter caller-supplied logical counter, used modulo {@code 65536}
     * @return the UUIDv8 for {@code (now, counter)}
     */
    public UUID generateUuidV8(long counter) {
        return buildUuidV8(clock.millis(), counter);
    }

    private static UUID buildUuidV8(long millis, long counter) {
        long mostSignificantBits = ((millis & MILLIS_MASK) << 16) | UUID_V8_VERSION_BITS;
        long leastSignificantBits = UUID_V8_VARIANT_BITS | (counter & SEQ_MASK);
        return new UUID(mostSignificantBits, leastSignificantBits);
    }

    private String normalizeAlgorithm(String raw) {
        return switch (raw) {
            case "SHA224", "SHA-224" -> "SHA-224";
            case "SHA256", "SHA-256" -> "SHA-256";
            case "SHA384", "SHA-384" -> "SHA-384";
            case "SHA512", "SHA-512" -> "SHA-512";
            case "SHA512/224", "SHA-512/224" -> "SHA-512/224";
            case "SHA512/256", "SHA-512/256" -> "SHA-512/256";
            case "SHA1", "SHA-1" -> "SHA-1";
            case "MD5" -> "MD5";
            case "SHA3-256" -> "SHA3-256";
            case "SHA3-384" -> "SHA3-384";
            case "SHA3-512" -> "SHA3-512";
            default -> throw new IllegalArgumentException("Unsupported hash algorithm: " + raw + ". Supported: SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/224, SHA-512/256, SHA3-256, SHA3-384, SHA3-512, MD5, SHA-1.");
        };
    }

    /**
     * Maps an already-canonicalised standard digest name to its JCE HMAC algorithm name.
     *
     * <p>The SHA-3 family keeps its hyphen in the JCE name ({@code HmacSHA3-256}, {@code HmacSHA3-384},
     * {@code HmacSHA3-512}); the historical hyphen-stripping expression would produce the invalid
     * {@code HmacSHA3256}. The truncated SHA-512 digests keep their slash in the JCE name
     * ({@code HmacSHA512/224}, {@code HmacSHA512/256}) and are pinned here for the same reason.
     * Every other algorithm reproduces that expression's output byte-for-byte.
     */
    private static String hmacAlgorithmFor(String standardAlgorithm) {
        return switch (standardAlgorithm) {
            case "SHA3-256" -> "HmacSHA3-256";
            case "SHA3-384" -> "HmacSHA3-384";
            case "SHA3-512" -> "HmacSHA3-512";
            case "SHA-512/224" -> "HmacSHA512/224";
            case "SHA-512/256" -> "HmacSHA512/256";
            default -> "Hmac" + standardAlgorithm.replace("-", "");
        };
    }

    /**
     * Decodes a compact JWS/JWT token without verifying its signature.
     *
     * <p>The token is parsed strictly: exactly three dot-separated segments, unpadded base64url
     * for every segment, strict UTF-8, and JSON objects in both the header and the payload.
     * Nothing about the signature is validated — the response always reports {@code verified=false}.
     */
    public JwtDecodeResponse jwtDecode(JwtDecodeRequest request) {
        if (request == null || request.token() == null || request.token().isBlank()) {
            throw new IllegalArgumentException("token is required");
        }
        if (request.token().length() > JWT_MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException(
                    "token must not exceed " + JWT_MAX_TOKEN_LENGTH + " characters");
        }
        String[] segments = request.token().split(JWT_SEGMENT_SEPARATOR_REGEX, -1);
        if (segments.length != JWT_SEGMENT_COUNT) {
            throw new IllegalArgumentException("JWT must have exactly three dot-separated segments");
        }
        String headerSegment = segments[0];
        String payloadSegment = segments[1];
        String signatureSegment = segments[2];
        if (headerSegment.isEmpty()) {
            throw new IllegalArgumentException("JWT header segment must not be empty");
        }
        if (payloadSegment.isEmpty()) {
            throw new IllegalArgumentException("JWT payload segment must not be empty");
        }
        if (headerSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT header segment must not be base64url padded");
        }
        if (payloadSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT payload segment must not be base64url padded");
        }
        if (signatureSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT signature segment must not be base64url padded");
        }
        byte[] headerBytes = decodeJwtSegment(headerSegment, "header");
        byte[] payloadBytes = decodeJwtSegment(payloadSegment, "payload");
        byte[] signatureBytes = signatureSegment.isEmpty()
                ? new byte[0]
                : decodeJwtSegment(signatureSegment, "signature");
        String headerText = decodeJwtUtf8(headerBytes, "header");
        String payloadText = decodeJwtUtf8(payloadBytes, "payload");
        JsonNode header = parseJwtSegment(headerText, "header");
        JsonNode payload = parseJwtSegment(payloadText, "payload");

        JsonNode algorithmNode = header.get("alg");
        if (algorithmNode == null || !algorithmNode.isTextual() || algorithmNode.asText().isBlank()) {
            throw new IllegalArgumentException("JWT header.alg is required and must be a non-blank string");
        }
        JsonNode typeNode = header.get("typ");
        if (typeNode != null && !typeNode.isTextual()) {
            throw new IllegalArgumentException("JWT header.typ must be a string when present");
        }
        return new JwtDecodeResponse(
                algorithmNode.asText(),
                typeNode == null ? null : typeNode.asText(),
                header,
                payload,
                !signatureSegment.isEmpty(),
                signatureBytes.length,
                false);
    }

    /**
     * Verifies the JWS signature of a compact HMAC-signed JWT in constant time.
     *
     * <p>The token is parsed with exactly the rules of {@link #jwtDecode(JwtDecodeRequest)}: three
     * dot-separated unpadded base64url segments, strict UTF-8, JSON-object header and payload, a
     * non-blank string {@code header.alg} and a string {@code header.typ} when present. Only the JWS
     * MAC is checked: the algorithm is read from the header and must be one of {@code HS256},
     * {@code HS384}, {@code HS512} — never a caller-supplied value, so there is no algorithm-confusion
     * or {@code alg=none} path. The MAC is computed over the exact ASCII bytes of
     * {@code headerSegment + "." + payloadSegment} with the UTF-8 secret and compared with
     * {@link MessageDigest#isEqual(byte[], byte[])}; a well-formed token whose signature is wrong or
     * empty answers {@code valid=false} instead of an error. Neither the token, the signature segment
     * nor the secret is echoed in the response.
     */
    public JwtVerifyResponse jwtVerify(JwtVerifyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String token = request.token();
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("token is required");
        }
        if (token.length() > JWT_MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException(
                    "token must not exceed " + JWT_MAX_TOKEN_LENGTH + " characters");
        }
        String secretKey = request.secretKey();
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("secretKey is required");
        }
        if (secretKey.length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "secretKey must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        String[] segments = token.split(JWT_SEGMENT_SEPARATOR_REGEX, -1);
        if (segments.length != JWT_SEGMENT_COUNT) {
            throw new IllegalArgumentException("JWT must have exactly three dot-separated segments");
        }
        String headerSegment = segments[0];
        String payloadSegment = segments[1];
        String signatureSegment = segments[2];
        if (headerSegment.isEmpty()) {
            throw new IllegalArgumentException("JWT header segment must not be empty");
        }
        if (payloadSegment.isEmpty()) {
            throw new IllegalArgumentException("JWT payload segment must not be empty");
        }
        if (headerSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT header segment must not be base64url padded");
        }
        if (payloadSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT payload segment must not be base64url padded");
        }
        if (signatureSegment.indexOf('=') >= 0) {
            throw new IllegalArgumentException("JWT signature segment must not be base64url padded");
        }
        byte[] headerBytes = decodeJwtSegment(headerSegment, "header");
        byte[] payloadBytes = decodeJwtSegment(payloadSegment, "payload");
        byte[] signatureBytes = signatureSegment.isEmpty()
                ? new byte[0]
                : decodeJwtSegment(signatureSegment, "signature");
        String headerText = decodeJwtUtf8(headerBytes, "header");
        String payloadText = decodeJwtUtf8(payloadBytes, "payload");
        JsonNode header = parseJwtSegment(headerText, "header");
        JsonNode payload = parseJwtSegment(payloadText, "payload");

        JsonNode algorithmNode = header.get("alg");
        if (algorithmNode == null || !algorithmNode.isTextual() || algorithmNode.asText().isBlank()) {
            throw new IllegalArgumentException("JWT header.alg is required and must be a non-blank string");
        }
        JsonNode typeNode = header.get("typ");
        if (typeNode != null && !typeNode.isTextual()) {
            throw new IllegalArgumentException("JWT header.typ must be a string when present");
        }
        // The algorithm comes only from the header and is allowlisted before any Mac is constructed,
        // so alg=none and every non-HMAC family are refused rather than silently downgraded.
        String alg = algorithmNode.asText();
        String hmacAlg = switch (alg) {
            case "HS256" -> "HmacSHA256";
            case "HS384" -> "HmacSHA384";
            case "HS512" -> "HmacSHA512";
            default -> throw new IllegalArgumentException(
                    "Unsupported JWT algorithm: " + alg + ". Supported: HS256, HS384, HS512");
        };
        // The signing input is the raw segment text, never a re-encoded or re-padded header/payload.
        String signingInput = headerSegment + "." + payloadSegment;
        byte[] expectedBytes;
        try {
            Mac mac = Mac.getInstance(hmacAlg);
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), hmacAlg));
            expectedBytes = mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "Failed to generate HMAC with algorithm " + hmacAlg + ": " + e.getMessage(), e);
        }
        // Constant-time comparison: a wrong or empty signature answers valid=false, never an error.
        boolean valid = MessageDigest.isEqual(expectedBytes, signatureBytes);
        return new JwtVerifyResponse(
                alg,
                typeNode == null ? null : typeNode.asText(),
                header,
                payload,
                valid,
                signatureBytes.length);
    }

    /**
     * Signs a JSON-object payload into a compact HMAC JWT ({@code HS256}/{@code HS384}/{@code HS512}).
     *
     * <p>The operation is a pure function of the request: no clock and no randomness enter the response,
     * so repeating the same request returns the byte-identical token. The payload text is parsed and
     * re-serialised compactly with its member order preserved, the header is built as a JSON object with
     * {@code alg} before {@code typ}, both segments are unpadded base64url, and the MAC is computed over
     * the ASCII bytes of {@code headerSegment + "." + payloadSegment} with the UTF-8
     * {@code secretKey} (used raw, never trimmed) — the exact counterpart of
     * {@link #jwtVerify(JwtVerifyRequest)}, so every minted token verifies and decodes through the
     * existing routes.
     *
     * <p>Guards run in a pinned order and each throws {@link IllegalArgumentException} (HTTP 400
     * {@code BAD_REQUEST}): missing request, blank or oversized {@code payload}, blank or oversized
     * {@code secretKey}, malformed JSON, a non-object payload, a blank or non-allowlisted
     * {@code algorithm}, and a blank or non-printable {@code type}. The response never carries the
     * secret.
     */
    public JwtSignResponse jwtSign(JwtSignRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String payloadText = request.payload();
        if (payloadText == null || payloadText.isBlank()) {
            throw new IllegalArgumentException("payload is required");
        }
        if (payloadText.length() > JWT_SIGN_MAX_PAYLOAD_LENGTH) {
            throw new IllegalArgumentException(
                    "payload must not exceed " + JWT_SIGN_MAX_PAYLOAD_LENGTH + " characters");
        }
        String secretKey = request.secretKey();
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("secretKey is required");
        }
        if (secretKey.length() > CRYPTO_MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException(
                    "secretKey must be at most " + CRYPTO_MAX_CONTENT_LENGTH + " characters");
        }
        JsonNode payload;
        try {
            payload = JWT_MAPPER.readTree(payloadText);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("payload must be valid JSON", e);
        }
        if (payload == null || !payload.isObject()) {
            throw new IllegalArgumentException("payload must be a JSON object");
        }
        // The algorithm is a request selector, never a token value: it is allowlisted here, before any
        // Mac is constructed, so alg=none and every non-HMAC family are refused rather than downgraded.
        String rawAlgorithm = request.algorithm();
        String alg;
        if (rawAlgorithm == null) {
            alg = JWT_SIGN_DEFAULT_ALGORITHM;
        } else if (rawAlgorithm.isBlank()) {
            throw new IllegalArgumentException("algorithm must not be blank");
        } else {
            alg = rawAlgorithm.trim().toUpperCase(Locale.ROOT);
            if (!alg.equals("HS256") && !alg.equals("HS384") && !alg.equals("HS512")) {
                throw new IllegalArgumentException(
                        "Unsupported JWT algorithm: " + rawAlgorithm
                                + ". Supported: HS256, HS384, HS512");
            }
        }
        String rawType = request.type();
        String type;
        if (rawType == null) {
            type = JWT_SIGN_DEFAULT_TYPE;
        } else if (rawType.isBlank()) {
            throw new IllegalArgumentException("type must not be blank");
        } else {
            // The length bound is checked before the character gate, so an over-bound type reports the
            // bound even when it also carries a control character (both are 400 BAD_REQUEST).
            if (rawType.length() > JWT_SIGN_MAX_TYPE_LENGTH) {
                throw new IllegalArgumentException(
                        "type must not exceed " + JWT_SIGN_MAX_TYPE_LENGTH + " characters");
            }
            for (int i = 0; i < rawType.length(); i++) {
                char c = rawType.charAt(i);
                if (c < JWT_SIGN_MIN_PRINTABLE || c > JWT_SIGN_MAX_PRINTABLE) {
                    throw new IllegalArgumentException(
                            "type must contain only printable ASCII characters");
                }
            }
            // Used verbatim (no trim) so a caller-supplied typ is never silently rewritten.
            type = rawType;
        }
        // Header built as a JSON object, never by string concatenation: alg always precedes typ and a
        // quote or backslash in typ is JSON-escaped instead of breaking the object.
        ObjectNode header = JWT_MAPPER.createObjectNode();
        header.put("alg", alg);
        header.put("typ", type);
        String headerJson;
        String payloadJson;
        try {
            headerJson = JWT_MAPPER.writeValueAsString(header);
            // Compact re-serialisation: no spaces, ObjectNode insertion order preserved.
            payloadJson = JWT_MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "Failed to serialise JWT header or payload: " + e.getMessage(), e);
        }
        // Unpadded base64url in both segments, so the strict jwtVerify/jwtDecode segment rules accept them.
        String headerSegment = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String payloadSegment = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = headerSegment + JWT_SIGN_SEPARATOR + payloadSegment;
        String hmacAlg = switch (alg) {
            case "HS256" -> "HmacSHA256";
            case "HS384" -> "HmacSHA384";
            case "HS512" -> "HmacSHA512";
            default -> throw new IllegalArgumentException(
                    "Unsupported JWT algorithm: " + alg + ". Supported: HS256, HS384, HS512");
        };
        byte[] signatureBytes;
        try {
            Mac mac = Mac.getInstance(hmacAlg);
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), hmacAlg));
            signatureBytes = mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "Failed to generate HMAC with algorithm " + hmacAlg + ": " + e.getMessage(), e);
        }
        String token = signingInput + JWT_SIGN_SEPARATOR
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes);
        return new JwtSignResponse(
                token,
                alg,
                type,
                header,
                payload,
                signatureBytes.length);
    }

    private byte[] decodeJwtSegment(String segment, String segmentName) {
        try {
            return Base64.getUrlDecoder().decode(segment);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "JWT " + segmentName + " segment is not valid unpadded base64url", e);
        }
    }

    private String decodeJwtUtf8(byte[] bytes, String segmentName) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("JWT " + segmentName + " segment is not valid UTF-8", e);
        }
    }

    private JsonNode parseJwtSegment(String text, String segmentName) {
        JsonNode node;
        try {
            node = JWT_MAPPER.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("JWT " + segmentName + " must be a JSON object", e);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("JWT " + segmentName + " must be a JSON object");
        }
        return node;
    }
}
